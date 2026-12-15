package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.ShutterSequence.FinishReason
import pl.mwgo.ffsync.ShutterSequence.Mode
import pl.mwgo.ffsync.ShutterSequence.Phase
import pl.mwgo.ffsync.ShutterSequence.Plan
import pl.mwgo.ffsync.ShutterSequence.State

class ShutterSequenceTest {

    /** A clock that only moves when told, running what falls due in order. */
    private class FakeTimer : ShutterSequence.Timer {
        var now = 0L
        private var seq = 0
        private val tasks = mutableListOf<Triple<Long, Int, () -> Unit>>()

        override fun now() = now
        override fun schedule(delayMs: Long, task: () -> Unit) {
            tasks += Triple(now + delayMs, seq++, task)
        }
        override fun cancelAll() = tasks.clear()

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = tasks.filter { it.first <= end }.minWithOrNull(compareBy({ it.first }, { it.second })) ?: break
                tasks.remove(next)
                now = next.first
                next.third()
            }
            now = end
        }
    }

    private class Rig(gate: () -> FinishReason? = { null }) {
        val timer = FakeTimer()
        val presses = mutableListOf<Pair<Long, Boolean>>()
        val states = mutableListOf<State>()
        val driver = ShutterSequence.Driver(timer, { presses += timer.now to it }, gate, { states += it })
    }

    // region Plan

    @Test
    fun selfTimerDelayDefaultsAndClamps() {
        assertEquals(2, Plan(Mode.SELF_TIMER, delaySec = 0).sanitized().delaySec)
        assertEquals(1, Plan(Mode.SELF_TIMER, delaySec = 1).sanitized().delaySec)
        assertEquals(60, Plan(Mode.SELF_TIMER, delaySec = 600).sanitized().delaySec)
        assertEquals(0, Plan(Mode.BULB, delaySec = -3).sanitized().delaySec)
    }

    @Test
    fun bulbExposureClampedToOneSecondThroughAnHour() {
        assertEquals(1, Plan(Mode.BULB, exposureSec = 0).sanitized().exposureSec)
        assertEquals(3600, Plan(Mode.BULB, exposureSec = 99_999).sanitized().exposureSec)
        assertEquals(30, Plan(Mode.BULB).sanitized().exposureSec)
    }

    @Test
    fun intervalKeepsZeroExposureAsATapAndInfiniteShots() {
        val plan = Plan(Mode.INTERVAL, exposureSec = 0, intervalSec = 1, shotCount = 0).sanitized()
        assertEquals(0, plan.exposureSec)
        assertEquals(2, plan.intervalSec)
        assertEquals(0, plan.shotCount)
        assertEquals(ShutterSequence.TAP_MS, plan.holdMs)
        assertEquals(9999, Plan(Mode.INTERVAL, shotCount = 50_000).sanitized().shotCount)
        assertEquals(0, Plan(Mode.INTERVAL, shotCount = -1).sanitized().shotCount)
    }

    @Test
    fun longExposureTimelapsePadsTheInterval() {
        assertEquals(17, Plan(Mode.INTERVAL, exposureSec = 15, intervalSec = 5).sanitized().intervalSec)
        assertEquals(30, Plan(Mode.INTERVAL, exposureSec = 15, intervalSec = 30).sanitized().intervalSec)
        val huge = Plan(Mode.INTERVAL, exposureSec = 3600, intervalSec = 10).sanitized()
        assertTrue(huge.intervalSec <= ShutterSequence.MAX_INTERVAL_SEC)
        assertTrue(huge.intervalSec >= huge.exposureSec + 2)
    }

    @Test
    fun estimatedTotals() {
        assertEquals(5_000L + 220, Plan(Mode.SELF_TIMER, delaySec = 5).estimatedTotalMs())
        assertEquals(2_000L + 60_000, Plan(Mode.BULB, delaySec = 2, exposureSec = 60).estimatedTotalMs())
        // 30 shots every 5 s: the last one starts at 145 s and is a tap.
        assertEquals(145_000L + 220, Plan(Mode.INTERVAL, exposureSec = 0, intervalSec = 5, shotCount = 30).estimatedTotalMs())
        assertEquals(2 * 17_000L + 15_000, Plan(Mode.INTERVAL, exposureSec = 15, intervalSec = 5, shotCount = 3).estimatedTotalMs())
        assertNull(Plan(Mode.INTERVAL, shotCount = 0).estimatedTotalMs())
    }

    @Test
    fun steppersSnapToAdaptiveGrids() {
        assertEquals(15, ShutterSequence.stepBulb(14, up = true))
        assertEquals(20, ShutterSequence.stepBulb(15, up = true))
        assertEquals(14, ShutterSequence.stepBulb(15, up = false))
        assertEquals(55, ShutterSequence.stepBulb(60, up = false))
        assertEquals(75, ShutterSequence.stepBulb(62, up = true))
        assertEquals(330, ShutterSequence.stepBulb(300, up = true))
        assertEquals(1, ShutterSequence.stepBulb(1, up = false))
        assertEquals(3600, ShutterSequence.stepBulb(3600, up = true))
        assertEquals(2, ShutterSequence.stepInterval(2, up = false))
        assertEquals(10, ShutterSequence.stepShots(0, up = true))
        assertEquals(0, ShutterSequence.stepShots(0, up = false))
        assertEquals(1, ShutterSequence.stepShots(1, up = false))
        assertEquals(40, ShutterSequence.stepShots(30, up = true))
        assertEquals(60, ShutterSequence.stepDelay(60, up = true))
    }

    // endregion

    // region ND

    @Test
    fun ndThousandOnAThirtiethIsAboutThirtyFourSeconds() {
        assertEquals(34.13, NdCalculator.exposureSeconds(1 / 30.0, 10), 0.01)
        assertEquals(34, NdCalculator.bulbSeconds(1 / 30.0, 10))
    }

    @Test
    fun ndSixtyFourOnAQuarterIsSixteenSeconds() {
        assertEquals(16.0, NdCalculator.exposureSeconds(0.25, 6), 1e-9)
        assertEquals(16, NdCalculator.bulbSeconds(0.25, 6))
    }

    @Test
    fun bulbSecondsClampedAtAnHourAndAtOneSecond() {
        assertEquals(3600, NdCalculator.bulbSeconds(4.0, 10))
        assertEquals(1, NdCalculator.bulbSeconds(1 / 1000.0, 3))
    }

    @Test
    fun presetTablesAreOrdered() {
        assertEquals(16, NdCalculator.BASE_SPEEDS.size)
        assertEquals("1/30s", NdCalculator.BASE_SPEEDS[5].label)
        assertTrue(NdCalculator.BASE_SPEEDS.zipWithNext().all { (a, b) -> a.seconds < b.seconds })
        assertEquals(listOf(3, 4, 6, 10, 12, 15), NdCalculator.ND_STOPS.map { it.stops })
    }

    @Test
    fun formatExposureReadsLikeACamera() {
        assertEquals("1/125s", NdCalculator.formatExposure(1 / 125.0))
        assertEquals("1/4s", NdCalculator.formatExposure(0.25))
        assertEquals("1/2s", NdCalculator.formatExposure(0.5))
        assertEquals("1s", NdCalculator.formatExposure(1.0))
        assertEquals("1.5s", NdCalculator.formatExposure(1.5))
        assertEquals("34s", NdCalculator.formatExposure(34.13))
        assertEquals("1m 04s", NdCalculator.formatExposure(64.0))
        assertEquals("4m 00s", NdCalculator.formatExposure(240.0))
        assertEquals("1m 00s", NdCalculator.formatExposure(59.7))
        assertEquals("1h 02m 00s", NdCalculator.formatExposure(3720.0))
    }

    @Test
    fun formatClockCeilsCountdowns() {
        assertEquals("00:00", NdCalculator.formatClock(0))
        assertEquals("00:01", NdCalculator.formatClock(100))
        assertEquals("01:00", NdCalculator.formatClock(59_100))
        assertEquals("01:00", NdCalculator.formatClock(60_000))
        assertEquals("01:01:01", NdCalculator.formatClock(3_661_000))
        assertEquals("00:00", NdCalculator.formatClock(-5))
        assertEquals("00:00", NdCalculator.formatClock(900, ceil = false))
    }

    // endregion

    // region Driver

    @Test
    fun selfTimerWaitsThenTaps() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.SELF_TIMER, delaySec = 3))
        val countdown = rig.driver.state as State.Running
        assertEquals(Phase.COUNTDOWN, countdown.phase)
        rig.timer.advance(2_000)
        assertEquals(1_000L, (rig.driver.state as State.Running).remainingMs)
        assertTrue(rig.presses.isEmpty())
        rig.timer.advance(1_000)
        assertEquals(listOf(3_000L to true), rig.presses)
        assertTrue((rig.driver.state as State.Running).shutterHeld)
        rig.timer.advance(220)
        assertEquals(listOf(3_000L to true, 3_220L to false), rig.presses)
        assertEquals(State.Finished(Mode.SELF_TIMER, 1, false, FinishReason.COMPLETED), rig.driver.state)
        assertFalse(rig.driver.running)
    }

    @Test
    fun bulbHoldsForTheExactExposure() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.BULB, delaySec = 2, exposureSec = 60))
        rig.timer.advance(2_000)
        val exposing = rig.driver.state as State.Running
        assertEquals(Phase.EXPOSING, exposing.phase)
        assertEquals(60_000L, exposing.phaseTotalMs)
        rig.timer.advance(59_999)
        assertEquals(1, rig.presses.size)
        rig.timer.advance(1)
        assertEquals(listOf(2_000L to true, 62_000L to false), rig.presses)
        assertEquals(State.Finished(Mode.BULB, 1, false, FinishReason.COMPLETED), rig.driver.state)
    }

    @Test
    fun bulbWithoutDelayPressesAtOnce() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.BULB, delaySec = 0, exposureSec = 5))
        assertEquals(listOf(0L to true), rig.presses)
        assertEquals(Phase.EXPOSING, (rig.driver.state as State.Running).phase)
    }

    @Test
    fun stopDuringBulbReleasesAtOnceAndNothingFollows() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.BULB, exposureSec = 120))
        rig.timer.advance(42_000)
        rig.driver.stop()
        assertEquals(listOf(0L to true, 42_000L to false), rig.presses)
        assertEquals(State.Finished(Mode.BULB, 0, true, FinishReason.USER_STOPPED), rig.driver.state)
        rig.timer.advance(600_000)
        assertEquals(2, rig.presses.size)
    }

    @Test
    fun disconnectDuringBulbFinishesWithoutWriting() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.BULB, exposureSec = 30))
        rig.timer.advance(10_000)
        rig.driver.stop(FinishReason.DISCONNECTED)
        assertEquals(listOf(0L to true), rig.presses)
        val finished = rig.driver.state as State.Finished
        assertTrue(finished.aborted)
        assertEquals(FinishReason.DISCONNECTED, finished.reason)
        rig.timer.advance(60_000)
        assertEquals(1, rig.presses.size)
    }

    @Test
    fun finiteIntervalFiresOnSchedule() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.INTERVAL, exposureSec = 0, intervalSec = 5, shotCount = 3))
        rig.timer.advance(60_000)
        assertEquals(
            listOf(0L to true, 220L to false, 5_000L to true, 5_220L to false, 10_000L to true, 10_220L to false),
            rig.presses,
        )
        assertEquals(State.Finished(Mode.INTERVAL, 3, false, FinishReason.COMPLETED), rig.driver.state)
    }

    @Test
    fun intervalWaitReportsTheNextShot() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.INTERVAL, exposureSec = 0, intervalSec = 5, shotCount = 3))
        rig.timer.advance(1_000)
        val waiting = rig.driver.state as State.Running
        assertEquals(Phase.INTERVAL_WAIT, waiting.phase)
        assertEquals(4_000L, waiting.remainingMs)
        assertEquals(1, waiting.shotsCompleted)
        assertEquals(1, waiting.shotIndex)
    }

    @Test
    fun longExposureTimelapseHoldsEachFrame() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.INTERVAL, exposureSec = 4, intervalSec = 3, shotCount = 2))
        rig.timer.advance(60_000)
        // The interval is padded to 6 s.
        assertEquals(listOf(0L to true, 4_000L to false, 6_000L to true, 10_000L to false), rig.presses)
    }

    @Test
    fun infiniteIntervalRunsUntilStopped() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.INTERVAL, exposureSec = 0, intervalSec = 2, shotCount = 0))
        rig.timer.advance(20_300)
        assertTrue(rig.driver.running)
        rig.driver.stop()
        // Shots at 0, 2, ..., 20 s: eleven, the last already let go.
        assertEquals(State.Finished(Mode.INTERVAL, 11, true, FinishReason.USER_STOPPED), rig.driver.state)
        assertEquals(22, rig.presses.size)
        rig.timer.advance(60_000)
        assertEquals(22, rig.presses.size)
    }

    @Test
    fun gateStopsBeforeTheNextPress() {
        var reason: FinishReason? = null
        val rig = Rig { reason }
        rig.driver.start(Plan(Mode.INTERVAL, exposureSec = 0, intervalSec = 5, shotCount = 10))
        rig.timer.advance(1_000)
        reason = FinishReason.WIFI_ACTIVE
        rig.timer.advance(10_000)
        assertEquals(2, rig.presses.size)
        assertEquals(State.Finished(Mode.INTERVAL, 1, true, FinishReason.WIFI_ACTIVE), rig.driver.state)
    }

    @Test
    fun restartingReplacesTheRunAndStopWhenIdleIsHarmless() {
        val rig = Rig()
        rig.driver.stop()
        assertEquals(State.Idle, rig.driver.state)
        rig.driver.start(Plan(Mode.BULB, exposureSec = 30))
        rig.timer.advance(5_000)
        rig.driver.start(Plan(Mode.SELF_TIMER, delaySec = 2))
        // The bulb was let go before the timer began.
        assertEquals(listOf(0L to true, 5_000L to false), rig.presses)
        rig.timer.advance(60_000)
        assertEquals(4, rig.presses.size)
        assertEquals(State.Finished(Mode.SELF_TIMER, 1, false, FinishReason.COMPLETED), rig.driver.state)
        rig.driver.reset()
        assertEquals(State.Idle, rig.driver.state)
    }

    @Test
    fun everyTransitionIsReported() {
        val rig = Rig()
        rig.driver.start(Plan(Mode.SELF_TIMER, delaySec = 1))
        rig.timer.advance(5_000)
        val phases = rig.states.map { (it as? State.Running)?.phase ?: it::class.simpleName }
        assertEquals(listOf(Phase.COUNTDOWN, Phase.EXPOSING, "Finished"), phases)
    }

    // endregion
}
