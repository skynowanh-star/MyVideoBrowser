package com.phuc.kinox

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable

/**
 * Lightweight Android optical-glass approximation, not Apple's refraction.
 * Cached edge/lighting gradients only; no video/WebView sampling, bitmap capture,
 * shader animation or self-blur. Browser BlurView remains managed separately.
 */
internal enum class GlassStyle { LENS, CLEAR, REGULAR, RIM_ONLY }

internal fun liquidGlass(
    context: Context,
    radiusDp: Int,
    style: GlassStyle = GlassStyle.CLEAR,
    dark: Boolean = true,
    clickable: Boolean = false,
    selected: Boolean = false
): Drawable {
    val density = context.resources.displayMetrics.density
    val surface = LiquidGlassSurface(density, radiusDp * density, style, dark, selected)
    if (!clickable) return surface
    return RippleDrawable(
        ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x220F172A),
        surface,
        glassMask(radiusDp * density)
    )
}

internal fun glassTouch(context: Context, radiusDp: Int = 24, dark: Boolean = true): Drawable =
    RippleDrawable(
        ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x220F172A),
        null,
        glassMask(radiusDp * context.resources.displayMetrics.density)
    )

private fun glassMask(radius: Float) = GradientDrawable().apply {
    cornerRadius = radius
    setColor(Color.WHITE)
}

