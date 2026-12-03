package st.moe.mimoe.runtime

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.view.Surface
import io.github.slchy.glasses2grok.core.live.LiveStreaming
import io.github.slchy.glasses2grok.core.query.MusicControlTap
import io.github.slchy.glasses2grok.core.query.QueryResult
import io.github.slchy.glasses2grok.core.query.RecordGesture
import io.github.slchy.glasses2grok.core.query.ShootingMode
import io.github.slchy.glasses2grok.core.session.GlassesEvent
import io.github.slchy.glasses2grok.core.session.SessionState
import io.github.slchy.glasses2grok.core.voice.VoiceEvent
import org.json.JSONObject
import st.moe.mimoe.Pairing
import st.moe.mimoe.PhotoJob
import st.moe.mimoe.VoiceLink
import st.moe.mimoe.Wire
import st.moe.mimoe.auth.AuthErrorKind
import st.moe.mimoe.auth.AuthException
import st.moe.mimoe.auth.GlassesCredential
import st.moe.mimoe.auth.LoginResult
import st.moe.mimoe.auth.MiAuthManager
import st.moe.mimoe.media.MediaSync
import st.moe.mimoe.stream.LivePreview
import st.moe.mimoe.ui.state.*
import io.github.slchy.glasses2grok.sdk.GlassesSession
import io.github.slchy.glasses2grok.sdk.SendResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

