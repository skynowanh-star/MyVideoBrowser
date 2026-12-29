package com.phuc.kinox

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import android.os.SystemClock
import java.util.Locale
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID

data class DownloadItem(
    val id: String = UUID.randomUUID().toString(),
    var title: String,
    var url: String,
    @Volatile var localPath: String = "",
    @Volatile var sizeBytes: Long = 0,
    @Volatile var totalBytes: Long = 0,
    @Volatile var status: String = "downloading", // downloading | stopping | paused | done | error
    @Volatile var progress: Int = 0,
    var createdAt: Long = System.currentTimeMillis(),
    var headersJson: String = ""
) {
    val isHls get() = url.contains(".m3u8", true)
}

@OptIn(UnstableApi::class)
object DownloadCache {
    @Volatile private var cache: Cache? = null
    fun get(context: Context): Cache = cache ?: synchronized(this) {
        cache ?: SimpleCache(
            File(context.filesDir, "KinoXDownloads/hls-cache"),
            NoOpCacheEvictor(),
            StandaloneDatabaseProvider(context.applicationContext)
        ).also { cache = it }
    }
}

@OptIn(UnstableApi::class)
object DownloadManager {
    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var appContext: Context? = null
    private var initialized = false
    val items = CopyOnWriteArrayList<DownloadItem>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val removals = ConcurrentHashMap<String, Job>()
    private val downloadSlot = Semaphore(1)
    private val meters = ConcurrentHashMap<String, DownloadRateMeter>()
    @Volatile private var activeId: String? = null
    @Volatile var transferActive = false
        private set
    @Volatile var onChanged: (() -> Unit)? = null

