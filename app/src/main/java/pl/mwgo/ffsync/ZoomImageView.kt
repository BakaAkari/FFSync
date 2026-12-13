package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * A picture that fits the screen and zooms with two fingers or a double tap.
 * Zoomed in, it keeps the swipe to itself for panning; at the fitted size the
 * sideways swipe goes to the pager around it, an upward or downward drag is
 * handed to the owner as it goes, and pinching further in asks for the grid.
 * Zoomed well in, the owner may lay a sharper piece of the original over the
 * part shown, see [onViewportChanged] and [setDetailRegion].
 */
class ZoomImageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    AppCompatImageView(context, attrs) {

    private val drawMatrix = Matrix()
    private var fitScale = 1f
    private var scale = 1f

    /** A single tap, told apart from the first half of a double tap. */
    var onTap: (() -> Unit)? = null

    /**
     * The picture dragged up or down at its fitted size, by [dy] pixels from
     * where the finger came down, downwards positive. False ends the drag:
     * the rest of the gesture is ignored.
     */
    var onVerticalDrag: ((dy: Float) -> Boolean)? = null

    /**
     * The finger lifted after a vertical drag, with its speed in pixels a second, downwards positive;
     * [cancelled] when the touch was taken away rather than lifted.
     */
    var onVerticalRelease: ((dy: Float, velocity: Float, cancelled: Boolean) -> Unit)? = null

    /** A finger held still on the picture. */
    var onLongPress: (() -> Unit)? = null

    /** Two fingers pinched in while the whole picture already shows. */
    var onPinchOut: (() -> Unit)? = null

    /**
     * Zoomed in past [DETAIL_FROM] and settled for a moment: the part of the
     * picture in sight, in the bitmap's own pixels, and the zoom over the fitted size.
     */
    var onViewportChanged: ((visibleImageRect: RectF, scale: Float, viewW: Int, viewH: Int) -> Unit)? = null

    /**
     * The width of the original the bitmap was scaled down from, once upright,
     * so the zoom can go as far as its own pixels; 0 when it is the bitmap's.
     */
    var fullWidth = 0

    /** A sharper piece of the original over the bitmap, and where on the bitmap it lies. */
    private var detailBitmap: Bitmap? = null
    private var detailSrcRectInBase: RectF? = null
    private val detailPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val detailDst = RectF()
    private val settled = Runnable { reportViewport() }

    private var pinchBelowFit = 1f
    /** Only a pinch begun on the whole picture leads to the grid, not one zooming back out. */
    private var pinchFromFit = false
    /** A vertical drag at the fitted size is under way. */
    private var dragging = false
    /** A vertical drag was ended by the owner; nothing more until the finger lifts. */
    private var dragEnded = false
    /** A second finger came down first: a pinch, never a vertical drag. */
    private var pinching = false
    private var downX = 0f
    private var downY = 0f
    private var velocity: android.view.VelocityTracker? = null

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinchBelowFit = 1f
            pinchFromFit = scale <= 1.01f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (pinchFromFit && scale <= 1.01f && detector.scaleFactor < 1f) {
                pinchBelowFit *= detector.scaleFactor
                if (pinchBelowFit < PINCH_TO_GRID) {
                    pinchBelowFit = 0f
                    onPinchOut?.invoke()
                }
                if (pinchBelowFit != 0f) return true
            }
            zoomBy(detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onLongPress(event: MotionEvent) {
            if (!dragging) onLongPress?.invoke()
        }

        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (scale > 1.05f) reset() else zoomBy(DOUBLE_TAP_ZOOM, event.x, event.y)
            return true
        }