class GlassesController private constructor(private val app: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs = app.getSharedPreferences("dsh_pet_glasses", Context.MODE_PRIVATE)

    private val _ui = MutableStateFlow(PetUiState())
    val ui: StateFlow<PetUiState> = _ui.asStateFlow()

    private val bluetoothAdapter: BluetoothAdapter? =
        (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val authManager = MiAuthManager(prefs)

    /**
     * 云端命令的执行线程（单线程 FIFO）。
     *
     * 以前 `handleCloudCall` / `handleCloudControl` 直接在 `VoiceLink` 的读线程上跑。
     * SDK 那条 `SendResult` 组（`capturePhoto` / `requestWakeUp`）本身是入队即返回，
     * 但 `runNext()` 里会走到 `sink(frame)` —— 真实的 SPP 写。写被流控压住时，
     * 读循环就跟着停，下行 PCM 与 Pong 一起堵。
     *
     * 单线程而不是 `Dispatchers.IO`：`audio.stop` / `session.end` / `capture` 的相对
     * 顺序有意义（云端按序发，本地必须按序执行），线程池会打乱。
     */
    private val cloudCommands = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "cloud-cmd").apply { isDaemon = true }
    }

    /** 当前眼镜会话。回调线程与 UI 线程都会读，换会话时用身份核对挡掉迟到的旧事件 */
    @Volatile
    private var session: GlassesSession? = null

    /** 当前云端通道。所有回调进入业务前都要核对 `voiceLink === created` */
    @Volatile
    private var voiceLink: VoiceLink? = null

    private var isReconnecting = AtomicBoolean(false)

    /**
     * 会话的 open / close 共用这一把锁。
     *
     * `reconnectNow` 与 `disconnect` 各有自己的在途闸门（`isReconnecting` /
     * `isDisconnecting`），但那是**同类互斥**，管不住两者交叉：服务被拉起、用户点断开、
     * 云端 `session.end` 叠在一起时，`open` 与 `close` 会同时在 IO 上动同一个 `session`，
     * 结果是「关掉刚打开的新会话」或者「界面已 DISCONNECTED 却又连上」。
     * 所有对 [session] 的替换与关闭都必须在这把锁里。
     */
    private val sessionLock = Mutex()

    /**
     * 是否把眼镜上行音频转发给云端。
     *
     * 摘下后暂停：设备仍可能推「监视级」音频，转发上去只会白烧 ASR。下次唤醒恢复。
     */
    @Volatile
    private var forwarding = true

    /** 摘下期间丢掉了多少帧（每 100 帧记一行，便于看「到底有没有在推」） */
    private var droppedWhileOff = 0L

    /**
     * 设备 RX 队列溢出累计丢了多少块上行音频。
     *
     * SDK 的 `Audio.droppedBefore` 只在**紧接着空洞的那块**上非零，所以这里累加总账；
     * 排查「上行断续 / ASR 听不全」时先看这个数是不是 0。
     */
    private var droppedAudioChunks = 0L

    /** 相册同步单飞：P2P 组只能有一条 */
    private val isSyncingMedia = AtomicBoolean(false)

    /** `disconnect()` 的幂等闸门（云端 `session.end` 与用户操作可能同时到） */
    private val isDisconnecting = AtomicBoolean(false)

    /**
     * 协作式高清照的执行器（相位机在 [st.moe.mimoe.PhotoFsm]，
     * 这里只负责把「动作」接到 v2 的 `CaptureImage` / `Event` 上）。
     */
    private val photoJob: PhotoJob by lazy {
        PhotoJob(
            context = app,
            prefs = app.getSharedPreferences("mimoe_hq", Context.MODE_PRIVATE),
            log = ::log,
            sendStatus = { event, fields ->
                val link = voiceLink
                when {
                    link == null -> Unit
                    // v2：只有「要等用户动手」才需要说；fresh=true 时云端不需要额外信息
                    event == "hq_armed" -> if (fields["fresh"] != "true") {
                        link.sendEventJson(Wire.eventWaitingJson(photoJob.captureId ?: "", WAITING_SAY))
                    }
                    event == "hq_failed" -> {
                        val reason = fields["reason"] ?: "failed"
                        link.sendEventJson(
                            Wire.eventCaptureFailedJson(
                                photoJob.captureId ?: "",
                                failCode(reason),
                                failSay(reason),
                            ),
                        )
                    }
                    // hq_image 由 sendImage 用 CaptureImage 表达，这里不重复发
                    else -> Unit
                }
            },
            sendImage = { jpeg ->
                val link = voiceLink
                if (link == null) false else link.sendCaptureImage(photoJob.captureId ?: "", jpeg)
            },
        )
    }

    // ----------------------------------------------------
    // 空闲结束会话（原仪表盘的行为，原样搬过来）
    // ----------------------------------------------------

    /** 最后一次「有动静」的时刻：音频帧、云端播报、唤醒、拍照流程都会刷新它 */
    @Volatile
    private var lastActiveAtMs = 0L

    /** 本轮是否已经发过结束帧 —— 防止每 8 s 一帧刷屏 */
    @Volatile
    private var idleEnded = false

    /** 设备是否还处在「会话中」（见过 `id=10 OPEN_DEVICE` 或云端播报过） */
    @Volatile
    private var sessionSeen = false

    /** 空闲计时器只在主线程跑 */
    private var idleTicker: Job? = null

    /** glance 拍照在途的请求 id（v2 的 `capture{intent=glance}`，等 `Image` 回来认领） */
    private val pendingGlance = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private var glanceTimeout: Job? = null

    // 蓝牙设备发现管理器
    private val btDiscovery = BluetoothDiscoveryManager(
        context = app,
        onDeviceFound = { dev ->
            _ui.update { current ->
                val existing = current.discoveredDevices.toMutableList()
                val idx = existing.indexOfFirst { it.address.equals(dev.address, ignoreCase = true) }
                if (idx >= 0) {
                    existing[idx] = dev
                } else {
                    existing.add(dev)
                }
                current.copy(
                    discoveredDevices = existing.sortedWith(
                        compareByDescending<BluetoothDeviceEntry> { it.isBonded }
                            .thenBy { it.name }
                    )
                )
            }
        },
        onScanStateChanged = { scanning ->
            _ui.update { it.copy(isScanningBt = scanning) }
        },
        onLog = ::log
    )

    // 直播推流预览引擎
    private val preview = LivePreview(::log) { st ->
        _ui.update { it.copy(stream = it.stream.copy(preview = st)) }
    }

    val keepConnected: Boolean
        get() = _ui.value.keepConnected

    init {
        // 读取持久化配置
        val addr = prefs.getString("address", "").orEmpty()
        // 历史版本可能存了带空格/冒号的大写写法，读出来先归一再进 UI，否则长度校验会误判
        val token = prefs.getString("tokenHex", "").orEmpty()
            .replace(" ", "")
            .replace(":", "")
            .trim()
            .lowercase()
        val keep = prefs.getBoolean("keep_connected", true)
        val cdm = if (addr.isNotEmpty()) CompanionLink.isAssociated(app, addr) else false

        val devName = prefs.getString("deviceName", "Xiaomi AI Glasses") ?: "Xiaomi AI Glasses"
        val cloudCfg = readCloudConfig()

        _ui.update {
            it.copy(
                address = addr,
                tokenHex = token,
                deviceName = devName,
                keepConnected = keep,
                cdmAssociated = cdm,
                cloud = cloudCfg,
                cloudStatus = if (cloudCfg.configured) "待连接" else "未配置",
                stream = it.stream.copy(phoneIps = LivePreview.addresses())
            )
        }
        loadLocalMedia()
        refreshPairedDevices()
        startIndicatorWorker()
    }

    private fun readCloudConfig(): CloudUiState = CloudUiState(
        host = prefs.getString(KEY_CLOUD_HOST, DEFAULT_CLOUD_HOST).orEmpty(),
        port = prefs.getInt(KEY_CLOUD_PORT, DEFAULT_CLOUD_PORT),
        tls = prefs.getBoolean(KEY_CLOUD_TLS, false),
        token = prefs.getString(KEY_CLOUD_TOKEN, "").orEmpty(),
        caPem = prefs.getString(KEY_CLOUD_CA, "").orEmpty(),
        trustSystemCa = prefs.getBoolean(KEY_CLOUD_TRUST_SYSTEM_CA, false),
    )

    /**
     * 保存云端通道配置。只落 prefs + 状态；正在跑的通道不动。
     *
     * @param reconnectNowIfReady 保存后若眼镜已 `READY`，立刻用新配置重建通道
     */
    fun saveCloudConfig(
        host: String,
        port: Int,
        tls: Boolean,
        token: String,
        caPem: String,
        trustSystemCa: Boolean = false,
        reconnectNowIfReady: Boolean = false,
    ) {
        val cleanHost = host.trim()
        val cleanPort = port.coerceIn(1, 65535)
        val cleanToken = token.trim()
        val cleanCa = caPem.trim()
        prefs.edit()
            .putString(KEY_CLOUD_HOST, cleanHost)
            .putInt(KEY_CLOUD_PORT, cleanPort)
            .putBoolean(KEY_CLOUD_TLS, tls)
            .putString(KEY_CLOUD_TOKEN, cleanToken)
            .putString(KEY_CLOUD_CA, cleanCa)
            .putBoolean(KEY_CLOUD_TRUST_SYSTEM_CA, trustSystemCa)
            .apply()
        _ui.update {
            it.copy(
                cloud = CloudUiState(
                    host = cleanHost,
                    port = cleanPort,
                    tls = tls,
                    token = cleanToken,
                    caPem = cleanCa,
                    trustSystemCa = trustSystemCa,
                ),
                cloudStatus = when {
                    cleanHost.isEmpty() -> "未配置"
                    // 通道还在跑且不要求立刻重建：别把「已连接」/「鉴权失败」覆写回「待连接」
                    reconnectNowIfReady || voiceLink == null -> "待连接"
                    else -> it.cloudStatus
                },
            )
        }
        log(
            "云端通道已保存：${if (cleanHost.isEmpty()) "(空)" else "$cleanHost:$cleanPort"}" +
                " TLS=${if (tls) "开" else "关"}" +
                " token=${if (cleanToken.isEmpty()) "无" else "${cleanToken.length} 字符"}" +
                " CA=${if (cleanCa.isEmpty()) "跟随 assets" else "${cleanCa.length} 字符"}" +
                " 系统CA=${if (trustSystemCa) "信" else "不信"}",
        )
        if (reconnectNowIfReady && session?.state == SessionState.READY) {
            startVoiceLink()
        }
    }

    /**
     * 粘贴配对串（`dshpet://pair?...`）直接配置云端通道。
     *
     * 只改能解析到的四项；手填的 CA 与「信任系统 CA」保持原样（配对串里没有它们）。
     */
    internal fun applyPairingString(raw: String): Pairing.Result =
        when (val result = Pairing.parse(raw)) {
            is Pairing.Result.Err -> {
                log("配对串解析失败：${result.reason}")
                result
            }
            is Pairing.Result.Ok -> {
                val fields = result.fields
                if (Pairing.looksLikeGlassesToken(fields.token)) {
                    log("提醒：配对串里的 token 是 32 位 hex，与眼镜凭据同形；云端 token 应更长，连不上时先核对这里")
                }
                val cloud = _ui.value.cloud
                saveCloudConfig(
                    host = fields.host,
                    port = fields.port,
                    tls = fields.tls,
                    token = fields.token,
                    caPem = cloud.caPem,
                    trustSystemCa = cloud.trustSystemCa,
                    reconnectNowIfReady = true,
                )
                result
            }
        }

    /** 手动重连云通道（改了 CA / 开关 TLS 之后不用等重连蓝牙）。 */
    fun reconnectCloud() {
        if (session?.state == SessionState.READY) {
            log("云端通道重连（用户操作）")
            startVoiceLink()
        } else {
            log("眼镜未连接，云端通道等 READY 后再连")
        }
    }

    fun refreshPairedDevices() {
        val paired = btDiscovery.getBondedDevices()
        _ui.update { current ->
            val merged = (paired + current.discoveredDevices).distinctBy { it.address.uppercase() }
                .sortedWith(compareByDescending<BluetoothDeviceEntry> { it.isBonded }.thenBy { it.name })
            current.copy(discoveredDevices = merged)
        }
    }

    fun startBluetoothScan() {
        refreshPairedDevices()
        btDiscovery.startDiscovery()
    }

    fun stopBluetoothScan() {
        btDiscovery.stopDiscovery()
    }

    fun selectDiscoveredDevice(dev: BluetoothDeviceEntry) {
        btDiscovery.stopDiscovery()
        val name = dev.name.ifEmpty { "Xiaomi AI Glasses" }
        _ui.update { it.copy(address = dev.address, deviceName = name) }
        prefs.edit().putString("address", dev.address).putString("deviceName", name).apply()
        log("已选择蓝牙设备: $name (${dev.address})")
    }

    fun log(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "[$time] $msg"
        _ui.update { it.copy(logs = (it.logs + line).takeLast(150)) }
        // 界面上的日志会被刷掉，Logcat 里留一份便于和真机时间线对齐
        android.util.Log.i("miMoe", msg)
    }

    // ----------------------------------------------------
    // 1. 系统级存活与三层重连链
    // ----------------------------------------------------

    fun setKeepConnected(enabled: Boolean) {
        _ui.update { it.copy(keepConnected = enabled) }
        prefs.edit().putBoolean("keep_connected", enabled).apply()
        if (enabled) {
            GlassesService.start(app, "keep_connected enabled")
        } else {
            GlassesService.stop(app)
        }
    }

    fun reconnectNow(reason: String = "manual") {
        if (!isReconnecting.compareAndSet(false, true)) {
            log("Reconnect already in progress, skipping ($reason)")
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                sessionLock.withLock {
                    // 拿到锁时可能排在一次 disconnect 之后：那时不该再连
                    if (isDisconnecting.get()) {
                        log("Reconnect aborted ($reason)：有断开正在进行")
                        return@withLock
                    }
                    val addr = _ui.value.address
                    // 空格与冒号由 SDK 的 open(hex) 忽略；这里先归一再判长度，报错才准
                    val tokenHex = _ui.value.tokenHex
                        .replace(" ", "")
                        .replace(":", "")
                        .trim()
                        .lowercase()
                    if (addr.isBlank() || tokenHex.length != 32) {
                        log("Cannot reconnect ($reason): missing MAC or 32-char token")
                        return@withLock
                    }
                    // 长度够但混进了非 hex 字符：SDK 会在 open() 里抛，界面却已停在 CONNECTING
                    if (!tokenHex.all { it in "0123456789abcdef" }) {
                        log("Cannot reconnect ($reason): token 不是 32 位十六进制")
                        return@withLock
                    }

                    val adapter = bluetoothAdapter ?: run {
                        log("Bluetooth not available")
                        return@withLock
                    }
                    if (!adapter.isEnabled) {
                        log("Bluetooth is OFF")
                        return@withLock
                    }

                    val device = runCatching { adapter.getRemoteDevice(addr) }.getOrElse {
                        log("Invalid Bluetooth device address: $addr")
                        return@withLock
                    }

                    // Lint 的 MissingPermission 只认显式的 SecurityException 兜底
                    val devLabel = try {
                        device.name ?: "Glasses"
                    } catch (_: SecurityException) {
                        "Glasses"
                    }

                    log("Reconnecting ($reason) -> $devLabel ($addr)...")
                    _ui.update { it.copy(connectionState = "CONNECTING", petPhase = PetPhase.SLEEPING) }

                    // 先显式停掉旧通道与计时器：换会话后 `voiceLink === created` 的身份核对
                    // 会把旧会话的迟到回调挡掉，靠回调收尾就漏关云端通道/空闲计时器了
                    stopVoiceLink()
                    stopIdleTicker()
                    session?.close()
                    session = null

                    val newSession = try {
                        GlassesSession.open(app, device, tokenHex)
                    } catch (e: IllegalArgumentException) {
                        log("Token 格式错误：${e.message}")
                        _ui.update { it.copy(connectionState = "FAILED", petPhase = PetPhase.SLEEPING) }
                        return@withLock
                    } catch (e: SecurityException) {
                        log("缺少蓝牙权限，打开会话被拒：${e.message}")
                        _ui.update { it.copy(connectionState = "FAILED", petPhase = PetPhase.SLEEPING) }
                        return@withLock
                    } catch (e: Exception) {
                        log("打开会话失败：${e.javaClass.simpleName}: ${e.message}")
                        _ui.update { it.copy(connectionState = "FAILED", petPhase = PetPhase.SLEEPING) }
                        return@withLock
                    }

                    // open 是阻塞的（秒级），期间用户完全可能已经点了断开。
                    // 不能把「关门之后」才建好的会话装上去，否则界面已 DISCONNECTED 却又连上。
                    if (isDisconnecting.get()) {
                        runCatching { newSession.close() }
                        log("断开在 open 期间到达 → 丢弃刚打开的会话")
                        return@withLock
                    }
                    session = newSession

                    // 迟到的旧会话事件不能改新会话的状态
                    newSession.addListener { event ->
                        if (session === newSession) handleGlassesEvent(event)
                    }

                    // 更新 CDM 伴随设备关联状态
                    _ui.update { it.copy(cdmAssociated = CompanionLink.isAssociated(app, addr)) }
                }
            } finally {
                isReconnecting.set(false)
            }
        }
    }

    fun disconnect() {
        // 幂等：云端 `session.end` 与用户点断开可能同时到，只收尾一次
        if (!isDisconnecting.compareAndSet(false, true)) {
            log("Disconnect already in progress, skipping")
            return
        }
        log("User initiated disconnect")
        stopIdleTicker()
        scope.launch(Dispatchers.IO) {
            try {
                // 与 reconnectNow 共用这把锁：open 与 close 不能同时在动 session
                sessionLock.withLock {
                    session?.close()
                    session = null
                    stopVoiceLink()
                    preview.stop()
                    resetSessionState()
                    _ui.update {
                        it.copy(
                            connectionState = "DISCONNECTED",
                            petPhase = PetPhase.SLEEPING,
                            stream = it.stream.copy(isStreaming = false, status = "未推流")
                        )
                    }
                }
            } finally {
                isDisconnecting.set(false)
            }
        }
    }

    /**
     * 会话没了之后的统一收尾：在途任务作废，硬件事实与「本轮会话」标志回到未知。
     *
     * 断线（用户点 / 云端 `session.end`）与 `CLOSED`/`FAILED` 都走这里 ——
     * 否则上一轮的电量、佩戴会一直挂在界面上，看着像设备还连着。
     */
    private fun resetSessionState() {
        photoJob.cancel("会话断开")
        val hadGlance = pendingGlance.getAndSet(null) != null
        glanceTimeout?.cancel()
        glanceTimeout = null
        if (hadGlance) log("会话断开：作废在途的 glance 拍照")

        forwarding = true
        droppedWhileOff = 0L
        droppedAudioChunks = 0L
        sessionSeen = false
        idleEnded = false
        lastActiveAtMs = 0L

        _ui.update {
            it.copy(
                batteryPercent = null,
                isCharging = false,
                isWearing = false,
                wearKnown = false,
                cloudStatus = if (it.cloud.configured) "已断开" else "未配置",
            )
        }
    }

    // ----------------------------------------------------
    // 2. 协议事件与 AI 具身宠物链路咬合
    // ----------------------------------------------------

    private fun handleGlassesEvent(event: GlassesEvent) {
        when (event) {
            is GlassesEvent.StateChanged -> {
                log("Session state: ${event.state}")
                _ui.update {
                    it.copy(
                        connectionState = event.state.name,
                        petPhase = if (event.state == SessionState.READY) PetPhase.STANDBY else PetPhase.SLEEPING
                    )
                }
                if (event.state == SessionState.READY) {
                    // 刚连上就开始计时：没有会话的话到点会先发一次结束帧，然后静默等唤醒
                    lastActiveAtMs = System.currentTimeMillis()
                    startVoiceLink()
                    refreshLinkCounters()
                    queryDeviceFacts()
                    startIdleTicker()
                } else {
                    stopVoiceLink()
                    stopIdleTicker()
                    if (event.state == SessionState.CLOSED || event.state == SessionState.FAILED) {
                        resetSessionState()
                    }
                }
            }
            is GlassesEvent.WearChanged -> {
                log("Wear changed: ${event.status}")
                val isWearing = event.status.isWorn
                forwarding = isWearing
                _ui.update { it.copy(isWearing = isWearing, wearKnown = true) }
                voiceLink?.sendEventJson(Wire.eventPresenceJson(isWearing))
            }
            is GlassesEvent.BatteryChanged -> {
                val status = event.status
                _ui.update {
                    it.copy(batteryPercent = status.batteryPercent, isCharging = status.isCharging)
                }
                voiceLink?.sendEventJson(Wire.eventPowerJson(status.batteryPercent, status.isCharging))
            }
            is GlassesEvent.Audio -> {
                // 设备侧的 RX 队列溢出会**静默丢块**：MASS 头里没有序号，只有 SDK 自己数。
                // 这是「说了半分钟没响应」这类问题唯一的现场证据，不能不记。
                if (event.droppedBefore > 0) {
                    droppedAudioChunks += event.droppedBefore
                    log(
                        "上行音频空洞：这块之前丢了 ${event.droppedBefore} 块" +
                            "（累计 $droppedAudioChunks 块，seq=${event.seq}）",
                    )
                }
                if (!forwarding) {
                    // 已摘下：设备可能还在推「监视级」音频，这类流只会白烧 ASR
                    droppedWhileOff += 1
                    if (droppedWhileOff % DROPPED_LOG_EVERY == 0L) {
                        log("已摘下，累计丢弃 $droppedWhileOff 帧上行音频")
                    }
                    return
                }
                // 眼镜上行音频裸流（mSBC），原样推给云端 VoiceLink
                voiceLink?.pushAudio(event.data)
                touchAudio()
                if (_ui.value.petPhase != PetPhase.SPEAKING) {
                    _ui.update { it.copy(petPhase = PetPhase.LISTENING) }
                }
            }
            is GlassesEvent.Voice -> {
                val voice = event.event
                when {
                    voice is VoiceEvent.Error && voice.isTakenOff -> {
                        // 摘下 → 暂停转发；下一次唤醒（`OpenDevice`）再恢复
                        forwarding = false
                        droppedWhileOff = 0L
                        _ui.update { it.copy(isWearing = false, wearKnown = true) }
                        val link = voiceLink
                        if (link != null && link.isV2) {
                            link.sendEventJson(Wire.eventPresenceJson(false))
                        }
                        log("已摘下 → 暂停转发上行音频（等下次唤醒）")
                    }
                    voice is VoiceEvent.OpenDevice -> {
                        forwarding = true
                        sessionSeen = true
                        touchActive()
                        log("Voice: 设备打开会话（kind=${voice.kind}）")
                    }
                    else -> log("Voice: $voice")
                }
            }
            is GlassesEvent.MisSpecEvent -> {
                // `id=30 PUBLISH_MIS_SPEC` 是「物理按键被按了一下」（短按拍照 / 长按录像），
                // 不是「招呼」手势 —— 触控板手势全在 SPP 之外（长按走 Voice `id=10`，单击走 AVRCP）。
                // 按键类型不在这条报文里（实测），区分不了，所以不上报云端：
                // 用户真正拍了照这件事由 `Image` 帧承载，那才是云端需要的信号。
                log("Key: 按键上报 ${event.misSpec.packet.size}B（不上报云端）")
            }
            is GlassesEvent.Image -> {
                val glanceId = pendingGlance.getAndSet(null)
                when {
                    // 高清流程途中用户按快门 → 相机顺手回的低清图，不能当结果上行
                    photoJob.isActive -> {
                        log("（高清流程中，忽略 SPP 低清回图 ${event.jpeg.size}B）")
                        // 如果同时还有一个 glance 在途，它等不到图了 —— 立刻告诉云端
                        if (glanceId != null) failCapture(glanceId, "busy")
                    }
                    glanceId != null -> {
                        glanceTimeout?.cancel()
                        val sent = voiceLink?.sendCaptureImage(glanceId, event.jpeg) == true
                        log("照片上行 id=$glanceId ${event.jpeg.size}B → ${if (sent) "已发" else "通道未就绪"}")
                        if (!sent) failCapture(glanceId, "failed")
                    }
                    else -> {
                        // 用户自己拍的图不属于任何请求，走 `Image` 帧（v2 里仍是这条）
                        log("收到照片 ${event.jpeg.size}B（用户自己拍的）")
                        voiceLink?.sendImage(event.jpeg)
                    }
                }
            }
            is GlassesEvent.CaptureAlertEvent -> log(
                "Alert: camera=${event.alert.cameraStatus} recorder=${event.alert.recorderStatus}",
            )
            is GlassesEvent.RecordStatusEvent -> log(
                "Record: status=${event.status.status} type=${event.status.mediaFile?.type} " +
                    "dur=${event.status.duration?.current}",
            )
            is GlassesEvent.LiveStateChanged -> {
                val live = event.state
                log("Live: code=${live.code} ${live.reason}")
                // code=1 正常开启 / 2 正常停止，其余都是失败原因（设备忙、温度高…）
                val streaming = live.code == 1
                _ui.update { it.copy(stream = it.stream.copy(isStreaming = streaming, status = live.reason)) }
            }
            is GlassesEvent.WifiP2pChanged -> log(
                "P2P: code=${event.result.code} ip=${event.result.ip}",
            )
            is GlassesEvent.WifiApChanged -> log(
                "AP: code=${event.info.code} ssid=${event.info.ssid} gw=${event.info.gateway}",
            )
            is GlassesEvent.Error -> {
                log("Glasses Error [${event.code}]: ${event.message}")
            }
            is GlassesEvent.Diagnostic -> Unit // 诊断模式才发，默认关；不刷屏
            else -> Unit
        }
    }

    // ----------------------------------------------------
    // 2.1 电量 / 佩戴：推送之外还要主动问一次
    // ----------------------------------------------------

    /**
     * `BatteryChanged` 与 `WearChanged` 都是**设备主动推**（`System id=97` / `id=79`），
     * 刚连上时设备不一定推，于是电量长期 `--`。所以 `READY` 后自己问一次：
     * `deviceStatus()` 是阻塞查询 → 必须离开主线程；佩戴走非阻塞的 `requestWearStatus()`，
     * 值由 `id=93` 回包 / `id=79` 上报带到 [GlassesEvent.WearChanged]。
     */
    private fun queryDeviceFacts() {
        val s = session ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { s.deviceStatus() }
                .onSuccess { result ->
                    if (result is QueryResult.Ok) {
                        val status = result.value
                        log("deviceStatus=${status.batteryPercent}% ${if (status.isCharging) "充电中" else "未充电"}")
                        _ui.update {
                            it.copy(
                                batteryPercent = status.batteryPercent,
                                isCharging = status.isCharging,
                            )
                        }
                        voiceLink?.sendEventJson(
                            Wire.eventPowerJson(status.batteryPercent, status.isCharging),
                        )
                    } else {
                        log("deviceStatus 查询失败：${(result as? QueryResult.Failed)?.reason}")
                    }
                }
                .onFailure { log("deviceStatus 异常：${it.javaClass.simpleName}: ${it.message}") }
        }
        runCatching { s.requestWearStatus() }
            .onFailure { log("requestWearStatus 异常：${it.message}") }
    }

    // ----------------------------------------------------
    // 2.2 空闲结束会话（原仪表盘的 8 s 规则）
    // ----------------------------------------------------

    private fun startIdleTicker() {
        if (idleTicker?.isActive == true) return
        idleTicker = scope.launch {
            while (isActive) {
                delay(IDLE_TICK_MS)
                checkIdle()
            }
        }
    }

    private fun stopIdleTicker() {
        idleTicker?.cancel()
        idleTicker = null
    }

    /**
     * 一轮说完就发结束帧，让眼镜回待机。
     *
     * 为什么必须做：参考实现是「一次长按 = 一次会话」。只要 App 还连着，眼镜就一直停在
     * 「会话中」—— 灯一直闪、固件不进低功耗。载荷必须是六字段全量（`endVoiceSession()`
     * 就是这么造的）；只写 `f1` 发出去毫无效果。
     */
    private fun checkIdle() {
        val s = session ?: return
        if (idleEnded || !sessionSeen) return
        // 等快门、云端还在播报：都算「有动静」，关不得
        if (photoJob.isActive || voiceLink?.isSpeaking == true) {
            lastActiveAtMs = System.currentTimeMillis()
            return
        }
        val quietMs = System.currentTimeMillis() - lastActiveAtMs
        if (quietMs < SESSION_IDLE_MS) return
        idleEnded = true
        sessionSeen = false
        // 采集停了，界面不能继续停在「正在倾听...」
        if (_ui.value.petPhase == PetPhase.LISTENING) {
            _ui.update { it.copy(petPhase = PetPhase.STANDBY) }
        }
        scope.launch(Dispatchers.IO) {
            runCatching { s.endVoiceSession() }
                .onSuccess { log("空闲 ${quietMs / 1000} s → 结束会话（f1=0），让眼镜回待机：$it") }
                .onFailure { log("结束会话失败：${it.message}") }
        }
    }

    /** 真人或云端的动静：清掉空闲计时，并允许「下轮再关一次」 */
    private fun touchActive() {
        lastActiveAtMs = System.currentTimeMillis()
        idleEnded = false
    }

    /**
     * 音频帧算「有动静」，但只算**会话还开着的时候**。
     *
     * 会话已被结束后设备若还在推流，不能再拿它重新计时 —— 否则每 8 s 一帧 `f1=0` 刷满日志。
     */
    private fun touchAudio() {
        if (idleEnded) return
        lastActiveAtMs = System.currentTimeMillis()
    }

    // ----------------------------------------------------
    // 2.3 云端通道与 v2 原语
    // ----------------------------------------------------

    private fun startVoiceLink() {
        stopVoiceLink()
        val cloud = _ui.value.cloud
        if (cloud.host.isBlank()) {
            log("云端通道未配置（设置 → 云端通道），本次只做本地设备控制")
            _ui.update { it.copy(cloudStatus = "未配置") }
            return
        }
        val devId = _ui.value.address.ifEmpty { "glasses-device" }

        log(
            "Connecting to dsh-pet cloud: ${cloud.host}:${cloud.port} " +
                "(TLS: ${cloud.tls}, token: ${if (cloud.token.isEmpty()) "无" else "${cloud.token.length} 字符"})...",
        )
        // `created` 在构造期间还没赋值，但回调最早也要 `start()` 之后才会来 —— 所有回调都拿它做身份核对，
        // 这样上一代 VoiceLink 的迟到回调（断线重连、关闭时排队的）不会改到新通道的状态。
        lateinit var created: VoiceLink
        created = VoiceLink(
            context = app,
            host = cloud.host,
            port = cloud.port,
            token = cloud.token,
            deviceId = devId,
            useTls = cloud.tls,
            caPem = cloud.caPem,
            trustSystemCa = cloud.trustSystemCa,
            log = { line -> log("Cloud: $line") },
            onV2Ready = { if (voiceLink === created) pushInitialV2State() },
            onLinkState = { state -> if (voiceLink === created) _ui.update { it.copy(cloudStatus = state) } },
            onControl = { cmd ->
                // 必须离开读线程：这条回调在读循环里同步调用，堵住它就堵住下行 PCM / Pong。
                // 身份核对放进来再查一次：排队期间通道可能已经被换掉。
                cloudCommands.execute { if (voiceLink === created) handleCloudControl(cmd) }
            },
            onCall = { json ->
                cloudCommands.execute { if (voiceLink === created) handleCloudCall(json) }
            },
            onSpeaking = { isSpeaking ->
                if (voiceLink === created) {
                    if (isSpeaking) {
                        sessionSeen = true
                        touchActive()
                    }
                    _ui.update {
                        it.copy(petPhase = if (isSpeaking) PetPhase.SPEAKING else PetPhase.STANDBY)
                    }
                    // 内侧指示灯跟着云端播报走（阻塞下发，丢 IO）
                    setAssistantSpeaking(isSpeaking)
                }
            },
            onPlayed = { if (voiceLink === created) created.sendEventJson(Wire.eventPlayedJson()) },
            onClosed = { reason ->
                if (voiceLink === created) {
                    log("Cloud disconnected: $reason")
                    // 只在眼镜仍 READY 时回到待机；蓝牙已断（SLEEPING）就别覆盖
                    if (session?.state == SessionState.READY) {
                        _ui.update { it.copy(petPhase = PetPhase.STANDBY) }
                    }
                }
            }
        )
        voiceLink = created
        created.start()
    }

    private fun stopVoiceLink() {
        val link = voiceLink ?: return
        // 先清引用再 close：close 会同步触发 onClosed，那时 voiceLink 已不是它，回调被身份核对挡掉，
        // 不会把「蓝牙断开 → SLEEPING」改回 STANDBY
        voiceLink = null
        link.close()
    }

    /**
     * v2 协商完成：把握手前就拿到的事实补发一次。
     *
     * 设备可能在 `Welcome` 之前就推过佩戴 / 电量，那时 `sendEventJson` 还没协商完（直接返回
     * false）；不补发，云端就会一直以为「未知」。
     */
    private fun pushInitialV2State() {
        val link = voiceLink ?: return
        val state = _ui.value
        if (state.wearKnown) {
            link.sendEventJson(Wire.eventPresenceJson(state.isWearing))
        }
        val percent = state.batteryPercent
        if (percent != null) {
            link.sendEventJson(Wire.eventPowerJson(percent, state.isCharging))
        }
    }

    /**
     * 内侧指示灯的目标状态（合并式）。
     *
     * `syncVoiceStatus` 是阻塞下发，而亮/灭可能连续到达（播报一开始就被打断）。
     * 以前每次亮灭各起一个协程，慢的 `tts=1` 可以盖住已经发出的 `tts=0`，灯就一直亮着。
     * 合并通道只保留**最新目标值** + 单消费者按下发顺序执行，最终状态一定等于最后一次意图。
     */
    private val indicatorTarget = kotlinx.coroutines.channels.Channel<Boolean>(
        kotlinx.coroutines.channels.Channel.CONFLATED,
    )

    private fun startIndicatorWorker() {
        scope.launch(Dispatchers.IO) {
            for (speaking in indicatorTarget) {
                val s = session ?: continue
                runCatching {
                    s.syncVoiceStatus(voice = 1, tts = if (speaking) 1 else 0, operating = 2)
                }.onSuccess { result ->
                    if (result is SendResult.Rejected) {
                        log("指示灯下发被拒：${result.code} ${result.reason}")
                    }
                }.onFailure {
                    log("指示灯下发异常：${it.javaClass.simpleName}: ${it.message}")
                }
            }
        }
    }

    /**
     * 云端播报状态 → 眼镜内侧指示灯（`Voice id=5` 的 `tts` 字段）。
     *
     * 真机实测：`tts=1` 常亮、`tts=0` 回到闪烁；没有活跃会话时这条帧不动灯。
     * 下发是阻塞的，所以丢给 [indicatorTarget] 的单消费者；会话没了就什么都不做。
     */
    private fun setAssistantSpeaking(speaking: Boolean) {
        if (session == null) return
        indicatorTarget.trySend(speaking)
    }

    /**
     * v2：云端下发 `DeviceCall`。这里只做**原语 → 设备**的翻译，一个 op 一个分支。
     *
     * 幂等约定（云端可能重发、可能迟到）：
     * - `audio.stop` 空转（清空队列本身幂等）
     * - `listen.stop` / `session.end` 重复到达只当一次（`idleEnded` / 连接态兜底）
     * - `capture` 单飞：已有在途就回 `busy`，绝不开第二条 P2P
     * - `capture.cancel` 带 id 核对，过期取消不会掐掉新请求
     */
    private fun handleCloudCall(json: String) {
        val call = runCatching { JSONObject(json) }.getOrElse {
            log("Cloud Call 解析失败：${it.message}")
            return
        }
        val op = call.optString("op")
        log("Cloud Call: $op")
        when (op) {
            "audio.stop" -> voiceLink?.stopPlayback()

            "listen.stop" -> stopCapture("云端 listen.stop")

            "session.end" -> disconnect()

            "listen.start" -> {
                // 云端主动开麦：先恢复转发、记「会话已开始」，否则唤醒后头几十毫秒的音频会被当摘下丢掉
                forwarding = true
                sessionSeen = true
                touchActive()
                val txn = UUID.randomUUID().toString().replace("-", "")
                val result = session?.requestWakeUp(txn)
                log("listen.start → requestWakeUp=$result")
                if (result == null) log("listen.start 失败：无会话")
            }

            "capture" -> {
                val id = call.optString("id").ifEmpty { UUID.randomUUID().toString() }
                val intent = call.optString("intent", "glance")
                val deadline = call.optLong("deadlineMs", CAPTURE_DEADLINE_MS)
                startCapture(id, intent, deadline)
            }

            "capture.cancel" -> {
                val id = call.optString("id")
                photoJob.cancel("云端 capture.cancel", id.takeIf { it.isNotEmpty() })
                if (pendingGlance.compareAndSet(id, null)) {
                    glanceTimeout?.cancel()
                    log("已取消 glance 拍照 $id")
                }
            }

            else -> log("未知 Call op：$op（忽略，不猜语义）")
        }
    }

    /**
     * 下行控制串。云端只在握手期用它说鉴权失败（业务原语全走 `handleCloudCall`），
     * 这里只保留鉴权分支；别的串记一行日志即可。
     */
    private fun handleCloudControl(cmd: String) {
        if (cmd.startsWith("auth_")) {
            log("云端拒绝鉴权（$cmd）：token 不对或已过期，检查「云端通道」里的 token 后重连")
            _ui.update { it.copy(cloudStatus = "鉴权失败") }
        } else {
            log("Cloud control（未识别）：$cmd")
        }
    }

    /** 本地探针发起的拍照：云端没给请求 id，自己生成一个短 id 便于日志对齐。 */
    private fun probeCaptureId(): String = "probe-" + UUID.randomUUID().toString().take(8)

    /**
     * `listen.stop`：只停采集，**不断会话** —— 告别语还得靠它播完。
     *
     * 幂等：云端可能重发；`idleEnded` 已经为真就说明这一轮停过了，重复的只记一行。
     */
    private fun stopCapture(why: String) {
        val s = session ?: return
        if (idleEnded) {
            log("$why：这一轮已经停过采集，忽略重复请求")
            return
        }
        sessionSeen = false
        idleEnded = true
        if (_ui.value.petPhase == PetPhase.LISTENING) {
            _ui.update { it.copy(petPhase = PetPhase.STANDBY) }
        }
        scope.launch(Dispatchers.IO) {
            runCatching { s.endVoiceSession() }
                .onSuccess { log("$why → 停止采集：$it") }
                .onFailure { log("$why 失败：${it.message}") }
        }
    }

    /**
     * `capture{id,intent}`。
     *
     * 幂等（云端可能重发同一 id）：
     * - **同一 id 再来一次 → 直接忽略**（at-most-once，不能再回 `failed`）
     * - 另一个 id 在途 → 回 `busy`，绝不开第二条 P2P
     * - `detail` 交给 [PhotoJob] 的单飞判断；它记着当前 id，所以能区分「重复」与「撞车」
     */
    private fun startCapture(id: String, intent: String, deadlineMs: Long) {
        val s = session ?: run {
            failCapture(id, "busy")
            return
        }
        touchActive()
        if (intent == "detail") {
            if (photoJob.isActive) {
                if (photoJob.captureId == id) log("重复的 capture 请求（id=$id），忽略")
                else failCapture(id, "busy")
                return
            }
            // 高清要等用户按快门，走原来那套相位机。
            // `deadlineMs` 必须传下去：云端 40 s 就判超时，不传的话这边会按 70 s 爬。
            if (!photoJob.start(s, id, budgetMs = deadlineMs)) failCapture(id, "busy")
            return
        }
        // glance：SPP 直出，一张就走
        val inFlight = pendingGlance.get()
        if (inFlight == id) {
            log("重复的 capture 请求（id=$id），忽略")
            return
        }
        if (!pendingGlance.compareAndSet(null, id)) {
            failCapture(id, "busy")
            return
        }
        val result = s.capturePhoto()
        log("capture(glance) id=$id → $result")
        if (result is io.github.slchy.glasses2grok.sdk.SendResult.Rejected) {
            pendingGlance.compareAndSet(id, null)
            failCapture(id, "busy")
            return
        }
        glanceTimeout?.cancel()
        glanceTimeout = scope.launch {
            delay(deadlineMs.coerceIn(1_000, 60_000))
            if (pendingGlance.compareAndSet(id, null)) {
                log("glance 拍照超时 id=$id")
                failCapture(id, "timeout")
            }
        }
    }

    private fun failCapture(id: String, code: String) {
        if (id.isEmpty()) return
        val sent = voiceLink?.sendEventJson(Wire.eventCaptureFailedJson(id, code, failSay(code))) == true
        log("capture.failed id=$id code=$code${if (sent) "" else "（通道未就绪）"}")
    }


    /** 链路计数是阻塞查询：永远丢 IO，界面点「刷新计数」不会卡主线程。 */
    fun refreshLinkCounters() {
        val s = session ?: return
        scope.launch(Dispatchers.IO) {
            val counters = runCatching { s.linkCounters() }.getOrElse {
                log("linkCounters 异常：${it.javaClass.simpleName}: ${it.message}")
                return@launch
            }
            _ui.update {
                it.copy(
                    txPackets = counters.txFrames,
                    rxPackets = counters.rxFrames,
                    crcErrors = counters.nakSent
                )
            }
        }
    }

    // ----------------------------------------------------
    // 3. 直播推流功能面 (RTMP + SurfaceView)
    // ----------------------------------------------------

    fun setPreviewSurface(surface: Surface?) {
        preview.setSurface(surface)
    }

    fun startLiveStream(url: String? = null, res: Int = 2, fps: Int = 30) {
        val s = session ?: run {
            log("Cannot start live stream: Glasses session not connected")
            return
        }
        val targetUrl = url ?: _ui.value.stream.url

        val rEnum = when (res) {
            1 -> LiveStreaming.Resolution.P480
            3 -> LiveStreaming.Resolution.P1080
            else -> LiveStreaming.Resolution.P720
        }
        val fEnum = when (fps) {
            15 -> LiveStreaming.FrameRate.FPS15
            24 -> LiveStreaming.FrameRate.FPS24
            else -> LiveStreaming.FrameRate.FPS30
        }

        scope.launch(Dispatchers.IO) {
            log("Starting local RTMP receiver & command glasses to push: $targetUrl")
            // 监听没起来就别让眼镜推：否则它只会回一条 RTMP 连接失败，白等一轮超时
            val started = preview.start()
            if (!started) {
                val reason = _ui.value.stream.preview.error ?: "本地 RTMP 监听失败"
                log("Live stream aborted：$reason")
                _ui.update { it.copy(stream = it.stream.copy(isStreaming = false, status = reason)) }
                return@launch
            }

            s.startLive(
                url = targetUrl,
                resolution = rEnum,
                fps = fEnum,
                streamMode = LiveStreaming.StreamMode.AUTO,
                mode = LiveStreaming.Mode.HOTSPOT
            )

            _ui.update {
                it.copy(
                    stream = it.stream.copy(
                        isStreaming = true,
                        url = targetUrl,
                        resolution = res,
                        fps = fps,
                        status = "推流中: $targetUrl"
                    )
                )
            }
        }
    }

    fun stopLiveStream() {
        session?.stopLive()
        preview.stop()
        log("Live stream stopped")
        _ui.update {
            it.copy(stream = it.stream.copy(isStreaming = false, status = "已停止"))
        }
    }

    /** 刷新「手机在眼镜热点里的地址」：枚举网卡是阻塞调用，丢 IO。 */
    fun refreshPhoneIps() {
        scope.launch(Dispatchers.IO) {
            val ips = LivePreview.addresses()
            _ui.update { it.copy(stream = it.stream.copy(phoneIps = ips)) }
        }
    }

    // ----------------------------------------------------
    // 4. Wi-Fi Direct 相册高速拉取 (MediaSync)
    // ----------------------------------------------------

    fun syncMedia() {
        val s = session ?: run {
            log("Cannot sync: Glasses session not connected")
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            log("MediaSync requires Android 10+ (API 29)")
            return
        }
        // 高清照已经在用 Wi-Fi Direct：再建一个 P2P 组会把两条链路都搅乱
        if (photoJob.isActive) {
            log("高清拍照正在使用 Wi-Fi Direct，请稍后再同步相册")
            _ui.update {
                it.copy(media = it.media.copy(syncStatus = "高清拍照占用 Wi-Fi Direct，稍后再试"))
            }
            return
        }
        if (!isSyncingMedia.compareAndSet(false, true)) {
            log("相册同步已在进行中，忽略重复请求")
            _ui.update { it.copy(media = it.media.copy(syncStatus = "同步已在进行中")) }
            return
        }

        scope.launch(Dispatchers.IO) {
            _ui.update {
                it.copy(
                    media = it.media.copy(
                        isSyncing = true,
                        syncStatus = "创建 P2P 组中...",
                        syncProgress = 0f
                    )
                )
            }
            val mediaSync = runCatching { MediaSync(app) }.getOrElse {
                log("Wi-Fi Direct init failed: ${it.message}")
                _ui.update { u ->
                    u.copy(media = u.media.copy(isSyncing = false, syncStatus = "Wi-Fi Direct 不可用"))
                }
                isSyncingMedia.set(false)
                return@launch
            }

            try {
                val group = mediaSync.createGroup()
                log("Wi-Fi Direct group created: ${group.ssid}")
                _ui.update { it.copy(media = it.media.copy(syncStatus = "指令眼镜连接 Wi-Fi Direct...")) }

                // 通知眼镜接入自建 P2P 组；进不去就别猜 IP —— 空拉一轮只会更迷惑
                val waitResult = s.enableWifiP2pGcAndWait(
                    group.ssid,
                    group.password,
                    group.frequency,
                    timeoutMs = 12_000,
                )
                if (waitResult !is QueryResult.Ok || !waitResult.value.isOk || waitResult.value.ip.isEmpty()) {
                    throw IllegalStateException("眼镜加入 P2P 失败：$waitResult")
                }
                val glassesIp = waitResult.value.ip

                log("Glasses joined P2P at $glassesIp. Fetching media list...")
                _ui.update { it.copy(media = it.media.copy(syncStatus = "读取眼镜媒体清单...")) }

                val remoteFiles = MediaSync.listFiles(glassesIp)
                log("Found ${remoteFiles.size} media files on glasses")

                val localDir = File(app.getExternalFilesDir(null), "glasses_media").apply { mkdirs() }

                // 先把「要下哪些」定下来：进度要按**字节**算，就得先知道总字节数。
                // 只按条目序号走会让 200 MB 视频和 1 MB 照片等权，进度条看着一直在动、
                // 实际卡在大文件上。
                data class Pending(val file: MediaSync.RemoteFile, val name: String, val target: File)

                val pending = remoteFiles.mapNotNull { item ->
                    val pick = if (item.plain) item to item.name else {
                        val children = MediaSync.listFolder(glassesIp, item)
                        MediaSync.pickFromFolder(item, children)
                    } ?: return@mapNotNull null
                    val (fileToDownload, finalName) = pick
                    val target = File(localDir, finalName)
                    if (target.exists()) null else Pending(fileToDownload, finalName, target)
                }
                val totalBytes = pending.sumOf { it.file.size }.coerceAtLeast(1L)
                var doneBytes = 0L
                var lastPercent = -1

                pending.forEachIndexed { idx, p ->
                    _ui.update {
                        it.copy(
                            media = it.media.copy(
                                syncStatus = "下载 [${idx + 1}/${pending.size}] ${p.name}",
                                syncProgress = (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f),
                            )
                        )
                    }
                    MediaSync.download(glassesIp, p.file, p.target) { bytes ->
                        val overall = ((doneBytes + bytes).toFloat() / totalBytes).coerceIn(0f, 1f)
                        // 每个 64 KB 块都写一次 StateFlow 会让 Compose 白重组几千次，
                        // 只在整百分比变化时推一次。
                        val percent = (overall * 100).toInt()
                        if (percent != lastPercent) {
                            lastPercent = percent
                            _ui.update { it.copy(media = it.media.copy(syncProgress = overall)) }
                        }
                    }
                    doneBytes += p.file.size
                    // 存进手机系统相册。
                    //
                    // **双份是有意的**：app 目录那份是稳定的本地路径，`loadLocalMedia()` 与
                    // 播放/预览直接读它，不需要 MediaStore 的 content URI 与读媒体权限；
                    // MediaStore 那份是给用户在系统相册里看到的。去掉任一份都要改
                    // 「相册页怎么列出/打开文件」，不是这次的范围。
                    // 代价是大视频占两份空间 —— 真要省，改成只存 MediaStore 并让相册页查它。
                    p.target.inputStream().use { input ->
                        mediaSync.saveToGallery(p.name, p.file.fileAdded, input)
                    }
                }

                val downloaded = pending.size
                log("Media sync completed: $downloaded new items")
                _ui.update {
                    it.copy(
                        media = it.media.copy(
                            isSyncing = false,
                            syncProgress = 1f,
                            syncStatus = "同步完成，新增 $downloaded 项",
                        )
                    )
                }
                loadLocalMedia()

            } catch (e: Exception) {
                log("Media sync error: ${e.message}")
                _ui.update { it.copy(media = it.media.copy(isSyncing = false, syncStatus = "同步失败: ${e.message}")) }
            } finally {
                mediaSync.removeGroup()
                mediaSync.close()
                isSyncingMedia.set(false)
            }
        }
    }

    private fun loadLocalMedia() {
        scope.launch(Dispatchers.IO) {
            val dir = File(app.getExternalFilesDir(null), "glasses_media").apply { mkdirs() }
            val list = dir.listFiles()?.mapNotNull { f ->
                if (f.isFile) {
                    val name = f.name
                    MediaItem(
                        id = f.absolutePath,
                        name = name,
                        file = f,
                        isVideo = name.endsWith(".mp4", true),
                        isAudio = name.endsWith(".ogg", true),
                        size = f.length(),
                        timestamp = f.lastModified()
                    )
                } else null
            }?.sortedByDescending { it.timestamp } ?: emptyList()

            _ui.update { it.copy(media = it.media.copy(items = list)) }
        }
    }

    // ----------------------------------------------------
    // 5. 鉴权：账号登录与手动输入 Token
    // ----------------------------------------------------

    fun loginXiaomi(user: String, pass: String) {
        scope.launch(Dispatchers.IO) {
            _ui.update { it.copy(auth = it.auth.copy(isLoading = true, error = null)) }
            try {
                when (val result = authManager.login(user, pass)) {
                    is LoginResult.Done -> {
                        val creds = authManager.fetchGlasses(result.auth)
                        applyFetchedCredentials(user, creds)
                    }
                    is LoginResult.NeedsCode -> {
                        if (!result.email && !result.sms) {
                            _ui.update {
                                it.copy(
                                    auth = it.auth.copy(
                                        isLoading = false,
                                        error = "账号需要二次验证，但服务端未返回可用的短信或邮箱方式",
                                    ),
                                )
                            }
                            return@launch
                        }
                        val viaEmail = !result.sms && result.email
                        authManager.requestChallengeCode(viaEmail = viaEmail)
                        _ui.update {
                            it.copy(
                                auth = it.auth.copy(
                                    isLoading = false,
                                    is2FaRequired = true,
                                    username = user,
                                    challengeEmailAvailable = result.email,
                                    challengeSmsAvailable = result.sms,
                                    challengeViaEmail = viaEmail,
                                    error = null,
                                ),
                            )
                        }
                    }
                }
            } catch (e: AuthException) {
                log("Xiaomi 登录失败：${e.kind}")
                _ui.update { it.copy(auth = it.auth.copy(isLoading = false, error = formatAuthError(e))) }
            } catch (e: Exception) {
                log("Xiaomi 登录异常：${e.javaClass.simpleName}: ${e.message}")
                _ui.update {
                    it.copy(
                        auth = it.auth.copy(
                            isLoading = false,
                            error = e.message ?: "登录失败，请稍后重试",
                        ),
                    )
                }
            }
        }
    }

    fun requestXiaomi2FaCode(viaEmail: Boolean) {
        scope.launch(Dispatchers.IO) {
            _ui.update { it.copy(auth = it.auth.copy(isLoading = true, error = null)) }
            try {
                authManager.requestChallengeCode(viaEmail = viaEmail)
                _ui.update {
                    it.copy(auth = it.auth.copy(challengeViaEmail = viaEmail, isLoading = false))
                }
            } catch (e: AuthException) {
                log("Xiaomi 验证码发送失败：${e.kind}")
                _ui.update { it.copy(auth = it.auth.copy(isLoading = false, error = formatAuthError(e))) }
            } catch (e: Exception) {
                log("Xiaomi 验证码发送异常：${e.javaClass.simpleName}: ${e.message}")
                _ui.update {
                    it.copy(
                        auth = it.auth.copy(
                            isLoading = false,
                            error = e.message ?: "验证码发送失败，请稍后重试",
                        ),
                    )
                }
            }
        }
    }

    fun submitXiaomi2Fa(code: String, viaEmail: Boolean) {
        scope.launch(Dispatchers.IO) {
            _ui.update { it.copy(auth = it.auth.copy(isLoading = true, error = null)) }
            try {
                val auth = authManager.verifyChallengeCode(code = code, viaEmail = viaEmail)
                val creds = authManager.fetchGlasses(auth)
                applyFetchedCredentials(_ui.value.auth.username, creds)
            } catch (e: AuthException) {
                log("Xiaomi 二次验证失败：${e.kind}")
                _ui.update { it.copy(auth = it.auth.copy(isLoading = false, error = formatAuthError(e))) }
            } catch (e: Exception) {
                log("Xiaomi 二次验证异常：${e.javaClass.simpleName}: ${e.message}")
                _ui.update {
                    it.copy(
                        auth = it.auth.copy(
                            isLoading = false,
                            error = e.message ?: "验证失败，请稍后重试",
                        ),
                    )
                }
            }
        }
    }

    fun logoutXiaomi() {
        authManager.logout()
        _ui.update { it.copy(auth = AuthUiState()) }
        log("已退出小米账号并清理会话 Cookie")
    }

    /**
     * 登录/二次验证成功后的统一收尾。
     *
     * 没找到可用眼镜时保留 `error`：弹窗要留在原地提示，不能静默关掉。
     */
    private fun applyFetchedCredentials(username: String?, creds: List<GlassesCredential>) {
        val glasses = creds.firstOrNull { it.hasValidToken }
        if (glasses == null) {
            log("登录成功，但账号下未找到含有效 encrypt_key 的已绑定眼镜（返回 ${creds.size} 条）")
            _ui.update {
                it.copy(
                    auth = it.auth.copy(
                        isLoggedIn = true,
                        username = username,
                        devices = creds,
                        isLoading = false,
                        is2FaRequired = false,
                        error = "账号下未找到已绑定的眼镜设备（或缺少有效 encrypt_key）",
                    ),
                )
            }
            return
        }
        log("Found bound glasses: ${glasses.name} (${glasses.mac})")
        setCredentials(glasses.mac, glasses.tokenHex, glasses.name.ifEmpty { "Xiaomi AI Glasses" })
        _ui.update {
            it.copy(
                auth = it.auth.copy(
                    isLoggedIn = true,
                    username = username,
                    devices = creds,
                    isLoading = false,
                    is2FaRequired = false,
                    error = null,
                ),
            )
        }
    }

    private fun formatAuthError(e: AuthException): String = when (e.kind) {
        AuthErrorKind.AUTH_REJECTED -> e.message ?: "账号或密码不正确"
        AuthErrorKind.CHALLENGE_REQUIRED -> e.message ?: "需要二次验证"
        AuthErrorKind.NETWORK -> e.message ?: "网络请求失败，请检查网络后重试"
        AuthErrorKind.DECRYPT_FAILED -> "响应解密失败（未重试），请核对接口协议或稍后再试"
        AuthErrorKind.NO_DEVICE -> e.message ?: "账号下未找到已绑定的眼镜设备"
    }

    /**
     * 手动落一对眼镜凭据。
     *
     * `tokenHex` 允许带空格 / 冒号（扫码或从别处粘来常见这种写法），统一剥掉再存。
     * 设备名优先用参数，其次用扫描结果里同 MAC 的那条；都没有就保持原值。
     */
    fun setCredentials(mac: String, tokenHex: String, deviceName: String? = null) {
        val cleanMac = mac.trim().uppercase()
        val cleanToken = tokenHex.replace(" ", "").replace(":", "").trim().lowercase()
        val resolvedName = deviceName?.trim()?.takeIf { it.isNotEmpty() }
            ?: _ui.value.discoveredDevices
                .firstOrNull { it.address.equals(cleanMac, ignoreCase = true) }
                ?.name
                ?.takeIf { it.isNotEmpty() }

        val editor = prefs.edit()
            .putString("address", cleanMac)
            .putString("tokenHex", cleanToken)
        if (resolvedName != null) editor.putString("deviceName", resolvedName)
        editor.apply()

        _ui.update {
            it.copy(
                address = cleanMac,
                tokenHex = cleanToken,
                deviceName = resolvedName ?: it.deviceName,
                cdmAssociated = CompanionLink.isAssociated(app, cleanMac),
            )
        }
        log("Credentials updated: MAC=$cleanMac, Token=${cleanToken.take(4)}...(len=${cleanToken.length})")
        reconnectNow("credentials updated")
    }

    /** 清空日志（设置页与探针面板共用）。 */
    fun clearLogs() {
        _ui.update { it.copy(logs = emptyList()) }
    }

    // ----------------------------------------------------
    // 6. 探针面板（没有 UI 入口，只有 Intent 传参才出现）
    // ----------------------------------------------------

    /**
     * 探针：把 SDK 的每个 verb 单独打到真机上。
     *
     * 与旧 `MainActivity` 的能力面板同源 —— 那套按钮逐条验证过这些命令，这里只是把
     * 「按钮 → verb」的映射搬进 controller，界面由 `ProbeScreen` 按现有契约渲染。
     * **所有阻塞查询一律丢 IO 线程**（主线程调用会直接抛 `IllegalStateException`）。
     */
    fun runProbe(action: ProbeAction) {
        when (action) {
            ProbeAction.ClearLogs -> {
                clearLogs()
                return
            }
            ProbeAction.P2pAlbum -> {
                syncMedia()
                return
            }
            ProbeAction.VolumeUp -> {
                volumeStep(+10)
                return
            }
            ProbeAction.VolumeDown -> {
                volumeStep(-10)
                return
            }
            ProbeAction.Capture -> {
                startCapture(probeCaptureId(), "glance", CAPTURE_DEADLINE_MS)
                return
            }
            else -> Unit
        }

        val s = session ?: run {
            log("未连接：先点「立即连接」")
            return
        }
        log("Probe: ${action.label}")
        scope.launch(Dispatchers.IO) {
            runCatching {
                val result: Any? = when (action) {
                    ProbeAction.DeviceInfo -> s.deviceInfo()
                    ProbeAction.DeviceStatus -> s.deviceStatus()
                    ProbeAction.SystemSetting -> s.systemSetting()
                    ProbeAction.SyncTime -> s.syncTime()
                    ProbeAction.ReportData -> s.requestReportDataAndWait()
                    ProbeAction.WearStatus -> s.wearStatus()
                    ProbeAction.EndVoice -> s.endVoiceSession()
                    ProbeAction.RecordStatus -> s.recordStatus()
                    ProbeAction.RecordStart -> s.startRecording()
                    ProbeAction.RecordStop -> s.stopRecording()
                    ProbeAction.MediaSummary -> s.mediaSummary()
                    ProbeAction.MediaList -> s.listMedia()
                    ProbeAction.VoiceSync -> s.syncVoiceStatus()
                    ProbeAction.WakeUp -> s.requestWakeUp(UUID.randomUUID().toString().replace("-", ""))
                    ProbeAction.MusicSingle -> s.setMusicControl(MusicControlTap.SINGLE)
                    ProbeAction.MusicDouble -> s.setMusicControl(MusicControlTap.DOUBLE)
                    ProbeAction.ShootMode -> s.setShootingMode(ShootingMode.SHORT_PRESS_PHOTO)
                    ProbeAction.RecordGesture -> s.setRecordControl(RecordGesture.DOUBLE_TAP)
                    ProbeAction.WakeOn -> s.setVoiceWakeup(true)
                    ProbeAction.WakeOff -> s.setVoiceWakeup(false)
                    ProbeAction.WifiConfig -> s.wifiConfig()
                    ProbeAction.ApOn -> s.enableWifiApAndWait()
                    ProbeAction.ApOff -> s.disableWifiAp("", "", "")
                    else -> "n/a"
                }
                log("Probe ${action.label} → $result")
            }.onFailure {
                log("Probe ${action.label} 失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /** 音量走 `AudioManager`，AVRCP 由系统处理（眼镜是 A2DP 设备）。 */
    private fun volumeStep(deltaPercent: Int) {
        val vol = io.github.slchy.glasses2grok.sdk.AudioVolume(app)
        val before = vol.getPercent()
        val target = (before + deltaPercent).coerceIn(0, 100)
        val ok = vol.setPercent(target)
        log("音量 $before% → 目标 $target%（ok=$ok，实际 ${vol.getPercent()}%）")
    }

    // `instance` 是长生命周期单例，但内部只持有 applicationContext（见 `get()`），不是泄漏
    @SuppressLint("StaticFieldLeak")
    companion object {
        @Volatile
        private var instance: GlassesController? = null

        fun get(context: Context): GlassesController =
            instance ?: synchronized(this) {
                instance ?: GlassesController(context.applicationContext).also { instance = it }
            }

        // —— 云端通道（用户手填，见「设置 → 云端通道」）——
        private const val KEY_CLOUD_HOST = "cloud_host"
        private const val KEY_CLOUD_PORT = "cloud_port"
        private const val KEY_CLOUD_TLS = "cloud_tls"

        /** 云端自己的 token，**不是**眼镜的 32 位 hex：两者用途不同，云端拒绝复用 */
        private const val KEY_CLOUD_TOKEN = "cloud_token"

        /** 手填的 CA（PEM）。非空时优先于 `assets/local-ca.pem` */
        private const val KEY_CLOUD_CA = "cloud_ca"

        /** 没有自签 CA 时是否回落到系统信任库（正式证书场景才开） */
        private const val KEY_CLOUD_TRUST_SYSTEM_CA = "cloud_trust_system_ca"

        private const val DEFAULT_CLOUD_HOST = ""
        private const val DEFAULT_CLOUD_PORT = 8766

        /** 一轮说完多久没动静就让眼镜回待机。参考实现是 6 s，这里留点余量给追问 */
        private const val SESSION_IDLE_MS = 8_000L
        private const val IDLE_TICK_MS = 1_000L

        /** 摘下期间每丢这么多帧记一行（一帧 75 ms，100 帧约 7.5 s），免得刷屏 */
        private const val DROPPED_LOG_EVERY = 100L

        /** v2 `capture.deadlineMs` 的缺省值（云端不传时用） */
        private const val CAPTURE_DEADLINE_MS = 12_000L

        /** 高清要等用户按快门时，请云端念的一句 */
        private const val WAITING_SAY = "好，请按一下眼镜上的快门，我等着。"

        /** 设备给的失败原因 → v2 的 5 个失败码之一（`cancelled`/`busy`/`timeout`/`failed`） */
        private fun failCode(reason: String): String = when (reason) {
            "cancelled" -> "cancelled"
            "busy" -> "busy"
            "no_shutter", "no_arm", "timeout" -> "timeout"
            else -> "failed"
        }

        /**
         * 失败原因 → 一句人话（进 `capture.failed.say`）。
         *
         * 同时吃 v2 的失败码与设备侧的具体原因：码是给判定用的，原因是给用户听的。
         */
        private fun failSay(codeOrReason: String): String = when (codeOrReason) {
            "no_shutter" -> "相册里没有新照片，需要先按一下眼镜上的快门，然后再试"
            "no_arm", "p2p", "join", "connect", "arm" -> "手机和眼镜的相册通道没建起来，稍后再试"
            "download", "decode" -> "照片拿到了但读不出来，再试一次"
            "send" -> "照片拍到了但没能传上来，再试一次"
            "timeout" -> "等太久了，没拿到照片"
            "busy" -> "上一张还在处理，稍等一下"
            "cancelled" -> "这次拍照取消了"
            else -> "拍照失败了，再试一次"
        }
    }
}
