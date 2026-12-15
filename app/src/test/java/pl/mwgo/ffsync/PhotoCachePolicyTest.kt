package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoCachePolicyTest {

    @Test
    fun `selectForLruEviction returns empty when total is within cap`() {
        val entries = listOf(
            PhotoCachePolicy.Entry("a.jpg", 100L, 1_000L),
            PhotoCachePolicy.Entry("b.jpg", 156L, 2_000L),
        )
        assertEquals(
            emptyList<String>(),
            PhotoCachePolicy.selectForLruEviction(entries, maxBytes = 256L, targetBytes = 216L),
        )
    }

    @Test
    fun `selectForLruEviction evicts oldest entries down to hysteresis target`() {
        val entries = listOf(
            PhotoCachePolicy.Entry("newest.jpg", 100L, 4_000L),
            PhotoCachePolicy.Entry("oldest.jpg", 80L, 1_000L),
            PhotoCachePolicy.Entry("mid-old.jpg", 70L, 2_000L),
            PhotoCachePolicy.Entry("mid-new.jpg", 60L, 3_000L),
        )
        // Total = 310 > 256. Evict oldest (80 -> 230), then mid-old (70 -> 160 <= 216). Stop.
        assertEquals(
            listOf("oldest.jpg", "mid-old.jpg"),
            PhotoCachePolicy.selectForLruEviction(entries, maxBytes = 256L, targetBytes = 216L),
        )
    }

    @Test
    fun `selectForLruEviction breaks timestamp ties deterministically by id`() {
        val entries = listOf(
            PhotoCachePolicy.Entry("b.jpg", 150L, 1_000L),
            PhotoCachePolicy.Entry("a.jpg", 150L, 1_000L),
        )
        assertEquals(
            listOf("a.jpg"),
            PhotoCachePolicy.selectForLruEviction(entries, maxBytes = 256L, targetBytes = 200L),
        )
    }

    @Test
    fun `selectOrphans removes stale jpgs while preserving valid jpgs and in-flight tmp files`() {
        val onDisk = listOf("100.jpg", "200.jpg", "300.JPG", "400.jpg.tmp", "readme.txt")
        val valid = setOf("200.jpg")
        assertEquals(
            listOf("100.jpg", "300.JPG"),
            PhotoCachePolicy.selectOrphans(onDisk, valid),
        )
    }

    @Test
    fun `shouldTouch throttles mtime updates within interval`() {
        val t0 = 1_000_000L
        assertFalse(PhotoCachePolicy.shouldTouch(t0, t0 + PhotoCachePolicy.TOUCH_INTERVAL_MS - 1))
        assertTrue(PhotoCachePolicy.shouldTouch(t0, t0 + PhotoCachePolicy.TOUCH_INTERVAL_MS))
        assertTrue(PhotoCachePolicy.shouldTouch(t0, t0 + PhotoCachePolicy.TOUCH_INTERVAL_MS + 5_000L))
    }

    @Test
    fun `listingFileName isolates per-camera offline listings and falls back when blank`() {
        assertEquals("camera-listing.json", PhotoCachePolicy.listingFileName(""))
        assertEquals("camera-listing.json", PhotoCachePolicy.listingFileName("   "))
        assertEquals(
            "camera-listing-AABBCCDDEEFF.json",
            PhotoCachePolicy.listingFileName("aa:bb:cc:dd:ee:ff"),
        )
        assertEquals(
            "camera-listing-112233445566.json",
            PhotoCachePolicy.listingFileName("11-22-33-44-55-66"),
        )
    }

    @Test
    fun `keyBelongsToCamera scopes imported history to active camera while keeping local edits`() {
        val gfx = "AA:BB:CC:DD:EE:01"
        val x100 = "AA:BB:CC:DD:EE:02"
        assertTrue(PhotoCachePolicy.keyBelongsToCamera("AA:BB:CC:DD:EE:01|DSCF0001.JPG|1234", gfx))
        assertTrue(PhotoCachePolicy.keyBelongsToCamera("aa:bb:cc:dd:ee:01|DSCF0001.JPG|1234", gfx))
        assertFalse(PhotoCachePolicy.keyBelongsToCamera("AA:BB:CC:DD:EE:02|DSCF0001.JPG|1234", gfx))
        assertTrue(PhotoCachePolicy.keyBelongsToCamera("edit|998877", gfx))
        assertTrue(PhotoCachePolicy.keyBelongsToCamera("edit|998877", x100))
        assertTrue(PhotoCachePolicy.keyBelongsToCamera("AA:BB:CC:DD:EE:02|DSCF0001.JPG|1234", ""))
    }

    @Test
    fun `reconcileMissingLocal marks skipped when still on card and removes history when gone`() {
        assertEquals(
            PhotoCachePolicy.MissingLocalAction.MARK_SKIPPED,
            PhotoCachePolicy.reconcileMissingLocal(stillOnCard = true),
        )
        assertEquals(
            PhotoCachePolicy.MissingLocalAction.REMOVE_HISTORY,
            PhotoCachePolicy.reconcileMissingLocal(stillOnCard = false),
        )
    }

    @Test
    fun `mediaStoreIdFromUri and collectionUriFromItem parse standard MediaStore URIs safely`() {
        val imageUri = "content://media/external/images/media/1048576"
        assertEquals(1048576L, PhotoCachePolicy.mediaStoreIdFromUri(imageUri))
        assertEquals("content://media/external/images/media", PhotoCachePolicy.collectionUriFromItem(imageUri))

        val videoUri = "content://media/external/video/media/42"
        assertEquals(42L, PhotoCachePolicy.mediaStoreIdFromUri(videoUri))
        assertEquals("content://media/external/video/media", PhotoCachePolicy.collectionUriFromItem(videoUri))

        assertNull(PhotoCachePolicy.mediaStoreIdFromUri("content://media/external/images/media/"))
        assertNull(PhotoCachePolicy.mediaStoreIdFromUri("content://media/external/images/media/abc"))
        assertNull(PhotoCachePolicy.collectionUriFromItem("content://media/external/images/media/abc"))
        assertNull(PhotoCachePolicy.collectionUriFromItem("not-a-uri"))
    }
}
