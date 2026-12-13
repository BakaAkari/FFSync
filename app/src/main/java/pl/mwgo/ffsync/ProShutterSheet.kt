package pl.mwgo.ffsync

import android.content.Context
import android.content.res.ColorStateList
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import pl.mwgo.ffsync.ShutterSequence.Mode
import pl.mwgo.ffsync.ShutterSequence.Phase
import pl.mwgo.ffsync.ShutterSequence.State
import pl.mwgo.ffsync.databinding.IncludeProStepperBinding
import pl.mwgo.ffsync.databinding.SheetProShutterBinding

/**
 * The dock's pro shutter: sets up a self-timer, bulb or timelapse run, starts
 * it in [CameraLinkService] and follows it live. The run belongs to the
 * service; closing this sheet or the screen leaves it going.
 */
class ProShutterSheet(private val context: Context, onDismiss: () -> Unit) {

    private val prefs = Prefs(context)
    private val views = SheetProShutterBinding.inflate(LayoutInflater.from(context))
    private val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_FFSync_StudioSheet)

    private var mode = prefs.proMode
    private var delay = prefs.proDelay.coerceIn(1, ShutterSequence.MAX_DELAY_SEC)
    private var bulbDelay = prefs.proBulbDelay.coerceIn(0, ShutterSequence.MAX_DELAY_SEC)
    private var bulbSec = prefs.proBulbSec.coerceIn(1, ShutterSequence.MAX_EXPOSURE_SEC)
    private var intervalSec = prefs.proIntervalSec.coerceIn(ShutterSequence.MIN_INTERVAL_SEC, ShutterSequence.MAX_INTERVAL_SEC)
    private var shotCount = prefs.proShotCount.coerceIn(0, ShutterSequence.MAX_SHOTS)
    private var frameSec = prefs.proIntervalBulbSec.coerceIn(0, ShutterSequence.MAX_EXPOSURE_SEC)
    private var ndBase = prefs.proNdBase.coerceIn(NdCalculator.BASE_SPEEDS.indices)
    private var ndStop = prefs.proNdStop.coerceIn(NdCalculator.ND_STOPS.indices)

    init {
        dialog.setContentView(views.root)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.setOnDismissListener { onDismiss() }
        views.modeTimer.setOnClickListener { chooseMode(Mode.SELF_TIMER) }
        views.modeBulb.setOnClickListener { chooseMode(Mode.BULB) }
        views.modeInterval.setOnClickListener { chooseMode(Mode.INTERVAL) }
        stepper(views.timerStepper) { up -> delay = ShutterSequence.stepDelay(delay, up) }
        stepper(views.bulbStepper) { up -> bulbSec = ShutterSequence.stepBulb(bulbSec, up) }
        stepper(views.intervalStepper) { up -> intervalSec = ShutterSequence.stepInterval(intervalSec, up) }
        stepper(views.shotStepper) { up -> shotCount = ShutterSequence.stepShots(shotCount, up) }
        stepper(views.ndBaseStepper) { up ->
            ndBase = (ndBase + if (up) 1 else -1).coerceIn(NdCalculator.BASE_SPEEDS.indices)
        }
        views.ndFill.setOnClickListener {
            bulbSec = ndSeconds()
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            Toast.makeText(context, context.getString(R.string.pro_nd_filled, NdCalculator.formatExposure(bulbSec)), Toast.LENGTH_SHORT).show()
            changed()
        }
        views.primaryAction.setOnClickListener { act(it) }
        refresh()
    }

    fun show() = dialog.show()

    fun dismiss() = dialog.dismiss()

    private fun chooseMode(chosen: Mode) {
        if (CameraLinkService.currentSequenceState() is State.Running) return
        mode = chosen
        changed()
    }

    /** A setting moved: kept for next time, and a finished run's summary gives way to the plan. */
    private fun changed() {
        prefs.proMode = mode
        prefs.proDelay = delay
        prefs.proBulbDelay = bulbDelay
        prefs.proBulbSec = bulbSec
        prefs.proIntervalSec = intervalSec
        prefs.proShotCount = shotCount
        prefs.proIntervalBulbSec = frameSec
        prefs.proNdBase = ndBase
        prefs.proNdStop = ndStop
        val service = CameraLinkService.instance
        if (service?.sequenceState is State.Finished) service.clearSequenceResult() else refresh()
    }

    private fun stepper(stepper: IncludeProStepperBinding, change: (up: Boolean) -> Unit) {
        stepper.stepMinus.setOnClickListener { change(false); changed() }
        stepper.stepPlus.setOnClickListener { change(true); changed() }
    }

    private fun plan(): ShutterSequence.Plan = when (mode) {
        Mode.SELF_TIMER -> ShutterSequence.Plan(Mode.SELF_TIMER, delaySec = delay)
        Mode.BULB -> ShutterSequence.Plan(Mode.BULB, delaySec = bulbDelay, exposureSec = bulbSec)
        Mode.INTERVAL -> ShutterSequence.Plan(Mode.INTERVAL, exposureSec = frameSec, intervalSec = intervalSec, shotCount = shotCount)
    }.sanitized()

    private fun ndSeconds(): Int = NdCalculator.bulbSeconds(NdCalculator.BASE_SPEEDS[ndBase].seconds, NdCalculator.ND_STOPS[ndStop].stops)

    private fun act(button: View) {
        val service = CameraLinkService.instance
        if (CameraLinkService.currentSequenceState() is State.Running) {
            button.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            service?.stopSequence()
            return
        }
        if (service == null || !service.startSequence(plan())) {
            Toast.makeText(context, R.string.pro_start_failed, Toast.LENGTH_SHORT).show()
            refresh()
            return
        }
        button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /** Everything from the settings here and the service's state; called again on every change and tick. */
    fun refresh() {
        val state = CameraLinkService.currentSequenceState()
        val running = state as? State.Running
        val shownMode = running?.plan?.mode ?: mode
        val ready = CameraLinkService.instance?.ready == true
        val wifi = CameraPhotos.active

        val (pillText, pillColor) = when {
            wifi -> R.string.pro_pill_wifi to R.color.studio_amber
            ready -> R.string.status_bluetooth to R.color.studio_emerald
            else -> R.string.pro_pill_offline to R.color.studio_text_secondary
        }
        views.readyPill.setText(pillText)
        views.readyPill.setBackgroundResource(if (ready && !wifi) R.drawable.bg_studio_pill_emerald else R.drawable.bg_studio_pill)
        views.readyPill.setTextColor(color(pillColor))

        listOf(views.modeTimer to Mode.SELF_TIMER, views.modeBulb to Mode.BULB, views.modeInterval to Mode.INTERVAL)
            .forEach { (tab, tabMode) ->
                val on = tabMode == shownMode
                tab.setBackgroundResource(if (on) R.drawable.bg_studio_pill_emerald else android.R.color.transparent)
                tab.setTextColor(color(if (on) R.color.studio_emerald else R.color.studio_text_secondary))
                tab.isEnabled = running == null || on
                tab.alpha = if (running == null || on) 1f else DISABLED_ALPHA
            }

        // While a run goes on only its readout and the stop are left.
        views.timerPanel.visibility = visibleIf(running == null && shownMode == Mode.SELF_TIMER)
        views.bulbPanel.visibility = visibleIf(running == null && shownMode == Mode.BULB)
        views.intervalPanel.visibility = visibleIf(running == null && shownMode == Mode.INTERVAL)

        if (running != null) showRunning(running) else showPlan(state as? State.Finished)
        if (running == null) showControls()
        showAction(running != null, ready, wifi)
    }

    private fun showRunning(state: State.Running) {
        val plan = state.plan
        views.readoutLabel.setText(
            when (state.phase) {
                Phase.COUNTDOWN -> if (plan.mode == Mode.SELF_TIMER) R.string.pro_phase_countdown else R.string.pro_phase_predelay
                Phase.EXPOSING -> if (plan.holdMs <= ShutterSequence.TAP_MS) R.string.pro_phase_firing else R.string.pro_phase_exposing
                Phase.INTERVAL_WAIT -> R.string.pro_phase_wait
            }
        )
        val held = state.shutterHeld && plan.holdMs > ShutterSequence.TAP_MS
        views.readoutLabel.setTextColor(color(if (held) R.color.studio_crimson else R.color.studio_emerald))
        views.readoutClock.text = NdCalculator.formatClock(state.remainingMs)
        val progress = views.readoutProgress
        progress.visibility = View.VISIBLE
        progress.setIndicatorColor(color(if (held) R.color.studio_crimson else R.color.studio_emerald))
        val done = if (state.phaseTotalMs <= 0) 1f else 1f - state.remainingMs.toFloat() / state.phaseTotalMs
        progress.setProgressCompat((done * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX), false)
        views.readoutDetail.text = when {
            plan.mode == Mode.INTERVAL -> context.getString(R.string.pro_run_shots, shotLabel(state), state.shotsCompleted)
            plan.mode == Mode.BULB && state.phase == Phase.EXPOSING -> context.getString(
                R.string.pro_run_bulb,
                NdCalculator.formatClock(state.phaseTotalMs - state.remainingMs, ceil = false),
                NdCalculator.formatClock(state.phaseTotalMs),
            )
            else -> previewDetail(plan)
        }
    }

    private fun showPlan(finished: State.Finished?) {
        val plan = plan()
        views.readoutProgress.visibility = View.GONE
        if (finished != null) {
            views.readoutLabel.text = context.getString(
                when (finished.reason) {
                    ShutterSequence.FinishReason.COMPLETED -> R.string.pro_finished_completed
                    ShutterSequence.FinishReason.USER_STOPPED -> R.string.pro_finished_stopped
                    ShutterSequence.FinishReason.DISCONNECTED -> R.string.pro_finished_disconnected
                    ShutterSequence.FinishReason.WIFI_ACTIVE -> R.string.pro_finished_wifi
                },
                finished.shotsCompleted,
            )
            views.readoutLabel.setTextColor(color(if (finished.aborted) R.color.studio_amber else R.color.studio_emerald))
        } else {
            views.readoutLabel.setText(
                when (plan.mode) {
                    Mode.SELF_TIMER -> R.string.pro_readout_delay
                    Mode.BULB -> R.string.pro_readout_exposure
                    Mode.INTERVAL -> R.string.pro_readout_total
                }
            )
            views.readoutLabel.setTextColor(color(R.color.studio_emerald))
        }
        views.readoutClock.text = when (plan.mode) {
            Mode.SELF_TIMER -> NdCalculator.formatClock(plan.delaySec * 1000L)
            Mode.BULB -> NdCalculator.formatClock(plan.exposureSec * 1000L)
            Mode.INTERVAL -> plan.estimatedTotalMs()?.let { NdCalculator.formatClock(it) } ?: "∞"
        }
        views.readoutDetail.text = previewDetail(plan)
    }

    private fun previewDetail(plan: ShutterSequence.Plan): String = when (plan.mode) {
        Mode.SELF_TIMER -> context.getString(R.string.pro_preview_timer, NdCalculator.formatExposure(plan.delaySec))
        Mode.BULB -> if (plan.delaySec > 0) {
            context.getString(R.string.pro_preview_bulb_delay, NdCalculator.formatExposure(plan.exposureSec), NdCalculator.formatExposure(plan.delaySec))
        } else {
            context.getString(R.string.pro_preview_bulb, NdCalculator.formatExposure(plan.exposureSec))
        }
        Mode.INTERVAL -> {
            val every = NdCalculator.formatExposure(plan.intervalSec)
            val total = plan.estimatedTotalMs()
            if (total == null) context.getString(R.string.pro_preview_interval_endless, every)
            else context.getString(R.string.pro_preview_interval, every, plan.shotCount, NdCalculator.formatExposure(total / 1000.0))
        }
    }

    private fun shotLabel(state: State.Running): String =
        if (state.plan.shotCount > 0) "${state.shotIndex}/${state.plan.shotCount}"
        else context.getString(R.string.pro_shot_nth, state.shotIndex)

    /** The preset rows and stepper values of the mode shown. */
    private fun showControls() {
        when (mode) {
            Mode.SELF_TIMER -> {
                presets(views.timerPresets, TIMER_PRESETS.map { it to "${it}s" }, delay) { delay = it }
                views.timerStepper.stepValue.text = NdCalculator.formatExposure(delay)
            }
            Mode.BULB -> {
                presets(
                    views.bulbDelayPresets,
                    BULB_DELAY_PRESETS.map { it to if (it == 0) context.getString(R.string.pro_none) else "${it}s" },
                    bulbDelay,
                ) { bulbDelay = it }
                presets(views.bulbPresets, BULB_PRESETS.map { it to NdCalculator.formatExposure(it).replace(" 00s", "") }, bulbSec) { bulbSec = it }
                views.bulbStepper.stepValue.text = NdCalculator.formatExposure(bulbSec)
                val base = NdCalculator.BASE_SPEEDS[ndBase]
                val nd = NdCalculator.ND_STOPS[ndStop]
                views.ndBaseStepper.stepValue.text = base.label
                val raw = NdCalculator.exposureSeconds(base.seconds, nd.stops)
                views.ndResult.text = context.getString(
                    if (raw > ShutterSequence.MAX_EXPOSURE_SEC) R.string.pro_nd_result_capped else R.string.pro_nd_result,
                    base.label, nd.label, NdCalculator.formatExposure(raw),
                )
                presets(views.ndPresets, NdCalculator.ND_STOPS.mapIndexed { index, stop -> index to stop.label }, ndStop) { ndStop = it }
            }
            Mode.INTERVAL -> {
                presets(views.intervalPresets, INTERVAL_PRESETS.map { it to "${it}s" }, intervalSec) { intervalSec = it }
                views.intervalStepper.stepValue.text = NdCalculator.formatExposure(intervalSec)
                presets(
                    views.shotPresets,
                    SHOT_PRESETS.map { it to if (it == 0) context.getString(R.string.pro_infinite) else context.getString(R.string.pro_shots_count, it) },
                    shotCount,
                ) { shotCount = it }
                views.shotStepper.stepValue.text = if (shotCount == 0) "∞" else shotCount.toString()
                presets(
                    views.frameExposurePresets,
                    FRAME_PRESETS.map { it to if (it == 0) context.getString(R.string.pro_in_camera) else "${it}s" },
                    frameSec,
                ) { frameSec = it }
                val effective = plan().intervalSec
                views.intervalNote.visibility = visibleIf(effective != intervalSec)
                views.intervalNote.text = context.getString(R.string.pro_interval_padded, NdCalculator.formatExposure(effective))
            }
        }
    }

    /** Fills [row] with equal pills once, then only lights the one matching [selected]. */
    private fun presets(row: LinearLayout, items: List<Pair<Int, String>>, selected: Int, choose: (Int) -> Unit) {
        if (row.childCount != items.size) {
            row.removeAllViews()
            val gap = (PRESET_GAP_DP * context.resources.displayMetrics.density).toInt()
            items.forEachIndexed { index, (value, label) ->
                val pill = TextView(context, null, 0, R.style.StudioPreset).apply {
                    text = label
                    tag = value
                    setOnClickListener {
                        choose(value)
                        changed()
                    }
                }
                row.addView(pill, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = gap
                })
            }
        }
        for (index in 0 until row.childCount) {
            val pill = row.getChildAt(index) as TextView
            val on = pill.tag == selected
            pill.setBackgroundResource(if (on) R.drawable.bg_studio_pill_emerald else R.drawable.bg_studio_pill)
            pill.setTextColor(color(if (on) R.color.studio_emerald else R.color.studio_text_primary))
        }
    }

    private fun showAction(running: Boolean, ready: Boolean, wifi: Boolean) {
        val button = views.primaryAction
        // Out of reach it stays a dimmed gunmetal slab that says why.
        val enabled = running || (ready && !wifi)
        button.text = context.getString(
            when {
                running -> R.string.pro_stop_release
                wifi -> R.string.pro_wifi_hint
                !ready -> R.string.pro_offline_hint
                mode == Mode.SELF_TIMER -> R.string.pro_start_timer
                mode == Mode.BULB -> R.string.pro_start_bulb
                else -> R.string.pro_start_interval
            }
        )
        button.isEnabled = enabled
        val background = when {
            running -> R.color.studio_crimson
            enabled -> R.color.studio_emerald
            else -> R.color.studio_surface
        }
        val foreground = when {
            running -> R.color.studio_text_primary
            enabled -> R.color.studio_bg
            else -> R.color.studio_text_secondary
        }
        button.backgroundTintList = ColorStateList.valueOf(color(background))
        button.setTextColor(color(foreground))
        button.strokeColor = ColorStateList.valueOf(color(R.color.studio_border))
        button.strokeWidth = if (enabled) 0 else context.resources.displayMetrics.density.toInt()
    }

    private fun color(@ColorRes id: Int) = ContextCompat.getColor(context, id)

    private fun visibleIf(shown: Boolean) = if (shown) View.VISIBLE else View.GONE

    companion object {
        private const val DISABLED_ALPHA = 0.4f
        private const val PROGRESS_MAX = 1000
        private const val PRESET_GAP_DP = 6
        private val TIMER_PRESETS = listOf(2, 5, 10, 20)
        private val BULB_DELAY_PRESETS = listOf(0, 2, 5)
        private val BULB_PRESETS = listOf(15, 30, 60, 120, 240)
        private val INTERVAL_PRESETS = listOf(3, 5, 10, 30)
        private val SHOT_PRESETS = listOf(10, 30, 60, 120, 0)
        private val FRAME_PRESETS = listOf(0, 2, 4, 10, 15)
    }
}
