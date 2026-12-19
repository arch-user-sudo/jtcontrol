package dev.jt.control

import android.content.Context
import android.graphics.PointF
import android.util.AttributeSet
import android.util.SparseArray
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.sqrt

/**
 * Full-screen touch surface that turns gestures into pointer commands:
 *
 *  - one finger drag        move the pointer
 *  - one finger tap         left click
 *  - one finger long press  hold the left button (drag windows/files)
 *  - two finger drag        scroll
 *  - two finger tap         right click
 *
 * Draws nothing; the gradient behind it is the whole look.
 */
class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onMove(dx: Float, dy: Float)
        fun onButton(button: String, down: Boolean)
        fun onScroll(dx: Float, dy: Float)
    }

    var listener: Listener? = null
    var sensitivity = 1.0f
    var scrollScale = 0.25f

    /** Width of the left/right edge strips that scroll instead of moving. */
    val edgeWidth: Float get() = EDGE_DP * resources.displayMetrics.density

    private val pointers = SparseArray<PointF>()
    private val centroidPoint = PointF()
    private var mode = MODE_IDLE
    private var lastX = 0f
    private var lastY = 0f
    private var moved = 0f
    private var scrollLastX = 0f
    private var scrollLastY = 0f
    private var twoFingerMoved = 0f
    private var rightTapPending = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPress = Runnable {
        if (mode == MODE_TAP_PENDING) {
            mode = MODE_DRAG
            listener?.onButton("left", true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointers.clear()
                track(event.getPointerId(0), event.x, event.y)
                lastX = event.x
                lastY = event.y
                moved = 0f
                rightTapPending = false
                if (event.x < edgeWidth || event.x > width - edgeWidth) {
                    // Edge strips act as a scrollbar: vertical drag only.
                    mode = MODE_EDGE_SCROLL
                } else {
                    mode = MODE_TAP_PENDING
                    postDelayed(longPress, LONG_PRESS_MS)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (mode == MODE_EDGE_SCROLL) {
                    return true
                }
                removeCallbacks(longPress)
                track(
                    event.getPointerId(event.actionIndex),
                    event.getX(event.actionIndex),
                    event.getY(event.actionIndex),
                )
                if (pointers.size() == 2) {
                    mode = MODE_SCROLL_PENDING
                    val centroid = centroid()
                    scrollLastX = centroid.x
                    scrollLastY = centroid.y
                    twoFingerMoved = 0f
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    track(event.getPointerId(i), event.getX(i), event.getY(i))
                }
                if (pointers.size() == 1) {
                    val point = pointers.valueAt(0)
                    val dx = point.x - lastX
                    val dy = point.y - lastY
                    lastX = point.x
                    lastY = point.y
                    if (mode == MODE_EDGE_SCROLL) {
                        listener?.onScroll(0f, -dy * scrollScale)
                        return true
                    }
                    moved += sqrt(dx * dx + dy * dy)
                    if (mode == MODE_TAP_PENDING && moved > touchSlop) {
                        removeCallbacks(longPress)
                        mode = MODE_MOVE
                    }
                    if (rightTapPending && moved > touchSlop) {
                        rightTapPending = false
                    }
                    if (mode == MODE_MOVE || mode == MODE_DRAG) {
                        listener?.onMove(dx * sensitivity, dy * sensitivity)
                    }
                } else if (pointers.size() >= 2) {
                    val centroid = centroid()
                    val dx = centroid.x - scrollLastX
                    val dy = centroid.y - scrollLastY
                    scrollLastX = centroid.x
                    scrollLastY = centroid.y
                    twoFingerMoved += sqrt(dx * dx + dy * dy)
                    if (mode == MODE_SCROLL_PENDING && twoFingerMoved > touchSlop) {
                        mode = MODE_SCROLL
                    }
                    if (mode == MODE_SCROLL) {
                        // Natural scrolling: content follows the fingers.
                        listener?.onScroll(-dx * scrollScale, -dy * scrollScale)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pointers.remove(event.getPointerId(event.actionIndex))
                if (pointers.size() == 1) {
                    val point = pointers.valueAt(0)
                    lastX = point.x
                    lastY = point.y
                    moved = 0f
                    if (mode == MODE_SCROLL_PENDING) {
                        // Both fingers lifted without scrolling: right click
                        // once the last finger is up.
                        rightTapPending = true
                    }
                    if (mode == MODE_SCROLL || mode == MODE_SCROLL_PENDING) {
                        mode = MODE_MOVE
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (rightTapPending) {
                    rightTapPending = false
                    click("right")
                } else {
                    when (mode) {
                        MODE_TAP_PENDING -> click("left")
                        MODE_DRAG -> listener?.onButton("left", false)
                        MODE_SCROLL_PENDING -> click("right")
                    }
                }
                mode = MODE_IDLE
                pointers.clear()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (mode == MODE_DRAG) {
                    listener?.onButton("left", false)
                }
                mode = MODE_IDLE
                pointers.clear()
                rightTapPending = false
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun click(button: String) {
        listener?.onButton(button, true)
        listener?.onButton(button, false)
    }

    private fun track(id: Int, x: Float, y: Float) {
        val point = pointers.get(id)
        if (point == null) {
            pointers.put(id, PointF(x, y))
        } else {
            point.set(x, y)
        }
    }

    private fun centroid(): PointF {
        var x = 0f
        var y = 0f
        for (i in 0 until pointers.size()) {
            x += pointers.valueAt(i).x
            y += pointers.valueAt(i).y
        }
        val count = pointers.size().coerceAtLeast(1)
        centroidPoint.set(x / count, y / count)
        return centroidPoint
    }

    companion object {
        private const val MODE_IDLE = 0
        private const val MODE_TAP_PENDING = 1
        private const val MODE_MOVE = 2
        private const val MODE_DRAG = 3
        private const val MODE_SCROLL_PENDING = 4
        private const val MODE_SCROLL = 5
        private const val MODE_EDGE_SCROLL = 6
        private const val LONG_PRESS_MS = 350L
        private const val EDGE_DP = 40f
    }
}
