package pl.mwgo.ffsync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * A JPEG made lighter to share: a 30–50 MB GFX original is refused or crushed
 * by chat and social apps. Either scaled to 2560 pixels on its long side, or
 * that framed on warm white paper with the camera, lens, exposure and film
 * simulation under it. Written to the cache, to be handed out through the
 * [FileProvider].
 */
internal object ShareExport {

    enum class Mode { ORIGINAL, HD, FRAME }

    /** What the frame says under the picture; any of it may be missing. */
    data class FrameText(val camera: String?, val lens: String?, val caption: String?, val film: String?)

    /**
     * The frame around a [photoW] × [photoH] picture: an even border and a
     * deeper footer, type and spacing in proportion to the picture, with a
     * panorama sized by its short side so its footer does not tower over it.
     */
    data class FrameMetrics(
        val width: Int,
        val height: Int,
        val border: Int,
        val footer: Int,
        val photoW: Int,
        val photoH: Int,
        val titleSize: Float,
        val subtitleSize: Float,
        val badgeSize: Float,
        /** Baselines of the first and second lines in the footer. */
        val firstBaseline: Float,
        val secondBaseline: Float,
    ) {
        val footerTop: Int get() = border + photoH
    }

    const val MAX_SIDE = 2560
    const val QUALITY = 92
    const val DIR = "shared"
    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    /** [w] × [h] brought down to [maxSide] on its long side, proportions kept; never enlarged. */
    fun fitDimensions(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 0 to 0
        val long = maxOf(w, h)
        if (long <= maxSide) return w to h
        val scale = maxSide.toDouble() / long
        return (w * scale).roundToInt().coerceIn(1, maxSide) to (h * scale).roundToInt().coerceIn(1, maxSide)
    }

