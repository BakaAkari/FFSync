package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.FujiPtp.ObjectInfo

class CameraListingTest {

    private fun info(handle: Int, name: String = "DSCF%04d.JPG".format(handle)) =
        ObjectInfo(handle, 0x3801, 1_000L + handle, 7728, 5152, name, "20261120T1000%02d".format(handle % 60))

    private val known = (1..10).associateWith { info(it) }

    @Test
    fun probesTheFirstMiddleAndLastStillListed() {
        assertEquals(listOf(1, 6, 10), CameraListing.probes((1..12).toList(), known))
        assertEquals(listOf(3, 7, 10), CameraListing.probes(listOf(3, 5, 7, 9, 10, 11), known))
    }

    @Test
    fun nothingToProbeWithoutAnEarlierLook() {
        assertEquals(emptyList<Int>(), CameraListing.probes((1..5).toList(), emptyMap()))
        assertEquals(emptyList<Int>(), CameraListing.probes(listOf(20, 21), known))
    }

    @Test
    fun oneProbeForASinglePicture() {
        assertEquals(listOf(4), CameraListing.probes(listOf(4), known))
    }

    @Test
    fun trustedOnlyWhenEveryProbeAnswersTheSame() {
        assertTrue(CameraListing.trusted(mapOf(1 to info(1), 10 to info(10)), known))
        // Numbers shifted by a picture deleted in the camera.
        assertFalse(CameraListing.trusted(mapOf(1 to info(1), 10 to info(10, "DSCF0011.JPG")), known))
        assertFalse(CameraListing.trusted(mapOf(1 to info(1), 10 to null), known))
        assertFalse(CameraListing.trusted(emptyMap(), known))
    }

    @Test
    fun keptForTheSameCameraOnly() {
        val text = CameraListing.encode("AA:BB", known.values)
        assertEquals(known, CameraListing.decode(text, "AA:BB"))
        assertEquals(emptyMap<Int, ObjectInfo>(), CameraListing.decode(text, "CC:DD"))
    }

    @Test
    fun aQuickListingWithoutSizesIsTrustedByNameAndDate() {
        val quick = info(10).copy(width = 0, height = 0, format = FujiPtp.FORMAT_JPEG)
        assertTrue(CameraListing.trusted(mapOf(10 to quick), known))
        assertFalse(CameraListing.trusted(mapOf(10 to quick.copy(captureDate = "20261120T100011")), known))
        assertFalse(CameraListing.sameObject(quick, null))
    }

    // region Progressive newest-first listing

    @Test
    fun orderNewestFirstReversesAscendingAndPreservesDescending() {
        val handles = listOf(1, 2, 3, 4, 5)
        // Standard Fuji ascending handle order: last handle has newer date -> reverse.
        assertEquals(
            listOf(5, 4, 3, 2, 1),
            CameraListing.orderNewestFirst(handles, "20261214T100000", "20261215T120000"),
        )
        // Already newest-first -> preserve.
        assertEquals(
            listOf(1, 2, 3, 4, 5),
            CameraListing.orderNewestFirst(handles, "20261215T120000", "20261214T100000"),
        )
        // Equal, missing, or invalid dates -> default to reversed (highest handle first).
        assertEquals(
            listOf(5, 4, 3, 2, 1),
            CameraListing.orderNewestFirst(handles, "20261215T120000", "20261215T120000"),
        )
        assertEquals(
            listOf(5, 4, 3, 2, 1),
            CameraListing.orderNewestFirst(handles, null, "20261215T120000"),
        )
        assertEquals(
            listOf(5, 4, 3, 2, 1),
            CameraListing.orderNewestFirst(handles, "2", "20261215T120000"),
        )
        assertEquals(listOf(42), CameraListing.orderNewestFirst(listOf(42), null, null))
        assertEquals(emptyList<Int>(), CameraListing.orderNewestFirst(emptyList(), null, null))
    }

    @Test
    fun splitInitialBatchSeparatesVisibleHeadFromBackgroundTail() {
        val thirty = (30 downTo 1).toList()
        val (initial, tail) = CameraListing.splitInitialBatch(thirty)
        assertEquals(CameraListing.INITIAL_LIST_BATCH, initial.size)
        assertEquals(30 - CameraListing.INITIAL_LIST_BATCH, tail.size)
        assertEquals((30 downTo 31 - CameraListing.INITIAL_LIST_BATCH).toList(), initial)

        val small = listOf(5, 4, 3)
        assertEquals(small to emptyList<Int>(), CameraListing.splitInitialBatch(small, initialLimit = 15))
        assertEquals(emptyList<Int>() to emptyList<Int>(), CameraListing.splitInitialBatch(emptyList(), initialLimit = 15))
    }

