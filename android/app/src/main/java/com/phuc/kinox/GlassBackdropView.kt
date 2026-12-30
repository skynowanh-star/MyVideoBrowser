package com.phuc.kinox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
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
 * belongs to this layer. Cached gradients plus an optional tiny adjacent
 * page-edge colour sample on capable devices. No per-frame rendering or
 * WebView draw-to-bitmap. The sample is not native optical refraction.
 */
class GlassBackdropView(context: Context, private var dark: Boolean) : View(context) {
    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var reflection: Shader? = null
    private var edge: Shader? = null
    private var depth: Shader? = null
    private var opticalBand: BitmapShader? = null
    private var opticalWidth = 0
    private var opticalHeight = 0

    fun setOpticalBand(bitmap: Bitmap?) {
        opticalBand = bitmap?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.MIRROR) }
        opticalWidth = bitmap?.width ?: 0
        opticalHeight = bitmap?.height ?: 0
        updateBandMatrix()
        invalidate()
    }

    private fun updateBandMatrix() {
        if (opticalWidth <= 0 || opticalHeight <= 0 || width <= 0 || height <= 0) return
        opticalBand?.setLocalMatrix(Matrix().apply {
            setScale(width.toFloat() / opticalWidth, height.toFloat() * .38f / opticalHeight)
            postTranslate(0f, height * .12f)
        })
    }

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
        updateBandMatrix()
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
            if (dark) intArrayOf(0x80FFFFFF.toInt(), 0x13FFFFFF, 0x3DFFFFFF)
            else intArrayOf(0xC0FFFFFF.toInt(), 0x15929CA8, 0x40929CA8),
            floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rect.isEmpty) return
        val r = rect.height() / 2f
        val densityFactor = (1f - transparency) / .9f
        // A stronger neutral base preserves white/dark text on both themes.
        val alpha = ((if (dark) 86f else 108f) + densityFactor * 118f).toInt()
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = if (dark) Color.argb(alpha, 34, 35, 40) else Color.argb(alpha, 247, 248, 250)
        canvas.drawRoundRect(rect, r, r, paint)
        if (!fastScrim && !scrollingFreeze) {
            opticalBand?.let {
                paint.shader = it
                paint.alpha = (transparency * 76).toInt()
                paint.isFilterBitmap = true
                canvas.drawRoundRect(rect, r, r, paint)
                paint.isFilterBitmap = false
            }
            paint.shader = depth
            paint.alpha = 255
            canvas.drawRoundRect(rect, r, r, paint)
        }
        paint.alpha = if (fastScrim || scrollingFreeze) 140 else 255
        paint.shader = reflection
        canvas.drawRoundRect(rect, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = .65f * density
        paint.alpha = 255
        paint.shader = edge
        canvas.drawRoundRect(rect, r, r, paint)
        paint.shader = null
    }
}
