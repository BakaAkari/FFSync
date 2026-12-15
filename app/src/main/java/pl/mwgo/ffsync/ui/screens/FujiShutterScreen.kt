package pl.mwgo.ffsync.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.CameraLinkService
import pl.mwgo.ffsync.CameraPhotos
import pl.mwgo.ffsync.NdCalculator
import pl.mwgo.ffsync.Prefs
import pl.mwgo.ffsync.R
import pl.mwgo.ffsync.ShutterSequence
import pl.mwgo.ffsync.ui.components.ExpressiveSegmentedControl
import pl.mwgo.ffsync.ui.components.FujiShutterDial
import pl.mwgo.ffsync.ui.components.TactileSurface
import pl.mwgo.ffsync.ui.components.TelemetryChip
import pl.mwgo.ffsync.ui.shader.DeviceTilt
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion

private val BULB_PREDELAY_STEPS = listOf(0, 2, 5, 10)
private val INTERVAL_EXP_STEPS = listOf(0, 2, 5, 15, 30)

/**
 * Minimalist Fujifilm Remote Shutter (Tab 1) — strict zero-vertical-scroll layout
 * matching Lumix Link's RemoteScreen calm proportions:
 * 1. Top 4-mode M3 Expressive segmented control (Single / Timer / Bulb / Interval)
 * 2. Compact inline parameter rack (expands smoothly for Timer / Bulb / Interval)
 * 3. Live sequence telemetry & emergency stop bar (only when running or just finished)
 * 4. Centered Fujifilm machined top-plate shutter dial
 */
