package st.moe.mimoe

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 手机侧云端通道：把眼镜上行 mSBC 原样转发给云端，把云端 PCM 播出来。
 *
 * 它不碰蓝牙：`GlassesEvent.Audio.data` 已经是 mSBC 原始字节（10×57 B / 75 ms），
 * 手机只管搬运 —— 不做编解码。
 *
 * 两条线程各管一件事：
 * - **writer**：唯一往 socket 写字节的地方（`Hello`、心跳、音频都排同一个队列）
 * - **supervisor**：连接/断线重连（1 s → 15 s 退避），并为每条连接配一个节拍器
 *
 * 线协议见 [Wire]，TLS 见 [Tls]（默认 fail-closed）。
 */
internal class VoiceLink(
    private val context: Context,
    private val host: String,
    private val port: Int,
    private val token: String,
    private val deviceId: String,
    private val useTls: Boolean,
    private val caPem: String?,
    private val trustSystemCa: Boolean = false,
    /**
     * 是否在 `Hello` 里自报 v2 能力。
     * 旧仪表盘只认 v1 控制串，需显式关掉。
     */
    private val speakV2: Boolean = true,
    private val log: (String) -> Unit,
    private val onControl: (String) -> Unit,
    private val onCall: (String) -> Unit,
    /** 收到 `Welcome`（v2 协商完成）：宿主借此补发初始佩戴/电量。 */
    private val onV2Ready: () -> Unit = {},
    /** 云端连接状态变化（供 UI 展示）。 */
    private val onLinkState: (String) -> Unit = {},
    /** 云端开始/结束下发语音。用来驱动眼镜内侧指示灯与 UI 相态。 */
    private val onSpeaking: (Boolean) -> Unit,
    /** 播放队列真播空了（v2 的 `played` 事件；断开/打断不触发） */
    private val onPlayed: () -> Unit,
    private val onClosed: (String) -> Unit,
) {

    private companion object {
        const val PING_INTERVAL_S = 10L
        /** 指示灯/心跳共用的节拍间隔 */
        const val TICK_MS = 200L
        /** 队列空了之后还要再静这么久才算播完 —— 否则包在途的空档会让灯抖 */
        const val SPEAKING_TAIL_MS = 1_000L
        /** 这么久没收到任何字节就认为连接已死（云端每收一个 Ping 会回 Pong） */
        const val RX_DEADLINE_MS = 30_000L
        const val BACKOFF_START_MS = 1_000L
        const val BACKOFF_MAX_MS = 15_000L
        /** 待发队列字节上限：够放一帧高清照 + 一串音频帧 */
        const val OUTBOX_MAX_BYTES = 8 * 1024 * 1024
    }

    private val player = PcmPlayer(24_000) { line -> log("  $line") }
    private val decoder = Wire.Decoder()
    private val writeLock = Any()
    private val speakingLock = Any()
    private val outbox = LinkedBlockingQueue<ByteArray>()
    private val outboxBytes = AtomicLong()
    private val closedNotified = AtomicBoolean(false)

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var running = false

    /** 云端明确要求结束会话或拒绝鉴权：停止 supervisor，不再自动重连。 */
    @Volatile
    private var stopRequested = false

    @Volatile
    private var stopReason = "会话已结束"

    /** 停连时要播给 UI 的终态：`close()` 不能无条件覆写成「已断开」。 */
    @Volatile
    private var stopLinkState = "已断开"

    @Volatile
    private var lastRxAt = 0L

    /** 当前是否处于云端播报期 */
    @Volatile
    private var speaking = false

    @Volatile
    private var lastAudioAt = 0L

    /** 云端回过 `Welcome`：之后才允许发送 v2 帧（`Event` / `CaptureImage`）。 */
    @Volatile
    private var negotiatedV2 = false

    /** 已发起的连接次数：>0 说明是自动重连，`Hello.resumed` 带 `true` */
    private var attempts = 0

    val isV2: Boolean get() = negotiatedV2

    /** 队列里已经有 Hello 了：在它之前不许插音频帧，否则会被云端当「未鉴权就发帧」拒掉 */
    @Volatile
    private var helloQueued = false

    private var supervisor: Thread? = null
    private var writer: Thread? = null

    fun start() {
        if (running) return
        running = true
        stopRequested = false
        closedNotified.set(false)
        attempts = 0
        player.start()
        writer = Thread({ writeLoop() }, "voice-link-writer").apply { isDaemon = true }
        writer?.start()
        supervisor = Thread({ supervise() }, "voice-link").apply { isDaemon = true }
        supervisor?.start()
    }

    /** 眼镜上行的一块 mSBC（`GlassesEvent.Audio.data`）。可能在主线程被调用。 */
    fun pushAudio(data: ByteArray) {
        if (!helloQueued) return
        send(Wire.frame(Wire.UP_AUDIO, data))
    }

    /** 设备回的一张 JPEG（`GlassesEvent.Image.jpeg`）。 */
    fun sendImage(jpeg: ByteArray): Boolean {
        if (!helloQueued) return false
        send(Wire.frame(Wire.UP_IMAGE, jpeg))
        return true
    }

    /** v1 状态事件（高清照流程的「就绪 / 出图 / 失败」）。通道没就绪时返回 false。 */
    fun sendStatus(event: String, fields: Map<String, String>): Boolean {
        if (!helloQueued) return false
        send(Wire.status(event, *fields.map { it.key to it.value }.toTypedArray()))
        return true
    }

    /** 停止播报并清空播放队列（打断）。不会误发 `played`。 */
    fun stopPlayback() {
        player.flush()
        stopSpeaking("被打断")
    }

    /** v2 一条原语事件（`DeviceEvent` JSON）。未完成 v2 协商时返回 false。 */
    fun sendEventJson(json: String): Boolean {
        if (!helloQueued || !negotiatedV2) return false
        send(Wire.frame(Wire.UP_EVENT, json.toByteArray(Charsets.UTF_8)))
        return true
    }

    /** v2 带请求 id 的回图。未完成 v2 协商时返回 false。 */
    fun sendCaptureImage(id: String, jpeg: ByteArray): Boolean {
        if (!helloQueued || !negotiatedV2) return false
        send(Wire.frame(Wire.UP_CAPTURE_IMAGE, Wire.captureImagePayload(id, jpeg)))
        return true
    }

    /** 云端是否正在播报。用于阻止播报中途把眼镜会话判空闲关闭。 */
    val isSpeaking: Boolean get() = speaking

    fun close(reason: String = "主动关闭", finalState: String = "已断开") {
        stopRequested = true
        val wasRunning = running
        running = false
        writer?.interrupt()
        supervisor?.interrupt()
        writer = null
        supervisor = null
        helloQueued = false
        negotiatedV2 = false
        dropSocket()
        stopSpeaking(reason)
        player.release()
        if (wasRunning && closedNotified.compareAndSet(false, true)) {
            onLinkState(finalState)
            onClosed(reason)
        }
    }

    // ------------------------------------------------------------------ 写

    private fun writeLoop() {
        while (running) {
            val bytes = try {
                outbox.take()
            } catch (_: InterruptedException) {
                break
            }
            outboxBytes.addAndGet(-bytes.size.toLong())
            val s = socket ?: continue // 断开期间直接丢
            try {
                synchronized(writeLock) {
                    s.getOutputStream().write(bytes)
                }
            } catch (e: Exception) {
                // 不在这里重连：只丢这一帧，交给 supervisor
                if (running && !stopRequested) {
                    log("  发送失败：${describe(e)}")
                }
                dropSocket()
            }
        }
    }

    private fun send(bytes: ByteArray) {
        if (bytes.size > OUTBOX_MAX_BYTES) {
            log("  发送失败：单帧 ${bytes.size}B 超过队列上限")
            return
        }
        // 满了先丢最旧的（旧音频已经没有意义）
        while (outboxBytes.get() + bytes.size > OUTBOX_MAX_BYTES) {
            val dropped = outbox.poll() ?: break
            outboxBytes.addAndGet(-dropped.size.toLong())
        }
        outboxBytes.addAndGet(bytes.size.toLong())
        outbox.offer(bytes)
    }

    // ------------------------------------------------------------------ 连接

    /** 连接管理者：连上 → 跑到断 → 退避 → 再连。 */
    private fun supervise() {
        var backoff = BACKOFF_START_MS
        while (running && !stopRequested) {
            val connectedAt = System.currentTimeMillis()
            onLinkState(if (attempts == 0) "连接中…" else "重连中…")
            try {
                connectOnce()
            } catch (e: Tls.ConfigException) {
                // 本地配置硬拒绝（如 TLS fail-closed 缺 CA）：继续重连只会刷屏，直接停下
                if (running && !stopRequested) {
                    val msg = describe(e)
                    log("  云端配置错误（停止重连）：$msg")
                    stopLinkState = "配置错误"
                    stopRequested = true
                    stopReason = msg
                    onLinkState("配置错误")
                }
            } catch (e: Exception) {
                if (running && !stopRequested) {
                    log("  云端断开：${describe(e)}")
                }
            }
            if (!running || stopRequested) break

            if (System.currentTimeMillis() - connectedAt < 30_000) {
                onLinkState("${backoff / 1000}s 后重连")
                log("  ${backoff / 1000} s 后重连…")
                try {
                    Thread.sleep(backoff)
                } catch (_: InterruptedException) {
                    break
                }
                backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX_MS)
            } else {
                backoff = BACKOFF_START_MS
                onLinkState("重连中…")
                log("  立即重连…")
            }
        }

        // 若因服务端要求结束/鉴权失败/配置错误主动退出，收尾释放播放器和写线程
        if (stopRequested && running) {
            log("  $stopReason，不再重连")
            close(stopReason, stopLinkState)
        }
    }

    private fun connectOnce() {
        val s = Tls.open(
            host = host,
            port = port,
            useTls = useTls,
            context = context,
            log = { line -> log(line) },
            caPem = caPem,
            trustSystemCa = trustSystemCa,
        )
        // 清空上一条连接残留的半帧与队列
        decoder.reset()
        outbox.clear()
        outboxBytes.set(0)
        socket = s
        lastRxAt = System.currentTimeMillis()
        negotiatedV2 = false
        val resumed = attempts > 0
        attempts += 1
        log("已连接 ${if (useTls) "tls" else "tcp"}://$host:$port")
        onLinkState(if (speakV2) "已连接（协商中）" else "已连接（v1）")

        // Hello 也走同一个队列，保证它排在所有音频帧前面
        helloQueued = true
        send(
            Wire.hello(
                deviceId = deviceId,
                token = token,
                capabilities = if (speakV2) Wire.capabilities() else null,
                resumed = resumed,
            ),
        )
        send(Wire.frame(Wire.UP_PING, ByteArray(0)))
        val proto = if (speakV2) 2 else 1
        log(
            "已发送 Hello（proto=$proto${if (token.isEmpty()) "，无 token" else ""}" +
                "${if (resumed) "，自动重连" else ""}）",
        )

        // 一条 200 ms 的节拍线程干两件事：心跳（每 10 s 一次）+ 指示灯熄灭判定
        val beatsPerPing = PING_INTERVAL_S * 1_000 / TICK_MS
        val pinger: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "voice-tick").apply { isDaemon = true }
        }
        var beat = 0L
        pinger.scheduleWithFixedDelay({
            if (System.currentTimeMillis() - lastRxAt > RX_DEADLINE_MS) {
                log("  ${RX_DEADLINE_MS / 1000} s 没收到任何回应，主动断开重连")
                dropSocket()
                return@scheduleWithFixedDelay
            }
            // 播报结束看实际出声进度 + 尾部静默余量，避免网络包空档导致状态抖动
            var finishedNaturally = false
            synchronized(speakingLock) {
                if (speaking &&
                    player.remainingMs() <= 150 &&
                    System.currentTimeMillis() - lastAudioAt > SPEAKING_TAIL_MS
                ) {
                    speaking = false
                    finishedNaturally = true
                }
            }
            if (finishedNaturally) {
                log("  指示灯常亮 → 闪烁（播放完）")
                onSpeaking(false)
                // v2 的 played：只在「真播空」这一处发，断开/打断不算
                onPlayed()
            }
            beat += 1
            if (beat % beatsPerPing == 0L) {
                send(Wire.frame(Wire.UP_PING, ByteArray(0)))
            }
        }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)

        try {
            readLoop(s.getInputStream())
        } finally {
            pinger.shutdownNow()
            helloQueued = false
            negotiatedV2 = false
            outbox.clear()
            outboxBytes.set(0)
            // 断开时把「正在播报」清掉，防止手机侧空闲结束计时器永久被阻塞
            stopSpeaking("通道断开")
            dropSocket()
        }
    }

    private fun readLoop(input: InputStream) {
        val buffer = ByteArray(8 * 1024)
        while (running && !stopRequested) {
            val n = try {
                input.read(buffer)
            } catch (e: Exception) {
                if (running && !stopRequested) throw e else return
            }
            if (n <= 0) {
                // 对端正常关闭是网络事件，不是本地配置错误：必须让 supervisor 继续重连
                if (running && !stopRequested) throw IOException("对端关闭")
                return
            }
            lastRxAt = System.currentTimeMillis()
            for ((type, payload) in decoder.push(buffer, 0, n)) {
                when (type) {
                    Wire.DOWN_AUDIO -> {
                        player.write(payload)
                        onAudioStage()
                    }
                    Wire.DOWN_CONTROL -> {
                        val text = payload.toString(Charsets.UTF_8)
                        log("← 控制 $text")
                        if (text == "stop") stopSpeaking("被打断")
                        if (text == "end_session") {
                            stopLinkState = "已断开"
                            stopRequested = true
                            stopReason = "云端结束会话"
                        } else if (text.startsWith("auth_")) {
                            stopLinkState = "鉴权失败"
                            stopRequested = true
                            stopReason = "云端鉴权失败（$text）"
                            onLinkState("鉴权失败")
                        }
                        onControl(text)
                    }
                    Wire.DOWN_CALL -> {
                        val json = payload.toString(Charsets.UTF_8)
                        log("← Call $json")
                        when (runCatching { JSONObject(json).optString("op") }.getOrDefault("")) {
                            "audio.stop" -> stopSpeaking("被打断")
                            "session.end" -> {
                                stopLinkState = "已断开"
                                stopRequested = true
                                stopReason = "云端结束会话"
                            }
                        }
                        onCall(json)
                    }
                    Wire.DOWN_WELCOME -> {
                        val json = payload.toString(Charsets.UTF_8)
                        val firstNegotiation = !negotiatedV2
                        negotiatedV2 = true
                        onLinkState(if (useTls) "已连接（TLS · v2）" else "已连接（v2）")
                        log("← Welcome $json（v2 已协商）")
                        if (firstNegotiation) onV2Ready()
                    }
                    Wire.DOWN_PONG -> Unit
                    else -> log("← 未知帧 $type（${payload.size}B）")
                }
            }
        }
    }

    private fun stopSpeaking(why: String) {
        val changed = synchronized(speakingLock) {
            if (!speaking) false else {
                speaking = false
                true
            }
        }
        if (changed) {
            log("  指示灯常亮 → 闪烁（$why）")
            onSpeaking(false)
        }
    }

    /** 收到一块下行音频：首块把指示灯点成常亮。 */
    private fun onAudioStage() {
        val started = synchronized(speakingLock) {
            lastAudioAt = System.currentTimeMillis()
            if (!speaking) {
                speaking = true
                true
            } else {
                false
            }
        }
        if (started) {
            log("  指示灯闪烁 → 常亮（云端开始播报）")
            onSpeaking(true)
        }
    }

    private fun dropSocket() {
        helloQueued = false
        val s = socket ?: return
        socket = null
        try {
            s.close()
        } catch (_: Exception) {
            // 已关闭
        }
    }

    /** `IOException` 的 message 常常是 null，补上类型，否则日志只有「发送失败：null」。 */
    private fun describe(e: Exception): String {
        val message = e.message
        return if (message.isNullOrBlank()) {
            e.javaClass.simpleName
        } else {
            "${e.javaClass.simpleName}: $message"
        }
    }
}
