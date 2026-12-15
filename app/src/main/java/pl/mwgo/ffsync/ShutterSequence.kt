package pl.mwgo.ffsync

import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The pro shutter: a self-timer, a timed bulb exposure and an intervalometer,
 * all made of the same press and release the dial sends. Pure Kotlin, so the
 * timing is tested on the JVM; [CameraLinkService] runs it on its main handler.
 */
object ShutterSequence {

    enum class Mode { SELF_TIMER, BULB, INTERVAL }

    /** How long a single tap holds the shutter down: long enough for half then full press to land over BLE. */
    const val TAP_MS = 220L
    const val DEFAULT_SELF_TIMER_SEC = 2
    const val MAX_DELAY_SEC = 60
    const val MAX_EXPOSURE_SEC = 3600
    const val MIN_INTERVAL_SEC = 2
    const val MAX_INTERVAL_SEC = 3600
    const val MAX_SHOTS = 9999
    /** Between two long timelapse exposures the camera needs this long to write the frame. */
    const val INTERVAL_PAD_SEC = 2

    data class Plan(
        val mode: Mode,
        val delaySec: Int = 0,
        val exposureSec: Int = 30,
        val intervalSec: Int = 5,
        /** 0 is endless, until stopped. */
        val shotCount: Int = 30,
    ) {
        fun sanitized(): Plan {
            val delay = when (mode) {
                Mode.SELF_TIMER -> if (delaySec <= 0) DEFAULT_SELF_TIMER_SEC else delaySec.coerceAtMost(MAX_DELAY_SEC)
                else -> delaySec.coerceIn(0, MAX_DELAY_SEC)
            }
            // In a timelapse 0 is the camera's own shutter speed, a tap; the padded interval must still fit its cap.
            val exposure = when (mode) {
                Mode.INTERVAL -> exposureSec.coerceIn(0, MAX_INTERVAL_SEC - INTERVAL_PAD_SEC)
                else -> exposureSec.coerceIn(1, MAX_EXPOSURE_SEC)
            }
            var interval = intervalSec.coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC)
            if (mode == Mode.INTERVAL && exposure > 0) interval = maxOf(interval, exposure + INTERVAL_PAD_SEC)
            return Plan(mode, delay, exposure, interval, shotCount.coerceIn(0, MAX_SHOTS))
        }

        /** How long the shutter stays down per shot. */
        val holdMs: Long
            get() = when (mode) {
                Mode.SELF_TIMER -> TAP_MS
                Mode.BULB -> exposureSec * 1000L
                Mode.INTERVAL -> if (exposureSec > 0) exposureSec * 1000L else TAP_MS
            }

