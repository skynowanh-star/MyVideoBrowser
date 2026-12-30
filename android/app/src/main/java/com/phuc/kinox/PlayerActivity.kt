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
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.session.MediaSession
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import android.os.SystemClock
import androidx.media3.ui.PlayerView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

@OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : AppCompatActivity() {
    companion object { const val RESULT_FALLBACK_THEATER = 999; const val RESULT_NEXT_EPISODE = 998 }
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
    private lateinit var loading: PlaybackLoadingView
    private lateinit var watchingTint: View
    private var watchingSite: String? = null
    private var watchingProfile = WatchingProfile()
    private var attemptStartedAt = 0L
    private var playbackStartedAt = 0L
    private var rebufferStartedAt = 0L
    private var lookahead: HlsLookahead? = null
    private var prefetchFactory: DataSource.Factory? = null
    private var prefetchJob: Job? = null
    private var lastPrefetchAt = 0L
    private var lastPrefetchCheckAt = 0L
    private var prefetchAllowed = false
    private var renderedInSession = false
    private var transientRecoveryAttempts = 0
    private var recoveryJob: Job? = null
    private lateinit var bandwidthMeter: DefaultBandwidthMeter
    private var pageUrl = ""; private var pageTitle = ""
    private var streamUrl = ""; private var offline = false
    private var mediaSession: MediaSession? = null
    private var looping = false
    private var selectedRate = 1f
    private var sleepHandler = Handler(Looper.getMainLooper()); private var sleepRunnable: Runnable? = null
    private var lastSave = 0L
    private var sessionId = 0L
    private var retriedHeaders = false
    private var usingProxy = false
    private var attemptedProxy = false
    private var routeHeaders: Map<String, String> = emptyMap()
    private var vipJob: Job? = null
    @Volatile private var proxyOpenAllowed = true
    private var incognito = false
    private var firstFrame = false
    private var bannerShown = false
    private lateinit var baseHeaders: MutableMap<String, String>
    private val handler = Handler(Looper.getMainLooper())
    private var pendingSeekMs: Long? = null
    private var seekDebounceRunnable: Runnable? = null
    private val ticker = object : Runnable {
        override fun run() {
            if (::player.isInitialized && !playerReleased) {
                val pos = player.currentPosition.coerceAtLeast(0); val dur = player.duration.coerceAtLeast(0)
                if (::overlay.isInitialized)
                    overlay.update(pos / 1000.0, dur / 1000.0,
                        playbackControlsPaused(player.playWhenReady, player.playbackState == Player.STATE_ENDED,
                            player.playerError != null))
                val now = System.currentTimeMillis()
                if (player.isPlaying && now - lastSave >= 5000) { lastSave = now; saveHistory() }
                maybePrefetch()
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); playbackStartedAt = SystemClock.elapsedRealtime(); Prefs.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val stream = intent.getStringExtra("stream")?.takeIf { it.isNotBlank() && !it.startsWith("blob:") }
            ?: run {
                setResult(RESULT_FALLBACK_THEATER, android.content.Intent().putExtra("startAt", intent.getDoubleExtra("startAt", 0.0)))
                finish(); return
            }
        sessionId = intent.getLongExtra("sessionId", System.currentTimeMillis())
        streamUrl = stream; offline = intent.getBooleanExtra("offline", false)
        NetworkWorkState.nativeStreaming = !offline
        incognito = intent.getBooleanExtra("incognito", false)
        if (Prefs.appLock) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        pageUrl = intent.getStringExtra("pageUrl") ?: stream; pageTitle = intent.getStringExtra("title") ?: ""
        watchingSite = watchingSiteHost(pageUrl, incognito || offline)
        watchingProfile = WatchingProfileStore.load(watchingSite)
        val referer = intent.getStringExtra("referer") ?: pageUrl
        val ua = intent.getStringExtra("ua") ?: ""
        val origin = intent.getStringExtra("origin")?.ifBlank { originOf(referer) } ?: originOf(referer)
        val cookie = intent.getStringExtra("cookie") ?: ""
        val startAt = intent.getDoubleExtra("startAt", 0.0); startAtSec = startAt

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = false
            // Preserve the decoded frame across an in-place retry/seek, rather than
            // showing the PlayerView shutter between buffering transitions.
            setKeepContentOnPlayerReset(true)
            setBackgroundColor(Color.BLACK)
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        watchingTint = View(this).apply {
            isClickable = false; isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        root.addView(watchingTint, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        immersiveVideo(window)
        loading = PlaybackLoadingView(this) { closePlayer() }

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
                parsed?.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", true)) {
                        headers.keys.firstOrNull { it.equals(k, true) }?.let { headers.remove(it) }
                        headers[k] = v
                    }
                }
            }
        }
        baseHeaders = headers
        routeHeaders = headers
        // First try direct; only one VIP-approved alternate network route.
        usingProxy = false
        proxyOpenAllowed = com.phuc.kinox.license.LicenseManager.getInstance(this).hasBypassProxyRelay()
        bandwidthMeter = DefaultBandwidthMeter.getSingletonInstance(this)
        val profile = NetworkWorkState.snapshot(this)
        prefetchAllowed = !offline && !incognito && mediaManifest(stream) && !profile.constrained
        val buffer = playerBufferProfile(offline, profile)
        val dsFactory = playbackDataSource(stream, headers, usingProxy)
        val item = MediaItem.Builder()
            .setUri(if (stream.startsWith("/")) Uri.fromFile(java.io.File(stream)) else Uri.parse(stream))
            .apply {
                if (mediaManifest(stream)) setMimeType(MimeTypes.APPLICATION_M3U8)
                if (offline && mediaManifest(stream)) setCustomCacheKey(stream)
                setMediaMetadata(MediaMetadata.Builder().setTitle(pageTitle).build())
            }.build()
        player = ExoPlayer.Builder(this)
            .setLoadControl(DefaultLoadControl.Builder()
                .setBufferDurationsMs(buffer.minMs, buffer.maxMs, buffer.startMs, buffer.rebufferMs)
                .setTargetBufferBytes(buffer.maxBytes)
                .setPrioritizeTimeOverSizeThresholds(buffer.prioritizeTime).build())
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dsFactory))
            .setBandwidthMeter(bandwidthMeter)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build(); playerView.player = player
        applyWatchingProfile(watchingProfile)
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters(500_000L, 500_000L))
        runCatching { mediaSession = MediaSession.Builder(this, player).build() }
        registerPlaybackControl()
        if (startAt >= 10) { player.setMediaItem(item, (startAt * 1000).toLong()); seekApplied = true }
        else player.setMediaItem(item)
        player.playWhenReady = true
        // Source validation is inline on the real media load, not a separate HTTP probe.
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (BuildConfig.DEBUG && !firstFrame) android.util.Log.d("KinoX", "first frame session=$sessionId startupMs=${SystemClock.elapsedRealtime() - playbackStartedAt} proxy=$usingProxy")
                firstFrame = true; renderedInSession = true; playerReady = true; fallbackJob?.cancel()
                loading.hideLoading()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    playerReady = true; if (firstFrame) fallbackJob?.cancel()
                    if (renderedInSession && rebufferStartedAt != 0L) {
                        if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "rebufferMs=${SystemClock.elapsedRealtime() - rebufferStartedAt}")
                        rebufferStartedAt = 0L; loading.hideLoading()
                    }
                    if (startAt >= 10 && seekApplied && !bannerShown) {
                        bannerShown = true; showBanner(startAt)
                    }
                }
                if (state == Player.STATE_BUFFERING && firstFrame && player.playWhenReady) {
                    if (rebufferStartedAt == 0L) rebufferStartedAt = SystemClock.elapsedRealtime()
                    loading.showBlocking(false)
                }
                if (state == Player.STATE_ENDED && looping) { player.seekTo(0); player.play() }
                syncPlaybackControl()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) prefetchJob?.cancel()
                if (!player.playWhenReady && renderedInSession) loading.hideLoading()
                syncPlaybackControl()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && renderedInSession) loading.hideLoading()
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) prefetchJob?.cancel()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (BuildConfig.DEBUG) android.util.Log.e("KinoX",
                    "ExoPlayer error session=$sessionId code=${error.errorCode} ${error.errorCodeName}")
                if (isFallbackTriggered || playerReleased) return
                val status = generateSequence<Throwable>(error) { it.cause }.mapNotNull {
                    when (it) {
                        is ScopedHttpStatus -> it.status
                        is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException -> it.responseCode
                        else -> null
                    }
                }.firstOrNull()
                val transient = isTransientPlaybackError(
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    status
                )
                // Once a source has rendered, a temporary connection failure
                // is not evidence that the native decoder is incompatible.
                if (renderedInSession && !offline && transient) {
                    if (recoverInPlace(renderedInSession, offline, transient, transientRecoveryAttempts)) {
                        transientRecoveryAttempts++
                        retryCurrentSource()
                    } else {
                        recoveryJob?.cancel(); recoveryJob = null
                        fallbackJob?.cancel(); prefetchJob?.cancel()
                        loading.hideLoading(); rebufferStartedAt = 0L
                        playerReady = false
                        if (::overlay.isInitialized) overlay.update(player.currentPosition / 1000.0,
                            player.duration.coerceAtLeast(0) / 1000.0, true)
                        Toast.makeText(this@PlayerActivity,
                            "Kết nối gián đoạn. Bấm Phát để thử lại.", Toast.LENGTH_LONG).show()
                    }
                    return
                }
                if (!retriedHeaders && !offline && status in listOf(401, 403) &&
                    routeHeaders.keys.any { it.equals("Origin", true) }) {
                    retriedHeaders = true
                    retryStream(streamUrl, routeHeaders.filterKeys { !it.equals("Origin", true) }, usingProxy)
                } else if (error.errorCode in 4000..4999 || !tryAlternateRoute()) {
                    triggerTheaterFallback()
                }
            }
        })
        player.playWhenReady = true

        hud = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setPadding(28, 14, 28, 14)
            background = glassBg(24f); visibility = View.GONE }
        root.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { bottomMargin = 240 })

        banner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 12, 28, 12); background = glassBg(20f); visibility = View.GONE }
        root.addView(banner, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = 180; leftMargin = 48; rightMargin = 48 })

        // Lớp phủ kính mờ dùng chung Theater: vector trắng, scrim, center controls.
        overlay = TheaterOverlayView(this).apply {
            longPressRate = Prefs.longPressSpeed
            onExit = { closePlayer() }
            // Native uses the original decoder/SurfaceView. Vivid is unavailable here.
            watchingProfile = this@PlayerActivity.watchingProfile
            vividAvailable = { false }
            profileVolumeAvailable = { true }
            rememberWatchingSite = watchingSite != null
            onWatchingProfile = { profile ->
                this@PlayerActivity.watchingProfile = profile
                WatchingProfileStore.save(watchingSite, profile)
                applyWatchingProfile(profile)
            }
            onControlsHidden = { rehideBars() }
            onTogglePlay = {
                if (player.playerError != null) {
                    recoveryJob?.cancel(); transientRecoveryAttempts = 0
                    retryCurrentSource(delayMs = 0L, forcePlay = true)
                } else if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                    player.pause(); saveHistory()
                } else player.play()
            }
            onSeekTo = { player.seekTo((it * 1000).toLong()); syncPlaybackControl() }
            onSeekBy = { seekBy(it) }
            onRate = { selectedRate = it; player.setPlaybackSpeed(it); syncPlaybackControl() }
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
            onNextEpisode = {
                val next = intent.getStringExtra("nextEpisodeUrl") ?: ""
                if (next.isNotBlank()) {
                    saveHistory()
                    setResult(RESULT_NEXT_EPISODE, android.content.Intent().putExtra("nextUrl", next))
                    finish()
                }
            }
            onDownload = {
                if (offline) showHud("Phim này đã tải về máy")
                else {
                    val hdrs = HashMap<String, String>()
                    runCatching {
                        val type = object : TypeToken<Map<String, String>>() {}.type
                        val parsed: Map<String, String>? =
                            Gson().fromJson(intent.getStringExtra("EXTRA_HEADERS_JSON") ?: "{}", type)
                        parsed?.let { hdrs.putAll(it) }
                    }
                    val item = DownloadManager.enqueue(this@PlayerActivity,
                        pageTitle.ifBlank { "Phim KinoX" }, streamUrl, hdrs)
                    Toast.makeText(this@PlayerActivity, "Đang tải phim về máy…", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        var last = -1
                        while (item.status == "downloading" || item.status == "stopping") {
                            if (item.progress != last && item.progress % 25 == 0 && item.progress > 0) {
                                last = item.progress; showHud("Tải phim: ${item.progress}%")
                            }
                            delay(1000)
                        }
                        when (item.status) {
                            "done" -> showHud("Đã tải xong")
                            "paused" -> showHud("Đã dừng tải")
                            "error" -> showHud("Tải phim lỗi")
                            else -> Unit
                        }
                    }
                }
            }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        val canIntroVip = com.phuc.kinox.license.LicenseManager.getInstance(this).hasIntroSkip()
        val effectiveIntro = com.phuc.kinox.license.KinoXVipGate.effectiveIntroSkipSeconds(Prefs.introSkip, canIntroVip)
        overlay.show(pageTitle, effectiveIntro)
        val manager = com.phuc.kinox.license.LicenseManager.getInstance(this)
        vipJob = lifecycleScope.launch {
            var lastMask = -1
            manager.state.collect { state ->
                val mask = if (state.isVip) state.effectiveMask else 0
                if (mask == lastMask) return@collect
                lastMask = mask
                proxyOpenAllowed = manager.hasBypassProxyRelay()
                overlay.updateIntroSkip()
                if (!proxyOpenAllowed && usingProxy && !playerReleased && !isFallbackTriggered) {
                    usingProxy = false
                    attemptedProxy = true
                    retryStream(streamUrl, routeHeaders, false)
                }
            }
        }
        overlay.setNextEpisodeAvailable(!intent.getStringExtra("nextEpisodeUrl").isNullOrBlank())
        overlay.update(startAt, 0.0, false)
        root.addView(loading, FrameLayout.LayoutParams(-1, -1))
        preparePlayback()
        handler.post(ticker)
    }

    private fun applyWatchingProfile(profile: WatchingProfile) {
        watchingBrightness(window, profile.brightness)
        watchingTintView(watchingTint, profile.effectiveMode(false))
        // Per-player volume only; no changes to the system media stream.
        player.volume = if (profile.volume < 0) 1f else profile.volume / 100f
    }

    private fun makeHttpFactory(headers: Map<String, String>, useProxy: Boolean): DataSource.Factory {
        val proxy = if (useProxy) BypassManager.currentProxyForPlayer() else null
        if (!offline) return ProxyHttpDataSource.Factory(headers, proxy ?: java.net.Proxy.NO_PROXY, streamUrl) {
            !useProxy || proxyOpenAllowed
        }
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: ""
        return DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(false)
            .setConnectTimeoutMs(5000).setReadTimeoutMs(8000)
            .apply {
                if (ua.isNotBlank()) setUserAgent(ua)
                setDefaultRequestProperties(headers)
            }
    }

    /** DataSource qua HttpURLConnection + java.net.Proxy (media3 1.4.1 DefaultHttpDataSource không có setProxy). */
    private class ProxyHttpDataSource(
        private val defaultHeaders: Map<String, String>,
        private val proxy: java.net.Proxy,
        private val rootUrl: String,
        private val allowed: () -> Boolean
    ) : DataSource {
        class Factory(
            private val headers: Map<String, String>,
            private val proxy: java.net.Proxy,
            private val rootUrl: String,
            private val allowed: () -> Boolean
        ) : DataSource.Factory {
            override fun createDataSource(): DataSource = ProxyHttpDataSource(headers, proxy, rootUrl, allowed)
        }
        private var connection: java.net.HttpURLConnection? = null
        private var input: java.io.InputStream? = null
        private var openedUri: Uri? = null
        private var responseHeaders: Map<String, List<String>> = emptyMap()
        private var remaining: Long = C.LENGTH_UNSET.toLong()
        private val listeners = mutableListOf<TransferListener>()
        private var started = false
        private var spec: DataSpec? = null

        override fun addTransferListener(transferListener: TransferListener) { if (!listeners.contains(transferListener)) listeners.add(transferListener) }
        override fun getUri(): Uri? = openedUri
        override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

        override fun open(dataSpec: DataSpec): Long {
            spec = dataSpec
            if (!allowed()) throw java.io.IOException("Route unavailable")
            listeners.forEach { it.onTransferInitializing(this, dataSpec, true) }
            var url = java.net.URL(dataSpec.uri.toString())
            var redirects = 0
            while (true) {
                if (!allowed() || url.protocol !in listOf("http", "https")) throw java.io.IOException("Route unavailable")
                val conn = url.openConnection(proxy) as java.net.HttpURLConnection
                connection = conn
                conn.connectTimeout = 5000; conn.readTimeout = 7000
                conn.instanceFollowRedirects = false
                conn.requestMethod = "GET"
                val safeHeaders = scopedMediaHeaders(rootUrl, url.toString(), defaultHeaders + dataSpec.httpRequestHeaders)
                safeHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (dataSpec.position > 0 || dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    val end = if (dataSpec.length != C.LENGTH_UNSET.toLong())
                        (dataSpec.position + dataSpec.length - 1).toString() else ""
                    conn.setRequestProperty("Range", "bytes=${dataSpec.position}-$end")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect(); connection = null
                    if (loc.isNullOrBlank() || ++redirects > 5) throw java.io.IOException("Redirect lỗi HTTP $code")
                    val redirected = java.net.URL(url, loc)
                    if (url.protocol == "https" && redirected.protocol != "https") throw java.io.IOException("Insecure redirect")
                    url = redirected; continue
                }
                if (code !in 200..299) {
                    conn.disconnect(); connection = null
                    throw ScopedHttpStatus(code)
                }
                connection = conn
                openedUri = Uri.parse(url.toString())
                responseHeaders = conn.headerFields.filterKeys { it != null }
                val stream = conn.inputStream
                input = stream
                var available = conn.contentLengthLong
                if (code == 200 && dataSpec.position > 0) {
                    var toSkip = dataSpec.position
                    while (toSkip > 0) {
                        val skipped = stream.skip(toSkip)
                        if (skipped <= 0) {
                            if (stream.read() == -1) break else toSkip--
                        } else toSkip -= skipped
                    }
                    if (available != -1L) available -= dataSpec.position
                }
                remaining = when {
                    dataSpec.length != C.LENGTH_UNSET.toLong() ->
                        if (available == -1L) dataSpec.length else minOf(available, dataSpec.length)
                    else -> available
                }
                started = true
                listeners.forEach { it.onTransferStart(this, dataSpec, true) }
                return remaining
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!allowed()) throw java.io.IOException("Route unavailable")
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val toRead = if (remaining == C.LENGTH_UNSET.toLong()) length
                else minOf(length.toLong(), remaining).toInt()
            val read = input?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
            if (read > 0) {
                if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
                spec?.let { ds -> listeners.forEach { it.onBytesTransferred(this, ds, true, read) } }
            }
            if (read == C.RESULT_END_OF_INPUT) remaining = 0
            return read
        }

        override fun close() {
            runCatching { input?.close() }; input = null
            // Closing a fully consumed body lets HttpURLConnection reuse its keep-alive tunnel.
            if (remaining != 0L) runCatching { connection?.disconnect() }
            connection = null
            if (started) spec?.let { ds -> listeners.forEach { it.onTransferEnd(this, ds, true) } }
            started = false; spec = null
            openedUri = null; remaining = C.LENGTH_UNSET.toLong()
        }
    }
    private fun playbackDataSource(stream: String, headers: Map<String, String>, proxy: Boolean): DataSource.Factory {
        val http = makeHttpFactory(headers, proxy)
        val upstream = if (offline) http else DataSource.Factory {
            InlineMediaDataSource(http.createDataSource(), stream)
        }
        if (incognito && !offline) return upstream
        // SimpleCache's first initialization can touch disk. Defer it to the
        // media source/loader rather than blocking the Activity's onCreate.
        val cached = DataSource.Factory {
            CacheDataSource.Factory()
                .setCache(DownloadCache.get(applicationContext))
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
        }
        prefetchJob?.cancel()
        lookahead = if (prefetchAllowed) HlsLookahead() else null
        prefetchFactory = if (prefetchAllowed) cached else null
        return lookahead?.wrap(cached) ?: cached
    }

    private fun maybePrefetch() {
        if (!prefetchAllowed || !firstFrame || !player.isPlaying || isFinishing ||
            player.totalBufferedDuration < 10000L || prefetchJob?.isCompleted == false ||
            DownloadManager.transferActive) return
        if (isInPictureInPictureMode || !hasWindowFocus()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPrefetchCheckAt < 3000L || now - lastPrefetchAt < 3000L) return
        lastPrefetchCheckAt = now
        if (!NetworkWorkState.snapshot(this).strong) return
        // Avoid a second transfer if the selected rendition already needs the link.
        val rate = player.videoFormat?.bitrate ?: -1
        if (rate <= 0 || bandwidthMeter.bitrateEstimate < rate.toLong() * 2L) return
        val activeProxy = BypassManager.currentProxyForPlayer()
        if (usingProxy && (activeProxy == null || !proxyOpenAllowed)) return
        val factory = prefetchFactory ?: return
        val candidate = lookahead?.claim() ?: return
        lastPrefetchAt = now
        prefetchJob = lifecycleScope.launch(Dispatchers.IO) {
            // Same selected route and headers as playback; never race a separate direct route.
            var opened: DataSource? = null
            try {
                val cache = DownloadCache.get(this@PlayerActivity)
                if (cache.isCached(candidate, 0L, 1L)) return@launch
                val source = factory.createDataSource()
                opened = source
                source.open(DataSpec.Builder().setUri(candidate).build())
                val buffer = ByteArray(32768)
                var total = 0
                // One bounded background segment (or prefix); Exo continues normally if incomplete.
                while (isActive && !DownloadManager.transferActive && total < 4 * 1024 * 1024) {
                    val n = source.read(buffer, 0, minOf(buffer.size, 4 * 1024 * 1024 - total))
                    if (n <= 0) break
                    total += n
                }
                if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "HLS lookahead bytes=$total")
            } catch (_: Exception) {
                // Opportunistic only: no extra retry, no error UI.
            } finally { runCatching { opened?.close() } }
        }
    }

    private fun retryCurrentSource(delayMs: Long = 500L * transientRecoveryAttempts, forcePlay: Boolean = false) {
        if (isFinishing || playerReleased || isFallbackTriggered) return
        recoveryJob?.cancel(); fallbackJob?.cancel(); prefetchJob?.cancel()
        playerReady = false
        rebufferStartedAt = SystemClock.elapsedRealtime()
        loading.showBlocking(!renderedInSession)
        recoveryJob = lifecycleScope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (isFinishing || playerReleased || isFallbackTriggered) return@launch
            // Media3 prepare() clears an idle playback error without replacing
            // the MediaSource/timeline or seeking. Respect any user seek/pause
            // during the delay; only a manual Play explicitly resumes.
            if (forcePlay) player.playWhenReady = true
            player.prepare()
        }
    }

    private fun preparePlayback() {
        fallbackJob?.cancel()
        attemptStartedAt = SystemClock.elapsedRealtime()
        player.prepare()
        fallbackJob = lifecycleScope.launch {
            // Switch a stalled proxy early; give a progressing source longer to decode.
            delay(if (offline) 12000L else if (usingProxy) 5000L else 8000L)
            if (firstFrame || playerReleased || isFallbackTriggered || isFinishing) return@launch
            if (!offline && player.bufferedPosition > player.currentPosition) {
                delay(6000L)
                if (firstFrame || playerReleased || isFallbackTriggered || isFinishing) return@launch
            }
            if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "startup timeout ms=${SystemClock.elapsedRealtime() - attemptStartedAt} proxy=$usingProxy")
            if (!tryAlternateRoute()) triggerTheaterFallback()
        }
    }
    private fun tryAlternateRoute(): Boolean {
        if (offline || usingProxy || attemptedProxy || !proxyOpenAllowed ||
            BypassManager.currentProxyForPlayer() == null) return false
        attemptedProxy = true
        usingProxy = true
        BypassManager.installProxyAuthenticator()
        retryStream(streamUrl, routeHeaders, true)
        return true
    }
    private fun retryStream(stream: String, headers: Map<String, String>, useProxy: Boolean) {
        if (isFallbackTriggered || playerReleased || isFinishing) return
        recoveryJob?.cancel(); fallbackJob?.cancel(); prefetchJob?.cancel()
        routeHeaders = headers
        firstFrame = false; playerReady = false; rebufferStartedAt = 0L; loading.showBlocking(!renderedInSession)
        val item = MediaItem.Builder().setUri(Uri.parse(stream)).apply {
            if (mediaManifest(stream)) setMimeType(MimeTypes.APPLICATION_M3U8)
            setMediaMetadata(MediaMetadata.Builder().setTitle(pageTitle).build())
        }.build()
        val pos = if (::player.isInitialized) player.currentPosition else (startAtSec * 1000).toLong()
        val wasPlaying = player.playWhenReady
        player.setMediaSource(DefaultMediaSourceFactory(this)
            .setDataSourceFactory(playbackDataSource(stream, headers, useProxy)).createMediaSource(item))
        if (pos > 0) player.seekTo(pos); player.playWhenReady = wasPlaying
        preparePlayback()

    }
    private fun closePlayer() {
        sessionId++ // vô hiệu callback phiên này
        recoveryJob?.cancel()
        saveHistory()
        if (::player.isInitialized && !playerReleased) {
            runCatching { player.stop() }
        }
        finish()
    }
    private fun originOf(url: String): String = try { val u = Uri.parse(url); "${u.scheme}://${u.host}" } catch (e: Exception) { "" }
    private fun glassBg(r: Float) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = r; setColor(Color.argb(90, 20, 24, 34)); setStroke(1, Color.argb(60, 255, 255, 255)) }
    private fun syncPlaybackControl() {
        if (!::player.isInitialized || playerReleased) return
        val pos = player.currentPosition.coerceAtLeast(0)
        val dur = player.duration.coerceAtLeast(0)
        PlaybackControl.update(this, pageTitle.ifBlank { "KinoX" },
            player.isPlaying, pos / 1000.0, dur / 1000.0)
    }
    private fun seekBy(sec: Double) {
        // Gộp seek liên tiếp (debounce 120ms): HUD hiện ngay, seekTo 1 lần.
        val dur = player.duration
        val base = pendingSeekMs ?: player.currentPosition
        var target = base + (sec * 1000).toLong()
        if (dur > 0) target = target.coerceIn(0, (dur - 1000).coerceAtLeast(0))
        pendingSeekMs = target.coerceAtLeast(0)
        showHud(if (sec >= 0) "+${sec.toInt()}s" else "${sec.toInt()}s")
        seekDebounceRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            val finalPos = pendingSeekMs ?: return@Runnable
            pendingSeekMs = null
            if (::player.isInitialized && !playerReleased) {
                player.seekTo(finalPos)
                syncPlaybackControl()
            }
        }
        seekDebounceRunnable = r
        handler.postDelayed(r, 120)
    }
    private fun showHud(text: String) {
        hud.text = text; hud.visibility = View.VISIBLE
        handler.removeCallbacksAndMessages("hud"); handler.postDelayed({ hud.visibility = View.GONE }, "hud", 900)
    }
    private fun showBanner(at: Double) {
        banner.removeAllViews(); banner.visibility = View.VISIBLE
        banner.addView(TextView(this).apply { text = "Đã tiếp tục từ ${fmtTime(at)}  "; setTextColor(Color.WHITE) })
        banner.addView(TextView(this).apply { text = "Xem từ đầu"; setTextColor(Color.parseColor("#38BDF8"))
            setOnClickListener { player.seekTo(0); banner.visibility = View.GONE; syncPlaybackControl() } })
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
    private fun registerPlaybackControl() {
        PlaybackControl.handler = object : PlaybackControl.Handler {
            override fun onPlayPause() { if (player.isPlaying) player.pause() else player.play() }
            override fun onPlay() { player.play() }
            override fun onPause() { player.pause(); saveHistory() }
            override fun onSeekBy(seconds: Double) { seekBy(seconds) }
            override fun onSeekTo(seconds: Double) { player.seekTo((seconds * 1000).toLong()); syncPlaybackControl() }
        }
    }
    private fun triggerTheaterFallback() {
        if (offline) {
            if (!isFallbackTriggered) {
                isFallbackTriggered = true
                Toast.makeText(this, "Không phát được bản offline này", Toast.LENGTH_LONG).show()
                finish()
            }
            return
        }
        if (isFallbackTriggered || isFinishing) return
        isFallbackTriggered = true; fallbackJob?.cancel()
        loading.showBlocking(true)
        if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "Native -> Theater")
        val at = if (::player.isInitialized && !playerReleased) maxOf(player.currentPosition / 1000.0, startAtSec) else startAtSec
        setResult(RESULT_FALLBACK_THEATER, android.content.Intent().putExtra("startAt", at))
        if (::player.isInitialized && !playerReleased) { player.release(); playerReleased = true }
        finish()
        overridePendingTransition(0, 0)
    }
    private fun enterPipSafely() {
        if (!playerReady || !::player.isInitialized || player.duration <= 0) {
            Toast.makeText(this, "Đợi video tải xong để bật PiP", Toast.LENGTH_SHORT).show(); return
        }
        try { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) } catch (e: Exception) {}
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        rehideBars()
        // Xoay man: giu nguyen Activity/ExoPlayer/vi tri, chi layout lai.
        if (::playerView.isInitialized) playerView.requestLayout()
        if (::overlay.isInitialized) { overlay.requestLayout(); overlay.invalidate() }
        if (::banner.isInitialized) banner.requestLayout()
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val vis = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (::overlay.isInitialized) overlay.visibility = vis
        if (::playerView.isInitialized) playerView.useController = !isInPictureInPictureMode
        if (::hud.isInitialized) hud.visibility = View.GONE
        if (!isInPictureInPictureMode) rehideBars()
    }
    private fun saveHistory() {
        if (!incognito && ::player.isInitialized && !playerReleased && player.duration > 0)
            WatchHistoryManager.save(pageUrl, pageTitle, player.currentPosition / 1000.0, player.duration / 1000.0)
    }
    private fun rehideBars() { if (!isInPictureInPictureMode && !isFinishing) immersiveVideo(window) }
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::overlay.isInitialized && overlay.dismissMenuIfOpen()) return
        super.onBackPressed()
    }
    override fun onResume() { super.onResume(); rehideBars() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) rehideBars() }
    override fun onPause() { super.onPause(); prefetchJob?.cancel(); saveHistory() }
    override fun onStop() {
        super.onStop()
        // Phát nền: không pause khi ẩn app/tắt màn hình, chỉ lưu lịch sử.
        saveHistory()
        if (isFinishing && ::player.isInitialized && !playerReleased) {
            PlaybackControl.stop(this)
            runCatching { mediaSession?.release() }; mediaSession = null
            player.release(); playerReleased = true
        }
    }
    override fun onDestroy() {
        handler.removeCallbacks(ticker); sleepRunnable?.let { sleepHandler.removeCallbacks(it) }
        seekDebounceRunnable?.let { handler.removeCallbacks(it) }; pendingSeekMs = null
        fallbackJob?.cancel(); prefetchJob?.cancel(); recoveryJob?.cancel(); vipJob?.cancel()
        NetworkWorkState.nativeStreaming = false
        runCatching { mediaSession?.release() }; mediaSession = null
        if (::player.isInitialized && !playerReleased) { player.release(); playerReleased = true }
        super.onDestroy()
    }
}