    @Synchronized fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized) return
        initialized = true
        val json = Prefs.sp.getString("downloads_json", null) ?: return
        try {
            val loaded: MutableList<DownloadItem> =
                gson.fromJson(json, object : TypeToken<MutableList<DownloadItem>>() {}.type) ?: mutableListOf()
            loaded.forEach {
                if (it.status == "downloading" || it.status == "stopping") it.status = "paused"
            }
            items.addAll(loaded)
        } catch (_: Exception) { }
    }
    private fun dir(): File {
        val ctx = appContext ?: throw IllegalStateException("DownloadManager chưa init")
        return File(ctx.filesDir, "KinoXDownloads").apply { mkdirs() }
    }
    @Synchronized private fun persist() {
        runCatching { Prefs.sp.edit().putString("downloads_json", gson.toJson(items)).apply() }
        Handler(Looper.getMainLooper()).post { onChanged?.invoke() }
    }
    @Synchronized fun enqueue(context: Context, title: String, url: String, headers: Map<String, String>): DownloadItem {
        init(context)
        items.firstOrNull { it.url == url && it.status in listOf("done", "downloading", "stopping") }?.let { return it }
        val item = items.firstOrNull { it.url == url && it.status in listOf("error", "paused") } ?: DownloadItem(
            title = title.ifBlank { Uri.parse(url).host ?: "Phim đã tải" },
            url = url
        ).also { items.add(0, it) }
        item.headersJson = gson.toJson(headers)
        startDownload(item, headers)
        return item
    }

    @Synchronized fun retry(context: Context, item: DownloadItem) {
        init(context)
        if (!items.contains(item) || item.status !in listOf("error", "paused") || jobs.containsKey(item.id)) return
        val type = object : TypeToken<Map<String, String>>() {}.type
        val headers = runCatching {
            gson.fromJson<Map<String, String>>(item.headersJson ?: "", type) ?: emptyMap()
        }.getOrDefault(emptyMap())
        startDownload(item, headers)
    }

    private fun startDownload(item: DownloadItem, headers: Map<String, String>) {
        item.status = "downloading"; item.progress = 0; item.sizeBytes = 0; item.totalBytes = 0
        persist()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // A preceding removal of the same HLS cache must finish before reuse.
                removals[item.url]?.join()
                downloadSlot.withPermit {
                    currentCoroutineContext().ensureActive()
                    transferActive = true; activeId = item.id
                    meters[item.id] = DownloadRateMeter(SystemClock.elapsedRealtime())
                    try {
                        if (item.isHls) downloadHls(item, headers) else downloadMp4(item, headers)
                        currentCoroutineContext().ensureActive()
                        item.status = "done"; item.progress = 100
                    } finally {
                        transferActive = false; activeId = null
                        meters.remove(item.id)
                    }
                }
            } catch (_: CancellationException) {
                if (item.status !in listOf("stopping", "cancelled")) item.status = "error"
            } catch (_: Exception) {
                if (item.status !in listOf("stopping", "cancelled")) item.status = "error"
            } finally {
                currentCoroutineContext()[Job]?.let { jobs.remove(item.id, it) }
                if (item.status == "stopping") item.status = "paused"
                persist()
            }
        }
        jobs[item.id] = job
        job.start()
    }

    private suspend fun downloadMp4(item: DownloadItem, headers: Map<String, String>) {
        val ctx = appContext ?: throw IllegalStateException("no context")
        val out = File(dir(), item.id + ".mp4")
        val job = currentCoroutineContext()[Job] ?: throw IllegalStateException("no download job")
        val initialProfile = NetworkWorkState.snapshot(ctx)
        var lastAt = 0L
        var lastPct = -1
        try { HttpRangeDownload.download(item.url, headers, out,
            downloadWorkers(initialProfile, NetworkWorkState.streaming()),
            object : HttpRangeDownload.Control {
                override fun active(): Boolean = job.isActive
                override fun allowParallel(): Boolean =
                    !NetworkWorkState.streaming() && NetworkWorkState.snapshot(ctx).strong
            },
            object : HttpRangeDownload.Progress {
                override fun transferred(payloadBytes: Long) {
                    meters[item.id]?.record(payloadBytes, SystemClock.elapsedRealtime())
                }
                override fun update(done: Long, total: Long) {
                    item.sizeBytes = done
                    item.totalBytes = if (total > 0) total else 0
                    val now = SystemClock.elapsedRealtime()
                    val pct = if (total > 0) (done.toDouble() * 100.0 / total).toInt().coerceIn(0, 99) else 0
                    item.progress = pct
                    // No preferences or UI rebuild on each packet/segment read.
                    if ((pct != lastPct && now - lastAt >= 750L) || now - lastAt >= 3000L) {
                        lastAt = now; lastPct = pct; persist()
                    }
                }
            })
        } finally {
            // Sequential bodies are deliberately discarded on cancellation.
            // Do not display their former byte count as a saved/resumable file.
            if (!out.isFile && !(File(out.path + ".part").isFile && File(out.path + ".range").isFile)) {
                item.sizeBytes = 0; item.progress = 0
            }
        }
        currentCoroutineContext().ensureActive()
        item.localPath = out.absolutePath; item.sizeBytes = out.length()
    }

    private suspend fun downloadHls(item: DownloadItem, headers: Map<String, String>) {
        val ctx = appContext ?: throw IllegalStateException("no context")
        val factory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000).setReadTimeoutMs(30000)
            .setTransferListener(object : TransferListener {
                override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
                override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
                override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
                override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                    if (isNetwork) meters[item.id]?.record(bytesTransferred.toLong(), SystemClock.elapsedRealtime())
                }
            })
            .apply {
                headers["User-Agent"]?.let { setUserAgent(it) }
                setDefaultRequestProperties(headers)
            }
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(item.url))
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .setCustomCacheKey(item.url)
            .build()
        val cacheFactory = CacheDataSource.Factory()
            .setCache(DownloadCache.get(ctx))
            .setUpstreamDataSourceFactory(factory)
        // Keep the existing Media3 single executor: do not multiply requests
        // for master variants whose selected stream keys are not known.
        val downloader = HlsDownloader(mediaItem, cacheFactory)
        var lastAt = 0L; var lastPct = -1
        try {
            runInterruptible(Dispatchers.IO) {
                downloader.download { contentLength, bytesDownloaded, percent ->
                    item.sizeBytes = bytesDownloaded
                    item.totalBytes = if (contentLength > 0) contentLength else 0
                    val now = android.os.SystemClock.elapsedRealtime()
                    val pct = if (percent.isNaN()) item.progress else percent.toInt().coerceIn(0, 99)
                    item.progress = pct
                    if ((pct != lastPct && now - lastAt >= 750L) || now - lastAt >= 3000L) {
                        lastAt = now; lastPct = pct; persist()
                    }
                }
            }
        } finally { downloader.cancel() }
        currentCoroutineContext().ensureActive()
        item.localPath = "hls-cache:" + item.url
        if (item.sizeBytes <= 0) item.sizeBytes = DownloadCache.get(ctx).getCachedBytes(item.url, 0, Long.MAX_VALUE)
    }

    /** Stop the current transfer. Resume revalidates Range/ETag or retries safely from zero. */
    @Synchronized fun stop(item: DownloadItem) {
        if (item.status != "downloading") return
        val job = jobs[item.id] ?: return
        item.status = "stopping"; persist()
        job.cancel()
        scope.launch {
            job.join()
            synchronized(DownloadManager) {
                jobs.remove(item.id, job)
                // Also handles a queued job cancelled before its coroutine started.
                if (item.status == "stopping") { item.status = "paused"; persist() }
            }
        }
    }

    fun isTransferring(item: DownloadItem): Boolean = activeId == item.id && item.status == "downloading"

    fun rate(item: DownloadItem): Double? {
        if (!isTransferring(item)) return null
        val meter = meters[item.id] ?: return null
        val value = meter.sample(SystemClock.elapsedRealtime())
        return value.takeIf { meter.hasSample }
    }

    fun canRetry(item: DownloadItem): Boolean =
        item.status in listOf("paused", "error") && !jobs.containsKey(item.id)

    fun fmtRate(bytesPerSec: Double): String =
        String.format(Locale.US, "%.2f MB/s", bytesPerSec.coerceAtLeast(0.0) / 1048576.0)

    @Synchronized fun delete(context: Context, item: DownloadItem) {
        init(context)
        val app = context.applicationContext
        item.status = "cancelled"
        val running = jobs.remove(item.id)
        running?.cancel()
        val previous = removals[item.url]
        val cleanup = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                running?.join()
                downloadSlot.withPermit {
                    if (item.isHls) {
                        val mediaItem = MediaItem.Builder().setUri(Uri.parse(item.url))
                            .setMimeType(MimeTypes.APPLICATION_M3U8).setCustomCacheKey(item.url).build()
                        val cacheFactory = CacheDataSource.Factory().setCache(DownloadCache.get(app))
                        HlsDownloader(mediaItem, cacheFactory).remove()
                    } else {
                        val file = File(dir(), item.id + ".mp4")
                        HttpRangeDownload.removePartial(file)
                        file.delete()
                        if (item.localPath.isNotBlank() && item.localPath != file.absolutePath) File(item.localPath).delete()
                    }
                }
            } catch (_: Exception) { }
            finally { currentCoroutineContext()[Job]?.let { removals.remove(item.url, it) } }
        }
        removals[item.url] = cleanup
        items.remove(item); persist()
        cleanup.start()
    }

    fun fmtSize(bytes: Long): String = when {
        bytes <= 0 -> "—"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "%.2f GB".format(bytes / 1073741824.0)
    }
}

