package pl.mwgo.ffsync

import java.io.InputStream

/**
 * The film simulation and dynamic range a Fujifilm camera notes in its
 * MakerNote, read from the start of a JPEG or a RAF: only the EXIF segment,
 * a few tens of kilobytes, never the picture after it.
 */
object FujifilmExif {

    data class Info(val filmSimulation: String?, val dynamicRange: String?)

    /** Null when [input] is no JPEG or RAF, or carries no Fujifilm MakerNote. */
    fun read(input: InputStream): Info? = runCatching { readOrNull(input) }.getOrNull()

    private fun readOrNull(input: InputStream): Info? {
        val head = readFully(input, 2) ?: return null
        if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return fromJpeg(input)
        // A RAF: its header says where the JPEG inside it starts.
        val rest = readFully(input, RAF_HEADER - 2) ?: return null
        val header = head + rest
        if (!header.copyOfRange(0, RAF_MAGIC.size).contentEquals(RAF_MAGIC)) return null
        val offset = bigEndian32(header, RAF_JPEG_OFFSET)
        if (offset < RAF_HEADER) return null
        if (!skipFully(input, offset - RAF_HEADER)) return null
        val soi = readFully(input, 2) ?: return null
        if (soi[0] != 0xFF.toByte() || soi[1] != 0xD8.toByte()) return null
        return fromJpeg(input)
    }

    /** Segment by segment after the start marker, to the EXIF one; never past the start of the scan. */
    private fun fromJpeg(input: InputStream): Info? {
        while (true) {
            var marker = input.read()
            if (marker != 0xFF) return null
            // Fill bytes before a marker.
            while (marker == 0xFF) marker = input.read()
            if (marker < 0 || marker == SOS || marker == EOI) return null
            // Markers with no length.
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            val lengthBytes = readFully(input, 2) ?: return null
            val length = ((lengthBytes[0].toInt() and 0xFF) shl 8) or (lengthBytes[1].toInt() and 0xFF)
            if (length < 2) return null
            if (marker == APP1) {
                val payload = readFully(input, length - 2) ?: return null
                if (payload.size > EXIF_HEADER.size && payload.copyOfRange(0, EXIF_HEADER.size).contentEquals(EXIF_HEADER)) {
                    return fromTiff(payload.copyOfRange(EXIF_HEADER.size, payload.size))
                }
            } else if (!skipFully(input, (length - 2).toLong())) {
                return null
            }
        }
    }

    /** IFD0, to the EXIF IFD, to its MakerNote. */
    internal fun fromTiff(tiff: ByteArray): Info? {
        if (tiff.size < 8) return null
        val little = when {
            tiff[0] == 'I'.code.toByte() && tiff[1] == 'I'.code.toByte() -> true
            tiff[0] == 'M'.code.toByte() && tiff[1] == 'M'.code.toByte() -> false
            else -> return null
        }
        val reader = Reader(tiff, little)
        if (reader.u16(2) != 42) return null
        val ifd0 = reader.u32(4) ?: return null
        val exifIfd = reader.entry(ifd0.toInt(), TAG_EXIF_IFD)?.let { reader.u32(it + 8) } ?: return null
        val note = reader.entry(exifIfd.toInt(), TAG_MAKER_NOTE) ?: return null
        val count = reader.u32(note + 4) ?: return null
        val at = reader.u32(note + 8) ?: return null
        if (count < MAKER_MAGIC.size + 4 || at + count > tiff.size) return null
        return fromMakerNote(tiff.copyOfRange(at.toInt(), (at + count).toInt()))
    }

    /** "FUJIFILM", then where its IFD starts, little-endian and counted from the MakerNote's own start. */
    internal fun fromMakerNote(note: ByteArray): Info? {
        if (note.size < MAKER_MAGIC.size + 4 || !note.copyOfRange(0, MAKER_MAGIC.size).contentEquals(MAKER_MAGIC)) return null
        val reader = Reader(note, little = true)
        val ifd = reader.u32(MAKER_MAGIC.size)?.toInt() ?: return null
        val count = reader.u16(ifd) ?: return null
        val values = HashMap<Int, Int>()
        for (i in 0 until count) {
            val entry = ifd + 2 + i * 12
            val tag = reader.u16(entry) ?: break
            if (tag !in WANTED) continue
            val type = reader.u16(entry + 2) ?: break
            values[tag] = when (type) {
                TYPE_SHORT -> reader.u16(entry + 8) ?: continue
                TYPE_LONG -> reader.u32(entry + 8)?.toInt() ?: continue
                else -> continue
            }
        }
        val film = values[TAG_SATURATION]?.let(MONOCHROME::get) ?: values[TAG_FILM_MODE]?.let(FILM_MODES::get)
        val range = values[TAG_DEVELOPMENT_DR]?.takeIf { it in 100..1600 }?.let { "DR$it" }
        if (film == null && range == null) return null
        return Info(film, range)
    }

