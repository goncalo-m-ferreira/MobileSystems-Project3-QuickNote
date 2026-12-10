package pt.goncalomferreira.quicknote.attachments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

internal class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {
    private val transform = Matrix()
    private var photo: Bitmap? = null
    private var fitScale = 1f
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var pointerId = MotionEvent.INVALID_POINTER_ID
    private var lastX = 0f
    private var lastY = 0f
    private var multiplePointers = false

    val pagingAllowed: Boolean get() = zoom == 1f && !multiplePointers
    var onPagingAllowedChanged: ((Boolean) -> Unit)? = null

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply {
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (zoom > 1f) resetZoom() else zoomAt(2.5f, event.x, event.y)
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    fun showPhoto(bitmap: Bitmap?) {
        if (photo === bitmap) return
        photo = bitmap
        multiplePointers = false
        pointerId = MotionEvent.INVALID_POINTER_ID
        setImageDrawable(bitmap?.let { BitmapDrawable(resources, it) })
        resetZoom()
    }

    private fun resetZoom() {
        val image = drawable
        fitScale = if (image != null && width > 0 && height > 0) {
            minOf(width.toFloat() / image.intrinsicWidth, height.toFloat() / image.intrinsicHeight)
        } else 1f
        zoom = 1f
        offsetX = 0f
        offsetY = 0f
        applyTransform()
        updatePaging()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetZoom()
    }

    private fun zoomAt(requested: Float, focusX: Float, focusY: Float) {
        if (photo == null) return
        val target = requested.coerceIn(1f, 4f)
        val ratio = target / zoom
        offsetX = focusX - (focusX - offsetX) * ratio
        offsetY = focusY - (focusY - offsetY) * ratio
        zoom = target
        applyTransform()
        updatePaging()
    }

    private fun applyTransform() {
        val image = drawable ?: return
        val scale = fitScale * zoom
        offsetX = clampOffset(offsetX, width, image.intrinsicWidth * scale)
        offsetY = clampOffset(offsetY, height, image.intrinsicHeight * scale)
        transform.setScale(scale, scale)
        transform.postTranslate(offsetX, offsetY)
        imageMatrix = transform
    }

    private fun clampOffset(value: Float, viewport: Int, scaledImageSize: Float): Float =
        if (scaledImageSize <= viewport) (viewport - scaledImageSize) / 2f
        else value.coerceIn(viewport - scaledImageSize, 0f)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (photo == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiplePointers = false
                rememberPointer(event, 0)
                updatePaging()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiplePointers = true
                updatePaging()
            }
        }

        pinch.onTouchEvent(event)
        taps.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) {
                    val x = event.getX(index)
                    val y = event.getY(index)
                    if (zoom > 1f && event.pointerCount == 1 && !pinch.isInProgress) {
                        offsetX += x - lastX
                        offsetY += y - lastY
                        applyTransform()
                    }
                    lastX = x
                    lastY = y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId) {
                    rememberPointer(event, if (event.actionIndex == 0) 1 else 0)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pointerId = MotionEvent.INVALID_POINTER_ID
                multiplePointers = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onPagingAllowedChanged?.invoke(pagingAllowed)
            }
        }
        return true
    }

    private fun rememberPointer(event: MotionEvent, index: Int) {
        pointerId = event.getPointerId(index)
        lastX = event.getX(index)
        lastY = event.getY(index)
    }

    private fun updatePaging() {
        if (pointerId != MotionEvent.INVALID_POINTER_ID) {
            parent?.requestDisallowInterceptTouchEvent(!pagingAllowed)
        }
        onPagingAllowedChanged?.invoke(pagingAllowed)
    }
}
