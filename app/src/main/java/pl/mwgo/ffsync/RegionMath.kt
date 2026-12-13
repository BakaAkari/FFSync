package pl.mwgo.ffsync

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Where on a large JPEG's own pixels the part zoomed into lies, and how finely
 * to read it. The base bitmap on screen is the photo set upright and scaled
 * down; the file's pixels lie as the sensor saw them, turned by its EXIF
 * orientation (1–8).
 */
internal object RegionMath {

    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    data class IntBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /** The file's pixels to read, at [sample], and where they fall on the base bitmap once upright. */
    data class Plan(val raw: IntBox, val sample: Int, val inBase: Box)

    /** Orientations 5 to 8 turn the picture on its side. */
    fun swapsSides(orientation: Int) = orientation in 5..8

    fun uprightSize(rawW: Int, rawH: Int, orientation: Int): Pair<Int, Int> =
        if (swapsSides(orientation)) rawH to rawW else rawW to rawH

    /** A point of the file, [rawW] × [rawH], to the upright picture. */
    fun rawToUpright(x: Float, y: Float, rawW: Int, rawH: Int, orientation: Int): Pair<Float, Float> = when (orientation) {
        2 -> (rawW - x) to y
        3 -> (rawW - x) to (rawH - y)
        4 -> x to (rawH - y)
        5 -> y to x
        6 -> (rawH - y) to x
        7 -> (rawH - y) to (rawW - x)
        8 -> y to (rawW - x)
        else -> x to y
    }

    /** A point of the upright picture back to the file, [rawW] × [rawH]. */
    fun uprightToRaw(u: Float, v: Float, rawW: Int, rawH: Int, orientation: Int): Pair<Float, Float> = when (orientation) {
        2 -> (rawW - u) to v
        3 -> (rawW - u) to (rawH - v)
        4 -> u to (rawH - v)
        5 -> v to u
        6 -> v to (rawH - u)
        7 -> (rawW - v) to (rawH - u)
        8 -> (rawW - v) to u
        else -> u to v
    }

    fun uprightToRaw(box: Box, rawW: Int, rawH: Int, orientation: Int): Box {
        val (x1, y1) = uprightToRaw(box.left, box.top, rawW, rawH, orientation)
        val (x2, y2) = uprightToRaw(box.right, box.bottom, rawW, rawH, orientation)
        return Box(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
    }

    fun rawToUpright(box: Box, rawW: Int, rawH: Int, orientation: Int): Box {
        val (u1, v1) = rawToUpright(box.left, box.top, rawW, rawH, orientation)
        val (u2, v2) = rawToUpright(box.right, box.bottom, rawW, rawH, orientation)
        return Box(minOf(u1, u2), minOf(v1, v2), maxOf(u1, u2), maxOf(v1, v2))
    }

    /** Whole pixels covering [box], inside [w] × [h]; null when nothing is left. */
    fun clampOut(box: Box, w: Int, h: Int): IntBox? {
        val left = floor(box.left).toInt().coerceIn(0, w)
        val top = floor(box.top).toInt().coerceIn(0, h)
        val right = ceil(box.right).toInt().coerceIn(0, w)
        val bottom = ceil(box.bottom).toInt().coerceIn(0, h)
        return if (right > left && bottom > top) IntBox(left, top, right, bottom) else null
    }

    /**
     * The coarsest power of two that still gives at least one file pixel per
     * screen pixel: [filePixelsPerScreenPixel] at or below 2 reads every pixel.
     */
    fun sampleSize(filePixelsPerScreenPixel: Float): Int {
        var sample = 1
        while (sample * 2 <= filePixelsPerScreenPixel) sample *= 2
        return sample
    }

    /**
     * What to read for [visible], the part of the base bitmap ([baseW] × [baseH],
     * upright) shown across a [viewW] × [viewH] view, from a file of [rawW] × [rawH]
     * in [orientation]: padded by [padding] of its size on each side so a little
     * panning stays sharp, and never more than [maxPixels] once sampled.
     * Null when the file would show nothing sharper than the base.
     */
    fun plan(
        visible: Box,
        baseW: Int,
        baseH: Int,
        rawW: Int,
        rawH: Int,
        orientation: Int,
        viewW: Int,
        viewH: Int,
        padding: Float = PADDING,
        maxPixels: Long = MAX_PIXELS,
    ): Plan? {
        if (baseW <= 0 || baseH <= 0 || rawW <= 0 || rawH <= 0 || viewW <= 0 || viewH <= 0) return null
        if (visible.width <= 0f || visible.height <= 0f) return null
        val (fullW, fullH) = uprightSize(rawW, rawH, orientation)
        val factorX = fullW.toFloat() / baseW
        val factorY = fullH.toFloat() / baseH
        // How many of the file's pixels each screen pixel stands for, along the axis that fills the view.
        val density = maxOf(visible.width * factorX / viewW, visible.height * factorY / viewH)
        var sample = sampleSize(density)
        // Read this coarsely the file is no sharper than the base already shown.
        if (sample >= minOf(factorX, factorY)) return null
        val padX = visible.width * padding
        val padY = visible.height * padding
        val padded = Box(
            ((visible.left - padX) * factorX).coerceIn(0f, fullW.toFloat()),
            ((visible.top - padY) * factorY).coerceIn(0f, fullH.toFloat()),
            ((visible.right + padX) * factorX).coerceIn(0f, fullW.toFloat()),
            ((visible.bottom + padY) * factorY).coerceIn(0f, fullH.toFloat()),
        )
        val raw = clampOut(uprightToRaw(padded, rawW, rawH, orientation), rawW, rawH) ?: return null
        while (raw.width.toLong() / sample * (raw.height.toLong() / sample) > maxPixels) sample *= 2
        if (sample >= minOf(factorX, factorY)) return null
        val upright = rawToUpright(
            Box(raw.left.toFloat(), raw.top.toFloat(), raw.right.toFloat(), raw.bottom.toFloat()),
            rawW, rawH, orientation,
        )
        val inBase = Box(upright.left / factorX, upright.top / factorY, upright.right / factorX, upright.bottom / factorY)
        return Plan(raw, sample, inBase)
    }

    const val PADDING = 0.15f
    /** About 64 MB of ARGB pixels. */
    const val MAX_PIXELS = 16_000_000L
}
