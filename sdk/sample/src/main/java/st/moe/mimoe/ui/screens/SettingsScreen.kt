package st.moe.mimoe.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import st.moe.mimoe.ui.state.CloudUiState
import st.moe.mimoe.ui.state.PetUiState

@Composable
fun SettingsScreen(
    state: PetUiState,
    onOpenXiaomiAuth: () -> Unit,
    onOpenDirectToken: () -> Unit,
    onToggleKeepConnected: (Boolean) -> Unit,
    onRequestCdmAssociate: () -> Unit,
    onRefreshCounters: () -> Unit,
    onCopyLogs: () -> Unit,
    onSaveCloud: (host: String, port: Int, tls: Boolean, token: String, caPem: String) -> Unit,
    modifier: Modifier = Modifier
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

                Text(
                    text = "蓝牙 MAC: ${state.address.ifEmpty { "未设置" }}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "硬件 Token: ${if (state.tokenHex.length == 32) "${state.tokenHex.take(6)}...${state.tokenHex.takeLast(6)}" else "未设置"}",
                    style = MaterialTheme.typography.bodyMedium
                )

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
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 1.5 云端语音通道（原 sample 仪表盘的那三个输入框，加证书与 token）
        CloudChannelCard(cloud = state.cloud, onSave = onSaveCloud)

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
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(text = "全天候后台常驻", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "保持前台服务存续，支持断开自动三层重连",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.keepConnected,
                        onCheckedChange = onToggleKeepConnected
                    )
                }

                Divider(modifier = Modifier.padding(vertical = 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(text = "CDM 伴随设备关联", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (state.cdmAssociated) "已获得系统级 Doze 白名单与后台拉起豁免" else "未关联（系统可能会在后台杀死服务）",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.cdmAssociated) Color(0xFF00E676) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!state.cdmAssociated) {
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
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "TX: ${state.txPackets} | RX: ${state.rxPackets} | CRC: ${state.crcErrors}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.LightGray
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
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = onCopyLogs) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("一键复制全部日志", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Black
                        ) {
                            Text(
                                text = state.logs.takeLast(25).joinToString("\n"),
                                modifier = Modifier.padding(10.dp),
                                color = Color.Green,
                                fontSize = 11.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 云端语音通道：主机 / 端口 / TLS / token / CA。
 *
 * 这几项原来长在旧 sample 的仪表盘上（只能手敲），现在按本页的卡片契约收进设置。
 * 保存**只落 prefs**：正在跑的连接不受影响，下一次 `READY` 才生效。
 */
@Composable
private fun CloudChannelCard(
    cloud: CloudUiState,
    onSave: (host: String, port: Int, tls: Boolean, token: String, caPem: String) -> Unit
) {
    var host by rememberSaveable(cloud.host) { mutableStateOf(cloud.host) }
    var port by rememberSaveable(cloud.port) { mutableStateOf(cloud.port.toString()) }
    var tls by rememberSaveable(cloud.tls) { mutableStateOf(cloud.tls) }
    var token by rememberSaveable(cloud.token) { mutableStateOf(cloud.token) }
    var caPem by rememberSaveable(cloud.caPem) { mutableStateOf(cloud.caPem) }
    var showCert by rememberSaveable { mutableStateOf(cloud.caPem.isNotBlank()) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Cloud, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = "云端语音通道", style = MaterialTheme.typography.titleMedium)
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "上行音频、下行播报与拍照指令都走这条通道。留空则只做本地设备控制。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))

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
                        text = "留空则跟随打包进 APK 的 assets/local-ca.pem；两者都没有就用系统信任库。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = {
                    onSave(host.trim(), port.toIntOrNull() ?: cloud.port, tls, token.trim(), caPem.trim())
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("保存云端配置")
            }
        }
    }
}
