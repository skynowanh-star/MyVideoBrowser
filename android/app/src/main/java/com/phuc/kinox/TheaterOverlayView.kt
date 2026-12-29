package com.phuc.kinox

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Trình phát kính mờ KinoX dùng chung Theater (WebView) và PlayerActivity
 * (ExoPlayer), theo bố cục iOS QA11: cụm kính rời, thanh tua và tác vụ riêng,
 * menu cuộn có giới hạn. Luôn Dark, icon vector trắng.
 */
class TheaterOverlayView(context: Context) : FrameLayout(context) {

    var onExit: () -> Unit = {}
    var onControlsHidden: () -> Unit = {}
    var onTogglePlay: () -> Unit = {}
    var onPauseRequest: () -> Unit = {}
    var onSeekTo: (Double) -> Unit = {}
    var onSeekBy: (Double) -> Unit = {}
    var onRate: (Float) -> Unit = {}
    var onAspect: (Boolean) -> Unit = {}
    var onPip: () -> Unit = {}
    var onRotate: () -> Unit = {}
    var onRepeat: (Boolean) -> Unit = {}
    var onBrightness: (Float) -> Float = { 0.5f }
    var onVolume: (Float) -> Float = { 0.5f }
    /** PlayerActivity đặt callback riêng cho nút web; null = chạm xuyên web. */
    var onWebButton: (() -> Unit)? = null
    var onNextEpisode: (() -> Unit)? = null
    var onDownload: (() -> Unit)? = null
    private var nextEpisodeAvailable = false
    var longPressRate: Float
        get() = Prefs.holdSpeed
        set(v) { Prefs.holdSpeed = v }

    private val handler = Handler(Looper.getMainLooper())
    private val accent = Color.parseColor("#38BDF8")
    private var currentTime = 0.0
    private var duration = 0.0
    private var paused = true
    private var renderedPaused: Boolean? = null
    private var scrubbing = false
    private var locked = false
    private var webMode = false
    private var longPressing = false
    private var introSkip = 90
    private var fillMode = false
    private var repeating = false
    private val rates = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
    private var rateIndex = 1
    private var sleepTimer: CountDownTimer? = null
    private var sleepMinutes = 0
    private var sleepRemainingMs = 0L

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun fmtRate(r: Float) = if (r == r.toInt().toFloat()) "${r.toInt()}x" else "${r}x"

    private fun circleBtn(iconRes: Int, sizeDp: Int, iconDp: Int, desc: String,
                          standalone: Boolean = true, click: () -> Unit) =
        ImageButton(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val p = dp((sizeDp - iconDp) / 2)
            setPadding(p, p, p, p)
            background = if (standalone) liquidGlass(context, sizeDp / 2, GlassStyle.LENS, clickable = true)
                else glassTouch(context)
            contentDescription = desc
            setOnClickListener { click(); pokeControls() }
        }

