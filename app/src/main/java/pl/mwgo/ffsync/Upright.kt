package pl.mwgo.ffsync

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.InputStream

/** A picture's EXIF orientation, 1 to 8, and the pixels turned and mirrored as it says. */
internal object Upright {

    /** 1 when there is none, or it cannot be read. */
    fun orientation(open: () -> InputStream?): Int = runCatching {
        open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    }.getOrNull()?.takeIf { it in 1..8 } ?: ExifInterface.ORIENTATION_NORMAL

    /**
     * The file's pixels to upright ones, as [RegionMath.rawToUpright] maps them;
     * [Bitmap.createBitmap] moves the result back to the origin.
     */
    fun matrix(orientation: Int): Matrix = Matrix().apply {
        when (orientation) {
            2 -> postScale(-1f, 1f)
            3 -> postRotate(180f)
            4 -> postScale(1f, -1f)
            5 -> {
                postRotate(90f)
                postScale(-1f, 1f)
            }
            6 -> postRotate(90f)
            7 -> {
                postRotate(-90f)
                postScale(-1f, 1f)
            }
            8 -> postRotate(270f)
        }
    }

    /** [bitmap] upright, itself when it already is. */
    fun apply(bitmap: Bitmap, orientation: Int): Bitmap {
        if (orientation !in 2..8) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix(orientation), true)
    }
}