        /** The whole run, from start to the last release; null for an endless timelapse. */
        fun estimatedTotalMs(): Long? {
            val plan = sanitized()
            val delay = plan.delaySec * 1000L
            return when (plan.mode) {
                Mode.SELF_TIMER, Mode.BULB -> delay + plan.holdMs
                Mode.INTERVAL -> if (plan.shotCount == 0) null
                else delay + (plan.shotCount - 1) * plan.intervalSec * 1000L + plan.holdMs
            }
        }
    }

    /**
     * One step of a stepper, snapped to the step's grid: the step is chosen by
     * the value on the side moved to, so going down from 15 takes 1 when
     * [stepFor] gives 1 below 15.
     */
    fun step(value: Int, up: Boolean, range: IntRange, stepFor: (Int) -> Int): Int {
        val size = stepFor(if (up) value else value - 1).coerceAtLeast(1)
        val next = if (up) (value / size + 1) * size else (value - 1) / size * size
        return next.coerceIn(range)
    }

    /** ±1 s under 15 s, ±5 s under a minute, ±15 s under five, ±30 s above. */
    fun stepBulb(sec: Int, up: Boolean): Int = step(sec, up, 1..MAX_EXPOSURE_SEC) {
        when { it < 15 -> 1; it < 60 -> 5; it < 300 -> 15; else -> 30 }
    }

    fun stepInterval(sec: Int, up: Boolean): Int = step(sec, up, MIN_INTERVAL_SEC..MAX_INTERVAL_SEC) {
        when { it < 10 -> 1; it < 60 -> 5; it < 300 -> 15; else -> 30 }
    }

    /** Endless (0) steps up to ten frames and stays endless going down. */
    fun stepShots(count: Int, up: Boolean): Int = when {
        count <= 0 -> if (up) 10 else 0
        else -> step(count, up, 1..MAX_SHOTS) { when { it < 10 -> 1; it < 100 -> 10; it < 1000 -> 50; else -> 100 } }
    }

    fun stepDelay(sec: Int, up: Boolean): Int = step(sec, up, 1..MAX_DELAY_SEC) { 1 }

    enum class Phase { COUNTDOWN, EXPOSING, INTERVAL_WAIT }

    enum class FinishReason { COMPLETED, USER_STOPPED, DISCONNECTED, WIFI_ACTIVE }

    sealed interface State {
        data object Idle : State

        data class Running(
            val plan: Plan,
            val phase: Phase,
            val remainingMs: Long,
            val phaseTotalMs: Long,
            /** The shot being taken or waited for, from 1. */
            val shotIndex: Int,
            val shotsCompleted: Int,
            val shutterHeld: Boolean,
        ) : State

        data class Finished(
            val mode: Mode,
            val shotsCompleted: Int,
            val aborted: Boolean,
            val reason: FinishReason,
        ) : State
    }

    /** Time and delayed work, the main handler in the app and a fake clock in tests. */
    interface Timer {
        fun now(): Long
        fun schedule(delayMs: Long, task: () -> Unit)
        /** Drops everything scheduled and not yet run. */
        fun cancelAll()
    }

    /**
     * Runs one [Plan] at a time. Shots of a timelapse are anchored to the first
     * one, so a late callback does not push every later frame back.
     *
     * [gate] is asked before every press; a reason stops the run there, as when
     * the link dropped or the camera went over to its Wi-Fi.
     */
    class Driver(
        private val timer: Timer,
        private val shutter: (pressed: Boolean) -> Unit,
        private val gate: () -> FinishReason? = { null },
        private val onChange: (State) -> Unit = {},
    ) {
        private var plan: Plan? = null
        private var phase = Phase.COUNTDOWN
        private var phaseEnd = 0L
        private var phaseTotal = 0L
        private var shotIndex = 0
        private var completed = 0
        private var held = false
        private var seriesStart = 0L
        /** Bumped on every start and stop, so a callback the timer still had is ignored. */
        private var generation = 0
        private var last: State = State.Idle

        val running: Boolean get() = plan != null

        /** The state now, with the time left in the current phase. */
        val state: State
            get() {
                val plan = plan ?: return last
                return State.Running(
                    plan, phase, (phaseEnd - timer.now()).coerceAtLeast(0), phaseTotal,
                    shotIndex, completed, held,
                )
            }

        fun start(requested: Plan) {
            if (running) stop(FinishReason.USER_STOPPED)
            val plan = requested.sanitized()
            this.plan = plan
            generation++
            shotIndex = 0
            completed = 0
            held = false
            if (plan.delaySec > 0) enter(Phase.COUNTDOWN, plan.delaySec * 1000L) { shoot() } else shoot()
        }

        /** Lets go of a held shutter first, unless the camera is already gone. */
        fun stop(reason: FinishReason = FinishReason.USER_STOPPED) {
            if (!running) return
            if (held && reason != FinishReason.DISCONNECTED) runCatching { shutter(false) }
            held = false
            finish(reason)
        }

        /** Forgets a finished run's summary. */
        fun reset() {
            if (!running) last = State.Idle
        }

        private fun enter(next: Phase, durationMs: Long, then: () -> Unit) {
            phase = next
            phaseTotal = durationMs
            phaseEnd = timer.now() + durationMs
            val mine = generation
            timer.schedule(durationMs) { if (mine == generation) then() }
            onChange(state)
        }

        private fun shoot() {
            val plan = plan ?: return
            gate()?.let { finish(it); return }
            if (shotIndex == 0) seriesStart = timer.now()
            shotIndex++
            held = true
            shutter(true)
            enter(Phase.EXPOSING, plan.holdMs) { release() }
        }

        private fun release() {
            val plan = plan ?: return
            held = false
            shutter(false)
            completed++
            val done = plan.mode != Mode.INTERVAL || (plan.shotCount > 0 && completed >= plan.shotCount)
            if (done) {
                finish(FinishReason.COMPLETED)
                return
            }
            val next = seriesStart + completed * plan.intervalSec * 1000L
            enter(Phase.INTERVAL_WAIT, (next - timer.now()).coerceAtLeast(0)) { shoot() }
        }

        private fun finish(reason: FinishReason) {
            val plan = plan ?: return
            generation++
            timer.cancelAll()
            this.plan = null
            held = false
            last = State.Finished(plan.mode, completed, reason != FinishReason.COMPLETED, reason)
            onChange(last)
        }
    }
}

