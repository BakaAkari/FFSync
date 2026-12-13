package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class DiagnosticsTest {

    @Test
    fun `the ring keeps only the last lines, oldest first`() {
        val ring = RingLog(3)
        (1..5).forEach { ring.add(it.toLong(), "line $it") }
        assertEquals(listOf("line 3", "line 4", "line 5"), ring.entries().map { it.text })
        assertEquals(listOf(3L, 4L, 5L), ring.entries().map { it.atMs })
    }

    @Test
    fun `the ring takes lines from many threads at once`() {
        val ring = RingLog(120)
        val threads = (1..8).map { t -> Thread { repeat(500) { ring.add(it.toLong(), "$t-$it") } } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(120, ring.entries().size)
    }

    @Test
    fun `the passphrase never leaves the phone`() {
        val text = "Joining CAMERA-X with s3cretPass, then s3cretPass again"
        val out = Diagnostics.redact(text, listOf("s3cretPass"))
        assertFalse("s3cretPass" in out)
        assertTrue("CAMERA-X" in out)
    }

    @Test
    fun `a passphrase written as a setting is hidden too, short secrets are not taken for one`() {
        assertEquals("psk=‹hidden› ok", Diagnostics.redact("psk = hunter22 ok", emptyList()))
        assertEquals("Passphrase=‹hidden›", Diagnostics.redact("Passphrase: abc", emptyList()))
        // A one-letter "secret" would blank every such letter in the log.
        assertEquals("a camera", Diagnostics.redact("a camera", listOf("a", "")))
    }

    @Test
    fun `hardware addresses keep only their maker's half`() {
        assertEquals("Camera Wi-Fi X at 3C:A3:08:**:**:**", Diagnostics.redact("Camera Wi-Fi X at 3C:A3:08:12:34:56", emptyList()))
        assertEquals("aa-bb-cc:**:**:** linked", Diagnostics.redact("aa-bb-cc-dd-ee-ff linked", emptyList()))
    }

    @Test
    fun `places are cut to about a kilometre`() {
        assertEquals(
            "Location to the camera: 31.23, 121.47 ±8 m, gps",
            Diagnostics.redact("Location to the camera: 31.23041, 121.47370 ±8 m, gps", emptyList()),
        )
        assertEquals("-33.86, -151.20", Diagnostics.redact("-33.86882, -151.20929", emptyList()))
        // Sizes and speeds are left alone.
        assertEquals("12.4 MB/s, 1.5 s", Diagnostics.redact("12.4 MB/s, 1.5 s", emptyList()))
    }

    @Test
    fun `lines are stamped to the millisecond`() {
        val entries = listOf(RingLog.Entry(0, "first"), RingLog.Entry(1_234, "second"))
        assertEquals("01-01 00:00:00.000 first\n01-01 00:00:01.234 second", Diagnostics.format(entries, TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun `a location's age is in whole seconds, never negative`() {
        val fix = Diagnostics.Fix("gps", 8f, elapsedRealtimeMs = 10_000)
        assertEquals(12L, Diagnostics.ageSeconds(fix, nowElapsedMs = 22_999))
        assertEquals(0L, Diagnostics.ageSeconds(fix, nowElapsedMs = 5_000))
    }
}
