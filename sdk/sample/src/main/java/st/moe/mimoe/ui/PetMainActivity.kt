package st.moe.mimoe.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import st.moe.mimoe.Pairing
import st.moe.mimoe.runtime.CompanionLink
import st.moe.mimoe.runtime.GlassesController
import st.moe.mimoe.runtime.GlassesService
import st.moe.mimoe.ui.components.DirectTokenSheet
import st.moe.mimoe.ui.components.XiaomiAuthSheet
import st.moe.mimoe.ui.screens.GalleryScreen
import st.moe.mimoe.ui.screens.LiveStreamScreen
import st.moe.mimoe.ui.screens.PetHomeScreen
import st.moe.mimoe.ui.screens.ProbeScreen
import st.moe.mimoe.ui.screens.SettingsScreen
import st.moe.mimoe.ui.theme.PetTheme

class PetMainActivity : ComponentActivity() {

    /**
     * 探针模式。放在 Activity 上而不是 Compose 内部：`am start --ez probe true` 打到
     * 已在运行的实例时只会走 [onNewIntent]，`remember` 里的状态读不到那个 Intent。
     */
    private val probeMode = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val controller = GlassesController.get(this)
        // 探针面板**不给 UI 入口**：只有 `am start … --ez probe true` 才进得去
        probeMode.value = intent?.getBooleanExtra(EXTRA_PROBE, false) == true
        if (probeMode.value) controller.log("探针模式：--ez probe true")

        if (controller.keepConnected) {
            GlassesService.start(this, "activity create")
        }

        setContent {
            PetTheme {
                val state by controller.ui.collectAsStateWithLifecycle()
                var currentTab by rememberSaveable { mutableIntStateOf(0) }
                val probe by probeMode
                var showXiaomiSheet by remember { mutableStateOf(false) }
                var showDirectTokenSheet by remember { mutableStateOf(false) }

                val copyLogs: () -> Unit = {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("glasses_logs", state.logs.joinToString("\n")))
                    Toast.makeText(this, "已复制全部日志到剪贴板", Toast.LENGTH_SHORT).show()
                }

                // 动态运行时权限请求器
                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    controller.refreshPairedDevices()
                }

