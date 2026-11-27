package st.moe.mimoe.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val CapsuleGreen = Color(0xFF00C853)
private val CapsuleAmber = Color(0xFFFFB300)
private val CapsuleRed = Color(0xFFFF5252)

@Composable
fun HardwareCapsule(
    connectionState: String,
    deviceName: String,
    batteryPercent: Int?,
    isCharging: Boolean,
    isWearing: Boolean,
    wearKnown: Boolean,
    cloudStatus: String,
    modifier: Modifier = Modifier,
) {
    val ready = connectionState == "READY"

    val statusColor = when (connectionState) {
        "READY" -> CapsuleGreen
        "CONNECTING", "HANDSHAKING", "RECONNECTING" -> CapsuleAmber
        "FAILED" -> CapsuleRed
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }

    val statusText = when (connectionState) {
        "READY" -> deviceName
        "CONNECTING" -> "正在连接…"
        "HANDSHAKING" -> "正在握手…"
        "RECONNECTING" -> "正在重连…"
        "FAILED" -> "连接失败"
        else -> "未连接眼镜"
    }

    // 只在确实低电时标红；电量未知（null）不算低电
    val lowBattery = batteryPercent != null && batteryPercent <= 20
    val batteryTint = if (lowBattery) CapsuleRed else MaterialTheme.colorScheme.onSurface

    val cloudColor = when {
        cloudStatus.startsWith("已连接") -> CapsuleGreen
        cloudStatus.contains("鉴权失败") || cloudStatus.contains("配置错误") -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左侧：状态指示点与设备名（占用剩余宽度，长名字省略）
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(color = statusColor, shape = RoundedCornerShape(5.dp))
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = statusText,
                    fontSize = 14.sp,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (ready) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                // 右侧：佩戴感知与电池
                if (ready) {
                    Spacer(modifier = Modifier.width(8.dp))
                    when {
                        !wearKnown -> Icon(
                            imageVector = Icons.Default.VisibilityOff,
                            contentDescription = "佩戴状态未知",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.size(18.dp)
                        )
                        isWearing -> Icon(
                            imageVector = Icons.Default.Face,
                            contentDescription = "已佩戴",
                            tint = CapsuleGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        else -> Icon(
                            imageVector = Icons.Default.VisibilityOff,
                            contentDescription = "未佩戴",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Icon(
                        imageVector = if (isCharging) Icons.Default.Bolt else Icons.Default.BatteryStd,
                        contentDescription = "电量",
                        tint = batteryTint,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = batteryPercent?.let { "$it%" } ?: "--",
                        fontSize = 13.sp,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "云端通道：$cloudStatus",
                style = MaterialTheme.typography.labelSmall,
                color = cloudColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 18.dp)
            )
        }
    }
}
