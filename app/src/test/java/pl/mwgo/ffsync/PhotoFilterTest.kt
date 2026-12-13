package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoFilterTest {

    private fun photo(name: String, key: String = name, uri: android.net.Uri? = null) = CameraPhotos.Photo(key, 1, name, 1L, uri)

    /** A stand-in for a copy on the phone: the filter only asks whether there is one. */
    private val onPhone = android.net.TestUri.create()

    private val jpeg = photo("DSCF0001.JPG")
    private val raf = photo("DSCF0001.RAF")
    private val film = photo("DSCF0002.MOV")
    private val edit = photo("DSCF0001_edited.jpg", key = "edit|content://1")
    private val all = listOf(film, raf, jpeg, edit)

    @Test
    fun `each filter keeps its own kind`() {
        assertEquals(all, all.filter(PhotoFilter.ALL::matches))
        assertEquals(listOf(jpeg, edit), all.filter(PhotoFilter.JPEG::matches))
        assertEquals(listOf(raf), all.filter(PhotoFilter.RAW::matches))
        assertEquals(listOf(film), all.filter(PhotoFilter.VIDEO::matches))
    }

    @Test
    fun `only the kinds there are offered, after all`() {
        assertEquals(listOf(PhotoFilter.ALL, PhotoFilter.JPEG, PhotoFilter.RAW, PhotoFilter.VIDEO), PhotoFilter.offered(all))
        assertEquals(listOf(PhotoFilter.ALL, PhotoFilter.JPEG, PhotoFilter.RAW), PhotoFilter.offered(listOf(raf, jpeg)))
        assertEquals(listOf(PhotoFilter.ALL, PhotoFilter.RAW, PhotoFilter.VIDEO), PhotoFilter.offered(listOf(raf, film)))
    }

    @Test
    fun `one kind alone needs no filter`() {
        assertEquals(emptyList<PhotoFilter>(), PhotoFilter.offered(listOf(jpeg, edit)))
        assertEquals(emptyList<PhotoFilter>(), PhotoFilter.offered(listOf(raf)))
        assertEquals(emptyList<PhotoFilter>(), PhotoFilter.offered(emptyList()))
    }

    private val importedJpeg = photo("DSCF0003.JPG", uri = onPhone)
    private val importedRaf = photo("DSCF0003.RAF", uri = onPhone)

    @Test
    fun `unimported keeps only what is still on the camera`() {
        val mixed = listOf(jpeg, importedJpeg, raf, importedRaf)
        assertEquals(listOf(jpeg, raf), mixed.filter(PhotoFilter.UNIMPORTED::matches))
        assertEquals(listOf(jpeg, importedJpeg), mixed.filter(PhotoFilter.JPEG::matches))
    }

    @Test
    fun `unimported is offered right after all when some are on the phone already`() {
        assertEquals(listOf(PhotoFilter.ALL, PhotoFilter.UNIMPORTED), PhotoFilter.offered(listOf(jpeg, importedJpeg)))
        assertEquals(
            listOf(PhotoFilter.ALL, PhotoFilter.UNIMPORTED, PhotoFilter.JPEG, PhotoFilter.RAW),
            PhotoFilter.offered(listOf(jpeg, importedJpeg, raf)),
        )
        assertEquals(
            listOf(PhotoFilter.ALL, PhotoFilter.UNIMPORTED, PhotoFilter.JPEG, PhotoFilter.RAW, PhotoFilter.VIDEO),
            PhotoFilter.offered(listOf(film, importedRaf, jpeg)),
        )
    }

    @Test
    fun `unimported is not offered when it would show all or nothing`() {
        // All still on the camera: the filter would show the same.
        assertEquals(listOf(PhotoFilter.ALL, PhotoFilter.JPEG, PhotoFilter.RAW), PhotoFilter.offered(listOf(jpeg, raf)))
        // All on the phone: the filter would show nothing.
        assertEquals(listOf(PhotoFilter.ALL, PhotoFilter.JPEG, PhotoFilter.RAW), PhotoFilter.offered(listOf(importedJpeg, importedRaf)))
        assertEquals(emptyList<PhotoFilter>(), PhotoFilter.offered(listOf(importedJpeg)))
    }
}
