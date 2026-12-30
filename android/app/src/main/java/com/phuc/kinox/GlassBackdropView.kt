package com.phuc.kinox

import android.content.Context
import android.graphics.RadialGradient
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * Neutral, shallow optical glass for browser chrome. The foreground never
 * belongs to this layer. Cached neutral tint and highlights over the real
 * WebView underneath; the optional optical filter is in the web compositor.
 * No pixel copies or drawn screenshots.
 */
class GlassBackdropView(context: Context, private var dark: Boolean) : View(context) {
    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var reflection: Shader? = null
    private var edge: Shader? = null
    private var depth: Shader? = null
    var scrollingFreeze = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var fastScrim = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var transparency = .68f
        set(v) {
            val next = v.coerceIn(.1f, 1f)
            if (field != next) { field = next; invalidate() }
        }

    init {
        isClickable = false; isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setPalette(newDark: Boolean) {
        if (dark == newDark) return
        dark = newDark
        updateGeometry(width, height)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry(w, h)
    }

    private fun updateGeometry(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val inset = .55f * density
        rect.set(inset, inset, w - inset, h - inset)
        reflection = LinearGradient(0f, 0f, w * .35f, h.toFloat(),
            intArrayOf(if (dark) 0x32FFFFFF else 0x90FFFFFF.toInt(),
                0x08FFFFFF, Color.TRANSPARENT, if (dark) 0x12FFFFFF else 0x20FFFFFF),
            floatArrayOf(0f, .30f, .75f, 1f), Shader.TileMode.CLAMP)
        depth = RadialGradient(w * .5f, h * .55f, maxOf(h * .9f, w * .48f),
            intArrayOf(Color.TRANSPARENT, if (dark) 0x10000000 else 0x069292A0,
                if (dark) 0x2C000000 else 0x229CA7B6),
            floatArrayOf(0f, .70f, 1f), Shader.TileMode.CLAMP)
        edge = LinearGradient(0f, 0f, w * .28f, h.toFloat(),
            if (dark) intArrayOf(0x54FFFFFF, 0x0DFFFFFF, 0x26FFFFFF)
            else intArrayOf(0x8CFFFFFF.toInt(), 0x12929CA8, 0x24929CA8),
            floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rect.isEmpty) return
        val r = rect.height() / 2f
        val densityFactor = (1f - transparency) / .9f
        // See the real web content even on the lightweight path, with a
        // neutral tint for readable foreground. At 68%, alpha is ~41%.
        val alpha = ((if (dark) 64f else 76f) + densityFactor * 136f).toInt().coerceIn(0,255)
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = if (dark) Color.argb(alpha, 34, 35, 40) else Color.argb(alpha, 247, 248, 250)
        canvas.drawRoundRect(rect, r, r, paint)
        if (!fastScrim && !scrollingFreeze) {
            paint.shader = depth
            paint.alpha = 255
            canvas.drawRoundRect(rect, r, r, paint)
        }
        paint.alpha = if (fastScrim || scrollingFreeze) 140 else 255
        paint.shader = reflection
        canvas.drawRoundRect(rect, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = .55f * density
        paint.alpha = 255
        paint.shader = edge
        canvas.drawRoundRect(rect, r, r, paint)
        paint.shader = null
    }
}