    private class Reader(val data: ByteArray, val little: Boolean) {
        fun u16(at: Int): Int? {
            val i = at
            if (at < 0 || i + 2 > data.size) return null
            val a = data[i].toInt() and 0xFF
            val b = data[i + 1].toInt() and 0xFF
            return if (little) a or (b shl 8) else (a shl 8) or b
        }

        fun u32(at: Int): Long? {
            val i = at
            if (at < 0 || i + 4 > data.size) return null
            var value = 0L
            for (k in 0 until 4) {
                val byte = (data[i + if (little) 3 - k else k].toLong() and 0xFF)
                value = (value shl 8) or byte
            }
            return value
        }

        /** Where in [data] the IFD at [ifd] has its entry for [tag]. */
        fun entry(ifd: Int, tag: Int): Int? {
            val count = u16(ifd) ?: return null
            for (i in 0 until count) {
                val at = ifd + 2 + i * 12
                if (at + 12 > data.size) return null
                if (u16(at) == tag) return at
            }
            return null
        }
    }

    private fun readFully(input: InputStream, n: Int): ByteArray? {
        if (n < 0) return null
        val bytes = ByteArray(n)
        var read = 0
        while (read < n) {
            val got = input.read(bytes, read, n - read)
            if (got < 0) return null
            read += got
        }
        return bytes
    }

    private fun skipFully(input: InputStream, n: Long): Boolean {
        var left = n
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                // skip() may stop short without the end being reached; a read tells.
                if (input.read() < 0) return false
                left--
            }
        }
        return true
    }

    private fun bigEndian32(data: ByteArray, at: Int): Long =
        (0 until 4).fold(0L) { value, k -> (value shl 8) or (data[at + k].toLong() and 0xFF) }

    private const val SOS = 0xDA
    private const val EOI = 0xD9
    private const val APP1 = 0xE1
    private val EXIF_HEADER = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)
    private val MAKER_MAGIC = "FUJIFILM".toByteArray(Charsets.US_ASCII)
    private val RAF_MAGIC = "FUJIFILMCCD-RAW ".toByteArray(Charsets.US_ASCII)
    /** The RAF header up to and with the JPEG's offset and length. */
    private const val RAF_HEADER = 92
    private const val RAF_JPEG_OFFSET = 84
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_MAKER_NOTE = 0x927C
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    internal const val TAG_SATURATION = 0x1003
    internal const val TAG_DYNAMIC_RANGE = 0x1400
    internal const val TAG_FILM_MODE = 0x1401
    internal const val TAG_DYNAMIC_RANGE_SETTING = 0x1402
    internal const val TAG_DEVELOPMENT_DR = 0x1403
    private val WANTED = setOf(TAG_SATURATION, TAG_DYNAMIC_RANGE, TAG_FILM_MODE, TAG_DYNAMIC_RANGE_SETTING, TAG_DEVELOPMENT_DR)

    private val FILM_MODES = mapOf(
        0x000 to "Provia / Standard",
        0x100 to "Studio Portrait",
        0x110 to "Studio Portrait Enhanced Saturation",
        0x120 to "Astia / Soft",
        0x130 to "Studio Portrait Increased Sharpness",
        0x200 to "Velvia / Vivid",
        0x300 to "Studio Portrait Ex",
        0x400 to "Velvia",
        0x500 to "PRO Neg. Std",
        0x501 to "PRO Neg. Hi",
        0x600 to "Classic Chrome",
        0x700 to "Eterna / Cinema",
        0x800 to "Classic Negative",
        0x900 to "Eterna Bleach Bypass",
        0xA00 to "Nostalgic Neg.",
        0xB00 to "Reala Ace",
    )

    /** A black and white shot has no film mode: its film is in the saturation, as ExifTool reads it. */
    private val MONOCHROME = mapOf(
        0x300 to "Monochrome",
        0x301 to "Monochrome + R Filter",
        0x302 to "Monochrome + Ye Filter",
        0x303 to "Monochrome + G Filter",
        0x310 to "Sepia",
        0x500 to "ACROS",
        0x501 to "ACROS + R Filter",
        0x502 to "ACROS + Ye Filter",
        0x503 to "ACROS + G Filter",
    )
}
