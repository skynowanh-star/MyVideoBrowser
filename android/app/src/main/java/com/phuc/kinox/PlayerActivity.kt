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
    private lateinit var hud: TextView
    private lateinit var banner: LinearLayout
    private lateinit var overlay: TheaterOverlayView
    private var startAtSec = 0.0
    private var playerReady = false
    private var seekApplied = false
    private var isFallbackTriggered = false
    private var playerReleased = false
    private var fallbackJob: Job? = null
    private lateinit var playerView: PlayerView
    private var pageUrl = ""; private var pageTitle = ""
    private var looping = false
    private var selectedRate = 1f
    private var sleepHandler = Handler(Looper.getMainLooper()); private var sleepRunnable: Runnable? = null
    private var lastSave = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (::player.isInitialized && !playerReleased) {
                val pos = player.currentPosition.coerceAtLeast(0); val dur = player.duration.coerceAtLeast(0)
                if (::overlay.isInitialized)
                    overlay.update(pos / 1000.0, dur / 1000.0, !player.isPlaying)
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

        hud = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setPadding(28, 14, 28, 14)
            background = glassBg(24f); visibility = View.GONE }
        root.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { bottomMargin = 240 })

        banner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 12, 28, 12); background = glassBg(20f); visibility = View.GONE }
        root.addView(banner, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = 260 })

        // Lớp phủ kính mờ dùng chung Theater: vector trắng, scrim, center controls.
        overlay = TheaterOverlayView(this).apply {
            longPressRate = Prefs.longPressSpeed
            onExit = { saveHistory(); finish() }
            onTogglePlay = {
                if (player.isPlaying) { player.pause(); saveHistory() } else player.play()
            }
            onSeekTo = { player.seekTo((it * 1000).toLong()) }
            onSeekBy = { seekBy(it) }
            onRate = { selectedRate = it; player.setPlaybackSpeed(it) }
            onAspect = { fill ->
                playerView.resizeMode = if (fill)
                    androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                else androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            onBrightness = { delta ->
                val lp = window.attributes
                val cur = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                val next = (cur + delta).coerceIn(0.02f, 1f)
                lp.screenBrightness = next; window.attributes = lp; next
            }
            onVolume = { delta ->
                val audio = getSystemService(AUDIO_SERVICE) as AudioManager
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val step = (delta * max).toInt().let { if (it == 0) (if (delta > 0) 1 else -1) else it }
                val next = (cur + step).coerceIn(0, max)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                if (max > 0) next.toFloat() / max else 0f
            }
            onPauseRequest = { player.pause(); saveHistory() }
            onRepeat = { loop ->
                looping = loop
                player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            }
            onPip = { enterPipSafely() }
            onRotate = {
                requestedOrientation =
                    if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            onWebButton = { showHud("ExoPlayer không có nút web") }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        overlay.show(pageTitle, Prefs.introSkip)
        overlay.update(startAt, 0.0, false)
        setContentView(root)
        handler.post(ticker)
    }

    private fun originOf(url: String): String = try { val u = Uri.parse(url); "${u.scheme}://${u.host}" } catch (e: Exception) { "" }
    private fun glassBg(r: Float) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = r; setColor(Color.argb(90, 20, 24, 34)); setStroke(1, Color.argb(60, 255, 255, 255)) }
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
    private fun showMenu() {
        val items = arrayOf("Khóa cảm ứng", "Hẹn giờ tắt", "Tốc độ nhấn giữ (${Prefs.longPressSpeed}x)", "Thời gian tua (${Prefs.seekInterval}s)",
            "Hình trong hình (PiP)", "Xoay màn hình", if (looping) "Lặp lại: Tắt" else "Lặp lại: Bật")
        AlertDialog.Builder(this).setItems(items) { _, i -> when (i) {
            0 -> overlay.setLocked(true)
            1 -> AlertDialog.Builder(this).setTitle("Hẹn giờ tắt").setItems(arrayOf("Tắt", "15 phút", "30 phút", "60 phút")) { _, j ->
                sleepRunnable?.let { sleepHandler.removeCallbacks(it) }
                val mins = intArrayOf(0, 15, 30, 60)[j]
                if (mins > 0) { val r = Runnable { player.pause(); saveHistory() }; sleepRunnable = r
                    sleepHandler.postDelayed(r, mins * 60_000L); showHud("Hẹn giờ tắt: $mins phút") }
            }.show()
            2 -> AlertDialog.Builder(this).setItems(arrayOf("1.5x", "2x", "2.5x", "3x")) { _, j ->
                Prefs.longPressSpeed = floatArrayOf(1.5f, 2f, 2.5f, 3f)[j]; overlay.longPressRate = Prefs.longPressSpeed }.show()
            3 -> AlertDialog.Builder(this).setItems(arrayOf("5s", "10s", "15s", "30s", "60s", "90s")) { _, j ->
                Prefs.seekInterval = intArrayOf(5, 10, 15, 30, 60, 90)[j] }.show()
            4 -> enterPipSafely()
            5 -> requestedOrientation =
                if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            6 -> { looping = !looping; showHud(if (looping) "Lặp lại: Bật" else "Lặp lại: Tắt") }
        } }.show()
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
        if (::overlay.isInitialized) overlay.visibility = vis
        if (::playerView.isInitialized) playerView.useController = !isInPictureInPictureMode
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
