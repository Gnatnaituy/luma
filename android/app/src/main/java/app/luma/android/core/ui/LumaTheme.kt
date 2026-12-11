package app.luma.android.core.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape

/**
 * Luma Material 3 主题（契约：骨架层 ui）。
 *
 * 视觉方向：深色是「近黑 + 冷蓝光晕」，浅色是「冷白 + 淡蓝天光」；
 * 主色蓝、辅助青、第三色琥珀，只在这套主题里定义，功能模块不得另起炉灶。
 */
object LumaPalette {
    val Accent = Color(0xFF5B8CFF)
    val AccentSoft = Color(0xFF9DBBFF)
    val Teal = Color(0xFF35D0BA)
    val Amber = Color(0xFFFFB35C)
    val Rose = Color(0xFFFF6B8A)
}

private val LumaDarkColors = darkColorScheme(
    primary = LumaPalette.Accent,
    onPrimary = Color(0xFF07101F),
    primaryContainer = Color(0xFF1B2C50),
    onPrimaryContainer = Color(0xFFD9E4FF),
    inversePrimary = Color(0xFF2C62D9),
    secondary = LumaPalette.Teal,
    onSecondary = Color(0xFF04201C),
    secondaryContainer = Color(0xFF0F3B35),
    onSecondaryContainer = Color(0xFFB8F5EC),
    tertiary = LumaPalette.Amber,
    onTertiary = Color(0xFF241404),
    tertiaryContainer = Color(0xFF3E2A10),
    onTertiaryContainer = Color(0xFFFFE2BF),
    background = Color(0xFF0B0E14),
    onBackground = Color(0xFFE9EDF5),
    surface = Color(0xFF11151D),
    onSurface = Color(0xFFE9EDF5),
    surfaceVariant = Color(0xFF1A202B),
    onSurfaceVariant = Color(0xFFA6AFBF),
    surfaceTint = LumaPalette.Accent,
    inverseSurface = Color(0xFFE9EDF5),
    inverseOnSurface = Color(0xFF1A202B),
    error = Color(0xFFFF7373),
    onError = Color(0xFF1F0505),
    errorContainer = Color(0xFF4A1515),
    onErrorContainer = Color(0xFFFFD9D9),
    outline = Color(0xFF3A4351),
    outlineVariant = Color(0xFF252C38),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF202736),
    surfaceDim = Color(0xFF0B0E14),
    surfaceContainerLowest = Color(0xFF080A10),
    surfaceContainerLow = Color(0xFF0F131A),
    surfaceContainer = Color(0xFF141923),
    surfaceContainerHigh = Color(0xFF1A202B),
    surfaceContainerHighest = Color(0xFF202736),
)

private val LumaLightColors = lightColorScheme(
    primary = Color(0xFF2C62D9),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE6FF),
    onPrimaryContainer = Color(0xFF0A1B3D),
    inversePrimary = LumaPalette.Accent,
    secondary = Color(0xFF0E8C7E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC8F4EC),
    onSecondaryContainer = Color(0xFF04302A),
    tertiary = Color(0xFF9A5B00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE2BF),
    onTertiaryContainer = Color(0xFF2E1A00),
    background = Color(0xFFF5F7FC),
    onBackground = Color(0xFF141922),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF141922),
    surfaceVariant = Color(0xFFE7ECF5),
    onSurfaceVariant = Color(0xFF505A6B),
    surfaceTint = Color(0xFF2C62D9),
    inverseSurface = Color(0xFF141922),
    inverseOnSurface = Color(0xFFF5F7FC),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF737D8C),
    outlineVariant = Color(0xFFD8E0EC),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE9EEF7),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFE),
    surfaceContainer = Color(0xFFF1F4FA),
    surfaceContainerHigh = Color(0xFFEAEFF8),
    surfaceContainerHighest = Color(0xFFE2E8F3),
)

private val LumaShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

private val LumaTypography: Typography = Typography().let { base ->
    base.copy(
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = base.bodyLarge.copy(lineHeight = 24.sp),
        bodyMedium = base.bodyMedium.copy(lineHeight = 20.sp),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        labelMedium = base.labelMedium.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp),
        labelSmall = base.labelSmall.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.4.sp),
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

/** 全局背景：垂直渐变 + 两团很淡的强调色光晕，作为所有页面的底。 */
@Composable
fun LumaBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    val top = if (dark) Color(0xFF0C0F16) else Color(0xFFF8FAFF)
    val bottom = if (dark) Color(0xFF090B11) else Color(0xFFEEF3FC)
    Box(
        modifier = modifier.background(Brush.verticalGradient(listOf(top, bottom))),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val primaryCenter = Offset(size.width * 0.86f, size.height * 0.06f)
            val primaryRadius = size.width * 0.9f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        scheme.primary.copy(alpha = if (dark) 0.20f else 0.16f),
                        Color.Transparent,
                    ),
                    center = primaryCenter,
                    radius = primaryRadius,
                ),
                radius = primaryRadius,
                center = primaryCenter,
            )
            val secondaryCenter = Offset(size.width * 0.06f, size.height * 0.82f)
            val secondaryRadius = size.width * 0.75f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        scheme.secondary.copy(alpha = if (dark) 0.10f else 0.09f),
                        Color.Transparent,
                    ),
                    center = secondaryCenter,
                    radius = secondaryRadius,
                ),
                radius = secondaryRadius,
                center = secondaryCenter,
            )
        }
        content()
    }
}
