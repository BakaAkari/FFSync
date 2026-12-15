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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.CameraLinkService
import pl.mwgo.ffsync.CameraPhotos
import pl.mwgo.ffsync.NdCalculator
import pl.mwgo.ffsync.Prefs
import pl.mwgo.ffsync.R
import pl.mwgo.ffsync.ShutterSequence
import pl.mwgo.ffsync.ui.components.ExpressiveSegmentedControl
import pl.mwgo.ffsync.ui.components.FujiIcons
import pl.mwgo.ffsync.ui.components.FujiShutterDial
import pl.mwgo.ffsync.ui.components.StatusPill
import pl.mwgo.ffsync.ui.components.TactileSurface
import pl.mwgo.ffsync.ui.components.TelemetryChip
import pl.mwgo.ffsync.ui.shader.DeviceTilt
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion

/**
 * Minimalist Fujifilm Pro Remote Shutter (Tab 1):
 * - 4-mode spring segmented control: Single / Self-Timer / Bulb / Timelapse.
 * - Centerpiece Fujifilm machined top-plate shutter dial (direct BLE hold in Single mode,
 *   start/emergency-stop sequence in Timer / Bulb / Timelapse).
 * - Compact monospace presets & steppers + ND filter calculator modal for Bulb.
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
    var selectedMode by remember {
        mutableIntStateOf(
            when (prefs.proMode) {
                ShutterSequence.Mode.SELF_TIMER -> 1
                ShutterSequence.Mode.BULB -> 2
                ShutterSequence.Mode.INTERVAL -> 3
            },
        )
    }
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
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(top = 6.dp, bottom = 108.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 4-mode M3 Expressive Spring Segmented Control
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

        Spacer(Modifier.height(14.dp))

        // Compact link / active sequence status pill
        val (statusText, statusDot, statusPulse) = when {
            running != null -> {
                val phaseStr = when (running.phase) {
                    ShutterSequence.Phase.COUNTDOWN -> stringResource(
                        if (running.plan.mode == ShutterSequence.Mode.SELF_TIMER) R.string.pro_phase_countdown else R.string.pro_phase_predelay,
                    )
                    ShutterSequence.Phase.EXPOSING -> stringResource(
                        if (running.plan.holdMs > ShutterSequence.TAP_MS) R.string.pro_phase_exposing else R.string.pro_phase_firing,
                    )
                    ShutterSequence.Phase.INTERVAL_WAIT -> stringResource(R.string.pro_phase_wait)
                }
                Triple(phaseStr, if (running.shutterHeld) FujiColors.VermilionBright else FujiColors.Emerald, true)
            }
            finished != null -> {
                val res = when (finished.reason) {
                    ShutterSequence.FinishReason.COMPLETED -> R.string.pro_finished_completed
                    ShutterSequence.FinishReason.USER_STOPPED -> R.string.pro_finished_stopped
                    ShutterSequence.FinishReason.DISCONNECTED -> R.string.pro_finished_disconnected
                    ShutterSequence.FinishReason.WIFI_ACTIVE -> R.string.pro_finished_wifi
                }
                Triple(
                    stringResource(res, finished.shotsCompleted),
                    if (finished.aborted) FujiColors.Amber else FujiColors.Emerald,
                    false,
                )
            }
            wifiActive -> Triple(stringResource(R.string.pro_pill_wifi), FujiColors.Amber, false)
            bleReady -> Triple(stringResource(R.string.status_bluetooth), FujiColors.Emerald, false)
            else -> Triple(stringResource(R.string.pro_pill_offline), FujiColors.TextMuted, false)
        }
        StatusPill(text = statusText, dotColor = statusDot, pulsing = statusPulse)

        Spacer(Modifier.height(22.dp))

        // Centerpiece Fujifilm Machined Top-Plate Shutter Dial
        FujiShutterDial(
            centerLabel = centerLabel,
            subLabel = subLabel,
            progress = dialProgress,
            activeRun = running != null,
            exposing = exposing,
            enabled = dialEnabled,
            tilt = tilt,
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

        // Emergency stop bar while sequence is running
        AnimatedVisibility(
            visible = running != null,
            enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
            exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
        ) {
            TactileSurface(
                onClick = { stopRunning() },
                cornerRadius = 15.dp,
                backgroundColor = FujiColors.VermilionDim,
                borderColor = FujiColors.Vermilion.copy(alpha = 0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp)
                    .height(48.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(FujiIcons.Stop, null, tint = FujiColors.VermilionBright, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.pro_stop_release),
                        color = FujiColors.VermilionBright,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        Spacer(Modifier.height(22.dp))

        // Mode-specific precision parameter rack (zero verbose paragraphs)
        AnimatedContent(
            targetState = selectedMode,
            transitionSpec = {
                fadeIn(FujiMotion.effectsFast()) togetherWith fadeOut(FujiMotion.effectsFast())
            },
            label = "shutterModeRack",
            modifier = Modifier.fillMaxWidth(),
        ) { mode ->
            when (mode) {
                0 -> {
                    // Single mode: clean minimal telemetry bar only
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        TelemetryChip(
                            text = if (bleReady && !wifiActive) "BLE · DIRECT" else stringResource(R.string.shutter_avail_bluetooth),
                            color = if (bleReady && !wifiActive) FujiColors.Emerald else FujiColors.TextMuted,
                            accentBackground = if (bleReady && !wifiActive) FujiColors.EmeraldDim else null,
                        )
                    }
                }

                1 -> {
                    // Self-Timer presets & stepper
                    ParameterCard {
                        StepperParameterRow(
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
                        Spacer(Modifier.height(10.dp))
                        PresetPillRow(
                            items = listOf(2 to "2s", 5 to "5s", 10 to "10s", 15 to "15s", 30 to "30s"),
                            selectedValue = timerDelay,
                            onSelect = {
                                timerDelay = it
                                prefs.proDelay = it
                            },
                        )
                    }
                }

                2 -> {
                    // Bulb exposure + pre-delay + ND calculator trigger
                    ParameterCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.pro_label_exposure),
                                color = FujiColors.TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                letterSpacing = 0.8.sp,
                            )
                            TelemetryChip(
                                text = stringResource(R.string.pro_nd_title),
                                color = FujiColors.BrassBright,
                                accentBackground = FujiColors.BrassDim,
                                onClick = { showNdModal = true },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        StepperParameterRow(
                            label = stringResource(R.string.pro_readout_exposure),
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
                        Spacer(Modifier.height(10.dp))
                        PresetPillRow(
                            items = listOf(4 to "4s", 15 to "15s", 30 to "30s", 60 to "1m", 120 to "2m", 240 to "4m"),
                            selectedValue = bulbSec,
                            onSelect = {
                                bulbSec = it
                                prefs.proBulbSec = it
                            },
                        )
                        Spacer(Modifier.height(14.dp))
                        PresetPillRow(
                            label = stringResource(R.string.pro_label_predelay),
                            items = listOf(0 to stringResource(R.string.pro_none), 2 to "2s", 5 to "5s", 10 to "10s"),
                            selectedValue = bulbDelay,
                            onSelect = {
                                bulbDelay = it
                                prefs.proBulbDelay = it
                            },
                        )
                    }
                }

                else -> {
                    // Intervalometer (Timelapse)
                    val sanitized = ShutterSequence.Plan(
                        mode = ShutterSequence.Mode.INTERVAL,
                        exposureSec = intervalBulbSec,
                        intervalSec = intervalSec,
                        shotCount = shotCount,
                    ).sanitized()
                    val totalMs = sanitized.estimatedTotalMs()
                    ParameterCard {
                        StepperParameterRow(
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
                        Spacer(Modifier.height(12.dp))
                        StepperParameterRow(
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
                        Spacer(Modifier.height(10.dp))
                        PresetPillRow(
                            items = listOf(0 to "∞", 30 to "30", 60 to "60", 120 to "120", 300 to "300"),
                            selectedValue = shotCount,
                            onSelect = {
                                shotCount = it
                                prefs.proShotCount = it
                            },
                        )
                        Spacer(Modifier.height(12.dp))
                        PresetPillRow(
                            label = stringResource(R.string.pro_label_frame_exposure),
                            items = listOf(0 to stringResource(R.string.pro_in_camera), 2 to "2s", 5 to "5s", 15 to "15s", 30 to "30s"),
                            selectedValue = intervalBulbSec,
                            onSelect = { exp ->
                                intervalBulbSec = exp
                                prefs.proIntervalBulbSec = exp
                                if (exp > 0 && intervalSec < exp + ShutterSequence.INTERVAL_PAD_SEC) {
                                    intervalSec = exp + ShutterSequence.INTERVAL_PAD_SEC
                                    prefs.proIntervalSec = intervalSec
                                }
                            },
                        )
                        if (totalMs != null) {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.pro_readout_total),
                                    color = FujiColors.TextMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.5.sp,
                                    letterSpacing = 0.8.sp,
                                )
                                Text(
                                    text = NdCalculator.formatClock(totalMs),
                                    color = FujiColors.BrassBright,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }
        }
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
private fun ParameterCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(FujiColors.Surface)
            .border(1.dp, FujiColors.Border, RoundedCornerShape(20.dp))
            .padding(16.dp),
    ) {
        content()
    }
}

@Composable
private fun StepperParameterRow(
    label: String,
    valueText: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            color = FujiColors.TextSecondary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TactileSurface(
                onClick = onMinus,
                cornerRadius = 11.dp,
                backgroundColor = FujiColors.SurfaceElevated,
                borderColor = FujiColors.BorderBright,
                haptic = HapticFeedbackConstants.CLOCK_TICK,
                modifier = Modifier.size(36.dp),
            ) {
                Text("−", color = FujiColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                text = valueText,
                color = FujiColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            TactileSurface(
                onClick = onPlus,
                cornerRadius = 11.dp,
                backgroundColor = FujiColors.SurfaceElevated,
                borderColor = FujiColors.BorderBright,
                haptic = HapticFeedbackConstants.CLOCK_TICK,
                modifier = Modifier.size(36.dp),
            ) {
                Text("+", color = FujiColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun PresetPillRow(
    items: List<Pair<Int, String>>,
    selectedValue: Int,
    onSelect: (Int) -> Unit,
    label: String? = null,
) {
    val view = LocalView.current
    Column(modifier = Modifier.fillMaxWidth()) {
        if (label != null) {
            Text(
                text = label,
                color = FujiColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                letterSpacing = 0.7.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            items.forEach { (value, text) ->
                val selected = value == selectedValue
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(11.dp))
                        .background(if (selected) FujiColors.EmeraldDim else FujiColors.SurfaceElevated)
                        .border(
                            1.dp,
                            if (selected) FujiColors.Emerald else FujiColors.Border,
                            RoundedCornerShape(11.dp),
                        )
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(value)
                        }
                        .padding(horizontal = 13.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = text,
                        color = if (selected) FujiColors.EmeraldBright else FujiColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}
