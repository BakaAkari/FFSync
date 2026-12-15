package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.NearbyDiscovery.DiscoveredDevice

class CameraDiscoveryTest {

    private fun device(address: String, name: String?, rssi: Int = -70, seen: Long = 0L) =
        DiscoveredDevice(address, name, rssi, seen)

    private fun mergeAll(vararg devices: DiscoveredDevice, bonded: Set<String> = emptySet()) =
        devices.fold(emptyList<DiscoveredDevice>()) { list, it -> NearbyDiscovery.merge(list, it, bonded) }

    // region Names

    @Test
    fun `gfx and x bodies are cameras`() {
        listOf("GFX100S II", "X100VI", "X-E5", "X-T5", "gfx50r").forEach { assertTrue(it, FujifilmNames.looksLikeCamera(it)) }
    }

    @Test
    fun `maker prefixed names are cameras`() {
        listOf("FUJIFILM GFX100S II", "FUJIFILM X-T5", "Fujifilm X-H2", "FinePix X100", "FINEPIX XP140", "  FUJIFILM X-M5")
            .forEach { assertTrue(it, FujifilmNames.looksLikeCamera(it)) }
    }

    @Test
    fun `phones headphones and consoles are not cameras`() {
        listOf("Pixel 9", "OPPO Find X8", "OPPO", "AirPods Pro", "WH-1000XM5", "Xperia 1", "Xbox", "Xbox Wireless Controller", "Mi Band 9")
            .forEach { assertFalse(it, FujifilmNames.looksLikeCamera(it)) }
    }

    @Test
    fun `missing or blank names are not cameras`() {
        listOf(null, "", "   ").forEach { assertFalse(it.toString(), FujifilmNames.looksLikeCamera(it)) }
    }

    // endregion

    // region Merge

    @Test
    fun `paired devices are left out whatever the case of the address`() {
        val merged = mergeAll(
            device("aa:bb:cc:dd:ee:01", "X-T5"),
            device("AA:BB:CC:DD:EE:02", "GFX100S II"),
            bonded = setOf("AA:BB:CC:DD:EE:01"),
        )
        assertEquals(listOf("AA:BB:CC:DD:EE:02"), merged.map { it.address })
    }

    @Test
    fun `a device later paired is dropped from the list`() {
        val before = mergeAll(device("AA:BB:CC:DD:EE:01", "X-T5"))
        val after = NearbyDiscovery.merge(before, device("aa:bb:cc:dd:ee:01", "X-T5"), setOf("AA:BB:CC:DD:EE:01"))
        assertTrue(after.isEmpty())
    }

    @Test
    fun `the same address seen again is updated not added`() {
        val merged = mergeAll(
            device("AA:BB:CC:DD:EE:01", "X-E5", rssi = -80, seen = 1),
            device("aa:bb:cc:dd:ee:01", "X-E5", rssi = -55, seen = 2),
        )
        assertEquals(1, merged.size)
        assertEquals(-55, merged.single().rssi)
        assertEquals(2L, merged.single().lastSeenMs)
    }

    @Test
    fun `a nameless packet keeps the name already known`() {
        val merged = mergeAll(
            device("AA:BB:CC:DD:EE:01", "GFX100S II", seen = 1),
            device("AA:BB:CC:DD:EE:01", null, rssi = -50, seen = 2),
            device("AA:BB:CC:DD:EE:01", "  ", rssi = -52, seen = 3),
        )
        assertEquals("GFX100S II", merged.single().name)
        assertEquals(-52, merged.single().rssi)
    }

    @Test
    fun `a name arriving later fills in`() {
        val merged = mergeAll(device("AA:BB:CC:DD:EE:01", null), device("AA:BB:CC:DD:EE:01", "X-T50"))
        assertEquals("X-T50", merged.single().name)
        assertTrue(merged.single().isCamera)
    }

    @Test
    fun `cameras come first then the strongest signal`() {
        val merged = mergeAll(
            device("00:00:00:00:00:01", "Pixel 9", rssi = -40),
            device("00:00:00:00:00:02", "X-E5", rssi = -85),
            device("00:00:00:00:00:03", "GFX100S II", rssi = -60),
            device("00:00:00:00:00:04", "AirPods Pro", rssi = -50),
        )
        assertEquals(listOf("GFX100S II", "X-E5", "Pixel 9", "AirPods Pro"), merged.map { it.name })
    }

