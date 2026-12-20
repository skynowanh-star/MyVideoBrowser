package com.phuc.kinox

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

/**
 * Lớp phủ điều khiển kính mờ KinoX cho chế độ Theater (luôn Dark).
 * Nằm đè WebView, mặc định GONE. Mọi callback chạy trên Main Thread
 * (touch/click của Android vốn ở UI thread).
 */
class TheaterOverlayView(context: Context) : FrameLayout(context) {

    var onExit: () -> Unit = {}
    var onTogglePlay: () -> Unit = {}
    var onSeekTo: (Double) -> Unit = {}
    var onSeekBy: (Double) -> Unit = {}
    var onRate: (Float) -> Unit = {}
    /** delta -1..1, trả về mức hiện tại 0..1 để hiện HUD */
    var onBrightness: (Float) -> Float = { 0.5f }
    var onVolume: (Float) -> Float = { 0.5f }

    private val handler = Handler(Looper.getMainLooper())
    private val accent = Color.parseColor("#38BDF8")
    private var currentTime = 0.0
    private var duration = 0.0
    private var paused = true
    private var scrubbing = false
    private var locked = false
    private var webMode = false
    private var longPressing = false
    private var introSkip = 90

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun glass(radius: Float, fill: Int = Color.argb(150, 10, 14, 22)) = GradientDrawable().apply {
        cornerRadius = radius; setColor(fill); setStroke(1, Color.argb(46, 255, 255, 255))
    }
    private fun pillBtn(text: String, size: Float = 15f, click: () -> Unit) = Button(context).apply {
        this.text = text; textSize = size; setTextColor(Color.WHITE)
        background = glass(dp(20).toFloat())
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { click(); pokeControls() }
    }

    private val titleView = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 15f; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private val playBtn: Button
    private val introBtn: Button
    private val seekBar: SeekBar
    private val timeLabel = TextView(context).apply { setTextColor(Color.WHITE); textSize = 13f }
    private val hud = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
        background = glass(dp(16).toFloat(), Color.argb(170, 10, 14, 22))
        setPadding(dp(20), dp(12), dp(20), dp(12)); visibility = View.GONE
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private val ratePill = TextView(context).apply {
        text = "2x"; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
        background = glass(dp(16).toFloat(), Color.argb(170, 10, 14, 22))
        setPadding(dp(16), dp(6), dp(16), dp(6)); visibility = View.GONE
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private val topBar: LinearLayout
    private val bottomBar: LinearLayout
    private val gestureLayer: View
    private val lockBtn: Button
    private val unlockBtn: Button
    private val webModeBtn: Button
    private val returnBtn: Button

    private val hideRunnable = Runnable { setControlsVisible(false) }
    private val hudRunnable = Runnable { hud.visibility = View.GONE }

    init {
        visibility = View.GONE
        isClickable = false // để chế độ "Hiện nút web" bấm xuyên xuống WebView

        gestureLayer = View(context).apply { isClickable = true }
        addView(gestureLayer, LayoutParams(-1, -1))

        // ---- Top bar ----
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(0f, Color.argb(120, 8, 11, 18))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        topBar.addView(pillBtn("✕", 17f) { onExit() },
            LinearLayout.LayoutParams(dp(44), dp(40)))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = dp(12); rightMargin = dp(12) })
        webModeBtn = pillBtn("Hiện nút web", 13f) { setWebMode(true) }
        topBar.addView(webModeBtn, LinearLayout.LayoutParams(-2, dp(40)).apply { rightMargin = dp(8) })
        lockBtn = pillBtn("🔒", 16f) { setLocked(true) }
        topBar.addView(lockBtn, LinearLayout.LayoutParams(dp(48), dp(40)))
        addView(topBar, LayoutParams(-1, -2, Gravity.TOP))