private class LiquidGlassSurface(
    private val density: Float,
    private val radius: Float,
    private val style: GlassStyle,
    private val dark: Boolean,
    private val selected: Boolean
) : Drawable() {
    private val shape = RectF()
    private val inner = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fill: Shader? = null
    private var gleam: Shader? = null
    private var lowerLight: Shader? = null
    private var rim: Shader? = null
    private var lensDepth: Shader? = null
    private var lensInnerRim: Shader? = null
    private var opacity = 255
    private var filter: ColorFilter? = null
    private var r = 0f

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        shape.set(bounds)
        shape.inset(0.7f * density, 0.7f * density)
        r = minOf(radius, shape.width() / 2f, shape.height() / 2f).coerceAtLeast(0f)
        inner.set(shape)
        inner.inset(1.7f * density, 1.7f * density)
        val x = shape.left; val y = shape.top
        val w = shape.width().coerceAtLeast(1f); val h = shape.height().coerceAtLeast(1f)
        val lens = style == GlassStyle.LENS
        val fillColors = when {
            style == GlassStyle.REGULAR && dark -> intArrayOf(0xEC242424.toInt(), 0xE6151518.toInt(), 0xF21B1B20.toInt())
            style == GlassStyle.REGULAR -> intArrayOf(0xF8FFFFFF.toInt(), 0xF1F3F3F5.toInt(), 0xF6E4E5E8.toInt())
            lens && dark -> intArrayOf(0x7118181A, 0x63101012, 0x89202022.toInt())
            dark -> intArrayOf(0x85262628.toInt(), 0x70131315, 0x8E1C1C20.toInt())
            else -> intArrayOf(0xBBFFFFFF.toInt(), 0xA6F6F6F9.toInt(), 0xAFE4E4E9.toInt())
        }
        fill = LinearGradient(x, y, x + w, y + h, fillColors,
            floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP)

        // Neutral glass with opposing soft specular lobes and inner edge depth.
        // Gradients are created only when the drawable changes size, never per frame.
        gleam = RadialGradient(x + w * .20f, y - h * .06f, maxOf(h * .78f, w * .22f),
            intArrayOf(if (lens) 0xC8FFFFFF.toInt() else 0x55FFFFFF,
                if (lens) 0x49FFFFFF else 0x18FFFFFF, Color.TRANSPARENT),
            floatArrayOf(0f, .32f, 1f), Shader.TileMode.CLAMP)
        lowerLight = RadialGradient(x + w * .78f, y + h * 1.06f, maxOf(h * .62f, w * .18f),
            intArrayOf(if (lens) 0xB8FFFFFF.toInt() else 0x43FFFFFF,
                if (lens) 0x35FFFFFF else 0x13FFFFFF, Color.TRANSPARENT),
            floatArrayOf(0f, .38f, 1f), Shader.TileMode.CLAMP)
        if (lens) {
            lensDepth = RadialGradient(x + w / 2f, y + h / 2f, minOf(w, h) / 2f,
                intArrayOf(0xA4000000.toInt(), 0x74000000, 0x16000000, 0x5A000000, 0x24FFFFFF),
                floatArrayOf(0f, .47f, .68f, .84f, 1f), Shader.TileMode.CLAMP)
            lensInnerRim = LinearGradient(x, y, x + w, y + h,
                intArrayOf(0x5CFFFFFF, 0x98000000.toInt(), 0x0AFFFFFF, 0x9CFFFFFF.toInt()),
                floatArrayOf(0f, .35f, .62f, 1f), Shader.TileMode.CLAMP)
        }
        rim = when {
            selected -> LinearGradient(x, y, x + w, y + h,
                intArrayOf(0xE638BDF8.toInt(), 0x5438BDF8, 0xD938BDF8.toInt()),
                floatArrayOf(0f, .56f, 1f), Shader.TileMode.CLAMP)
            lens -> SweepGradient(x + w / 2f, y + h / 2f,
                intArrayOf(0x3AFFFFFF, 0xE5FFFFFF.toInt(), 0x38FFFFFF, 0x16FFFFFF,
                    0xC9FFFFFF.toInt(), 0x89FFFFFF.toInt(), 0x3AFFFFFF),
                floatArrayOf(0f, .13f, .34f, .47f, .66f, .82f, 1f))
            dark -> LinearGradient(x, y, x + w * .18f, y + h,
                intArrayOf(0xA6FFFFFF.toInt(), 0x26FFFFFF, 0x0DFFFFFF, 0x6EFFFFFF),
                floatArrayOf(0f, .27f, .62f, 1f), Shader.TileMode.CLAMP)
            else -> LinearGradient(x, y, x + w * .18f, y + h,
                intArrayOf(0xE3FFFFFF.toInt(), 0x2796A6BA, 0x0D96A6BA, 0x6296A6BA),
                floatArrayOf(0f, .27f, .62f, 1f), Shader.TileMode.CLAMP)
        }
    }

    override fun draw(canvas: Canvas) {
        if (shape.width() <= 0f || shape.height() <= 0f || rim == null) return
        paint.alpha = opacity; paint.colorFilter = filter
        paint.style = Paint.Style.FILL
        if (style != GlassStyle.RIM_ONLY) {
            paint.shader = fill
            canvas.drawRoundRect(shape, r, r, paint)
        }
        if (style == GlassStyle.LENS) {
            paint.shader = lensDepth
            canvas.drawRoundRect(shape, r, r, paint)
        }
        paint.shader = gleam
        canvas.drawRoundRect(shape, r, r, paint)
        paint.shader = lowerLight
        canvas.drawRoundRect(shape, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (style == GlassStyle.LENS) 1.2f * density else density
        paint.shader = rim
        canvas.drawRoundRect(shape, r, r, paint)
        if (style == GlassStyle.LENS && inner.width() > 0 && inner.height() > 0) {
            paint.strokeWidth = .85f * density
            paint.shader = lensInnerRim
            val innerR = (r - 1.7f * density).coerceAtLeast(0f)
            canvas.drawRoundRect(inner, innerR, innerR, paint)
        }
        paint.shader = null
    }

    override fun getOutline(outline: Outline) {
        if (bounds.isEmpty) return
        outline.setRoundRect(bounds, minOf(radius, bounds.width() / 2f, bounds.height() / 2f))
        outline.alpha = if (style == GlassStyle.REGULAR) 0.85f else 0.35f
    }

    override fun setAlpha(alpha: Int) {
        opacity = alpha.coerceIn(0, 255); invalidateSelf()
    }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        filter = colorFilter; invalidateSelf()
    }
    @Deprecated("Drawable opacity is not used by modern rendering")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
