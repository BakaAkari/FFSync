package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraStatusTest {

    private fun status(
        chosen: Boolean = true,
        enabled: Boolean = true,
        wifi: Boolean = false,
        joining: Boolean = false,
        bluetooth: Boolean = false,
        failed: Boolean = false,
        cameraOn: Boolean = false,
    ) = CameraStatus.of(chosen, enabled, wifi, joining, bluetooth, failed, cameraOn)

    @Test
    fun noCameraChosenComesFirst() {
        assertEquals(CameraStatus.UNCHOSEN, status(chosen = false, enabled = false, wifi = true, bluetooth = true))
    }

    @Test
    fun switchedOffHidesEverythingElse() {
        assertEquals(CameraStatus.OFF, status(enabled = false, wifi = true, bluetooth = true))
    }

    @Test
    fun wifiWinsOverBluetooth() {
        assertEquals(CameraStatus.WIFI, status(wifi = true, bluetooth = true, joining = true))
    }

    @Test
    fun joiningShowsConnecting() {
        assertEquals(CameraStatus.CONNECTING, status(joining = true, bluetooth = true))
    }

    @Test
    fun readyBluetoothWinsOverLastFailure() {
        assertEquals(CameraStatus.BLUETOOTH, status(bluetooth = true, failed = true))
        assertEquals(CameraStatus.FAILED, status(failed = true, cameraOn = true))
    }

    @Test
    fun cameraOnWithoutLinkIsConnectingElseStandby() {
        assertEquals(CameraStatus.CONNECTING, status(cameraOn = true))
        assertEquals(CameraStatus.STANDBY, status())
    }

    @Test
    fun onlyWifiAndBluetoothCountAsLinked() {
        assertTrue(CameraStatus.WIFI.linked)
        assertTrue(CameraStatus.BLUETOOTH.linked)
        CameraStatus.entries.filter { it != CameraStatus.WIFI && it != CameraStatus.BLUETOOTH }
            .forEach { assertFalse(it.name, it.linked) }
    }
}
