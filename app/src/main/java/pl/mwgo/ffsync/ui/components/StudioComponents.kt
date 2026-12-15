package pl.mwgo.ffsync.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.ui.shader.DeviceTilt
import pl.mwgo.ffsync.ui.shader.metallicRimBorder
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion

/**
 * Tactile spring-physics container: depresses smoothly on press and rebounds
 * with M3 Expressive spatial spring damping + crisp haptic tick.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TactileSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    cornerRadius: Dp = 18.dp,
    pressedScale: Float = 0.96f,
    haptic: Int = HapticFeedbackConstants.KEYBOARD_TAP,
    backgroundColor: Color = FujiColors.Surface,
    borderColor: Color = FujiColors.Border,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = FujiMotion.spatialFast(),
        label = "tactileScale",
    )
    val shape = RoundedCornerShape(cornerRadius)

    val clickMod = if (onLongClick != null) {
        Modifier.combinedClickable(
            enabled = enabled,
            interactionSource = interaction,
            indication = null,
            onClick = {
                view.performHapticFeedback(haptic)
                onClick()
            },
            onLongClick = {
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongClick()
            },
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            interactionSource = interaction,
            indication = null,
            onClick = {
                view.performHapticFeedback(haptic)
                onClick()
            },
        )
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .clip(shape)
            .background(backgroundColor, shape)
            .border(1.dp, borderColor, shape)
            .then(clickMod),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/** Primary machined Fujifilm hardware action button (Emerald for sync, Vermilion for stop/disconnect). */
@Composable
fun FujiActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    icon: ImageVector? = null,
    height: Dp = 56.dp,
    cornerRadius: Dp = 18.dp,
    tilt: DeviceTilt = DeviceTilt(),
    time: Float = 0f,
) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = FujiMotion.spatialFast(),
        label = "actionScale",
    )
    val shape = RoundedCornerShape(cornerRadius)
    val gradient = remember(destructive) {
        if (destructive) {
            Brush.linearGradient(
                colors = listOf(Color(0xFFEC4738), FujiColors.Vermilion, Color(0xFFA72217)),
            )
        } else {
            Brush.linearGradient(
                colors = listOf(Color(0xFF0AD69A), FujiColors.Emerald, Color(0xFF009A6D)),
            )
        }
    }
    val glowColor = if (destructive) FujiColors.Vermilion else FujiColors.Emerald
    val rimColor = if (destructive) FujiColors.VermilionBright else FujiColors.EmeraldBright
    val fgColor = if (destructive) Color.White else FujiColors.Void

    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .shadow(14.dp, shape, ambientColor = glowColor, spotColor = glowColor)
            .clip(shape)
            .background(gradient, shape)
            .metallicRimBorder(
                cornerRadius = cornerRadius,
                strokeWidth = 1.dp,
                rimColor = rimColor,
                glow = 0.65f,
                tilt = tilt,
                time = time,
            )
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 20.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fgColor, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = text,
                color = fgColor,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.3.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Compact pulsing status dot + monospace pill. */
@Composable
fun StatusPill(
    text: String,
    dotColor: Color,
    modifier: Modifier = Modifier,
    pulsing: Boolean = false,
) {
    val textColor by animateColorAsState(
        targetValue = if (dotColor == FujiColors.TextMuted) FujiColors.TextSecondary else dotColor,
        animationSpec = FujiMotion.effectsFast(),
        label = "pillText",
    )
    val pulseTransition = rememberInfiniteTransition(label = "dotPulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (pulsing) 0.28f else 1f,
        animationSpec = infiniteRepeatable(tween(750, easing = LinearEasing), RepeatMode.Reverse),
        label = "pulseAlpha",
    )

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(FujiColors.Glass)
            .border(0.8.dp, FujiColors.GlassHighlight.copy(alpha = 0.16f), CircleShape)
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.5.dp)
                .graphicsLayer { alpha = pulseAlpha }
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = text,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.7.sp,
            maxLines = 1,
        )
    }
}

/** Monospace optical telemetry chip. */
@Composable
fun TelemetryChip(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = FujiColors.TextPrimary,
    accentBackground: Color? = null,
    onClick: (() -> Unit)? = null,
) {
    val bg = accentBackground ?: FujiColors.Glass
    val border = if (accentBackground != null) color.copy(alpha = 0.38f) else FujiColors.GlassHighlight.copy(alpha = 0.14f)
    val base = modifier
        .clip(CircleShape)
        .background(bg)
        .border(0.8.dp, border, CircleShape)
    val finalMod = if (onClick != null) base.clickable(onClick = onClick) else base
    Box(
        modifier = finalMod.padding(horizontal = 11.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = color,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.5.sp,
            maxLines = 1,
        )
    }
}

/**
 * Floating Liquid-Glass Navigation Bar with M3 Expressive spring-sliding active capsule.
 * Uses lambda `.offset { IntOffset(...) }` to skip recomposition during spring animation.
 */
