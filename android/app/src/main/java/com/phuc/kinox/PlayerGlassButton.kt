package com.phuc.kinox

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/** Transparent optical-glass approximation. No backdrop capture, blur, or animated shader. */
internal class PlayerGlassButton(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val icon = Path()
    private var fill: LinearGradient? = null
    private var rim: LinearGradient? = null
    var compact = false
        set(value) { if (field != value) { field = value; invalidate() } }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = min(w, h).toFloat()
        if (size <= 0f) return
        fill = LinearGradient(0f, 0f, size, size,
            intArrayOf(0x65FFFFFF, 0x281D2630, 0x18141B23, 0x55E9F0FF),
            floatArrayOf(0f, .35f, .7f, 1f), Shader.TileMode.CLAMP)
        rim = LinearGradient(0f, 0f, size, size,
            intArrayOf(0xF2FFFFFF.toInt(), 0x80C3D0DF.toInt(), 0x35FFFFFF, 0xD0FFFFFF.toInt()),
            null, Shader.TileMode.CLAMP)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val scale = if (compact) 2f / 3f else 1f
        val size = min(width, height).toFloat() * scale * if (isPressed) .95f else 1f
        if (size <= 0f) return
        val w = size - 2f * d
        val h = w * .76f
        canvas.save()
        canvas.translate((width-w)/2, (height-h)/2)
        rect.set(0f, 0f, w, h)
        val radius = h*.32f
        paint.style = Paint.Style.FILL
        paint.shader = fill; paint.alpha = if (compact) 190 else 255
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = rim; paint.style = Paint.Style.STROKE; paint.strokeWidth = d
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null; paint.color = 0x50FFFFFF; paint.strokeWidth = .6f*d
        rect.inset(1.8f*d, 1.8f*d)
        canvas.drawRoundRect(rect, radius-1.8f*d, radius-1.8f*d, paint)
        // A subtle dark under-stroke preserves recognition on bright footage.
        val l=w*.22f; val r=w*.78f; val t=h*.23f; val b=h*.77f
        rect.set(l,t,r,b)
        icon.reset()
        icon.moveTo(w*.44f,h*.31f); icon.lineTo(w*.62f,h*.50f)
        icon.lineTo(w*.44f,h*.69f); icon.close()
        paint.strokeJoin=Paint.Join.ROUND; paint.strokeCap=Paint.Cap.ROUND
        paint.color=0x80000000.toInt(); paint.strokeWidth=2.4f*d
        canvas.drawRoundRect(rect, h*.13f,h*.13f,paint); canvas.drawPath(icon,paint)
        paint.color=Color.WHITE; paint.strokeWidth=1.5f*d
        paint.alpha=if(compact) 200 else 242
        canvas.drawRoundRect(rect,h*.13f,h*.13f,paint); canvas.drawPath(icon,paint)
        canvas.restore()
    }
}
