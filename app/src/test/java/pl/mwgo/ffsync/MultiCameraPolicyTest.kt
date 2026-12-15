package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiCameraPolicyTest {

    @Test
    fun `camera preference keys isolate per normalized mac address`() {
        assertEquals("cam_AABBCCDDEEFF_wifi", MultiCameraPolicy.cameraPrefKey("aa:bb:cc:dd:ee:ff", "wifi"))
        assertEquals("cam_AABBCCDDEEFF_wifi", MultiCameraPolicy.cameraPrefKey("AA:BB:CC:DD:EE:FF", "wifi"))
        assertEquals("cam_112233445566_wifiFreq", MultiCameraPolicy.cameraPrefKey("11:22:33:44:55:66", "wifiFreq"))
    }

    @Test
    fun `watch targets include all paired cameras only when auto-switch is enabled`() {
        val paired = listOf("AA:BB:CC:DD:EE:01", "aa:bb:cc:dd:ee:02", "AA:BB:CC:DD:EE:03")

        assertEquals(
            listOf("AA:BB:CC:DD:EE:01"),
            MultiCameraPolicy.watchAddresses("aa:bb:cc:dd:ee:01", paired, autoSwitchEnabled = false),
        )
        assertEquals(
            listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"),
            MultiCameraPolicy.watchAddresses("aa:bb:cc:dd:ee:01", paired, autoSwitchEnabled = true),
        )
    }

    @Test
    fun `auto-switch fires when idle and another paired camera powers on`() {
        assertTrue(
            MultiCameraPolicy.shouldAutoSwitch(
                autoSwitchEnabled = true,
                cameraEnabled = true,
                activeAddress = "AA:BB:CC:DD:EE:01",
                candidateAddress = "aa:bb:cc:dd:ee:02",
                candidateIsPairedCamera = true,
                activeBleReady = false,
                wifiActive = false,
                sequenceRunning = false,
                nowMs = 20_000L,
                lastAutoSwitchMs = 0L,
            )
        )
    }

    @Test
    fun `auto-switch never hijacks an active ble link, wifi transfer or shutter sequence`() {
        fun check(
            bleReady: Boolean = false,
            wifiActive: Boolean = false,
            seq: Boolean = false,
            autoEnabled: Boolean = true,
            cameraEnabled: Boolean = true,
            paired: Boolean = true,
            candidate: String = "AA:BB:CC:DD:EE:02",
            lastSwitch: Long = 0L,
            now: Long = 20_000L,
        ) = MultiCameraPolicy.shouldAutoSwitch(
            autoSwitchEnabled = autoEnabled,
            cameraEnabled = cameraEnabled,
            activeAddress = "AA:BB:CC:DD:EE:01",
            candidateAddress = candidate,
            candidateIsPairedCamera = paired,
            activeBleReady = bleReady,
            wifiActive = wifiActive,
            sequenceRunning = seq,
            nowMs = now,
            lastAutoSwitchMs = lastSwitch,
        )

        assertFalse("active BLE", check(bleReady = true))
        assertFalse("active Wi-Fi", check(wifiActive = true))
        assertFalse("sequence running", check(seq = true))
        assertFalse("auto-switch off", check(autoEnabled = false))
        assertFalse("link switch off", check(cameraEnabled = false))
        assertFalse("unpaired device", check(paired = false))
        assertFalse("same camera", check(candidate = "aa:bb:cc:dd:ee:01"))
        assertFalse("within cooldown", check(lastSwitch = 18_000L, now = 20_000L))
        assertTrue("after cooldown", check(lastSwitch = 14_000L, now = 20_000L))
    }

    @Test
    fun `switcher orders active first, then online, then most recently seen`() {
        val ordered = MultiCameraPolicy.orderSwitcherEntries(
            listOf(
                MultiCameraPolicy.SwitcherEntry("AA:01", "X-T5", active = false, connected = false, nearby = false, lastSeenMs = 100L, hasSavedWifi = true),
                MultiCameraPolicy.SwitcherEntry("AA:02", "X100VI", active = false, connected = false, nearby = true, lastSeenMs = 50L, hasSavedWifi = false),
                MultiCameraPolicy.SwitcherEntry("AA:03", "GFX100S II", active = true, connected = false, nearby = false, lastSeenMs = 10L, hasSavedWifi = true),
                MultiCameraPolicy.SwitcherEntry("AA:04", "X-H2S", active = false, connected = false, nearby = false, lastSeenMs = 500L, hasSavedWifi = true),
            )
        )
        assertEquals(listOf("GFX100S II", "X100VI", "X-H2S", "X-T5"), ordered.map { it.name })
    }
}