    private fun glass(radiusDp: Int, color: Int = Color.parseColor("#66141820")) =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#33FFFFFF"))
        }

    private val playBtn: ImageButton
    private val introPill: TextView
    private val nextPill: TextView
    private val pillRow: LinearLayout
    private val seekBar: SeekBar
    private val currentLabel = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.MONOSPACE
        fontFeatureSettings = "tnum"; text = "0:00"
    }
    private val totalLabel = TextView(context).apply {
        setTextColor(Color.parseColor("#B3FFFFFF")); textSize = 13f
        typeface = Typeface.MONOSPACE; fontFeatureSettings = "tnum"; text = "0:00"
    }
    private val hud = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER; maxLines = 3
        ellipsize = android.text.TextUtils.TruncateAt.END
        background = glass(16); setPadding(dp(20), dp(12), dp(20), dp(12))
        visibility = View.GONE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val boostPill = TextView(context).apply {
        text = "2x"; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
        background = glass(16); setPadding(dp(16), dp(6), dp(16), dp(6))
        visibility = View.GONE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val topScrim: View
    private val bottomScrim: View
    private val topBar: LinearLayout
    private val centerControls: LinearLayout
    private val bottomBar: LinearLayout
    private val seekPill: LinearLayout
    private val secondaryBar: LinearLayout
    private var wideChrome: Boolean? = null
    private val gestureLayer: View
    private val unlockBtn: ImageButton
    private val webBtn: ImageButton
    private val repeatBtn: ImageButton
    private val returnBtn: ImageButton
    private val menuScrim: View
    private val menuPanel: LinearLayout
    private lateinit var menuScroll: ScrollView
    private val titleLabel = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 15f; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        visibility = View.GONE
        setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), 0xB0000000.toInt())
    }
    private lateinit var speedTopLabel: TextView
    private lateinit var replayNum: TextView
    private lateinit var forwardNum: TextView
    private val menuLabels = mutableMapOf<String, TextView>()

    private val hideRunnable = Runnable { setControlsVisible(false) }
    private val hudRunnable = Runnable { hud.visibility = View.GONE }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        requestLayout(); invalidate()
    }

    init {
        Prefs.init(context)
        visibility = View.GONE
        isClickable = false // để chế độ chạm-xuyên-web bấm xuống WebView

        gestureLayer = View(context).apply { isClickable = true }
        addView(gestureLayer, LayoutParams(-1, -1))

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

        // Close, title and right-side controls are separate, not nested
        // circles inside one full-width translucent strip.
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        topBar.addView(circleBtn(R.drawable.ic_player_close, 44, 22, "Thoát") { onExit() },
            LinearLayout.LayoutParams(dp(44), dp(44)))
        val titleSpace = FrameLayout(context).apply {
            addView(titleLabel, LayoutParams(-1, -2, Gravity.CENTER_VERTICAL).apply {
                leftMargin = dp(8); rightMargin = dp(8)
            })
        }
        topBar.addView(titleSpace, LinearLayout.LayoutParams(0, -1, 1f))
        val upperActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = liquidGlass(context, 24)
            setPadding(dp(3), 0, dp(3), 0)
        }
        upperActions.addView(circleBtn(R.drawable.ic_player_pip, 44, 22, "Ghim PiP", false) { onPip() },
            LinearLayout.LayoutParams(dp(44), dp(44)))
        upperActions.addView(circleBtn(R.drawable.ic_player_rotate, 44, 22, "Xoay", false) { onRotate() },
            LinearLayout.LayoutParams(dp(44), dp(44)))
        upperActions.addView(circleBtn(R.drawable.ic_player_aspect, 44, 22, "Tỷ lệ", false) { toggleAspect() },
            LinearLayout.LayoutParams(dp(44), dp(44)))
        upperActions.addView(circleBtn(R.drawable.ic_player_more, 44, 22, "Menu", false) { toggleMenu() },
            LinearLayout.LayoutParams(dp(44), dp(44)))
        topBar.addView(upperActions, LinearLayout.LayoutParams(-2, dp(48)))
        addView(topBar, LayoutParams(-1, dp(48), Gravity.TOP).apply {
            leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(12) })

        // ---- Center controls căn giữa tuyệt đối ----
        centerControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        val replay = seekCircle(R.drawable.ic_player_replay_10, "Tua lùi") {
            val s = Prefs.seekSeconds; onSeekBy(-s.toDouble()); showHud("-${s}s") }
        replayNum = replay.second
        centerControls.addView(replay.first,
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(22) })
        playBtn = circleBtn(R.drawable.ic_player_pause, 66, 34, "Phát/Tạm dừng") { onTogglePlay() }
        centerControls.addView(playBtn,
            LinearLayout.LayoutParams(dp(66), dp(66)).apply { rightMargin = dp(22) })
        val forward = seekCircle(R.drawable.ic_player_forward_10, "Tua tới") {
            val s = Prefs.seekSeconds; onSeekBy(s.toDouble()); showHud("+${s}s") }
        forwardNum = forward.second
        centerControls.addView(forward.first, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(centerControls, LayoutParams(-2, -2, Gravity.CENTER))

        // Separate seek and playback actions. On narrow screens the actions
        // sit above the full-width seek capsule so all callbacks stay reachable.
        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        seekPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = liquidGlass(context, 24)
            setPadding(dp(12), 0, dp(12), 0)
        }
        secondaryBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = liquidGlass(context, 24)
            setPadding(dp(3), 0, dp(3), 0)
        }
        seekPill.addView(currentLabel, LinearLayout.LayoutParams(-2, -2))
        seekBar = SeekBar(context).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList =
                android.content.res.ColorStateList.valueOf(Color.parseColor("#4DFFFFFF"))
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.WHITE)
                setSize(dp(14), dp(14))
            }
            thumbOffset = dp(7)
            splitTrack = false
            setPadding(dp(10), 0, dp(10), 0)
            minimumHeight = dp(44)
            contentDescription = "Tua video"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser && duration > 0) currentLabel.text = fmtTime(duration * p / 1000.0)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    scrubbing = true; handler.removeCallbacks(hideRunnable) }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    scrubbing = false
                    if (duration > 0 && sb != null) onSeekTo(duration * sb.progress / 1000.0)
                    pokeControls()
                }
            })
        }
        seekPill.addView(seekBar, LinearLayout.LayoutParams(0, dp(44), 1f))
        seekPill.addView(totalLabel, LinearLayout.LayoutParams(-2, -2))
        speedTopLabel = TextView(context).apply {
            text = "1x"; textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = glassTouch(context)
            isClickable = true; isFocusable = true; contentDescription = "Tốc độ phát"
            setOnClickListener { cycleRate(); pokeControls() }
        }
        secondaryBar.addView(speedTopLabel, LinearLayout.LayoutParams(dp(48), dp(44)))
        repeatBtn = circleBtn(R.drawable.ic_player_repeat, 44, 22, "Lặp lại", false) { toggleRepeat() }
        secondaryBar.addView(repeatBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        webBtn = circleBtn(R.drawable.ic_player_web, 44, 22, "Chạm xuyên web", false) {
            val cb = onWebButton
            if (cb != null) cb() else setWebMode(true)
        }
        secondaryBar.addView(webBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        addView(bottomBar, LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(12) })

        // ---- Pill Nhảy Intro nổi trên phải thanh đáy ----
        introPill = TextView(context).apply {
            text = "+90s"; textSize = 13f; setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = liquidGlass(context, 24, clickable = true)
            setPadding(dp(14), 0, dp(14), 0)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_player_skip_intro, 0, 0, 0)
            compoundDrawablePadding = dp(5)
            isClickable = true
            setOnClickListener {
                updateIntroSkip(); onSeekBy(introSkip.toDouble()); showHud("Nhảy Intro +${introSkip}s"); pokeControls() }
        }
        nextPill = TextView(context).apply {
            text = "Tập sau"; textSize = 13f; setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = liquidGlass(context, 24, clickable = true)
            setPadding(dp(14), 0, dp(14), 0)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_player_next, 0, 0, 0)
            compoundDrawablePadding = dp(5)
            isClickable = true; visibility = View.GONE
            setOnClickListener { onNextEpisode?.invoke(); pokeControls() }
        }
        pillRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        pillRow.addView(nextPill, LinearLayout.LayoutParams(-2, dp(44)).apply { rightMargin = dp(10) })
        pillRow.addView(introPill, LinearLayout.LayoutParams(-2, dp(44)))
        addView(pillRow, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(16); bottomMargin = dp(12 + 48 + 12) })

        addView(hud, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(72); leftMargin = dp(24); rightMargin = dp(24) })
        addView(boostPill, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(72) })

        // ---- Menu "..." ----
        menuScrim = View(context).apply {
            visibility = View.GONE; isClickable = true
            setOnClickListener { closeMenu(); pokeControls() }
        }
        addView(menuScrim, LayoutParams(-1, -1))
        menuPanel = buildMenu()
        menuPanel.visibility = View.VISIBLE
        menuScroll = ScrollView(context).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
            background = liquidGlass(context, 22, GlassStyle.REGULAR)
            clipToOutline = true
            addView(menuPanel, LayoutParams(-1, -2))
        }
        // The measured bottom inset is updated for narrow/wide controls.
        addView(menuScroll, LayoutParams(dp(240), -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(68); rightMargin = dp(16); bottomMargin = dp(124) })

        unlockBtn = circleBtn(R.drawable.ic_player_unlock, 48, 22, "Mở khóa") {}.apply {
            visibility = View.GONE
            setOnClickListener { setLocked(false) }
        }
        addView(unlockBtn, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(16); topMargin = dp(12) })

        returnBtn = circleBtn(R.drawable.ic_player_web, 48, 22, "Ẩn nút web") {}.apply {
            visibility = View.GONE
            background = liquidGlass(context, 24, GlassStyle.LENS, clickable = true, selected = true)
            setOnClickListener { setWebMode(false) }
        }
        addView(returnBtn, LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(16); bottomMargin = dp(12) })

        setupGestures()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = View.MeasureSpec.getSize(widthMeasureSpec)
        val h = View.MeasureSpec.getSize(heightMeasureSpec)
        val wide = w >= dp(520) || (w > h && w >= dp(440))
        if (wideChrome != wide) {
            wideChrome = wide
            bottomBar.removeAllViews()
            bottomBar.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (wide) {
                bottomBar.addView(seekPill, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
                bottomBar.addView(secondaryBar, LinearLayout.LayoutParams(-2, dp(48)))
            } else {
                bottomBar.addView(secondaryBar, LinearLayout.LayoutParams(-2, dp(48)).apply { bottomMargin = dp(8) })
                bottomBar.addView(seekPill, LinearLayout.LayoutParams(-1, dp(48)))
            }
            val bottomHeight = if (wide) 48 else 104
            (pillRow.layoutParams as LayoutParams).bottomMargin = dp(12 + bottomHeight + 12)
            // Keep the menu above seek and Intro/Next even on short screens.
            (menuScroll.layoutParams as LayoutParams).bottomMargin = dp(12 + bottomHeight + 12 + 44 + 8)
        }
        titleLabel.visibility = if (w >= dp(420) && titleLabel.text.isNotBlank()) View.VISIBLE else View.GONE
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun seekCircle(iconRes: Int, desc: String, click: () -> Unit): Pair<FrameLayout, TextView> {
        val box = FrameLayout(context).apply {
            background = liquidGlass(context, 24, GlassStyle.LENS, clickable = true)
            isClickable = true; isFocusable = true; contentDescription = desc
            setOnClickListener { click(); pokeControls() }
        }
        box.addView(ImageView(context).apply {
            setImageResource(iconRes); scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-1, -1))
        val num = TextView(context).apply {
            text = Prefs.seekSeconds.toString(); textSize = 11f; setTextColor(Color.WHITE)
            includeFontPadding = false; maxLines = 1
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        box.addView(num, LayoutParams(-1, -2, Gravity.CENTER))
        return box to num
    }

    private fun menuRow(key: String, iconRes: Int, label: String, click: () -> Unit): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8)); minimumHeight = dp(48)
            isClickable = true; isFocusable = true; background = glassTouch(context, 12)
            setOnClickListener { click() }
        }
        row.addView(ImageView(context).apply {
            setImageResource(iconRes); scaleType = ImageView.ScaleType.CENTER_INSIDE
        }, LinearLayout.LayoutParams(dp(21), dp(21)).apply { rightMargin = dp(13) })
        val tv = TextView(context).apply {
            text = label; textSize = 14f; setTextColor(Color.WHITE); maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        menuLabels[key] = tv
        row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun buildMenu(): LinearLayout {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            isClickable = true
        }
        panel.addView(menuRow("lock", R.drawable.ic_player_lock, "Khóa cảm ứng") {
            closeMenu(); setLocked(true) }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(menuRow("timer", R.drawable.ic_player_timer, "Hẹn giờ tắt") {
            cycleSleepTimer() }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(menuRow("rate", R.drawable.ic_player_speed, "Tốc độ phát · 1x") {
            cycleRate() }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(menuRow("gesture", R.drawable.ic_player_gesture, "Cử chỉ vuốt · Bật") {
            Prefs.swipeGestures = !Prefs.swipeGestures; refreshMenuLabels(); pokeControls() },
            LinearLayout.LayoutParams(-1, -2))
        panel.addView(menuRow("hold", R.drawable.ic_player_hold, "Tốc độ nhấn giữ (2x)") {
            val opts = floatArrayOf(1.5f, 2f, 2.5f, 3f)
            val i = opts.indexOfFirst { it == Prefs.holdSpeed }.let { if (it < 0) 1 else it }
            Prefs.holdSpeed = opts[(i + 1) % opts.size]
            refreshMenuLabels(); pokeControls() }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(menuRow("seek", R.drawable.ic_player_seek, "Thời gian tua (10s)") {
            val opts = intArrayOf(5, 10, 15, 30)
            val i = opts.indexOf(Prefs.seekSeconds).let { if (it < 0) 1 else it }
            Prefs.seekSeconds = opts[(i + 1) % opts.size]
            replayNum.text = Prefs.seekSeconds.toString()
            forwardNum.text = Prefs.seekSeconds.toString()
            refreshMenuLabels(); pokeControls() }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(menuRow("download", R.drawable.ic_menu_download, "Tải phim về máy") {
            closeMenu()
            val cb = onDownload
            if (cb != null) cb() else Toast.makeText(context, "Chưa bắt được link tải", Toast.LENGTH_SHORT).show()
            pokeControls() }, LinearLayout.LayoutParams(-1, -2))
        return panel
    }

    private fun refreshMenuLabels() {
        menuLabels["timer"]?.text = when {
            sleepMinutes <= 0 -> "Hẹn giờ tắt"
            sleepRemainingMs > 0 -> "Hẹn giờ tắt · còn ${fmtTime(sleepRemainingMs / 1000.0)}"
            else -> "Hẹn giờ tắt · ${sleepMinutes} phút"
        }
        menuLabels["rate"]?.text = "Tốc độ phát · ${fmtRate(rates[rateIndex])}"
        menuLabels["gesture"]?.text = "Cử chỉ vuốt · ${if (Prefs.swipeGestures) "Bật" else "Tắt"}"
        menuLabels["hold"]?.text = "Tốc độ nhấn giữ (${fmtRate(Prefs.holdSpeed)})"
        menuLabels["seek"]?.text = "Thời gian tua (${Prefs.seekSeconds}s)"
    }

    private fun toggleMenu() {
        if (menuScroll.visibility == View.VISIBLE) closeMenu()
        else {
            refreshMenuLabels()
            menuScrim.visibility = View.VISIBLE
            menuScroll.visibility = View.VISIBLE
            handler.removeCallbacks(hideRunnable) // giữ controls khi menu mở
        }
    }
    private fun closeMenu() {
        menuScroll.visibility = View.GONE
        menuScrim.visibility = View.GONE
        onControlsHidden()
    }

    private fun cycleRate() {
        rateIndex = (rateIndex + 1) % rates.size
        applyRate()
        showHud("Tốc độ ${fmtRate(rates[rateIndex])}")
    }
    private fun applyRate() {
        speedTopLabel.text = fmtRate(rates[rateIndex])
        refreshMenuLabels()
        onRate(rates[rateIndex])
    }
    private fun toggleAspect() {
        fillMode = !fillMode
        onAspect(fillMode)
        showHud(if (fillMode) "Tỷ lệ: Lấp đầy" else "Tỷ lệ: Vừa")
    }
    private fun toggleRepeat() {
        repeating = !repeating
        repeatBtn.background = if (repeating) liquidGlass(context, 22, clickable = true, selected = true)
            else glassTouch(context)
        repeatBtn.setColorFilter(if (repeating) accent else Color.WHITE)
        onRepeat(repeating)
        showHud(if (repeating) "Lặp lại: Bật" else "Lặp lại: Tắt")
    }

    private fun cycleSleepTimer() {
        val opts = intArrayOf(0, 15, 30, 45, 60)
        val i = opts.indexOf(sleepMinutes).let { if (it < 0) 0 else it }
        sleepMinutes = opts[(i + 1) % opts.size]
        sleepTimer?.cancel(); sleepTimer = null; sleepRemainingMs = 0
        if (sleepMinutes > 0) {
            val total = sleepMinutes * 60_000L
            sleepRemainingMs = total
            sleepTimer = object : CountDownTimer(total, 1000) {
                override fun onTick(ms: Long) {
                    sleepRemainingMs = ms
                    if (menuScroll.visibility == View.VISIBLE) refreshMenuLabels()
                }
                override fun onFinish() {
                    sleepMinutes = 0; sleepRemainingMs = 0; sleepTimer = null
                    if (!paused) onPauseRequest()
                    Toast.makeText(context, "Đã tạm dừng theo hẹn giờ", Toast.LENGTH_LONG).show()
                    refreshMenuLabels()
                }
            }.start()
            showHud("Hẹn giờ tắt: $sleepMinutes phút")
        } else showHud("Hẹn giờ tắt: Tắt")
        refreshMenuLabels(); pokeControls()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Title chỉ hiện ngang và có chữ; dọc ẩn để cụm nút không chật.
        titleLabel.visibility = if (w > h && titleLabel.text.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun setupGestures() {
        var scrollAccum = 0f
        var scrollSide = -1
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!locked && !webMode) {
                    if (menuScroll.visibility == View.VISIBLE) { closeMenu(); pokeControls() }
                    else {
                        val show = topBar.visibility != View.VISIBLE
                        setControlsVisible(show)
                        if (show) pokeControls()
                    }
                }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked || webMode) return true
                val s = Prefs.seekSeconds
                if (e.x < width / 2f) { onSeekBy(-s.toDouble()); showHud("-${s}s") }
                else { onSeekBy(s.toDouble()); showHud("+${s}s") }
                pokeControls(); return true
            }
            override fun onLongPress(e: MotionEvent) {
                if (locked || webMode) return
                longPressing = true
                boostPill.text = fmtRate(Prefs.holdSpeed)
                boostPill.visibility = View.VISIBLE
                onRate(Prefs.holdSpeed)
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (locked || webMode || longPressing || !Prefs.swipeGestures) return true
                if (abs(dy) < abs(dx)) return true
                val side = if ((e1?.x ?: e2.x) < width / 2f) 0 else 1
                if (side != scrollSide) { scrollSide = side; scrollAccum = 0f }
                scrollAccum += dy
                val step = dp(24).toFloat()
                if (abs(scrollAccum) >= step) {
                    val delta = (scrollAccum / step) * 0.05f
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
            true
        }
    }

    private fun setControlsVisible(show: Boolean) {
        val v = if (show && !locked && !webMode) View.VISIBLE else View.GONE
        topBar.visibility = v; bottomBar.visibility = v; centerControls.visibility = v
        pillRow.visibility = v
        refreshNextPill()
        topScrim.visibility = v; bottomScrim.visibility = v
        if (v == View.GONE) closeMenu()
    }
    private fun pokeControls() {
        if (locked || webMode) return
        setControlsVisible(true)
        handler.removeCallbacks(hideRunnable)
        if (menuScroll.visibility != View.VISIBLE)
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
        if (v) { handler.removeCallbacks(hideRunnable); closeMenu(); setControlsVisible(false) }
        else pokeControls()
    }
    private fun setWebMode(v: Boolean) {
        webMode = v
        gestureLayer.visibility = if (v) View.GONE else View.VISIBLE
        returnBtn.visibility = if (v) View.VISIBLE else View.GONE
        webBtn.background = if (v) liquidGlass(context, 22, clickable = true, selected = true)
            else glassTouch(context)
        if (v) {
            handler.removeCallbacks(hideRunnable); closeMenu(); setControlsVisible(false)
            Toast.makeText(context, "Chạm web: chỉnh phụ đề/chất lượng", Toast.LENGTH_SHORT).show()
        } else pokeControls()
    }

    fun updateIntroSkip() {
        val vip = com.phuc.kinox.license.LicenseManager.tryGetInstance()?.hasIntroSkip() == true
        val seconds = com.phuc.kinox.license.KinoXVipGate.effectiveIntroSkipSeconds(Prefs.introSkip, vip)
        if (introSkip != seconds) {
            introSkip = seconds
            introPill.text = "+${introSkip}s"
        }
    }

    fun show(title: String, introSkipSeconds: Int) {
        titleLabel.text = title
        titleLabel.visibility =
            if (width > height && title.isNotBlank()) View.VISIBLE else View.GONE
        // Theater (onWebButton == null): nút chạm xuyên web. ExoPlayer đặt callback
        // HUD "không có nút web" nên ẩn nút cho gọn thanh dưới.
        webBtn.visibility = if (onWebButton == null) View.VISIBLE else View.GONE
        introSkip = introSkipSeconds
        introPill.text = "+${introSkip}s"
        locked = false; webMode = false; longPressing = false
        fillMode = false
        if (repeating) { repeating = false; onRepeat(false) }
        repeatBtn.background = glassTouch(context)
        repeatBtn.setColorFilter(Color.WHITE)
        webBtn.background = glassTouch(context)
        rateIndex = 1; speedTopLabel.text = "1x"
        replayNum.text = Prefs.seekSeconds.toString()
        forwardNum.text = Prefs.seekSeconds.toString()
        unlockBtn.visibility = View.GONE; returnBtn.visibility = View.GONE
        boostPill.visibility = View.GONE
        gestureLayer.visibility = View.VISIBLE
        closeMenu(); refreshMenuLabels()
        visibility = View.VISIBLE
        pokeControls()
    }
    fun hide() {
        handler.removeCallbacks(hideRunnable); handler.removeCallbacks(hudRunnable)
        sleepTimer?.cancel(); sleepTimer = null; sleepMinutes = 0; sleepRemainingMs = 0
        if (longPressing) { longPressing = false; onRate(rates[rateIndex]) }
        closeMenu()
        visibility = View.GONE
    }
    fun setNextEpisodeAvailable(available: Boolean) {
        nextEpisodeAvailable = available; refreshNextPill()
    }
    private fun refreshNextPill() {
        val nearEnd = duration > 0 && duration - currentTime in 0.0..30.0
        val controlsShown = topBar.visibility == View.VISIBLE
        nextPill.visibility = if (nextEpisodeAvailable && !locked && !webMode &&
            (controlsShown || nearEnd)) View.VISIBLE else View.GONE
        if (nextEpisodeAvailable && nearEnd && !locked && !webMode)
            pillRow.visibility = View.VISIBLE
    }
    fun update(time: Double, dur: Double, isPaused: Boolean) {
        currentTime = time; if (dur > 0) duration = dur
        paused = isPaused
        if (renderedPaused != isPaused) {
            renderedPaused = isPaused
            playBtn.setImageResource(if (paused) R.drawable.ic_player_play else R.drawable.ic_player_pause)
        }
        if (!scrubbing) {
            if (duration > 0) {
                val progress = (currentTime * 1000 / duration).toInt().coerceIn(0, 1000)
                if (seekBar.progress != progress) seekBar.progress = progress
            }
            val current = fmtTime(currentTime)
            val total = fmtTime(duration)
            if (!android.text.TextUtils.equals(currentLabel.text, current)) currentLabel.text = current
            if (!android.text.TextUtils.equals(totalLabel.text, total)) totalLabel.text = total
        }
        refreshNextPill()
    }
}
