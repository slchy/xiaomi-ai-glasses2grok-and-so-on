package st.moe.mimoe.ui.state

import st.moe.mimoe.auth.GlassesCredential
import st.moe.mimoe.stream.PreviewState
import java.io.File

enum class PetPhase {
    SLEEPING,       // 设备断开
    STANDBY,        // 待机中，准备倾听
    LISTENING,      // 正在采集眼镜麦克风 (mSBC 上行)
    THINKING,       // 大模型推理中
    SPEAKING,       // 正在耳边播报 (TTS 下行)
    DRAINING_OFFLINE// 正在倾倒离线期间积压的任务
}

data class StreamUiState(
    val url: String = "rtmp://192.168.49.1:1935/live/glasses",
    val resolution: Int = 2, // 1: 480p, 2: 720p, 3: 1080p
    val fps: Int = 30,
    val streamMode: Int = 1,
    val liveMode: Int = 1,
    val status: String = "未开启推流",
    val isStreaming: Boolean = false,
    val preview: PreviewState = PreviewState(),
    val phoneIps: List<Pair<String, String>> = emptyList()
)

data class MediaItem(
    val id: String,
    val name: String,
    val file: File,
    val isVideo: Boolean,
    val isAudio: Boolean,
    val size: Long,
    val timestamp: Long
)

data class MediaUiState(
    val isSyncing: Boolean = false,
    val syncStatus: String = "空闲",
    val syncProgress: Float = 0f,
    val items: List<MediaItem> = emptyList()
)

data class AuthUiState(
    val isLoggedIn: Boolean = false,
    val username: String? = null,
    val devices: List<GlassesCredential> = emptyList(),
    val is2FaRequired: Boolean = false,
    val challengeEmailAvailable: Boolean = false,
    val challengeSmsAvailable: Boolean = false,
    val challengeViaEmail: Boolean = false,
    val isLoading: Boolean = false,
    val error: String? = null
)

data class OfflineAnnouncement(
    val id: String,
    val timestamp: Long,
    val summary: String,
    val fullText: String
)

data class BluetoothDeviceEntry(
    val name: String,
    val address: String,
    val isBonded: Boolean = false,
    val rssi: Short? = null
)

/**
 * 云端语音通道的配置（用户手填，落在 prefs）。
 *
 * 与眼镜凭据**分开**：`token` 是云端部署方用 `npm run pair -- new` 生成的，
 * 长度 ≥32 字节（hex ≥64 字符）；眼镜那 32 位 hex 会被云端启动即拒绝。
 * `caPem` 非空时只信它（等价证书 pinning），空则跟随 `assets/local-ca.pem`。
 * `trustSystemCa` 只在没有自签 CA 时生效：显式允许回落到系统信任库。
 */
data class CloudUiState(
    val host: String = "",
    val port: Int = 8766,
    val tls: Boolean = false,
    val token: String = "",
    val caPem: String = "",
    val trustSystemCa: Boolean = false
) {
    val configured: Boolean get() = host.isNotBlank()
}

/**
 * 探针面板的动作清单。**没有 UI 入口**：只有 `--ez probe true` 才渲染这一屏。
 *
 * 每一项对应 SDK 的一个具名 verb（或本地动作），与旧 `MainActivity` 的能力面板同源。
 */
enum class ProbeAction(val group: String, val label: String) {
    DeviceInfo("基础", "设备信息"),
    DeviceStatus("基础", "状态/电量"),
    SystemSetting("基础", "读设置"),
    SyncTime("基础", "时间同步"),
    ReportData("基础", "id=80 上报"),
    WearStatus("基础", "读佩戴"),

    Capture("拍摄", "拍照"),
    EndVoice("拍摄", "结束语音"),
    RecordStatus("拍摄", "录音状态"),
    RecordStart("拍摄", "开始录音"),
    RecordStop("拍摄", "停止录音"),
    MediaSummary("拍摄", "媒体摘要"),
    VoiceSync("拍摄", "Voice 全 0"),

    WakeUp("语音", "id=10 拉起"),

    MusicSingle("手势", "单击=媒体"),
    MusicDouble("手势", "双击=媒体"),
    ShootMode("手势", "拍照模式"),
    RecordGesture("手势", "录像手势"),
    WakeOn("手势", "唤醒开"),
    WakeOff("手势", "唤醒关"),

    P2pAlbum("相册", "P2P 取图"),
    MediaList("相册", "列表 id=15"),
    VolumeUp("相册", "音量 +10%"),
    VolumeDown("相册", "音量 -10%"),

    WifiConfig("网络", "读 WiFi"),
    ApOn("网络", "开热点"),
    ApOff("网络", "关热点"),

    ClearLogs("其它", "清空日志")
}

data class PetUiState(
    val connectionState: String = "DISCONNECTED",
    val address: String = "",
    val tokenHex: String = "",
    val deviceName: String = "Xiaomi AI Glasses",
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val isWearing: Boolean = false,
    /** 佩戴状态是否已知：区分「未佩戴」与「设备还没上报过」 */
    val wearKnown: Boolean = false,
    val keepConnected: Boolean = true,
    val cdmAssociated: Boolean = false,

    val isScanningBt: Boolean = false,
    val discoveredDevices: List<BluetoothDeviceEntry> = emptyList(),

    val petPhase: PetPhase = PetPhase.SLEEPING,
    val petMood: String = "元气满满",
    val currentTranscript: String = "",
    val announcements: List<OfflineAnnouncement> = emptyList(),

    val stream: StreamUiState = StreamUiState(),
    val media: MediaUiState = MediaUiState(),
    val auth: AuthUiState = AuthUiState(),
    val cloud: CloudUiState = CloudUiState(),
    /** 云端通道的人话状态（未配置 / 连接中… / 已连接（v2）/ 鉴权失败 / 已断开） */
    val cloudStatus: String = "未配置",

    val txPackets: Long = 0,
    val rxPackets: Long = 0,
    val crcErrors: Long = 0,
    val logs: List<String> = emptyList()
)
