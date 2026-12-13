package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.CameraTransfer.Decision
import pl.mwgo.ffsync.CameraTransfer.Next
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException

class CameraTransferTest {

    @Test
    fun `a partial file is carried on from its last 512 byte boundary`() {
        assertEquals(0L, CameraTransfer.resumeOffset(0, 0))
        assertEquals(0L, CameraTransfer.resumeOffset(511, 0))
        assertEquals(512L, CameraTransfer.resumeOffset(512, 0))
        assertEquals(1024L, CameraTransfer.resumeOffset(1025, 0))
        assertEquals(1_048_576L, CameraTransfer.resumeOffset(1_048_576L + 123, 0))
        assertEquals(0L, CameraTransfer.resumeOffset(-1, 0))
    }

    @Test
    fun `a partial file longer than the whole is started over`() {
        assertEquals(1024L, CameraTransfer.resumeOffset(1025, 2000))
        assertEquals(2048L, CameraTransfer.resumeOffset(2048, 2048))
        assertEquals(0L, CameraTransfer.resumeOffset(4096, 2048))
    }

    @Test
    fun `a photo's short chunk is its end only where its size says or nothing follows`() {
        val chunk = FujiPtp.CHUNK
        assertEquals(Next.MORE, CameraTransfer.afterChunk(false, chunk, chunk.toLong(), 0))
        assertEquals(Next.MORE, CameraTransfer.afterChunk(false, chunk, chunk.toLong(), chunk.toLong()))
        assertEquals(Next.END, CameraTransfer.afterChunk(false, 0, 5_000, 0))
        assertEquals(Next.END, CameraTransfer.afterChunk(false, 1_000, chunk + 1_000L, chunk + 1_000L))
        // A size not to be trusted, or none: one more read decides.
        assertEquals(Next.PROBE, CameraTransfer.afterChunk(false, 1_000, chunk + 1_000L, 0))
        assertEquals(Next.PROBE, CameraTransfer.afterChunk(false, 1_000, chunk + 1_000L, 50_000_000))
        assertEquals(Next.PROBE, CameraTransfer.afterChunk(false, 1_000, chunk + 1_000L, 100))
    }

    @Test
    fun `a film ends at its size or an empty chunk, short chunks or not`() {
        assertEquals(Next.MORE, CameraTransfer.afterChunk(true, 1_000, 1_000, 5_000))
        assertEquals(Next.END, CameraTransfer.afterChunk(true, 1_000, 5_000, 5_000))
        // Nothing more while the size says more is due: cut short, not the end.
        assertEquals(Next.TRUNCATED, CameraTransfer.afterChunk(true, 0, 3_000, 5_000))
        assertEquals(Next.END, CameraTransfer.afterChunk(true, 0, 5_000, 5_000))
        // Without a size a film is read until the camera has nothing more.
        assertEquals(Next.MORE, CameraTransfer.afterChunk(true, 1_000, 1_000, 0))
    }

    @Test
    fun `an empty read short of the size is a truncated transfer, not the end`() {
        assertEquals(Next.TRUNCATED, CameraTransfer.afterChunk(false, 0, 0, 150_000_000))
        assertEquals(Next.TRUNCATED, CameraTransfer.afterChunk(false, 0, 80_000_000, 150_000_000))
        assertEquals(Next.TRUNCATED, CameraTransfer.afterChunk(true, 0, 0, 1_000))
        // At or past the size, or with no size given, an empty read is the end.
        assertEquals(Next.END, CameraTransfer.afterChunk(false, 0, 150_000_000, 150_000_000))
        assertEquals(Next.END, CameraTransfer.afterChunk(false, 0, 150_000_100, 150_000_000))
        assertEquals(Next.END, CameraTransfer.afterChunk(false, 0, 0, 0))
    }

    // region Getting back on a dropped link

    @Test
    fun `joins again twice, waiting longer the second time, then gives up`() {
        assertEquals(1_500L, CameraTransfer.reconnectDelay(1))
        assertEquals(3_000L, CameraTransfer.reconnectDelay(2))
        assertNull(CameraTransfer.reconnectDelay(3))
        assertNull(CameraTransfer.reconnectDelay(0))
        assertEquals(2, CameraTransfer.MAX_RECONNECTS)
    }

