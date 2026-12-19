package dev.jt.control

import android.content.Context
import android.graphics.PointF
import android.util.AttributeSet
import android.util.SparseArray
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Full-screen touch surface that turns gestures into pointer commands:
 *
 *  - one finger drag        move the pointer
 *  - one finger tap         left click
 *  - one finger long press  hold the left button (drag windows/files)
 *  - two finger drag        scroll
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

    /** Invisible click strips beside the keyboard button. */
    var clickZonesEnabled = true

    /** Width of the left/right edge strips that scroll instead of moving. */
    val edgeWidth: Float get() = EDGE_DP * resources.displayMetrics.density

    private val pointers = SparseArray<PointF>()
    private val centroidPoint = PointF()
    private var mode = MODE_IDLE
    private var zoneButton: String? = null
    private var lastX = 0f
    private var lastY = 0f
    private var moved = 0f
    private var scrollLastX = 0f
    private var scrollLastY = 0f
    private var twoFingerMoved = 0f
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
                zoneButton = null
                if (inClickZone(event.x, event.y)) {
                    // Invisible click strip: left of the keyboard button is
                    // a left click, right of it a right click.
                    zoneButton = if (event.x < width / 2f) "left" else "right"
                    mode = MODE_ZONE
                } else if (event.x < edgeWidth || event.x > width - edgeWidth) {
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
                    if (mode == MODE_DRAG) {
                        // The second finger turns a drag into a scroll;
                        // release the held button or it sticks down.
                        listener?.onButton("left", false)
                    }
                    zoneButton = null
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
                    if (mode == MODE_ZONE && moved > touchSlop) {
                        // Dragged out of the click strip: keep moving.
                        zoneButton = null
                        mode = MODE_MOVE
                    }
                    if (mode == MODE_TAP_PENDING && moved > touchSlop) {
                        removeCallbacks(longPress)
                        mode = MODE_MOVE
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
                    if (mode == MODE_SCROLL || mode == MODE_SCROLL_PENDING) {
                        mode = MODE_MOVE
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when (mode) {
                    MODE_ZONE -> zoneButton?.let { click(it) }
                    MODE_TAP_PENDING -> click("left")
                    MODE_DRAG -> listener?.onButton("left", false)
                }
                zoneButton = null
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
                zoneButton = null
            }
        }
        return true
    }

    /** True inside the invisible click strips: the band the keyboard button
     * row occupies, minus the button itself. */
    private fun inClickZone(x: Float, y: Float): Boolean {
        if (!clickZonesEnabled) {
            return false
        }
        val density = resources.displayMetrics.density
        val fromBottom = height - y
        if (fromBottom < CLICK_ZONE_BOTTOM_DP * density
                || fromBottom > CLICK_ZONE_TOP_DP * density) {
            return false
        }
        return abs(x - width / 2f) > KEYBOARD_HALF_DP * density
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
        private const val MODE_ZONE = 7
        private const val LONG_PRESS_MS = 350L
        private const val EDGE_DP = 40f
        /* Mirrors the keyboard button row: 44dp button 12dp from the bottom,
         * with 36dp click strips centred beside it. */
        private const val CLICK_ZONE_BOTTOM_DP = 16f
        private const val CLICK_ZONE_TOP_DP = 52f
        private const val KEYBOARD_HALF_DP = 22f
    }
}