    /** The coarsest power of two that still decodes [w] × [h] at least [maxSide] on its long side. */
    fun sampleSize(w: Int, h: Int, maxSide: Int): Int {
        val long = maxOf(w, h)
        var sample = 1
        while (long / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    fun frameMetrics(photoW: Int, photoH: Int): FrameMetrics {
        val base = minOf(maxOf(photoW, photoH).toFloat(), minOf(photoW, photoH) * PANORAMA_LIMIT)
        val border = (base * BORDER).roundToInt().coerceAtLeast(1)
        val footer = (base * FOOTER).roundToInt().coerceAtLeast(border)
        val title = base * TITLE
        val subtitle = base * SUBTITLE
        val gap = base * LINE_GAP
        val block = title + gap + subtitle
        val top = border + photoH + (footer - block) / 2
        return FrameMetrics(
            width = photoW + 2 * border,
            height = photoH + border + footer,
            border = border,
            footer = footer,
            photoW = photoW,
            photoH = photoH,
            titleSize = title,
            subtitleSize = subtitle,
            badgeSize = base * BADGE,
            firstBaseline = top + title * ASCENT,
            secondBaseline = top + title + gap + subtitle * ASCENT,
        )
    }

    /** "55mm · f/1.7 · 1/500s · ISO 125", whatever of it is known. */
    fun formatCaption(focalMm: Double?, fNumber: Double?, exposureSeconds: Double?, iso: Int?): String? = listOfNotNull(
        focalMm?.takeIf { it > 0 }?.let { trimmed(it) + "mm" },
        fNumber?.takeIf { it > 0 }?.let { "f/" + trimmed(it) },
        exposureSeconds?.takeIf { it > 0 }?.let { if (it < 0.5) "1/${Math.round(1 / it)}s" else trimmed(it) + "s" },
        iso?.takeIf { it > 0 }?.let { "ISO $it" },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }

    /** "DSCF0001" of "DSCF0001.JPG", kept to what a file name may hold. */
    fun stem(filename: String): String =
        filename.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "photo" }

    fun fileName(filename: String, mode: Mode): String =
        stem(filename) + (if (mode == Mode.FRAME) "_frame" else "_hd") + ".jpg"

    /** Copies shared more than [maxAge] ago are gone: the apps given them have read them long since. */
    fun cleanUp(dir: File, now: Long, maxAge: Long = MAX_AGE_MS) {
        dir.listFiles()?.forEach { if (it.isFile && now - it.lastModified() > maxAge) it.delete() }
    }

    // region On the phone

    /** The lighter copy of [source], on the calling thread; null when it cannot be read. */
    fun export(context: Context, source: Uri, filename: String, mode: Mode, text: FrameText?): File? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_SIDE) }
        val decoded = resolver.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val orientation = Upright.orientation { resolver.openInputStream(source) }
        val (uprightW, uprightH) = RegionMath.uprightSize(decoded.width, decoded.height, orientation)
        val (w, h) = fitDimensions(uprightW, uprightH, MAX_SIDE)
        val matrix = Upright.matrix(orientation).apply { postScale(w.toFloat() / uprightW, h.toFloat() / uprightH) }
        val photo = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        val result = if (mode == Mode.FRAME) framed(photo, text ?: FrameText(null, null, null, null)) else photo

        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        cleanUp(dir, System.currentTimeMillis())
        val file = File(dir, fileName(filename, mode))
        file.outputStream().use { result.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
        runCatching { copyExif(context, source, file, result.width, result.height) }
        return file
    }

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)

    private fun copyExif(context: Context, source: Uri, file: File, width: Int, height: Int) {
        val original = context.contentResolver.openInputStream(source)?.use { ExifInterface(it) } ?: return
        val copy = ExifInterface(file)
        PhotoEditorActivity.EXIF_TAGS.forEach { tag -> original.getAttribute(tag)?.let { copy.setAttribute(tag, it) } }
        copy.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        copy.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
        copy.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
        copy.saveAttributes()
    }

    /** [photo] on paper: the camera and lens bottom left, the exposure and film bottom right. */
    private fun framed(photo: Bitmap, text: FrameText): Bitmap {
        val m = frameMetrics(photo.width, photo.height)
        val out = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(PAPER)
        canvas.drawBitmap(photo, m.border.toFloat(), m.border.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))

        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK
            textSize = m.titleSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.02f
        }
        val subtitle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MUTED
            textSize = m.subtitleSize
            typeface = Typeface.SANS_SERIF
        }
        val exposure = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_SOFT
            textSize = m.subtitleSize * 1.12f
            typeface = Typeface.SANS_SERIF
            fontFeatureSettings = "tnum"
            textAlign = Paint.Align.RIGHT
        }
        val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ACCENT_TEXT
            textSize = m.badgeSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.04f
            textAlign = Paint.Align.RIGHT
        }

        val left = m.border.toFloat()
        val right = (m.width - m.border).toFloat()
        // Both sides kept apart by at least a border; type shrunk together when they would meet.
        val leftWidth = maxOf(text.camera?.let(title::measureText) ?: 0f, text.lens?.let(subtitle::measureText) ?: 0f)
        val badgePad = m.badgeSize * 0.7f
        val rightWidth = maxOf(
            text.caption?.let(exposure::measureText) ?: 0f,
            text.film?.let { badge.measureText(it) + 2 * badgePad } ?: 0f,
        )
        val room = right - left - m.border
        if (leftWidth + rightWidth > room && leftWidth + rightWidth > 0) {
            val shrink = room / (leftWidth + rightWidth)
            listOf(title, subtitle, exposure, badge).forEach { it.textSize *= shrink }
        }

        // Without a lens, or without a film, the one line is centred in the footer.
        val middle = m.footerTop + m.footer / 2f
        text.camera?.let {
            canvas.drawText(it, left, if (text.lens != null) m.firstBaseline else middle + title.textSize * 0.35f, title)
        }
        text.lens?.let {
            canvas.drawText(it, left, if (text.camera != null) m.secondBaseline else middle + subtitle.textSize * 0.35f, subtitle)
        }
        text.caption?.let {
            canvas.drawText(it, right, if (text.film != null) m.firstBaseline else middle + exposure.textSize * 0.35f, exposure)
        }
        text.film?.let { film ->
            val baseline = if (text.caption != null) m.secondBaseline else middle + badge.textSize * 0.35f
            val pad = badge.textSize * 0.7f
            val width = badge.measureText(film)
            val pill = RectF(
                right - width - 2 * pad,
                baseline - badge.textSize * 1.05f,
                right,
                baseline + badge.textSize * 0.45f,
            )
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT_FILL }
            canvas.drawRoundRect(pill, pill.height() / 2, pill.height() / 2, fill)
            canvas.drawText(film, right - pad, baseline, badge)
        }
        return out
    }

    // endregion

    /** Of the picture's size, see [frameMetrics]. */
    private const val BORDER = 0.03f
    private const val FOOTER = 0.105f
    private const val TITLE = 0.024f
    private const val SUBTITLE = 0.018f
    private const val BADGE = 0.0145f
    private const val LINE_GAP = 0.011f
    /** How much of the type's size lies above its baseline, near enough. */
    private const val ASCENT = 0.78f
    /** A panorama's frame is sized as though it were no wider than this to its height. */
    private const val PANORAMA_LIMIT = 1.6f
    // Plain numbers, not Color.rgb: the JVM tests load this object without Android.
    private const val PAPER = 0xFFFAFAFA.toInt()
    private const val INK = 0xFF222222.toInt()
    private const val INK_SOFT = 0xFF3A3A3A.toInt()
    private const val MUTED = 0xFF8A8A8A.toInt()
    private const val ACCENT_FILL = 0xFFEFE8DE.toInt()
    private const val ACCENT_TEXT = 0xFF7A5B3A.toInt()

    private fun trimmed(value: Double) =
        if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.US, "%.1f", value)
}
