package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryFilterTest {

    private val onPhone = android.net.TestUri.create()

    private fun photo(
        name: String,
        key: String = name,
        uri: android.net.Uri? = null,
        slot: Int = 0,
    ) = CameraPhotos.Photo(key = key, handle = 1, filename = name, taken = 1L, uri = uri, size = 10_000_000L, slot = slot)

    @Test
    fun `offeredSlots returns empty for single-slot or local-only photos`() {
        val localOnly = listOf(photo("DSCF0001.JPG", uri = onPhone, slot = 0))
        val slot1Only = listOf(
            photo("DSCF0001.JPG", slot = 1),
            photo("DSCF0002.JPG", uri = onPhone, slot = 0),
        )
        assertEquals(emptyList<Int>(), GalleryFilter.offeredSlots(localOnly))
        assertEquals(emptyList<Int>(), GalleryFilter.offeredSlots(slot1Only))
    }

    @Test
    fun `offeredSlots returns sorted slots when photos span slot 1 and slot 2`() {
        val mixed = listOf(
            photo("DSCF0001.JPG", slot = 2),
            photo("DSCF0002.RAF", slot = 1),
            photo("DSCF0003.JPG", uri = onPhone, slot = 0),
            photo("DSCF0004.MOV", slot = 2),
        )
        assertEquals(listOf(1, 2), GalleryFilter.offeredSlots(mixed))
    }

    @Test
    fun `offeredFilms counts and sorts by frequency descending then alphabetically`() {
        val p1 = photo("DSCF0001.JPG", key = "k1", uri = onPhone)
        val p2 = photo("DSCF0002.JPG", key = "k2", uri = onPhone)
        val p3 = photo("DSCF0003.JPG", key = "k3", uri = onPhone)
        val p4 = photo("DSCF0004.JPG", key = "k4", uri = onPhone)
        val p5 = photo("DSCF0005.MOV", key = "k5", uri = onPhone)
        val films = mapOf(
            "k1" to "Classic Chrome",
            "k2" to "Reala Ace",
            "k3" to "Classic Chrome",
            "k4" to "ACROS",
            "k5" to "   ",
        )
        assertEquals(
            listOf(
                GalleryFilter.FilmOption("Classic Chrome", 2),
                GalleryFilter.FilmOption("ACROS", 1),
                GalleryFilter.FilmOption("Reala Ace", 1),
            ),
            GalleryFilter.offeredFilms(listOf(p1, p2, p3, p4, p5), films),
        )
    }

    @Test
    fun `composable kind, slot, and film filters intersect cleanly`() {
        val p1 = photo("DSCF0001.JPG", key = "k1", uri = null, slot = 1)
        val p2 = photo("DSCF0002.RAF", key = "k2", uri = null, slot = 2)
        val p3 = photo("DSCF0003.JPG", key = "k3", uri = onPhone, slot = 2)
        val p4 = photo("DSCF0004.JPG", key = "k4", uri = null, slot = 2)
        val all = listOf(p1, p2, p3, p4)
        val films = mapOf(
            "k1" to "Classic Chrome",
            "k2" to "Classic Chrome",
            "k3" to "Classic Chrome",
            "k4" to "Reala Ace",
        )

        assertEquals(
            listOf(p2, p3, p4),
            GalleryFilter.apply(GalleryFilter.State(slot = 2), all, films),
        )
        assertEquals(
            listOf(p1, p2, p3),
            GalleryFilter.apply(GalleryFilter.State(film = "Classic Chrome"), all, films),
        )
        assertEquals(
            listOf(p3),
            GalleryFilter.apply(GalleryFilter.State(kind = PhotoFilter.JPEG, slot = 2, film = "Classic Chrome"), all, films),
        )
        assertEquals(
            listOf(p2),
            GalleryFilter.apply(GalleryFilter.State(kind = PhotoFilter.UNIMPORTED, slot = 2, film = "Classic Chrome"), all, films),
        )
        assertFalse(GalleryFilter.State().isActive)
        assertTrue(GalleryFilter.State(slot = 1).isActive)
        assertTrue(GalleryFilter.State(film = "ACROS").isActive)
    }

    @Test
    fun `sanitize drops unavailable dimensions while preserving valid ones`() {
        val p1 = photo("DSCF0001.JPG", key = "k1", uri = onPhone, slot = 1)
        val p2 = photo("DSCF0002.JPG", key = "k2", uri = onPhone, slot = 1)
        val films = mapOf("k1" to "Classic Negative", "k2" to "Classic Negative")
        val stale = GalleryFilter.State(kind = PhotoFilter.RAW, slot = 2, film = "Velvia / Vivid")
        assertEquals(
            GalleryFilter.State(kind = PhotoFilter.ALL, slot = null, film = null),
            GalleryFilter.sanitize(stale, listOf(p1, p2), films),
        )

        val validFilm = GalleryFilter.State(kind = PhotoFilter.RAW, slot = 1, film = "Classic Negative")
        assertEquals(
            GalleryFilter.State(kind = PhotoFilter.ALL, slot = null, film = "Classic Negative"),
            GalleryFilter.sanitize(validFilm, listOf(p1, p2), films),
        )
    }

    @Test
    fun `shortFilmName trims slash suffixes while keeping distinct simulation names`() {
        assertEquals("Provia", GalleryFilter.shortFilmName("Provia / Standard"))
        assertEquals("Velvia", GalleryFilter.shortFilmName("Velvia / Vivid"))
        assertEquals("Eterna", GalleryFilter.shortFilmName("Eterna / Cinema"))
        assertEquals("Classic Chrome", GalleryFilter.shortFilmName("Classic Chrome"))
        assertEquals("Classic Negative", GalleryFilter.shortFilmName("Classic Negative"))
        assertEquals("Reala Ace", GalleryFilter.shortFilmName("Reala Ace"))
        assertEquals("ACROS", GalleryFilter.shortFilmName("ACROS"))
    }
}
