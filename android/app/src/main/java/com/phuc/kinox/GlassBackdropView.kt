package com.phuc.kinox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.ViewOutlineProvider

/**
 * Liquid-glass capsule backdrop matching the reference sample: strongly
 * translucent (content behind shows through), diagonal sheen, 1.2dp bright
 * gradient rim + 0.5dp inner rim, soft outer shadow via elevation.
 *
 * Deliberately NO RenderEffect self-blur: blurring this view itself clips /
 * fades the capsule edges and cannot blur what is behind it. Android Views
 * have no safe backdrop-blur for arbitrary WebView content, so transparency
 * + sheen carries the glass look while icons/text stay on a sharp top layer.
 */
class GlassBackdropView(context: Context, private val dark: Boolean) : View(context) {
    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val path = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private var blurBitmap: Bitmap? = null
    var fastScrim: Boolean = false
        set(v) { field = v; if (v) blurBitmap = null; invalidate() }
    fun setBlurBitmap(b: Bitmap?) { if (!fastScrim) { blurBitmap = b; invalidate() } }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = 205 }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.5f * density
    }

    init {
        elevation = 12f * density
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
            }
        }
        clipToOutline = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        val inset = 1.2f * density
        rect.set(inset, inset, w - inset, h - inset)
        path.reset()
        path.addRoundRect(rect, h / 2f, h / 2f, Path.Direction.CW)

        // Strong translucency like the sample: background stays visible.
        fillPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            if (dark) intArrayOf(
                Color.argb(96, 210, 225, 245),
                Color.argb(72, 120, 145, 185),
                Color.argb(104, 28, 38, 58)
            ) else intArrayOf(
                Color.argb(112, 255, 255, 255),
                Color.argb(84, 235, 242, 250),
                Color.argb(118, 205, 218, 235)
            ),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        // Diagonal specular sheen sweeping across the capsule.
        sheenPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                Color.argb(74, 255, 255, 255),
                Color.argb(18, 255, 255, 255),
                Color.TRANSPARENT,
                Color.argb(36, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.32f, 0.62f, 1f), Shader.TileMode.CLAMP
        )
        rimPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                Color.argb(235, 255, 255, 255),
                Color.argb(90, 255, 255, 255),
                Color.argb(170, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        innerPaint.color = if (dark) Color.argb(70, 0, 0, 0) else Color.argb(46, 15, 23, 42)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val bmp = blurBitmap
        if (bmp != null && !fastScrim) {
            val save = canvas.save(); canvas.clipPath(path)
            canvas.drawBitmap(bmp, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), bitmapPaint)
            canvas.restoreToCount(save)
        }
        fillPaint.alpha = if (fastScrim) 235 else 150; canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, sheenPaint)
        canvas.drawPath(path, rimPaint)
        val innerInset = 2.2f * density
        val inner = RectF(innerInset, innerInset, width - innerInset, height - innerInset)
        canvas.drawRoundRect(inner, height / 2f, height / 2f, innerPaint)
    }
}
