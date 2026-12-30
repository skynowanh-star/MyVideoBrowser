package com.phuc.kinox

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.app.ActivityManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.webkit.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.phuc.kinox.license.KinoXFeature
import com.phuc.kinox.license.KinoXVipGate
import com.phuc.kinox.license.LicenseManager
import com.phuc.kinox.license.LicenseStatus
import com.phuc.kinox.license.VipLicenseSheet
import kotlinx.coroutines.*
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

data class DetectedVideo(
    val url: String, var title: String = "", var duration: Double = 0.0,
    val isHLS: Boolean = url.lowercase().contains(".m3u8"),
    var headers: Map<String, String> = emptyMap(),
    var timestamp: Long = System.currentTimeMillis(),
    var score: Int = 0, var isPlaying: Boolean = false,
    var pageUrl: String = "", var frameHost: String = "", var sessionId: Long = 0
)

class MainActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    @Volatile private lateinit var webView: WebView
    private lateinit var home: ScrollView
    private var homeGlow: View? = null
    private lateinit var addressBar: LinearLayout
    private lateinit var addressSearchIcon: ImageView
    private var blurEnabledState: Boolean? = null
    // v1.2.2: đang cuộn thì đóng băng BlurView realtime (gốc bóng ma/trùng khung),
    // dừng cuộn ~300ms mới bật lại; overlay tĩnh giữ thanh đọc được lúc cuộn.
    private var isScrolling = false
    private var menuOpenFreeze = false
    private var settingsSheets = 0
    private var scrollStopRunnable: Runnable? = null
    private val glassBackdrops = java.util.Collections.newSetFromMap(java.util.WeakHashMap<GlassBackdropView, Boolean>())
    private var opticalPending: Runnable? = null
    private val webChromeScript: String by lazy {
        runCatching { assets.open("kinox_chrome_overlay.js").bufferedReader().use { it.readText() } }.getOrDefault("")
    }
    private var cutoutInset = 0
    private lateinit var toolbar: LinearLayout
    private lateinit var toolbarWrap: FrameLayout
    private lateinit var urlField: EditText
    private lateinit var progress: ProgressBar
    private lateinit var floatingBtn: PlayerGlassButton
    private var nativePlayerWebView: WebView? = null
    private var nativePlayerOpening = false
    private val playbackRoute = PlaybackRouteMemory()
    private lateinit var pinBtn: ImageButton
    private lateinit var reloadBtn: ImageButton
    private lateinit var addressPill: LinearLayout
    private lateinit var bypassDot: View
    private lateinit var incognitoIcon: ImageView
    private var lastClosedRegularTab: ClosedTabSnapshot? = null
    private lateinit var tabCountLabel: TextView
    private lateinit var tabSquare: FrameLayout
    private lateinit var webContainer: FrameLayout
    private var nextEpisodeUrl: String? = null
    private var theaterPlaying = false
    private val videoButtonCycle = VideoButtonCycle()
    private val buttonTick = Runnable { renderVideoButton() }
    private var rectRequestedAt = -1000L
    private var touchVideoX = 0f
    private var touchVideoY = 0f
    private var touchStartedInVideo = false
    private var touchStartedInWeb = false
    private var suggestionTask: Runnable? = null
    private var videoRect: FloatArray? = null // l,t,r,b,innerW,innerH
    private var videoRectPlaying = false
    private var videoRectIsFrame = false
    private var videoRectAt = 0L
    private var stoppedAt = 0L
    private lateinit var suggestBox: LinearLayout
    private var homeHeaderGroup: LinearLayout? = null
    @Volatile private var currentPageUrl: String = ""
    @Volatile private var detectedVideoUrl: String? = null
    @Volatile private var detectedVideoHeaders: Map<String, String> = emptyMap()
    private val detectedVideos = CopyOnWriteArrayList<DetectedVideo>()
    @Volatile private var bestVideoScore = Int.MIN_VALUE
    @Volatile private var playbackSessionId = 0L
    @Volatile private var currentUserAgent = ""
    @Volatile private var blobOnlySource = false
    private var barsHidden = false
    private var islandSavedUrl: String? = null // v1.2.7 Dynamic Island: giữ URL đầy đủ khi thu gọn
    private var lastIslandToggleAt = 0L
    private var toolbarHidden = false // v1.3.3: thanh đáy ẩn/hiện riêng theo cuộn
    private var keyboardVisible = false
    private var chromeResizeUntil = 0L
    private var toolbarScrollAccum = 0
    private var scrollAccum = 0
    private var statusInset = 0
    private var navInset = 0
    private lateinit var btnMoreMenu: ImageButton
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var theaterOverlay: TheaterOverlayView
    private lateinit var theaterContainer: FrameLayout
    private var theaterWebView: WebView? = null
    private var theaterStartAt = 0.0
    private var theaterAttempt = 0L
    private var theaterTimeout: Runnable? = null
    private var frameHandoffTimeout: Runnable? = null
    private var frameHandoffToken: String? = null
    private val frameAgentViews = java.util.Collections.newSetFromMap(java.util.WeakHashMap<WebView, Boolean>())
    private val frameTheaterScript: String by lazy {
        runCatching { assets.open("kinox_frame_theater.js").bufferedReader().use { it.readText() } }.getOrDefault("")
    }
    private lateinit var theaterLoading: PlaybackLoadingView
    private lateinit var theaterWatchingTint: View
    private var theaterWatchingSite: String? = null
    private var theaterWatchingProfile = WatchingProfile()
    private var theaterOriginalBrightness: Float? = null
    private var theaterProfileVideoAccessible = false
    private var theaterVividAvailable = false
    private var theaterVividApplied = false
    private var lastVividCheckAt = 0L
    private var theaterReady = false
    private var theaterStartedAt = 0L
    private val playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val handoff = result.resultCode == PlayerActivity.RESULT_FALLBACK_THEATER
        if (handoff && ::theaterContainer.isInitialized && ::theaterLoading.isInitialized) {
            // Cover the browser before restoring its suspended media; the same
            // loading surface is reused by enterTheater below.
            theaterContainer.setBackgroundColor(Color.BLACK)
            theaterContainer.visibility = View.VISIBLE
            theaterLoading.showBlocking(true)
            theaterLoading.bringToFront()
            addressBar.visibility = View.GONE
            toolbarWrap.visibility = View.GONE
        }
        playbackRoute.nativeFinished(handoff)
        resumeBrowserAfterNative(handoff)
        playbackSessionId++ // đóng player: callback phiên cũ hết hiệu lực
        if (handoff) {
            if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "Native fallback received")
            val at = result.data?.getDoubleExtra("startAt", videoTime) ?: videoTime
            enterTheater(at)
        } else if (result.resultCode == PlayerActivity.RESULT_NEXT_EPISODE) {
            result.data?.getStringExtra("nextUrl")?.let { openNextEpisode(it) }
        } else if (::webView.isInitialized && !theater) cleanupAfterPlayerExit()
    }
    @Volatile private var streamPriority = Int.MAX_VALUE
    private var videoTime = 0.0; private var videoDuration = 0.0
    private var theater = false
    private var autoPlayFromHistory = false
    private var autoPlayTimeout: Runnable? = null
    private var lastFallbackUrl = ""
    private class NavigationState {
        val guard = LinkRewriteGuard()
        var sourceHost: String? = null
        var committedHttp: String? = null
        var recoveryIssued = false
        var lastNoticeAt = -10_000L
        fun begin() { guard.reset(); recoveryIssued = false }
    }
    private val navigationStates = java.util.WeakHashMap<WebView, NavigationState>()
    private fun navigationState(view: WebView) = navigationStates.getOrPut(view) { NavigationState() }
    private var lastSave = 0L
    private val antiAdblockHintedHosts = mutableSetOf<String>()
    private var antiAdblockRunnable: Runnable? = null
    private var lastProxyProfileHost = ""
    private var proxyReloadGuardUntil = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val IMG_EXT_RE = Regex("""\.(png|jpe?g|gif|webp|svg|ico)(\?|$)""")
    private val STREAM_JUNK_RE = Regex("(trailer|thumb|poster|/ads?/|ad[-_]|analytics|favicon)")
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var licenseManager: LicenseManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var homeVipBadge: TextView? = null
    private var vipStateCollectorJob: Job? = null
    private var lastOnlineReverifyMs = 0L
    private var validatedLicenseNetwork: Network? = null
    private var licenseRecoveryJob: Job? = null

    private fun updateHomeVipBadge() {
        val badge = homeVipBadge ?: return
        if (!::licenseManager.isInitialized) return
        val st = licenseManager.state.value
        // Display only: the process ticker derives this checked state; WebView gates still enforce native deadlines.
        val isVip = st.isVip
        val (text, fg, bg) = when {
            isVip -> Triple(
                "★ VIP • còn ${LicenseManager.formatVipRemaining(st.vipRemainingSec)}",
                Color.parseColor("#10B981"),
                Color.argb(42, 16, 185, 129)
            )
            st.status == LicenseStatus.TAMPERED_RESIGNED -> Triple(
                "⚠ Chữ ký APK không hợp lệ • Bản Free",
                Color.parseColor("#EF4444"),
                Color.argb(42, 239, 68, 68)
            )
            st.status == LicenseStatus.OFFLINE_GRACE_EXCEEDED -> Triple(
                "Bản Free • Quá hạn offline 3 ngày",
                Color.parseColor("#F59E0B"),
                Color.argb(42, 245, 158, 11)
            )
            st.status == LicenseStatus.EXPIRED -> Triple(
                "Bản Free • VIP đã hết hạn",
                Color.parseColor("#F59E0B"),
                Color.argb(42, 245, 158, 11)
            )
            else -> Triple(
                "★ Bản Free • Kích hoạt VIP",
                Color.parseColor("#F59E0B"),
                Color.argb(38, 245, 158, 11)
            )
        }
        if (badge.text.toString() == text && badge.currentTextColor == fg && badge.background != null) return
        badge.text = text
        badge.setTextColor(fg)
        badge.background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(bg)
            setStroke(1, Color.argb(95, Color.red(fg), Color.green(fg), Color.blue(fg)))
        }
    }

    private fun effectiveGlassTransparency(): Int =
        KinoXVipGate.effectiveGlassTransparency(
            Prefs.glassTransparency,
            if (::licenseManager.isInitialized) licenseManager.hasGlassTransparency() else false
        )

    private fun effectiveIntroSkip(): Int =
        KinoXVipGate.effectiveIntroSkipSeconds(
            Prefs.introSkip,
            if (::licenseManager.isInitialized) licenseManager.hasIntroSkip() else false
        )

    private fun openVipSheet(feature: KinoXFeature? = null) {
        freezeSettingsSheet(true)
        VipLicenseSheet.show(this, scope, highlightFeature = feature, onDismiss = { freezeSettingsSheet(false) }) {
            applyEffectiveVipState()
        }
    }

    /** Áp lại trạng thái Free/VIP êm ái, không làm kẹt Theater hoặc Sniffer đang chạy. */
    private fun applyEffectiveVipState() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            runCatching { updateHomeVipBadge() }
            runCatching { applyGlassTransparency() }
            runCatching { glassBackdrops.forEach { it.transparency = effectiveGlassTransparency() / 100f } }
            runCatching { BypassManager.apply() }
            if (::theaterOverlay.isInitialized) theaterOverlay.updateIntroSkip()
            runCatching { updateShield() }
        }
    }

    private fun triggerBackgroundOnlineRecovery(force: Boolean = false) {
        if (!::licenseManager.isInitialized || !licenseManager.hasSavedKey()) return
        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm?.let { it.getNetworkCapabilities(it.activeNetwork) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) return
        if (licenseRecoveryJob?.isActive == true || licenseManager.state.value.isBusy) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastOnlineReverifyMs > 0L && now - lastOnlineReverifyMs < 30_000L) return
        lastOnlineReverifyMs = now
        licenseRecoveryJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { licenseManager.recoverOnlineIfNeeded(force = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                licenseManager.refreshOfflineState()
            }
            applyEffectiveVipState()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); Prefs.init(this)
        licenseManager = LicenseManager.getInstance(this)
        licenseManager.onTierChanged = { applyEffectiveVipState() }
        // sessionId Sniffer bền: bắt đầu từ bộ đếm đã lưu, phiên mới không trùng id phiên cũ.
        playbackSessionId = Prefs.sessionCounter
        WindowCompat.setDecorFitsSystemWindows(window, false)
        root = FrameLayout(this).apply { clipChildren = false; clipToPadding = false
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Theme.bgTop(this@MainActivity), Theme.bgBottom(this@MainActivity))) }
        webContainer = FrameLayout(this).apply { clipChildren = true; clipToPadding = true }
        root.addView(webContainer, 0, FrameLayout.LayoutParams(-1, -1, Gravity.TOP or Gravity.LEFT))
        val firstTab = BrowserTab(webView = createWebView(incognito = false), isIncognito = false)
        TabManager.tabs.clear(); TabManager.add(firstTab)
        webView = firstTab.webView
        webContainer.addView(webView, FrameLayout.LayoutParams(-1, -1))
        restoreSavedTabs(firstTab)
        home = ScrollView(this).apply { visibility = View.VISIBLE; setOnScrollChangeListener { _, _, y, _, old -> onPageScroll(y - old) } }
        root.addView(home, FrameLayout.LayoutParams(-1, -1))
        buildAddressBar(); buildToolbar(); buildFloating(); buildSuggest(); buildTheaterOverlay(); refreshBlurState()
        applyGlassTransparency()
        setContentView(root)
        applyTheme(); layoutBars(); syncAddressChrome()
        val restored = activeTab()
        if (restored != null && !restored.homeVisible && restored.url.startsWith("http")) {
            home.visibility = View.GONE; webView.visibility = View.VISIBLE
            addressBar.visibility = View.VISIBLE; urlField.setText(restored.url)
            currentPageUrl = restored.url
        } else {
            home.visibility = View.VISIBLE; webView.visibility = View.GONE; addressBar.visibility = View.GONE
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                runCatching { AdBlockManager.init() }
                WatchHistoryManager.load(); SpeedDialManager.load(); DownloadManager.init(this@MainActivity)
                if (BypassManager.effectiveMode() != BypassMode.OFF) BypassManager.apply()
            } catch (e: Exception) { }
            // Local home/history is usable before any remote blocklist or license sync.
            withContext(Dispatchers.Main) {
                applyGlassTransparency(); buildHome(); updateShield(); syncAddressChrome()
                triggerBackgroundOnlineRecovery()
            }
            if (licenseManager.hasFullAdBlockFast() && Prefs.remoteBlocklistUrl.startsWith("https://"))
                runCatching { RemoteBlocklist.refresh() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            // Keep OS insets stable while the browser overlays its floating chrome.
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            statusInset = bars.top; navInset = bars.bottom; cutoutInset = maxOf(bars.left, bars.right)
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            keyboardVisible = ime > 0
            layoutBars()
            if (!theater && customView == null) toolbarWrap.visibility =
                if (ime > 0 || toolbarHidden) View.INVISIBLE else View.VISIBLE
            addressBar.requestLayout(); toolbarWrap.requestLayout(); insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** Khôi phục tab thường đã lưu (URL/title/cuộn); tab không active để suspended, chọn mới tải. */
    private fun restoreSavedTabs(firstTab: BrowserTab) {
        val (saved, activeIndex) = SessionStore.load()
        val valid = saved.filter { it.url.startsWith("http") || it.homeVisible }
        if (valid.isEmpty()) return
        webContainer.removeView(firstTab.webView)
        runCatching { firstTab.webView.destroy() }
        TabManager.tabs.clear()
        valid.forEach { s ->
            val tab = BrowserTab(webView = createWebView(incognito = false), isIncognito = false)
            tab.url = s.url; tab.title = s.title.ifBlank { s.url }
            tab.homeVisible = s.homeVisible || !s.url.startsWith("http")
            tab.scrollY = s.scrollY; tab.restoredScrollY = s.scrollY
            TabManager.tabs.add(tab)
            webContainer.addView(tab.webView, FrameLayout.LayoutParams(-1, -1))
        }
        val active = TabManager.tabs[activeIndex.coerceIn(0, TabManager.tabs.size - 1)]
        TabManager.activeId = active.id
        webView = active.webView
        TabManager.tabs.forEach {
            it.webView.visibility =
                if (it.id == active.id && !active.homeVisible) View.VISIBLE else View.GONE
        }
        if (!active.homeVisible && active.url.startsWith("http")) webView.loadUrl(active.url)
    }
    /** Lưu phiên: tab thường + cuộn + tab đang mở (tab ẩn danh không lưu). */
    private fun saveSession() {
        runCatching {
            activeTab()?.let { it.scrollY = it.webView.scrollY; it.homeVisible = home.visibility == View.VISIBLE }
            val normal = TabManager.tabs.filter { !it.isIncognito }
            if (normal.isEmpty()) { SessionStore.save(emptyList(), 0); return }
            val activeIdx = normal.indexOfFirst { it.id == TabManager.activeId }.coerceAtLeast(0)
            SessionStore.save(normal.map {
                SavedTab(it.url, it.title, it.scrollY, it.homeVisible)
            }, activeIdx)
        }
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    /** Dimensity/Mali kén RenderEffect blur realtime: giữ kính scrim tĩnh + viền,
     *  đẹp gần như cũ nhưng không ăn frame GPU. */
    private val isMaliDimensity: Boolean by lazy {
        val soc = (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "") +
            Build.HARDWARE + Build.BOARD + Build.MANUFACTURER
        val v = soc.lowercase()
        v.contains("dimensity") || v.contains("mediatek") || v.contains("mt6") ||
            v.contains("mt8") || v.contains("mt9") || v.contains("mali")
    }
    /** One cached optical surface per chrome capsule; no live WebView capture. */
    private fun glassBackdrop(radiusDp: Int): GlassBackdropView = GlassBackdropView(this, Theme.dark(this)).apply {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        fastScrim = isMaliDimensity || Build.VERSION.SDK_INT < 31 || am.isLowRamDevice ||
            !(::licenseManager.isInitialized && licenseManager.hasGlassTransparency())
        transparency = effectiveGlassTransparency() / 100f
        glassBackdrops.add(this)
    }

    private fun applyGlassTransparency() {
        val t = effectiveGlassTransparency() / 100f
        val glassVip = ::licenseManager.isInitialized && licenseManager.hasGlassTransparency()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        glassBackdrops.forEach {
            it.setPalette(Theme.dark(this))
            it.transparency = t
            it.fastScrim = isMaliDimensity || !glassVip || Build.VERSION.SDK_INT < 31 || am.isLowRamDevice
        }
        blurEnabledState = null; refreshBlurState()
    }
    /** Hai vầng sáng radial dịu sau Home (trên sau logo + sát đáy), không chặn chạm. */
    private inner class AmbientGlowView : View(this@MainActivity) {
        private val topPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bottomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        init { isClickable = false; isFocusable = false }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w == 0 || h == 0) return
            val dark = Theme.dark(this@MainActivity)
            topPaint.shader = RadialGradient(w * 0.5f, h * 0.16f, w * 0.72f,
                Color.argb(if (dark) 74 else 30, 30, 58, 95), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            bottomPaint.shader = RadialGradient(w * 0.5f, h * 1.02f, w * 0.78f,
                Color.argb(if (dark) 66 else 26, 27, 40, 72), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
        override fun onDraw(canvas: Canvas) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), topPaint)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bottomPaint)
        }
    }
    /** Lower the already-cheap sheen during active scroll or playback. */
    private fun refreshBlurState() {
        val calm = !nativePlayerOpening && nativePlayerWebView == null &&
            !videoRectPlaying && !isScrolling && !menuOpenFreeze && settingsSheets == 0 && !theater
        if (blurEnabledState == calm) return
        blurEnabledState = calm
        glassBackdrops.forEach { it.scrollingFreeze = !calm }
        if (calm) scheduleOpticalBands() else clearOpticalBands()
    }

    // The normal web viewport extends behind the chrome; CSS inside that
    // same WebView supplies bounded scroll room, edge controls and optional
    // displacement of the real backdrop. Never capture or re-render video.
    private fun clearOpticalBands() = scheduleWebChrome(false)
    private fun scheduleOpticalBands() = scheduleWebChrome(true)

    private fun canUseWebRefraction(): Boolean {
        if (Build.VERSION.SDK_INT < 31 || isMaliDimensity || !hasWindowFocus() ||
            isFinishing || isDestroyed || !::webView.isInitialized || !::home.isInitialized ||
            Prefs.appLock || isIncognitoActive() || keyboardVisible ||
            (::progress.isInitialized && progress.visibility == View.VISIBLE) || theater || customView != null ||
            nativePlayerOpening || nativePlayerWebView != null || videoRectPlaying || isScrolling ||
            menuOpenFreeze || settingsSheets > 0 || home.visibility == View.VISIBLE ||
            !::licenseManager.isInitialized || !licenseManager.hasGlassTransparency()) return false
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return !am.isLowRamDevice && am.memoryClass >= 192 &&
            !NetworkWorkState.snapshot(this).constrained && webView.isShown
    }

    private fun scheduleWebChrome(allowOptics: Boolean = true) {
        if (!::webView.isInitialized || !::home.isInitialized || !::addressBar.isInitialized ||
            !::toolbarWrap.isInitialized || isDestroyed) return
        opticalPending?.let { handler.removeCallbacks(it) }
        val source = webView
        // Disable optical work immediately on video, scroll, tab change or
        // focus loss; use one delayed reconciliation when the page settles.
        val r = Runnable {
            opticalPending = null
            if (source !== webView || isDestroyed || isFinishing || webChromeScript.isBlank()) return@Runnable
            val full = theater || customView != null || home.visibility == View.VISIBLE
            if (full) {
                source.evaluateJavascript("if(window.__kinoxChromeOverlay)window.__kinoxChromeOverlay({enabled:false});", null)
                return@Runnable
            }
            if (source.width <= 0 || source.height <= 0) return@Runnable
            val topPad = dp(4 + 48 + 2 + 4)
            val bottomPad = if (!toolbarHidden && !keyboardVisible) dp(54 + 8 + 8) else 0
            val topX = maxOf(dp(12), cutoutInset)
            val bottomX = maxOf(dp(16), cutoutInset)
            val topWidth = (source.width - 2 * topX).coerceAtLeast(0)
            val bottomWidth = (source.width - 2 * bottomX).coerceAtLeast(0)
            val bottomY = (source.height - dp(54 + 8)).coerceAtLeast(0)
            val optics = allowOptics && canUseWebRefraction()
            val cfg = "{enabled:true,width:${source.width},top:$topPad,bottom:$bottomPad," +
                "optical:$optics,busy:${isScrolling || videoRectPlaying},topRect:[$topX,${dp(4)},$topWidth,${dp(48)}]," +
                "bottomRect:[$bottomX,$bottomY,${if (bottomPad > 0) bottomWidth else 0},${dp(54)}]}"
            source.evaluateJavascript(webChromeScript + "\nwindow.__kinoxChromeOverlay($cfg);", null)
        }
        opticalPending = r
        handler.postDelayed(r, if (allowOptics) 120L else 0L)
    }
    private fun markScrolling() {
        if (!isScrolling) {
            isScrolling = true
            glassBackdrops.forEach { it.scrollingFreeze = true }
            refreshBlurState()
        }
        scrollStopRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            isScrolling = false
            glassBackdrops.forEach { it.scrollingFreeze = false; it.invalidate() }
            refreshBlurState()
        }
        scrollStopRunnable = r
        handler.postDelayed(r, 300)
    }
    private fun onPageScroll(dy: Int, scrollY: Int = -1) {
        if (dy != 0 && !theater && customView == null) markScrolling()
        if (theater || customView != null || ::urlField.isInitialized && urlField.hasFocus()) return
        // Home KHÔNG auto-hide: cuộn/layout Home từng kích hoạt ẩn thanh ngay khi mở app
        // (pill bị đẩy nửa ra ngoài + mờ alpha trong ảnh emulator v1.0).
        if (::home.isInitialized && home.visibility == View.VISIBLE) {
            if (barsHidden) setBarsHidden(false); scrollAccum = 0; return
        }
        // v1.3.3 (Phúc chốt): Island nhỏ cố định giữa trên khi vào web,
        // KHÔNG tự bung khi cuộn/về đầu trang; chỉ chạm Island mới bung nhập.
        // URL is fixed; only the bottom toolbar responds to scrolling.
        // Thanh đáy hysteresis riêng: cuộn xuống sâu ẩn, cuộn lên hiện lại.
        if (android.os.SystemClock.uptimeMillis() < chromeResizeUntil || keyboardVisible) return
        toolbarScrollAccum += dy
        if (toolbarScrollAccum > dp(64) && (scrollY < 0 || scrollY > 120)) { toolbarScrollAccum = 0; setToolbarHidden(true) }
        else if (toolbarScrollAccum < -dp(40)) { toolbarScrollAccum = 0; setToolbarHidden(false) }
        else if ((dy > 0 && toolbarScrollAccum < 0) || (dy < 0 && toolbarScrollAccum > 0)) toolbarScrollAccum = dy
    }
    // v1.2.7 (Phúc chốt): thanh URL KHÔNG ẩn hẳn — thu gọn kiểu Dynamic Island:
    // viên thuốc nhỏ giữa trên chỉ hiện domain ngắn, chạm vào bung full để nhập,
    // cuộn lên đầu trang tự bung lại. Chỉ animate scale/alpha 220ms, không layout
    // lại liên tục nên không giật/nóng.
    private fun setBarsHidden(hidden: Boolean) {
        // QA8: never collapse the URL on a normal page.
        barsHidden = false
        if (::addressBar.isInitialized && !theater && customView == null && home.visibility != View.VISIBLE)
            showFixedAddress()
    }
    // v1.3.3: thanh đáy tự ẩn cuộn xuống / hiện cuộn lên, tách khỏi Island.
    private fun setToolbarHidden(hidden: Boolean) {
        if (toolbarHidden == hidden || !::toolbarWrap.isInitialized) return
        toolbarHidden = hidden
        toolbarWrap.animate().cancel()
        if (hidden) toolbarWrap.animate().translationY(dp(90).toFloat()).alpha(0f)
            .setDuration(150).withEndAction {
                if (toolbarHidden && !theater && customView == null) {
                    toolbarWrap.visibility = View.INVISIBLE
                    layoutBars()
                }
            }.start()
        else {
            layoutBars()
            if (keyboardVisible || theater || customView != null) return
            toolbarWrap.visibility = View.VISIBLE
            toolbarWrap.animate().translationY(0f).alpha(1f).setDuration(150).start()
        }
    }
    // Vào web: Island nhỏ cố định ngay giữa trên, không chờ cuộn.
    private fun collapseIslandFixed() = showFixedAddress()
    private fun showFixedAddress() {
        barsHidden = false; islandSavedUrl = null
        addressBar.animate().cancel()
        addressBar.scaleX = 1f; addressBar.scaleY = 1f
        addressBar.alpha = 1f; addressBar.translationY = 0f
        urlField.isFocusable = true; urlField.isFocusableInTouchMode = true
        urlField.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        (addressBar.layoutParams as FrameLayout.LayoutParams).width = FrameLayout.LayoutParams.MATCH_PARENT
        addressBar.visibility = if (theater || customView != null) View.GONE else View.VISIBLE
        layoutBars()
    }
    private fun shortDomain(raw: String): String {
        val host = runCatching { android.net.Uri.parse(
            if (raw.contains("://")) raw else "https://$raw").host }.getOrNull()
        return host?.removePrefix("www.")?.removePrefix("m.")?.takeIf { it.isNotBlank() } ?: raw.take(16)
    }
    // Chạm viên thuốc thu gọn -> bung full + focus nhập URL.
    private fun expandIslandForEdit() {
        if (!barsHidden) return
        scrollAccum = 0; lastIslandToggleAt = 0; setBarsHidden(false)
        urlField.postDelayed({
            urlField.requestFocus(); urlField.selectAll()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(urlField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }, 190) // bung xong mới focus+IME
    }
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(incognito: Boolean = false): WebView = WebView(this).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        if (!incognito) settings.cacheMode = WebSettings.LOAD_DEFAULT // cache trang/stream, load lại nhanh
        settings.allowContentAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        if (incognito) {
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.saveFormData = false
            settings.savePassword = false
            runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, false) }
        }
        applyWebPrefs(this)
        webViewClient = client; webChromeClient = chrome
        addJavascriptInterface(Bridge(this), "KinoXBridge")
        addJavascriptInterface(TheaterBridge(), "KinoXTheaterBridge")
        // The existing WebView's embedded documents get an inert, scoped
        // playback listener before navigation. Unsupported WebViews keep
        // the established fallback; no new WebView or duplicate network load.
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)
            && frameTheaterScript.isNotBlank()) {
            runCatching {
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, frameTheaterScript, setOf("*"))
                frameAgentViews.add(this)
            }
        }
        // Không setLayerType HARDWARE cho WebView: ép buffer offscreen full màn,
        // WebView tự tăng tốc phần cứng, layer thừa gây lag/nhiệt.
        // Viewport căn giữa full width: không vệt đen lệch một bên.
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        translationX = 0f; scaleX = 1f; scaleY = 1f
        setPadding(0, 0, 0, 0)
        setOnScrollChangeListener { _, _, scrollY, _, oldY -> if (::webView.isInitialized && this === webView) onPageScroll(scrollY - oldY, scrollY) }
        visibility = View.GONE
    }

    private val desktopUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private var defaultUa: String? = null
    private fun applyWebPrefs(wv: WebView) {
        if (defaultUa == null) defaultUa = wv.settings.userAgentString
        if (Prefs.desktopSite) {
            wv.settings.userAgentString = desktopUa
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = true
        } else {
            wv.settings.userAgentString = defaultUa
            // Wide viewport + overview: trang vừa đúng bề ngang, không dồn lệch/cắt mép.
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = true
        }
        wv.settings.textZoom = 100
        wv.translationX = 0f; wv.scaleX = 1f; wv.scaleY = 1f
    }
    /** Chống lệch khung: meta viewport device-width + body không tràn ngang. */
    private val viewportGuardJs: String =
        "(function(){try{var m=document.querySelector('meta[name=viewport]');" +
        "if(!m){m=document.createElement('meta');m.name='viewport';" +
        "(document.head||document.documentElement).appendChild(m);}" +
        "if(!/width=device-width/.test(m.content||''))" +
        "m.content='width=device-width,initial-scale=1,viewport-fit=cover';" +
        "var st=document.getElementById('kinox-viewport');" +
        "if(!st){st=document.createElement('style');st.id='kinox-viewport';" +
        "(document.head||document.documentElement).appendChild(st);" +
        "st.textContent='html,body{margin:0!important;padding-left:0!important;" +
        "padding-right:0!important;max-width:100%!important;overflow-x:hidden!important}';}" +
        "if(document.documentElement.scrollLeft)document.documentElement.scrollLeft=0;" +
        "if(document.body&&document.body.scrollLeft)document.body.scrollLeft=0;" +
        "}catch(e){}})();"
    private fun forceDarkJs(): String = if (Prefs.forceDarkWeb && !theater)
        """(function(){var st=document.getElementById('kinox-force-dark');if(!st){st=document.createElement('style');st.id='kinox-force-dark';(document.head||document.documentElement).appendChild(st);}st.textContent='html{filter:invert(90%) hue-rotate(180deg)!important;background:#111!important}img,video,picture,iframe,canvas{filter:invert(100%) hue-rotate(180deg)!important}';})();"""
    else """(function(){var st=document.getElementById('kinox-force-dark');if(st)st.remove();})();"""
    private fun applyForceDarkAll() {
        TabManager.tabs.forEach { runCatching { it.webView.evaluateJavascript(forceDarkJs(), null) } }
    }
    private fun setDesktopSite(on: Boolean) {
        Prefs.desktopSite = on
        TabManager.tabs.forEach { applyWebPrefs(it.webView) }
        if (home.visibility != View.VISIBLE) webView.reload()
        toast(if (on) "Chế độ Máy tính: Bật" else "Chế độ Máy tính: Tắt")
    }
    private fun setForceDark(on: Boolean) {
        Prefs.forceDarkWeb = on; applyForceDarkAll()
        toast(if (on) "Ép nền tối web: Bật" else "Ép nền tối web: Tắt")
    }

    // ---------- Đa tab / ẩn danh ----------
    private fun activeTab(): BrowserTab? = TabManager.active
    private fun isIncognitoActive() = activeTab()?.isIncognito == true
    private fun updateTabButton() {
        if (::tabCountLabel.isInitialized) tabCountLabel.text = TabManager.tabs.size.toString()
    }
    private fun syncAddressChrome() {
        val incog = isIncognitoActive()
        if (::incognitoIcon.isInitialized) incognitoIcon.visibility = if (incog) View.VISIBLE else View.GONE
        if (::addressPill.isInitialized) {
            addressPill.background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat(); setColor(Color.TRANSPARENT)
                if (incog) setStroke(dp(2), Color.parseColor("#A855F7"))
            }
        }
        val onHome = home.visibility == View.VISIBLE
        // v1.3.2: Home đã có ô tìm kiếm riêng, ẩn thanh URL trùng; chỉ hiện khi
        // chạm ô Home để nhập (urlField focus) hoặc đã vào web (hideHome).
        if (::addressBar.isInitialized && onHome && !(::urlField.isInitialized && urlField.hasFocus()))
            addressBar.visibility = View.GONE
        if (::pinBtn.isInitialized) pinBtn.visibility = if (onHome) View.GONE else View.VISIBLE
        if (::reloadBtn.isInitialized) reloadBtn.visibility = if (onHome) View.GONE else View.VISIBLE
        if (::toolbar.isInitialized && toolbar.childCount >= 2) {
            listOf(webView.canGoBack(), webView.canGoForward()).forEachIndexed { i, enabled ->
                toolbar.getChildAt(i).apply { alpha = if (enabled) 1f else .38f; isEnabled = enabled }
            }
        }
        updateShield(); updateTabButton()
    }
    private fun newTab(incognito: Boolean, url: String? = null) {
        activeTab()?.capture()
        val tab = BrowserTab(webView = createWebView(incognito), isIncognito = incognito)
        TabManager.add(tab)
        webContainer.addView(tab.webView, FrameLayout.LayoutParams(-1, -1))
        switchTab(tab)
        if (!url.isNullOrBlank()) navigate(url) else showHome()
        saveSession()
        toast(if (incognito) "Tab ẩn danh mới" else "Tab mới")
    }
    private fun switchTab(tab: BrowserTab) {
        if (::webView.isInitialized)
            webView.evaluateJavascript("if(window.__kinoxChromeOverlay)window.__kinoxChromeOverlay({enabled:false});",null)
        activeTab()?.let { if (it.id != tab.id) { it.capture(); it.homeVisible = home.visibility == View.VISIBLE; it.scrollY = it.webView.scrollY } }
        antiAdblockRunnable?.let { handler.removeCallbacks(it) }
        TabManager.activeId = tab.id
        webView = tab.webView
        TabManager.tabs.forEach { it.webView.visibility = if (it.id == tab.id && !tab.homeVisible) View.VISIBLE else View.GONE }
        resetDetectedVideos()
        videoTime = 0.0; videoDuration = 0.0; nextEpisodeUrl = null
        currentPageUrl = tab.url
        currentUserAgent = tab.webView.settings.userAgentString
        floatingBtn.visibility = View.GONE
        urlField.setText(tab.url)
        if (tab.homeVisible || tab.url.isBlank()) showHome() else hideHome()
        // Tab khôi phục dạng suspended: chọn tới mới tải, cuộn khôi phục ở onPageFinished.
        if (!tab.homeVisible && tab.url.startsWith("http") && tab.webView.url.isNullOrBlank())
            tab.webView.loadUrl(tab.url)
        layoutBars(); syncAddressChrome(); saveSession()
        if (!tab.homeVisible && tab.url.isNotBlank()) {
            scanNextEpisode(); requestVideoRect(); scheduleOpticalBands()
        }
    }
    private fun closeTab(tab: BrowserTab) {
        val wasActive = tab.id == TabManager.activeId
        val hadIncognito = tab.isIncognito
        // Never retain incognito URL/title/scroll. Only keep the latest valid regular tab in memory.
        if (!hadIncognito) {
            closedTabSnapshot(tab.webView.url ?: tab.url, tab.title,
                if (wasActive) tab.webView.scrollY else tab.scrollY,
                tab.homeVisible, false).let { lastClosedRegularTab = it }
        }
        TabManager.remove(tab)
        runCatching {
            tab.webView.stopLoading(); tab.webView.webChromeClient = null
            tab.webView.removeJavascriptInterface("KinoXBridge")
            tab.webView.removeJavascriptInterface("KinoXTheaterBridge")
            if (hadIncognito) { tab.webView.clearCache(true); tab.webView.clearFormData(); tab.webView.clearHistory() }
            webContainer.removeView(tab.webView); tab.webView.destroy()
        }
        if (hadIncognito && TabManager.count(true) == 0) {
            // Dọn phiên ẩn danh: cache/form của các webView ẩn danh đã xóa ở trên.
            runCatching { WebStorage.getInstance().deleteAllData() }
        }
        if (TabManager.tabs.isEmpty()) {
            val t = BrowserTab(webView = createWebView(false), isIncognito = false)
            TabManager.add(t); webContainer.addView(t.webView, FrameLayout.LayoutParams(-1, -1))
            switchTab(t); showHome(); return
        }
        if (wasActive) TabManager.active?.let { switchTab(it) }
        updateTabButton(); syncAddressChrome(); saveSession()
    }
    private fun reopenClosedRegularTab() {
        val saved = lastClosedRegularTab ?: return
        lastClosedRegularTab = null
        activeTab()?.let { current ->
            current.capture()
            current.homeVisible = home.visibility == View.VISIBLE
            current.scrollY = current.webView.scrollY
        }
        val tab = BrowserTab(webView = createWebView(false), isIncognito = false).apply {
            url = saved.url; title = saved.title
            scrollY = saved.scrollY; restoredScrollY = saved.scrollY
            homeVisible = saved.homeVisible
        }
        TabManager.add(tab)
        webContainer.addView(tab.webView, FrameLayout.LayoutParams(-1, -1))
        switchTab(tab)
    }

    private fun showTabGrid() {
        TabGridDialog(this,
            onSelect = { switchTab(it) },
            onClose = { closeTab(it) },
            onNewTab = { incog -> newTab(incog) },
            canUndo = { lastClosedRegularTab != null },
            onUndo = { reopenClosedRegularTab() }
        ).show()
    }
    private fun recreateWebViewAfterRendererGone() {
        runOnUiThread {
            try {
                if (customView != null) { (customView?.parent as? ViewGroup)?.removeView(customView); customView = null; customCallback = null }
                theater = false; NetworkWorkState.theaterStreaming = false; endTheaterWatchingProfile(); theaterOverlay.hide(); destroyTheaterWebView(); theaterContainer.visibility = View.GONE
                floatingBtn.visibility = View.GONE
                addressBar.visibility = View.VISIBLE; toolbarWrap.visibility = View.VISIBLE
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                exitFullscreen()
                val old = webView
                webContainer.removeView(old)
                runCatching { old.stopLoading(); old.webChromeClient = null; old.removeJavascriptInterface("KinoXBridge"); old.removeJavascriptInterface("KinoXTheaterBridge"); old.destroy() }
                resetDetectedVideos()
                currentPageUrl = ""; videoTime = 0.0; videoDuration = 0.0
                val incog = isIncognitoActive()
                webView = createWebView(incog)
                activeTab()?.let { it.webView = webView; it.url = ""; it.homeVisible = true }
                webContainer.addView(webView, FrameLayout.LayoutParams(-1, -1))
                layoutBars(); showHome()
                toast("Trình duyệt vừa được khôi phục, mày mở lại trang nhé")
            } catch (e: Throwable) {
                if (BuildConfig.DEBUG) android.util.Log.e("KinoX", "recreateWebViewAfterRendererGone failed")
            }
        }
    }
    private fun glass(r: Float, fill: Int) = GradientDrawable().apply {
        cornerRadius = r; setColor(fill); setStroke(1, Theme.border(this@MainActivity)) }
    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD) }
    private fun iconBtn(glyph: String, click: () -> Unit) = Button(this).apply {
        text = glyph; textSize = 18f; setTextColor(Theme.text(this@MainActivity))
        background = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
    }

    private fun buildAddressBar() {
        addressBar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; translationZ = dp(10).toFloat() }
        val pill = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            elevation = dp(4).toFloat(); translationZ = dp(4).toFloat()
            setPadding(dp(14), 0, dp(6), 0) }
        addressPill = pill
        bypassDot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#38BDF8")) }
            visibility = View.GONE
        }
        pill.addView(bypassDot, LinearLayout.LayoutParams(dp(6), dp(6)).apply { rightMargin = dp(8) })
        incognitoIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_incognito); setColorFilter(Color.parseColor("#A855F7"))
            visibility = View.GONE; contentDescription = "Ẩn danh"
        }
        pill.addView(incognitoIcon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(6) })
        addressSearchIcon = ImageView(this).apply { setImageResource(R.drawable.ic_nav_search); setColorFilter(Theme.sub(this@MainActivity)); contentDescription = "Tìm kiếm" }
        pill.addView(addressSearchIcon, LinearLayout.LayoutParams(dp(19), dp(19)).apply { rightMargin = dp(8) })
        urlField = EditText(this).apply {
            hint = "Tìm kiếm hoặc nhập URL"; setHintTextColor(Theme.sub(this@MainActivity))
            setTextColor(Theme.text(this@MainActivity)); setHintTextColor(Theme.sub(this@MainActivity)); background = null; textSize = 15f
            includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true) // chạm thanh URL: chọn hết ký tự, gõ đè luôn
            setOnClickListener { if (barsHidden) expandIslandForEdit() else selectAll() }
            setOnEditorActionListener { _, _, _ -> navigate(urlField.text.toString()); true }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { showSuggestions(s?.toString() ?: "") }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
            setOnFocusChangeListener { _, has ->
                if (!has) {
                    suggestBox.visibility = View.GONE
                    if (home.visibility == View.VISIBLE) {
                        addressBar.visibility = View.GONE
                        homeHeaderGroup?.visibility = View.VISIBLE
                    }
                }
            }
        }
        pill.addView(urlField, LinearLayout.LayoutParams(0, dp(44), 1f))
        pinBtn = ImageButton(this).apply { setImageResource(R.drawable.ic_nav_pin); setColorFilter(Color.LTGRAY); background = null; visibility = View.GONE; contentDescription = "Ghim"; setPadding(dp(8), dp(8), dp(8), dp(8)); setOnClickListener { togglePin() } }
        pill.addView(pinBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        reloadBtn = ImageButton(this).apply { setImageResource(R.drawable.ic_nav_reload); setColorFilter(Color.LTGRAY); background = null; visibility = View.GONE; contentDescription = "Tải lại"; setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { urlField.clearFocus(); webView.reload() } }
        pill.addView(reloadBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        val pillWrap = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        pillWrap.addView(glassBackdrop(24), FrameLayout.LayoutParams(-1, -1))
        pillWrap.addView(pill, FrameLayout.LayoutParams(-1, -1))
        addressBar.addView(pillWrap, LinearLayout.LayoutParams(-1, dp(48)))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE }
        addressBar.addView(progress, LinearLayout.LayoutParams(-1, dp(2)))
        addressBar.setOnClickListener { expandIslandForEdit() }
        root.addView(addressBar, FrameLayout.LayoutParams(-1, -2).apply { leftMargin = dp(16); rightMargin = dp(16) })
    }
    private fun navIconBtn(iconRes: Int, desc: String, click: () -> Unit) = ImageButton(this).apply {
        setImageResource(iconRes); setColorFilter(Theme.text(this@MainActivity))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(12); setPadding(pad, pad, pad, pad)
        background = glassTouch(this@MainActivity, 27, Theme.dark(this@MainActivity))
        contentDescription = desc
        elevation = 0f
        isFocusable = true
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
    }
    private fun buildToolbar() {
        toolbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL
            elevation = dp(2).toFloat(); translationZ = dp(2).toFloat() }
        val wrap = FrameLayout(this).apply { clipChildren = false; clipToPadding = false; translationZ = dp(12).toFloat() }
        toolbarWrap = wrap
        wrap.addView(glassBackdrop(27), FrameLayout.LayoutParams(-1, -1))
        toolbar.addView(navIconBtn(R.drawable.ic_nav_back, "Lùi") {
            if (webView.canGoBack()) { hideHome(); webView.goBack() } })
        toolbar.addView(navIconBtn(R.drawable.ic_nav_forward, "Tiến") {
            if (webView.canGoForward()) { hideHome(); webView.goForward() } })
        toolbar.addView(navIconBtn(R.drawable.ic_nav_home, "Trang chủ") { showHome() })
        // Nút Đa Tab: khung vuông cố định 22x22dp, không giãn ngang.
        val tabBtn = FrameLayout(this).apply {
            isClickable = true; isFocusable = true; contentDescription = "Đa Tab"
            background = glassTouch(this@MainActivity, 27, Theme.dark(this@MainActivity))
            setOnClickListener { showTabGrid() }
            layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
        }
        tabSquare = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat(); setColor(Color.TRANSPARENT)
                setStroke((1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1), Theme.text(this@MainActivity))
            }
        }
        tabCountLabel = TextView(this).apply {
            text = TabManager.tabs.size.toString(); textSize = 12f
            setTextColor(Theme.text(this@MainActivity)); gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setShadowLayer(1.5f, 0f, 1f, Color.argb(90, 0, 0, 0))
        }
        tabSquare.addView(tabCountLabel, FrameLayout.LayoutParams(-1, -1))
        tabBtn.addView(tabSquare, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        toolbar.addView(tabBtn)
        btnMoreMenu = navIconBtn(R.drawable.ic_nav_more, "Menu tiện ích") { showUtilityMenu() }
        toolbar.addView(btnMoreMenu)
        wrap.addView(toolbar, FrameLayout.LayoutParams(-1, dp(54)))
        wrap.setOnTouchListener { _, _ -> if (barsHidden) { scrollAccum = 0; setBarsHidden(false) }; false }
        root.addView(wrap, FrameLayout.LayoutParams(-1, dp(54), Gravity.BOTTOM).apply {
            leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(8) })
        updateShield()
    }
    private fun showUtilityMenu() {
        menuOpenFreeze = true; blurEnabledState = null; refreshBlurState()
        glassBackdrops.forEach { it.scrollingFreeze = true }
        // Denser glass menu: no extra backdrop capture, readable text and
        // scrollable rows. It remains anchored above ••• even in landscape.
        val dark = Theme.dark(this)
        val titleColor = Theme.text(this)
        val subtitleColor = if (dark) 0xB8FFFFFF.toInt() else 0xFF475569.toInt()
        lateinit var popup: PopupWindow
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            val header = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(2), 0)
                addView(label("Tiện ích", 17f, titleColor, true),
                    LinearLayout.LayoutParams(0, -2, 1f))
                addView(ImageButton(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_player_close); setColorFilter(titleColor)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(11), dp(11), dp(11), dp(11))
                    contentDescription = "Đóng tiện ích"
                    background = glassTouch(this@MainActivity, 22, dark)
                    setOnClickListener { popup.dismiss() }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            }
            addView(header, LinearLayout.LayoutParams(-1, dp(44)))
        }
        fun row(icon: Int, title: String, subtitle: String? = null, tick: Boolean = false, click: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(10))
                minimumHeight = dp(48)
                isClickable = true; isFocusable = true
                background = glassTouch(this@MainActivity, 16, dark)
                setOnClickListener { popup.dismiss(); click() }
            }
            r.addView(ImageView(this).apply { setImageResource(icon); setColorFilter(titleColor) },
                LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(12) })
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label(title, 15f, titleColor))
            if (subtitle != null) texts.addView(label(subtitle, 12f, subtitleColor))
            r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            if (tick) r.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_menu_check); setColorFilter(Theme.accent(this@MainActivity)) },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(8) })
            col.addView(r)
        }
        // Thứ tự đúng iOS: KinoX VIP / Cài đặt / Ép tối / Máy tính / Vượt chặn / Đã tải / Lịch sử
        val licMenuState = licenseManager.tickRemaining()
        val vipNow = licMenuState.isVip && licenseManager.isVipActiveNow()
        row(R.drawable.ic_menu_shield, "KinoX VIP",
            if (vipNow) "VIP đang hoạt động • Còn ${LicenseManager.formatVipRemaining(licMenuState.vipRemainingSec)}"
            else licMenuState.statusMessage, vipNow) {
            openVipSheet()
        }
        row(R.drawable.ic_menu_settings, "Cài đặt") { showSettings() }
        if (!isIncognitoActive() && lastClosedRegularTab != null)
            row(R.drawable.ic_nav_history, "Mở lại tab vừa đóng") { reopenClosedRegularTab() }
        row(R.drawable.ic_menu_moon, "Ép nền tối web", null, Prefs.forceDarkWeb) { setForceDark(!Prefs.forceDarkWeb) }
        row(R.drawable.ic_menu_desktop, "Chế độ Máy tính", null, Prefs.desktopSite) { setDesktopSite(!Prefs.desktopSite) }
        val bypassState = when (BypassManager.effectiveMode()) {
            BypassMode.OFF -> "Tắt"; BypassMode.DPI -> "DPI"; else -> "Proxy" }
        row(R.drawable.ic_menu_shield, "Vượt chặn mạng", bypassState) { showSettings() }
        row(R.drawable.ic_menu_download, "Phim đã tải") {
            startActivity(Intent(this, DownloadsActivity::class.java)) }
        row(R.drawable.ic_menu_history, "Lịch sử xem") { showHistory() }
        // Context actions only appear on a loaded web page, not on Home.
        val pageForQc = webView.url ?: currentPageUrl
        val hasPage = pageForQc.startsWith("http") && home.visibility != View.VISIBLE
        if (hasPage) {
            val qcLevel = AdBlockManager.levelFor(pageForQc)
            row(R.drawable.ic_menu_shield, "Chặn QC trang này",
                qcLevel.label, qcLevel != AdBlockLevel.OFF) {
                showAdBlockLevelDialog(pageForQc)
            }
            // The same per-site VIP policy remains in force.
            val profile = ProxyProfiles.profileFor(pageForQc)
            row(R.drawable.ic_menu_shield, "Hồ sơ vượt chặn trang này",
                when {
                    !licenseManager.hasBypassProxyRelay() -> "VIP — lưu hồ sơ theo trang"
                    profile != null -> "Đã lưu: ${profile.name}"
                    else -> "Chưa lưu"
                }, profile != null && licenseManager.hasBypassProxyRelay()) {
                if (!licenseManager.hasBypassProxyRelay()) {
                    openVipSheet(KinoXFeature.BYPASS_PROXY_RELAY)
                    return@row
                }
                showProxyProfileDialog(pageForQc)
            }
        }
        val visible = android.graphics.Rect()
        root.getWindowVisibleDisplayFrame(visible)
        val anchorPosition = IntArray(2)
        btnMoreMenu.getLocationOnScreen(anchorPosition)
        val menuWidth = minOf(dp(300), (visible.width() - dp(24)).coerceAtLeast(dp(160)))
        val menuMaxHeight = (anchorPosition[1] - visible.top - dp(12)).coerceAtLeast(dp(48))
        col.measure(View.MeasureSpec.makeMeasureSpec(menuWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val menuHeight = minOf(col.measuredHeight, menuMaxHeight)
        val scroll = ScrollView(this).apply {
            background = liquidGlass(this@MainActivity, 26, GlassStyle.REGULAR, dark)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            addView(col, FrameLayout.LayoutParams(-1, -2))
        }
        popup = PopupWindow(scroll, menuWidth, menuHeight, true).apply {
            isFocusable = true; isOutsideTouchable = true; elevation = dp(12).toFloat()
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        popup.setOnDismissListener {
            menuOpenFreeze = false
            handler.postDelayed({ glassBackdrops.forEach { it.scrollingFreeze = false; it.invalidate() }
                blurEnabledState = null; refreshBlurState() }, 300)
        }
        popup.showAsDropDown(btnMoreMenu, 0, -(menuHeight + btnMoreMenu.height + dp(8)), Gravity.END)
    }
    private fun showAdBlockLevelDialog(page: String) {
        val cur = AdBlockManager.levelFor(page)
        val hasFull = licenseManager.hasFullAdBlock()
        val vipSuffix = if (hasFull) "" else " [VIP]"
        val labels = arrayOf(
            "Tắt cho trang này (anti-adblock)", "Nhẹ — tracker/quảng cáo cơ bản",
            "Vừa — thêm pop-under & lớp phủ$vipSuffix", "Mạnh — thêm banner fixed/GIF$vipSuffix",
            if (cur == AdBlockLevel.OFF) "Bật nhanh lại nấc ${KinoXVipGate.effectiveAdBlockLevel(Prefs.adBlockLastLevel, hasFull).label}"
            else "Tắt nhanh chặn QC trang này")
        AlertDialog.Builder(this).setTitle("Chặn quảng cáo — nấc ${cur.label}")
            .setItems(labels) { _, i ->
                val next = when (i) {
                    0 -> AdBlockLevel.OFF; 1 -> AdBlockLevel.LIGHT
                    2 -> AdBlockLevel.MEDIUM; 3 -> AdBlockLevel.STRICT
                    else -> if (cur == AdBlockLevel.OFF) KinoXVipGate.effectiveAdBlockLevel(Prefs.adBlockLastLevel, hasFull) else AdBlockLevel.OFF
                }
                if (next.ordinal > AdBlockLevel.LIGHT.ordinal && !hasFull) {
                    openVipSheet(KinoXFeature.FULL_ADBLOCK)
                    return@setItems
                }
                AdBlockManager.setLevelForHost(page, next)
                toast("Chặn QC trang này: ${next.label}")
                webView.reload()
            }.setNegativeButton("Hủy", null).show()
    }
    private fun showProxyProfileDialog(page: String) {
        if (!licenseManager.hasBypassProxyRelay()) {
            openVipSheet(KinoXFeature.BYPASS_PROXY_RELAY)
            return
        }
        val host = AdBlockManager.hostOf(page)
        val cur = ProxyProfiles.profileFor(page)
        val labels = arrayOf(
            "Lưu mode hiện tại (${BypassManager.effectiveMode().name}) cho $host",
            "Xóa hồ sơ của $host")
        AlertDialog.Builder(this)
            .setTitle("Hồ sơ Vượt chặn" + if (cur != null) " — đang lưu ${cur.name}" else "")
            .setItems(labels) { _, i ->
                if (i == 0) {
                    ProxyProfiles.save(page, BypassManager.effectiveMode())
                    lastProxyProfileHost = host
                    toast("Đã lưu hồ sơ ${BypassManager.effectiveMode().name} cho $host")
                } else {
                    ProxyProfiles.clear(page)
                    if (lastProxyProfileHost == host) lastProxyProfileHost = ""
                    toast("Đã xóa hồ sơ Vượt chặn của $host")
                }
            }.setNegativeButton("Hủy", null).show()
    }
    /** Điều hướng tới host có hồ sơ: tự áp mode qua BypassManager, guard chống reload-loop.
     *  Đường proxy riêng của Trình phát (ProxyHttpDataSource) đọc BypassManager.currentProxyForPlayer()
     *  nên tự đi theo hồ sơ, không sửa luồng phát. */
    private fun maybeApplyProxyProfile(url: String?) {
        if (!licenseManager.hasBypassProxyRelay()) return
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        val host = AdBlockManager.hostOf(url); if (host.isBlank()) return
        val profile = ProxyProfiles.profileFor(url) ?: return
        if (profile == BypassManager.effectiveMode() || host == lastProxyProfileHost) return
        lastProxyProfileHost = host
        when {
            profile == BypassMode.AUTO_PROXY && BypassManager.autoHost.isBlank() -> huntProxy()
            profile == BypassMode.MANUAL_PROXY &&
                (BypassManager.manualHost.isBlank() || BypassManager.manualPort <= 0) ->
                toast("Hồ sơ $host cần proxy tay — nhập Host/Port trong Cài đặt")
            else -> {
                BypassManager.mode = profile; BypassManager.apply(); updateShield()
                toast("Đã áp hồ sơ Vượt chặn ${profile.name} cho $host")
                val now = System.currentTimeMillis()
                if (now > proxyReloadGuardUntil) {
                    proxyReloadGuardUntil = now + 8000
                    handler.postDelayed({ if (!isFinishing && !isDestroyed) webView.reload() }, 350)
                }
            }
        }
    }
    private fun showVideoPicker() {
        val videos = detectedVideos.sortedWith(compareByDescending<DetectedVideo> { it.score }
            .thenByDescending { it.timestamp })
        if (videos.size < 2) { toast("Trang này chỉ có 1 video hợp lệ"); return }
        val labels = videos.map { v ->
            val dur = if (v.duration > 0) fmtTime(v.duration) else "--:--"
            val host = Uri.parse(v.url).host ?: ""
            "${v.title.ifBlank { host }} • $dur${if (v.isHLS) " • HLS" else ""}" +
                if (v.isPlaying || v.url == detectedVideoUrl) " (Đang xem)" else ""
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Chọn video để phát")
            .setItems(labels) { _, i -> openPlayer(videos[i]) }
            .setNegativeButton("Hủy", null).show()
    }
    /** YouTube feed/trang chủ: ẩn nút Trình phát, chỉ /watch|/shorts|/live|/embed. */
    private fun isYouTubeNonWatchPage(): Boolean {
        val u = runCatching { Uri.parse(webView.url ?: currentPageUrl) }.getOrNull() ?: return false
        val host = u.host ?: ""; val path = u.path ?: ""
        return (host == "youtube.com" || host.endsWith(".youtube.com")) &&
            !path.startsWith("/watch") && !path.startsWith("/shorts") &&
            !path.startsWith("/live") && !path.startsWith("/embed")
    }
    private fun buttonAllowed(): Boolean =
        ::floatingBtn.isInitialized && ::webView.isInitialized && ::home.isInitialized &&
            home.visibility != View.VISIBLE && !theater && !nativePlayerOpening && nativePlayerWebView == null && customView == null && !isYouTubeNonWatchPage()

    private fun showFloatingBtn() {
        if (!buttonAllowed()) return
        if (videoRect == null || android.os.SystemClock.uptimeMillis() - videoRectAt > 5000)
            requestVideoRect()
        else if (videoButtonCycle.phase(android.os.SystemClock.uptimeMillis()) != VideoButtonCycle.Phase.HIDDEN)
            renderVideoButton()
    }
    private fun requestVideoRect() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - rectRequestedAt < 350L) return
        rectRequestedAt = now
        runCatching { webView.evaluateJavascript("if(window.__kinoxRect)window.__kinoxRect();", null) }
    }
    private fun videoBounds(): FloatArray? {
        val r = videoRect ?: return null
        if (android.os.SystemClock.uptimeMillis() - videoRectAt > 6500 || webView.width <= 0 || r[4] <= 0f) return null
        val w = IntArray(2); val rootPos = IntArray(2)
        webView.getLocationOnScreen(w); root.getLocationOnScreen(rootPos)
        val scale = webView.width / r[4]
        val x = (w[0] - rootPos[0]).toFloat()
        val y = (w[1] - rootPos[1] + webView.paddingTop).toFloat()
        return floatArrayOf(x + r[0]*scale, y + r[1]*scale, x + r[2]*scale, y + r[3]*scale)
    }
    private fun renderVideoButton() {
        handler.removeCallbacks(buttonTick)
        if (!::floatingBtn.isInitialized) return
        val now = android.os.SystemClock.uptimeMillis()
        val phase = videoButtonCycle.phase(now)
        val bounds = if (buttonAllowed()) videoBounds() else null
        if (phase == VideoButtonCycle.Phase.HIDDEN || bounds == null) {
            floatingBtn.visibility = View.GONE; return
        }
        val compact = phase == VideoButtonCycle.Phase.ICON
        val width = dp(48)
        val height = dp(48)
        floatingBtn.compact = compact
        var bottom = root.height - navInset
        if (::toolbarWrap.isInitialized && toolbarWrap.visibility == View.VISIBLE && !toolbarHidden)
            bottom = minOf(bottom, toolbarWrap.top)
        val top = if (addressBar.visibility == View.VISIBLE) addressBar.bottom else statusInset
        val pos = VideoButtonGeometry.inside(bounds[0], bounds[1], bounds[2], bounds[3],
            root.width, top, bottom, width, height, dp(8), dp(48))
        if (pos == null) floatingBtn.visibility = View.GONE
        else {
            val lp = floatingBtn.layoutParams as FrameLayout.LayoutParams
            if (lp.width != width || lp.height != height || lp.leftMargin != pos.first || lp.topMargin != pos.second) {
                lp.width = width; lp.height = height; lp.leftMargin = pos.first; lp.topMargin = pos.second
                floatingBtn.layoutParams = lp
            }
            floatingBtn.visibility = View.VISIBLE
        }
        videoButtonCycle.nextDelay(now)?.let { handler.postDelayed(buttonTick, it) }
    }
    private fun clearVideoButton() {
        handler.removeCallbacks(buttonTick)
        videoButtonCycle.reset(); videoRect = null; videoRectAt = 0; rectRequestedAt = -1000L
        val wasPlaying = videoRectPlaying
        videoRectPlaying = false
        videoRectIsFrame = false
        NetworkWorkState.browserStreaming = false
        if (::floatingBtn.isInitialized) floatingBtn.visibility = View.GONE
        if (wasPlaying && ::addressBar.isInitialized) refreshBlurState()
    }
    private fun touchInWeb(rawX: Float, rawY: Float): Boolean {
        if (!buttonAllowed()) return false
        val pos = IntArray(2); webView.getLocationOnScreen(pos)
        if (rawX < pos[0] || rawX > pos[0]+webView.width ||
            rawY < pos[1]+webView.paddingTop || rawY > pos[1]+webView.height-webView.paddingBottom) return false
        val origin = IntArray(2); root.getLocationOnScreen(origin)
        val x = rawX-origin[0]; val y = rawY-origin[1]
        if (addressBar.visibility == View.VISIBLE && x >= addressBar.left && x <= addressBar.right &&
            y >= addressBar.top && y <= addressBar.bottom) return false
        return !(toolbarWrap.visibility == View.VISIBLE && !toolbarHidden && y >= toolbarWrap.top)
    }
    private fun requestVideoRectForTap(rawX: Float, rawY: Float) {
        if (!touchInWeb(rawX,rawY) || webView.width <= 0) return
        val pos=IntArray(2); webView.getLocationOnScreen(pos)
        val x=(rawX-pos[0])/webView.width; val y=(rawY-pos[1]-webView.paddingTop)/webView.width
        if (!x.isFinite() || !y.isFinite()) return
        // Ask only on a genuine tap. The script checks the rendered video
        // bounds before reopening the cycle; taps on other page UI do nothing.
        webView.evaluateJavascript("if(window.__kinoxRectAt)window.__kinoxRectAt($x*innerWidth,$y*innerWidth);",null)
    }
    private fun touchInVideo(rawX: Float, rawY: Float): Boolean {
        if (!buttonAllowed()) return false
        val b = videoBounds() ?: return false
        val origin = IntArray(2); root.getLocationOnScreen(origin)
        val x = rawX - origin[0]; val y = rawY - origin[1]
        if (addressBar.visibility == View.VISIBLE && x >= addressBar.left && x <= addressBar.right &&
            y >= addressBar.top && y <= addressBar.bottom) return false
        if (toolbarWrap.visibility == View.VISIBLE && !toolbarHidden && y >= toolbarWrap.top) return false
        return x >= b[0] && x <= b[2] && y >= b[1] && y <= b[3]
    }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchVideoX = ev.rawX; touchVideoY = ev.rawY
                touchStartedInVideo = touchInVideo(ev.rawX, ev.rawY)
                touchStartedInWeb = touchInWeb(ev.rawX, ev.rawY)
            }
            MotionEvent.ACTION_UP -> {
                val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                if (kotlin.math.abs(ev.rawX-touchVideoX) <= slop &&
                    kotlin.math.abs(ev.rawY-touchVideoY) <= slop) {
                    if (touchStartedInVideo && touchInVideo(ev.rawX, ev.rawY)) {
                        videoButtonCycle.touch(android.os.SystemClock.uptimeMillis()); renderVideoButton()
                        requestVideoRect()
                    } else if (touchStartedInWeb) requestVideoRectForTap(ev.rawX,ev.rawY)
                }
                touchStartedInVideo = false; touchStartedInWeb = false
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                if (kotlin.math.abs(ev.rawX-touchVideoX) > slop || kotlin.math.abs(ev.rawY-touchVideoY) > slop) {
                    touchStartedInVideo = false; touchStartedInWeb = false
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> { touchStartedInVideo = false; touchStartedInWeb = false }
        }
        return super.dispatchTouchEvent(ev)
    }
    private fun buildFloating() {
        floatingBtn = PlayerGlassButton(this).apply {
            visibility = View.GONE
            contentDescription = "Mở Trình phát KinoX"
            setOnClickListener { openPlayer() }
            setOnLongClickListener { showVideoPicker(); true }
        }
        root.addView(floatingBtn, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.LEFT))
        floatingBtn.elevation = dp(5).toFloat()
    }
    private fun buildTheaterOverlay() {
        theaterOverlay = TheaterOverlayView(this).apply {
            vividAvailable = { theaterVividAvailable }
            profileVolumeAvailable = { theaterProfileVideoAccessible && customView == null }
            onWatchingProfile = { profile ->
                theaterWatchingProfile = profile
                WatchingProfileStore.save(theaterWatchingSite, profile)
                applyTheaterWatchingProfile()
            }
            onExit = { exitTheater() }
            onControlsHidden = { restoreVideoImmersive() }
            onNextEpisode = { nextEpisodeUrl?.let { openNextEpisode(it) } }
            onDownload = { downloadCurrent() }
            onTogglePlay = { theaterCmd("playpause", 0.0) }
            onSeekTo = { theaterCmd("seekto", it) }
            onSeekBy = { theaterCmd("seekby", it) }
            onRate = { theaterCmd("rate", it.toDouble()) }
            onAspect = { fill -> theaterCmd("aspect", if (fill) 1.0 else 0.0) }
            onPauseRequest = { theaterCmd("pause", 0.0) }
            onRepeat = { loop -> theaterCmd("loop", if (loop) 1.0 else 0.0) }
            onPip = { enterTheaterPip() }
            onRotate = {
                requestedOrientation =
                    if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            onBrightness = { delta ->
                val attrs = window.attributes
                val cur = if (attrs.screenBrightness < 0f) 0.5f else attrs.screenBrightness
                val next = (cur + delta).coerceIn(0.01f, 1f)
                attrs.screenBrightness = next; window.attributes = attrs; next
            }
            onVolume = { delta ->
                val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                val next = (cur + (delta * max).toInt().let { if (it == 0) (if (delta > 0) 1 else -1) else it })
                    .coerceIn(0, max)
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, next, 0)
                if (max > 0) next.toFloat() / max else 0f
            }
        }
        theaterContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            elevation = 100f
            visibility = View.GONE
            setPadding(0, 0, 0, 0)
            isClickable = false
        }
        theaterWatchingTint = View(this).apply {
            isClickable = false; isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        theaterContainer.addView(theaterWatchingTint, FrameLayout.LayoutParams(-1, -1))
        theaterContainer.addView(theaterOverlay, FrameLayout.LayoutParams(-1, -1))
        theaterLoading = PlaybackLoadingView(this) { exitTheater() }.apply { visibility = View.GONE }
        theaterContainer.addView(theaterLoading, FrameLayout.LayoutParams(-1, -1))
        root.addView(theaterContainer, FrameLayout.LayoutParams(-1, -1))
    }
    private fun beginTheaterWatchingProfile() {
        if (theaterOriginalBrightness == null) theaterOriginalBrightness = window.attributes.screenBrightness
        theaterWatchingSite = watchingSiteHost(webView.url ?: currentPageUrl, isIncognitoActive())
        theaterWatchingProfile = WatchingProfileStore.load(theaterWatchingSite)
        theaterOverlay.watchingProfile = theaterWatchingProfile
        theaterOverlay.rememberWatchingSite = theaterWatchingSite != null
        theaterProfileVideoAccessible = false
        theaterVividAvailable = false; theaterVividApplied = false
        applyTheaterWatchingProfile()
    }

    private fun applyTheaterWatchingProfile() {
        val access = theaterProfileVideoAccessible && customView == null
        theaterVividAvailable = access && Build.VERSION.SDK_INT >= 29 && !NetworkWorkState.snapshot(this).constrained
        val mode = theaterWatchingProfile.effectiveMode(theaterVividAvailable)
        watchingBrightness(window, theaterWatchingProfile.brightness,
            theaterOriginalBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        watchingTintView(theaterWatchingTint, mode)
        theaterVividApplied = mode == WatchingMode.VIVID
        lastVividCheckAt = android.os.SystemClock.elapsedRealtime()
        if (access) {
            val target = theaterWebView ?: webView
            val vivid = if (theaterVividApplied) "true" else "false"
            val volume = theaterWatchingProfile.volume
            // Fixed booleans/integers only; never inject arbitrary profile text or URL.
            target.evaluateJavascript("if(window.__kinoxWatchProfile)window.__kinoxWatchProfile($vivid,$volume);", null)
        }
    }

    private fun endTheaterWatchingProfile() {
        theaterOriginalBrightness?.let { watchingBrightness(window, -1, it) }
        theaterOriginalBrightness = null
        if (::theaterWatchingTint.isInitialized) watchingTintView(theaterWatchingTint, WatchingMode.NATURAL)
        theaterWatchingSite = null; theaterProfileVideoAccessible = false
        theaterVividAvailable = false; theaterVividApplied = false
        theaterWatchingProfile = WatchingProfile()
    }

    private fun theaterCmd(type: String, value: Double) {
        val target = theaterWebView ?: webView
        target.evaluateJavascript(
            "if(window.__kinoxCmd)window.__kinoxCmd('$type',$value);", null)
    }
    private fun enterTheaterPip() {
        try {
            enterPictureInPictureMode(android.app.PictureInPictureParams.Builder()
                .setAspectRatio(android.util.Rational(16, 9)).build())
        } catch (e: Exception) { toast("Thiết bị không hỗ trợ PiP") }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        restoreVideoImmersive()
        // v1.2.9: xoay ngang/fullscreen ẩn bars hết đè video; dọc khôi phục + relayout hết lệch khung.
        val landscape = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (::addressBar.isInitialized) addressBar.visibility =
            if ((theater || customView != null) ||
                (::home.isInitialized && home.visibility == View.VISIBLE &&
                    !(::urlField.isInitialized && urlField.hasFocus()))) View.GONE else View.VISIBLE
        if (::toolbarWrap.isInitialized) toolbarWrap.visibility =
            if (theater || customView != null) View.GONE
            else if (toolbarHidden) View.INVISIBLE else View.VISIBLE
        if (!theater && customView == null && ::home.isInitialized && home.visibility != View.VISIBLE) showFixedAddress()
        if (!landscape && ::toolbarWrap.isInitialized && !toolbarHidden) { toolbarWrap.translationY = 0f; toolbarWrap.alpha = 1f }
        if (!theater && customView == null) runCatching { layoutBars() }
        if (::theaterOverlay.isInitialized) { theaterOverlay.requestLayout(); theaterOverlay.invalidate() }
        if (::floatingBtn.isInitialized) floatingBtn.requestLayout()
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean,
                                               newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::theaterOverlay.isInitialized)
            theaterOverlay.visibility = if (isInPictureInPictureMode) View.GONE
                else if (theater && theaterReady) View.VISIBLE else View.GONE
        if (!isInPictureInPictureMode) restoreVideoImmersive()
    }
    private fun restoreVideoImmersive() {
        if ((theater || customView != null) && !isInPictureInPictureMode && !isFinishing) enterFullscreen()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { restoreVideoImmersive(); scheduleOpticalBands() }
        else clearOpticalBands()
    }
    private fun enterFullscreen() {
        if (::theaterContainer.isInitialized) theaterContainer.setPadding(0, 0, 0, 0)
        immersiveVideo(window)
    }
    private fun exitFullscreen() {
        // Match the edge-to-edge root installed in onCreate; layoutBars owns the insets.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            window.attributes = attrs
        }
        WindowInsetsControllerCompat(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }
    private fun hideSystemBars() = enterFullscreen()
    private fun showSystemBars() = exitFullscreen()
    private fun buildSuggest() {
        suggestBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE
            background = glass(dp(16).toFloat(), if (Theme.dark(this@MainActivity)) Color.argb(235, 19, 24, 36) else Color.WHITE)
            setPadding(dp(14), dp(8), dp(14), dp(8)) }
        root.addView(suggestBox, FrameLayout.LayoutParams(-1, -2).apply {
            leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(120); gravity = Gravity.BOTTOM })
    }
    private fun showSuggestions(q: String) {
        suggestionTask?.let { handler.removeCallbacks(it) }
        if (!::suggestBox.isInitialized) return
        if (q.isBlank() || !urlField.hasFocus()) { suggestBox.visibility = View.GONE; return }
        val task = Runnable { if (urlField.hasFocus() && urlField.text.toString() == q) renderSuggestions(q) }
        suggestionTask = task; handler.postDelayed(task, 120)
    }
    private fun renderSuggestions(q: String) {
        if (q.isBlank() || !urlField.hasFocus()) { suggestBox.visibility = View.GONE; return }
        val matches = (WatchHistoryManager.all().map { it.title to it.url } + SpeedDialManager.all().map { it.title to it.url })
            .filter { it.first.contains(q, true) || it.second.contains(q, true) }.distinctBy { it.second }.take(5)
        if (matches.isEmpty()) { suggestBox.visibility = View.GONE; return }
        suggestBox.removeAllViews()
        suggestBox.addView(label("GỢI Ý & LỊCH SỬ", 11f, Theme.sub(this), true))
        for ((title, url) in matches) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8))
                setOnClickListener { suggestBox.visibility = View.GONE; openHistoryUrl(url) } }
            row.addView(label(title.ifBlank { url }, 15f, Theme.text(this)))
            row.addView(label(url, 12f, Theme.sub(this)))
            suggestBox.addView(row)
        }
        suggestBox.visibility = View.VISIBLE
    }
    private fun layoutBars() {
        val fullscreen = theater || customView != null
        val topSafe = statusInset.coerceAtLeast(0)
        val navSafe = navInset.coerceAtLeast(0)
        // Reserve the entire 48dp pill + 2dp progress row + top/bottom gutters.
        val topPad = BrowserChromeGeometry.contentTop(topSafe, dp(4), dp(48), dp(2), dp(4))
        val botPad = BrowserChromeGeometry.contentBottom(navSafe, dp(54), dp(8), dp(8),
            !toolbarHidden && !keyboardVisible)
        (addressBar.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = topSafe + dp(4); bottomMargin = 0
            leftMargin = maxOf(dp(12), cutoutInset); rightMargin = leftMargin
        }
        addressBar.requestLayout()
        (toolbarWrap.layoutParams as FrameLayout.LayoutParams).apply {
            bottomMargin = navSafe + dp(8)
            leftMargin = maxOf(dp(16), cutoutInset); rightMargin = leftMargin
        }
        toolbarWrap.requestLayout()
        // Only reserve OS status/navigation insets in the native viewport.
        // Real web content now renders beneath both floating capsules.
        val margin = if (fullscreen) 0 else topSafe
        val bottom = if (fullscreen || keyboardVisible) 0 else navSafe
        val lp = webContainer.layoutParams as FrameLayout.LayoutParams
        if (lp.topMargin != margin || lp.bottomMargin != bottom) {
            chromeResizeUntil = android.os.SystemClock.uptimeMillis() + 220L
            lp.topMargin = margin; lp.bottomMargin = bottom; webContainer.layoutParams = lp
        }
        webContainer.setPadding(0, 0, 0, 0)
        TabManager.tabs.forEach { if (it.webView.paddingTop != 0) it.webView.setPadding(0, 0, 0, 0) }
        home.setPadding(0, topPad, 0, if (keyboardVisible) 0 else botPad)
        scheduleWebChrome(!isScrolling)
        if (::floatingBtn.isInitialized && floatingBtn.visibility == View.VISIBLE) renderVideoButton()
    }
    private fun applyTheme() {
        val grad = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Theme.bgTop(this), Theme.bgBottom(this)))
        root.background = grad; home.background = grad
        window.statusBarColor = Theme.bgTop(this); window.navigationBarColor = Theme.bg(this)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !Theme.dark(this@MainActivity)
            isAppearanceLightNavigationBars = !Theme.dark(this@MainActivity)
        }
        if (::toolbar.isInitialized) {
            val dark = Theme.dark(this)
            for (i in 0 until toolbar.childCount) {
                val child = toolbar.getChildAt(i)
                if (child is ImageButton) child.setColorFilter(Theme.text(this))
                child.background = glassTouch(this, 27, dark)
            }
            tabCountLabel.setTextColor(Theme.text(this))
            tabCountLabel.setShadowLayer(if (dark) 1.5f else 0f, 0f, 1f, Color.argb(90, 0, 0, 0))
            tabSquare.background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat(); setColor(Color.TRANSPARENT)
                setStroke((1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1), Theme.text(this@MainActivity))
            }
            urlField.setTextColor(Theme.text(this))
            urlField.setHintTextColor(Theme.sub(this))
            addressSearchIcon.setColorFilter(Theme.sub(this))
            reloadBtn.setColorFilter(Theme.sub(this))
            pinBtn.setColorFilter(if (SpeedDialManager.contains(webView.url ?: "")) Theme.accent(this) else Theme.sub(this))
            applyGlassTransparency()
        }
        updateShield()
    }
    private fun updateShield() {
        if (!::bypassDot.isInitialized) return
        when (BypassManager.effectiveMode()) {
            BypassMode.OFF -> bypassDot.visibility = View.GONE
            BypassMode.DPI -> {
                bypassDot.visibility = View.VISIBLE
                (bypassDot.background as? GradientDrawable)?.setColor(Color.parseColor("#38BDF8"))
            }
            else -> {
                bypassDot.visibility = View.VISIBLE
                (bypassDot.background as? GradientDrawable)?.setColor(Color.parseColor("#F59E0B"))
            }
        }
    }
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------- Smart sniffer state (thread-safe) ----------
    private fun resetDetectedVideos() {
        clearVideoButton()
        playbackRoute.reset()
        playbackSessionId++; Prefs.sessionCounter = playbackSessionId
        blobOnlySource = false
        detectedVideos.clear(); detectedVideoUrl = null
        detectedVideoHeaders = emptyMap(); streamPriority = Int.MAX_VALUE
        bestVideoScore = Int.MIN_VALUE
    }
    private fun isAdVideoUrl(url: String): Boolean {
        val u = url.lowercase()
        val words = listOf("banner","ads","advert","promo","sponsor","popup","doubleclick",
            "exoclick","gif","preview","short_ad","vast","vpaid")
        if (words.any { u.contains(it) }) return true
        return Regex("(^|[^a-z0-9])(bet|88|club)([^a-z0-9]|$)").containsMatchIn(u)
    }
    /** Thêm/cập nhật ứng viên; mp4 ngắn không ghi đè m3u8 chính nhờ so điểm. Trả về true nếu là best mới. */
    private fun upsertDetectedVideo(candidate: DetectedVideo): Boolean {
        if (candidate.url.isBlank() || isAdVideoUrl(candidate.url)) return false
        if (candidate.url.startsWith("blob:")) { blobOnlySource = true; return false }
        if (!mediaCandidate(candidate.url)) return false
        if (candidate.sessionId != 0L && candidate.sessionId != playbackSessionId) return false
        if (candidate.pageUrl.isNotBlank() && currentPageUrl.isNotBlank() &&
            mainDomain(Uri.parse(candidate.pageUrl).host) != mainDomain(Uri.parse(currentPageUrl).host) &&
            candidate.frameHost.isBlank()) return false
        if (candidate.duration > 0 && candidate.duration < 30 && candidate.score < 150) return false
        val existing = detectedVideos.firstOrNull { it.url == candidate.url }
        if (existing == null) detectedVideos.add(candidate) else {
            existing.title = candidate.title.ifBlank { existing.title }
            if (candidate.duration > 0) existing.duration = candidate.duration
            if (candidate.headers.isNotEmpty()) existing.headers = candidate.headers
            existing.timestamp = candidate.timestamp
            existing.score = maxOf(existing.score, candidate.score)
            existing.isPlaying = candidate.isPlaying
        }
        val best = detectedVideos.maxWithOrNull(compareBy<DetectedVideo>({ it.score }, { it.timestamp })) ?: return false
        val changed = detectedVideoUrl != best.url
        detectedVideoUrl = best.url
        if (best.headers.isNotEmpty()) detectedVideoHeaders = best.headers
        streamPriority = if (best.isHLS) 1 else 2
        bestVideoScore = best.score
        return changed
    }

    // ---------- Home ----------
    private fun showHome() {
        clearOpticalBands()
        clearVideoButton()
        barsHidden = false; scrollAccum = 0
        // Start Page: ẩn addressBar, chỉ hiện khi chạm search giả / hideHome.
        if (::urlField.isInitialized && urlField.hasFocus()) {
            urlField.clearFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(urlField.windowToken, 0)
        }
        addressBar.animate().cancel(); addressBar.translationY = 0f; addressBar.alpha = 1f; addressBar.scaleX = 1f; addressBar.scaleY = 1f; (addressBar.layoutParams as FrameLayout.LayoutParams).width = FrameLayout.LayoutParams.MATCH_PARENT; islandSavedUrl?.let { urlField.setText(it); islandSavedUrl = null }
        addressBar.visibility = View.GONE
        toolbarWrap.animate().cancel(); toolbarWrap.translationY = 0f; toolbarWrap.alpha = 1f
        toolbarHidden = false; toolbarScrollAccum = 0
        toolbarWrap.visibility = if (keyboardVisible) View.INVISIBLE else View.VISIBLE
        home.visibility = View.VISIBLE; homeGlow?.visibility = View.VISIBLE; floatingBtn.visibility = View.GONE
        activeTab()?.homeVisible = true
        if (webView.url.isNullOrBlank()) webView.visibility = View.GONE
        buildHome(); layoutBars(); syncAddressChrome()
    }
    private fun hideHome() {
        home.visibility = View.GONE; homeGlow?.visibility = View.GONE; webView.visibility = View.VISIBLE
        collapseIslandFixed() // v1.3.3: vào web Island nhỏ cố định giữa trên
        activeTab()?.homeVisible = false
        syncAddressChrome()
    }
    private fun buildHome() {
        // Ambient glow nằm dưới Home (trên webContainer), phủ toàn màn hình.
        homeGlow?.let { (it.parent as? ViewGroup)?.removeView(it) }
        homeGlow = AmbientGlowView().apply { visibility = home.visibility }
        root.addView(homeGlow, root.indexOfChild(home), FrameLayout.LayoutParams(-1, -1))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(24)); gravity = Gravity.CENTER_HORIZONTAL }
        // Cụm header Start Page: logo chữ + subtitle + search giả kính.
        // buildHome tạo header mới mỗi lần, homeHeaderGroup luôn trỏ view hiện tại.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        }
        homeHeaderGroup = header
        header.addView(label("KinoX", 40f, Theme.text(this), true).apply {
            gravity = Gravity.CENTER
            setShadowLayer(24f, 0f, 0f, Color.argb(95, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) }
        })
        header.addView(label("Trình duyệt thông minh", 14f, Theme.sub(this)).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(10) }
        })
        homeVipBadge = TextView(this).apply {
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(6), dp(14), dp(6))
            isClickable = true
            setOnClickListener { openVipSheet() }
        }
        updateHomeVipBadge()
        header.addView(homeVipBadge, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(16)
        })
        val fakeSearch = FrameLayout(this).apply {
            isClickable = true; contentDescription = "Tìm kiếm hoặc nhập URL"
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Color.TRANSPARENT) }
            setOnClickListener {
                homeHeaderGroup?.visibility = View.INVISIBLE
                addressBar.visibility = View.VISIBLE
                urlField.setText("")
                urlField.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(urlField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        fakeSearch.addView(glassBackdrop(24), FrameLayout.LayoutParams(-1, -1))
        val fakeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            elevation = dp(2).toFloat(); translationZ = dp(2).toFloat()
            setPadding(dp(16), 0, dp(16), 0)
        }
        fakeRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_nav_search)
            setColorFilter(Theme.sub(this@MainActivity)); contentDescription = "Tìm kiếm"
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(10) })
        fakeRow.addView(label("Tìm kiếm hoặc nhập URL", 15f, Theme.text(this)),
            LinearLayout.LayoutParams(0, -2, 1f))
        fakeSearch.addView(fakeRow, FrameLayout.LayoutParams(-1, -1))
        header.addView(fakeSearch, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(28) })
        col.addView(header, LinearLayout.LayoutParams(-1, -2))
        val grid = GridLayout(this).apply { columnCount = 4 }
        for (item in SpeedDialManager.all()) grid.addView(speedCell(item.title, item.url) { navigate(item.url) }
            .apply { setOnLongClickListener { editSpeed(item); true } })
        grid.addView(speedCell("+", "") { addSpeed() })
        col.addView(grid)
        if (Prefs.lastUrl.isNotBlank()) {
            val card = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = glass(dp(16).toFloat(), Theme.card(this@MainActivity)); setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener { openHistoryUrl(Prefs.lastUrl) } }
            card.addView(ImageView(this).apply { setImageResource(R.drawable.ic_nav_history); setColorFilter(Theme.accent(this@MainActivity)) }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(12) })
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label("Lần duyệt web trước", 15f, Theme.text(this), true))
            texts.addView(label(Prefs.lastUrl.removePrefix("https://").take(48), 12f, Theme.accent(this)))
            card.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(label("›", 20f, Theme.sub(this)))
            col.addView(card, LinearLayout.LayoutParams(-1, dp(62)).apply { topMargin = dp(24) })
        }
        val recent = WatchHistoryManager.all().take(5)
        if (recent.isNotEmpty()) {
            col.addView(label("Đang xem dở", 18f, Theme.text(this), true).apply {
                setPadding(0, dp(24), 0, dp(10)); gravity = Gravity.START
                layoutParams = LinearLayout.LayoutParams(-1, -2) })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (h in recent) {
                val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply { cornerRadius = dp(18).toFloat()
                        setColor(if (Theme.dark(this@MainActivity)) Color.argb(26, 255, 255, 255)
                            else Color.argb(235, 255, 255, 255))
                        setStroke(1, if (Theme.dark(this@MainActivity)) Color.argb(46, 255, 255, 255)
                            else Color.argb(28, 15, 23, 42)) }
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                    setOnClickListener { openHistoryUrl(h.url) } }
                card.addView(label(h.title, 14f, Theme.text(this), true).apply { maxLines = 2 })
                card.addView(label("${fmtTime(h.currentTime)} / ${fmtTime(h.duration)}", 12f, Theme.sub(this)))
                card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100; progress = if (h.duration > 0) (h.currentTime * 100 / h.duration).toInt().coerceIn(0, 100) else 0
                    progressTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                    progressBackgroundTintList = ColorStateList.valueOf(Color.argb(46, 255, 255, 255)) },
                    LinearLayout.LayoutParams(-1, dp(3)).apply { topMargin = dp(8) })
                row.addView(card, LinearLayout.LayoutParams(dp(220), dp(96)).apply { rightMargin = dp(12) })
            }
            col.addView(HorizontalScrollView(this).apply { addView(row); isHorizontalScrollBarEnabled = false })
        }
        home.removeAllViews(); home.addView(col, FrameLayout.LayoutParams(-1, -2))
    }
    private fun speedCell(title: String, url: String, click: () -> Unit): LinearLayout {
        val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(8), dp(6), dp(8)); setOnClickListener { click() } }
        val icon = FrameLayout(this).apply {
            background = if (title == "+") GradientDrawable().apply { cornerRadius = dp(18).toFloat()
                setColor(Color.TRANSPARENT); setStroke(2, Theme.sub(this@MainActivity), dp(6).toFloat(), dp(4).toFloat()) }
            else GradientDrawable().apply { cornerRadius = dp(18).toFloat()
                setColor(Theme.card(this@MainActivity)); setStroke(1, Color.argb(45, 255, 255, 255)) } }
        val letter = label(if (title == "+") "+" else title.take(1).uppercase(), 22f, Theme.text(this), true)
            .apply { gravity = Gravity.CENTER }
        icon.addView(letter, FrameLayout.LayoutParams(-1, -1))
        if (url.isNotBlank()) {
            val img = ImageView(this)
            icon.addView(img, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            scope.launch {
                try {
                    val host = Uri.parse(url).host ?: return@launch
                    val bmp = withContext(Dispatchers.IO) {
                        android.graphics.BitmapFactory.decodeStream(
                            URL("https://www.google.com/s2/favicons?domain=$host&sz=128").openStream()) }
                    if (bmp != null) { img.setImageBitmap(bmp); letter.visibility = View.GONE }
                } catch (e: Exception) {}
            }
        }
        cell.addView(icon, LinearLayout.LayoutParams(dp(64), dp(64)))
        cell.addView(label(if (title == "+") "Thêm" else title, 12f, Theme.text(this)).apply {
            maxLines = 1; gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) })
        cell.layoutParams = GridLayout.LayoutParams().apply {
            width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f) }
        return cell
    }
    private fun addSpeed() {
        val t = EditText(this).apply { hint = "Tên" }; val u = EditText(this).apply { hint = "URL" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(t); addView(u) }
        AlertDialog.Builder(this).setTitle("Thêm phím tắt").setView(box)
            .setPositiveButton("Thêm") { _, _ ->
                if (u.text.isNotBlank()) { SpeedDialManager.add(t.text.toString().ifBlank { u.text.toString() }, ensureScheme(u.text.toString())); buildHome() } }
            .setNegativeButton("Hủy", null).show()
    }
    private fun editSpeed(item: SpeedDialItem) {
        AlertDialog.Builder(this).setItems(arrayOf("Sửa", "Bỏ ghim")) { _, i ->
            if (i == 1) { SpeedDialManager.delete(item.id); buildHome() }
            else {
                val t = EditText(this).apply { setText(item.title) }; val u = EditText(this).apply { setText(item.url) }
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(t); addView(u) }
                AlertDialog.Builder(this).setTitle("Sửa phím tắt").setView(box)
                    .setPositiveButton("Lưu") { _, _ ->
                        SpeedDialManager.update(item.copy(title = t.text.toString(), url = ensureScheme(u.text.toString()))); buildHome() }
                    .setNegativeButton("Hủy", null).show()
            }
        }.show()
    }
    private fun togglePin() {
        val url = webView.url ?: return
        val pinned = SpeedDialManager.toggle(webView.title ?: "", url)
        pinBtn.setImageResource(if (pinned) R.drawable.ic_nav_pin_filled else R.drawable.ic_nav_pin); pinBtn.setColorFilter(if (pinned) Theme.accent(this) else Theme.sub(this@MainActivity)); toast(if (pinned) "Đã ghim ra Trang chủ" else "Đã bỏ ghim")
    }

    // ---------- Navigation ----------
    private fun ensureScheme(s: String): String {
        val t = s.trim()
        return if (LinkRouter.isHttp(t)) t else "https://$t"
    }
    // Preserve HTTPS share links, fragments and ports; only retain the existing mobile-host preference.
    private fun browserAddress(raw: String): String {
        val u = Uri.parse(raw)
        if (u.port != -1 || u.userInfo != null) return raw
        val host = u.host.orEmpty().lowercase()
        val mobile = when (host) {
            "www.youtube.com", "youtube.com" -> "m.youtube.com"
            "www.facebook.com", "web.facebook.com", "facebook.com" ->
                if (u.path.orEmpty().startsWith("/share/")) null else "m.facebook.com"
            else -> null
        }
        return if (mobile == null) raw else u.buildUpon().authority(mobile).build().toString()
    }
    // Only browser navigations use this router; media requests and license traffic are untouched.
    private fun routeNotice(view: WebView, message: String) {
        val state = navigationState(view)
        val now = android.os.SystemClock.uptimeMillis()
        if (::webView.isInitialized && view === webView && now - state.lastNoticeAt >= 2000L) {
            state.lastNoticeAt = now
            toast(message)
        }
    }
    private fun recoverUnknownScheme(view: WebView) {
        val state = navigationState(view)
        // Only a late WebView error needs recovery; normal override keeps the page without a reload.
        if (state.recoveryIssued) return
        state.recoveryIssued = true
        view.stopLoading()
        val prior = state.committedHttp
        if (prior != null && LinkRouter.isHttp(prior)) {
            val history = view.copyBackForwardList()
            val previous = if (history.currentIndex > 0) history.getItemAtIndex(history.currentIndex - 1)?.url else null
            if (previous == prior && view.canGoBack()) view.goBack() else view.loadUrl(prior)
            if (view === webView) urlField.setText(prior)
        } else if (view === webView) {
            currentPageUrl = ""; showHome()
        }
    }
    private fun handleCustomNavigation(view: WebView, raw: String, explicit: Boolean = false, lateError: Boolean = false): Boolean {
        if (LinkRouter.isHttp(raw)) return false
        val state = navigationState(view)
        val decision = LinkRouter.route(raw, state.sourceHost ?: Uri.parse(view.url.orEmpty()).host, explicit)
        if (decision is LinkRouter.Decision.Rewrite) {
            val now = android.os.SystemClock.uptimeMillis()
            var target = decision.url
            // If Facebook attempts the same app link again, try its other web host once.
            val fresh = state.guard.allow(target, now)
            if (!fresh || target == view.url) {
                val alternate = LinkRouter.facebookAlternate(target)
                if (alternate == null || alternate == view.url || !state.guard.allow(alternate, now)) {
                    routeNotice(view, "Không thể mở liên kết này trên web. Vui lòng thử lại.")
                    if (lateError) recoverUnknownScheme(view)
                    return true
                }
                target = alternate
            }
            if (lateError) view.stopLoading()
            state.sourceHost = Uri.parse(target).host
            if (::webView.isInitialized && view === webView) urlField.setText(target)
            view.loadUrl(target)
            return true
        }
        routeNotice(view, "Liên kết này chưa được hỗ trợ trên web.")
        if (lateError) recoverUnknownScheme(view)
        return true
    }
    private fun navigate(input: String) {
        val t = input.trim(); if (t.isBlank()) return
        val state = navigationState(webView)
        state.begin()
        if (LinkRouter.hasExplicitScheme(t) && !LinkRouter.isHttp(t)) {
            // Avoid hiding Home or changing the current page for an unsupported scheme.
            if (LinkRouter.route(t, state.sourceHost, true) is LinkRouter.Decision.Rewrite) {
                hideHome(); suggestBox.visibility = View.GONE
            }
            handleCustomNavigation(webView, t, explicit = true)
            urlField.clearFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(urlField.windowToken, 0)
            return
        }
        hideHome(); suggestBox.visibility = View.GONE
        val url = if (LinkRouter.isHttp(t) || (t.contains(".") && !t.contains(" "))) {
            browserAddress(ensureScheme(t))
        } else "https://www.google.com/search?q=" + Uri.encode(t)
        state.sourceHost = Uri.parse(url).host
        urlField.setText(url); webView.loadUrl(url)
        urlField.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(urlField.windowToken, 0)
    }
    private fun openHistoryUrl(url: String) {
        if (!LinkRouter.isHttp(url)) { navigate(url); return }
        navigationState(webView).begin()
        hideHome(); autoPlayFromHistory = true
        resetDetectedVideos()
        val target = browserAddress(url); urlField.setText(target)
        toast("Đang mở lại video...")
        webView.stopLoading(); webView.loadUrl(target)
        autoPlayTimeout?.let { handler.removeCallbacks(it) }
        val timeout = Runnable { autoPlayFromHistory = false }; autoPlayTimeout = timeout
        handler.postDelayed(timeout, 10_000)
    }
    private fun maybeAutoPlay() {
        if (!autoPlayFromHistory || theater) return
        autoPlayFromHistory = false; autoPlayTimeout?.let { handler.removeCallbacks(it) }
        handler.postDelayed({ openPlayer() }, 1200)
    }
    private fun openPlayer(selected: DetectedVideo? = null) {
        val page = webView.url ?: return
        val saved = WatchHistoryManager.item(page)
        val startAt = if (saved != null && saved.currentTime >= 10 && saved.currentTime < saved.duration - 15
            && saved.currentTime > videoTime + 5) saved.currentTime else videoTime
        if (theater || nativePlayerOpening || nativePlayerWebView != null) return
        val streamUrl = (selected?.url ?: detectedVideoUrl)?.takeIf { mediaCandidate(it) }
        // If the dedicated button belongs to a fresh embedded player,
        // use its existing frame even when no direct stream URL is visible.
        val preferExistingFrame = preferInPlacePlayback(
            selected != null, frameAgentViews.contains(webView), videoRectIsFrame,
            android.os.SystemClock.uptimeMillis() - videoRectAt)
        if (streamUrl == null && blobOnlySource &&
            !page.contains("youtube.com") && !page.contains("facebook.com")) {
            enterTheater(startAt, preferExistingFrame); return
        }
        if (streamUrl == null && videoDuration <= 0) { enterTheater(startAt, preferExistingFrame); return }
        val session = ++playbackSessionId
        // Vượt chặn bật vẫn mở ExoPlayer: PlayerActivity đi xuyên proxy, fail mới fallback.
        val useTheater = preferExistingFrame || streamUrl == null ||
            page.contains("youtube.com") || page.contains("facebook.com") ||
            playbackRoute.prefersTheater(activeTab()?.id, page, streamUrl, isIncognitoActive())
        if (useTheater) enterTheater(startAt, preferExistingFrame)
        else {
            val headers = HashMap(selected?.headers?.takeIf { it.isNotEmpty() } ?: detectedVideoHeaders)
            fun putIfMissing(key: String, value: String) {
                if (value.isNotBlank() && headers.keys.none { it.equals(key, true) }) headers[key] = value
            }
            putIfMissing("Referer", page)
            val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: page
            putIfMissing("Origin", try { val u = Uri.parse(referer); "${u.scheme}://${u.host}" } catch (e: Exception) { "" })
            putIfMissing("User-Agent", webView.settings.userAgentString ?: "")
            // Do not leak parent-page cookies to an unrelated media host.
            headers.keys.filter { it.equals("Cookie", true) || it.equals("Range", true) }.forEach { headers.remove(it) }
            val cookie = runCatching { CookieManager.getInstance().getCookie(streamUrl!!) }.getOrNull()
            if (!cookie.isNullOrBlank()) headers["Cookie"] = cookie
            playbackRoute.beginNative(activeTab()?.id, page, streamUrl, isIncognitoActive())
            nativePlayerOpening = true
            nativePlayerWebView = webView
            refreshBlurState()
            floatingBtn.visibility = View.GONE
            val browser = webView
            val launchPlayer = Runnable {
                if (!nativePlayerOpening || nativePlayerWebView !== browser || isFinishing || isDestroyed) return@Runnable
                nativePlayerOpening = false
                browser.onPause()
                try {
                    playerLauncher.launch(Intent(this, PlayerActivity::class.java).apply {
                        putExtra("stream", streamUrl); putExtra("pageUrl", page)
                        putExtra("incognito", isIncognitoActive())
                        putExtra("title", browser.title ?: "")
                        putExtra("EXTRA_HEADERS_JSON", Gson().toJson(headers))
                        putExtra("nextEpisodeUrl", nextEpisodeUrl ?: "")
                        putExtra("startAt", startAt); putExtra("sessionId", session)
                    })
                    overridePendingTransition(0, 0)
                } catch (_: Exception) {
                    playbackRoute.cancelPending()
                    resumeBrowserAfterNative()
                    toast("Không thể mở trình phát. Vui lòng thử lại.")
                }
            }
            // Pause same-origin media and guard against page scripts immediately restarting it.
            val frameHost = selected?.frameHost ?: detectedVideos.firstOrNull { it.url == streamUrl }?.frameHost.orEmpty()
            browser.evaluateJavascript(suspendBrowserMediaJs(frameHost = frameHost)) { launchPlayer.run() }
            handler.postDelayed(launchPlayer, 120)
        }
    }
    private fun suspendBrowserMediaJs(frameHost: String = "", frameUrl: String = ""): String = """
        (function(){
          if(window.__kinoxSuspendMedia)return;
          var stops=[], host=${Gson().toJson(frameHost)}, exact=${Gson().toJson(frameUrl)};
          function stop(doc,depth){
            if(depth>4)return;
            try{doc.querySelectorAll('video,audio').forEach(function(v){
              v.pause();var cb=function(){try{v.pause();}catch(e){}};
              v.addEventListener('play',cb,true);stops.push(function(){v.removeEventListener('play',cb,true);});
            });
            doc.querySelectorAll('iframe').forEach(function(f){
              try{
                if(f.contentDocument){stop(f.contentDocument,depth+1);return;}
                var u=new URL(f.src,doc.baseURI), r=f.getBoundingClientRect();
                if(exact?u.href===exact:(host&&u.hostname===host&&r.width>=120&&r.height>=68)){
                  var old=f.getAttribute('src');f.setAttribute('src','about:blank');
                  stops.push(function(){if(f.isConnected&&f.getAttribute('src')==='about:blank'){
                    if(old===null)f.removeAttribute('src');else f.setAttribute('src',old);}});
                }
              }catch(e){}
            });
            }catch(e){}
          }
          stop(document,0);
          window.__kinoxSuspendMedia=function(){stops.forEach(function(f){f();});window.__kinoxSuspendMedia=null;};
        })();
    """.trimIndent()
    private fun resumeBrowserAfterNative(handoff: Boolean = false) {
        nativePlayerOpening = false
        val browser = nativePlayerWebView ?: return
        nativePlayerWebView = null
        runCatching { browser.onResume(); browser.evaluateJavascript("if(window.__kinoxSuspendMedia)window.__kinoxSuspendMedia();",null) }
        blurEnabledState = null
        if (!handoff) refreshBlurState()
    }
    private fun enterTheater(startAt: Double, preferEmbedded: Boolean = false) {
        if (theater) return
        theater = true; NetworkWorkState.theaterStreaming = true; theaterStartAt = startAt; theaterReady = false; val attempt = ++theaterAttempt
        theaterStartedAt = android.os.SystemClock.elapsedRealtime()
        hideHome()
        blurEnabledState = null; refreshBlurState()
        webView.visibility = View.VISIBLE
        webView.setLayerType(View.LAYER_TYPE_NONE, null)
        addressBar.visibility = View.GONE; toolbarWrap.visibility = View.GONE
        floatingBtn.visibility = View.GONE; suggestBox.visibility = View.GONE
        layoutBars()
        webView.setPadding(0, 0, 0, 0)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        theaterContainer.setBackgroundColor(Color.BLACK)
        theaterContainer.setPadding(0, 0, 0, 0)
        theaterContainer.visibility = View.VISIBLE
        enterFullscreen()
        beginTheaterWatchingProfile()
        theaterOverlay.show(webView.title ?: currentPageUrl, effectiveIntroSkip())
        theaterOverlay.updateIntroSkip()
        theaterOverlay.setNextEpisodeAvailable(nextEpisodeUrl != null)
        theaterOverlay.update(videoTime, videoDuration, true)
        theaterOverlay.visibility = View.GONE
        theaterLoading.showBlocking(true); theaterLoading.bringToFront()
        val timeout = Runnable { if (theater && theaterAttempt == attempt && !theaterReady) failTheater() }
        theaterTimeout = timeout; handler.postDelayed(timeout, 20000)
        registerTheaterPlayback()
        theaterOverlay.bringToFront()
        if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "Theater loading attempt=$attempt")
        // Tìm nguồn video: direct thì điều khiển webView chính, iframe thì nạp riêng
        // theaterWebView same-origin để phá khóa cross-origin (hhpanda/yeuhh3d).
        val probe = """(function() {
          var v = window.__kinoxBestVideo || window.__kinoxLastPlayedVideo || document.querySelector('video');
          var direct=v && (v.currentSrc || v.src || (v.readyState>=2&&v.videoWidth>0)) && (v.readyState >= 2 || v.getBoundingClientRect().width > 100);
          if (direct && !$preferEmbedded) return JSON.stringify({type: 'direct'});
          function visible(f){var r=f.getBoundingClientRect();return f.src&&/^https?:/.test(f.src)&&r.width>=120&&r.height>=68&&r.bottom>0&&r.top<innerHeight&&!/(google|facebook|chat|doubleclick|advert)/i.test(f.src);}
          var preferred=Array.from(document.querySelectorAll('iframe[src*="/embed/"],[class*="player" i] iframe,[id*="player" i] iframe')).filter(visible);
          var iframes=preferred.length?preferred:Array.from(document.querySelectorAll('iframe')).filter(visible);
          var proven=typeof window.__kinoxVerifiedFrame==='function'?window.__kinoxVerifiedFrame():null;
          var best = proven&&proven.frame&&visible(proven.frame)?proven.frame:
            iframes.sort((a,b) => (b.clientWidth*b.clientHeight) - (a.clientWidth*a.clientHeight))[0];
          if (best) {try{if(new URL(best.src,location.href).origin===location.origin && best.contentDocument)return JSON.stringify({type:'direct'});}catch(e){} return JSON.stringify({type: 'iframe', src: best.src});}
          return JSON.stringify({type: direct?'direct':'none'});
        })();"""
        webView.evaluateJavascript(probe) { raw ->
            if (!theater || theaterAttempt != attempt) return@evaluateJavascript
            var type = "none"; var src = ""
            try {
                val inner = JsonParser.parseString(raw).asString
                val obj = JsonParser.parseString(inner).asJsonObject
                type = obj.get("type")?.asString ?: "none"
                src = obj.get("src")?.asString ?: ""
            } catch (e: Exception) { }
            if (type == "iframe" && LinkRouter.isHttp(src)) {
                if (frameAgentViews.contains(webView)) tryExistingTheaterFrame(src, startAt, attempt)
                else startTheaterWebView(src, startAt)
            } else {
                // Direct/none: container trong suốt để thấy webView chính bên dưới.
                webView.evaluateJavascript(theaterJs(startAt), null)
            }
            theaterLoading.bringToFront()
        }
    }
    private fun tryExistingTheaterFrame(src: String, startAt: Double, attempt: Long) {
        frameHandoffTimeout?.let { handler.removeCallbacks(it) }
        val token = java.util.UUID.randomUUID().toString()
        frameHandoffToken = token
        val fallback = Runnable {
            frameHandoffTimeout = null
            if (!theater || theaterAttempt != attempt || theaterReady) return@Runnable
            // No acknowledged controllable video: restore iframe geometry
            // before the existing legacy fallback. Never reload on success.
            webView.evaluateJavascript("if(window.__kinoxRestoreTheater)window.__kinoxRestoreTheater();", null)
            // Invalidate all already queued states from the old frame before
            // starting the legacy WebView; its readiness must be independent.
            frameHandoffToken = null
            val legacyAttempt = ++theaterAttempt
            theaterTimeout?.let { handler.removeCallbacks(it) }
            val timeout = Runnable { if (theater && theaterAttempt == legacyAttempt && !theaterReady) failTheater() }
            theaterTimeout = timeout; handler.postDelayed(timeout, 18000L)
            startTheaterWebView(src, startAt)
        }
        frameHandoffTimeout = fallback
        handler.postDelayed(fallback, 1600L)
        val safeStart = if (startAt.isFinite()) startAt.coerceAtLeast(0.0) else 0.0
        val js = "typeof window.__kinoxEnterFrameTheater==='function'&&" +
            "window.__kinoxEnterFrameTheater($attempt,${Gson().toJson(token)},$safeStart,${Gson().toJson(src)});"
        webView.evaluateJavascript(js) { result ->
            if (result != "true" && theater && theaterAttempt == attempt && frameHandoffTimeout === fallback) {
                handler.removeCallbacks(fallback); fallback.run()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startTheaterWebView(iframeSrc: String, startAt: Double) {
        destroyTheaterWebView()
        runCatching { webView.evaluateJavascript(suspendBrowserMediaJs(frameUrl = iframeSrc), null) }
        runCatching { webView.onPause() }
        val tw = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = this@MainActivity.webView.settings.userAgentString
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowContentAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setLayerType(View.LAYER_TYPE_NONE, null)
            addJavascriptInterface(TheaterBridge(), "KinoXTheaterBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    try {
                        val url = request?.url?.toString()
                        if (url != null && AdBlockManager.isAdUrl(url, currentPageUrl)) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                    } catch (_: Throwable) { }
                    return super.shouldInterceptRequest(view, request)
                }
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val req = request ?: return false
                    if (!req.isForMainFrame) return !LinkRouter.allowedFrameScheme(req.url.scheme)
                    if (LinkRouter.isHttp(req.url.toString())) {
                        if (view != null) navigationState(view).sourceHost = req.url.host
                        return false
                    }
                    return view?.let { handleCustomNavigation(it, req.url.toString(), explicit = req.hasGesture()) } ?: true
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != null && !LinkRouter.isHttp(url)) return
                    view?.evaluateJavascript(theaterWebJs(startAt), null)
                    val lv = AdBlockManager.levelFor(url)
                    if (lv != AdBlockLevel.OFF) {
                        view?.evaluateJavascript(AdBlockManager.cssJs(lv), null)
                        view?.evaluateJavascript(adBlockJs(url), null)
                    }
                }
                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    if (BuildConfig.DEBUG) android.util.Log.e("KinoX", "theaterWebView render gone, didCrash=" + (detail?.didCrash() ?: false))
                    runOnUiThread { if (theater) failTheater() }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    // Đã ở Theater phủ kín; không cho player web bung custom view riêng.
                    callback?.onCustomViewHidden()
                }
            }
        }
        theaterWebView = tw
        theaterContainer.setBackgroundColor(Color.BLACK)
        theaterContainer.addView(tw, 0, FrameLayout.LayoutParams(-1, -1))
        theaterLoading.bringToFront()
        val referer = currentPageUrl.ifBlank { webView.url ?: "" }
        if (referer.isNotBlank()) tw.loadUrl(iframeSrc, mapOf("Referer" to referer))
        else tw.loadUrl(iframeSrc)
    }
    private fun theaterWebJs(startAt: Double): String = theaterJs(startAt)
    private fun destroyTheaterWebView() {
        val tw = theaterWebView ?: return
        theaterWebView = null
        runCatching {
            tw.evaluateJavascript(
                "if(window.__kinoxTheaterTimer){clearInterval(window.__kinoxTheaterTimer);window.__kinoxTheaterTimer=null;}", null)
            tw.stopLoading(); tw.webChromeClient = null
            tw.removeJavascriptInterface("KinoXTheaterBridge")
            (tw.parent as? ViewGroup)?.removeView(tw)
            tw.destroy()
        }
    }
    private fun theaterJs(startAt: Double): String = """
        (function(){
          if(window.__kinoxTheaterToken===$theaterAttempt&&window.__kinoxTheaterTimer)return;
          if(window.__kinoxTheaterTimer)clearInterval(window.__kinoxTheaterTimer);
          if(window.__kinoxRestoreTheater)window.__kinoxRestoreTheater();
          window.__kinoxTheaterToken=$theaterAttempt;
          var token=$theaterAttempt, v=null, sought=false, armed=false, wantPlay=true, lastTry=0, frameReady=false, lastTime=-1, frameAsked=false, armedAt=0;
          var restore=[], cssDocs=[], watchRecord=null;
          var watchVivid=false,watchVolume=-1,watchSet=false;
          function restoreWatch(){
            var r=watchRecord;if(!r)return;
            try{
              if(r.volumeTouched)r.el.volume=r.volume;
              if(r.filterTouched){if(r.filter)r.el.style.setProperty('filter',r.filter,r.priority);else r.el.style.removeProperty('filter');}
            }catch(e){}
            watchRecord=null;
          }
          function applyWatch(){
            if(!v||!watchSet)return;
            try{
              if(watchRecord&&watchRecord.el!==v)restoreWatch();
              if(!watchRecord&&!watchVivid&&watchVolume<0)return;
              if(!watchRecord){
                var computed='none';try{computed=v.ownerDocument.defaultView.getComputedStyle(v).filter;}catch(e){}
                watchRecord={el:v,filter:v.style.getPropertyValue('filter'),priority:v.style.getPropertyPriority('filter'),
                    computed:computed,volume:v.volume,volumeTouched:false,filterTouched:false};
              }
              var r=watchRecord;
              if(watchVivid){
                var old=r.computed&&r.computed!=='none'?r.computed+' ':'';
                v.style.setProperty('filter',old+'saturate(1.18) contrast(1.04)','important');
                r.filterTouched=true;
              }else if(r.filterTouched){
                if(r.filter)v.style.setProperty('filter',r.filter,r.priority);else v.style.removeProperty('filter');
                r.filterTouched=false;
              }
              if(watchVolume>=0){v.volume=Math.max(0,Math.min(1,watchVolume/100));r.volumeTouched=true;}
              else if(r.volumeTouched){v.volume=r.volume;r.volumeTouched=false;}
            }catch(e){}
          }
          window.__kinoxWatchProfile=function(vivid,volume){
            watchSet=true;watchVivid=!!vivid;watchVolume=Number(volume);applyWatch();
          };
          function remember(el){
            if(!el||restore.some(function(r){return r.el===el;}))return;
            restore.push({el:el,style:el.getAttribute('style'),poster:el.getAttribute('poster'),controls:el.hasAttribute('controls')});
          }
          function full(el){
            remember(el);
            el.style.cssText+=';position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;'+
              'max-width:100vw!important;max-height:100vh!important;z-index:2147483647!important;background:#000!important;';
          }
          function find(doc,frames,depth){
            if(depth>4)return [];
            var all=[];
            try{
              Array.from(doc.querySelectorAll('video')).forEach(function(q){
                if(q.currentSrc||q.src||q.querySelector('source')||(q.readyState>=2&&q.videoWidth>0))all.push({v:q,frames:frames});
              });
              Array.from(doc.querySelectorAll('iframe')).forEach(function(f){
                try{if(f.contentDocument)all=all.concat(find(f.contentDocument,frames.concat(f),depth+1));}catch(e){}
              });
            }catch(e){}
            return all;
          }
          function report(){
            if(!v)return;
            try{KinoXTheaterBridge.state(token,v.currentTime||0,Number.isFinite(v.duration)?v.duration:0,!!v.paused,armed&&frameReady&&v.readyState>=2&&v.videoWidth>0);}catch(e){}
          }
          function play(){
            if(!v||!wantPlay||!v.paused||Date.now()-lastTry<1000)return;
            lastTry=Date.now();try{var a=v.play();if(a&&a.catch)a.catch(function(){});}catch(e){}
          }
          function arm(){
            if(!v||!v.isConnected){
              var list=find(document,[],0);
              list.sort(function(a,b){
                function score(x){var r=x.v.getBoundingClientRect();var fb=/(^|\.)facebook\.com$/i.test(location.hostname);
                return (fb&&x.v===window.__kinoxBestVideo?1e12:0)+(x.v.paused?0:1e9)+(x.v.readyState>=2?1e8:0)+r.width*r.height;}
                return score(b)-score(a);
              });
              if(!list.length)return;
              v=list[0].v;window.__kinoxVideo=v;window.__kinoxFrameChain=list[0].frames;sought=false;armed=false;frameReady=false;frameAsked=false;lastTime=-1;armedAt=0;
            }
            if(!sought&&v.readyState>=1&&Number.isFinite(v.duration)){
              sought=true;if($startAt>0&&$startAt<v.duration-1&&Math.abs(v.currentTime-$startAt)>3){try{v.currentTime=$startAt;}catch(e){}}
            }
            play();
            if(!armed&&v.readyState>=2&&v.videoWidth>0&&!v.paused&&!v.seeking){
              window.__kinoxFrameChain.forEach(full);full(v);v.removeAttribute('poster');v.controls=false;
              var d=v.ownerDocument,st=d.createElement('style');st.id='kinox-theater-style';
              st.textContent='.ytp-chrome-top,.ytp-chrome-bottom,.ytp-bezel,.jw-controls,.vjs-control-bar,.vjs-big-play-button,.jw-display,.plyr__controls,.plyr__control--overlaid,.art-controls,.dplayer-controller,video::-webkit-media-controls{display:none!important;pointer-events:none!important}';
              (d.head||d.documentElement).appendChild(st);cssDocs.push(st);
              v.style.setProperty('object-fit','contain','important');armed=true;lastTime=v.currentTime;armedAt=Date.now();
              applyWatch();
               if(v.requestVideoFrameCallback&&!frameAsked){frameAsked=true;var target=v;
                 target.requestVideoFrameCallback(function(){if(v===target&&window.__kinoxTheaterToken===token){frameReady=true;report();}});}
             }
             if(armed&&!frameReady&&(!frameAsked||Date.now()-armedAt>=700)&&!v.paused&&!v.seeking&&v.readyState>=2&&lastTime>=0&&v.currentTime>lastTime+0.12){
               frameReady=true;

            }
            report();
          }
          window.__kinoxCmd=function(type,val){
            if(!v)return;
            try{
              if(type==='playpause'){wantPlay=v.paused;wantPlay?v.play():v.pause();}
              else if(type==='play'){wantPlay=true;v.play();}
              else if(type==='pause'){wantPlay=false;v.pause();}
              else if(type==='seekto'){v.currentTime=Math.max(0,Math.min(v.duration||val,val));}
              else if(type==='seekby'){v.currentTime=Math.max(0,Math.min(v.duration||1e9,v.currentTime+val));}
              else if(type==='rate'){v.playbackRate=val;}
              else if(type==='loop'){v.loop=!!val;}
              else if(type==='aspect'){v.style.setProperty('object-fit',val?'cover':'contain','important');}
              report();
            }catch(e){}
          };
          window.__kinoxRestoreTheater=function(){
            restoreWatch();window.__kinoxWatchProfile=null;
            cssDocs.forEach(function(st){st.remove();});
            restore.forEach(function(r){
              if(r.style===null)r.el.removeAttribute('style');else r.el.setAttribute('style',r.style);
              if(r.el.tagName==='VIDEO'){
                if(r.poster===null)r.el.removeAttribute('poster');else r.el.setAttribute('poster',r.poster);
                r.el.controls=r.controls;
              }
            });
            window.__kinoxRestoreTheater=null;window.__kinoxVideo=null;window.__kinoxCmd=null;window.__kinoxTheaterToken=null;
          };
          arm();window.__kinoxTheaterTimer=setInterval(arm,350);
        })();
    """.trimIndent()
    /** v1.3.0: thoát Trình phát/Theater dọn sạch PiP/miniplayer dính trên feed,
        ẩn nút khi về feed, bars relayout không chồng chéo. */
    private fun cleanupAfterPlayerExit() {
        clearVideoButton()
        if (isYouTubeNonWatchPage()) {
            resetDetectedVideos(); videoTime = 0.0; videoDuration = 0.0
            if (::floatingBtn.isInitialized) floatingBtn.visibility = View.GONE
        }
        runCatching { webView.evaluateJavascript(playerExitCleanupJs(), null) }
        // Bars về trạng thái chuẩn, không Island/alpha/translation sót chồng nhau.
        scrollAccum = 0; lastIslandToggleAt = 0; toolbarHidden = false; toolbarScrollAccum = 0
        if (::home.isInitialized && home.visibility == View.VISIBLE) {
            barsHidden = false; islandSavedUrl?.let { if (::urlField.isInitialized) urlField.setText(it); islandSavedUrl = null }
            if (::addressBar.isInitialized) { addressBar.animate().cancel(); addressBar.scaleX = 1f; addressBar.scaleY = 1f; addressBar.alpha = 1f; addressBar.translationY = 0f; (addressBar.layoutParams as FrameLayout.LayoutParams).width = FrameLayout.LayoutParams.MATCH_PARENT; addressBar.visibility = View.GONE }
        } else collapseIslandFixed() // v1.3.3: thoát player Island vẫn nhỏ cố định
        if (::toolbarWrap.isInitialized) { toolbarWrap.animate().cancel()
            toolbarWrap.translationY = 0f; toolbarWrap.alpha = 1f; toolbarWrap.visibility = View.VISIBLE }
        layoutBars(); syncAddressChrome()
    }
    private fun playerExitCleanupJs(): String = """
        (function(){
          try{if(document.pictureInPictureElement&&document.exitPictureInPicture)document.exitPictureInPicture();}catch(e){}
          try{if(window.__kinoxTheaterTimer){clearInterval(window.__kinoxTheaterTimer);window.__kinoxTheaterTimer=null;}if(window.__kinoxRestoreTheater)window.__kinoxRestoreTheater();}catch(e){}
          try{var st=document.getElementById('kinox-theater-style');if(st)st.remove();
            document.documentElement.style.removeProperty('--kinox-fit');
            document.documentElement.style.overflow='';document.body.style.overflow='';
            var el=window.__kinoxTheaterEl;
            if(el){el.style.cssText=el.dataset.kinoxOldCss||'';delete el.dataset.kinoxOldCss;window.__kinoxTheaterEl=null;}
          }catch(e){}
          // Đóng miniplayer/PiP web dính trên feed (YouTube ytd/ytm-miniplayer).
          try{
            var feed=!location.pathname.startsWith('/watch')&&!location.pathname.startsWith('/shorts')&&
              !location.pathname.startsWith('/live')&&!location.pathname.startsWith('/embed');
            document.querySelectorAll('.ytp-miniplayer-close-button,[aria-label="Close miniplayer"],[aria-label="Đóng trình phát thu nhỏ"]')
              .forEach(function(b){try{b.click();}catch(e){}});
            document.querySelectorAll('ytd-miniplayer,ytm-miniplayer,.ytp-miniplayer-ui,.miniplayer')
              .forEach(function(m){
                m.querySelectorAll('video').forEach(function(v){try{v.pause();v.removeAttribute('src');v.load();}catch(e){}});
                m.style.display='none';m.remove();
              });
            if(feed)document.querySelectorAll('video').forEach(function(v){
              v.style.position='';v.style.inset='';v.style.width='';v.style.height='';
              v.style.zIndex='';v.style.maxWidth='';v.style.maxHeight='';
            });
          }catch(e){}
        })();
    """.trimIndent()
    override fun onResume() {
        super.onResume()
        // Quay lại từ PlayerActivity: dọn PiP/miniplayer + nút/bars như thoát Theater.
        if (!theater && customView == null && ::webView.isInitialized && nativePlayerWebView == null && !nativePlayerOpening) cleanupAfterPlayerExit()
        restoreVideoImmersive()
    }
    private fun failTheater() {
        if (!theater) return
        playbackRoute.reset()
        if (BuildConfig.DEBUG) android.util.Log.w("KinoX", "Theater failed")
        exitTheater()
        toast("Không thể phát nguồn này, vui lòng đổi server khác")
    }
    private fun exitTheater() {
        frameHandoffTimeout?.let { handler.removeCallbacks(it) }; frameHandoffTimeout = null
        frameHandoffToken = null
        theaterTimeout?.let { handler.removeCallbacks(it) }; theaterTimeout = null
        playbackRoute.cancelPending()
        theaterAttempt++; theaterReady = false
        theaterLoading.hideLoading()
        val hadTheaterWebView = theaterWebView != null
        theater = false
        endTheaterWatchingProfile()
        blurEnabledState = null; refreshBlurState()
        theaterOverlay.hide()
        destroyTheaterWebView()
        theaterContainer.visibility = View.GONE
        if (customView != null) chrome.onHideCustomView()
        if (hadTheaterWebView) runCatching { webView.onResume(); webView.evaluateJavascript("if(window.__kinoxSuspendMedia)window.__kinoxSuspendMedia();",null) }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        exitFullscreen()
        cleanupAfterPlayerExit()
        if (home.visibility != View.VISIBLE && !isYouTubeNonWatchPage() &&
            (detectedVideoUrl != null || videoDuration > 0))
            showFloatingBtn() // qua gate feed YouTube
        applyForceDarkAll()
        theaterPlaying = false; NetworkWorkState.theaterStreaming = false; PlaybackControl.stop(this)
    }
    private fun registerTheaterPlayback() {
        PlaybackControl.handler = object : PlaybackControl.Handler {
            override fun onPlayPause() = theaterCmd("playpause", 0.0)
            override fun onPlay() = theaterCmd("play", 0.0)
            override fun onPause() = theaterCmd("pause", 0.0)
            override fun onSeekBy(seconds: Double) = theaterCmd("seekby", seconds)
            override fun onSeekTo(seconds: Double) = theaterCmd("seekto", seconds)
        }
    }
    private fun downloadCurrent() {
        val stream = detectedVideoUrl
        if (stream.isNullOrBlank()) { toast("Chưa bắt được link phim để tải"); return }
        val headers = HashMap(detectedVideoHeaders)
        // Refresh only when initiating a real download, not on every intercepted request.
        headers.keys.filter { it.equals("Cookie", true) || it.equals("Range", true) }.forEach { headers.remove(it) }
        runCatching { CookieManager.getInstance().getCookie(stream) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        if (headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = currentPageUrl
        if (headers.keys.none { it.equals("User-Agent", true) })
            headers["User-Agent"] = webView.settings.userAgentString ?: ""
        val item = DownloadManager.enqueue(this, webView.title ?: "Phim KinoX", stream, headers)
        toast("Đang tải phim về máy…")
        scope.launch {
            var last = -1
            while (item.status == "downloading" || item.status == "stopping") {
                if (item.progress != last && item.progress % 25 == 0 && item.progress > 0) {
                    last = item.progress; toast("Tải phim: ${item.progress}%")
                }
                delay(1000)
            }
            when (item.status) {
                "done" -> toast("Đã tải xong, xem ở Trung tâm tải xuống")
                "paused" -> toast("Đã dừng tải")
                "error" -> toast("Tải phim lỗi")
                else -> Unit
            }
        }
    }
    private fun scanNextEpisode() {
        if (home.visibility == View.VISIBLE) return
        val js = """(function(){
          var links=Array.from(document.querySelectorAll('a[href]'));
          function abs(h){try{return new URL(h,location.href).href;}catch(e){return '';}}
          var keys=['tập tiếp','tập sau','next','tiếp theo'];
          for(var i=0;i<links.length;i++){
            var t=(links[i].textContent||'').trim().toLowerCase();
            var href=abs(links[i].getAttribute('href')||'');
            if(href&&href!==location.href&&keys.some(function(k){return t.indexOf(k)>=0;}))return href;
          }
          var act=document.querySelector('.active a[href],a.active[href],.current a[href],a.current[href],.active,.current');
          if(act){
            var parent=act.closest('li')||act;
            var sib=parent.nextElementSibling;
            while(sib){
              var a=sib.querySelector? (sib.matches('a[href]')?sib:sib.querySelector('a[href]')):null;
              if(a){var h=abs(a.getAttribute('href')||'');if(h&&h!==location.href)return h;}
              sib=sib.nextElementSibling;
            }
            var all=links;var idx=all.indexOf(act.matches&&act.matches('a[href]')?act:act.querySelector('a[href]'));
            if(idx>=0&&all[idx+1]){var h2=abs(all[idx+1].getAttribute('href')||'');if(h2&&h2!==location.href)return h2;}
          }
          return '';
        })()"""
        webView.evaluateJavascript(js) { raw ->
            val url = try { JsonParser.parseString(raw).asString } catch (e: Exception) { "" }
            nextEpisodeUrl = url.takeIf { it.startsWith("http") }
            if (::theaterOverlay.isInitialized) theaterOverlay.setNextEpisodeAvailable(nextEpisodeUrl != null)
        }
    }
    private fun openNextEpisode(url: String) {
        playbackSessionId++
        if (theater) exitTheater()
        toast("Đang mở tập sau…")
        openHistoryUrl(url)
    }
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            theater && ::theaterOverlay.isInitialized && theaterOverlay.dismissMenuIfOpen() -> Unit
            theater -> exitTheater()
            customView != null -> chrome.onHideCustomView()
            home.visibility == View.VISIBLE -> super.onBackPressed()
            webView.canGoBack() -> webView.goBack()
            else -> showHome()
        }
    }

    private fun mapOfNotNullHeaders(o: com.google.gson.JsonObject): Map<String, String> {
        val m = mutableMapOf<String, String>()
        o.get("referer")?.asString?.takeIf { it.isNotBlank() }?.let { m["Referer"] = it }
        o.get("origin")?.asString?.takeIf { it.isNotBlank() }?.let { m["Origin"] = it }
        if (currentUserAgent.isNotBlank()) m["User-Agent"] = currentUserAgent
        return m
    }
    inner class Bridge(private val owner: WebView) {
        private fun active() = ::webView.isInitialized && owner === webView
        @JavascriptInterface fun videoDetected(time: Double, duration: Double) {
            runOnUiThread {
                if (!active()) return@runOnUiThread
                // v1.2.2: feed/trang chủ YouTube không hiện nút Trình phát
                // (preview autoplay gây nhiễu + re-scan khi cuộn); chỉ trang xem.
                val u = runCatching { Uri.parse(webView.url ?: "") }.getOrNull()
                val host = u?.host ?: ""
                val path = u?.path ?: ""
                if ((host == "youtube.com" || host.endsWith(".youtube.com")) &&
                    !path.startsWith("/watch") && !path.startsWith("/shorts") &&
                    !path.startsWith("/live") && !path.startsWith("/embed")) {
                    floatingBtn.visibility = View.GONE; return@runOnUiThread
                }
                videoTime = time; if (duration > 0) videoDuration = duration
                if (home.visibility != View.VISIBLE && !theater && customView == null) showFloatingBtn()
                val now = System.currentTimeMillis()
                if (now - lastSave >= 5000 && !isIncognitoActive()) { lastSave = now
                    webView.url?.let { WatchHistoryManager.save(it, webView.title ?: "", time, duration) } }
                if (duration > 30) maybeAutoPlay()
            }
        }
        @JavascriptInterface fun streamDetected(url: String, score: Int) {
            if (!active()) return
            // score: m3u8 ~100, mp4 ~40 -> mp4 ngắn/lạ không ghi đè m3u8 chính.
            val changed = upsertDetectedVideo(DetectedVideo(url = url, score = score, sessionId = playbackSessionId))
            runOnUiThread {
                if (!active()) return@runOnUiThread
                if (home.visibility != View.VISIBLE && !theater && customView == null &&
                    detectedVideos.isNotEmpty()) showFloatingBtn()
                if (changed) maybeAutoPlay()
            }
        }
        @JavascriptInterface fun streamDetectedCtx(url: String, score: Int, referer: String, origin: String) {
            if (!active()) return
            val hdrs = mutableMapOf<String, String>()
            if (referer.isNotBlank()) hdrs["Referer"] = referer
            if (origin.isNotBlank()) hdrs["Origin"] = origin
            if (currentUserAgent.isNotBlank()) hdrs["User-Agent"] = currentUserAgent
            runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { hdrs["Cookie"] = it }
            val changed = upsertDetectedVideo(DetectedVideo(url = url, score = score, headers = hdrs,
                pageUrl = currentPageUrl, frameHost = Uri.parse(referer).host ?: "",
                sessionId = playbackSessionId))
            runOnUiThread {
                if (!active()) return@runOnUiThread
                if (home.visibility != View.VISIBLE && !theater && customView == null &&
                    detectedVideos.isNotEmpty()) showFloatingBtn()
                if (changed) maybeAutoPlay()
            }
        }
        @JavascriptInterface fun videoRect(l: Double, t: Double, r: Double, b: Double,
                                           iw: Double, ih: Double, playing: Boolean, identity: String, frame: Boolean, touched: Boolean, verifiedFrame: Boolean) {
            runOnUiThread {
                if (!active()) return@runOnUiThread
                if (frame && !verifiedFrame && detectedVideos.isEmpty()) return@runOnUiThread
                if (!listOf(l,t,r,b,iw,ih).all { it.isFinite() } || iw <= 0 || ih <= 0 ||
                    r-l < 120 || b-t < 68 || isYouTubeNonWatchPage()) {
                    clearVideoButton(); return@runOnUiThread
                }
                videoRect = floatArrayOf(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), iw.toFloat(), ih.toFloat())
                val changed = videoRectPlaying != playing
                videoRectPlaying = playing
                videoRectIsFrame = frame
                NetworkWorkState.browserStreaming = playing
                videoRectAt = android.os.SystemClock.uptimeMillis()
                if (changed) refreshBlurState()
                if (buttonAllowed()) {
                    videoButtonCycle.observe(identity, videoRectAt)
                    if (touched) videoButtonCycle.touch(videoRectAt)
                    renderVideoButton()
                }
            }
        }
        @JavascriptInterface fun videoRectGone() {
            runOnUiThread { if (active()) clearVideoButton() }
        }
        @JavascriptInterface fun pageScrolled(dy: Int, y: Int) {
            runOnUiThread {
                if (active() && webView.scrollY == 0 && y != 0)
                    onPageScroll((dy * resources.displayMetrics.density).toInt(), 0)
            }
        }
        @JavascriptInterface fun blobDetected() { if (active()) blobOnlySource = true }
        @JavascriptInterface fun noVideoDetected() {
            runOnUiThread { if (active() && videoRect == null && !theater && customView == null) clearVideoButton() }
        }
        @JavascriptInterface fun videoCandidates(json: String) {
            if (!active()) return
            try {
                val arr = JsonParser.parseString(json).asJsonArray
                for (el in arr) {
                    val o = el.asJsonObject
                    upsertDetectedVideo(DetectedVideo(
                        url = o.get("url")?.asString ?: continue,
                        title = o.get("title")?.asString ?: "",
                        duration = o.get("duration")?.asDouble ?: 0.0,
                        score = o.get("score")?.asInt ?: 0,
                        isPlaying = o.get("playing")?.asBoolean ?: false,
                        pageUrl = currentPageUrl,
                        frameHost = Uri.parse(o.get("referer")?.asString ?: "").host ?: "",
                        sessionId = playbackSessionId,
                        headers = mapOfNotNullHeaders(o)))
                }
            } catch (e: Exception) { }
            runOnUiThread {
                if (!active()) return@runOnUiThread
                if (home.visibility != View.VISIBLE && !theater && customView == null &&
                    detectedVideos.isNotEmpty()) showFloatingBtn()
            }
        }
    }
    inner class TheaterBridge {
        @JavascriptInterface fun frameAttached(attempt: Long, token: String) {
            runOnUiThread {
                if (!theater || theaterAttempt != attempt || frameHandoffToken != token || frameHandoffTimeout == null) return@runOnUiThread
                frameHandoffTimeout?.let { handler.removeCallbacks(it) }; frameHandoffTimeout = null
            }
        }
        @JavascriptInterface fun state(attempt: Long, time: Double, duration: Double, paused: Boolean, ready: Boolean) =
            receiveState(attempt, null, time, duration, paused, ready)

        @JavascriptInterface fun frameState(attempt: Long, token: String, time: Double, duration: Double, paused: Boolean, ready: Boolean) =
            receiveState(attempt, token, time, duration, paused, ready)

        private fun receiveState(attempt: Long, token: String?, time: Double, duration: Double, paused: Boolean, ready: Boolean) {
            runOnUiThread {
                if (!theater || attempt != theaterAttempt || token != frameHandoffToken ||
                    !time.isFinite() || !duration.isFinite()) return@runOnUiThread
                if (ready && customView == null && !theaterProfileVideoAccessible) {
                    theaterProfileVideoAccessible = true
                    if (theaterReady) applyTheaterWatchingProfile()
                }
                if (!theaterReady) {
                    if (!ready) return@runOnUiThread
                    frameHandoffTimeout?.let { handler.removeCallbacks(it) }; frameHandoffTimeout = null
                    theaterReady = true; theaterTimeout?.let { handler.removeCallbacks(it) }; theaterTimeout = null
                    playbackRoute.theaterReady(activeTab()?.id, webView.url, isIncognitoActive())
                    if (BuildConfig.DEBUG) android.util.Log.d("KinoX", "Theater ready startupMs=${android.os.SystemClock.elapsedRealtime() - theaterStartedAt} separateWebView=${theaterWebView != null}")
                    theaterLoading.hideLoading()
                    if (theaterWebView == null && customView == null) theaterContainer.setBackgroundColor(Color.TRANSPARENT)
                    applyTheaterWatchingProfile()
                    theaterOverlay.visibility = View.VISIBLE; theaterOverlay.bringToFront(); restoreVideoImmersive()
                }
                // Only opted-in Vivid triggers a slow thermal/power recheck.
                val profileNow = android.os.SystemClock.elapsedRealtime()
                if (theaterVividApplied && profileNow - lastVividCheckAt >= 15000L) {
                    lastVividCheckAt = profileNow
                    if (NetworkWorkState.snapshot(this@MainActivity).constrained) applyTheaterWatchingProfile()
                }
                videoTime = time; if (duration > 0) videoDuration = duration
                if (theater) theaterOverlay.update(time, duration, paused)
                theaterPlaying = !paused
                PlaybackControl.update(this@MainActivity, webView.title ?: "KinoX", !paused, time, duration)
                val now = System.currentTimeMillis()
                if (now - lastSave >= 5000 && duration > 30 && !isIncognitoActive()) { lastSave = now
                    webView.url?.let { WatchHistoryManager.save(it, webView.title ?: "", time, duration) } }
            }
        }
    }
    /** Quét nền delta: LIGHT/OFF 5000ms, Vừa/Mạnh 4000ms (luôn >=2500ms). */
    private fun scanIntervalJs(): String {
        val lv = AdBlockManager.levelFor(currentPageUrl)
        val ms = if (lv.ordinal <= AdBlockLevel.LIGHT.ordinal) 8000 else 7000 // v1.2.9 máy yếu: quét thưa hơn
        return "window.__kinoxScanMs=$ms;"
    }
    // v1.2.6: bắt cuộn trong trang (SPA như Google cuộn nội bộ, WebView scrollY=0)
    // để thanh URL tự ẩn/hiện; throttle 100ms, chỉ báo khi delta đủ lớn.
    private val scrollWatchJs = """(function(){if(window.__kinoxScroll)return;window.__kinoxScroll=1;
var ly=window.scrollY||0,lt=0;window.addEventListener('scroll',function(){var y=window.scrollY||0;
var dy=y-ly;ly=y;var n=Date.now();if(n-lt<100&&Math.abs(dy)<24)return;lt=n;
try{KinoXBridge.pageScrolled(Math.round(dy),Math.round(y));}catch(e){}},{passive:true});})();"""
    private val bridgeJs = """(function(){if(window.__kinox){if(window.__kinoxRect)window.__kinoxRect();return;}window.__kinox=1;
        var COMPAT=/(^|\.)google\.(com|[a-z]{2}|com\.[a-z]{2}|co\.[a-z]{2})$|(^|\.)facebook\.com$/i.test(location.hostname);
        if(!COMPAT)try{Object.defineProperty(document,'hidden',{get:function(){return false;}});
        Object.defineProperty(document,'visibilityState',{get:function(){return 'visible';}});
        document.addEventListener('visibilitychange',function(e){e.stopImmediatePropagation();},true);}catch(e){}
        var AD=['banner','ads','advert','promo','sponsor','popup','doubleclick','exoclick','gif','preview','short_ad','vast','vpaid'];
        function adUrl(u){if(!u)return true;var s=String(u).toLowerCase();
          for(var i=0;i<AD.length;i++)if(s.indexOf(AD[i])>=0)return true;
          return /(^|[^a-z0-9])(bet|88|club)([^a-z0-9]|$)/.test(s);}
        function srcOf(v){return v.currentSrc||v.src||'';}
        var IS_YT=/(^|\.)youtube\.com$/i.test(location.hostname);
        var IS_FB=/(^|\.)facebook\.com$/i.test(location.hostname);
        function fbWatchPage(){return IS_FB&&(/(^|\/)(watch|reels?|videos?)(\/|$)/i.test(location.pathname)||/^\/share\/(v|r)(\/|$)/i.test(location.pathname));}
        // Use the rendered video area, not the letterboxed full-frame wrapper.
        function fbContentRect(v){
          var r=v.getBoundingClientRect(),fit=getComputedStyle(v).objectFit;
          if((fit==='contain'||fit==='scale-down')&&v.videoWidth>0&&v.videoHeight>0&&r.width>0&&r.height>0){
            var scale=Math.min(r.width/v.videoWidth,r.height/v.videoHeight);
            if(fit==='scale-down')scale=Math.min(1,scale);
            var w=v.videoWidth*scale,h=v.videoHeight*scale;
            var pos=getComputedStyle(v).objectPosition;
            if(pos==='50% 50%'||pos==='center center'){
              var x=r.left+(r.width-w)/2,y=r.top+(r.height-h)/2;
              return {left:x,top:y,right:x+w,bottom:y+h,width:w,height:h};
            }
          }
          return r;
        }
        function fbVisibleRatio(r){
          if(r.width<=0||r.height<=0)return 0;
          return Math.max(0,Math.min(r.right,innerWidth)-Math.max(r.left,0))*
            Math.max(0,Math.min(r.bottom,innerHeight)-Math.max(r.top,0))/(r.width*r.height);
        }
        function fbEligible(v){
          if(!fbWatchPage()||!v.isConnected||v.readyState<2||v.videoWidth<=0||v.videoHeight<=0)return false;
          var r=fbContentRect(v);
          if(r.width<120||r.height<68||fbVisibleRatio(r)<0.3)return false;
          var s=srcOf(v);
          // Avoid explicit third-party ad sources; Blob/MSE or a rendered first-party frame needs no direct URL.
          if(s&&s.indexOf('blob:')!==0){
            try{var h=new URL(s,location.href).hostname;
              if(!/(^|\.)(facebook\.com|fbcdn\.net|fbsbx\.com)$/i.test(h)&&adUrl(s))return false;
            }catch(e){return false;}
          }
          return !v.paused||v.currentTime>0||window.__kinoxLastPlayedVideo===v;
        }
        var lastScrollAt=0,lastPerfIdx=0;
        window.addEventListener('scroll',function(){lastScrollAt=Date.now();},{passive:true,capture:true});
        function ytWatchPage(){return !IS_YT||/^\/(watch|shorts|live|embed)/.test(location.pathname);}
        function isAdBanner(v,total){
          if(fbWatchPage())return !fbEligible(v);
          var r=v.getBoundingClientRect();
          if(r.width<220||r.height<130)return true;
          if(r.height>0&&r.width/r.height>3.2)return true;
          var src=srcOf(v);
          // YouTube blob/MSE: video chính đang phát là hợp lệ kể cả
          // loop/muted/clip ngắn (Shorts), trừ khi player đang chạy quảng cáo.
          if(IS_YT&&!v.paused&&(v.currentTime>0||v.readyState>=2)){
            try{if(v.closest&&v.closest('.ad-showing'))return true;}catch(e){}
            return false;
          }
          if(v.loop&&v.muted)return true;
          // src rỗng lúc MSE chưa gắn không phải quảng cáo nếu đã có frame.
          if(src&&adUrl(src))return true;
          if(!src&&v.paused&&v.readyState<2)return true;
          if(v.duration>0&&v.duration<30){
            var userClip=(total===1&&r.width>=320&&!v.muted&&window.__kinoxLastPlayedVideo===v);
            if(!userClip)return true;
          }
          return false;
        }
        function visibleRatio(v){
          var r=v.getBoundingClientRect();if(r.height<=0)return 0;
          var top=Math.max(r.top,0),bot=Math.min(r.bottom,window.innerHeight);
          return Math.max(0,bot-top)/r.height;
        }
        function scoreVideo(v){
          var vr=fbWatchPage()?fbVisibleRatio(fbContentRect(v)):visibleRatio(v),score=0;
          if(!v.paused&&v.currentTime>0&&vr>0.3)score+=200;
          if(window.__kinoxLastPlayedVideo===v&&vr>0.2)score+=150;
          if(vr>=0.5)score+=100;
          if(srcOf(v).indexOf('.m3u8')>=0)score+=60;
          if(v.duration>=120)score+=40;else if(v.duration>=30)score+=20;
          if(vr<=0.05)score-=200;
          return score;
        }
        document.addEventListener('play',function(e){
          var v=e.target;
          if(v&&v.tagName==='VIDEO'){
            var all=document.querySelectorAll('video');
            if(!isAdBanner(v,all.length))window.__kinoxLastPlayedVideo=v;
            report(srcOf(v),95);scan(true);setTimeout(function(){scan(true);},250);
          }
        },true);
        function isStream(u){try{var p=new URL(u,location.href);return /^https?:$/.test(p.protocol)&&/\.(m3u8|mp4|webm)$/i.test(p.pathname);}catch(e){return false;}}
        var recentMedia=new Map();
        function report(u,score){try{
          if(!u)return;
          if(String(u).indexOf('blob:')===0){KinoXBridge.blobDetected();return;}
          if(isStream(u)&&!adUrl(u)){
            var href=new URL(u,location.href).href,now=Date.now(),old=recentMedia.get(href);
            if(old&&now-old.at<1000&&old.score>=score)return;
            if(recentMedia.size>=64)recentMedia.clear();
            recentMedia.set(href,{at:now,score:score});
            KinoXBridge.streamDetectedCtx(href,score,location.href,location.origin);
          }}catch(e){}}
        ['loadedmetadata','canplay','playing'].forEach(function(ev){
          document.addEventListener(ev,function(e){var v=e.target;
            if(v&&v.tagName==='VIDEO'){report(srcOf(v),95);scan(true);}},true);});
        if(!COMPAT)try{
          var desc=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'src');
          if(desc&&desc.set){Object.defineProperty(HTMLMediaElement.prototype,'src',{
            get:desc.get,set:function(v){report(v,80);return desc.set.call(this,v);}});}
        }catch(e){}
        var ox=XMLHttpRequest.prototype.open;
        function maybeReport(u){var s=String(u||'');if(s.indexOf('.m3u8')>=0||s.indexOf('.mp4')>=0||s.indexOf('mpegurl')>=0)report(s,90);}
        if(!COMPAT)XMLHttpRequest.prototype.open=function(m,u){maybeReport(u);return ox.apply(this,arguments);};
        var of=window.fetch;
        if(!COMPAT)window.fetch=function(u){try{maybeReport(typeof u==='string'?u:u.url);}catch(e){}return of.apply(this,arguments);};
        var lastRectKey='',rectRaf=0,rectSent=0,videoIds=new WeakMap(),seq=0;
        function reportRect(force,tap){
          try{
            var all=Array.from(document.querySelectorAll('video'));
            var valid=all.filter(function(v){return !isAdBanner(v,all.length);});
            var best=null,bs=-1e9;
            valid.forEach(function(v){var r=fbWatchPage()?fbContentRect(v):v.getBoundingClientRect();
              var sc=scoreVideo(v)+Math.min(r.width*r.height/10000,120);
              if(sc>bs){bs=sc;best=v;}});
            var frame=false,frameProof=false,framePlaying=false;
            if(!best&&!IS_YT&&!COMPAT){
              var proof=typeof window.__kinoxVerifiedFrame==='function'?window.__kinoxVerifiedFrame():null;
              if(proof&&proof.frame&&proof.frame.isConnected){
                var pr=proof.frame.getBoundingClientRect();
                if(pr.width>=220&&pr.height>=130&&pr.bottom>0&&pr.top<innerHeight){
                  best=proof.frame;frame=true;frameProof=true;framePlaying=!!proof.playing;
                }
              }
            }
            if(!best&&!IS_YT&&!COMPAT){
              var frames=document.querySelectorAll('iframe[src*="/embed/"],[class*="player" i] iframe,[id*="player" i] iframe');
              for(var j=0;j<frames.length;j++){var fr=frames[j].getBoundingClientRect();
                if(fr.width>=220&&fr.height>=130&&fr.bottom>0&&fr.top<innerHeight){
                  best=frames[j];frame=true;
                  // Same-origin fallback works without document-start support.
                  try{var fv=best.contentDocument&&best.contentDocument.querySelector('video');
                    if(fv&&fv.readyState>=2&&fv.videoWidth>0){frameProof=true;framePlaying=!fv.paused&&!fv.ended;}}catch(e){}
                  break;
                }}
            }
            if(!best||!ytWatchPage()){if(force===true||lastRectKey!=='gone'){lastRectKey='gone';
              try{KinoXBridge.videoRectGone();}catch(e){}}return;}
            var r=fbWatchPage()&&!frame?fbContentRect(best):best.getBoundingClientRect();
            if(tap&&(tap.clientX<r.left||tap.clientX>r.right||tap.clientY<r.top||tap.clientY>r.bottom))return;
            if(fbWatchPage()&&!frame)window.__kinoxBestVideo=best;
            var src=srcOf(best),old=videoIds.get(best);
            if(!old||(fbWatchPage()&&src&&old.src!==src))videoIds.set(best,{id:++seq,src:src});
            var identity=location.pathname+location.search+'#'+videoIds.get(best).id;
            var key=[identity,Math.round(r.left),Math.round(r.top),Math.round(r.right),Math.round(r.bottom),
              frame?(framePlaying?1:0):(best.paused?0:1),frameProof?1:0].join(',');
            if(force!==true&&key===lastRectKey&&Date.now()-rectSent<3500)return;lastRectKey=key;rectSent=Date.now();
            KinoXBridge.videoRect(r.left,r.top,r.right,r.bottom,
              window.innerWidth,window.innerHeight,frame?framePlaying:!best.paused&&best.readyState>=2,identity,frame,!!tap,frameProof);
          }catch(e){}
        }
        window.__kinoxRect=function(){reportRect(true);};
        window.__kinoxRectAt=function(x,y){if(Number.isFinite(x)&&Number.isFinite(y))reportRect(true,{clientX:x,clientY:y});};
        // Re-open the same 3s + 3s cycle from a genuine tap even after a late MSE mount.
        if(IS_FB)document.addEventListener('click',function(e){if(e.isTrusted&&fbWatchPage())reportRect(true,e);},true);
        var lastRectAt=0;
        function rectSoon(){var n=Date.now();if(rectRaf||n-lastRectAt<150)return;lastRectAt=n;
          rectRaf=requestAnimationFrame(function(){rectRaf=0;reportRect();});}
        window.addEventListener('scroll',rectSoon,{passive:true,capture:true});
        window.addEventListener('resize',rectSoon,{passive:true});
        ['play','pause','playing','loadedmetadata'].forEach(function(ev){
          document.addEventListener(ev,function(e){
            if(e.target&&e.target.tagName==='VIDEO')setTimeout(reportRect,120);},true);});
        setInterval(reportRect,2000);
        var lastCompatScan=0;
        function scan(force){
          if(COMPAT){var n=Date.now();if(n-lastCompatScan<500){reportRect();return;}lastCompatScan=n;}
          if(!force&&(document.hidden||Date.now()-lastScrollAt<900))return;
          try{
            var all=Array.from(document.querySelectorAll('video'));
            var valid=all.filter(function(v){return !isAdBanner(v,all.length);});
            var cands=[];
            valid.forEach(function(v){
              var src=srcOf(v);
              if(src&&src.indexOf('blob:')===0){try{KinoXBridge.blobDetected();}catch(e){}}
              if(src&&src.indexOf('blob:')!==0&&isStream(src)&&!adUrl(src)){
                cands.push({url:src,title:document.title||'',duration:v.duration||0,
                  score:scoreVideo(v),playing:!v.paused&&v.currentTime>0,referer:location.href,origin:location.origin});
              }
            });
            if(cands.length)KinoXBridge.videoCandidates(JSON.stringify(cands));
            reportRect();
            var best=null,bs=-1e9;
            valid.forEach(function(v){var sc=scoreVideo(v);if(sc>bs){bs=sc;best=v;}});
            if(best&&ytWatchPage()){window.__activeVideo=best;window.__kinoxBestVideo=best;window.__kinoxEmptyScans=0;
              try{KinoXBridge.videoDetected(best.currentTime||0,best.duration||0);}catch(e){}}
            else if(ytWatchPage()&&document.querySelector('iframe[src], [class*="player" i] iframe, [id*="player" i] iframe, [class*="player" i] video')){window.__kinoxEmptyScans=0;
              try{KinoXBridge.videoDetected(0,0);}catch(e){}}
            else{window.__kinoxEmptyScans=(window.__kinoxEmptyScans||0)+1;
              if(window.__kinoxEmptyScans>=2){try{KinoXBridge.noVideoDetected();}catch(e){}}}
            if(COMPAT)return;
            var perf=performance.getEntriesByType('resource');
            if(lastPerfIdx>perf.length)lastPerfIdx=0;
            for(var pi=lastPerfIdx;pi<perf.length;pi++){var pn=perf[pi].name;
              if(pn.indexOf('.m3u8')>=0||pn.indexOf('.mp4')>=0)report(pn,90);}
            lastPerfIdx=perf.length;
          }catch(e){}
        }
        window.__kinoxScan=scan;
        var spaTimer=null;
        function scanSoon(){if(spaTimer)clearTimeout(spaTimer);
          spaTimer=setTimeout(function(){spaTimer=null;scan(true);},120);}
        ['yt-navigate-finish','yt-page-data-updated','popstate','hashchange'].forEach(function(ev){
          window.addEventListener(ev,scanSoon,{passive:true});});
        if(!COMPAT)try{
          var hp=history.pushState,hr=history.replaceState;
          history.pushState=function(){var r=hp.apply(this,arguments);scanSoon();return r;};
          history.replaceState=function(){var r=hr.apply(this,arguments);scanSoon();return r;};
        }catch(e){}
        // Detect new sources as the browser observes them; keep the sparse scan as recovery.
        if(!COMPAT&&window.PerformanceObserver)try{
          var mediaObserver=new PerformanceObserver(function(list){
            list.getEntries().forEach(function(e){if(isStream(e.name))report(e.name,90);});
          });
          mediaObserver.observe({entryTypes:['resource']});
        }catch(e){}
        scan(true);setInterval(function(){scan(false);},COMPAT?10000:(window.__kinoxScanMs||8000));})();"""

    /** Anti-clickjacking + diệt overlay nổi. Domain sạch bỏ qua lớp diệt mạnh. */
    private fun adBlockJs(pageUrl: String?): String {
        val level = AdBlockManager.levelFor(pageUrl)
        if (level < AdBlockLevel.MEDIUM || AdBlockManager.isCleanDomain(pageUrl)) return ""
        val lvl = level.ordinal
        return """(function(){if(window.__kinoxAdGuard)return;window.__kinoxAdGuard=1;
        var LEVEL=$lvl;
        try{window.open=function(){return null;};}catch(e){}
        var lastTouch=0;
        document.addEventListener('pointerdown',function(){lastTouch=Date.now();},true);
        document.addEventListener('touchstart',function(){lastTouch=Date.now();},true);
        try{
          var origClick=HTMLAnchorElement.prototype.click;
          HTMLAnchorElement.prototype.click=function(){
            try{
              if(this.hostname&&location.hostname&&this.hostname!==location.hostname&&
                 Date.now()-lastTouch>1500)return;
            }catch(e){}
            return origClick.apply(this,arguments);
          };
        }catch(e){}
        function isTrap(el){
          if(!el||!el.getBoundingClientRect)return false;
          var r=el.getBoundingClientRect(),cs=getComputedStyle(el);
          var big=r.width>=window.innerWidth*0.5&&r.height>=window.innerHeight*0.3;
          var transparent=parseFloat(cs.opacity||'1')===0||
            cs.backgroundColor==='transparent'||cs.backgroundColor==='rgba(0, 0, 0, 0)';
          return big&&transparent&&(cs.position==='fixed'||cs.position==='absolute');
        }
        document.addEventListener('click',function(e){
          try{
            var a=e.target&&e.target.closest?e.target.closest('a'):null;
            var trap=isTrap(e.target)||(a&&isTrap(a));
            var blankOut=a&&a.target==='_blank'&&a.hostname&&location.hostname&&
              a.hostname!==location.hostname;
            if(trap||blankOut){
              e.preventDefault();e.stopImmediatePropagation();
              var bad=trap?(a||e.target):a;
              if(bad&&bad.remove)bad.remove();
            }
          }catch(err){}
        },true);
        var KEYS=['float','sticky-ad','catfish','balloon','popup','overlay-ad','banner-ad','ad-box','quangcao','qc-'];
        function protectedEl(el){
          try{
            if(el.querySelector&&el.querySelector('video,iframe'))return true;
            if(el.closest&&el.closest('header,nav,[role="navigation"],[role="dialog"],form'))return true;
            if(el.querySelector&&el.querySelector('input,textarea,select'))return true;
            var t=(el.textContent||'').trim();
            if(/server\s*#?\s*\d/i.test(t)&&t.length<80)return true;
          }catch(e){}
          return false;
        }
        var adSelector=KEYS.map(function(k){return '[id*="'+k+'" i],[class*="'+k+'" i]';}).join(',');
        function cleanup(){
          try{
            var mainVideo=window.__kinoxBestVideo||window.__kinoxLastPlayedVideo;
            // Chỉ ứng viên overlay: con trực tiếp body + selector khóa quảng cáo.
            // Quét body* + getComputedStyle từng phần tử là thủ phạm lag chính.
            var cand=new Set(document.querySelectorAll('body>*'));
            document.querySelectorAll(adSelector).forEach(function(el){cand.add(el);});
            Array.from(cand).slice(0,400).forEach(function(el){
              if(mainVideo&&(el===mainVideo||el.contains(mainVideo)))return;
              var cs=getComputedStyle(el);
              if(cs.position!=='fixed'&&cs.position!=='sticky')return;
              if(protectedEl(el))return;
              var z=parseInt(cs.zIndex||'0',10)||0;
              var r=el.getBoundingClientRect();
              var idc=((el.id||'')+' '+(el.className&&el.className.baseVal!==undefined?'':(el.className||''))).toLowerCase();
              var keyHit=KEYS.some(function(k){return idc.indexOf(k)>=0;});
              var linkOut=false;
              el.querySelectorAll&&el.querySelectorAll('a[href]').forEach(function(a){
                if(a.hostname&&location.hostname&&a.hostname!==location.hostname)linkOut=true;});
              var gif=!!(el.querySelector&&el.querySelector('img[src*=".gif"]'));
              var bannerVid=!!(el.querySelector&&el.querySelector('video[autoplay][muted][loop]'));
              var emptyCover=r.width>=window.innerWidth*0.7&&r.height>=window.innerHeight*0.5&&
                cs.position==='fixed'&&!(el.querySelector&&el.querySelector('video'))&&
                !(el.textContent||'').trim();
              if(emptyCover||(z>=(LEVEL>=3?10:99)&&(linkOut||gif||bannerVid||keyHit))){
                el.style.setProperty('display','none','important');
                el.style.setProperty('pointer-events','none','important');
                if(el.remove)el.remove();
              }
            });
          }catch(e){}
        }
        function cleanupStacked(){
          if(LEVEL<3)return;
          try{
            Array.from(document.querySelectorAll('section,center,footer,body>div')).slice(0,200).forEach(function(el){
              var links=el.querySelectorAll?el.querySelectorAll('a[target="_blank"] img'):[];
              if(links.length>=2&&!protectedEl(el)){
                var out=false;
                el.querySelectorAll('a[href]').forEach(function(a){
                  if(a.hostname&&location.hostname&&a.hostname!==location.hostname)out=true;});
                if(out){el.style.setProperty('display','none','important');}
              }
            });
          }catch(e){}
        }
        cleanup();cleanupStacked();
        var timer=null;
        try{
          new MutationObserver(function(muts){
            if(timer)return; // throttle, không debounce reset liên tục
            var big=false;
            for(var i=0;i<muts.length;i++){if(muts[i].addedNodes.length>2){big=true;break;}}
            if(!big)return;
            timer=setTimeout(function(){timer=null;if(!document.hidden){cleanup();cleanupStacked();}},5000);
          }).observe(document.documentElement,{childList:true,subtree:true});
        }catch(e){}
        })();"""
    }

    private val client = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            try {
                val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                if (AdBlockManager.isAdUrl(url, if (view === webView) currentPageUrl else request?.requestHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                if (!::webView.isInitialized || view !== webView) return super.shouldInterceptRequest(view, request)
                val path = request?.url?.path.orEmpty()
                val plausibleMedia = path.endsWith(".m3u8", ignoreCase = true) ||
                    path.endsWith(".mp4", ignoreCase = true) || path.endsWith(".webm", ignoreCase = true)
                if (!plausibleMedia || request?.isForMainFrame == true || !mediaCandidate(url))
                    return super.shouldInterceptRequest(view, request)
                val lower = url.lowercase()
                val isStream = !lower.startsWith("blob:") &&
                    !IMG_EXT_RE.containsMatchIn(lower) && !isAdVideoUrl(url) &&
                    !STREAM_JUNK_RE.containsMatchIn(lower)
                if (isStream) {
                    val headers = HashMap<String, String>()
                    request?.requestHeaders?.let { headers.putAll(it) }
                    val pageUrl = currentPageUrl
                    // openPlayer refreshes CookieManager for the selected media URL.
                    // No synchronous cookie-store round trip on the WebView request thread.
                    if (headers.keys.none { it.equals("Referer", true) } && pageUrl.isNotEmpty()) headers["Referer"] = pageUrl
                    val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: pageUrl
                    if (headers.keys.none { it.equals("Origin", true) }) {
                        val o = runCatching { val u = Uri.parse(ref); "${u.scheme}://${u.host}" }.getOrDefault("")
                        if (o.isNotBlank() && !o.endsWith("null")) headers["Origin"] = o
                    }
                    if (headers.keys.none { it.equals("User-Agent", true) } && currentUserAgent.isNotBlank())
                        headers["User-Agent"] = currentUserAgent
                    // Ưu tiên .m3u8 hơn .mp4; Referer giữ nguyên của iframe trong requestHeaders,
                    // chỉ bổ sung URL trang khi request không có Referer (ở trên).
                    val isHls = lower.contains(".m3u8")
                    if (view === webView) {
                        upsertDetectedVideo(DetectedVideo(
                            url = url, headers = headers,
                            score = if (isHls) 100 else 40,
                            pageUrl = pageUrl,
                            frameHost = Uri.parse(ref).host ?: "",
                            sessionId = playbackSessionId))
                    }
                    runOnUiThread {
                        if (view === webView && !isFinishing && !isDestroyed &&
                            home.visibility != View.VISIBLE && !theater && customView == null) {
                            showFloatingBtn()
                        }
                        if (view === webView && !isFinishing && !isDestroyed) maybeAutoPlay()
                    }
                }
            } catch (_: Throwable) {
                // Không bao giờ để lỗi bắt stream giết app trên WebView IO thread.
            }
            return super.shouldInterceptRequest(view, request)
        }
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            if (BuildConfig.DEBUG) android.util.Log.e("KinoX", "WebView render process gone, didCrash=" + (detail?.didCrash() ?: false))
            recreateWebViewAfterRendererGone()
            return true
        }
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val req = request ?: return false
            val url = req.url.toString()
            if (!req.isForMainFrame) return !LinkRouter.allowedFrameScheme(req.url.scheme)
            if (!LinkRouter.isHttp(url)) {
                if (url == "about:blank") return false
                if (view == null || view !== webView) return true
                return handleCustomNavigation(view, url, explicit = req.hasGesture())
            }
            if (AdBlockManager.levelFor(view?.url) >= AdBlockLevel.MEDIUM && request?.isForMainFrame == true) {
                val cur = mainDomain(Uri.parse(view?.url ?: "").host)
                val next = mainDomain(request.url.host)
                if (cur.isNotBlank() && next.isNotBlank() && cur != next &&
                    AdBlockManager.shouldBlock(url, view?.url)) { toast("Đã chặn 1 trang quảng cáo"); return true }
            }
            if (view != null) {
                val state = navigationState(view)
                if (req.hasGesture() && !req.isRedirect) state.begin()
                state.sourceHost = req.url.host
            }
            return false
        }
        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            if (view != null && url != null && url != "about:blank") {
                if (!LinkRouter.isHttp(url)) {
                    if (view === webView) handleCustomNavigation(view, url, lateError = true) else view.stopLoading()
                    return
                }
                navigationState(view).sourceHost = Uri.parse(url).host
            }
            val tab = TabManager.tabs.firstOrNull { it.webView === view }
            if (tab != null && url != null) { tab.url = url }
            if (view !== webView) return
            currentPageUrl = url ?: ""
            markScrolling() // chuyen trang: scrim tinh, refresh sau 300ms
            antiAdblockRunnable?.let { handler.removeCallbacks(it) }
            resetDetectedVideos(); nextEpisodeUrl = null
            progress.visibility = View.VISIBLE
            scheduleWebChrome(false)
            if (url != null && home.visibility != View.VISIBLE) {
                if (barsHidden) { islandSavedUrl = url; urlField.setText(shortDomain(url)); urlField.textAlignment = View.TEXT_ALIGNMENT_CENTER }
                else urlField.setText(url)
            }
            maybeApplyProxyProfile(url)
            // Inject sớm để hook fetch/XHR bắt stream ngay, không chờ page finished.
            view.evaluateJavascript(scanIntervalJs() + bridgeJs, null)
        }
        override fun onPageFinished(view: WebView?, url: String?) {
            if (url != null && url != "about:blank" && !LinkRouter.isHttp(url)) return
            val tab = TabManager.tabs.firstOrNull { it.webView === view }
            if (tab != null && url != null) {
                tab.url = url; tab.title = view?.title?.ifBlank { url } ?: url
                // Capture on tab switching/opening the tab grid, not the page-load critical path.
            }
            if (view === webView) currentUserAgent = view?.settings?.userAgentString ?: currentUserAgent
            view?.evaluateJavascript(scanIntervalJs() + bridgeJs, null)
            view?.evaluateJavascript(scrollWatchJs, null)
            val lv = AdBlockManager.levelFor(url)
            val compat = WebCompatibility.lightPage(AdBlockManager.hostOf(url))
            if (lv != AdBlockLevel.OFF && !compat) {
                view?.evaluateJavascript(AdBlockManager.cssJs(lv), null)
                view?.evaluateJavascript(adBlockJs(url), null)
            }
            view?.evaluateJavascript(forceDarkJs(), null)
            if (!compat) view?.evaluateJavascript(viewportGuardJs, null)
            if (view !== webView) return
            currentPageUrl = url ?: ""
            progress.visibility = View.GONE
            if (url != null && url.startsWith("http")) {
                if (!isIncognitoActive()) {
                    Prefs.lastUrl = normalizeUrl(url); Prefs.lastTitle = webView.title ?: ""
                }
                val pinnedNow = SpeedDialManager.contains(url); pinBtn.setImageResource(if (pinnedNow) R.drawable.ic_nav_pin_filled else R.drawable.ic_nav_pin); pinBtn.setColorFilter(if (pinnedNow) Theme.accent(this@MainActivity) else Theme.sub(this@MainActivity))
                scanNextEpisode()
                scheduleAntiAdblockHint(url)
            }
            // Khôi phục cuộn 1 lần cho tab vừa tải lại sau khởi động/chọn tab suspended.
            activeTab()?.let { t ->
                if (t.restoredScrollY > 0) {
                    val y = t.restoredScrollY; t.restoredScrollY = 0
                    handler.postDelayed({ if (!isFinishing && !isDestroyed) webView.scrollTo(0, y) }, 600)
                }
            }
            syncAddressChrome(); saveSession()
            scheduleOpticalBands()
        }
        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            // SPA (YouTube) đổi trang không qua onPageFinished: inject lại
            // bridgeJs, guard trong JS biến lần inject này thành re-scan.
            if (view === webView) {
                view?.evaluateJavascript(scanIntervalJs() + bridgeJs, null)
                // Đổi route SPA: reset timer anti-adblock theo trang mới.
                if (!url.isNullOrBlank() && url.startsWith("http")) {
                    currentPageUrl = url
                    syncAddressChrome()
                    scheduleAntiAdblockHint(url)
                    if (isYouTubeNonWatchPage()) cleanupAfterPlayerExit()
                }
            }
        }
        override fun onPageCommitVisible(view: WebView?, url: String?) {
            super.onPageCommitVisible(view, url)
            if (view != null && url != null && LinkRouter.isHttp(url)) {
                navigationState(view).committedHttp = url
            }
            if (view === webView) view?.evaluateJavascript(scanIntervalJs() + bridgeJs, null)
        }
        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame != true) return
            val code = error?.errorCode ?: return
            if (code == ERROR_UNSUPPORTED_SCHEME && view != null && view === webView) {
                handleCustomNavigation(view, request.url.toString(), lateError = true)
                return
            }
            if (code == ERROR_CONNECT || code == ERROR_TIMEOUT || code == ERROR_HOST_LOOKUP || code == ERROR_FAILED_SSL_HANDSHAKE) {
                val url = request.url.toString()
                if (BypassManager.effectiveMode() == BypassMode.DPI && licenseManager.hasBypassProxyRelay() && lastFallbackUrl != url) {
                    lastFallbackUrl = url
                    if (BypassManager.autoFallback && licenseManager.hasBypassProxyRelay()) huntProxy()
                    else AlertDialog.Builder(this@MainActivity).setTitle("Trang bị chặn sâu?")
                        .setPositiveButton("Săn Proxy Free") { _, _ -> huntProxy() }
                        .setNegativeButton("Bỏ qua", null).show()
                }
            }
        }
    }
    /** Trang xem/phát thật theo URL (không phải root/listing/poster grid). */
    private fun isWatchLikeUrl(url: String): Boolean {
        val u = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val path = (u.path ?: "").lowercase()
        if (path.isBlank() || path == "/") return false
        val listing = listOf("/the-loai", "/category", "/genre", "/quoc-gia", "/country",
            "/tag/", "/search", "/tim-kiem", "/danh-sach", "/phim-le", "/phim-bo",
            "/hoat-hinh", "/tv-shows", "/movies", "/series", "/list", "/browse")
        if (listing.any { path.startsWith(it) }) return false
        val watch = listOf("/xem-phim", "/watch", "/play", "/episode", "/tap-",
            "/xem/", "/video/", "/movie/", "/phim/")
        if (watch.any { path.contains(it) }) return true
        val q = (u.query ?: "").lowercase()
        return q.contains("ep=") || q.contains("tap=") || q.contains("episode=")
    }
    /** Host kẹt anti-adblock: chỉ gợi ý trên trang xem/phát thật (URL mẫu
     *  xem hoặc khung player lớn), không bật ở root/listing/lưới poster.
     *  Sau ~8s không ra video/stream và lọc đang bật -> gợi ý 1 chạm,
     *  tối đa 1 lần/host/phiên, reset timer khi đổi route/SPA. */
    private fun scheduleAntiAdblockHint(url: String) {
        antiAdblockRunnable?.let { handler.removeCallbacks(it) }
        val host = AdBlockManager.hostOf(url)
        if (host.isBlank() || host in antiAdblockHintedHosts) return
        if (AdBlockManager.levelFor(url) == AdBlockLevel.OFF) return
        if (AdBlockManager.isCleanDomain(url)) return
        val watchLike = isWatchLikeUrl(url)
        val r = Runnable {
            if (isFinishing || isDestroyed || theater || customView != null) return@Runnable
            if (AdBlockManager.hostOf(currentPageUrl) != host) return@Runnable
            if (home.visibility == View.VISIBLE) return@Runnable
            if (detectedVideos.isNotEmpty() || detectedVideoUrl != null ||
                videoDuration > 0 || blobOnlySource) return@Runnable
            if (AdBlockManager.levelFor(currentPageUrl) == AdBlockLevel.OFF) return@Runnable
            // Probe: chỉ tính dấu hiệu player thật — khung player/iframe lớn
            // (>=300x150, không phải card/poster) hoặc nút Server trên trang
            // xem. Text "tập N" trên lưới poster trang chủ không còn kích hoạt.
            webView.evaluateJavascript(
                """(function(){try{
                  var watchLike=${if (watchLike) "true" else "false"};
                  var player=document.querySelector('.jwplayer,.video-js,.plyr,.art-video-player,.dplayer,#player,.player-container');
                  var pr=player?player.getBoundingClientRect():null;
                  var bigPlayer=!!(pr&&pr.width>=300&&pr.height>=150);
                  var bigFrame=false;
                  var frames=document.querySelectorAll('iframe');
                  for(var i=0;i<frames.length;i++){var fr=frames[i].getBoundingClientRect();
                    if(fr.width>=300&&fr.height>=150)bigFrame=true;}
                  var serverBtn=watchLike&&/server\s*#?\s*\d|chon server|chọn server/i
                    .test((document.body&&document.body.innerText||'').slice(0,6000));
                  if(document.querySelector('video'))return '0';
                  return (bigPlayer||serverBtn||(watchLike&&bigFrame))?'1':'0';
                }catch(e){return '0';}})();"""
            ) { res -> if (res == "\"1\"") showAntiAdblockHint(host) }
        }
        antiAdblockRunnable = r
        handler.postDelayed(r, 8000)
    }
    private fun showAntiAdblockHint(host: String) {
        if (host in antiAdblockHintedHosts || isFinishing || isDestroyed) return
        antiAdblockHintedHosts.add(host)
        val cur = AdBlockManager.levelFor(currentPageUrl)
        val lower = AdBlockLevel.values()[(cur.ordinal - 1).coerceAtLeast(0)]
        val builder = AlertDialog.Builder(this)
            .setTitle("Trang có thể đang chặn trình phát")
            .setMessage("$host chưa hiện video sau vài giây ở nấc chặn QC ${cur.label}. " +
                "Hạ nấc hoặc tắt lọc riêng trang này rồi tải lại?")
            .setPositiveButton("Hạ xuống ${lower.label}") { _, _ ->
                AdBlockManager.setLevelForHost(currentPageUrl, lower)
                toast("Chặn QC trang này: ${lower.label}"); webView.reload()
            }
            .setNegativeButton("Bỏ qua", null)
        if (lower != AdBlockLevel.OFF) builder.setNeutralButton("Tắt lọc trang này") { _, _ ->
            AdBlockManager.setLevelForHost(currentPageUrl, AdBlockLevel.OFF)
            toast("Đã tắt chặn QC cho $host"); webView.reload()
        }
        builder.show()
    }
    private fun huntProxy() {
        if (!licenseManager.hasBypassProxyRelay()) {
            openVipSheet(KinoXFeature.BYPASS_PROXY_RELAY)
            return
        }
        toast("Đang thử kết nối lại…")
        scope.launch {
            val found = FreeProxyHunter.findFastest()
            if (found != null) {
                BypassManager.autoHost = found.first; BypassManager.autoPort = found.second
                BypassManager.mode = BypassMode.AUTO_PROXY; BypassManager.apply(); updateShield(); webView.reload()
            } else toast("Không thể kết nối. Vui lòng thử lại.")
        }
    }
    private val chrome = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            if (!::webView.isInitialized || view !== webView) return
            progress.progress = newProgress
            progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
        }
        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
            val href = view?.hitTestResult?.extra
            if (href != null && !LinkRouter.isHttp(href)) {
                if (isUserGesture && view === webView) handleCustomNavigation(webView, href, explicit = true)
                return false
            }
            if (AdBlockManager.levelFor(webView.url) >= AdBlockLevel.MEDIUM && href != null) {
                val cur = mainDomain(Uri.parse(webView.url ?: "").host)
                val next = mainDomain(Uri.parse(href).host)
                if (cur.isNotBlank() && next.isNotBlank() && cur != next) {
                    toast("Đã chặn 1 trang quảng cáo"); return false
                }
                hideHome(); webView.loadUrl(browserAddress(href)); return false
            }
            return false
        }
        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null) { callback?.onCustomViewHidden(); return }
            if (customView != null) { callback?.onCustomViewHidden(); return }
            customView = view; customCallback = callback
            floatingBtn.visibility = View.GONE; addressBar.visibility = View.GONE
            toolbarWrap.visibility = View.GONE; suggestBox.visibility = View.GONE
            layoutBars()
            theaterContainer.setBackgroundColor(Color.BLACK)
            theaterContainer.setPadding(0, 0, 0, 0)
            theaterContainer.visibility = View.VISIBLE
            theaterContainer.addView(view, 0, FrameLayout.LayoutParams(-1, -1))
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            enterFullscreen()
            if (!theater) {
                // Web's own fullscreen button is a separate route. Allow
                // native website controls and preserve paused/playing state;
                // only the dedicated KinoX button enters KinoX Theater.
                NetworkWorkState.theaterStreaming = true
                theaterOverlay.hide()
                theaterLoading.hideLoading()
            } else {
                theaterOverlay.bringToFront()
            }
            restoreVideoImmersive()
        }
        override fun onHideCustomView() {
            val v = customView ?: return
            (v.parent as? ViewGroup)?.removeView(v); customView = null
            customCallback?.onCustomViewHidden(); customCallback = null
            if (!theater) {
                NetworkWorkState.theaterStreaming = false
                theaterContainer.visibility = View.GONE
                addressBar.visibility = View.VISIBLE; toolbarWrap.visibility = View.VISIBLE
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                exitFullscreen(); layoutBars()
                if (home.visibility != View.VISIBLE) requestVideoRect()
            }
        }
    }

    // ---------- History & Settings ----------
    private fun showHistory() {
        val items = WatchHistoryManager.all()
        if (items.isEmpty()) { toast("Chưa có lịch sử xem"); return }
        val labels = items.map { "${it.title}\n${Uri.parse(it.url).host} • ${fmtTime(it.currentTime)} / ${fmtTime(it.duration)}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Lịch sử xem")
            .setItems(labels) { _, i -> openHistoryUrl(items[i].url) }
            .setNeutralButton("Xóa hết") { _, _ -> WatchHistoryManager.clearAll(); buildHome() }
            .setNegativeButton("Đóng", null).show()
    }
    private fun settingsHeading(title: TextView): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        val value = title.text.toString()
        val icon = when {
            value.startsWith("Chế độ hiển thị") -> R.drawable.ic_menu_moon
            value.startsWith("Ép nền tối") -> R.drawable.ic_menu_moon
            value.startsWith("Chế độ Máy tính") -> R.drawable.ic_menu_desktop
            value.startsWith("Độ xuyên") -> R.drawable.ic_player_aspect
            value.startsWith("Nhảy Intro") -> R.drawable.ic_player_skip_intro
            value.contains("quảng cáo", true) || value.contains("QC", true) -> R.drawable.ic_menu_shield
            value.startsWith("Khóa") -> R.drawable.ic_player_lock
            else -> R.drawable.ic_menu_settings
        }
        val tone = when (icon) {
            R.drawable.ic_menu_shield -> 0xFFA78BFA.toInt()
            R.drawable.ic_menu_moon -> 0xFF818CF8.toInt()
            R.drawable.ic_player_skip_intro -> 0xFF34D399.toInt()
            else -> Theme.accent(this@MainActivity)
        }
        addView(ImageView(this@MainActivity).apply {
            setImageResource(icon); setColorFilter(tone)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat(); setColor((tone and 0x00FFFFFF) or 0x26000000)
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(10) })
        addView(title, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun segmentSurface(selected: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(17).toFloat()
        setColor(if (Theme.dark(this@MainActivity)) {
            if (selected) 0xFF62646A.toInt() else 0xFF33353A.toInt()
        } else {
            if (selected) Color.WHITE else 0xFFE2E4E8.toInt()
        })
    }

    private fun segmentButton(textValue: String, selected: Boolean) = Button(this).apply {
        text = textValue; textSize = 13f; isAllCaps = false
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(dp(4), 0, dp(4), 0)
        stateListAnimator = null
        includeFontPadding = false
        maxLines = 1
        setTextColor(if (selected) Theme.text(this@MainActivity) else Theme.sub(this@MainActivity))
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        background = if (selected) segmentSurface(true) else null
    }

    private fun selectSegment(seg: LinearLayout, index: Int) {
        for (j in 0 until seg.childCount) {
            val child = seg.getChildAt(j) as? Button ?: continue
            child.background = if (j == index) segmentSurface(true) else null
            child.setTextColor(if (j == index) Theme.text(this) else Theme.sub(this))
        }
    }

    private fun segmentRow(title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(11), dp(14), dp(11)) }
        row.addView(settingsHeading(label(title, 16f, Theme.text(this))))
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = segmentSurface(false)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        options.forEachIndexed { i, opt ->
            val b = segmentButton(opt, i == selected).apply {
                setOnClickListener {
                    onPick(i)
                    if (!opt.contains("🔒")) selectSegment(seg, i)
                }
            }
            seg.addView(b, LinearLayout.LayoutParams(0, dp(36), 1f))
        }
        row.addView(seg, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
        return row
    }

    private fun switchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12)); minimumHeight = dp(54) }
        row.addView(settingsHeading(label(title, 16f, Theme.text(this))), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Switch(this).apply {
            isChecked = checked; contentDescription = title
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Theme.accent(this@MainActivity), if (Theme.dark(this@MainActivity)) 0xFF55575D.toInt() else 0xFFBCC0C8.toInt()))
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        return row
    }
    private fun card(title: String, vararg rows: View): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(label(title, 12f, Theme.sub(this), true).apply { setPadding(dp(6), dp(18), 0, dp(8)) })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(if (Theme.dark(this@MainActivity)) 0xFF1A1C21.toInt() else 0xFFFFFFFF.toInt())
                setStroke(dp(1).coerceAtLeast(1), Theme.border(this@MainActivity))
            }
        }
        rows.forEachIndexed { i, r ->
            box.addView(r)
            if (i < rows.size - 1) box.addView(View(this).apply { setBackgroundColor(Theme.border(this@MainActivity)) },
                LinearLayout.LayoutParams(-1, 1).apply { leftMargin = dp(14) })
        }
        wrap.addView(box); return wrap
    }
    /** Slider độ xuyên thấu kính 10–100% + preset + live preview thanh kính thật trên dải màu (VIP bit13). */
    private fun glassSettingsRow(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12)) }
        val hasGlassVip = licenseManager.hasGlassTransparency()
        val effGlass = effectiveGlassTransparency()
        val title = label(
            if (hasGlassVip) "Độ xuyên thấu kính: $effGlass%"
            else "Độ xuyên thấu kính: $effGlass% (Free cố định • VIP để tùy chỉnh)",
            15f, Theme.text(this))
        box.addView(settingsHeading(title))
        // Preview: dải màu poster mẫu + viên thuốc GlassBackdropView thật + chữ mẫu.
        val preview = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#344984"), Color.parseColor("#B25C78"),
                    Color.parseColor("#DFA860"))).apply { cornerRadius = dp(14).toFloat() }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                }
            }
        }
        val previewGlass = glassBackdrop(22)
        preview.addView(previewGlass, FrameLayout.LayoutParams(-1, dp(44)).apply {
            leftMargin = dp(12); rightMargin = dp(12); topMargin = dp(10); bottomMargin = dp(10) })
        preview.addView(label("KinoX  •••", 15f, Theme.text(this), true).apply {
            gravity = Gravity.CENTER; elevation = dp(2).toFloat(); translationZ = dp(2).toFloat()
            setShadowLayer(4f, 0f, 1f, Color.argb(140, 0, 0, 0))
        }, FrameLayout.LayoutParams(-1, dp(44)).apply {
            leftMargin = dp(12); rightMargin = dp(12); topMargin = dp(10) })
        box.addView(preview, LinearLayout.LayoutParams(-1, dp(64)).apply { topMargin = dp(10) })
        var presetBar: LinearLayout? = null
        val seek = SeekBar(this).apply {
            max = 90; progress = effGlass - 10
            contentDescription = "Độ xuyên thấu kính"
            progressTintList = android.content.res.ColorStateList.valueOf(Theme.accent(this@MainActivity))
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (!licenseManager.hasGlassTransparency()) {
                        sb?.progress = effectiveGlassTransparency() - 10
                        openVipSheet(KinoXFeature.GLASS_TRANSPARENCY)
                        return
                    }
                    val v = p + 10
                    Prefs.glassTransparency = v
                    title.text = "Độ xuyên thấu kính: $v%"
                    previewGlass.transparency = v / 100f
                    presetBar?.let { selectSegment(it, listOf(90, 68, 35).indexOf(v)) }
                    applyGlassTransparency()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(seek, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = segmentSurface(false)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        listOf("Trong veo" to 90, "Cân bằng" to 68, "Đậm" to 35).forEachIndexed { index, (name, v) ->
            presets.addView(segmentButton(if (!hasGlassVip && v != 68) "$name 🔒" else name, effGlass == v).apply {
                setOnClickListener {
                    if (v != 68 && !licenseManager.hasGlassTransparency()) {
                        openVipSheet(KinoXFeature.GLASS_TRANSPARENCY)
                        return@setOnClickListener
                    }
                    Prefs.glassTransparency = v
                    seek.progress = v - 10
                    title.text = "Độ xuyên thấu kính: $v%"
                    previewGlass.transparency = v / 100f
                    selectSegment(presets, index)
                    applyGlassTransparency()
                }
            }, LinearLayout.LayoutParams(0, dp(36), 1f))
        }
        presetBar = presets
        box.addView(presets, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        return box
    }
    /** URL danh sách chặn từ xa (ETag + cache); trống = chỉ danh sách tích hợp (VIP bit14). */
    private fun blocklistSettingsRow(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12)) }
        val hasFullAdBlock = licenseManager.hasFullAdBlock()
        box.addView(label(
            if (hasFullAdBlock) "Danh sách chặn từ xa" else "Danh sách chặn từ xa 🔒 VIP",
            15f, Theme.text(this)))
        val status = label(
            when {
                !hasFullAdBlock -> "Bản Free dùng danh sách chặn cơ bản tích hợp"
                AdBlockManager.remoteDomains.isEmpty() -> "Đang dùng danh sách tích hợp"
                else -> "Cache: ${AdBlockManager.remoteDomains.size} domain"
            },
            12f, Theme.sub(this))
        val input = EditText(this).apply {
            hint = "URL HTTPS (để trống = tích hợp)"
            setText(Prefs.remoteBlocklistUrl); setTextColor(Theme.text(this@MainActivity))
            textSize = 13f; inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(input)
        box.addView(Button(this).apply {
            text = "Lưu & cập nhật danh sách"
            background = glass(dp(8).toFloat(), Theme.pill(this@MainActivity))
            setTextColor(Theme.text(this@MainActivity))
            setOnClickListener {
                if (!licenseManager.hasFullAdBlock()) {
                    openVipSheet(KinoXFeature.FULL_ADBLOCK)
                    return@setOnClickListener
                }
                val url = input.text.toString().trim()
                if (url != Prefs.remoteBlocklistUrl) Prefs.remoteBlocklistEtag = ""
                Prefs.remoteBlocklistUrl = url
                if (!url.startsWith("https://")) {
                    toast(if (url.isBlank()) "Đã xóa URL — dùng danh sách tích hợp"
                          else "URL phải bắt đầu bằng https://")
                    return@setOnClickListener
                }
                status.text = "Đang tải danh sách…"
                scope.launch {
                    val n = withContext(Dispatchers.IO) { RemoteBlocklist.refresh() }
                    if (n != null) {
                        status.text = "Cache: $n domain"
                        toast("Đã cập nhật danh sách chặn: $n domain")
                        if (home.visibility != View.VISIBLE) webView.reload()
                    } else {
                        status.text = if (AdBlockManager.remoteDomains.isEmpty())
                            "Tải lỗi/chưa đổi — đang dùng danh sách tích hợp"
                        else "Tải lỗi/chưa đổi — giữ cache ${AdBlockManager.remoteDomains.size} domain"
                        toast("Không tải được danh sách mới, giữ bản cũ")
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(6) })
        box.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        return box
    }
    private fun freezeSettingsSheet(open: Boolean) {
        settingsSheets = (settingsSheets + if (open) 1 else -1).coerceAtLeast(0)
        blurEnabledState = null; refreshBlurState()
        if (!open) restoreVideoImmersive()
    }
    private fun showSettings() {
        freezeSettingsSheet(true)
        val dialog = BottomSheetDialog(this)
        dialog.setOnDismissListener { freezeSettingsSheet(false) }
        val scroll = ScrollView(this).apply {
            setOnScrollChangeListener { _, _, y, _, old -> if (y != old) markScrolling() }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28)); setBackgroundColor(Theme.bg(this@MainActivity)) }
        // Tiêu đề Cài đặt + số hiệu phiên bản chữ nhỏ ở góc phải (chỉ UI)
        val settingsHeader = FrameLayout(this)
        settingsHeader.addView(label("Cài đặt", 19f, Theme.text(this), true).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(-1, dp(48)))
        settingsHeader.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_player_close); setColorFilter(Theme.text(this@MainActivity))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            contentDescription = "Đóng cài đặt"
            background = liquidGlass(this@MainActivity, 23, GlassStyle.REGULAR, Theme.dark(this@MainActivity), true)
            setOnClickListener { dialog.dismiss() }
        }, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.START or Gravity.CENTER_VERTICAL))
        val cornerVer = try { val pi = packageManager.getPackageInfo(packageName, 0)
            "v${pi.versionName} (${pi.longVersionCode})" } catch (e: Exception) { "" }
        settingsHeader.addView(label(cornerVer, 10f, Theme.sub(this)).apply { gravity = Gravity.END },
            FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        col.addView(settingsHeader)

        val licState = licenseManager.tickRemaining()
        val isVipSettings = licState.isVip
        val vipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setOnClickListener { dialog.dismiss(); openVipSheet() }
        }
        val vipTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        vipTexts.addView(label(
            if (isVipSettings) "★  KinoX VIP • Còn ${LicenseManager.formatVipRemaining(licState.vipRemainingSec)}"
            else "★  KinoX VIP (Bản Free)",
            15f, if (isVipSettings) Color.parseColor("#10B981") else Color.parseColor("#F59E0B"), true))
        vipTexts.addView(label(
            if (isVipSettings) "Offline còn: ${LicenseManager.formatOfflineRemaining(licState.offlineRemainingSec)} • Chạm để xem chi tiết"
            else licState.statusMessage,
            12f, Theme.sub(this)))
        vipRow.addView(vipTexts, LinearLayout.LayoutParams(0, -2, 1f))
        vipRow.addView(label("›", 18f, Theme.sub(this)))
        col.addView(card("BẢN QUYỀN KINOX VIP", vipRow))

        col.addView(card("GIAO DIỆN",
            segmentRow("Chế độ hiển thị", listOf("Tối", "Sáng", "Hệ thống"),
                listOf("dark", "light", "system").indexOf(Prefs.theme).coerceAtLeast(0)) {
                Prefs.theme = listOf("dark", "light", "system")[it]; applyTheme(); dialog.dismiss(); showSettings() },
            switchRow("Ép nền tối cho web", Prefs.forceDarkWeb) { setForceDark(it) },
            switchRow("Chế độ Máy tính", Prefs.desktopSite) { setDesktopSite(it) },
            glassSettingsRow()))

        val hasFullAdBlock = licenseManager.hasFullAdBlock()
        val effAdLevel = KinoXVipGate.effectiveAdBlockLevel(Prefs.adBlockLevel, hasFullAdBlock)
        val hasIntroVip = licenseManager.hasIntroSkip()
        val effIntro = effectiveIntroSkip()
        col.addView(card("TRẢI NGHIỆM XEM",
            switchRow("Chặn quảng cáo & Pop-up", effAdLevel != AdBlockLevel.OFF) {
                val target = if (it) KinoXVipGate.effectiveAdBlockLevel(Prefs.adBlockLastLevel, hasFullAdBlock) else AdBlockLevel.OFF
                Prefs.adBlockLevel = target; webView.reload() },
            segmentRow("Nấc chặn QC",
                if (hasFullAdBlock) listOf("Tắt", "Nhẹ", "Vừa", "Mạnh") else listOf("Tắt", "Nhẹ", "Vừa🔒", "Mạnh🔒"),
                effAdLevel.ordinal) { i ->
                val lv = AdBlockLevel.values()[i]
                if (lv.ordinal > AdBlockLevel.LIGHT.ordinal && !licenseManager.hasFullAdBlock()) {
                    dialog.dismiss(); openVipSheet(KinoXFeature.FULL_ADBLOCK); return@segmentRow
                }
                Prefs.adBlockLevel = lv
                if (lv != AdBlockLevel.OFF) Prefs.adBlockLastLevel = lv
                if (home.visibility != View.VISIBLE) webView.reload() },
            segmentRow("Nhảy Intro",
                if (hasIntroVip) listOf("60s", "85s", "90s", "120s") else listOf("60s", "85s🔒", "90s🔒", "120s🔒"),
                listOf(60, 85, 90, 120).indexOf(effIntro).coerceAtLeast(0)) { i ->
                val secs = listOf(60, 85, 90, 120)[i]
                if (secs != 60 && !licenseManager.hasIntroSkip()) {
                    dialog.dismiss(); openVipSheet(KinoXFeature.INTRO_SKIP); return@segmentRow
                }
                Prefs.introSkip = secs },
            blocklistSettingsRow()))

        val hasBypassVip = licenseManager.hasBypassProxyRelay()
        val effBypass = BypassManager.effectiveMode()
        val manualBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(6), dp(14), dp(12))
            visibility = if (effBypass == BypassMode.MANUAL_PROXY) View.VISIBLE else View.GONE }
        val hostIn = EditText(this).apply { hint = "Host"; setText(BypassManager.manualHost); setTextColor(Theme.text(this@MainActivity)) }
        val portIn = EditText(this).apply { hint = "Port"; setText(BypassManager.manualPort.takeIf { it > 0 }?.toString() ?: "")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER; setTextColor(Theme.text(this@MainActivity)) }
        val userIn = EditText(this).apply { hint = "User (nếu có)"; setText(BypassManager.manualUser); setTextColor(Theme.text(this@MainActivity)) }
        val passIn = EditText(this).apply { hint = "Pass (nếu có)"; setText(BypassManager.manualPass); setTextColor(Theme.text(this@MainActivity)) }
        manualBox.addView(segmentRow("Loại", listOf("HTTP", "SOCKS5"), if (BypassManager.manualType == "SOCKS5") 1 else 0) {
            BypassManager.manualType = if (it == 1) "SOCKS5" else "HTTP" })
        manualBox.addView(hostIn); manualBox.addView(portIn); manualBox.addView(userIn); manualBox.addView(passIn)
        manualBox.addView(Button(this).apply { text = "Lưu & kết nối"
            setOnClickListener {
                if (!licenseManager.hasBypassProxyRelay()) {
                    dialog.dismiss(); openVipSheet(KinoXFeature.BYPASS_PROXY_RELAY); return@setOnClickListener
                }
                BypassManager.manualHost = hostIn.text.toString().trim()
                BypassManager.manualPort = portIn.text.toString().toIntOrNull() ?: 0
                BypassManager.manualUser = userIn.text.toString(); BypassManager.manualPass = passIn.text.toString()
                BypassManager.mode = BypassMode.MANUAL_PROXY; BypassManager.apply(); updateShield(); webView.reload() } })
        val changeProxy = Button(this).apply { text = "Đổi Proxy Free khác"; background = null
            setTextColor(Theme.accent(this@MainActivity))
            visibility = if (effBypass == BypassMode.AUTO_PROXY) View.VISIBLE else View.GONE
            setOnClickListener { huntProxy() } }
        col.addView(card("VƯỢT CHẶN MẠNG",
            segmentRow("Chế độ",
                if (hasBypassVip) listOf("Tắt", "DPI", "Proxy", "Tay") else listOf("Tắt", "DPI🔒", "Proxy🔒", "Tay🔒"),
                effBypass.ordinal) { i ->
                if (i >= 1 && !licenseManager.hasBypassProxyRelay()) {
                    dialog.dismiss(); openVipSheet(KinoXFeature.BYPASS_PROXY_RELAY); return@segmentRow
                }
                BypassManager.mode = BypassMode.values()[i]
                manualBox.visibility = if (i == 3) View.VISIBLE else View.GONE
                changeProxy.visibility = if (i == 2) View.VISIBLE else View.GONE
                if (i == 2 && BypassManager.autoHost.isBlank()) huntProxy()
                else { BypassManager.apply(); updateShield(); if (home.visibility != View.VISIBLE) webView.reload() } },
            switchRow(
                if (hasBypassVip) "Tự săn Proxy khi DPI lỗi" else "Tự săn Proxy khi DPI lỗi 🔒",
                hasBypassVip && BypassManager.autoFallback) {
                if (it && !licenseManager.hasBypassProxyRelay()) {
                    dialog.dismiss(); openVipSheet(KinoXFeature.BYPASS_PROXY_RELAY)
                } else {
                    BypassManager.autoFallback = it
                }
            },
            changeProxy, manualBox))
        val deleteRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14)); setOnClickListener { showDeleteData() } }
        deleteRow.addView(label("🗑  Xóa lịch sử & dữ liệu web", 15f, Color.parseColor("#FF453A")),
            LinearLayout.LayoutParams(0, -2, 1f))
        deleteRow.addView(label("›", 18f, Theme.sub(this)))
        col.addView(card("QUYỀN RIÊNG TƯ",
            switchRow("Khóa ứng dụng (Vân tay / Khuôn mặt)", Prefs.appLock) { on ->
                if (on && !AppLockManager.canUse(this)) {
                    toast("Máy chưa có vân tay/khuôn mặt hoặc PIN")
                    Prefs.appLock = false; dialog.dismiss(); showSettings()
                } else {
                    Prefs.appLock = on
                    AppLockManager.unlockedThisSession = true
                    toast(if (on) "Đã bật khóa ứng dụng" else "Đã tắt khóa ứng dụng")
                }
            },
            deleteRow))

        // Thông tin ứng dụng + Liên hệ hỗ trợ (VI/EN/ID/TH) — chỉ UI, không chạm lõi
        val lang = java.util.Locale.getDefault().language.lowercase()
        fun t(vi:String,en:String,id:String,th:String)=when(lang){"vi"->vi;"id","in"->id;"th"->th;else->en}
        val ver = try { val pi=packageManager.getPackageInfo(packageName,0); "${pi.versionName} (${pi.longVersionCode})" } catch(e:Exception){"-"}
        fun linkRow(text:String,url:String):LinearLayout{
            val r=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),dp(12),dp(14),dp(12));setOnClickListener{try{startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))}catch(e:Exception){toast(url)}}}
            r.addView(label(text,14f,Theme.accent(this@MainActivity)),LinearLayout.LayoutParams(0,-2,1f)); r.addView(label("›",18f,Theme.sub(this))); return r }
        val aboutBox=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(14),dp(10),dp(14),dp(6))}
        aboutBox.addView(label("KinoX • "+t("Phiên bản","Version","Versi","เวอร์ชัน")+" $ver",15f,Theme.text(this),true))
        aboutBox.addView(label(t("Trình duyệt video nhẹ, mượt, chặn quảng cáo. Hỗ trợ qua các kênh chính thức bên dưới.","Light, smooth video browser with ad blocking. Support via official channels below.","Browser video ringan dan lancar dengan pemblokir iklan. Dukungan melalui kanal resmi di bawah.","เบราว์เซอร์วิดีโอเบา ลื่น พร้อมบล็อกโฆษณา ติดต่อผ่านช่องทางทางการด้านล่าง"),12f,Theme.sub(this)))
        col.addView(card(t("THÔNG TIN ỨNG DỤNG","ABOUT","TENTANG APLIKASI","เกี่ยวกับแอป"),aboutBox,
            linkRow("Facebook Page: P2M Keymapper","https://www.facebook.com/search/top?q=P2M%20Keymapper"),
            linkRow("Telegram: @p2mkeymapper","https://t.me/p2mkeymapper"),
            linkRow("Threads: @hoangphuct1999","https://www.threads.net/@hoangphuct1999")))
        addSheetFeedback(col)
        scroll.addView(col); dialog.setContentView(scroll)
        dialog.setOnShowListener {
            dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            // A Material sheet owns a separate Window. Match its system bars
            // to the selected app theme, including Android three-button nav.
            dialog.window?.let { sheetWindow ->
                sheetWindow.decorView.post {
                    val dark = Theme.dark(this@MainActivity)
                    sheetWindow.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                    sheetWindow.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
                    if (Build.VERSION.SDK_INT >= 29) sheetWindow.isNavigationBarContrastEnforced = false
                    sheetWindow.navigationBarColor = Theme.bg(this@MainActivity)
                    WindowCompat.getInsetsController(sheetWindow, sheetWindow.decorView)
                        .isAppearanceLightNavigationBars = !dark
                }
            }
        }
        dialog.show()
    }
    private fun showDeleteData() {
        val labels = arrayOf("30 phút qua", "1 ngày qua", "7 ngày qua", "30 ngày qua", "Toàn bộ")
        val spans = longArrayOf(30 * 60_000L, 24 * 3600_000L, 7 * 24 * 3600_000L, 30 * 24 * 3600_000L, Long.MAX_VALUE)
        AlertDialog.Builder(this).setTitle("Xóa lịch sử & dữ liệu web").setItems(labels) { _, i ->
            val since = if (spans[i] == Long.MAX_VALUE) 0L else System.currentTimeMillis() - spans[i]
            WatchHistoryManager.clearSince(since)
            if (spans[i] == Long.MAX_VALUE) { Prefs.lastUrl = ""; Prefs.lastTitle = "" }
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            TabManager.tabs.forEach { it.webView.clearCache(true); it.webView.clearHistory() }
            toast("Đã xóa dữ liệu (${labels[i]})"); buildHome()
        }.setNegativeButton("Hủy", null).show()
    }
    override fun onPause() {
        clearOpticalBands()
        super.onPause(); saveSession()
        scrollStopRunnable?.let { handler.removeCallbacks(it) }
        antiAdblockRunnable?.let { handler.removeCallbacks(it) }
        // Phát nền: KHÔNG webView.onPause() khi đang phát, để tiếng chạy tiếp khi khóa màn hình.
        if (videoDuration > 0 && !isIncognitoActive())
            webView.url?.let { WatchHistoryManager.save(it, webView.title ?: "", videoTime, videoDuration) }
    }
    override fun onStop() {
        super.onStop(); stoppedAt = System.currentTimeMillis()
        scrollStopRunnable?.let { handler.removeCallbacks(it) }
        antiAdblockRunnable?.let { handler.removeCallbacks(it) }
        vipStateCollectorJob?.cancel(); vipStateCollectorJob = null
        networkCallback?.let { cb ->
            runCatching {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            }
            networkCallback = null
        }
        validatedLicenseNetwork = null
        if (Prefs.appLock) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    override fun onStart() {
        super.onStart()
        val awayLong = stoppedAt == 0L || System.currentTimeMillis() - stoppedAt > 60_000
        if (Prefs.appLock && awayLong && ::root.isInitialized) {
            AppLockManager.unlockedThisSession = false
            AppLockManager.lockAndPrompt(this, root)
        }
        if (::licenseManager.isInitialized) {
            licenseManager.refreshOfflineState()
            applyEffectiveVipState()
            // The manager owns the process-wide local expiry ticker.
            vipStateCollectorJob?.cancel()
            vipStateCollectorJob = lifecycleScope.launch {
                var previousMask = -1
                licenseManager.state.collect { state ->
                    updateHomeVipBadge()
                    val mask = if (state.isVip) state.effectiveMask else 0
                    if (previousMask != mask) {
                        previousMask = mask
                        applyEffectiveVipState()
                    }
                }
            }
            // Tự động khôi phục VIP ngay khi có mạng trở lại
            runCatching {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        lifecycleScope.launch {
                            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                                if (validatedLicenseNetwork == network) validatedLicenseNetwork = null
                            } else if (validatedLicenseNetwork != network) {
                                validatedLicenseNetwork = network
                                triggerBackgroundOnlineRecovery(force = true)
                            }
                        }
                    }
                    override fun onLost(network: Network) {
                        lifecycleScope.launch {
                            if (validatedLicenseNetwork == network) validatedLicenseNetwork = null
                        }
                    }
                }
                cm.registerDefaultNetworkCallback(cb)
                networkCallback = cb
            }
            if (!licenseManager.state.value.isVip && licenseManager.hasSavedKey()) {
                triggerBackgroundOnlineRecovery(force = true)
            }
        }
    }
    override fun onDestroy() {
        frameHandoffTimeout?.let { handler.removeCallbacks(it) }; frameHandoffTimeout = null
        frameHandoffToken = null
        opticalPending?.let { handler.removeCallbacks(it) }; opticalPending = null
        handler.removeCallbacksAndMessages(null)
        NetworkWorkState.browserStreaming = false
        NetworkWorkState.theaterStreaming = false
        if (::licenseManager.isInitialized) licenseManager.onTierChanged = null
        scope.cancel(); destroyTheaterWebView()
        PlaybackControl.stop(this)
        TabManager.tabs.forEach { runCatching { it.webView.destroy() } }
        TabManager.tabs.clear()
        super.onDestroy()
    }
}