    @Test
    fun `equal signal is ordered by name then address`() {
        val merged = mergeAll(
            device("00:00:00:00:00:02", "X-T5", rssi = -60),
            device("00:00:00:00:00:01", "X-T5", rssi = -60),
            device("00:00:00:00:00:03", "GFX100S II", rssi = -60),
        )
        assertEquals(listOf("00:00:00:00:00:03", "00:00:00:00:00:01", "00:00:00:00:00:02"), merged.map { it.address })
    }

    // endregion

    // region Visible

    private val mixed = mergeAll(
        device("00:00:00:00:00:01", "Pixel 9", rssi = -40),
        device("00:00:00:00:00:02", "FUJIFILM X-T5", rssi = -75),
        device("00:00:00:00:00:03", null, rssi = -30),
        device("00:00:00:00:00:04", "My Studio Cam", rssi = -45),
        device("00:00:00:00:00:05", "GFX100S II", rssi = -65),
    )

    @Test
    fun `by default only the cameras show`() {
        assertEquals(listOf("GFX100S II", "FUJIFILM X-T5"), NearbyDiscovery.visible(mixed, includeOthers = false).map { it.name })
    }

    @Test
    fun `with others every named device shows, cameras first`() {
        assertEquals(
            listOf("GFX100S II", "FUJIFILM X-T5", "Pixel 9", "My Studio Cam"),
            NearbyDiscovery.visible(mixed, includeOthers = true).map { it.name },
        )
    }

    @Test
    fun `nothing nearby shows nothing`() {
        assertTrue(NearbyDiscovery.visible(emptyList(), includeOthers = true).isEmpty())
        assertTrue(NearbyDiscovery.visible(mergeAll(device("00:00:00:00:00:01", "Pixel 9")), includeOthers = false).isEmpty())
    }

    // endregion

    // region Signal

    @Test
    fun `signal bars go from one to four`() {
        assertEquals(4, NearbyDiscovery.signalBars(-40))
        assertEquals(4, NearbyDiscovery.signalBars(-60))
        assertEquals(3, NearbyDiscovery.signalBars(-61))
        assertEquals(3, NearbyDiscovery.signalBars(-70))
        assertEquals(2, NearbyDiscovery.signalBars(-80))
        assertEquals(1, NearbyDiscovery.signalBars(-81))
        assertEquals(1, NearbyDiscovery.signalBars(-127))
    }

    @Test
    fun `rssi is shown in dBm`() {
        assertEquals("-58 dBm", NearbyDiscovery.formatRssi(-58))
    }

    // endregion

    // region GalleryAutoConnect

    private fun shouldGalleryConnect(
        autoConnectEnabled: Boolean = true,
        cameraEnabled: Boolean = true,
        cameraConfigured: Boolean = true,
        bleReady: Boolean = true,
        savedWifiVisible: Boolean = false,
        wifiAlreadyActive: Boolean = false,
        alreadyTriedThisVisit: Boolean = false,
        userDisconnected: Boolean = false,
        sequenceRunning: Boolean = false,
        syncOnOpen: Boolean = false,
    ) = GalleryAutoConnect.shouldConnect(
        autoConnectEnabled = autoConnectEnabled,
        cameraEnabled = cameraEnabled,
        cameraConfigured = cameraConfigured,
        bleReady = bleReady,
        savedWifiVisible = savedWifiVisible,
        wifiAlreadyActive = wifiAlreadyActive,
        alreadyTriedThisVisit = alreadyTriedThisVisit,
        userDisconnected = userDisconnected,
        sequenceRunning = sequenceRunning,
        syncOnOpen = syncOnOpen,
    )

    @Test
    fun `gallery auto-connects when ble is ready or saved wifi is visible`() {
        assertTrue(shouldGalleryConnect(bleReady = true, savedWifiVisible = false))
        assertTrue(shouldGalleryConnect(bleReady = false, savedWifiVisible = true))
        assertFalse(shouldGalleryConnect(bleReady = false, savedWifiVisible = false))
    }

    @Test
    fun `gallery auto-connect respects setting, camera state, and active shutter sequence`() {
        assertFalse(shouldGalleryConnect(autoConnectEnabled = false))
        assertFalse(shouldGalleryConnect(cameraEnabled = false))
        assertFalse(shouldGalleryConnect(cameraConfigured = false))
        assertFalse(shouldGalleryConnect(sequenceRunning = true))
    }

    @Test
    fun `gallery auto-connect never loops after one try, manual disconnect, active wifi, or sync-on-open`() {
        assertFalse(shouldGalleryConnect(wifiAlreadyActive = true))
        assertFalse(shouldGalleryConnect(alreadyTriedThisVisit = true))
        assertFalse(shouldGalleryConnect(userDisconnected = true))
        assertFalse(shouldGalleryConnect(syncOnOpen = true))
    }

    // endregion
}
