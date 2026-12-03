package st.moe.mimoe

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * 下行语音播放：云端给 PCM16 单声道，这里边收边播。
 *
 * 走 `AudioTrack` 而不是 SPP —— SPP 只承担上行 mic（mSBC 压缩帧），
 * 下行播报由手机走系统 A2DP 输出。
 *
 * 采样率由云端 TTS provider 声明（默认 24 kHz）。
 */
internal class PcmPlayer(
    private val sampleRate: Int = 24_000,
    private val log: (String) -> Unit,
) {

    private companion object {
        /** 积压 / underrun 的采样间隔。一轮播报通常 3–10 s，够看出趋势又不刷屏 */
        const val STATS_EVERY_MS = 5_000L

        /**
         * 下行播放队列上限：10 s 的量（24 kHz × 16 bit 单声道 = 48 B/ms）。
         *
         * 正常 TTS 是实时流，队列只会有几百毫秒；但云端异常狂推、或者换了 provider
         * 出 bug 时，无界队列会静默吃光内存 —— 和 `VoiceLink.outbox` 的 8 MB 封顶同理。
         * 超了丢**最旧**的：宁可听见跳跃，也不能 OOM。
         */
        const val MAX_QUEUED_BYTES = 24_000L * 2L * 10L
        const val BYTES_PER_MS = 48L
    }

    private val queue = LinkedBlockingQueue<ByteArray>()
    private val queuedBytes = AtomicLong(0L)
    private val flushGen = AtomicLong(0L)
    private val statsLock = Any()

    @Volatile
    private var track: AudioTrack? = null
    private var worker: Thread? = null

    @Volatile
    private var running = false

    /** 已写进 AudioTrack 的帧数（含尚在硬件缓冲里的）；由 [statsLock] 保护写入 */
    @Volatile
    private var enqueuedFrames = 0L

    /** 首块写完的时刻（`elapsedRealtimeNanos`）与它起始的帧位；由 [statsLock] 保护 */
    private var firstWriteAtNanos = 0L
    private var firstWriteFrames = 0L
    private var firstBlockReported = false
    private var lastStatsAtMs = 0L

    fun start() {
        if (running) return
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            log("播放器：设备不支持 $sampleRate Hz 输出（$minBuffer）")
            return
        }
        // 缓冲取系统最小值：减小 flush() 无法追回的硬件尾巴，加快打断闭嘴速度。
        val bufferBytes = minBuffer
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // 用 MEDIA 而不是 ASSISTANT，确保系统媒体音量键可直接调节
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            log("播放器创建失败：${e.message}")
            return
        }
        track = created
        running = true
        created.setVolume(1.0f)
        created.play()
        // 请求值与实际值可能不同：A2DP 路径常被系统按 deep buffer 分配更大的缓冲。
        log(
            "播放器就绪 $sampleRate Hz / 请求 ${bufferBytes}B / " +
                "实际 ${created.bufferSizeInFrames * 2}B（${created.bufferSizeInFrames} 帧）",
        )
        log("播放器路由 ${deviceLabel(created.routedDevice)}")

        synchronized(statsLock) {
            enqueuedFrames = 0
            firstWriteAtNanos = 0
            firstWriteFrames = 0
            firstBlockReported = false
            lastStatsAtMs = 0
        }
        worker = Thread({
            while (running) {
                val chunk = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    break
                }
                queuedBytes.addAndGet(-chunk.size.toLong())
                if (!running) break
                val genBefore = flushGen.get()
                try {
                    val framesBefore = enqueuedFrames
                    val written = created.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    if (written > 0) {
                        synchronized(statsLock) {
                            // 若 write 阻塞期间发生了 flush()，本块已被清空，不再累加到新代次
                            if (flushGen.get() == genBefore) {
                                enqueuedFrames += written / 2L
                                if (firstWriteAtNanos == 0L) {
                                    firstWriteAtNanos = SystemClock.elapsedRealtimeNanos()
                                    firstWriteFrames = framesBefore
                                }
                                sampleStatsLocked(created)
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (running) {
                        log("播放失败：${e.message}")
                    }
                }
            }
        }, "voice-player").apply { isDaemon = true }
        worker?.start()
    }

    /** 每 [STATS_EVERY_MS] 采一次：AudioTrack 内积压多少、有没有 underrun。 */
    private fun sampleStatsLocked(track: AudioTrack) {
        val nowMs = SystemClock.elapsedRealtime()
        if (lastStatsAtMs == 0L) {
            lastStatsAtMs = nowMs
            return
        }
        if (nowMs - lastStatsAtMs < STATS_EVERY_MS) return
        lastStatsAtMs = nowMs

        val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val pending = (enqueuedFrames - played).coerceAtLeast(0L)
        log(
            "播放器积压 ${pending * 1000 / sampleRate}ms（$pending 帧）" +
                " 缓冲 ${track.bufferSizeInFrames} 帧 underrun=${track.underrunCount}",
        )
        reportFirstBlockLocked(track)
    }

    /** 首块「写入 → HAL 呈现」的耗时。 */
    private fun reportFirstBlockLocked(track: AudioTrack) {
        if (firstBlockReported || firstWriteAtNanos == 0L) return
        val timestamp = AudioTimestamp()
        if (!track.getTimestamp(timestamp)) return
        if (timestamp.framePosition < firstWriteFrames) return
        firstBlockReported = true
        val deltaMs = (timestamp.nanoTime - firstWriteAtNanos) / 1_000_000
        log("首块出口 ${deltaMs}ms（写入 → HAL 呈现）")
    }

    private fun deviceLabel(info: AudioDeviceInfo?): String {
        if (info == null) return "未知"
        return when (info.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手机外放"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙 A2DP（眼镜）"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙 SCO"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            else -> "type=${info.type} ${info.productName}"
        }
    }

    fun write(pcm: ByteArray) {
        if (!running || pcm.isEmpty()) return
        queuedBytes.addAndGet(pcm.size.toLong())
        queue.offer(pcm)
        trimQueue()
    }

    /** 队列超出上限就丢最旧的，直到回到上限内（无界队列在这里变成有界）。 */
    private fun trimQueue() {
        var dropped = 0L
        while (queuedBytes.get() > MAX_QUEUED_BYTES) {
            val oldest = queue.poll() ?: break
            queuedBytes.addAndGet(-oldest.size.toLong())
            dropped += oldest.size.toLong()
        }
        if (dropped > 0L) {
            log("播放队列超上限，丢弃最旧 ${dropped / BYTES_PER_MS}ms 音频（上限 ${MAX_QUEUED_BYTES / BYTES_PER_MS}ms）")
        }
    }

    /** 打断：把还没播的和排队的一起丢掉。 */
    fun flush() {
        flushGen.incrementAndGet()
        drainQueue()
        val t = track
        try {
            t?.pause()
            t?.flush()
            if (running) t?.play()
        } catch (e: Exception) {
            log("播放器 flush 失败：${e.message}")
        }
        // flush 会把 playbackHeadPosition 归零，首块探针的帧位基准同时失效
        synchronized(statsLock) {
            enqueuedFrames = 0
            firstWriteAtNanos = 0
            firstWriteFrames = 0
            firstBlockReported = false
            lastStatsAtMs = 0
        }
    }

    /**
     * 还有多少毫秒没播完（包含 AudioTrack 硬件缓冲 + 尚未写入的待播队列）。
     *
     * 用 `AudioTrack.getPlaybackHeadPosition()`（已经真正出声的帧数）而不是
     * 「已写入的字节数」，避免云端突发推流时误判为提前播完。
     */
    fun remainingMs(): Long {
        val t = track ?: return 0
        val played = try {
            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (_: Exception) {
            return 0
        }
        val inTrack = (enqueuedFrames - played).coerceAtLeast(0L)
        val inQueue = queuedBytes.get().coerceAtLeast(0L) / 2L
        val pending = inTrack + inQueue
        return if (pending <= 0) 0 else pending * 1000 / sampleRate
    }

    fun release() {
        running = false
        flushGen.incrementAndGet()
        worker?.interrupt()
        worker = null
        drainQueue()
        val t = track
        track = null
        try {
            t?.pause()
            t?.flush()
            t?.stop()
            t?.release()
        } catch (_: Exception) {
            // 已经释放过
        }
    }

    private fun drainQueue() {
        while (true) {
            val dropped = queue.poll() ?: break
            queuedBytes.addAndGet(-dropped.size.toLong())
        }
    }
}