    @Test
    fun `a dropped link is transient`() {
        assertTrue(CameraTransfer.transient(null))
        assertTrue(CameraTransfer.transient(SocketTimeoutException("Read timed out")))
        assertTrue(CameraTransfer.transient(SocketException("Software caused connection abort")))
        assertTrue(CameraTransfer.transient(java.io.EOFException()))
        assertTrue(CameraTransfer.transient(IOException("no session")))
        assertTrue(CameraTransfer.transient(RuntimeException("wrapped", SocketException("Connection reset"))))
    }

    @Test
    fun `the camera refusing, a stop, or Android forbidding the socket is not`() {
        assertFalse(CameraTransfer.transient(FujiPtp.PtpException("GetPartialObject 0x2009", 0x2009)))
        assertFalse(CameraTransfer.transient(CancellationException("stopped")))
        assertFalse(CameraTransfer.transient(SecurityException("no permission")))
        assertFalse(CameraTransfer.transient(SocketException("bindSocket failed: EPERM (Operation not permitted)")))
        assertFalse(CameraTransfer.transient(IOException("connect failed", SocketException("EACCES (Permission denied)"))))
        assertFalse(CameraTransfer.transient(IllegalStateException("MediaStore refused DSCF0001.JPG")))
        assertFalse(CameraTransfer.transient(RuntimeException("wrapped", SecurityException("lockdown"))))
    }

    private fun after(
        error: Throwable? = SocketTimeoutException(),
        stopped: Boolean = false,
        stale: Boolean = false,
        sessionWanted: Boolean = true,
        recovering: Boolean = false,
        reconnects: Int = 0,
    ) = CameraTransfer.afterFailure(error, stopped, stale, sessionWanted, recovering, reconnects)

    @Test
    fun `the first transient failure joins again, counting the attempts`() {
        assertEquals(Decision.Reconnect(1, 1_500), after())
        assertEquals(Decision.Reconnect(2, 3_000), after(reconnects = 1))
        assertEquals(Decision.Reconnect(1, 1_500), after(error = null))
        assertEquals(Decision.GiveUp, after(reconnects = 2))
    }

    @Test
    fun `a transfer failing while a join again is under way waits for it`() {
        assertEquals(Decision.Wait, after(recovering = true))
        assertEquals(Decision.Wait, after(recovering = true, reconnects = 2))
        assertEquals(Decision.GiveUp, after(error = FujiPtp.PtpException("refused"), recovering = true))
    }

    @Test
    fun `one from a session already ended goes on only if another is wanted`() {
        assertEquals(Decision.Wait, after(error = IOException("session ended"), stale = true))
        assertEquals(Decision.Wait, after(error = FujiPtp.PtpException("refused"), stale = true))
        assertEquals(Decision.GiveUp, after(stale = true, sessionWanted = false))
    }

    @Test
    fun `nothing is retried once stopped or for good`() {
        assertEquals(Decision.GiveUp, after(stopped = true))
        assertEquals(Decision.GiveUp, after(stopped = true, stale = true))
        assertEquals(Decision.GiveUp, after(stopped = true, recovering = true))
        assertEquals(Decision.GiveUp, after(error = SecurityException()))
        assertEquals(Decision.GiveUp, after(error = CancellationException()))
    }

    @Test
    fun `an import carries on from the next picture still on the card`() {
        val keys = listOf("a", "b", "c", "d")
        assertEquals(0, CameraTransfer.nextListed(keys, 0, setOf("a", "b", "c", "d")))
        assertEquals(2, CameraTransfer.nextListed(keys, 2, setOf("a", "b", "c", "d")))
        // Deleted on the camera while the Wi-Fi was down.
        assertEquals(3, CameraTransfer.nextListed(keys, 1, setOf("a", "d")))
        assertEquals(4, CameraTransfer.nextListed(keys, 1, setOf("a")))
        assertEquals(4, CameraTransfer.nextListed(keys, 4, setOf("a", "b", "c", "d")))
        assertEquals(4, CameraTransfer.nextListed(keys, 0, emptySet()))
        assertEquals(0, CameraTransfer.nextListed(keys, -3, setOf("a")))
        // Brought down meanwhile, as one opened in the viewer.
        assertEquals(2, CameraTransfer.nextListed(keys, 0, setOf("a", "b", "c"), done = setOf("a", "b")))
        assertEquals(0, CameraTransfer.nextListed(emptyList(), 0, setOf("a")))
    }

