package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FujifilmExifTest {

    /** A Fujifilm MakerNote: its magic, the offset 12 of its IFD, then the entries as SHORTs. */
    private fun makerNote(tags: Map<Int, Int>): ByteArray {
        val buffer = ByteBuffer.allocate(12 + 2 + tags.size * 12 + 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("FUJIFILM".toByteArray(Charsets.US_ASCII))
        buffer.putInt(12)
        buffer.putShort(tags.size.toShort())
        tags.toSortedMap().forEach { (tag, value) ->
            buffer.putShort(tag.toShort())
            buffer.putShort(3)
            buffer.putInt(1)
            buffer.putShort(value.toShort())
            buffer.putShort(0)
        }
        buffer.putInt(0)
        return buffer.array()
    }

    /** TIFF, big-endian as the camera writes it: IFD0 with the EXIF IFD, holding the MakerNote. */
    private fun tiff(note: ByteArray, order: ByteOrder = ByteOrder.BIG_ENDIAN): ByteArray {
        val ifd0 = 8
        val exifIfd = ifd0 + 2 + 12 + 4
        val noteAt = exifIfd + 2 + 12 + 4
        val buffer = ByteBuffer.allocate(noteAt + note.size).order(order)
        buffer.put(if (order == ByteOrder.LITTLE_ENDIAN) "II".toByteArray() else "MM".toByteArray())
        buffer.putShort(42)
        buffer.putInt(ifd0)
        buffer.putShort(1)
        buffer.putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(exifIfd)
        buffer.putInt(0)
        buffer.putShort(1)
        buffer.putShort(0x927C.toShort()).putShort(7).putInt(note.size).putInt(noteAt)
        buffer.putInt(0)
        buffer.put(note)
        return buffer.array()
    }

    /** A JPEG with an APP0 before its EXIF, and a scan after it that the reader must never reach. */
    private fun jpeg(tiff: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        val app0 = "JFIF\u0000\u0001\u0001".toByteArray(Charsets.ISO_8859_1)
        out.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, (app0.size + 2).toByte()))
        out.write(app0)
        val payload = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff
        val length = payload.size + 2
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
        out.write(payload)
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2))
        out.write(ByteArray(64) { 0x55 })
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    /** A RAF's 92-byte header pointing at [jpeg] after some padding. */
    private fun raf(jpeg: ByteArray): ByteArray {
        val offset = 160
        val buffer = ByteBuffer.allocate(offset + jpeg.size).order(ByteOrder.BIG_ENDIAN)
        buffer.put("FUJIFILMCCD-RAW 0201FF383501".toByteArray(Charsets.US_ASCII))
        buffer.position(84)
        buffer.putInt(offset)
        buffer.putInt(jpeg.size)
        buffer.position(offset)
        buffer.put(jpeg)
        return buffer.array()
    }

    private fun read(bytes: ByteArray) = FujifilmExif.read(bytes.inputStream())

    @Test
    fun `classic negative from a JPEG`() {
        val info = read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x800, FujifilmExif.TAG_SATURATION to 0)))))
        assertEquals("Classic Negative", info?.filmSimulation)
        assertNull(info?.dynamicRange)
    }

    @Test
    fun `reala ace from a little-endian TIFF`() {
        val info = read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0xB00)), ByteOrder.LITTLE_ENDIAN)))
        assertEquals("Reala Ace", info?.filmSimulation)
    }

    @Test
    fun `acros has no film mode, only its saturation`() {
        assertEquals("ACROS", read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_SATURATION to 0x500)))))?.filmSimulation)
        assertEquals("Monochrome + R Filter", read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_SATURATION to 0x301)))))?.filmSimulation)
        assertEquals("Sepia", read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_SATURATION to 0x310)))))?.filmSimulation)
    }

    @Test
    fun `an ordinary saturation leaves the film mode`() {
        val info = read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x000, FujifilmExif.TAG_SATURATION to 0x100)))))
        assertEquals("Provia / Standard", info?.filmSimulation)
    }

    @Test
    fun `the development dynamic range`() {
        val info = read(
            jpeg(
                tiff(
                    makerNote(
                        mapOf(
                            FujifilmExif.TAG_FILM_MODE to 0x600,
                            FujifilmExif.TAG_DYNAMIC_RANGE to 1,
                            FujifilmExif.TAG_DYNAMIC_RANGE_SETTING to 0,
                            FujifilmExif.TAG_DEVELOPMENT_DR to 400,
                        ),
                    ),
                ),
            ),
        )
        assertEquals("Classic Chrome", info?.filmSimulation)
        assertEquals("DR400", info?.dynamicRange)
    }

    @Test
    fun `the JPEG inside a RAF`() {
        val info = read(raf(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x800, FujifilmExif.TAG_DEVELOPMENT_DR to 200))))))
        assertEquals("Classic Negative", info?.filmSimulation)
        assertEquals("DR200", info?.dynamicRange)
    }

    @Test
    fun `an unknown film mode is none`() {
        assertNull(read(jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x7777))))))
    }

    @Test
    fun `another maker's note is none`() {
        val note = makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x800))
        "OLYMPUS\u0000".toByteArray(Charsets.ISO_8859_1).copyInto(note)
        assertNull(read(jpeg(tiff(note))))
    }

    @Test
    fun `malformed and cut short inputs are none, never a crash`() {
        val whole = jpeg(tiff(makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x800))))
        for (length in 0 until whole.size step 7) {
            val info = read(whole.copyOf(length))
            if (info != null) assertEquals("Classic Negative", info.filmSimulation)
        }
        assertNull(read(ByteArray(0)))
        assertNull(read(byteArrayOf(0x12, 0x34, 0x56)))
        assertNull(read(ByteArray(200) { 0xFF.toByte() }))
        // A RAF whose JPEG lies past its end.
        val raf = raf(whole)
        assertNull(read(raf.copyOf(120)))
        // A MakerNote IFD claiming more entries than there are bytes.
        val note = makerNote(mapOf(FujifilmExif.TAG_FILM_MODE to 0x800))
        note[12] = 0xFF.toByte()
        note[13] = 0x7F
        assertEquals("Classic Negative", FujifilmExif.fromMakerNote(note)?.filmSimulation)
        assertNull(FujifilmExif.fromMakerNote(note.copyOf(14)))
        assertNull(FujifilmExif.fromTiff(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0x7F, 0, 0, 0)))
    }

    @Test
    fun `a JPEG without EXIF is none`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 3)
        assertNull(read(bytes))
    }
}
