package st.moe.mimoe.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import st.moe.mimoe.Pairing
import st.moe.mimoe.ui.state.CloudUiState
import st.moe.mimoe.ui.state.PetUiState

/** 状态色：绿=正常、error=故障。两种主题下都够醒目 */
private val StatusGreen = Color(0xFF00C853)

@Composable
fun SettingsScreen(
    state: PetUiState,
    onOpenXiaomiAuth: () -> Unit,
    onOpenDirectToken: () -> Unit,
    onToggleKeepConnected: (Boolean) -> Unit,
    onRequestCdmAssociate: () -> Unit,
    onRefreshCounters: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit,
    onSaveCloud: (host: String, port: Int, tls: Boolean, token: String, caPem: String, trustSystemCa: Boolean) -> Unit,
    onApplyPairing: (String) -> String?,
    onReconnectCloud: () -> Unit,
    modifier: Modifier = Modifier,
    onLogoutXiaomi: () -> Unit = {},
) {
    var showLogs by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text(text = "系统与设备设置", style = MaterialTheme.typography.titleLarge)
        Spacer(modifier = Modifier.height(16.dp))

        // 1. 账号与密钥凭据卡片
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = "眼镜配对凭据", style = MaterialTheme.typography.titleMedium)
                }

                Spacer(modifier = Modifier.height(12.dp))

                CredentialRow(label = "蓝牙 MAC", value = state.address.ifEmpty { "未设置" })
                Spacer(modifier = Modifier.height(6.dp))
                // 完整显示，不打码：这是本机设备凭据，掩盖它只会让人无法核对
                // （换手机、重烧固件、排查 token 是否轮换时都要逐字节对照）。
                CredentialRow(label = "硬件 Token", value = state.tokenHex.ifEmpty { "未设置" })

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onOpenXiaomiAuth,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (state.auth.isLoggedIn) "已绑小米账号" else "小米账号登录")
                    }
                    OutlinedButton(
                        onClick = onOpenDirectToken,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("手动输入 Token")
                    }
                }

                if (state.auth.isLoggedIn) {
                    TextButton(onClick = onLogoutXiaomi) {
                        Text("退出账号（清理会话 Cookie）", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 1.5 云端语音通道
        CloudChannelCard(
            cloud = state.cloud,
            cloudStatus = state.cloudStatus,
            connectionState = state.connectionState,
            onSave = onSaveCloud,
            onApplyPairing = onApplyPairing,
            onReconnectCloud = onReconnectCloud
        )

        Spacer(modifier = Modifier.height(16.dp))

        // 2. 全天候存活与 CDM 免死金牌
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = "穿戴 Runtime 存活", style = MaterialTheme.typography.titleMedium)
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "全天候后台常驻", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "保持前台服务存续，支持断开自动三层重连",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = state.keepConnected,
                        onCheckedChange = onToggleKeepConnected
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "CDM 伴随设备关联", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (state.cdmAssociated) "已获得系统级 Doze 白名单与后台拉起豁免" else "未关联（系统可能会在后台杀死服务）",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.cdmAssociated) StatusGreen else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!state.cdmAssociated) {
                        Spacer(modifier = Modifier.width(12.dp))
                        TextButton(onClick = onRequestCdmAssociate) {
                            Text("立即关联")
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 3. 链路诊断与日志卡片
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Terminal, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "链路诊断与日志", style = MaterialTheme.typography.titleMedium)
                    }
                    IconButton(onClick = { showLogs = !showLogs }) {
                        Icon(
                            imageVector = if (showLogs) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "TX: ${state.txPackets} | RX: ${state.rxPackets} | NAK: ${state.crcErrors}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = onRefreshCounters) {
                        Text("刷新计数", style = MaterialTheme.typography.labelSmall)
                    }
                }

                AnimatedVisibility(visible = showLogs) {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = onClearLogs) {
                                Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("清空", style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(onClick = onCopyLogs) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("一键复制全部日志", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Black
                        ) {
                            Text(
                                text = state.logs.joinToString("\n").ifBlank { "暂无日志" },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                                color = Color.Green,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 凭据值的基准字号；放不下时按实测比例缩，不换行 */
private val CredentialValueSp = 11f

/**
 * 一行「标签 —— 值」，值右对齐并贴齐卡片右边。
 *
 * 值占满剩余宽度 + `TextAlign.End`，所以两行的右边缘落在同一条竖线上，
 * 而不是跟着标签长短漂移。32 位 hex 在 420dp 宽的屏上**刚好**撑满，
 * 系统字号调大一档就会被裁掉尾巴，所以这里先用 `TextMeasurer` 量一遍，
 * 放不下就等比缩字号 —— 单行是硬要求，宁可小一点也不截断。
 */
@Composable
private fun CredentialRow(
    label: String,
    value: String,
) {
    val measurer = rememberTextMeasurer()
    val valueStyle = MaterialTheme.typography.bodySmall.copy(
        fontSize = CredentialValueSp.sp,
        fontFamily = FontFamily.Monospace,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(12.dp))
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val available = constraints.maxWidth
            val natural = measurer.measure(
                text = value,
                style = valueStyle,
                maxLines = 1,
                softWrap = false,
            ).size.width
            val scale = if (natural > available && available > 0) {
                available.toFloat() / natural
            } else {
                1f
            }
            SelectionContainer {
                Text(
                    text = value,
                    style = valueStyle.copy(
                        fontSize = (CredentialValueSp * scale).coerceAtLeast(7f).sp,
                    ),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * 云端语音通道：主机 / 端口 / TLS / token / CA / 系统 CA 开关，外加配对串粘贴。
 *
 * 这几项原来长在旧 sample 的仪表盘上（只能手敲），现在按本页的卡片契约收进设置。
 * 保存落 prefs；若眼镜已 `READY` 会立刻用新配置重连云端通道，否则在下次 `READY` 时生效。
 */
@Composable
private fun CloudChannelCard(
    cloud: CloudUiState,
    cloudStatus: String,
    connectionState: String,
    onSave: (host: String, port: Int, tls: Boolean, token: String, caPem: String, trustSystemCa: Boolean) -> Unit,
    onApplyPairing: (String) -> String?,
    onReconnectCloud: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var host by rememberSaveable(cloud.host) { mutableStateOf(cloud.host) }
    var port by rememberSaveable(cloud.port) { mutableStateOf(cloud.port.toString()) }
    var tls by rememberSaveable(cloud.tls) { mutableStateOf(cloud.tls) }
    var token by rememberSaveable(cloud.token) { mutableStateOf(cloud.token) }
    var caPem by rememberSaveable(cloud.caPem) { mutableStateOf(cloud.caPem) }
    var trustSystemCa by rememberSaveable(cloud.trustSystemCa) { mutableStateOf(cloud.trustSystemCa) }
    var showCert by rememberSaveable { mutableStateOf(cloud.caPem.isNotBlank()) }

    var pairText by rememberSaveable { mutableStateOf("") }
    var pairError by rememberSaveable { mutableStateOf<String?>(null) }
    var pairNotice by rememberSaveable { mutableStateOf<String?>(null) }

    val statusColor = when {
        cloudStatus.startsWith("已连接") -> StatusGreen
        cloudStatus.contains("鉴权失败") || cloudStatus.contains("配置错误") -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Cloud, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "云端语音通道", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = cloudStatus,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                }
                if (connectionState == "READY" && cloud.configured) {
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = onReconnectCloud) {
                        Text("重连云端", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "上行音频、下行播报与拍照指令都走这条通道。留空则只做本地设备控制。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))

            // 配对串：从服务端 pair 命令输出整段粘进来，省掉手抄四个字段
            OutlinedTextField(
                value = pairText,
                onValueChange = {
                    pairText = it
                    pairError = null
                    pairNotice = null
                },
                label = { Text("粘贴配对串（dshpet://pair?...）") },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        val error = onApplyPairing(pairText.trim())
                        if (error == null) {
                            pairText = ""
                            pairError = null
                            pairNotice = "已填入并保存"
                        } else {
                            pairNotice = null
                            pairError = error
                        }
                    },
                    enabled = pairText.isNotBlank()
                ) {
                    Text("解析填入", style = MaterialTheme.typography.labelSmall)
                }
                pairNotice?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = StatusGreen
                    )
                }
            }
            pairError?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("主机 / IP") },
                    singleLine = true,
                    modifier = Modifier.weight(2f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedTextField(
                    value = port,
                    onValueChange = { input -> port = input.filter { it.isDigit() }.take(5) },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "TLS 加密", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "自签部署要先在下面贴 CA 证书，否则握手会失败",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(checked = tls, onCheckedChange = { tls = it })
            }

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = token,
                onValueChange = { token = it.trim() },
                label = { Text("云端 token（≥64 位 hex，可留空）") },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "这是云端自己的凭据（部署方用 pair 生成），不是眼镜那 32 位 hex。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (Pairing.looksLikeGlassesToken(token)) {
                Text(
                    text = "提示：这是 32 位十六进制，疑似眼镜 token；云端需使用服务端 pair 生成的凭据。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            TextButton(onClick = { showCert = !showCert }) {
                Icon(
                    imageVector = if (showCert) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (showCert) "收起 CA 证书" else "填写 CA 证书（可选）",
                    style = MaterialTheme.typography.labelSmall
                )
            }

            AnimatedVisibility(visible = showCert) {
                Column {
                    OutlinedTextField(
                        value = caPem,
                        onValueChange = { caPem = it },
                        label = { Text("CA 证书（PEM 全文）") },
                        minLines = 3,
                        maxLines = 6,
                        textStyle = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "手填 CA 优先于 assets/local-ca.pem；两者均空且未开启「信任系统 CA」时 TLS 将拒绝连接。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "信任系统 CA（仅正式证书）", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "默认 fail-closed：未填 CA 且未打包 assets/local-ca.pem 时拒绝连接；仅使用公共 CA 正式证书时开启。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(checked = trustSystemCa, onCheckedChange = { trustSystemCa = it })
            }

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = {
                    onSave(
                        host.trim(),
                        port.toIntOrNull() ?: cloud.port,
                        tls,
                        token.trim(),
                        caPem.trim(),
                        trustSystemCa
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("保存云端配置")
            }
        }
    }
}