    // endregion

    // region Dual-slot selection, deduplication, and slotted cache

    @Test
    fun choosePrimarySlotPrefersMostHandlesAndBreaksTiesForInitialSlot() {
        assertEquals(2, CameraListing.choosePrimarySlot(mapOf(1 to 1, 2 to 180), initialSlot = 1))
        assertEquals(1, CameraListing.choosePrimarySlot(mapOf(1 to 50, 2 to 50), initialSlot = 1))
        assertEquals(2, CameraListing.choosePrimarySlot(mapOf(1 to 50, 2 to 50), initialSlot = 2))
        assertEquals(0, CameraListing.choosePrimarySlot(emptyMap(), initialSlot = 0))
    }

    @Test
    fun orderSlotsForListingPlacesPrimaryFirstAndSkipsEmptySlots() {
        val ordered = CameraListing.orderSlotsForListing(
            mapOf(1 to listOf(1, 2), 2 to emptyList(), 3 to listOf(10, 11, 12)),
            primarySlot = 3,
        )
        assertEquals(listOf(3 to listOf(10, 11, 12), 1 to listOf(1, 2)), ordered)
    }

    @Test
    fun orderSlotsForReadAvoidsSwitchingAwayFromActiveNonPrimarySlotAndEndsOnPrimary() {
        val ordered = listOf(1 to (1..500).toList(), 2 to (1..500).toList(), 3 to (1..10).toList())
        // Active slot 2 is non-primary -> read slot 2 first (0 switches), then 3, then primary 1 last.
        val readOrder = CameraListing.orderSlotsForRead(ordered, primarySlot = 1, activeSlot = 2)
        assertEquals(listOf(2, 3, 1), readOrder.map { it.first })

        // Active slot IS primary -> secondary slots read first, ending on primary.
        val primaryActive = CameraListing.orderSlotsForRead(
            listOf(2 to (1..1000).toList(), 1 to listOf(2)),
            primarySlot = 2,
            activeSlot = 2,
        )
        assertEquals(listOf(1, 2), primaryActive.map { it.first })
    }

    @Test
    fun shouldEagerlyReadSlotOnlyForSmallMultiSlotCards() {
        assertFalse(CameraListing.shouldEagerlyReadSlot(0, hasPeerSlots = true))
        assertTrue(CameraListing.shouldEagerlyReadSlot(1, hasPeerSlots = true))
        assertTrue(CameraListing.shouldEagerlyReadSlot(CameraListing.SECONDARY_INITIAL_BATCH, hasPeerSlots = true))
        assertFalse(CameraListing.shouldEagerlyReadSlot(CameraListing.SECONDARY_INITIAL_BATCH + 1, hasPeerSlots = true))
        assertFalse(CameraListing.shouldEagerlyReadSlot(1, hasPeerSlots = false))
    }

    @Test
    fun shouldDeferPeerSlotsOnlyWhenInitialSlotFillsFirstScreenAndNotDownloading() {
        // Active slot2 already has 1,000 photos -> defer peer slot1 to background backfill (~2s faster grid open).
        assertTrue(CameraListing.shouldDeferPeerSlots(1000, hasPeerSlots = true, downloading = false))
        assertTrue(CameraListing.shouldDeferPeerSlots(CameraListing.INITIAL_LIST_BATCH, hasPeerSlots = true, downloading = false))
        // Active slot1 has only 1 photo -> MUST enumerate peer slot2 synchronously so grid doesn't show 1 photo.
        assertFalse(CameraListing.shouldDeferPeerSlots(1, hasPeerSlots = true, downloading = false))
        assertFalse(CameraListing.shouldDeferPeerSlots(0, hasPeerSlots = true, downloading = false))
        // Full-card download or single-slot body -> never defer.
        assertFalse(CameraListing.shouldDeferPeerSlots(1000, hasPeerSlots = true, downloading = true))
        assertFalse(CameraListing.shouldDeferPeerSlots(1000, hasPeerSlots = false, downloading = false))
    }

