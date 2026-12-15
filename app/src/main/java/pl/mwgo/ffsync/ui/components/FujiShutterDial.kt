package pl.mwgo.ffsync.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.ui.shader.DeviceTilt
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Fujifilm GFX / X-series inspired Machined Top-Plate Shutter Dial:
 * - Knurled 60-tick brushed titanium outer bezel with warm brass 12-o'clock index.
 * - Anodized Fujifilm vermilion inner accent ring + live emerald/vermilion exposure arc.
 * - Concave brushed silver shutter release core that responds to device tilt & spring depression.
 */
@Composable
fun FujiShutterDial(
    centerLabel: String,
    subLabel: String,
    progress: Float,
    activeRun: Boolean,
    exposing: Boolean,
    enabled: Boolean,
    tilt: DeviceTilt,
    onPressDown: () -> Unit,
    onPressUp: (cancelled: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    diameter: Dp = 232.dp,
) {
    val view = LocalView.current
    var pressed by remember { mutableStateOf(false) }

    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.94f else 1f,
        animationSpec = FujiMotion.spatialBouncy(),
        label = "fujiDialScale",
    )
    val smoothProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = FujiMotion.effectsFast(),
        label = "fujiDialProgress",
    )
    val coreTextColor by animateColorAsState(
        targetValue = if (exposing) Color.White else Color(0xFF0C0E13),
        animationSpec = FujiMotion.effectsFast(),
        label = "fujiDialText",
    )

    Box(
        modifier = modifier
            .size(diameter)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.52f
            }
            .pointerInput(enabled, onPressDown, onPressUp) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onPressDown()
                    var cancelled = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            cancelled = change == null
                            break
                        }
                    }
                    pressed = false
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
                    onPressUp(cancelled)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = minOf(size.width, size.height) / 2f - 4.dp.toPx()

            val sx = tilt.x * r * 0.58f
            val sy = tilt.y * r * 0.58f

            // Ambient halo while sequence or exposure is active
            if (exposing || activeRun) {
                val glowColor = if (exposing) FujiColors.Vermilion else FujiColors.Emerald
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glowColor.copy(alpha = 0.34f), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = r * 1.08f,
                    ),
                    radius = r * 1.08f,
                    center = Offset(cx, cy),
                )
            }

            // Machined dark gunmetal outer bezel
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(Color(0xFF3E4554), Color(0xFF212630), Color(0xFF12151B)),
                    start = Offset(cx - r + sx, cy - r + sy),
                    end = Offset(cx + r + sx, cy + r + sy),
                ),
                radius = r,
                center = Offset(cx, cy),
            )

            // Precision knurling ticks (60 radial notches around the bezel, brass top index)
            val tickOuter = r * 0.965f
            for (i in 0 until 60) {
                val angleRad = (i * 6.0 - 90.0) * PI / 180.0
                val isTop = i == 0
                val isMajor = i % 5 == 0
                val tickInner = when {
                    isTop -> r * 0.855f
                    isMajor -> r * 0.885f
                    else -> r * 0.915f
                }
                val tickColor = when {
                    isTop -> FujiColors.BrassBright
                    isMajor -> FujiColors.Silver.copy(alpha = 0.58f)
                    else -> FujiColors.TextMuted.copy(alpha = 0.42f)
                }
                val tickWidth = when {
                    isTop -> 2.4.dp.toPx()
                    isMajor -> 1.4.dp.toPx()
                    else -> 0.9.dp.toPx()
                }
                drawLine(
                    color = tickColor,
                    start = Offset(cx + (cos(angleRad) * tickInner).toFloat(), cy + (sin(angleRad) * tickInner).toFloat()),
                    end = Offset(cx + (cos(angleRad) * tickOuter).toFloat(), cy + (sin(angleRad) * tickOuter).toFloat()),
                    strokeWidth = tickWidth,
                    cap = StrokeCap.Round,
                )
            }

            // Specular edge bevel
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(Color.White.copy(alpha = 0.35f), Color.Transparent, Color.Black.copy(alpha = 0.55f)),
                    start = Offset(cx - r + sx, cy - r + sy),
                    end = Offset(cx + r, cy + r),
                ),
                radius = r - 0.8.dp.toPx(),
                center = Offset(cx, cy),
                style = Stroke(width = 1.1.dp.toPx()),
            )

            // Recessed obsidian well
            drawCircle(
                color = Color(0xFF0A0C10),
                radius = r * 0.81f,
                center = Offset(cx, cy),
            )

            // Anodized vermilion accent collar (classic Fujifilm soft-release ring)
            val ringRadius = r * 0.695f
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(FujiColors.VermilionBright, FujiColors.Vermilion, FujiColors.VermilionDeep),
                    start = Offset(cx - ringRadius + sx, cy - ringRadius + sy),
                    end = Offset(cx + ringRadius + sx, cy + ringRadius + sy),
                ),
                radius = ringRadius,
                center = Offset(cx, cy),
                style = Stroke(width = r * 0.095f),
            )

            // Live sequence / exposure progress sweep arc
            if (activeRun && smoothProgress > 0f) {
                val pr = r * 0.835f
                val arcColor = if (exposing) FujiColors.VermilionBright else FujiColors.Emerald
                drawArc(
                    color = arcColor,
                    startAngle = -90f,
                    sweepAngle = 360f * smoothProgress,
                    useCenter = false,
                    topLeft = Offset(cx - pr, cy - pr),
                    size = Size(pr * 2f, pr * 2f),
                    style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            // Brushed titanium/silver concave shutter release core
            val coreR = r * (if (pressed && enabled) 0.555f else 0.585f)
            if (exposing) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(FujiColors.VermilionBright, FujiColors.Vermilion, FujiColors.VermilionDeep),
                        center = Offset(cx + sx * 0.25f, cy + sy * 0.25f),
                        radius = coreR * 1.2f,
                    ),
                    radius = coreR,
                    center = Offset(cx, cy),
                )
            } else {
                drawCircle(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFFF3F6FA), Color(0xFFC8D0DA), Color(0xFF939DAC)),
                        start = Offset(cx - coreR + sx, cy - coreR + sy),
                        end = Offset(cx + coreR, cy + coreR),
                    ),
                    radius = coreR,
                    center = Offset(cx, cy),
                )
                // Concentric spun-metal micro-groove
                drawCircle(
                    color = Color.White.copy(alpha = 0.44f),
                    radius = coreR * 0.78f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.dp.toPx()),
                )
                drawCircle(
                    color = Color.Black.copy(alpha = 0.10f),
                    radius = coreR * 0.62f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 0.8.dp.toPx()),
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (centerLabel.isNotEmpty()) {
                Text(
                    text = centerLabel,
                    color = coreTextColor,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                )
            }
            if (subLabel.isNotEmpty()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subLabel,
                    color = if (exposing) Color.White.copy(alpha = 0.82f) else Color(0xFF475162),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                )
            }
        }
    }
}