                LaunchedEffect(Unit) {
                    val want = mutableListOf<String>()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        want += Manifest.permission.BLUETOOTH_CONNECT
                        want += Manifest.permission.BLUETOOTH_SCAN
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        want += Manifest.permission.POST_NOTIFICATIONS
                        want += Manifest.permission.NEARBY_WIFI_DEVICES
                    }
                    want += Manifest.permission.ACCESS_FINE_LOCATION
                    // Android 12 起蓝牙扫描只给「大致位置」也能用，两个一起要才不会白弹
                    want += Manifest.permission.ACCESS_COARSE_LOCATION
                    permissionLauncher.launch(want.toTypedArray())
                }

                // CDM 关联系统弹窗拉起器
                val cdmLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        Toast.makeText(this, "伴随设备关联成功，已获系统级存活豁免", Toast.LENGTH_SHORT).show()
                        controller.reconnectNow("cdm associated")
                    }
                }

                Scaffold(
                    bottomBar = {
                        if (!probe) NavigationBar {
                            NavigationBarItem(
                                selected = currentTab == 0,
                                onClick = { currentTab = 0 },
                                icon = { Icon(Icons.Default.Pets, contentDescription = "伴随") },
                                label = { Text("伴随") }
                            )
                            NavigationBarItem(
                                selected = currentTab == 1,
                                onClick = { currentTab = 1 },
                                icon = { Icon(Icons.Default.Videocam, contentDescription = "直播") },
                                label = { Text("直播") }
                            )
                            NavigationBarItem(
                                selected = currentTab == 2,
                                onClick = { currentTab = 2 },
                                icon = { Icon(Icons.Default.PhotoLibrary, contentDescription = "相册") },
                                label = { Text("相册") }
                            )
                            NavigationBarItem(
                                selected = currentTab == 3,
                                onClick = { currentTab = 3 },
                                icon = { Icon(Icons.Default.Settings, contentDescription = "设置") },
                                label = { Text("设置") }
                            )
                        }
                    }
                ) { innerPadding ->
                    Surface(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        if (probe) {
                            ProbeScreen(
                                state = state,
                                onRun = { action -> controller.runProbe(action) },
                                onCopyLogs = copyLogs,
                                onBack = { probeMode.value = false }
                            )
                        } else when (currentTab) {
                            0 -> PetHomeScreen(
                                state = state,
                                onReconnect = { controller.reconnectNow("user tapped reconnect") },
                                onDisconnect = { controller.disconnect() },
                                onGoToSettings = { currentTab = 3 }
                            )
                            1 -> LiveStreamScreen(
                                state = state.stream,
                                onSurfaceReady = { surface -> controller.setPreviewSurface(surface) },
                                onStartStream = { url, res, fps -> controller.startLiveStream(url, res, fps) },
                                onStopStream = { controller.stopLiveStream() },
                                onRefreshIps = { controller.refreshPhoneIps() }
                            )
                            2 -> GalleryScreen(
                                state = state.media,
                                onSyncClick = { controller.syncMedia() }
                            )
                            3 -> SettingsScreen(
                                state = state,
                                onOpenXiaomiAuth = { showXiaomiSheet = true },
                                onOpenDirectToken = { showDirectTokenSheet = true },
                                onToggleKeepConnected = { enabled -> controller.setKeepConnected(enabled) },
                                onRequestCdmAssociate = {
                                    if (Build.VERSION.SDK_INT >= 33 && state.address.isNotBlank()) {
                                        CompanionLink.associate(this, state.address, { sender ->
                                            cdmLauncher.launch(IntentSenderRequest.Builder(sender).build())
                                        }, controller::log)
                                    } else {
                                        Toast.makeText(this, "需 Android 13+ 且先配置眼镜 MAC 地址", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onRefreshCounters = { controller.refreshLinkCounters() },
                                onCopyLogs = copyLogs,
                                onClearLogs = { controller.clearLogs() },
                                onSaveCloud = { host, port, tls, token, caPem, trustSystemCa ->
                                    controller.saveCloudConfig(
                                        host = host,
                                        port = port,
                                        tls = tls,
                                        token = token,
                                        caPem = caPem,
                                        trustSystemCa = trustSystemCa,
                                        reconnectNowIfReady = true
                                    )
                                    Toast.makeText(this, "云端配置已保存", Toast.LENGTH_SHORT).show()
                                },
                                onApplyPairing = { raw ->
                                    when (val result = controller.applyPairingString(raw)) {
                                        is Pairing.Result.Ok -> {
                                            Toast.makeText(this, "配对串已解析并保存", Toast.LENGTH_SHORT).show()
                                            null
                                        }
                                        is Pairing.Result.Err -> result.reason
                                    }
                                },
                                onReconnectCloud = { controller.reconnectCloud() },
                                onLogoutXiaomi = { controller.logoutXiaomi() }
                            )
                        }
                    }
                }

                // 弹窗 1：小米账号鉴权 Sheet
                if (showXiaomiSheet) {
                    XiaomiAuthSheet(
                        onDismiss = { showXiaomiSheet = false },
                        onLoginClick = { user, pass -> controller.loginXiaomi(user, pass) },
                        onSubmit2Fa = { code, viaEmail -> controller.submitXiaomi2Fa(code, viaEmail) },
                        onRequest2FaCode = { viaEmail -> controller.requestXiaomi2FaCode(viaEmail) },
                        is2FaRequired = state.auth.is2FaRequired,
                        isLoading = state.auth.isLoading,
                        challengeEmailAvailable = state.auth.challengeEmailAvailable,
                        challengeSmsAvailable = state.auth.challengeSmsAvailable,
                        challengeViaEmail = state.auth.challengeViaEmail,
                        errorMessage = state.auth.error,
                        isLoggedIn = state.auth.isLoggedIn
                    )
                }

                // 弹窗 2：手动输入 Token 弹窗
                if (showDirectTokenSheet) {
                    DirectTokenSheet(
                        initialMac = state.address,
                        initialTokenHex = state.tokenHex,
                        devices = state.discoveredDevices,
                        isScanning = state.isScanningBt,
                        onStartScan = { controller.startBluetoothScan() },
                        onStopScan = { controller.stopBluetoothScan() },
                        onDismiss = {
                            controller.stopBluetoothScan()
                            showDirectTokenSheet = false
                        },
                        onSave = { mac, tokenHex, deviceName ->
                            controller.setCredentials(mac, tokenHex, deviceName)
                        }
                    )
                }
            }
        }
    }

    companion object {
        /**
         * 探针面板的唯一入口。
         *
         * ```
         * adb shell am start -n st.moe.mimoe/.ui.PetMainActivity -f 0x20000000 --ez probe true
         * ```
         *
         * `-f 0x20000000`（`FLAG_ACTIVITY_SINGLE_TOP`）是必须的：App 已在运行时，
         * 光带 extra 启动只会把任务提到前台，`onNewIntent` 收不到这次 Intent。
         *
         * 刻意不在界面上留按钮 —— 它是排障工具，不是用户功能。
         */
        const val EXTRA_PROBE = "probe"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 已在运行时再打一次 `--ez probe true` 也生效（幂等：反复发只是重复置位）
        probeMode.value = intent.getBooleanExtra(EXTRA_PROBE, false)
    }
}
