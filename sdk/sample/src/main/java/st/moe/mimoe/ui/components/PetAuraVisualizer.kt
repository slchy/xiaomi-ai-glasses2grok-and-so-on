package st.moe.mimoe.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import st.moe.mimoe.ui.state.PetPhase

@Composable
fun PetAuraVisualizer(
    phase: PetPhase,
    modifier: Modifier = Modifier,
    mood: String = "元气满满",
) {
    val infiniteTransition = rememberInfiniteTransition(label = "AuraAnim")

    val scale by infiniteTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (phase) {
                    PetPhase.LISTENING -> 600
                    PetPhase.THINKING -> 800
                    PetPhase.SPEAKING -> 450
                    else -> 2200
                },
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "Scale"
    )

    val primaryColor by animateColorAsState(
        targetValue = when (phase) {
            PetPhase.SLEEPING -> Color(0xFF455A64)
            PetPhase.STANDBY -> Color(0xFF00E676)
            PetPhase.LISTENING -> Color(0xFF2979FF)
            PetPhase.THINKING -> Color(0xFFFF9100)
            PetPhase.SPEAKING -> Color(0xFF7C4DFF)
            PetPhase.DRAINING_OFFLINE -> Color(0xFFFF4081)
        },
        animationSpec = tween(500),
        label = "Color"
    )

    Box(
        modifier = modifier.size(240.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = this.center
            val radius = (size.minDimension / 2) * scale * 0.72f

            // 外部环境呼吸光晕
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryColor.copy(alpha = 0.35f), Color.Transparent),
                    center = center,
                    radius = radius * 1.45f
                )
            )

            // 内部动态粒子光环
            drawCircle(
                brush = Brush.sweepGradient(
                    colors = listOf(
                        primaryColor.copy(alpha = 0.9f),
                        primaryColor.copy(alpha = 0.25f),
                        primaryColor.copy(alpha = 0.95f)
                    ),
                    center = center
                ),
                radius = radius,
                style = Stroke(width = 6.dp.toPx())
            )
        }

        // 核心相态与心情
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = when (phase) {
                    PetPhase.SLEEPING -> "眼镜未连接"
                    PetPhase.STANDBY -> "待命倾听中"
                    PetPhase.LISTENING -> "正在倾听..."
                    PetPhase.THINKING -> "思考中..."
                    PetPhase.SPEAKING -> "正在回复"
                    PetPhase.DRAINING_OFFLINE -> "主动补播任务"
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "宠物状态: $mood",
                fontSize = 12.sp,
                color = primaryColor
            )
        }
    }
}