class DownloadsActivity : AppCompatActivity() {
    private lateinit var listBox: LinearLayout
    private data class CardViews(val title: TextView, val status: TextView, val details: TextView,
                                 val progress: ProgressBar, val action: Button)
    private val cards = linkedMapOf<String, CardViews>()
    private var displayedIds: List<String>? = null
    private var resumed = false
    private val handler = Handler(Looper.getMainLooper())
    private val refreshSoon = Runnable { if (resumed) refresh() }
    private val ticker = object : Runnable {
        override fun run() { if (resumed) { refresh(); handler.postDelayed(this, 1000) } }
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); Prefs.init(this); DownloadManager.init(this)
        if (Prefs.appLock) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(18))
            setBackgroundColor(Theme.bg(this@DownloadsActivity))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Button(this).apply {
            text = "‹"; textSize = 26f; background = null; setTextColor(Theme.text(this@DownloadsActivity))
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        head.addView(label("Trung tâm tải xuống", 22f, Theme.text(this), true), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(head)
        val scroll = ScrollView(this)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(14), 0, dp(20)) }
        scroll.addView(listBox)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refresh()
    }
    override fun onResume() {
        super.onResume(); resumed = true
        DownloadManager.onChanged = {
            if (resumed) { handler.removeCallbacks(refreshSoon); handler.postDelayed(refreshSoon, 250L) }
        }
        handler.removeCallbacks(ticker); handler.post(ticker)
    }
    override fun onPause() {
        resumed = false; DownloadManager.onChanged = null
        handler.removeCallbacks(ticker); handler.removeCallbacks(refreshSoon)
        super.onPause()
    }
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun refresh() {
        if (!::listBox.isInitialized) return
        val items = DownloadManager.items.toList()
        val ids = items.map { it.id }
        // Rebuild only when the actual list changes. Update labels/progress in place.
        if (displayedIds != ids) {
            displayedIds = ids; cards.clear(); listBox.removeAllViews()
            if (items.isEmpty()) {
                listBox.addView(label("Chưa có phim nào được tải.\nMở trình phát, bấm menu … → Tải phim về máy.",
                    15f, Theme.sub(this)).apply { gravity = Gravity.CENTER; setPadding(dp(10), dp(60), dp(10), 0) })
            } else items.forEach { addCard(it) }
        }
        items.forEach { item -> cards[item.id]?.let { updateCard(item, it) } }
    }

    private fun addCard(item: DownloadItem) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat(); setColor(Theme.card(this@DownloadsActivity))
                setStroke(1, Theme.border(this@DownloadsActivity))
            }
            setPadding(dp(14), dp(12), dp(14), dp(8))
            isClickable = true
            setOnClickListener { open(item) }
        }
        val title = label(item.title, 16f, Theme.text(this), true).apply { maxLines = 2 }
        val status = label("", 13f, Theme.sub(this)).apply { setPadding(0, dp(6), 0, 0) }
        val details = label("", 13f, Theme.text(this)).apply { setPadding(0, dp(4), 0, 0) }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Theme.accent(this@DownloadsActivity))
        }
        card.addView(title); card.addView(status); card.addView(details)
        card.addView(progress, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(8) })
        val actions = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val action = Button(this).apply {
            background = null; setTextColor(Theme.accent(this@DownloadsActivity)); textSize = 14f
            minimumHeight = dp(48)
            setOnClickListener {
                if (item.status == "downloading") DownloadManager.stop(item)
                else if (DownloadManager.canRetry(item)) DownloadManager.retry(this@DownloadsActivity, item)
                refresh()
            }
        }
        actions.addView(action, LinearLayout.LayoutParams(-2, dp(48)))
        actions.addView(Button(this).apply {
            text = "Xóa"; background = null; setTextColor(Color.parseColor("#FF453A"))
            minimumHeight = dp(48)
            setOnClickListener {
                DownloadManager.delete(this@DownloadsActivity, item)
                Toast.makeText(this@DownloadsActivity, "Đã xóa", Toast.LENGTH_SHORT).show()
                refresh()
            }
        }, LinearLayout.LayoutParams(-2, dp(48)))
        card.addView(actions, LinearLayout.LayoutParams(-1, -2))
        listBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        cards[item.id] = CardViews(title, status, details, progress, action)
    }

    private fun etaLabel(seconds: Long): String = when {
        seconds >= 3600L -> "${seconds / 3600}h ${(seconds % 3600) / 60}p"
        seconds >= 60L -> "${seconds / 60}p ${seconds % 60}s"
        else -> "${seconds}s"
    }

    private fun updateCard(item: DownloadItem, views: CardViews) {
        val size = if (item.sizeBytes <= 0) "0 MB" else DownloadManager.fmtSize(item.sizeBytes)
        val total = item.totalBytes.takeIf { it > 0 }
        val active = DownloadManager.isTransferring(item)
        val rate = if (active) DownloadManager.rate(item) else null
        val eta = if (active && total != null && rate != null) downloadEtaSeconds(item.sizeBytes, total, rate) else null
        views.title.text = item.title
        views.status.text = when (item.status) {
            "done" -> "Đã tải xong • Xem offline"
            "downloading" -> if (!active) "Đang chờ tải" else if (total == null) "Đang tải • Chưa rõ tổng kích thước" else "Đang tải ${item.progress}%"
            "stopping" -> "Đang dừng…"
            "paused" -> "Đã dừng • Tiếp tục nếu nguồn hỗ trợ"
            else -> "Tải lỗi • Có thể thử lại"
        }
        val amount = if (total != null) "$size / ${DownloadManager.fmtSize(total)}" else size
        views.details.text = buildString {
            append(if (item.status == "done") size else "Đã ghi $amount")
            if (active) {
                append(" • "); append(if (rate != null) DownloadManager.fmtRate(rate) else "Đang đo tốc độ…")
                if (eta != null) { append(" • Còn ~"); append(etaLabel(eta)) }
            } else if (item.status == "paused" || item.status == "error") {
                append("\nNếu nguồn không hỗ trợ, sẽ tải lại từ đầu.")
            }
        }
        val showProgress = item.status in listOf("downloading", "stopping", "paused", "error")
        views.progress.visibility = if (showProgress) View.VISIBLE else View.GONE
        val indeterminate = active && total == null
        if (views.progress.isIndeterminate != indeterminate) views.progress.isIndeterminate = indeterminate
        if (!indeterminate && views.progress.progress != item.progress) views.progress.progress = item.progress
        views.action.visibility = if (item.status in listOf("downloading", "stopping", "paused", "error")) View.VISIBLE else View.GONE
        views.action.text = when (item.status) {
            "downloading" -> "Dừng"
            "stopping" -> "Đang dừng"
            "paused" -> "Tiếp tục"
            "error" -> "Thử lại"
            else -> ""
        }
        views.action.isEnabled = item.status == "downloading" || DownloadManager.canRetry(item)
    }
    private fun open(item: DownloadItem) {
        if (item.status == "downloading" || item.status == "stopping") {
            Toast.makeText(this, if (item.status == "stopping") "Đang dừng tải" else "Đang tải", Toast.LENGTH_SHORT).show()
            return
        }
        if (item.status != "done") {
            if (DownloadManager.canRetry(item)) {
                DownloadManager.retry(this, item)
                Toast.makeText(this, "Đang thử tải lại…", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val stream = if (item.isHls) item.url else item.localPath
        if (!item.isHls && (stream.isBlank() || !File(stream).exists())) {
            Toast.makeText(this, "File đã mất, hãy xóa và tải lại", Toast.LENGTH_LONG).show(); return
        }
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra("stream", stream)
            putExtra("pageUrl", item.url)
            putExtra("title", item.title)
            putExtra("startAt", 0.0)
            putExtra("offline", true)
            putExtra("EXTRA_HEADERS_JSON", item.headersJson)
        })
    }
}
