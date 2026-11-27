package st.moe.mimoe.ui.screens

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import st.moe.mimoe.ui.state.StreamUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveStreamScreen(
    state: StreamUiState,
    onSurfaceReady: (Surface?) -> Unit,
    onStartStream: (url: String, res: Int, fps: Int) -> Unit,
    onStopStream: () -> Unit,
    onRefreshIps: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedRes by rememberSaveable { mutableIntStateOf(state.resolution) }
    var selectedFps by rememberSaveable { mutableIntStateOf(state.fps) }
    var customUrl by rememberSaveable { mutableStateOf(state.url) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 第一人称视线视频预览容器 (SurfaceView)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.Black, shape = RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { context ->
                    SurfaceView(context).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                onSurfaceReady(holder.surface)
                            }
                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                onSurfaceReady(null)
                            }
                            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, height: Int) {}
                        })
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            if (!state.isStreaming) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = null,
                        tint = Color.Gray,
                        modifier = Modifier.size(54.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("推流未开启，点击下方按钮开始实时预览", color = Color.Gray, fontSize = 13.sp)
                }
            } else {
                // 实时性能仪表浮层
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Black.copy(alpha = 0.65f)
                ) {
                    Text(
                        text = "${state.preview.fps} FPS · ${state.preview.kbps} kbps · ${state.preview.width}x${state.preview.height}",
                        color = Color.Green,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 推流参数选择卡片
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(text = "RTMP 直播配置", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = state.status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                state.preview.error?.let { error ->
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = customUrl,
                    onValueChange = { customUrl = it },
                    label = { Text("推流目标 URL") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.isStreaming
                )

                if (state.phoneIps.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            state.phoneIps.forEach { (iface, ip) ->
                                AssistChip(
                                    onClick = { customUrl = "rtmp://$ip:1935/live/glasses" },
                                    enabled = !state.isStreaming,
                                    label = {
                                        Text(
                                            text = "$iface: $ip",
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                )
                            }
                        }
                        IconButton(onClick = onRefreshIps) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新本机地址")
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "清晰度", style = MaterialTheme.typography.bodyMedium)
                    Row {
                        FilterChip(
                            selected = selectedRes == 1,
                            onClick = { selectedRes = 1 },
                            enabled = !state.isStreaming,
                            label = { Text("480p") }
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        FilterChip(
                            selected = selectedRes == 2,
                            onClick = { selectedRes = 2 },
                            enabled = !state.isStreaming,
                            label = { Text("720p") }
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        FilterChip(
                            selected = selectedRes == 3,
                            onClick = { selectedRes = 3 },
                            enabled = !state.isStreaming,
                            label = { Text("1080p") }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "帧率", style = MaterialTheme.typography.bodyMedium)
                    Row {
                        FilterChip(
                            selected = selectedFps == 15,
                            onClick = { selectedFps = 15 },
                            enabled = !state.isStreaming,
                            label = { Text("15 fps") }
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        FilterChip(
                            selected = selectedFps == 30,
                            onClick = { selectedFps = 30 },
                            enabled = !state.isStreaming,
                            label = { Text("30 fps") }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 控制按钮
        Button(
            onClick = {
                if (state.isStreaming) onStopStream() else onStartStream(customUrl, selectedRes, selectedFps)
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.isStreaming) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        ) {
            Icon(
                imageVector = if (state.isStreaming) Icons.Default.Stop else Icons.Default.PlayArrow,
                contentDescription = null
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(if (state.isStreaming) "停止实时推流" else "开启第一人称推流")
        }
    }
}
