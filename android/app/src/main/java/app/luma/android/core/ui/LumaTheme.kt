package app.luma.android.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Luma 主题（契约：骨架层 ui）。
 *
 * 视觉方向对齐 ColorOS / OPPO 系统文件管理：
 * 中性浅灰底 + 纯白大圆角卡片 + 超大标题与数字 + 高饱和圆角图标块。
 * 不使用渐变、光晕、描边卡片；层级只靠底色与留白表达。
 *
 * 功能模块不得另起一套色板，所有语义色从这里取。
 */
object LumaPalette {
    /** 主色（OPPO 蓝）。保留 Accent 旧名以兼容已有模块。 */
    val Accent = Color(0xFF1F6BFF)
    val AccentSoft = Color(0xFFDCE8FF)

    val Blue = Accent
    val Teal = Color(0xFF12B5A5)
    val Green = Color(0xFF23B26D)
    val Amber = Color(0xFFFFA61A)
    val Orange = Color(0xFFFF8A3D)
    val Rose = Color(0xFFFF5A6E)
    val Red = Color(0xFFF03B45)
    val Purple = Color(0xFF8B5CF6)
    val Brown = Color(0xFFA0744F)
    val Cyan = Color(0xFF2FA8E8)
    val Pink = Color(0xFFFF6FA5)
    val Slate = Color(0xFF64748B)
}

/** ColorOS 风格配色（浅色）。 */
private val LumaLightColors = lightColorScheme(
    primary = LumaPalette.Accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE7F0FF),
    onPrimaryContainer = Color(0xFF0A2B63),
    inversePrimary = Color(0xFF8FB4FF),
    secondary = LumaPalette.Teal,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDF7F4),
    onSecondaryContainer = Color(0xFF033A35),
    tertiary = LumaPalette.Amber,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFF1D9),
    onTertiaryContainer = Color(0xFF3D2700),
    background = Color(0xFFF2F3F5),
    onBackground = Color(0xFF0C0C0F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0C0C0F),
    surfaceVariant = Color(0xFFF4F5F7),
    onSurfaceVariant = Color(0xFF8A8A90),
    surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFF16161A),
    inverseOnSurface = Color(0xFFF7F7F8),
    error = Color(0xFFE5484D),
    onError = Color.White,
    errorContainer = Color(0xFFFFE9EA),
    onErrorContainer = Color(0xFF5C0A0D),
    outline = Color(0xFFC4C4CA),
    outlineVariant = Color(0xFFEDEEF1),
    scrim = Color(0x99000000),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFF2F3F5),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFB),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFF4F5F7),
)

/** ColorOS 风格配色（深色）：纯黑底 + 炭灰卡片。 */
private val LumaDarkColors = darkColorScheme(
    primary = Color(0xFF6C9BFF),
    onPrimary = Color(0xFF00184A),
    primaryContainer = Color(0xFF16305F),
    onPrimaryContainer = Color(0xFFD8E5FF),
    inversePrimary = Color(0xFF2C62D9),
    secondary = Color(0xFF4FD1C5),
    onSecondary = Color(0xFF00201D),
    secondaryContainer = Color(0xFF0E3D39),
    onSecondaryContainer = Color(0xFFBDF4EE),
    tertiary = Color(0xFFFFC45C),
    onTertiary = Color(0xFF322000),
    tertiaryContainer = Color(0xFF4A3208),
    onTertiaryContainer = Color(0xFFFFE6B8),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF3F3F5),
    surface = Color(0xFF1A1A1E),
    onSurface = Color(0xFFF3F3F5),
    surfaceVariant = Color(0xFF25252A),
    onSurfaceVariant = Color(0xFF9A9AA1),
    surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFFF3F3F5),
    inverseOnSurface = Color(0xFF1A1A1E),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF3A0507),
    errorContainer = Color(0xFF4A1417),
    onErrorContainer = Color(0xFFFFD9DA),
    outline = Color(0xFF4A4A51),
    outlineVariant = Color(0xFF2C2C31),
    scrim = Color(0xCC000000),
    surfaceBright = Color(0xFF2A2A2F),
    surfaceDim = Color(0xFF000000),
    surfaceContainerLowest = Color(0xFF0C0C0F),
    surfaceContainerLow = Color(0xFF161619),
    surfaceContainer = Color(0xFF1A1A1E),
    surfaceContainerHigh = Color(0xFF202024),
    surfaceContainerHighest = Color(0xFF2A2A2F),
)

private val LumaShapes = Shapes(
    extraSmall = RoundedCornerShape(9.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

/**
 * ColorOS 式紧凑排版：
 * 页面标题 30sp 特粗、统计数字 30sp 特粗，列表正文 15/13.5/11.5 三档，
 * 层级靠字重与灰度拉开；相比首版整体缩小一档，给内容让出纵向空间。
 */
private val LumaTypography: Typography = Typography().let { base ->
    base.copy(
        displayLarge = base.displayLarge.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-1.2).sp),
        displayMedium = base.displayMedium.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp),
        displaySmall = base.displaySmall.copy(
            fontSize = 30.sp,
            lineHeight = 36.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.6).sp,
        ),
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp),
        headlineMedium = base.headlineMedium.copy(
            fontSize = 30.sp,
            lineHeight = 36.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.5).sp,
        ),
        headlineSmall = base.headlineSmall.copy(
            fontSize = 24.sp,
            lineHeight = 30.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.3).sp,
        ),
        titleLarge = base.titleLarge.copy(
            fontSize = 20.sp,
            lineHeight = 26.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.2).sp,
        ),
        titleMedium = base.titleMedium.copy(
            fontSize = 15.5.sp,
            lineHeight = 21.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        titleSmall = base.titleSmall.copy(
            fontSize = 14.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        bodyLarge = base.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp),
        bodyMedium = base.bodyMedium.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
        bodySmall = base.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
        labelLarge = base.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
        labelMedium = base.labelMedium.copy(
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.1.sp,
        ),
        labelSmall = base.labelSmall.copy(
            fontSize = 10.5.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.2.sp,
        ),
    )
}

@Composable
fun LumaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) LumaDarkColors else LumaLightColors,
        shapes = LumaShapes,
        typography = LumaTypography,
        content = content,
    )
}

/** 全局底色：ColorOS 是纯平的中性灰（深色为纯黑），不需要渐变或光晕。 */
@Composable
fun LumaBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.background),
        content = content,
    )
}
