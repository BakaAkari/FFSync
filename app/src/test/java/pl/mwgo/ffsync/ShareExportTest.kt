package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ShareExportTest {

    @Test
    fun `fitted to 2560 on the long side, proportions kept`() {
        // A GFX100S II frame, landscape and upright.
        assertEquals(2560 to 1920, ShareExport.fitDimensions(11648, 8736, 2560))
        assertEquals(1920 to 2560, ShareExport.fitDimensions(8736, 11648, 2560))
        // 65:24.
        assertEquals(2560 to 945, ShareExport.fitDimensions(11648, 4301, 2560))
        assertEquals(2560 to 2560, ShareExport.fitDimensions(8736, 8736, 2560))
    }

    @Test
    fun `a smaller picture is never enlarged`() {
        assertEquals(1600 to 1200, ShareExport.fitDimensions(1600, 1200, 2560))
        assertEquals(2560 to 100, ShareExport.fitDimensions(2560, 100, 2560))
        assertEquals(0 to 0, ShareExport.fitDimensions(0, 1200, 2560))
        // A sliver keeps at least a pixel.
        assertEquals(2560 to 1, ShareExport.fitDimensions(100_000, 3, 2560))
    }

    @Test
    fun `decoded as coarsely as still covers 2560`() {
        assertEquals(4, ShareExport.sampleSize(11648, 8736, 2560))
        assertEquals(2, ShareExport.sampleSize(6240, 4160, 2560))
        assertEquals(1, ShareExport.sampleSize(4000, 3000, 2560))
        assertEquals(1, ShareExport.sampleSize(1600, 1200, 2560))
    }

    @Test
    fun `the frame is even around and deeper below`() {
        for ((w, h) in listOf(2560 to 1920, 1920 to 2560, 2560 to 2560, 2560 to 945, 800 to 600)) {
            val m = ShareExport.frameMetrics(w, h)
            assertEquals(w + 2 * m.border, m.width)
            assertEquals(h + m.border + m.footer, m.height)
            assertTrue("$w×$h footer deeper than the border", m.footer > m.border * 2)
            assertTrue(m.border > 0)
            // Both lines within the footer, the second below the first.
            assertTrue(m.firstBaseline > m.footerTop + m.titleSize * 0.5f)
            assertTrue(m.secondBaseline > m.firstBaseline)
            assertTrue(m.secondBaseline < m.height)
            assertTrue(m.titleSize > m.subtitleSize && m.subtitleSize > m.badgeSize)
        }
    }

    @Test
    fun `the frame keeps the same weight landscape or portrait`() {
        val landscape = ShareExport.frameMetrics(2560, 1920)
        val portrait = ShareExport.frameMetrics(1920, 2560)
        assertEquals(landscape.border, portrait.border)
        assertEquals(landscape.footer, portrait.footer)
        assertEquals(77, landscape.border)
        assertEquals(269, landscape.footer)
    }

    @Test
    fun `a panorama's footer does not tower over it`() {
        val panorama = ShareExport.frameMetrics(2560, 945)
        val landscape = ShareExport.frameMetrics(2560, 1920)
        assertTrue(panorama.footer < landscape.footer)
        assertTrue(panorama.footer.toFloat() / panorama.height < 0.15f)
        assertTrue(panorama.titleSize < landscape.titleSize)
    }

    @Test
    fun `the caption reads as a camera's`() {
        assertEquals("55mm · f/1.7 · 1/500s · ISO 125", ShareExport.formatCaption(55.0, 1.7, 0.002, 125))
        assertEquals("32.5mm · f/8 · 2s · ISO 80", ShareExport.formatCaption(32.5, 8.0, 2.0, 80))
        assertEquals("f/4 · 1/60s", ShareExport.formatCaption(null, 4.0, 1 / 60.0, 0))
        assertNull(ShareExport.formatCaption(null, null, null, null))
        assertNull(ShareExport.formatCaption(0.0, 0.0, 0.0, 0))
    }

    @Test
    fun `file names from the original's`() {
        assertEquals("DSCF0001_hd.jpg", ShareExport.fileName("DSCF0001.JPG", ShareExport.Mode.HD))
        assertEquals("DSCF0001_frame.jpg", ShareExport.fileName("DSCF0001.JPG", ShareExport.Mode.FRAME))
        assertEquals("my_photo__1_", ShareExport.stem("my photo (1).jpg"))
        assertEquals("photo", ShareExport.stem(".jpg"))
    }

    @Test
    fun `copies older than a day are cleaned up`() {
        val dir = Files.createTempDirectory("shared").toFile()
        try {
            val now = 10 * ShareExport.MAX_AGE_MS
            val old = java.io.File(dir, "old.jpg").apply { writeText("x"); setLastModified(now - ShareExport.MAX_AGE_MS - 1000) }
            val fresh = java.io.File(dir, "fresh.jpg").apply { writeText("x"); setLastModified(now - 1000) }
            ShareExport.cleanUp(dir, now)
            assertFalse(old.exists())
            assertTrue(fresh.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
