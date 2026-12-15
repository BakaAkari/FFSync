package pl.mwgo.ffsync.ui.theme

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Obsidian Studio × Fujifilm GFX/X precision rangefinder hardware palette. */
object FujiColors {
    val Void = Color(0xFF07080A)
    val Bg = Color(0xFF0B0C0E)
    val Surface = Color(0xFF13161C)
    val SurfaceElevated = Color(0xFF1B2029)
    val SurfaceHero = Color(0xFF0E1117)
    val Glass = Color(0xCC141820)
    val GlassHighlight = Color(0x38FFFFFF)
    val Border = Color(0xFF232934)
    val BorderBright = Color(0xFF3A4354)

    val TextPrimary = Color(0xFFF4F6FA)
    val TextSecondary = Color(0xFF8E98AB)
    val TextMuted = Color(0xFF5C6577)

    // Fujifilm signature Emerald (linked / ready state)
    val Emerald = Color(0xFF00C48C)
    val EmeraldBright = Color(0xFF2BE3AB)
    val EmeraldDeep = Color(0xFF007B58)
    val EmeraldDim = Color(0x2600C48C)

    // Fujifilm Vermilion (anodized shutter release & live exposure)
    val Vermilion = Color(0xFFD93829)
    val VermilionBright = Color(0xFFF35B4C)
    val VermilionDeep = Color(0xFF8C1C12)
    val VermilionDim = Color(0x2BD93829)

    // Brushed Silver & Warm Brass (classic Fujifilm top-plate dial metalwork)
    val Silver = Color(0xFFC9D1DC)
    val Brass = Color(0xFFD4A76A)
    val BrassBright = Color(0xFFEAC996)
    val BrassDim = Color(0x26D4A76A)

    val Amber = Color(0xFFF59E0B)
    val AmberDim = Color(0x26F59E0B)
}

/**
 * Material 3 Expressive-aligned dual-track physics motion tokens:
 * - Spatial springs allow controlled tactile overshoot for position, size, and scale.
 * - Effects springs are critically damped (1.0f) so opacity and color never shimmer.
 */
object FujiMotion {
    fun <T> spatialFast(): SpringSpec<T> = spring(
        dampingRatio = 0.72f,
        stiffness = 780f,
    )

    fun <T> spatialDefault(): SpringSpec<T> = spring(
        dampingRatio = 0.78f,
        stiffness = 380f,
    )

    fun <T> spatialBouncy(): SpringSpec<T> = spring(
        dampingRatio = 0.60f,
        stiffness = 460f,
    )

    fun <T> effectsFast(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 1100f,
    )

    fun <T> effectsDefault(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 500f,
    )
}

private val FujiColorScheme = darkColorScheme(
    primary = FujiColors.Emerald,
    onPrimary = FujiColors.Void,
    primaryContainer = FujiColors.EmeraldDim,
    onPrimaryContainer = FujiColors.EmeraldBright,
    secondary = FujiColors.Brass,
    onSecondary = FujiColors.Void,
    secondaryContainer = FujiColors.BrassDim,
    onSecondaryContainer = FujiColors.BrassBright,
    tertiary = FujiColors.Vermilion,
    onTertiary = Color.White,
    background = FujiColors.Bg,
    onBackground = FujiColors.TextPrimary,
    surface = FujiColors.Surface,
    onSurface = FujiColors.TextPrimary,
    surfaceVariant = FujiColors.SurfaceElevated,
    onSurfaceVariant = FujiColors.TextSecondary,
    surfaceContainer = FujiColors.Surface,
    surfaceContainerHigh = FujiColors.SurfaceElevated,
    surfaceContainerLowest = FujiColors.Void,
    outline = FujiColors.Border,
    outlineVariant = FujiColors.BorderBright,
)

private val FujiTypography = Typography(
    headlineSmall = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 23.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.5.sp,
        lineHeight = 21.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        letterSpacing = 0.2.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        letterSpacing = 0.6.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.5.sp,
        letterSpacing = 0.8.sp,
    ),
)

@Composable
fun FujiLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FujiColorScheme,
        typography = FujiTypography,
        content = content,
    )
}