/** What a base shutter speed becomes behind an ND filter, ready to fill in as a bulb time. */
object NdCalculator {

    data class BaseSpeed(val label: String, val seconds: Double)

    data class NdStop(val label: String, val stops: Int)

    val BASE_SPEEDS: List<BaseSpeed> = listOf(
        BaseSpeed("1/1000s", 1 / 1000.0), BaseSpeed("1/500s", 1 / 500.0), BaseSpeed("1/250s", 1 / 250.0),
        BaseSpeed("1/125s", 1 / 125.0), BaseSpeed("1/60s", 1 / 60.0), BaseSpeed("1/30s", 1 / 30.0),
        BaseSpeed("1/15s", 1 / 15.0), BaseSpeed("1/8s", 1 / 8.0), BaseSpeed("1/4s", 1 / 4.0),
        BaseSpeed("1/2s", 1 / 2.0), BaseSpeed("1s", 1.0), BaseSpeed("2s", 2.0), BaseSpeed("4s", 4.0),
        BaseSpeed("8s", 8.0), BaseSpeed("15s", 15.0), BaseSpeed("30s", 30.0),
    )

    val ND_STOPS: List<NdStop> = listOf(
        NdStop("ND8", 3), NdStop("ND16", 4), NdStop("ND64", 6),
        NdStop("ND1000", 10), NdStop("ND4000", 12), NdStop("ND32K", 15),
    )

    fun exposureSeconds(baseSeconds: Double, stops: Int): Double = baseSeconds * 2.0.pow(stops)

    fun bulbSeconds(baseSeconds: Double, stops: Int): Int =
        exposureSeconds(baseSeconds, stops).roundToInt().coerceIn(1, ShutterSequence.MAX_EXPOSURE_SEC)

    /** As a photographer writes it: 1/125s, 1.5s, 34s, 1m 04s, 1h 02m 00s. */
    fun formatExposure(seconds: Double): String {
        if (seconds <= 0.0) return "0s"
        if (seconds < 0.75) return "1/${(1 / seconds).roundToInt()}s"
        if (seconds < 4.0) {
            val tenths = (seconds * 10).roundToInt() / 10.0
            if (abs(tenths - tenths.roundToInt()) > 1e-9) return String.format(Locale.US, "%.1fs", tenths)
        }
        val whole = seconds.roundToLong()
        return when {
            whole < 60 -> "${whole}s"
            whole < 3600 -> String.format(Locale.US, "%dm %02ds", whole / 60, whole % 60)
            else -> String.format(Locale.US, "%dh %02dm %02ds", whole / 3600, whole % 3600 / 60, whole % 60)
        }
    }

    /** Whole seconds, as the bulb time is set. */
    fun formatExposure(seconds: Int): String = formatExposure(seconds.toDouble())

    /** A plain countdown clock: MM:SS, or HH:MM:SS from an hour; [ceil] so 100 ms left reads 00:01. */
    fun formatClock(ms: Long, ceil: Boolean = true): String {
        val clamped = ms.coerceAtLeast(0)
        val total = if (ceil) (clamped + 999) / 1000 else clamped / 1000
        val h = total / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }
}