    // endregion

    // region Progress

    @Test
    fun `the speed is over the last few seconds`() {
        val speed = CameraTransfer.Speed(windowMs = 3_000)
        assertEquals(0.0, speed.add(0, 0), 0.0)
        assertEquals(1_000_000.0, speed.add(1_000, 1_000_000), 1e-6)
        assertEquals(1_000_000.0, speed.add(2_000, 2_000_000), 1e-6)
        // Faster now: the start drops out of the window.
        speed.add(3_000, 6_000_000)
        speed.add(4_000, 10_000_000)
        assertEquals(3_000_000.0, speed.add(5_000, 11_000_000), 1e-6)
    }

    @Test
    fun `a resumed download counts only what came this time`() {
        val speed = CameraTransfer.Speed()
        speed.add(10_000, 40_000_000)
        assertEquals(2_000_000.0, speed.add(10_500, 41_000_000), 1e-6)
    }

    @Test
    fun `a speed going backwards starts over, and no time passed is no speed`() {
        val speed = CameraTransfer.Speed()
        speed.add(0, 5_000_000)
        speed.add(1_000, 6_000_000)
        assertEquals(0.0, speed.add(1_500, 1_000), 0.0)
        val same = CameraTransfer.Speed()
        same.add(100, 0)
        assertEquals(0.0, same.add(100, 500), 0.0)
    }

    @Test
    fun `progress is shown at most every interval`() {
        val throttle = CameraTransfer.Throttle(300)
        assertTrue(throttle.due(0))
        assertFalse(throttle.due(100))
        assertFalse(throttle.due(299))
        assertTrue(throttle.due(300))
        assertFalse(throttle.due(500))
        assertTrue(throttle.due(10_000))
    }

    private fun progress(done: Long, total: Long, speed: Double = 0.0, index: Int = 0, count: Int = 1) =
        TransferProgress("DSCF0001.RAF", done, total, speed, index, count)

    @Test
    fun `progress reads as a share and a speed`() {
        assertEquals("45% · 12.4 MB/s", CameraTransfer.describe(progress(45, 100, 12_400_000.0)))
        assertEquals("48.2 MB · 12.4 MB/s", CameraTransfer.describe(progress(48_200_000, 0, 12_400_000.0)))
        assertEquals("0%", CameraTransfer.describe(progress(0, 120_000_000)))
        assertEquals("0.0 MB", CameraTransfer.describe(progress(0, 0)))
        assertEquals("100% · 0.5 MB/s", CameraTransfer.describe(progress(130, 100, 500_000.0)))
    }

    @Test
    fun `time left is what remains at the current speed, rounded up`() {
        assertEquals(6L, CameraTransfer.etaSeconds(progress(42_000_000, 100_000_000, 10_000_000.0)))
        assertEquals(4L, CameraTransfer.etaSeconds(progress(60_000_000, 100_000_000, 10_000_000.0)))
        assertEquals(1L, CameraTransfer.etaSeconds(progress(99_999_999, 100_000_000, 10_000_000.0)))
        assertEquals(0L, CameraTransfer.etaSeconds(progress(100_000_000, 100_000_000, 10_000_000.0)))
        assertEquals(0L, CameraTransfer.etaSeconds(progress(130, 100, 5.0)))
        assertNull(CameraTransfer.etaSeconds(progress(10, 0, 10.0)))
        assertNull(CameraTransfer.etaSeconds(progress(10, 100, 0.0)))
    }

    @Test
    fun `time left reads in seconds, then minutes and seconds`() {
        assertEquals("0s", CameraTransfer.formatEta(0))
        assertEquals("18s", CameraTransfer.formatEta(18))
        assertEquals("59s", CameraTransfer.formatEta(59))
        assertEquals("1m 0s", CameraTransfer.formatEta(60))
        assertEquals("1m 12s", CameraTransfer.formatEta(72))
        assertEquals("61m 1s", CameraTransfer.formatEta(3_661))
        assertEquals("0s", CameraTransfer.formatEta(-5))
    }