        // ---- Bottom bar ----
        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(0f, Color.argb(120, 8, 11, 18))
            setPadding(dp(16), dp(6), dp(16), dp(12))
        }
        seekBar = SeekBar(context).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser && duration > 0) timeLabel.text =
                        "${fmtTime(duration * p / 1000.0)} / ${fmtTime(duration)}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { scrubbing = true; handler.removeCallbacks(hideRunnable) }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    scrubbing = false
                    if (duration > 0 && sb != null) onSeekTo(duration * sb.progress / 1000.0)
                    pokeControls()
                }
            })
        }
        bottomBar.addView(seekBar, LinearLayout.LayoutParams(-1, -2))
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(timeLabel, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(pillBtn("⏪ 10s", 14f) { onSeekBy(-10.0); showHud("-10s") },
            LinearLayout.LayoutParams(-2, dp(42)).apply { rightMargin = dp(10) })
        playBtn = pillBtn("▶", 20f) { onTogglePlay() }
        row.addView(playBtn, LinearLayout.LayoutParams(dp(64), dp(48)).apply { rightMargin = dp(10) })
        row.addView(pillBtn("10s ⏩", 14f) { onSeekBy(10.0); showHud("+10s") },
            LinearLayout.LayoutParams(-2, dp(42)).apply { rightMargin = dp(10) })
        introBtn = pillBtn("⏭ +90s", 14f) { onSeekBy(introSkip.toDouble()); showHud("Nhảy Intro +${introSkip}s") }
        row.addView(introBtn, LinearLayout.LayoutParams(-2, dp(42)))
        bottomBar.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(bottomBar, LayoutParams(-1, -2, Gravity.BOTTOM))

        addView(hud, LayoutParams(-2, -2, Gravity.CENTER))
        addView(ratePill, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(72) })

        unlockBtn = pillBtn("🔒", 16f) { setLocked(false) }.apply {
            alpha = 0.55f; visibility = View.GONE }
        addView(unlockBtn, LayoutParams(dp(48), dp(44), Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(12); topMargin = dp(12) })

        returnBtn = pillBtn("Ẩn nút web ✕", 13f) { setWebMode(false) }.apply { visibility = View.GONE }
        addView(returnBtn, LayoutParams(-2, dp(40), Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(12); topMargin = dp(12) })

        setupGestures()
    }

    private fun setupGestures() {
        var scrollAccum = 0f
        var scrollSide = -1 // 0 sáng, 1 âm lượng
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!locked && !webMode) {
                    val show = topBar.visibility != View.VISIBLE
                    setControlsVisible(show)
                    if (show) pokeControls()
                }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked || webMode) return true
                if (e.x < width / 2f) { onSeekBy(-10.0); showHud("⏪ -10s") }
                else { onSeekBy(10.0); showHud("+10s ⏩") }
                pokeControls(); return true
            }
            override fun onLongPress(e: MotionEvent) {
                if (locked || webMode) return
                longPressing = true; ratePill.visibility = View.VISIBLE; onRate(2f)
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (locked || webMode || longPressing) return true
                if (abs(dy) < abs(dx)) return true // chỉ vuốt dọc
                val side = if ((e1?.x ?: e2.x) < width / 2f) 0 else 1
                if (side != scrollSide) { scrollSide = side; scrollAccum = 0f }
                scrollAccum += dy
                val step = dp(24).toFloat()
                if (abs(scrollAccum) >= step) {
                    val delta = (scrollAccum / step) * 0.05f // vuốt lên dy>0 = tăng
                    scrollAccum = 0f
                    if (side == 0) showHud("☀ Độ sáng ${(onBrightness(delta) * 100).toInt()}%")
                    else showHud("🔊 Âm lượng ${(onVolume(delta) * 100).toInt()}%")
                }
                return true
            }
        })
        gestureLayer.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (longPressing) {
                    longPressing = false; ratePill.visibility = View.GONE; onRate(1f)
                }
                scrollAccum = 0f; scrollSide = -1
            }
            detector.onTouchEvent(ev)
            true // luôn nuốt chạm để không lọt xuống web (trừ webMode: layer GONE)
        }
    }

    private fun setControlsVisible(show: Boolean) {
        val v = if (show && !locked && !webMode) View.VISIBLE else View.GONE
        topBar.visibility = v; bottomBar.visibility = v
    }
    private fun pokeControls() {
        if (locked || webMode) return
        setControlsVisible(true)
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, 3500)
    }
    private fun showHud(text: String) {
        hud.text = text; hud.visibility = View.VISIBLE
        handler.removeCallbacks(hudRunnable)
        handler.postDelayed(hudRunnable, 900)
    }
    private fun setLocked(v: Boolean) {
        locked = v
        unlockBtn.visibility = if (v) View.VISIBLE else View.GONE
        if (v) { handler.removeCallbacks(hideRunnable); setControlsVisible(false) }
        else pokeControls()
    }
    private fun setWebMode(v: Boolean) {
        webMode = v
        gestureLayer.visibility = if (v) View.GONE else View.VISIBLE
        returnBtn.visibility = if (v) View.VISIBLE else View.GONE
        if (v) { handler.removeCallbacks(hideRunnable); setControlsVisible(false) }
        else pokeControls()
    }

    fun show(title: String, introSkipSeconds: Int) {
        introSkip = introSkipSeconds
        introBtn.text = "⏭ +${introSkip}s"
        titleView.text = title
        locked = false; webMode = false; longPressing = false
        unlockBtn.visibility = View.GONE; returnBtn.visibility = View.GONE
        ratePill.visibility = View.GONE
        gestureLayer.visibility = View.VISIBLE
        visibility = View.VISIBLE
        pokeControls()
    }
    fun hide() {
        handler.removeCallbacks(hideRunnable); handler.removeCallbacks(hudRunnable)
        if (longPressing) { longPressing = false; onRate(1f) }
        visibility = View.GONE
    }
    fun update(time: Double, dur: Double, isPaused: Boolean) {
        currentTime = time; if (dur > 0) duration = dur; paused = isPaused
        playBtn.text = if (paused) "▶" else "⏸"
        if (!scrubbing) {
            if (duration > 0) seekBar.progress = (currentTime * 1000 / duration).toInt().coerceIn(0, 1000)
            timeLabel.text = "${fmtTime(currentTime)} / ${fmtTime(duration)}"
        }
    }
}