data class NavItemSpec(val label: String, val icon: ImageVector, val badgeColor: Color? = null)

@Composable
fun FloatingGlassNavBar(
    items: List<NavItemSpec>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    tilt: DeviceTilt,
    time: Float,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val shape = RoundedCornerShape(28.dp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .shadow(20.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
                .clip(shape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xEB1A1F29), Color(0xF5101319)),
                    ),
                )
                .metallicRimBorder(
                    cornerRadius = 28.dp,
                    strokeWidth = 1.dp,
                    rimColor = FujiColors.Emerald,
                    glow = 0.25f,
                    tilt = tilt,
                    time = time,
                )
                .padding(5.dp),
        ) {
            val slotWidth = maxWidth / items.size
            val indicatorOffset by animateDpAsState(
                targetValue = slotWidth * selectedIndex,
                animationSpec = FujiMotion.spatialBouncy(),
                label = "navPillOffset",
            )

            Box(
                modifier = Modifier
                    .offset { IntOffset(indicatorOffset.roundToPx(), 0) }
                    .width(slotWidth)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(23.dp))
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0x3600C48C), Color(0x1800C48C)),
                        ),
                    )
                    .border(
                        0.9.dp,
                        Brush.verticalGradient(
                            colors = listOf(FujiColors.EmeraldBright.copy(alpha = 0.52f), Color.Transparent),
                        ),
                        RoundedCornerShape(23.dp),
                    ),
            )

            Row(modifier = Modifier.fillMaxSize()) {
                items.forEachIndexed { idx, item ->
                    val active = idx == selectedIndex
                    val tint by animateColorAsState(
                        targetValue = if (active) FujiColors.TextPrimary else FujiColors.TextMuted,
                        animationSpec = FujiMotion.effectsFast(),
                        label = "navTint",
                    )
                    val iconScale by animateFloatAsState(
                        targetValue = if (active) 1.08f else 0.96f,
                        animationSpec = FujiMotion.spatialBouncy(),
                        label = "navIconScale",
                    )
                    val interaction = remember { MutableInteractionSource() }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = {
                                    if (!active) {
                                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                        onSelect(idx)
                                    }
                                },
                            ),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = if (active) FujiColors.EmeraldBright else tint,
                                modifier = Modifier
                                    .size(21.dp)
                                    .graphicsLayer {
                                        scaleX = iconScale
                                        scaleY = iconScale
                                    },
                            )
                            if (item.badgeColor != null) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 3.dp, y = (-2).dp)
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(item.badgeColor),
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.label,
                            color = tint,
                            fontSize = 10.5.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * M3 Expressive spring-sliding segmented control for shutter modes & presets.
 */
@Composable
fun ExpressiveSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val outerShape = RoundedCornerShape(16.dp)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(outerShape)
            .background(FujiColors.Surface)
            .border(1.dp, FujiColors.Border, outerShape)
            .padding(4.dp),
    ) {
        val segWidth = maxWidth / options.size
        val offset by animateDpAsState(
            targetValue = segWidth * selectedIndex,
            animationSpec = FujiMotion.spatialBouncy(),
            label = "segOffset",
        )

        Box(
            modifier = Modifier
                .offset { IntOffset(offset.roundToPx(), 0) }
                .width(segWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFF282F3D), Color(0xFF1D222D)),
                    ),
                )
                .border(
                    0.8.dp,
                    FujiColors.GlassHighlight.copy(alpha = 0.22f),
                    RoundedCornerShape(12.dp),
                ),
        )

        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { idx, label ->
                val active = idx == selectedIndex
                val color by animateColorAsState(
                    targetValue = if (active) FujiColors.TextPrimary else FujiColors.TextSecondary,
                    animationSpec = FujiMotion.effectsFast(),
                    label = "segColor",
                )
                val interaction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = {
                                if (!active) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onSelect(idx)
                                }
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = color,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Minimalist monospace section caption. */
@Composable
fun SectionCaption(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text.uppercase(),
        color = FujiColors.TextMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp),
    )
}

/** Single-line minimalist toggle row with haptic click (zero descriptive paragraphs). */
@Composable
fun CleanToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    enabled: Boolean = true,
) {
    val view = LocalView.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onCheckedChange(!checked)
            }
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        ) {
            Text(
                text = title,
                color = if (enabled) FujiColors.TextPrimary else FujiColors.TextMuted,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (badge != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = badge,
                    color = FujiColors.Brass,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onCheckedChange(it)
            },
            colors = SwitchDefaults.colors(
                checkedThumbColor = FujiColors.Void,
                checkedTrackColor = FujiColors.Emerald,
                uncheckedThumbColor = FujiColors.TextSecondary,
                uncheckedTrackColor = FujiColors.SurfaceElevated,
                uncheckedBorderColor = FujiColors.BorderBright,
            ),
        )
    }
}
