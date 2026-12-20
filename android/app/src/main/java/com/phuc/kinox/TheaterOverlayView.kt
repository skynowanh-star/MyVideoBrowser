package com.phuc.kinox

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Lớp phủ trình phát kính mờ KinoX (luôn Dark), đồng bộ thẩm mỹ iOS:
 * icon vector trắng, gradient scrim, cụm điều khiển căn giữa màn hình.
 * Dùng chung cho Theater (WebView) và PlayerActivity (ExoPlayer).
 * Mặc định GONE. Mọi callback chạy trên Main Thread.
 */
class TheaterOverlayView(context: Context) : FrameLayout(context) {

    var onExit: () -> Unit = {}
    var onTogglePlay: () -> Unit = {}
    var onSeekTo: (Double) -> Unit = {}
    var onSeekBy: (Double) -> Unit = {}
    var onRate: (Float) -> Unit = {}
    /** true = Lấp đầy (cover), false = Vừa (contain) */
    var onAspect: (Boolean) -> Unit = {}
    /** delta -1..1, trả về mức hiện tại 0..1 để hiện HUD */
    var onBrightness: (Float) -> Float = { 0.5f }
    var onVolume: (Float) -> Float = { 0.5f }
    /** PlayerActivity: nút phụ (menu) thay cho chạm-xuyên-web của Theater. */
    var onAuxButton: (() -> Unit)? = null
    var longPressRate = 2f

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
    private var fillMode = false
    private val rates = floatArrayOf(1f, 1.25f, 1.5f, 2f)
    private var rateIndex = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun circleBtn(iconRes: Int, sizeDp: Int, iconDp: Int, desc: String, click: () -> Unit) =
        ImageButton(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp((sizeDp - iconDp) / 2), dp((sizeDp - iconDp) / 2),
                dp((sizeDp - iconDp) / 2), dp((sizeDp - iconDp) / 2))
            setBackgroundResource(R.drawable.bg_glass_circle)
            contentDescription = desc
            setOnClickListener { click(); pokeControls() }
        }

    private fun pill(text: String, iconRes: Int = 0, click: () -> Unit) = TextView(context).apply {
        this.text = text; textSize = 12f; setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setBackgroundResource(R.drawable.bg_glass_pill)
        setPadding(dp(12), 0, dp(12), 0)
        if (iconRes != 0) {
            setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
            compoundDrawablePadding = dp(4)
        }
        isClickable = true
        setOnClickListener { click(); pokeControls() }
    }

    private fun glass(radiusDp: Int) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.argb(170, 10, 14, 22))
        setStroke(1, Color.argb(46, 255, 255, 255))
    }

    private val titleView = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 15f; maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val playBtn: ImageButton
    private val introPill: TextView
    private val ratePillBtn: TextView
    private val aspectPill: TextView
    private val seekBar: SeekBar
    private val timeLabel = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 13f
        typeface = Typeface.MONOSPACE
        fontFeatureSettings = "tnum"
    }
    private val hud = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
        background = glass(16)
        setPadding(dp(20), dp(12), dp(20), dp(12)); visibility = View.GONE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val boostPill = TextView(context).apply {
        text = "2x"; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
        background = glass(16)
        setPadding(dp(16), dp(6), dp(16), dp(6)); visibility = View.GONE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val topScrim: View
    private val bottomScrim: View
    private val topBar: LinearLayout
    private val centerControls: LinearLayout
    private val bottomBar: LinearLayout
    private val gestureLayer: View
    private val unlockBtn: ImageButton
    private val webBtn: ImageButton
    private val returnBtn: ImageButton

    private val hideRunnable = Runnable { setControlsVisible(false) }
    private val hudRunnable = Runnable { hud.visibility = View.GONE }

    init {
        visibility = View.GONE
        isClickable = false // để chế độ chạm-xuyên-web bấm xuống WebView

        gestureLayer = View(context).apply { isClickable = true }
        addView(gestureLayer, LayoutParams(-1, -1))

        // ---- Gradient scrim trên/dưới ----
        topScrim = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#CC000000"), Color.TRANSPARENT))
            isClickable = false
        }
        addView(topScrim, LayoutParams(-1, dp(96), Gravity.TOP))
        bottomScrim = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#CC000000")))
            isClickable = false
        }
        addView(bottomScrim, LayoutParams(-1, dp(120), Gravity.BOTTOM))

        // ---- Top bar ----
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(20), 0)
        }
        topBar.addView(circleBtn(R.drawable.ic_player_close, 38, 20, "Thoát") { onExit() },
            LinearLayout.LayoutParams(dp(38), dp(38)))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = dp(12); rightMargin = dp(12) })
        topBar.addView(circleBtn(R.drawable.ic_player_lock, 38, 20, "Khóa cảm ứng") { setLocked(true) },
            LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(10) })
        webBtn = circleBtn(R.drawable.ic_player_web, 38, 20, "Chạm web") {
            val aux = onAuxButton
            if (aux != null) aux() else setWebMode(true)
        }
        topBar.addView(webBtn, LinearLayout.LayoutParams(dp(38), dp(38)))
        addView(topBar, LayoutParams(-1, -2, Gravity.TOP))

        // ---- Cụm điều khiển căn giữa màn hình ----
        centerControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        centerControls.addView(
            circleBtn(R.drawable.ic_player_replay_10, 52, 28, "Tua lùi 10 giây") {
                onSeekBy(-10.0); showHud("-10s") },
            LinearLayout.LayoutParams(dp(52), dp(52)).apply { rightMargin = dp(40) })
        playBtn = circleBtn(R.drawable.ic_player_pause, 68, 34, "Phát/Tạm dừng") { onTogglePlay() }
        centerControls.addView(playBtn, LinearLayout.LayoutParams(dp(68), dp(68)).apply { rightMargin = dp(40) })
        centerControls.addView(
            circleBtn(R.drawable.ic_player_forward_10, 52, 28, "Tua tới 10 giây") {
                onSeekBy(10.0); showHud("+10s") },
            LinearLayout.LayoutParams(dp(52), dp(52)))
        addView(centerControls, LayoutParams(-2, -2, Gravity.CENTER))

        // ---- Bottom bar ----
        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(16))
        }
        seekBar = SeekBar(context).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList =
                android.content.res.ColorStateList.valueOf(Color.parseColor("#4DFFFFFF"))
            thumb = context.getDrawable(R.drawable.ic_seek_thumb)
            splitTrack = false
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
        ratePillBtn = pill("1.0x") {
            rateIndex = (rateIndex + 1) % rates.size
            val r = rates[rateIndex]
            ratePillBtn.text = if (r == 1f) "1.0x" else "${r}x"
            onRate(r); showHud("Tốc độ ${ratePillBtn.text}")
        }
        row.addView(ratePillBtn, LinearLayout.LayoutParams(-2, dp(32)).apply { rightMargin = dp(8) })
        introPill = pill("+90s", R.drawable.ic_player_skip_intro) {
            onSeekBy(introSkip.toDouble()); showHud("Nhảy Intro +${introSkip}s") }
        row.addView(introPill, LinearLayout.LayoutParams(-2, dp(32)).apply { rightMargin = dp(8) })
        aspectPill = pill("Vừa", R.drawable.ic_player_aspect) {
            fillMode = !fillMode
            aspectPill.text = if (fillMode) "Lấp đầy" else "Vừa"
            onAspect(fillMode)
        }
        row.addView(aspectPill, LinearLayout.LayoutParams(-2, dp(32)))
        bottomBar.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        addView(bottomBar, LayoutParams(-1, -2, Gravity.BOTTOM))

        addView(hud, LayoutParams(-2, -2, Gravity.CENTER).apply { bottomMargin = dp(120) })
        addView(boostPill, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(72) })

        unlockBtn = circleBtn(R.drawable.ic_player_unlock, 38, 20, "Mở khóa") {}.apply {
            alpha = 0.55f; visibility = View.GONE
            setOnClickListener { setLocked(false) }
        }
        addView(unlockBtn, LayoutParams(dp(38), dp(38), Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(20); topMargin = dp(16) })

        returnBtn = circleBtn(R.drawable.ic_player_web, 38, 20, "Ẩn nút web") {}.apply {
            visibility = View.GONE
            setBackgroundResource(R.drawable.bg_glass_circle_active)
            setOnClickListener { setWebMode(false) }
        }
        addView(returnBtn, LayoutParams(dp(38), dp(38), Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(20); topMargin = dp(16) })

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
                if (e.x < width / 2f) { onSeekBy(-10.0); showHud("-10s") }
                else { onSeekBy(10.0); showHud("+10s") }
                pokeControls(); return true
            }
            override fun onLongPress(e: MotionEvent) {
                if (locked || webMode) return
                longPressing = true
                boostPill.text = "${longPressRate}x"
                boostPill.visibility = View.VISIBLE
                onRate(longPressRate)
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
                    if (side == 0) showHud("Độ sáng ${(onBrightness(delta) * 100).toInt()}%")
                    else showHud("Âm lượng ${(onVolume(delta) * 100).toInt()}%")
                }
                return true
            }
        })
        gestureLayer.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (longPressing) {
                    longPressing = false; boostPill.visibility = View.GONE
                    onRate(rates[rateIndex])
                }
                scrollAccum = 0f; scrollSide = -1
            }
            detector.onTouchEvent(ev)
            true // luôn nuốt chạm để không lọt xuống web (trừ webMode: layer GONE)
        }
    }

    private fun setControlsVisible(show: Boolean) {
        val v = if (show && !locked && !webMode) View.VISIBLE else View.GONE
        topBar.visibility = v; bottomBar.visibility = v; centerControls.visibility = v
        topScrim.visibility = v; bottomScrim.visibility = v
    }
    private fun pokeControls() {
        if (locked || webMode) return
        setControlsVisible(true)
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, 3500)
    }
    fun showHud(text: String) {
        hud.text = text; hud.visibility = View.VISIBLE
        handler.removeCallbacks(hudRunnable)
        handler.postDelayed(hudRunnable, 900)
    }
    fun setLocked(v: Boolean) {
        locked = v
        unlockBtn.visibility = if (v) View.VISIBLE else View.GONE
        if (v) { handler.removeCallbacks(hideRunnable); setControlsVisible(false) }
        else pokeControls()
    }
    private fun setWebMode(v: Boolean) {
        webMode = v
        gestureLayer.visibility = if (v) View.GONE else View.VISIBLE
        returnBtn.visibility = if (v) View.VISIBLE else View.GONE
        if (v) {
            handler.removeCallbacks(hideRunnable); setControlsVisible(false)
            Toast.makeText(context, "Chạm web: chỉnh phụ đề/chất lượng", Toast.LENGTH_SHORT).show()
        } else pokeControls()
    }

    fun show(title: String, introSkipSeconds: Int) {
        introSkip = introSkipSeconds
        introPill.text = "+${introSkip}s"
        titleView.text = title
        locked = false; webMode = false; longPressing = false
        fillMode = false; aspectPill.text = "Vừa"
        rateIndex = 0; ratePillBtn.text = "1.0x"
        unlockBtn.visibility = View.GONE; returnBtn.visibility = View.GONE
        boostPill.visibility = View.GONE
        gestureLayer.visibility = View.VISIBLE
        visibility = View.VISIBLE
        pokeControls()
    }
    fun hide() {
        handler.removeCallbacks(hideRunnable); handler.removeCallbacks(hudRunnable)
        if (longPressing) { longPressing = false; onRate(rates[rateIndex]) }
        visibility = View.GONE
    }
    fun update(time: Double, dur: Double, isPaused: Boolean) {
        currentTime = time; if (dur > 0) duration = dur; paused = isPaused
        playBtn.setImageResource(if (paused) R.drawable.ic_player_play else R.drawable.ic_player_pause)
        if (!scrubbing) {
            if (duration > 0) seekBar.progress = (currentTime * 1000 / duration).toInt().coerceIn(0, 1000)
            timeLabel.text = "${fmtTime(currentTime)} / ${fmtTime(duration)}"
        }
    }
}
