package dev.jt.control

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Static background in the style of jtsettings: a vertical ramp from
 * #070708 (top) to #030303 (bottom) with a faint radial glow in the accent
 * color near the top.
 *
 * The ramp is rendered once into a bitmap per size, so an idle screen costs
 * nothing to keep on display. Only an accent change (rainbow mode, new
 * connection) invalidates the view and rebuilds the cheap radial glow.
 */
class GradientView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cache: Bitmap? = null
    private var glowDirty = true
    private var accent = DEFAULT_ACCENT

    var accentColor: Int
        get() = accent
        set(value) {
            if (accent == value) {
                return
            }
            accent = value
            glowDirty = true
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cache?.recycle()
        cache = if (w > 0 && h > 0) renderRamp(w, h) else null
        glowDirty = true
    }

    private fun renderRamp(w: Int, h: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.isDither = true
        paint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            BG_TOP, BG_BOTTOM, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        return bitmap
    }

    private fun buildGlow(w: Int, h: Int) {
        val inner = withAlpha(accent, (0.035f * 255f).toInt())
        glowPaint.shader = RadialGradient(
            w * 0.62f,
            dp(120f),
            dp(520f).coerceAtLeast(1f),
            intArrayOf(inner, inner, Color.TRANSPARENT),
            floatArrayOf(0f, 0.06f, 1f),
            Shader.TileMode.CLAMP,
        )
        glowDirty = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        cache?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        if (width > 0 && height > 0) {
            if (glowDirty) {
                buildGlow(width, height)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), glowPaint)
        }
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density

    private fun withAlpha(color: Int, alpha: Int) = Color.argb(
        alpha.coerceIn(0, 255),
        Color.red(color), Color.green(color), Color.blue(color),
    )

    companion object {
        val DEFAULT_ACCENT: Int = 0xFFE8A03C.toInt()
        private val BG_TOP: Int = 0xFF070708.toInt()
        private val BG_BOTTOM: Int = 0xFF030303.toInt()
    }
}