    @Test
    fun isFullQualityThumbPromotes640pxNonRawThumbsAndExcludesRawsAndSmallThumbs() {
        assertTrue(CameraListing.isFullQualityThumb(isRaw = false, width = 640, height = 480))
        assertTrue(CameraListing.isFullQualityThumb(isRaw = false, width = 480, height = 640))
        assertFalse(CameraListing.isFullQualityThumb(isRaw = false, width = 160, height = 120))
        assertFalse(CameraListing.isFullQualityThumb(isRaw = false, width = 0, height = 0))
        // RAW full-screen previews need the multi-megapixel embedded RAF JPEG via 0x101B.
        assertFalse(CameraListing.isFullQualityThumb(isRaw = true, width = 640, height = 480))
    }

    @Test
    fun needsObjectInfoBeforeThumbRequiresExactSlotAndHandleMatch() {
        val target = CameraListing.SlotHandle(slot = 2, handle = 0x3E9)
        assertTrue(CameraListing.needsObjectInfoBeforeThumb(null, target))
        assertTrue(CameraListing.needsObjectInfoBeforeThumb(CameraListing.SlotHandle(2, 0x3D2), target))
        assertTrue(CameraListing.needsObjectInfoBeforeThumb(CameraListing.SlotHandle(1, 0x3E9), target))
        assertFalse(CameraListing.needsObjectInfoBeforeThumb(CameraListing.SlotHandle(2, 0x3E9), target))
    }

    @Test
    fun deduplicateAcrossSlotsKeepsPreferredSlotInBackupMode() {
        val slot1Copy = info(2, "DSCF4023.JPG").copy(slot = 1, captureDate = "20261215T120000")
        val slot2Copy = info(99, "dscf4023.jpg").copy(slot = 2, captureDate = "20261215T120000")
        val slot2Only = info(100, "DSCF4024.JPG").copy(slot = 2, captureDate = "20261215T120100")
        val noDate1 = info(5, "UNKNOWN.JPG").copy(slot = 1, captureDate = "")
        val noDate2 = info(5, "UNKNOWN.JPG").copy(slot = 2, captureDate = "")

        val deduped = CameraListing.deduplicateAcrossSlots(
            listOf(slot1Copy, slot2Copy, slot2Only, noDate1, noDate2),
            preferredSlot = 2,
        )
        assertEquals(listOf(slot2Copy, slot2Only, noDate2, noDate1), deduped)
    }

    @Test
    fun slottedCacheDistinguishesIdenticalHandlesOnDifferentSlotsAndReadsLegacyJson() {
        val slot1 = info(2, "DSCF0002.JPG").copy(slot = 1)
        val slot2 = info(2, "DSCF4023.JPG").copy(slot = 2)
        val encoded = CameraListing.encode("AA:BB", listOf(slot1, slot2))
        val decoded = CameraListing.decodeSlotted(encoded, "AA:BB")
        assertEquals(slot1, decoded[CameraListing.SlotHandle(1, 2)])
        assertEquals(slot2, decoded[CameraListing.SlotHandle(2, 2)])
        assertFalse(CameraListing.sameObject(slot1, slot1.copy(slot = 0)))

        // Legacy 7-element JSON (pre-v0.5.9) decodes cleanly with slot = 0.
        val legacyJson = """{"address":"AA:BB","objects":[[2,14337,1002,7728,5152,"DSCF0002.JPG","20261120T100002"]]}"""
        val legacyDecoded = CameraListing.decodeSlotted(legacyJson, "AA:BB")
        assertEquals(0, legacyDecoded[CameraListing.SlotHandle(0, 2)]?.slot)
    }

    // endregion

    // region Raw and JPEG of one shot

    private fun photo(name: String, taken: Long, handle: Int? = 1, key: String = "AA|$taken|$name") =
        CameraPhotos.Photo(key, handle, name, taken, null)

    private val shot = 1_765_655_400_000L
    private val raf = photo("DSCF0001.RAF", shot)

    @Test
    fun theJpegOfTheSameShotIsTheRawsSibling() {
        val jpeg = photo("DSCF0001.JPG", shot + 1_000)
        assertEquals(jpeg, CameraListing.siblingJpeg(raf, listOf(raf, jpeg, photo("DSCF0002.JPG", shot + 2_000))))
        val earlier = photo("DSCF0001.JPG", shot - 5_000)
        assertEquals(earlier, CameraListing.siblingJpeg(raf, listOf(earlier)))
    }

