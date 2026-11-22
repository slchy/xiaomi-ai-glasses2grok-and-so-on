package st.moe.mimoe.runtime

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.github.slchy.glasses2grok.core.live.LiveStreaming
import io.github.slchy.glasses2grok.core.query.DeviceStatus
import io.github.slchy.glasses2grok.core.query.MusicControlTap
import io.github.slchy.glasses2grok.core.query.QueryResult
import io.github.slchy.glasses2grok.core.query.RecordGesture
import io.github.slchy.glasses2grok.core.query.ShootingMode
import io.github.slchy.glasses2grok.core.session.GlassesEvent
import io.github.slchy.glasses2grok.core.session.SessionState
import io.github.slchy.glasses2grok.core.voice.VoiceEvent
import org.json.JSONObject
import st.moe.mimoe.PhotoJob
import st.moe.mimoe.VoiceLink
import st.moe.mimoe.Wire
import st.moe.mimoe.auth.MiAuthManager
import st.moe.mimoe.media.MediaSync
import st.moe.mimoe.stream.LivePreview
import st.moe.mimoe.stream.PreviewState
import st.moe.mimoe.ui.state.*
import io.github.slchy.glasses2grok.sdk.GlassesSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    private var session: GlassesSession? = null
    private var voiceLink: VoiceLink? = null
    private var isReconnecting = AtomicBoolean(false)

    /** `disconnect()` 的幂等闸门（云端 `session.end` 与用户操作可能同时到） */
    private val isDisconnecting = AtomicBoolean(false)

    /**
     * 协作式高清照的执行器（原样沿用 `DashboardActivity` 那套：相位机在 [st.moe.mimoe.PhotoFsm]，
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
                    // v1 降级：还是 `hq_armed` / `hq_image` / `hq_failed` 那三条
                    !link.isV2 -> link.sendStatus(event, fields)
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
                when {
                    link == null -> false
                    link.isV2 -> link.sendCaptureImage(photoJob.captureId ?: "", jpeg)
                    else -> link.sendImage(jpeg)
                }
            },
        )
    }

    // ----------------------------------------------------
    // 空闲结束会话（原仪表盘的行为，原样搬过来）
    // ----------------------------------------------------

    /** 最后一次「有动静」的时刻：音频帧、云端播报、唤醒、拍照流程都会刷新它 */
    private var lastActiveAtMs = 0L

    /** 本轮是否已经发过结束帧 —— 防止每 8 s 一帧刷屏 */
    private var idleEnded = false

    /** 设备是否还处在「会话中」（见过 `id=10 OPEN_DEVICE` 或云端播报过） */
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
        val token = prefs.getString("tokenHex", "").orEmpty()
        val keep = prefs.getBoolean("keep_connected", true)
        val cdm = if (addr.isNotEmpty()) CompanionLink.isAssociated(app, addr) else false

        val devName = prefs.getString("deviceName", "Xiaomi AI Glasses") ?: "Xiaomi AI Glasses"

        _ui.update {
            it.copy(
                address = addr,
                tokenHex = token,
                deviceName = devName,
                keepConnected = keep,
                cdmAssociated = cdm,
                cloud = readCloudConfig(),
                stream = it.stream.copy(phoneIps = LivePreview.addresses())
            )
        }
        loadLocalMedia()
        refreshPairedDevices()
    }

    private fun readCloudConfig(): CloudUiState = CloudUiState(
        host = prefs.getString(KEY_CLOUD_HOST, DEFAULT_CLOUD_HOST).orEmpty(),
        port = prefs.getInt(KEY_CLOUD_PORT, DEFAULT_CLOUD_PORT),
        tls = prefs.getBoolean(KEY_CLOUD_TLS, false),
        token = prefs.getString(KEY_CLOUD_TOKEN, "").orEmpty(),
        caPem = prefs.getString(KEY_CLOUD_CA, "").orEmpty(),
    )

    /** 保存云端通道配置。只落 prefs + 状态；下一次 `READY` 生效（正在跑的通道不动）。 */
    fun saveCloudConfig(host: String, port: Int, tls: Boolean, token: String, caPem: String) {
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
            .apply()
        _ui.update {
            it.copy(
                cloud = CloudUiState(
                    host = cleanHost,
                    port = cleanPort,
                    tls = tls,
                    token = cleanToken,
                    caPem = cleanCa,
                )
            )
        }
        log(
            "云端通道已保存：${if (cleanHost.isEmpty()) "(空)" else "$cleanHost:$cleanPort"}" +
                " TLS=${if (tls) "开" else "关"}" +
                " token=${if (cleanToken.isEmpty()) "无" else "${cleanToken.length} 字符"}" +
                " CA=${if (cleanCa.isEmpty()) "跟随 assets" else "${cleanCa.length} 字符"}",
        )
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
                val addr = _ui.value.address
                val tokenHex = _ui.value.tokenHex
                if (addr.isBlank() || tokenHex.length != 32) {
                    log("Cannot reconnect ($reason): missing MAC or 32-char token")
                    return@launch
                }

                val adapter = bluetoothAdapter ?: run {
                    log("Bluetooth not available")
                    return@launch
                }
                if (!adapter.isEnabled) {
                    log("Bluetooth is OFF")
                    return@launch
                }

                val device = runCatching { adapter.getRemoteDevice(addr) }.getOrElse {
                    log("Invalid Bluetooth device address: $addr")
                    return@launch
                }

                val token16 = runCatching { hexToBytes(tokenHex) }.getOrElse {
                    log("Token format error")
                    return@launch
                }

                log("Reconnecting ($reason) -> ${device.name ?: "Glasses"} ($addr)...")
                _ui.update { it.copy(connectionState = "CONNECTING", petPhase = PetPhase.SLEEPING) }

                session?.close()
                session = null

                val newSession = GlassesSession.open(app, device, token16)
                session = newSession

                newSession.addListener { event ->
                    handleGlassesEvent(event)
                }

                // 更新 CDM 伴随设备关联状态
                _ui.update { it.copy(cdmAssociated = CompanionLink.isAssociated(app, addr)) }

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
        sessionSeen = false
        idleEnded = false
        scope.launch(Dispatchers.IO) {
            try {
                session?.close()
                session = null
                stopVoiceLink()
                preview.stop()
                _ui.update {
                    it.copy(
                        connectionState = "DISCONNECTED",
                        petPhase = PetPhase.SLEEPING,
                        stream = it.stream.copy(isStreaming = false, status = "未推流")
                    )
                }
            } finally {
                isDisconnecting.set(false)
            }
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
                        idleEnded = false
                        sessionSeen = false
                        lastActiveAtMs = 0L
                        // 会话没了，在途的 glance 一定不会再有回图；清掉免得下次认错
                        if (pendingGlance.getAndSet(null) != null) {
                            glanceTimeout?.cancel()
                            log("会话结束：作废在途的 glance 拍照")
                        }
                    }
                }
            }
            is GlassesEvent.WearChanged -> {
                log("Wear changed: ${event.status}")
                val isWearing = event.status.isWorn
                _ui.update { it.copy(isWearing = isWearing) }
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
                // 眼镜上行音频裸流（mSBC），原样推给云端 VoiceLink
                voiceLink?.pushAudio(event.data)
                touchAudio()
                if (_ui.value.petPhase != PetPhase.SPEAKING) {
                    _ui.update { it.copy(petPhase = PetPhase.LISTENING) }
                }
            }
            is GlassesEvent.Voice -> {
                val voice = event.event
                if (voice is VoiceEvent.OpenDevice) {
                    // 设备自己开了语音会话：只有这时才需要「空闲就结束」兜底
                    sessionSeen = true
                    touchActive()
                    log("Voice: 设备打开会话（kind=${voice.kind}）")
                } else {
                    log("Voice: $voice")
                }
            }
            is GlassesEvent.MisSpecEvent -> {
                // 「招呼」手势（v2 的 summon）。这条报文里没有长按/单击之分，如实上报
                log("Key: 按键上报 ${event.misSpec.packet.size}B")
                voiceLink?.sendEventJson(Wire.eventSummonJson())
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
                        // 用户自己拍的图不属于任何请求，仍走 v1 的 Image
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
            return
        }
        val devId = _ui.value.address.ifEmpty { "glasses-device" }

        log(
            "Connecting to dsh-pet cloud: ${cloud.host}:${cloud.port} " +
                "(TLS: ${cloud.tls}, token: ${if (cloud.token.isEmpty()) "无" else "${cloud.token.length} 字符"})...",
        )
        voiceLink = VoiceLink(
            context = app,
            host = cloud.host,
            port = cloud.port,
            token = cloud.token,
            deviceId = devId,
            useTls = cloud.tls,
            caPem = cloud.caPem,
            log = { line -> log("Cloud: $line") },
            onControl = { cmd -> handleCloudControl(cmd) },
            onCall = { json -> handleCloudCall(json) },
            onSpeaking = { isSpeaking ->
                if (isSpeaking) {
                    sessionSeen = true
                    touchActive()
                }
                _ui.update {
                    it.copy(petPhase = if (isSpeaking) PetPhase.SPEAKING else PetPhase.STANDBY)
                }
            },
            onPlayed = { voiceLink?.sendEventJson(Wire.eventPlayedJson()) },
            onClosed = { reason ->
                log("Cloud disconnected: $reason")
                _ui.update { it.copy(petPhase = PetPhase.STANDBY) }
            }
        ).apply { start() }
    }

    private fun stopVoiceLink() {
        voiceLink?.close()
        voiceLink = null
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
     * v1 降级：老服务端只发控制串。语义与 v2 原语一一对应，翻译后走同一批处理器
     * （与云端仓 `wire-v1.ts` 的垫片同构，所以两边行为一致）。
     */
    private fun handleCloudControl(cmd: String) {
        when (cmd) {
            "stop" -> voiceLink?.stopPlayback()
            "stop_capture" -> stopCapture("云端 stop_capture")
            "end_session" -> disconnect()
            "take_photo" -> startCapture(v1CaptureId(), "glance", CAPTURE_DEADLINE_MS)
            "take_photo_hq" -> startCapture(v1CaptureId(), "detail", HQ_DEADLINE_MS)
            "hq_cancel" -> {
                photoJob.cancel("云端 hq_cancel")
                if (pendingGlance.getAndSet(null) != null) glanceTimeout?.cancel()
            }
            else -> if (cmd.startsWith("auth_")) {
                log("云端拒绝鉴权（$cmd），检查「云端通道」里的 token")
            } else {
                log("Cloud control（未识别）：$cmd")
            }
        }
    }

    private fun v1CaptureId(): String = "v1-" + UUID.randomUUID().toString().take(8)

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
        scope.launch(Dispatchers.IO) {
            runCatching { s.endVoiceSession() }
                .onSuccess { log("$why → 停止采集：$it") }
                .onFailure { log("$why 失败：${it.message}") }
        }
    }

    /**
     * `capture{id,intent}`。
     *
     * 幂等（v1 垫片与云端都会重发同一 id）：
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
            // 高清要等用户按快门，走原来那套相位机
            if (!photoJob.start(s, id)) failCapture(id, "busy")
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


    fun refreshLinkCounters() {
        val s = session ?: return
        val counters = s.linkCounters()
        _ui.update {
            it.copy(
                txPackets = counters.txFrames,
                rxPackets = counters.rxFrames,
                crcErrors = counters.nakSent
            )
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
        log("Starting local RTMP receiver & command glasses to push: $targetUrl")
        preview.start()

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
                    status = "推流中: $targetUrl"
                )
            )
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

        scope.launch(Dispatchers.IO) {
            _ui.update { it.copy(media = it.media.copy(isSyncing = true, syncStatus = "创建 P2P 组中...")) }
            val mediaSync = runCatching { MediaSync(app) }.getOrElse {
                log("Wi-Fi Direct init failed: ${it.message}")
                _ui.update { u -> u.copy(media = u.media.copy(isSyncing = false, syncStatus = "Wi-Fi Direct 不可用")) }
                return@launch
            }

            try {
                val group = mediaSync.createGroup()
                log("Wi-Fi Direct group created: ${group.ssid}")
                _ui.update { it.copy(media = it.media.copy(syncStatus = "指令眼镜连接 Wi-Fi Direct...")) }

                // 通知眼镜接入自建 P2P 组
                val waitResult = s.enableWifiP2pGcAndWait(group.ssid, group.password, group.frequency, timeoutMs = 12_000)
                val glassesIp = when (waitResult) {
                    is QueryResult.Ok -> waitResult.value.ip.ifEmpty { "192.168.49.2" }
                    else -> "192.168.49.2" // 默认 P2P client IP
                }

                log("Glasses joined P2P at $glassesIp. Fetching media list...")
                _ui.update { it.copy(media = it.media.copy(syncStatus = "读取眼镜媒体清单...")) }

                val remoteFiles = MediaSync.listFiles(glassesIp)
                log("Found ${remoteFiles.size} media files on glasses")

                val localDir = File(app.getExternalFilesDir(null), "glasses_media").apply { mkdirs() }
                var downloaded = 0

                remoteFiles.forEachIndexed { idx, item ->
                    val pick = if (item.plain) item to item.name else {
                        val children = MediaSync.listFolder(glassesIp, item)
                        MediaSync.pickFromFolder(item, children)
                    }

                    if (pick != null) {
                        val (fileToDownload, finalName) = pick
                        val targetFile = File(localDir, finalName)
                        if (!targetFile.exists()) {
                            _ui.update {
                                it.copy(
                                    media = it.media.copy(
                                        syncStatus = "下载 [${idx + 1}/${remoteFiles.size}] $finalName",
                                        syncProgress = (idx + 1).toFloat() / remoteFiles.size
                                    )
                                )
                            }
                            MediaSync.download(glassesIp, fileToDownload, targetFile) { _ -> }
                            // 存入手机系统相册
                            targetFile.inputStream().use { input ->
                                mediaSync.saveToGallery(finalName, fileToDownload.fileAdded, input)
                            }
                            downloaded++
                        }
                    }
                }

                log("Media sync completed: $downloaded new items")
                _ui.update { it.copy(media = it.media.copy(isSyncing = false, syncStatus = "同步完成，新增 $downloaded 项")) }
                loadLocalMedia()

            } catch (e: Exception) {
                log("Media sync error: ${e.message}")
                _ui.update { it.copy(media = it.media.copy(isSyncing = false, syncStatus = "同步失败: ${e.message}")) }
            } finally {
                mediaSync.removeGroup()
                mediaSync.close()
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
                when (val result = authManager.authenticate(user, pass)) {
                    is MiAuthManager.AuthStep.Completed -> {
                        log("Xiaomi login successful. Bound devices: ${result.credentials.size}")
                        val glasses = result.credentials.firstOrNull { it.tokenHex.isNotEmpty() }
                        if (glasses != null) {
                            log("Found bound glasses: ${glasses.deviceName} (${glasses.macAddress})")
                            setCredentials(glasses.macAddress, glasses.tokenHex)
                        }
                        _ui.update {
                            it.copy(
                                auth = it.auth.copy(
                                    isLoggedIn = true,
                                    username = user,
                                    devices = result.credentials,
                                    isLoading = false,
                                    is2FaRequired = false
                                )
                            )
                        }
                    }
                    is MiAuthManager.AuthStep.ChallengeRequired -> {
                        log("Xiaomi account requires 2FA challenge")
                        authManager.requestChallengeCode(viaEmail = false)
                        _ui.update {
                            it.copy(
                                auth = it.auth.copy(
                                    isLoading = false,
                                    is2FaRequired = true
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                log("Xiaomi login error: ${e.message}")
                _ui.update { it.copy(auth = it.auth.copy(isLoading = false, error = e.message)) }
            }
        }
    }

    fun submitXiaomi2Fa(code: String) {
        scope.launch(Dispatchers.IO) {
            _ui.update { it.copy(auth = it.auth.copy(isLoading = true, error = null)) }
            try {
                val devs = authManager.submitChallengeCode(code = code, viaEmail = false)
                val glasses = devs.firstOrNull { it.tokenHex.isNotEmpty() }
                if (glasses != null) {
                    setCredentials(glasses.macAddress, glasses.tokenHex)
                }
                _ui.update {
                    it.copy(
                        auth = it.auth.copy(
                            isLoggedIn = true,
                            devices = devs,
                            isLoading = false,
                            is2FaRequired = false
                        )
                    )
                }
            } catch (e: Exception) {
                _ui.update { it.copy(auth = it.auth.copy(isLoading = false, error = e.message)) }
            }
        }
    }

    fun setCredentials(mac: String, tokenHex: String) {
        val cleanMac = mac.trim().uppercase()
        val cleanToken = tokenHex.trim().lowercase()
        prefs.edit().putString("address", cleanMac).putString("tokenHex", cleanToken).apply()
        _ui.update { it.copy(address = cleanMac, tokenHex = cleanToken) }
        log("Credentials updated: MAC=$cleanMac, Token=${cleanToken.take(6)}...${cleanToken.takeLast(4)}")
        reconnectNow("credentials updated")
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
                _ui.update { it.copy(logs = emptyList()) }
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
                startCapture(v1CaptureId(), "glance", CAPTURE_DEADLINE_MS)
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

    private fun hexToBytes(hex: String): ByteArray {
        val s = hex.trim()
        val result = ByteArray(s.length / 2)
        for (i in result.indices) {
            result[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return result
    }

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

        private const val DEFAULT_CLOUD_HOST = ""
        private const val DEFAULT_CLOUD_PORT = 8766

        /** 一轮说完多久没动静就让眼镜回待机。参考实现是 6 s，这里留点余量给追问 */
        private const val SESSION_IDLE_MS = 8_000L
        private const val IDLE_TICK_MS = 1_000L

        /** v2 `capture.deadlineMs` 的缺省值（云端不传时用） */
        private const val CAPTURE_DEADLINE_MS = 12_000L
        private const val HQ_DEADLINE_MS = 45_000L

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
