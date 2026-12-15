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
        searching: Boolean = false,
    ) = CameraStatus.of(chosen, enabled, wifi, joining, bluetooth, failed, cameraOn, searching)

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

    @Test
    fun searchingShowsWhenNothingElseIsKnown() {
        assertEquals(CameraStatus.SEARCHING, status(searching = true))
    }

    @Test
    fun searchingRanksBelowEveryLiveState() {
        assertEquals(CameraStatus.WIFI, status(wifi = true, searching = true))
        assertEquals(CameraStatus.CONNECTING, status(joining = true, searching = true))
        assertEquals(CameraStatus.BLUETOOTH, status(bluetooth = true, searching = true))
        assertEquals(CameraStatus.FAILED, status(failed = true, searching = true))
        assertEquals(CameraStatus.CONNECTING, status(cameraOn = true, searching = true))
    }

    @Test
    fun searchingIsHiddenWhenOffOrUnchosen() {
        assertEquals(CameraStatus.OFF, status(enabled = false, searching = true))
        assertEquals(CameraStatus.UNCHOSEN, status(chosen = false, searching = true))
    }

    @Test
    fun searchingDefaultsToOffForOlderCallers() {
        assertEquals(
            CameraStatus.STANDBY,
            CameraStatus.of(chosen = true, enabled = true, wifi = false, joining = false, bluetooth = false, failed = false, cameraOn = false),
        )
    }

    @Test
    fun searchingIsBusyAndNotLinked() {
        assertEquals(R.color.status_busy, CameraStatus.SEARCHING.color)
        assertEquals(R.string.status_searching, CameraStatus.SEARCHING.label)
        assertFalse(CameraStatus.SEARCHING.linked)
    }
}
