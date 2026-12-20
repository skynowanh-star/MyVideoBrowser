package com.phuc.kinox

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.*
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class PlayerActivity : AppCompatActivity() {
    companion object { const val RESULT_FALLBACK_THEATER = 999 }
    private lateinit var player: ExoPlayer
    private lateinit var seekBar: SeekBar
    private lateinit var timeLabel: TextView
    private lateinit var hud: TextView
    private lateinit var banner: LinearLayout
    private lateinit var controlsContainer: LinearLayout
    private lateinit var gestureView: View
    private var startAtSec = 0.0
    private var playerReady = false
    private var seekApplied = false
    private var isFallbackTriggered = false
    private var playerReleased = false
    private var fallbackJob: Job? = null
    private lateinit var playerView: PlayerView
    private var pageUrl = ""; private var pageTitle = ""
    private var locked = false; private var looping = false; private var scrubbing = false
    private var selectedRate = 1f; private var rateBeforeBoost = 1f
    private var sleepHandler = Handler(Looper.getMainLooper()); private var sleepRunnable: Runnable? = null
    private var lastSave = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (::player.isInitialized && !playerReleased && !scrubbing) {
                val pos = player.currentPosition.coerceAtLeast(0); val dur = player.duration.coerceAtLeast(0)
                if (dur > 0) seekBar.progress = (pos * 1000 / dur).toInt()
                timeLabel.text = "${fmtTime(pos / 1000.0)} / ${fmtTime(dur / 1000.0)}"
                val now = System.currentTimeMillis()
                if (player.isPlaying && now - lastSave >= 5000) { lastSave = now; saveHistory() }
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); Prefs.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val stream = intent.getStringExtra("stream") ?: run { finish(); return }
        pageUrl = intent.getStringExtra("pageUrl") ?: stream; pageTitle = intent.getStringExtra("title") ?: ""
        val referer = intent.getStringExtra("referer") ?: pageUrl
        val ua = intent.getStringExtra("ua") ?: ""
        val origin = intent.getStringExtra("origin")?.ifBlank { originOf(referer) } ?: originOf(referer)
        val cookie = intent.getStringExtra("cookie") ?: ""
        val startAt = intent.getDoubleExtra("startAt", 0.0); startAtSec = startAt

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply { useController = false; setBackgroundColor(Color.BLACK) }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        val headers = mutableMapOf<String, String>()
        if (ua.isNotBlank()) headers["User-Agent"] = ua
        if (referer.isNotBlank()) headers["Referer"] = referer
        if (origin.isNotBlank()) headers["Origin"] = origin
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        // Headers chính thức truyền bằng JSON String (EXTRA_HEADERS_JSON), không dùng Serializable.
        runCatching {
            val json = intent.getStringExtra("EXTRA_HEADERS_JSON")
            if (!json.isNullOrBlank()) {
                val type = object : TypeToken<Map<String, String>>() {}.type
                val parsed: Map<String, String>? = Gson().fromJson(json, type)
                parsed?.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) headers[k] = v }
            }
        }
        val dsFactory = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8000).setReadTimeoutMs(8000)
            .apply { if (ua.isNotBlank()) setUserAgent(ua); setDefaultRequestProperties(headers) }
        val item = MediaItem.Builder().setUri(Uri.parse(stream))
            .apply { if (stream.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dsFactory))
            .build(); playerView.player = player
        player.setMediaItem(item); player.prepare()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    playerReady = true; fallbackJob?.cancel()
                    if (startAt >= 10 && !seekApplied) {
                        seekApplied = true
                        player.seekTo((startAt * 1000).toLong()); showBanner(startAt)
                    }
                }
                if (state == Player.STATE_ENDED && looping) { player.seekTo(0); player.play() }
            }
            override fun onPlayerError(error: PlaybackException) { triggerTheaterFallback() }
        })
        player.playWhenReady = true
        fallbackJob = lifecycleScope.launch {
            delay(5000)
            if (!playerReady || player.duration <= 0) triggerTheaterFallback()
        }

        // Gesture layer
        val gesture = View(this); gestureView = gesture
        root.addView(gesture, FrameLayout.LayoutParams(-1, -1))
        attachGestures(gesture)

        hud = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setPadding(28, 14, 28, 14)
            background = glassBg(24f); visibility = View.GONE }
        root.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 12, 24, 18) }
        controlsContainer = controls
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(btn("✕") { saveHistory(); finish() })
        top.addView(TextView(this).apply { text = pageTitle; setTextColor(Color.WHITE); textSize = 15f; maxLines = 1 },
            LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(btn("PiP") { enterPipSafely() })
        top.addView(btn("Xoay") {
            requestedOrientation = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE })
        top.addView(btn("Tỷ lệ") { playerView.resizeMode = if (playerView.resizeMode == androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM else androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT })
        val speedBtn = btn("1x") { showSpeeds(it as Button) }; top.addView(speedBtn)
        top.addView(btn("⋯") { showMenu() })
        controls.addView(top)

        val center = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, 30, 0, 30) }
        center.addView(btn("-${Prefs.seekInterval}s") { seekBy(-Prefs.seekInterval.toDouble()) })
        val playBtn = btn("⏸") { if (player.isPlaying) { player.pause(); saveHistory() } else player.play() }
        center.addView(playBtn)
        center.addView(btn("+${Prefs.seekInterval}s") { seekBy(Prefs.seekInterval.toDouble()) })
        controls.addView(center)

        banner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 12, 28, 12); background = glassBg(20f); visibility = View.GONE }
        controls.addView(banner, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timeLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; text = "00:00 / 00:00" }
        seekBar = SeekBar(this).apply { max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser && player.duration > 0) timeLabel.text = "${fmtTime(player.duration * p / 1000 / 1000.0)} / ${fmtTime(player.duration / 1000.0)}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { scrubbing = true }
                override fun onStopTrackingTouch(sb: SeekBar?) { scrubbing = false
                    if (player.duration > 0) player.seekTo(player.duration * (sb?.progress ?: 0) / 1000) }
            }) }
        bottom.addView(timeLabel)
        bottom.addView(seekBar, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(btn("⏭ +${Prefs.introSkip}s") { seekBy(Prefs.introSkip.toDouble()); showHud("Nhảy Intro +${Prefs.introSkip}s") })
        bottom.addView(btn("↻") { looping = !looping; showHud(if (looping) "Lặp lại: Bật" else "Lặp lại: Tắt") })
        controls.addView(bottom)
        root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        handler.post(ticker)
    }

    private fun originOf(url: String): String = try { val u = Uri.parse(url); "${u.scheme}://${u.host}" } catch (e: Exception) { "" }
    private fun glassBg(r: Float) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = r; setColor(Color.argb(90, 20, 24, 34)); setStroke(1, Color.argb(60, 255, 255, 255)) }
    private fun btn(label: String, click: (View) -> Unit) = Button(this).apply {
        text = label; setTextColor(Color.WHITE); textSize = 14f; background = glassBg(24f)
        setPadding(26, 10, 26, 10); setOnClickListener { if (!locked || label == "🔓") click(it) }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(6, 4, 6, 4) }
    }
    private fun seekBy(sec: Double) {
        val dur = player.duration; var target = player.currentPosition + (sec * 1000).toLong()
        if (dur > 0) target = target.coerceIn(0, (dur - 1000).coerceAtLeast(0))
        player.seekTo(target.coerceAtLeast(0)); showHud(if (sec >= 0) "+${sec.toInt()}s" else "${sec.toInt()}s")
    }
    private fun showHud(text: String) {
        hud.text = text; hud.visibility = View.VISIBLE
        handler.removeCallbacksAndMessages("hud"); handler.postDelayed({ hud.visibility = View.GONE }, "hud", 900)
    }
    private fun showBanner(at: Double) {
        banner.removeAllViews(); banner.visibility = View.VISIBLE
        banner.addView(TextView(this).apply { text = "Đã tiếp tục từ ${fmtTime(at)}  "; setTextColor(Color.WHITE) })
        banner.addView(TextView(this).apply { text = "Xem từ đầu"; setTextColor(Color.parseColor("#38BDF8"))
            setOnClickListener { player.seekTo(0); banner.visibility = View.GONE } })
        handler.postDelayed({ banner.visibility = View.GONE }, 4000)
    }
    private fun showSpeeds(anchor: Button) {
        val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        AlertDialog.Builder(this).setTitle("Tốc độ phát")
            .setItems(speeds.map { "${it}x" }.toTypedArray()) { _, i ->
                selectedRate = speeds[i]; player.setPlaybackSpeed(selectedRate); anchor.text = "${selectedRate}x" }.show()
    }
    private fun showMenu() {
        val items = arrayOf("Khóa cảm ứng", "Hẹn giờ tắt", "Tốc độ nhấn giữ (${Prefs.longPressSpeed}x)", "Thời gian tua (${Prefs.seekInterval}s)")
        AlertDialog.Builder(this).setItems(items) { _, i -> when (i) {
            0 -> { locked = true; showHud("Đã khóa — chạm giữ để mở") }
            1 -> AlertDialog.Builder(this).setTitle("Hẹn giờ tắt").setItems(arrayOf("Tắt", "15 phút", "30 phút", "60 phút")) { _, j ->
                sleepRunnable?.let { sleepHandler.removeCallbacks(it) }
                val mins = intArrayOf(0, 15, 30, 60)[j]
                if (mins > 0) { val r = Runnable { player.pause(); saveHistory() }; sleepRunnable = r
                    sleepHandler.postDelayed(r, mins * 60_000L); showHud("Hẹn giờ tắt: $mins phút") }
            }.show()
            2 -> AlertDialog.Builder(this).setItems(arrayOf("1.5x", "2x", "2.5x", "3x")) { _, j ->
                Prefs.longPressSpeed = floatArrayOf(1.5f, 2f, 2.5f, 3f)[j] }.show()
            3 -> AlertDialog.Builder(this).setItems(arrayOf("5s", "10s", "15s", "30s", "60s", "90s")) { _, j ->
                Prefs.seekInterval = intArrayOf(5, 10, 15, 30, 60, 90)[j] }.show()
        } }.show()
    }
    private fun attachGestures(v: View) {
        var downX = 0f; var downY = 0f; var downTime = 0L; var lastTap = 0L; var boosting = false
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; downTime = System.currentTimeMillis()
                    handler.postDelayed({ if (!boosting && System.currentTimeMillis() - downTime >= 350) {
                        boosting = true; rateBeforeBoost = selectedRate
                        if (player.isPlaying) player.setPlaybackSpeed(Prefs.longPressSpeed)
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } }, 360); true }
                MotionEvent.ACTION_MOVE -> {
                    val dy = downY - e.y; val dx = e.x - downX
                    if (!locked && abs(dy) > 60 && abs(dy) > abs(dx)) {
                        if (downX < v.width / 2) {
                            val lp = window.attributes; lp.screenBrightness = (lp.screenBrightness.coerceIn(0.05f, 1f) + dy / 4000f).coerceIn(0.02f, 1f)
                            window.attributes = lp; showHud("☀ ${(lp.screenBrightness * 100).toInt()}%")
                        } else {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                            val nv = (cur + (dy / 120).toInt()).coerceIn(0, max)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, nv, 0)
                            showHud("🔊 ${if (max > 0) nv * 100 / max else 0}%")
                        }
                        downY = e.y
                    }; true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (boosting) { boosting = false; player.setPlaybackSpeed(rateBeforeBoost) }
                    else if (System.currentTimeMillis() - downTime < 250 && abs(e.x - downX) < 30) {
                        val now = System.currentTimeMillis()
                        if (now - lastTap < 300) {
                            if (locked) { locked = false; showHud("Đã mở khóa") }
                            else seekBy(if (e.x < v.width / 2) -Prefs.seekInterval.toDouble() else Prefs.seekInterval.toDouble())
                            lastTap = 0
                        } else lastTap = now
                    }; true }
                else -> true
            }
        }
    }
    private fun triggerTheaterFallback() {
        if (isFallbackTriggered || isFinishing) return
        isFallbackTriggered = true; fallbackJob?.cancel()
        setResult(RESULT_FALLBACK_THEATER, android.content.Intent().putExtra("startAt", startAtSec))
        if (::player.isInitialized && !playerReleased) { player.release(); playerReleased = true }
        finish()
    }
    private fun enterPipSafely() {
        if (!playerReady || !::player.isInitialized || player.duration <= 0) {
            Toast.makeText(this, "Đợi video tải xong để bật PiP", Toast.LENGTH_SHORT).show(); return
        }
        try { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) } catch (e: Exception) {}
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val vis = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (::controlsContainer.isInitialized) controlsContainer.visibility = vis
        if (::playerView.isInitialized) playerView.useController = !isInPictureInPictureMode
        if (::gestureView.isInitialized) gestureView.visibility = vis
        if (::hud.isInitialized) hud.visibility = View.GONE
    }
    private fun saveHistory() {
        if (::player.isInitialized && !playerReleased && player.duration > 0)
            WatchHistoryManager.save(pageUrl, pageTitle, player.currentPosition / 1000.0, player.duration / 1000.0)
    }
    override fun onPause() { super.onPause(); saveHistory() }
    override fun onStop() {
        super.onStop()
        if (!isInPictureInPictureMode) {
            saveHistory()
            if (::player.isInitialized && !playerReleased) player.pause()
            if (isFinishing && ::player.isInitialized && !playerReleased) {
                player.release(); playerReleased = true
            }
        }
    }
    override fun onDestroy() {
        handler.removeCallbacks(ticker); sleepRunnable?.let { sleepHandler.removeCallbacks(it) }
        fallbackJob?.cancel()
        if (::player.isInitialized && !playerReleased) { player.release(); playerReleased = true }
        super.onDestroy()
    }
}
