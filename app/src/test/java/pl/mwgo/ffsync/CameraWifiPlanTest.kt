package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraWifiPlanTest {

    @Test
    fun `visible in scan always prefers visible mode over hidden`() {
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = true,
                rememberedMode = "FUJIFILM-GFX100SII-07CE:hidden",
            ),
        )
    }

    @Test
    fun `remembered mode applies only to matching ssid`() {
        val visible = CameraWifiPlan.encodeMode("FUJIFILM-GFX100SII-07CE", hidden = false)
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = visible,
            ),
        )
        // A different SSID ignores the old remembered visibility and falls back to passphrase presence.
        assertTrue(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-X100VI-1234",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = visible,
            ),
        )
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-OPEN",
                passphrase = "",
                visibleInScan = false,
                rememberedMode = "",
            ),
        )
    }

    @Test
    fun `ptp init timeouts ramp up progressively`() {
        assertEquals(3_500, CameraWifiPlan.connectTimeoutMs(0))
        assertEquals(5_000, CameraWifiPlan.connectTimeoutMs(1))
        assertEquals(7_000, CameraWifiPlan.connectTimeoutMs(2))
        assertEquals(7_000, CameraWifiPlan.connectTimeoutMs(5))
    }

    @Test
    fun `preview queue orders newer viewport first and top-to-bottom within same viewport`() {
        val preview = 1
        // Same batch: rank 0 (top-left) comes before rank 15 (bottom-right)
        assertTrue(
            CameraWifiPlan.compareJobs(preview, preview, 2L, 0, 10L, preview, 2L, 15, 25L) < 0,
        )
        // Newer batch (scrolled to row 20) jumps ahead of older batch (row 1)
        assertTrue(
            CameraWifiPlan.compareJobs(preview, preview, 3L, 10, 30L, preview, 2L, 0, 10L) < 0,
        )
        // URGENT (0) < PREVIEW (1) < IMPORT (2) < BACKFILL (3)
        assertTrue(
            CameraWifiPlan.compareJobs(preview, 0, 0L, 0, 99L, preview, 5L, 0, 1L) < 0,
        )
        assertTrue(
            CameraWifiPlan.compareJobs(preview, preview, 1L, 99, 99L, 2, 0L, 0, 1L) < 0,
        )
        assertTrue(
            CameraWifiPlan.compareJobs(preview, 2, 0L, 0, 99L, 3, 0L, 0, 1L) < 0,
        )
        assertTrue(
            CameraWifiPlan.compareJobs(preview, preview, 1L, 0, 99L, 3, 0L, 0, 1L) < 0,
        )
        // Multiple BACKFILL (3) chunks run FIFO by sequence number.
        assertTrue(
            CameraWifiPlan.compareJobs(preview, 3, 0L, 0, 10L, 3, 0L, 0, 11L) < 0,
        )
    }

    @Test
    fun `adopt date window bounds mediastore query around unknown camera photos`() {
        val margin = 36 * 3600_000L
        assertNull(CameraWifiPlan.adoptDateWindow(emptyList(), margin))
        assertNull(CameraWifiPlan.adoptDateWindow(listOf(0L, -10L), margin))
        val t1 = 1_700_000_000_000L
        val t2 = 1_700_010_000_000L
        val range = CameraWifiPlan.adoptDateWindow(listOf(0L, t2, t1), margin)!!
        assertEquals(t1 - margin, range.first)
        assertEquals(t2 + margin, range.last)
    }

    @Test
    fun `gfx100s2 4to3 landscape preview takes zero-decode fast path`() {
        // 640x480 embedded preview matches 11648x8736 (4:3) at 0 degrees -> no transform needed
        assertFalse(
            CameraWifiPlan.needsBitmapTransform(
                previewW = 640,
                previewH = 480,
                infoW = 11648,
                infoH = 8736,
                degrees = 0,
                maxSide = 2048,
            ),
        )
        // Portrait rotation (90 deg) requires transform
        assertTrue(
            CameraWifiPlan.needsBitmapTransform(
                previewW = 640,
                previewH = 480,
                infoW = 11648,
                infoH = 8736,
                degrees = 90,
                maxSide = 2048,
            ),
        )
        // 3:2 shot inside 4:3 preview (letterboxed) requires crop
        assertTrue(
            CameraWifiPlan.needsBitmapTransform(
                previewW = 640,
                previewH = 480,
                infoW = 6240,
                infoH = 4160,
                degrees = 0,
                maxSide = 2048,
            ),
        )
        // Oversized embedded JPEG (> maxSide) requires bounded decode
        assertTrue(
            CameraWifiPlan.needsBitmapTransform(
                previewW = 4000,
                previewH = 3000,
                infoW = 0,
                infoH = 0,
                degrees = 0,
                maxSide = 2048,
            ),
        )
    }
}
