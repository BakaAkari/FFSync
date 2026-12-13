package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Test
import pl.mwgo.ffsync.CameraTransfer.Next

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
        assertEquals(Next.END, CameraTransfer.afterChunk(true, 0, 3_000, 5_000))
        // Without a size a film is read until the camera has nothing more.
        assertEquals(Next.MORE, CameraTransfer.afterChunk(true, 1_000, 1_000, 0))
    }
}
