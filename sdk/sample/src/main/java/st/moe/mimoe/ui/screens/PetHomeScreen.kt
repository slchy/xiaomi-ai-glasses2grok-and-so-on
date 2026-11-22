package st.moe.mimoe.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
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

@Composable
fun PetHomeScreen(
    state: PetUiState,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 顶部硬件胶囊
        HardwareCapsule(
            connected = state.connectionState == "READY",
            deviceName = state.deviceName,
            batteryPercent = state.batteryPercent,
            isCharging = state.isCharging,
            isWearing = state.isWearing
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

        // 底部快捷操作条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            FilledTonalButton(
                onClick = onReconnect,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (state.connectionState == "READY") "刷新连接" else "立即连接")
            }
        }
    }
}
