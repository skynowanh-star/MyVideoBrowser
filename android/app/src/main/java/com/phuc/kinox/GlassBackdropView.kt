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
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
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
    /** v1.2.2: dang cuon thi dong bang AGSL, dung cuon moi ve lai. */
    var scrollingFreeze: Boolean = false
    /** bit13=0 (Free): tat AGSL, chi scrim tinh cho nhe may. */
    var agslEnabled: Boolean = false
    var fastScrim: Boolean = false
        set(v) { field = v; if (v) blurBitmap = null; invalidate() }
    /** Độ xuyên thấu 0.10–1.0 (slider Cài đặt, mặc định 0.68 ≈ mức v1.1.3).
     *  Càng cao càng trong: fill nhẹ đi, rim/sheen dịu lại; fastScrim giữ đục để đọc chữ. */
    var transparency: Float = 0.68f
        set(v) { field = v.coerceIn(0.10f, 1.0f); invalidate() }
    fun setBlurBitmap(b: Bitmap?) { if (!fastScrim) { blurBitmap = b; invalidate() } }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = 205 }
    private val refractionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 0.5f * density
        color = Color.argb(120, 255, 255, 255)
    }
    private val agslPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var agslShader: Any? = null
    private var lastAgslUpdate = 0L
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.5f * density
    }

    init {
        // Lớp nền kính luôn dưới foreground: elevation 0 (trước đây 12dp
        // vẽ đè icon/chữ của Home search pill, pill trắng đặc trống trơn).
        elevation = 0f; translationZ = 0f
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
                Color.argb(42, 42, 52, 74),
                Color.argb(34, 22, 28, 42),
                Color.argb(52, 14, 18, 28)
            ) else intArrayOf(
                Color.argb(72, 255, 255, 255),
                Color.argb(54, 235, 242, 250),
                Color.argb(76, 205, 218, 235)
            ),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        // Diagonal specular sheen sweeping across the capsule.
        sheenPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                Color.argb(34, 255, 255, 255),
                Color.argb(14, 255, 255, 255),
                Color.TRANSPARENT,
                Color.argb(18, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.32f, 0.62f, 1f), Shader.TileMode.CLAMP
        )
        rimPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                Color.argb(210, 255, 255, 255),
                Color.argb(65, 255, 255, 255),
                Color.argb(140, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        innerPaint.color = if (dark) Color.argb(70, 0, 0, 0) else Color.argb(46, 15, 23, 42)
        // Vệt khúc xạ: sáng 2 đầu viên thuốc, trong ở giữa.
        refractionPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(Color.argb(56, 255, 255, 255), Color.TRANSPARENT,
                Color.TRANSPARENT, Color.argb(56, 255, 255, 255)),
            floatArrayOf(0f, 0.28f, 0.72f, 1f), Shader.TileMode.CLAMP)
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
        val t = transparency
        fillPaint.alpha = if (fastScrim) 235 else (170f - t * 90f).toInt().coerceIn(60, 200)
        val edgeAlpha = (255f * (1.34f - t * 0.5f)).toInt().coerceIn(90, 255)
        sheenPaint.alpha = edgeAlpha; refractionPaint.alpha = edgeAlpha
        rimPaint.alpha = edgeAlpha; innerPaint.alpha = edgeAlpha; highlightPaint.alpha = edgeAlpha
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, sheenPaint)
        canvas.drawPath(path, refractionPaint)
        drawAgslRefraction(canvas)
        canvas.drawPath(path, rimPaint)
        val innerInset = 2.2f * density
        val inner = RectF(innerInset, innerInset, width - innerInset, height - innerInset)
        canvas.drawRoundRect(inner, height / 2f, height / 2f, innerPaint)
        val hlInset = 3.4f * density
        canvas.drawRoundRect(RectF(hlInset, hlInset, width - hlInset, height - hlInset),
            height / 2f, height / 2f, highlightPaint)
    }
    /** AGSL API 33+: khúc xạ/sheen nhẹ trên lớp kính, cập nhật throttled 200ms,
     *  không capture bitmap nền mỗi frame (BlurView lo backdrop thật); lỗi -> bỏ qua. */
    private fun drawAgslRefraction(canvas: Canvas) {
        if (!agslEnabled || fastScrim || scrollingFreeze || Build.VERSION.SDK_INT < 33) return
        runCatching {
            val shader = (agslShader as? RuntimeShader) ?: RuntimeShader(
                "uniform float2 iResolution; uniform float iPhase; uniform float iGlass;" +
                "half4 main(float2 c) { float x = c.x / iResolution.x;" +
                " float edge = pow(abs(x - 0.5) * 2.0, 3.0);" +
                " float wave = 0.5 + 0.5 * sin((x + iPhase) * 6.2831);" +
                " return half4(1.0, 1.0, 1.0, (edge * 0.16 + wave * 0.03) * iGlass); }"
            ).also { agslShader = it }
            val now = System.currentTimeMillis()
            if (now - lastAgslUpdate >= 200L) {
                lastAgslUpdate = now
                shader.setFloatUniform("iResolution", width.toFloat(), height.toFloat())
                shader.setFloatUniform("iPhase", (now % 4000L) / 4000f)
                shader.setFloatUniform("iGlass", 1.1f - transparency * 0.5f)
            }
            agslPaint.shader = shader
            canvas.drawPath(path, agslPaint)
        }
    }
}
