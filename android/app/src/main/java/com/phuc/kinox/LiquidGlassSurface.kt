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
        val fillColors = when {
            style == GlassStyle.REGULAR && dark -> intArrayOf(0xEC252730.toInt(), 0xE716181E.toInt(), 0xF21A1C22.toInt())
            style == GlassStyle.REGULAR -> intArrayOf(0xF8FFFFFF.toInt(), 0xF1F0F3F7.toInt(), 0xF6E0E5ED.toInt())
            dark -> intArrayOf(0xA62D3038.toInt(), 0x86101318.toInt(), 0xA71C2029.toInt())
            else -> intArrayOf(0xBBFFFFFF.toInt(), 0xA6F5F7FA.toInt(), 0xAFDBE0E9.toInt())
        }
        fill = LinearGradient(x, y, x + w, y + h, fillColors,
            floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP)
        // Off-axis highlights emulate a soft lens edge rather than a hard
        // white border; the center stays darker for icon contrast.
        val lens = style == GlassStyle.LENS
        gleam = RadialGradient(x + w * .14f, y - h * .08f, maxOf(h * .88f, w * .34f),
            intArrayOf(if (lens) 0x80FFFFFF.toInt() else 0x30FFFFFF,
                if (lens) 0x2BFFFFFF else 0x0CFFFFFF, Color.TRANSPARENT),
            floatArrayOf(0f, .4f, 1f), Shader.TileMode.CLAMP)
        lowerLight = RadialGradient(x + w * .86f, y + h * 1.08f, maxOf(h * .78f, w * .26f),
            intArrayOf(if (lens) 0x65CCD6E5 else 0x24CCD6E5, Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP)
        rim = LinearGradient(x, y, x + w, y + h,
            if (selected) intArrayOf(0xCC38BDF8.toInt(), 0x4538BDF8, 0xCC38BDF8.toInt())
            else if (dark) intArrayOf(0xA0FFFFFF.toInt(), 0x20FFFFFF, 0x52E4EBF3)
            else intArrayOf(0xD8FFFFFF.toInt(), 0x2096A6BA, 0x6296A6BA),
            floatArrayOf(0f, .56f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        if (shape.width() <= 0f || shape.height() <= 0f || rim == null) return
        paint.alpha = opacity; paint.colorFilter = filter
        paint.style = Paint.Style.FILL
        if (style != GlassStyle.RIM_ONLY) {
            paint.shader = fill
            canvas.drawRoundRect(shape, r, r, paint)
        }
        paint.shader = gleam
        canvas.drawRoundRect(shape, r, r, paint)
        paint.shader = lowerLight
        canvas.drawRoundRect(shape, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.shader = rim
        canvas.drawRoundRect(shape, r, r, paint)
        if (style == GlassStyle.LENS && inner.width() > 0 && inner.height() > 0) {
            paint.strokeWidth = .65f * density
            paint.shader = null
            paint.color = Color.argb((32 * opacity / 255), 255, 255, 255)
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