        override fun onScroll(first: MotionEvent?, event: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale <= 1.01f) return false
            drawMatrix.postTranslate(-dx, -dy)
            clamp()
            return true
        }
    })

    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private fun track(event: MotionEvent) {
        val onScreen = MotionEvent.obtain(event).apply { setLocation(event.rawX, event.rawY) }
        velocity?.addMovement(onScreen)
        onScreen.recycle()
    }

    /** The picture as drawn, in the view's coordinates. */
    fun shownBounds(): RectF? {
        val image = drawable ?: return null
        return RectF(0f, 0f, image.intrinsicWidth.toFloat(), image.intrinsicHeight.toFloat()).also(drawMatrix::mapRect)
    }

    /**
     * Up or down, clearly more than sideways, which is the pager's; only at
     * the fitted size and with one finger.
     */
    private fun trackVertical(event: MotionEvent) {
        when (event.actionMasked) {
            // On the screen, not in the view: the view itself moves with the drag.
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                dragging = false
                dragEnded = false
                pinching = false
                velocity?.recycle()
                velocity = android.view.VelocityTracker.obtain()
                track(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (!dragging) pinching = true
            MotionEvent.ACTION_MOVE -> {
                track(event)
                if (dragEnded || pinching || scale > 1.01f || event.pointerCount > 1) return
                val dy = event.rawY - downY
                if (!dragging) {
                    if (kotlin.math.abs(dy) < touchSlop || kotlin.math.abs(dy) < kotlin.math.abs(event.rawX - downX) * 1.5f) return
                    dragging = true
                    // From here the drag counts from where it was recognised, so the picture does not jump.
                    downY += if (dy > 0) touchSlop else -touchSlop
                }
                if (onVerticalDrag?.invoke(event.rawY - downY) == false) {
                    dragging = false
                    dragEnded = true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    velocity?.computeCurrentVelocity(1000)
                    onVerticalRelease?.invoke(event.rawY - downY, velocity?.yVelocity ?: 0f, event.actionMasked == MotionEvent.ACTION_CANCEL)
                }
                dragging = false
                velocity?.recycle()
                velocity = null
            }
        }
    }

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bitmap: Bitmap?) {
        super.setImageBitmap(bitmap)
        post { reset() }
    }

    override fun setImageDrawable(drawable: Drawable?) {
        // Also reached from the constructor, before this class's fields are set up.
        detailBitmap = null
        detailSrcRectInBase = null
        fullWidth = 0
        super.setImageDrawable(drawable)
    }

    /** Where on the bitmap the sharper piece lies, if there is one. */
    val detailRect: RectF? get() = detailSrcRectInBase

    /** [bitmap] drawn over [baseRect] of the picture, in the bitmap's pixels; null takes it away. */
    fun setDetailRegion(bitmap: Bitmap?, baseRect: RectF?) {
        detailBitmap = bitmap?.takeIf { baseRect != null }
        detailSrcRectInBase = baseRect?.takeIf { bitmap != null }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val detail = detailBitmap ?: return
        val rect = detailSrcRectInBase ?: return
        drawMatrix.mapRect(detailDst, rect)
        detailDst.offset(paddingLeft.toFloat(), paddingTop.toFloat())
        canvas.drawBitmap(detail, null, detailDst, detailPaint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Its piece was dropped when it went out of the window; asked for again if still zoomed in.
        viewportMoved()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(settled)
        setDetailRegion(null, null)
    }

    /** Asked again each time the picture moves; told once it has stayed put for [SETTLE_MS]. */
    private fun viewportMoved() {
        removeCallbacks(settled)
        if (scale <= DETAIL_UNTIL) {
            if (detailBitmap != null) setDetailRegion(null, null)
            return
        }
        if (scale > DETAIL_FROM && onViewportChanged != null) postDelayed(settled, SETTLE_MS)
    }

    private fun reportViewport() {
        val image = drawable ?: return
        if (scale <= DETAIL_FROM || width == 0 || height == 0) return
        val inverse = Matrix()
        if (!drawMatrix.invert(inverse)) return
        val visible = RectF(0f, 0f, width.toFloat(), height.toFloat())
        inverse.mapRect(visible)
        if (!visible.intersect(0f, 0f, image.intrinsicWidth.toFloat(), image.intrinsicHeight.toFloat())) return
        onViewportChanged?.invoke(visible, scale, width, height)
    }

    /** How far in the zoom goes: past the original's own pixels when it is much larger than the bitmap. */
    private fun maxZoom(): Float {
        val image = drawable ?: return MAX_ZOOM
        val shown = image.intrinsicWidth * fitScale
        if (fullWidth <= 0 || shown <= 0f) return MAX_ZOOM
        return (fullWidth / shown * NATIVE_OVERSHOOT).coerceIn(MAX_ZOOM, MAX_NATIVE_ZOOM)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reset()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        trackVertical(event)
        // A drag is not a tap or a long press.
        if (dragging || dragEnded) {
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            gestures.onTouchEvent(cancel)
            cancel.recycle()
        } else {
            gestures.onTouchEvent(event)
        }
        parent?.requestDisallowInterceptTouchEvent(scale > 1.01f || event.pointerCount > 1 || dragging || dragEnded)
        return true
    }

    /** Back to the whole picture, centred. */
    fun reset() {
        val image = drawable ?: return
        if (width == 0 || height == 0) return
        val w = image.intrinsicWidth.toFloat()
        val h = image.intrinsicHeight.toFloat()
        fitScale = minOf(width / w, height / h)
        scale = 1f
        drawMatrix.reset()
        drawMatrix.postScale(fitScale, fitScale)
        drawMatrix.postTranslate((width - w * fitScale) / 2, (height - h * fitScale) / 2)
        imageMatrix = drawMatrix
        viewportMoved()
    }

    private fun zoomBy(factor: Float, x: Float, y: Float) {
        val target = (scale * factor).coerceIn(1f, maxZoom())
        val applied = target / scale
        scale = target
        drawMatrix.postScale(applied, applied, x, y)
        clamp()
    }

    /** No empty band beside a picture larger than the view; a smaller one stays centred. */
    private fun clamp() {
        val image = drawable ?: return
        val bounds = RectF(0f, 0f, image.intrinsicWidth.toFloat(), image.intrinsicHeight.toFloat())
        drawMatrix.mapRect(bounds)
        val dx = when {
            bounds.width() <= width -> (width - bounds.width()) / 2 - bounds.left
            bounds.left > 0 -> -bounds.left
            bounds.right < width -> width - bounds.right
            else -> 0f
        }
        val dy = when {
            bounds.height() <= height -> (height - bounds.height()) / 2 - bounds.top
            bounds.top > 0 -> -bounds.top
            bounds.bottom < height -> height - bounds.bottom
            else -> 0f
        }
        drawMatrix.postTranslate(dx, dy)
        imageMatrix = drawMatrix
        viewportMoved()
    }

    private companion object {
        const val MAX_ZOOM = 8f
        /** A 102 MP frame on a phone 1200 pixels wide reaches its own pixels near 10×. */
        const val MAX_NATIVE_ZOOM = 24f
        /** Beyond 1:1, a little, to judge focus on a pixel. */
        const val NATIVE_OVERSHOOT = 1.5f
        const val DOUBLE_TAP_ZOOM = 3.5f
        /** Zoomed in past this the owner is asked for a sharper piece; back under [DETAIL_UNTIL] it goes. */
        const val DETAIL_FROM = 1.35f
        const val DETAIL_UNTIL = 1.15f
        const val SETTLE_MS = 140L
        const val PINCH_TO_GRID = 0.75f
    }
}