@Composable
fun FujiShutterScreen(
    stateTick: Int,
    tilt: DeviceTilt,
    onToast: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val view = LocalView.current
    val prefs = remember(context) { Prefs(context) }

    // 0 = Single, 1 = Self-Timer, 2 = Bulb, 3 = Interval
    var selectedMode by remember { mutableIntStateOf(0) }
    var timerDelay by remember { mutableIntStateOf(prefs.proDelay) }
    var bulbDelay by remember { mutableIntStateOf(prefs.proBulbDelay) }
    var bulbSec by remember { mutableIntStateOf(prefs.proBulbSec) }
    var intervalSec by remember { mutableIntStateOf(prefs.proIntervalSec) }
    var shotCount by remember { mutableIntStateOf(prefs.proShotCount) }
    var intervalBulbSec by remember { mutableIntStateOf(prefs.proIntervalBulbSec) }
    var manualHeld by remember { mutableStateOf(false) }
    var showNdModal by remember { mutableStateOf(false) }

    val bleReady = remember(stateTick) { CameraLinkService.instance?.ready == true }
    val wifiActive = remember(stateTick) { CameraPhotos.active }
    val seqState = remember(stateTick) { CameraLinkService.currentSequenceState() }
    val running = seqState as? ShutterSequence.State.Running
    val finished = seqState as? ShutterSequence.State.Finished
    val dialEnabled = (bleReady && !wifiActive) || running != null

    val exposing = manualHeld || (running != null && running.shutterHeld)
    val dialProgress = when {
        running == null -> 0f
        running.phaseTotalMs <= 0L -> 0f
        running.phase == ShutterSequence.Phase.EXPOSING ->
            ((running.phaseTotalMs - running.remainingMs).toFloat() / running.phaseTotalMs).coerceIn(0f, 1f)
        else -> (running.remainingMs.toFloat() / running.phaseTotalMs).coerceIn(0f, 1f)
    }

    val (centerLabel, subLabel) = when {
        running != null -> {
            val clock = NdCalculator.formatClock(running.remainingMs)
            val elapsed = NdCalculator.formatClock(running.phaseTotalMs - running.remainingMs, ceil = false)
            when {
                running.plan.mode == ShutterSequence.Mode.BULB && running.phase == ShutterSequence.Phase.EXPOSING ->
                    elapsed to NdCalculator.formatClock(running.phaseTotalMs)
                running.plan.mode == ShutterSequence.Mode.INTERVAL -> {
                    val frameTag = if (running.plan.shotCount > 0) "${running.shotIndex}/${running.plan.shotCount}"
                    else "#${running.shotIndex}"
                    clock to frameTag
                }
                else -> clock to stringResource(R.string.shutter_dial_stop)
            }
        }
        !bleReady -> stringResource(R.string.shutter_dial_offline) to ""
        wifiActive -> "WI-FI" to ""
        selectedMode == 0 -> (if (manualHeld) stringResource(R.string.shutter_dial_hold) else stringResource(R.string.shutter_dial_fire)) to
            stringResource(R.string.shutter_dial_ready)
        selectedMode == 1 -> "${timerDelay}s" to stringResource(R.string.shutter_dial_start)
        selectedMode == 2 -> NdCalculator.formatExposure(bulbSec) to stringResource(R.string.shutter_dial_start)
        else -> {
            val shots = if (shotCount == 0) "∞" else "${shotCount}F"
            "${intervalSec}s" to shots
        }
    }

    val modeOptions = listOf(
        stringResource(R.string.shutter_mode_single),
        stringResource(R.string.shutter_mode_timer),
        stringResource(R.string.shutter_mode_bulb),
        stringResource(R.string.shutter_mode_interval),
    )

    fun startCurrentPlan() {
        val service = CameraLinkService.instance
        if (service == null || !service.ready || CameraPhotos.active) {
            onToast(resources.getString(R.string.pro_start_failed))
            return
        }
        val plan = when (selectedMode) {
            1 -> ShutterSequence.Plan(mode = ShutterSequence.Mode.SELF_TIMER, delaySec = timerDelay)
            2 -> ShutterSequence.Plan(mode = ShutterSequence.Mode.BULB, delaySec = bulbDelay, exposureSec = bulbSec)
            else -> ShutterSequence.Plan(
                mode = ShutterSequence.Mode.INTERVAL,
                delaySec = 0,
                exposureSec = intervalBulbSec,
                intervalSec = intervalSec,
                shotCount = shotCount,
            )
        }
        if (!service.startSequence(plan)) {
            onToast(resources.getString(R.string.pro_start_failed))
        }
        onRefresh()
    }

    fun stopRunning() {
        val service = CameraLinkService.instance ?: return
        if (service.sequenceState is ShutterSequence.State.Running) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            service.stopSequence()
            onToast(resources.getString(R.string.pro_emergency_stopped))
            onRefresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = 8.dp, bottom = 104.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 1. M3 Expressive Spring-Sliding Mode Selector
        ExpressiveSegmentedControl(
            options = modeOptions,
            selectedIndex = selectedMode,
            onSelect = { idx ->
                selectedMode = idx
                when (idx) {
                    1 -> prefs.proMode = ShutterSequence.Mode.SELF_TIMER
                    2 -> prefs.proMode = ShutterSequence.Mode.BULB
                    3 -> prefs.proMode = ShutterSequence.Mode.INTERVAL
                }
            },
        )

        // 2. Compact Mode Parameter Rack (strictly <= 140dp, zero scroll)
        AnimatedVisibility(
            visible = selectedMode != 0,
            enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
            exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(FujiColors.Surface)
                    .border(1.dp, FujiColors.Border, RoundedCornerShape(18.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                AnimatedContent(
                    targetState = selectedMode,
                    transitionSpec = { fadeIn(FujiMotion.effectsFast()) togetherWith fadeOut(FujiMotion.effectsFast()) },
                    label = "shutterParamContent",
                ) { mode ->
                    when (mode) {
                        1 -> {
                            // Self-Timer: 2 compact rows
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                CompactStepperRow(
                                    label = stringResource(R.string.pro_label_delay),
                                    valueText = "${timerDelay}s",
                                    onMinus = {
                                        timerDelay = ShutterSequence.stepDelay(timerDelay, up = false)
                                        prefs.proDelay = timerDelay
                                    },
                                    onPlus = {
                                        timerDelay = ShutterSequence.stepDelay(timerDelay, up = true)
                                        prefs.proDelay = timerDelay
                                    },
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(2, 5, 10, 15, 30).forEach { sec ->
                                        CompactPresetPill(
                                            label = "${sec}s",
                                            active = timerDelay == sec,
                                            onClick = {
                                                timerDelay = sec
                                                prefs.proDelay = sec
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }

                        2 -> {
                            // Bulb: exposure stepper + presets + clickable pre-delay cycle pill + ND chip
                            val delayText = if (bulbDelay == 0) {
                                stringResource(R.string.pro_none)
                            } else {
                                "${bulbDelay}s"
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                CompactStepperRow(
                                    label = stringResource(R.string.pro_label_exposure),
                                    valueText = NdCalculator.formatExposure(bulbSec),
                                    onMinus = {
                                        bulbSec = ShutterSequence.stepBulb(bulbSec, up = false)
                                        prefs.proBulbSec = bulbSec
                                    },
                                    onPlus = {
                                        bulbSec = ShutterSequence.stepBulb(bulbSec, up = true)
                                        prefs.proBulbSec = bulbSec
                                    },
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(15, 30, 60).forEach { sec ->
                                        CompactPresetPill(
                                            label = "${sec}s",
                                            active = bulbSec == sec,
                                            onClick = {
                                                bulbSec = sec
                                                prefs.proBulbSec = sec
                                            },
                                        )
                                    }
                                    Spacer(Modifier.weight(1f))
                                    TelemetryChip(
                                        text = stringResource(R.string.shutter_predelay_chip, delayText),
                                        color = if (bulbDelay > 0) FujiColors.EmeraldBright else FujiColors.TextSecondary,
                                        accentBackground = if (bulbDelay > 0) FujiColors.EmeraldDim else null,
                                        onClick = {
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                            val curIdx = BULB_PREDELAY_STEPS.indexOf(bulbDelay)
                                            bulbDelay = BULB_PREDELAY_STEPS[(curIdx + 1) % BULB_PREDELAY_STEPS.size]
                                            prefs.proBulbDelay = bulbDelay
                                        },
                                    )
                                    TelemetryChip(
                                        text = stringResource(R.string.shutter_nd_chip),
                                        color = FujiColors.BrassBright,
                                        accentBackground = FujiColors.BrassDim,
                                        onClick = {
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                            showNdModal = true
                                        },
                                    )
                                }
                            }
                        }

                        else -> {
                            // Intervalometer: 2 compact steppers + 1-line frame exposure & total duration
                            val sanitized = ShutterSequence.Plan(
                                mode = ShutterSequence.Mode.INTERVAL,
                                exposureSec = intervalBulbSec,
                                intervalSec = intervalSec,
                                shotCount = shotCount,
                            ).sanitized()
                            val totalMs = sanitized.estimatedTotalMs()
                            val frameExpLabel = if (intervalBulbSec == 0) {
                                stringResource(R.string.pro_in_camera)
                            } else {
                                "${intervalBulbSec}s"
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                CompactStepperRow(
                                    label = stringResource(R.string.pro_label_interval),
                                    valueText = NdCalculator.formatExposure(intervalSec),
                                    onMinus = {
                                        intervalSec = ShutterSequence.stepInterval(intervalSec, up = false)
                                        if (intervalBulbSec > 0 && intervalSec < intervalBulbSec + ShutterSequence.INTERVAL_PAD_SEC) {
                                            intervalSec = intervalBulbSec + ShutterSequence.INTERVAL_PAD_SEC
                                        }
                                        prefs.proIntervalSec = intervalSec
                                    },
                                    onPlus = {
                                        intervalSec = ShutterSequence.stepInterval(intervalSec, up = true)
                                        prefs.proIntervalSec = intervalSec
                                    },
                                )
                                CompactStepperRow(
                                    label = stringResource(R.string.pro_label_shots),
                                    valueText = if (shotCount == 0) "∞" else "$shotCount",
                                    onMinus = {
                                        shotCount = ShutterSequence.stepShots(shotCount, up = false)
                                        prefs.proShotCount = shotCount
                                    },
                                    onPlus = {
                                        shotCount = ShutterSequence.stepShots(shotCount, up = true)
                                        prefs.proShotCount = shotCount
                                    },
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    TelemetryChip(
                                        text = stringResource(R.string.shutter_frame_exp_chip, frameExpLabel),
                                        color = if (intervalBulbSec > 0) FujiColors.EmeraldBright else FujiColors.TextSecondary,
                                        accentBackground = if (intervalBulbSec > 0) FujiColors.EmeraldDim else null,
                                        onClick = {
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                            val curIdx = INTERVAL_EXP_STEPS.indexOf(intervalBulbSec)
                                            val next = INTERVAL_EXP_STEPS[(curIdx + 1) % INTERVAL_EXP_STEPS.size]
                                            intervalBulbSec = next
                                            prefs.proIntervalBulbSec = next
                                            if (next > 0 && intervalSec < next + ShutterSequence.INTERVAL_PAD_SEC) {
                                                intervalSec = next + ShutterSequence.INTERVAL_PAD_SEC
                                                prefs.proIntervalSec = intervalSec
                                            }
                                        },
                                    )
                                    Text(
                                        text = totalMs?.let { NdCalculator.formatClock(it) } ?: "∞",
                                        color = FujiColors.BrassBright,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Active Sequence Live Bar (matches Lumix RemoteScreen single-line live bar)
        AnimatedVisibility(
            visible = running != null || finished != null,
            enter = expandVertically(FujiMotion.spatialFast()) + fadeIn(FujiMotion.effectsFast()),
            exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(FujiColors.Void)
                    .border(1.dp, FujiColors.Border, RoundedCornerShape(14.dp))
                    .padding(start = 14.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val dot = when {
                    running?.shutterHeld == true -> FujiColors.VermilionBright
                    finished?.aborted == true -> FujiColors.Amber
                    else -> FujiColors.Emerald
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dot),
                )
                Spacer(Modifier.width(10.dp))
                val msg = when {
                    running != null -> {
                        val phaseStr = when (running.phase) {
                            ShutterSequence.Phase.COUNTDOWN -> stringResource(
                                if (running.plan.mode == ShutterSequence.Mode.SELF_TIMER) R.string.pro_phase_countdown
                                else R.string.pro_phase_predelay,
                            )
                            ShutterSequence.Phase.EXPOSING -> stringResource(
                                if (running.plan.holdMs > ShutterSequence.TAP_MS) R.string.pro_phase_exposing
                                else R.string.pro_phase_firing,
                            )
                            ShutterSequence.Phase.INTERVAL_WAIT -> stringResource(R.string.pro_phase_wait)
                        }
                        "$phaseStr · ${NdCalculator.formatClock(running.remainingMs)}"
                    }
                    finished != null -> {
                        val res = when (finished.reason) {
                            ShutterSequence.FinishReason.COMPLETED -> R.string.pro_finished_completed
                            ShutterSequence.FinishReason.USER_STOPPED -> R.string.pro_finished_stopped
                            ShutterSequence.FinishReason.DISCONNECTED -> R.string.pro_finished_disconnected
                            ShutterSequence.FinishReason.WIFI_ACTIVE -> R.string.pro_finished_wifi
                        }
                        stringResource(res, finished.shotsCompleted)
                    }
                    else -> ""
                }
                Text(
                    text = msg,
                    color = FujiColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (running != null) {
                    Spacer(Modifier.width(8.dp))
                    TactileSurface(
                        onClick = { stopRunning() },
                        cornerRadius = 10.dp,
                        backgroundColor = FujiColors.VermilionDim,
                        borderColor = FujiColors.Vermilion.copy(alpha = 0.6f),
                        haptic = HapticFeedbackConstants.LONG_PRESS,
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.pro_stop),
                            color = FujiColors.VermilionBright,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))

        // 4. Centerpiece Fujifilm Machined Top-Plate Shutter Dial
        FujiShutterDial(
            centerLabel = centerLabel,
            subLabel = subLabel,
            progress = dialProgress,
            activeRun = running != null,
            exposing = exposing,
            enabled = dialEnabled,
            tilt = tilt,
            diameter = 208.dp,
            onPressDown = {
                if (running != null) {
                    stopRunning()
                    return@FujiShutterDial
                }
                if (selectedMode == 0) {
                    val link = CameraLinkService.instance?.takeIf { it.ready } ?: return@FujiShutterDial
                    if (!CameraPhotos.active) {
                        manualHeld = true
                        link.shutter(true)
                    }
                }
            },
            onPressUp = { cancelled ->
                if (selectedMode == 0) {
                    if (manualHeld) {
                        manualHeld = false
                        CameraLinkService.instance?.shutter(false)
                    }
                } else if (!cancelled && running == null) {
                    startCurrentPlan()
                }
            },
        )

        Spacer(Modifier.weight(1f))
    }

    if (showNdModal) {
        NdCalculatorModal(
            initialBaseIdx = prefs.proNdBase,
            initialStopIdx = prefs.proNdStop,
            onApplyBulbSeconds = { appliedSec, baseIdx, stopIdx ->
                bulbSec = appliedSec
                prefs.proBulbSec = appliedSec
                prefs.proNdBase = baseIdx
                prefs.proNdStop = stopIdx
                onToast(resources.getString(R.string.pro_nd_filled, NdCalculator.formatExposure(appliedSec)))
            },
            onDismiss = { showNdModal = false },
        )
    }
}

@Composable
private fun CompactStepperRow(
    label: String,
    valueText: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = FujiColors.TextSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
        TactileSurface(
            onClick = onMinus,
            cornerRadius = 10.dp,
            backgroundColor = FujiColors.SurfaceElevated,
            borderColor = FujiColors.BorderBright,
            haptic = HapticFeedbackConstants.CLOCK_TICK,
            modifier = Modifier.size(34.dp),
        ) {
            Text("−", color = FujiColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            text = valueText,
            color = FujiColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(74.dp),
        )
        TactileSurface(
            onClick = onPlus,
            cornerRadius = 10.dp,
            backgroundColor = FujiColors.SurfaceElevated,
            borderColor = FujiColors.BorderBright,
            haptic = HapticFeedbackConstants.CLOCK_TICK,
            modifier = Modifier.size(34.dp),
        ) {
            Text("+", color = FujiColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CompactPresetPill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    Box(
        modifier = modifier
            .height(30.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (active) FujiColors.EmeraldDim else FujiColors.SurfaceElevated)
            .border(
                1.dp,
                if (active) FujiColors.Emerald else FujiColors.Border,
                RoundedCornerShape(9.dp),
            )
            .clickable {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) FujiColors.EmeraldBright else FujiColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}