    @Test
    fun `progress with time left adds it only when known`() {
        assertEquals("42% · 28.4 MB/s · 3s", CameraTransfer.describeWithEta(progress(42_000_000, 100_000_000, 28_400_000.0)))
        assertEquals("28% · 1.0 MB/s · 1m 12s", CameraTransfer.describeWithEta(progress(28_000_000, 100_000_000, 1_000_000.0)))
        assertEquals("48.2 MB · 12.4 MB/s", CameraTransfer.describeWithEta(progress(48_200_000, 0, 12_400_000.0)))
        assertEquals("0%", CameraTransfer.describeWithEta(progress(0, 120_000_000)))
    }

    @Test
    fun `the share of a file is never past its ends`() {
        assertEquals(0, CameraTransfer.percent(progress(10, 0)))
        assertEquals(0, CameraTransfer.percent(progress(-5, 100)))
        assertEquals(99, CameraTransfer.percent(progress(99_999, 100_000)))
        assertEquals(100, CameraTransfer.percent(progress(200, 100)))
    }

    @Test
    fun `the share of an import counts the file under way by its part`() {
        assertEquals(0, CameraTransfer.overallPercent(progress(0, 100, index = 0, count = 4)))
        assertEquals(37, CameraTransfer.overallPercent(progress(50, 100, index = 1, count = 4)))
        assertEquals(100, CameraTransfer.overallPercent(progress(100, 100, index = 3, count = 4)))
        assertEquals(50, CameraTransfer.overallPercent(progress(0, 0, index = 1, count = 2)))
        assertEquals(0, CameraTransfer.overallPercent(progress(50, 100, index = 0, count = 0)))
    }

    @Test
    fun `keys asked for come down in their order, once, only those still missing`() {
        val missing = setOf("a", "b", "d")
        assertEquals(listOf("d", "a", "b"), CameraTransfer.pending(listOf("d", "a", "c", "a", "b"), missing))
        assertEquals(emptyList<String>(), CameraTransfer.pending(listOf("c", "e"), missing))
        assertEquals(emptyList<String>(), CameraTransfer.pending(emptyList(), missing))
    }

    @Test
    fun `keys asked for while listed afresh are carried on where still listed`() {
        // A batch from importKeys, after the link dropped: one picture deleted on the camera meanwhile, one brought down.
        val keys = CameraTransfer.pending(listOf("k1", "k2", "k3", "k4"), setOf("k1", "k2", "k3", "k4"))
        assertEquals(1, CameraTransfer.nextListed(keys, 1, listed = setOf("k1", "k2", "k4"), done = emptySet()))
        assertEquals(3, CameraTransfer.nextListed(keys, 2, listed = setOf("k1", "k2", "k4")))
        assertEquals(4, CameraTransfer.nextListed(keys, 2, listed = setOf("k1", "k2", "k4"), done = setOf("k4")))
    }

    @Test
    fun `megabytes are decimal, written the same in every language`() {
        val default = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("12.4 MB", CameraTransfer.megabytes(12_400_000.0))
        } finally {
            java.util.Locale.setDefault(default)
        }
        assertEquals("0.0 MB", CameraTransfer.megabytes(0.0))
        assertEquals("1048.6 MB", CameraTransfer.megabytes(1_048_576_000.0))
    }

    // endregion

    @Test
    fun `selection sizes in megabytes below a gigabyte, then gigabytes`() {
        assertEquals("0.0 MB", CameraTransfer.formatBytes(0))
        assertEquals("0.0 MB", CameraTransfer.formatBytes(-5))
        assertEquals("182.4 MB", CameraTransfer.formatBytes(182_400_000))
        assertEquals("999.9 MB", CameraTransfer.formatBytes(999_940_000))
        assertEquals("1.00 GB", CameraTransfer.formatBytes(999_950_000))
        assertEquals("1.42 GB", CameraTransfer.formatBytes(1_420_000_000))
        // Fourteen GFX100S II RAFs of about 150 MB.
        assertEquals("2.10 GB", CameraTransfer.formatBytes(14 * 150_000_000L))
    }
}
