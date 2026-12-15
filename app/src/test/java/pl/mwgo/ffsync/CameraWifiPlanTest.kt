package pl.mwgo.ffsync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraWifiPlanTest {

    @Test
    fun `visible in scan always prefers visible mode over hidden`() {
        val v2Hidden = CameraWifiPlan.encodeMode("FUJIFILM-GFX100SII-07CE", hidden = true)
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = true,
                rememberedMode = v2Hidden,
            ),
        )
    }

    @Test
    fun `default is visible-first and legacy v1 hidden cache is ignored`() {
        // Fresh camera with WPA2 passphrase defaults to visible (modern Fujifilm APs broadcast SSID).
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = "",
            ),
        )
        // Legacy v1 poisoned "<ssid>:hidden" cache must be ignored so visible-first is restored.
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = "FUJIFILM-GFX100SII-07CE:hidden",
            ),
        )
        assertNull(
            CameraWifiPlan.parseMode("FUJIFILM-GFX100SII-07CE:hidden", "FUJIFILM-GFX100SII-07CE"),
        )
    }

    @Test
    fun `v2 remembered mode applies only to matching ssid`() {
        val hidden = CameraWifiPlan.encodeMode("FUJIFILM-X-T3-0001", hidden = true)
        val visible = CameraWifiPlan.encodeMode("FUJIFILM-GFX100SII-07CE", hidden = false)
        assertTrue(hidden.startsWith("v2:"))
        assertTrue(visible.startsWith("v2:"))

        assertTrue(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-X-T3-0001",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = hidden,
            ),
        )
        // A different SSID ignores another camera's remembered hidden mode and defaults to visible.
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = hidden,
            ),
        )
        assertFalse(
            CameraWifiPlan.preferHidden(
                ssid = "FUJIFILM-GFX100SII-07CE",
                passphrase = "secret",
                visibleInScan = false,
                rememberedMode = visible,
            ),
        )
    }

    @Test
    fun `preferred channels prioritize remembered frequency and cap at device limit`() {
        assertFalse(CameraWifiPlan.isValidWifiFrequencyMhz(0))
        assertFalse(CameraWifiPlan.isValidWifiFrequencyMhz(900))
        assertTrue(CameraWifiPlan.isValidWifiFrequencyMhz(2437))
        assertTrue(CameraWifiPlan.isValidWifiFrequencyMhz(5200))

        // Unknown frequency defaults to 5 GHz UNII-1 channels (36/40/44/48).
        assertArrayEquals(
            intArrayOf(5180, 5200, 5220, 5240),
            CameraWifiPlan.preferredChannelsMhz(lastFreqMhz = 0, maxChannels = 10),
        )
        // Remembered 5 GHz channel moves to the front without duplicating.
        assertArrayEquals(
            intArrayOf(5200, 5180, 5220, 5240),
            CameraWifiPlan.preferredChannelsMhz(lastFreqMhz = 5200, maxChannels = 10),
        )
        // Non-UNII-1 5 GHz frequency is placed first, capped at maxChannels.
        assertArrayEquals(
            intArrayOf(5745, 5180, 5200),
            CameraWifiPlan.preferredChannelsMhz(lastFreqMhz = 5745, maxChannels = 3),
        )
        // Remembered 2.4 GHz frequency builds 2.4 GHz channel set.
        assertArrayEquals(
            intArrayOf(2437, 2412, 2462),
            CameraWifiPlan.preferredChannelsMhz(lastFreqMhz = 2437, maxChannels = 10),
        )
        // Device returning 0 maxChannels disables channel restriction cleanly.
        assertArrayEquals(
            IntArray(0),
            CameraWifiPlan.preferredChannelsMhz(lastFreqMhz = 5200, maxChannels = 0),
        )
    }

    @Test
    fun `staged join avoids 20s scan sleep for approved APs without cutting off first-time user prompt`() {
        // Approved visible AP on API 34+: starts with preferred channels and fast repoke.
        val approvedStart = CameraWifiPlan.initialJoinStage(
            hidden = false,
            hasPreferredChannels = true,
            hasRememberedApproval = true,
        )
        assertEquals(CameraWifiPlan.JoinStage.PREFERRED_CHANNELS, approvedStart)
        assertNotNull(CameraWifiPlan.repokeDelayMs(approvedStart, hasRememberedApproval = true))

        // Escalation order: PREFERRED_CHANNELS -> FULL_BAND_PRIMARY -> FULL_BAND_RETRY -> OPPOSITE_VISIBILITY -> null.
        val s2 = CameraWifiPlan.nextJoinStage(approvedStart, allowOppositeVisibility = true)
        assertEquals(CameraWifiPlan.JoinStage.FULL_BAND_PRIMARY, s2)
        assertNotNull(CameraWifiPlan.repokeDelayMs(s2!!, hasRememberedApproval = true))

        val s3 = CameraWifiPlan.nextJoinStage(s2, allowOppositeVisibility = true)
        assertEquals(CameraWifiPlan.JoinStage.FULL_BAND_RETRY, s3)
        assertNull(CameraWifiPlan.repokeDelayMs(s3!!, hasRememberedApproval = true))

        val s4 = CameraWifiPlan.nextJoinStage(s3, allowOppositeVisibility = true)
        assertEquals(CameraWifiPlan.JoinStage.OPPOSITE_VISIBILITY, s4)
        assertNull(CameraWifiPlan.repokeDelayMs(s4!!, hasRememberedApproval = true))
        assertNull(CameraWifiPlan.nextJoinStage(s4, allowOppositeVisibility = true))

        // Without opposite visibility fallback, stops after FULL_BAND_RETRY.
        assertNull(CameraWifiPlan.nextJoinStage(s3, allowOppositeVisibility = false))

        // Unapproved first-time camera: starts at FULL_BAND_PRIMARY with NO repoke so user can tap system dialog.
        val firstTimeStart = CameraWifiPlan.initialJoinStage(
            hidden = false,
            hasPreferredChannels = true,
            hasRememberedApproval = false,
        )
        assertEquals(CameraWifiPlan.JoinStage.FULL_BAND_PRIMARY, firstTimeStart)
        assertNull(CameraWifiPlan.repokeDelayMs(firstTimeStart, hasRememberedApproval = false))

        // Hidden SSID skips preferred channels.
        assertEquals(
            CameraWifiPlan.JoinStage.FULL_BAND_PRIMARY,
            CameraWifiPlan.initialJoinStage(hidden = true, hasPreferredChannels = true, hasRememberedApproval = true),
        )
    }

    @Test
    fun `speculative wifi join reconciliation keeps matching scan and replaces changed credentials`() {
        assertEquals(
            CameraWifiPlan.SpeculativeAction.START_FRESH,
            CameraWifiPlan.reconcileSpeculativeJoin(hasActiveJoin = false, sameCredentials = false),
        )
        assertEquals(
            CameraWifiPlan.SpeculativeAction.START_FRESH,
            CameraWifiPlan.reconcileSpeculativeJoin(hasActiveJoin = false, sameCredentials = true),
        )
        assertEquals(
            CameraWifiPlan.SpeculativeAction.KEEP_SPECULATIVE,
            CameraWifiPlan.reconcileSpeculativeJoin(hasActiveJoin = true, sameCredentials = true),
        )
        assertEquals(
            CameraWifiPlan.SpeculativeAction.REPLACE_WITH_BLE,
            CameraWifiPlan.reconcileSpeculativeJoin(hasActiveJoin = true, sameCredentials = false),
        )
    }

    @Test
    fun `fast list unsupported memory skips known incompatible camera addresses without affecting others`() {
        val gfx = "68:E2:D1:20:F8:BF"
        val xt5 = "AA:BB:CC:DD:EE:FF"

        assertTrue(CameraWifiPlan.shouldUseFastList(settingEnabled = true, cameraAddress = gfx, unsupportedAddresses = ""))
        assertFalse(CameraWifiPlan.shouldUseFastList(settingEnabled = false, cameraAddress = gfx, unsupportedAddresses = ""))

        val stored1 = CameraWifiPlan.addUnsupportedAddress("", gfx)
        assertEquals(gfx, stored1)
        assertFalse(CameraWifiPlan.shouldUseFastList(settingEnabled = true, cameraAddress = gfx, unsupportedAddresses = stored1))
        assertTrue(CameraWifiPlan.shouldUseFastList(settingEnabled = true, cameraAddress = xt5, unsupportedAddresses = stored1))

        // Deduplicates repeated additions and supports multiple cameras.
        assertEquals(stored1, CameraWifiPlan.addUnsupportedAddress(stored1, gfx))
        val stored2 = CameraWifiPlan.addUnsupportedAddress(stored1, xt5)
        assertFalse(CameraWifiPlan.shouldUseFastList(settingEnabled = true, cameraAddress = gfx, unsupportedAddresses = stored2))
        assertFalse(CameraWifiPlan.shouldUseFastList(settingEnabled = true, cameraAddress = xt5, unsupportedAddresses = stored2))
        assertTrue(CameraWifiPlan.shouldUseFastList(settingEnabled = true, cameraAddress = "", unsupportedAddresses = stored2))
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
