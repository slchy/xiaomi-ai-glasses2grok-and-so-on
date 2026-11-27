package st.moe.mimoe.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import st.moe.mimoe.ui.components.AnnouncementCard
import st.moe.mimoe.ui.components.HardwareCapsule
import st.moe.mimoe.ui.components.PetAuraVisualizer
import st.moe.mimoe.ui.state.PetUiState

/** 这些连接态都意味着「眼镜还在链路上」，底部该给刷新与断开，而不是重新连接 */
private val ActiveConnectionStates = setOf("READY", "CONNECTING", "HANDSHAKING", "RECONNECTING")

@Composable
fun PetHomeScreen(
    state: PetUiState,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    onGoToSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val credentialsMissing = state.address.isBlank() || state.tokenHex.length != 32
    val active = state.connectionState in ActiveConnectionStates

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 顶部硬件胶囊
        HardwareCapsule(
            connectionState = state.connectionState,
            deviceName = state.deviceName,
            batteryPercent = state.batteryPercent,
            isCharging = state.isCharging,
            isWearing = state.isWearing,
            wearKnown = state.wearKnown,
            cloudStatus = state.cloudStatus
        )

        Spacer(modifier = Modifier.height(16.dp))

        // 核心 AI 宠物相态与灵动光环
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            PetAuraVisualizer(
                phase = state.petPhase,
                mood = state.petMood
            )
        }

        // 实时听写文本流
        AnimatedVisibility(visible = state.currentTranscript.isNotBlank()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = state.currentTranscript,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // 离线补播任务列表
        if (state.announcements.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
            ) {
                items(state.announcements) { ann ->
                    AnnouncementCard(announcement = ann)
                }
            }
        }

        // 凭据缺失提示：否则用户只会看到一个永远连不上的按钮
        if (credentialsMissing) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "尚未配置眼镜 MAC 或 32 位 Token",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "可以在设置里手动填写，或扫描发现附近设备。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = onGoToSettings,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        )
                    ) {
                        Text("前往设置")
                    }
                }
            }
        }

        // 底部快捷操作条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (active) {
                FilledTonalButton(
                    onClick = onReconnect,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("刷新连接")
                }
                OutlinedButton(
                    onClick = onDisconnect,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("断开")
                }
            } else {
                FilledTonalButton(
                    onClick = if (credentialsMissing) onGoToSettings else onReconnect,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (credentialsMissing) "配置眼镜凭据" else "立即连接")
                }
            }
        }
    }
}