    @Test
    fun rawOnlyHasNoSibling() {
        assertNull(CameraListing.siblingJpeg(raf, listOf(raf, photo("DSCF0002.RAF", shot + 1_000))))
        assertNull(CameraListing.siblingJpeg(raf, emptyList()))
    }

    @Test
    fun anotherStemOrAnotherMomentIsNoSibling() {
        assertNull(CameraListing.siblingJpeg(raf, listOf(photo("DSCF0002.JPG", shot))))
        // The camera's numbers come round again: the same name, another day.
        assertNull(CameraListing.siblingJpeg(raf, listOf(photo("DSCF0001.JPG", shot + 5_001))))
        assertNull(CameraListing.siblingJpeg(raf, listOf(photo("DSCF0001.JPG", shot - 86_400_000))))
        assertNull(CameraListing.siblingJpeg(raf, listOf(photo("DSCF0001.JPG", 0))))
        assertNull(CameraListing.siblingJpeg(raf.copy(taken = 0), listOf(photo("DSCF0001.JPG", 0))))
    }

    @Test
    fun filmsEditsAndJpegsHaveNoSiblings() {
        assertNull(CameraListing.siblingJpeg(raf, listOf(photo("DSCF0001.MOV", shot))))
        assertNull(CameraListing.siblingJpeg(raf, listOf(photo("DSCF0001_edited.jpg", shot + 1, key = "edit|content://1"))))
        val jpeg = photo("DSCF0001.JPG", shot)
        assertNull(CameraListing.siblingJpeg(jpeg, listOf(raf, jpeg)))
    }

    @Test
    fun theNearestSiblingWinsThenOneOnTheCamera() {
        val near = photo("DSCF0001.JPG", shot, handle = null, key = "phone")
        val far = photo("DSCF0001.JPG", shot + 3_000, key = "far")
        assertEquals(near, CameraListing.siblingJpeg(raf, listOf(far, near)))
        val onCamera = photo("DSCF0001.JPG", shot, handle = 9, key = "camera")
        assertEquals(onCamera, CameraListing.siblingJpeg(raf, listOf(near, onCamera)))
        // A copy of another name, as DSCF0001(1).JPG, is the same shot too.
        val renamed = near.copy(filename = "DSCF0001(1).jpg")
        assertEquals(renamed, CameraListing.siblingJpeg(raf, listOf(renamed)))
    }

    @Test
    fun siblingsAreFoundForAWholeList() {
        val jpeg1 = photo("DSCF0001.JPG", shot)
        val raf2 = photo("DSCF0002.RAF", shot + 10_000)
        val jpeg2 = photo("DSCF0002.JPG", shot + 10_000)
        val raf3 = photo("DSCF0003.RAF", shot + 20_000)
        val film = photo("DSCF0004.MOV", shot + 30_000)
        val all = listOf(film, raf3, jpeg2, raf2, jpeg1, raf)
        assertEquals(mapOf(raf.key to jpeg1, raf2.key to jpeg2), CameraListing.siblings(all))
        assertEquals(emptyMap<String, CameraPhotos.Photo>(), CameraListing.siblings(listOf(raf, raf2)))
    }

    // endregion

    // region Asking about each picture

    private class Clock {
        var ms = 0L
    }

    /** A reader whose quick and slow reads take [quickMs] and [slowMs] on [clock], counting each. */
    private class Camera(val clock: Clock, val quickMs: (Int) -> Long = { 10 }, val slowMs: Long = 600, val quick: (Int) -> ObjectInfo? = ::listed) {
        var quickCalls = 0
        var slowCalls = 0

        fun quickRead(handle: Int): ObjectInfo? {
            quickCalls++
            clock.ms += quickMs(quickCalls)
            return quick(handle)
        }

        fun slowRead(handle: Int): ObjectInfo {
            slowCalls++
            clock.ms += slowMs
            return listed(handle).copy(width = 7728, height = 5152)
        }
    }

    private fun reader(enabled: Boolean, clock: Clock, notes: MutableList<String>) =
        CameraListing.Reader(enabled, now = { clock.ms }, off = { notes += it })

