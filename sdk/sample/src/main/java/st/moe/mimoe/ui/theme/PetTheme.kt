package st.moe.mimoe.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * “米馍”专属配色方案：淡粉 (Sakura Frost) × 浅紫 (Lavender Cloud)
 */

// --- 深色主题：微紫暗夜与柔美荧光 (适合穿戴设备常驻与低功耗) ---
val MimoDarkColors = darkColorScheme(
    primary = Color(0xFFF8B4D9),             // 樱粉霜 (淡粉主色)
    onPrimary = Color(0xFF4E1635),           // 主色文字
    primaryContainer = Color(0xFF6B294C),    // 樱粉深容器
    onPrimaryContainer = Color(0xFFFFD8E9),  // 樱粉容器高亮字

    secondary = Color(0xFFD1B3FF),           // 薰衣草云 (浅紫辅色)
    onSecondary = Color(0xFF381566),         // 辅色文字
    secondaryContainer = Color(0xFF4F2D7F),  // 浅紫深容器
    onSecondaryContainer = Color(0xFFEEDBFF),// 浅紫容器高亮字

    tertiary = Color(0xFFFFD1DC),            // 奶桃粉 (高光点缀)
    onTertiary = Color(0xFF4E1E26),

    background = Color(0xFF151218),          // 微紫暗夜底
    onBackground = Color(0xFFF7F2F6),        // 背景字

    surface = Color(0xFF1D1822),             // 雾面紫夜卡片底
    onSurface = Color(0xFFF7F2F6),           // 卡片主文字
    surfaceVariant = Color(0xFF2B2433),      // 次级卡片与输入框底
    onSurfaceVariant = Color(0xFFD5C4D8)     // 次级说明字
)

// --- 浅色主题：温润奶香粉白底 (如刚出笼的软糯米馍) ---
val MimoLightColors = lightColorScheme(
    primary = Color(0xFFB03D72),             // 甜樱粉主色
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFD8E9),    // 浅奶粉容器底
    onPrimaryContainer = Color(0xFF3B0021),

    secondary = Color(0xFF6D4CA0),           // 雅致浅紫辅色
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEEDBFF),  // 薄藤淡紫容器底
    onSecondaryContainer = Color(0xFF28004F),

    tertiary = Color(0xFF914856),            // 桃木粉点缀
    onTertiary = Color(0xFFFFFFFF),

    background = Color(0xFFFFF7F9),          // 纯净粉白底
    onBackground = Color(0xFF201A1E),

    surface = Color(0xFFFFFFFF),             // 纯白卡片
    onSurface = Color(0xFF201A1E),
    surfaceVariant = Color(0xFFF5E8EF),      // 柔和微粉紫底
    onSurfaceVariant = Color(0xFF51434B)
)

@Composable
fun PetTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) MimoDarkColors else MimoLightColors
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography(),
        content = content
    )
}
