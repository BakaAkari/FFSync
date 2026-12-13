package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoFilterTest {

    private fun photo(name: String, key: String = name) = CameraPhotos.Photo(key, 1, name, 1L, null)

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
}