    @Test
    fun theQuickWayIsCheckedOnceThenUsed() {
        val clock = Clock()
        val notes = mutableListOf<String>()
        val camera = Camera(clock)
        val reader = reader(true, clock, notes)
        val first = reader.read(1, camera::quickRead, camera::slowRead)
        // The first is read both ways, and the full answer kept.
        assertEquals(7728, first.width)
        (2..20).forEach { assertEquals(0, reader.read(it, camera::quickRead, camera::slowRead).width) }
        assertTrue(reader.fast)
        assertEquals(20, camera.quickCalls)
        assertEquals(1, camera.slowCalls)
        assertEquals(emptyList<String>(), notes)
        assertEquals("20 by 0x9803 at 10 ms, 1 by GetObjectInfo at 600 ms", reader.summary())
    }

    @Test
    fun aCameraWithoutTheQuickWayFallsBackForGood() {
        val clock = Clock()
        val notes = mutableListOf<String>()
        val camera = Camera(clock, quick = { null })
        val reader = reader(true, clock, notes)
        (1..5).forEach { assertEquals(7728, reader.read(it, camera::quickRead, camera::slowRead).width) }
        assertFalse(reader.fast)
        assertEquals(1, camera.quickCalls)
        assertEquals(5, camera.slowCalls)
        assertEquals(1, notes.size)
        assertTrue(notes[0].contains("placeholder date"))
    }

    @Test
    fun aQuickAnswerDisagreeingWithTheFullOneIsGivenUp() {
        val clock = Clock()
        val notes = mutableListOf<String>()
        val camera = Camera(clock, quick = { listed(it).copy(captureDate = "20261120T100000.5") })
        val reader = reader(true, clock, notes)
        (1..3).forEach { assertEquals(7728, reader.read(it, camera::quickRead, camera::slowRead).width) }
        assertFalse(reader.fast)
        assertEquals(1, camera.quickCalls)
        assertEquals(1, notes.size)
    }

    @Test
    fun aQuickWayNoQuickerIsGivenUpAfterAFewReads() {
        val clock = Clock()
        val notes = mutableListOf<String>()
        // A slow first read, waking the camera, does not count; 750 ms each after it does.
        val camera = Camera(clock, quickMs = { if (it == 1) 2_000 else 750 })
        val reader = reader(true, clock, notes)
        (1..10).forEach { reader.read(it, camera::quickRead, camera::slowRead) }
        assertFalse(reader.fast)
        assertEquals(1 + CameraListing.Reader.GUARD_READS, camera.quickCalls)
        assertEquals(1, notes.size)
        assertTrue(notes[0].contains("750 ms"))
    }

    @Test
    fun aSlowFirstQuickReadAloneKeepsTheQuickWay() {
        val clock = Clock()
        val camera = Camera(clock, quickMs = { if (it == 1) 2_000 else 12 })
        val reader = reader(true, clock, mutableListOf())
        (1..10).forEach { reader.read(it, camera::quickRead, camera::slowRead) }
        assertTrue(reader.fast)
        assertEquals(1, camera.slowCalls)
    }

    @Test
    fun turnedOffOnlyTheFullWayIsAsked() {
        val clock = Clock()
        val camera = Camera(clock)
        val reader = reader(false, clock, mutableListOf())
        (1..3).forEach { reader.read(it, camera::quickRead, camera::slowRead) }
        assertEquals(0, camera.quickCalls)
        assertEquals(3, camera.slowCalls)
        assertEquals("3 by GetObjectInfo at 600 ms", reader.summary())
    }

    @Test
    fun aDroppedLinkGoesThroughButNonsenseFallsBack() {
        val clock = Clock()
        val dropped = Camera(clock, quick = { throw java.net.SocketException("reset") })
        val error = runCatching { reader(true, clock, mutableListOf()).read(1, dropped::quickRead, dropped::slowRead) }.exceptionOrNull()
        assertTrue(error is java.net.SocketException)
        assertEquals(0, dropped.slowCalls)
        val garbled = Camera(clock, quick = { throw java.nio.BufferUnderflowException() })
        val reader = reader(true, clock, mutableListOf())
        assertEquals(7728, reader.read(1, garbled::quickRead, garbled::slowRead).width)
        assertFalse(reader.fast)
    }

    // endregion
}

/** What a quick read tells of [handle]: no width or height. */
private fun listed(handle: Int) =
    ObjectInfo(handle, FujiPtp.FORMAT_JPEG, 1_000L, 0, 0, "DSCF%04d.JPG".format(handle), "20261120T1000%02d".format(handle % 60))
