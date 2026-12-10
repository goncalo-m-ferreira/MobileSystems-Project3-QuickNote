package pt.goncalomferreira.quicknote.attachments

import android.graphics.Bitmap
import android.graphics.RectF
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pt.goncalomferreira.quicknote.R

@RunWith(AndroidJUnit4::class)
class ZoomableImageViewTest {
    @Test
    fun fitsCentredWithoutCroppingAndResetsWhenThePhotoOrViewportChanges() = onMain {
        val image = imageView()
        val landscape = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val portrait = Bitmap.createBitmap(100, 400, Bitmap.Config.ARGB_8888)
        try {
            image.showPhoto(landscape)
            assertBounds(image, 0f, 45f, 300f, 195f)
            assertTrue(image.pagingAllowed)
            doubleTap(image, SystemClock.uptimeMillis(), 150f, 120f)
            assertFalse(image.pagingAllowed)

            image.showPhoto(portrait)
            assertBounds(image, 120f, 0f, 180f, 240f)
            assertTrue(image.pagingAllowed)
            image.layout(0, 0, 240, 300)
            assertBounds(image, 82.5f, 0f, 157.5f, 300f)
            assertTrue(image.pagingAllowed)
        } finally {
            image.showPhoto(null)
            landscape.recycle()
            portrait.recycle()
        }
    }

    @Test
    fun doubleTapTogglesZoomAndDragClampsBothAxes() = onMain {
        val image = imageView()
        val bitmap = Bitmap.createBitmap(300, 240, Bitmap.Config.ARGB_8888)
        try {
            image.showPhoto(bitmap)
            val time = SystemClock.uptimeMillis()
            doubleTap(image, time, 150f, 120f)
            assertBounds(image, -225f, -180f, 525f, 420f)
            assertFalse(image.pagingAllowed)

            event(image, time + 500, time + 500, MotionEvent.ACTION_DOWN, 0 to (100f to 100f))
            event(image, time + 500, time + 550, MotionEvent.ACTION_MOVE, 0 to (1500f to 1500f))
            assertBounds(image, 0f, 0f, 750f, 600f)
            event(image, time + 500, time + 590, MotionEvent.ACTION_MOVE, 0 to (-1500f to -1500f))
            assertBounds(image, -450f, -360f, 300f, 240f)
            event(image, time + 500, time + 600, MotionEvent.ACTION_UP, 0 to (-1500f to -1500f))

            doubleTap(image, time + 1000, 150f, 120f)
            assertBounds(image, 0f, 0f, 300f, 240f)
            assertTrue(image.pagingAllowed)
        } finally {
            image.showPhoto(null)
            bitmap.recycle()
        }
    }

    @Test
    fun pinchLocksPagingAndHandlesPointerReplacementAndCancellation() = onMain {
        val image = imageView().apply { layout(0, 0, 1200, 960) }
        val bitmap = Bitmap.createBitmap(300, 240, Bitmap.Config.ARGB_8888)
        try {
            image.showPhoto(bitmap)
            val time = SystemClock.uptimeMillis()
            event(image, time, time, MotionEvent.ACTION_DOWN, 0 to (450f to 480f))
            event(
                image, time, time + 10, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                0 to (450f to 480f), 1 to (750f to 480f)
            )
            assertFalse(image.pagingAllowed)
            // Exceed the detector's density-dependent minimum span before testing scale.
            event(image, time, time + 30, MotionEvent.ACTION_MOVE, 0 to (280f to 480f), 1 to (920f to 480f))
            event(image, time, time + 60, MotionEvent.ACTION_MOVE, 0 to (140f to 480f), 1 to (1060f to 480f))
            event(image, time, time + 90, MotionEvent.ACTION_MOVE, 0 to (20f to 480f), 1 to (1180f to 480f))
            assertTrue(bounds(image).width() > 1200f)
            assertTrue(bounds(image).width() <= 4800f)
            assertEquals(600f, bounds(image).centerX(), 1f)

            event(image, time, time + 100, MotionEvent.ACTION_POINTER_UP, 0 to (20f to 480f), 1 to (1180f to 480f))
            val before = bounds(image).left
            event(image, time, time + 120, MotionEvent.ACTION_MOVE, 1 to (1184f to 480f))
            assertEquals(before + 4f, bounds(image).left, 1f)
            event(image, time, time + 130, MotionEvent.ACTION_CANCEL, 1 to (1184f to 480f))
            assertFalse(image.pagingAllowed)

            image.showPhoto(null)
            assertTrue(image.pagingAllowed)
            assertNull(image.drawable)
        } finally {
            image.showPhoto(null)
            bitmap.recycle()
        }
    }

    private fun imageView(): ZoomableImageView {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return ZoomableImageView(ContextThemeWrapper(context, R.style.Theme_QuickNote)).apply {
            layout(0, 0, 300, 240)
        }
    }

    private fun doubleTap(image: ZoomableImageView, time: Long, x: Float, y: Float) {
        event(image, time, time, MotionEvent.ACTION_DOWN, 0 to (x to y))
        event(image, time, time + 20, MotionEvent.ACTION_UP, 0 to (x to y))
        event(image, time + 100, time + 100, MotionEvent.ACTION_DOWN, 0 to (x to y))
        event(image, time + 100, time + 120, MotionEvent.ACTION_UP, 0 to (x to y))
    }

    private fun event(
        image: ZoomableImageView,
        down: Long,
        time: Long,
        action: Int,
        vararg points: Pair<Int, Pair<Float, Float>>
    ) {
        val props = points.map { (id, _) -> MotionEvent.PointerProperties().apply {
            this.id = id
            toolType = MotionEvent.TOOL_TYPE_FINGER
        } }.toTypedArray()
        val coords = points.map { (_, position) -> MotionEvent.PointerCoords().apply {
            x = position.first
            y = position.second
            pressure = 1f
            size = 1f
        } }.toTypedArray()
        val event = MotionEvent.obtain(
            down, time, action, points.size, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        try {
            assertTrue(image.onTouchEvent(event))
        } finally {
            event.recycle()
        }
    }

    private fun bounds(image: ZoomableImageView): RectF {
        val drawable = checkNotNull(image.drawable)
        return RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat()).also {
            image.imageMatrix.mapRect(it)
        }
    }

    private fun assertBounds(image: ZoomableImageView, left: Float, top: Float, right: Float, bottom: Float) {
        val bounds = bounds(image)
        assertEquals(left, bounds.left, 1f)
        assertEquals(top, bounds.top, 1f)
        assertEquals(right, bounds.right, 1f)
        assertEquals(bottom, bounds.bottom, 1f)
    }

    private fun onMain(block: () -> Unit) {
        var result: Result<Unit>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
        checkNotNull(result).getOrThrow()
    }
}
