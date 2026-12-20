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
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class DownloadItem(
    val id: String = UUID.randomUUID().toString(),
    var title: String,
    var url: String,
    var localPath: String = "",
    var sizeBytes: Long = 0,
    var status: String = "downloading", // downloading | done | error
    var progress: Int = 0,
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
    val items = mutableListOf<DownloadItem>()
    private val jobs = mutableMapOf<String, Job>()
    var onChanged: (() -> Unit)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        if (items.isNotEmpty()) return
        val json = Prefs.sp.getString("downloads_json", null) ?: return
        try {
            val loaded: MutableList<DownloadItem> =
                gson.fromJson(json, object : TypeToken<MutableList<DownloadItem>>() {}.type) ?: mutableListOf()
            loaded.forEach { if (it.status == "downloading") { it.status = "error"; it.progress = 0 } }
            items.addAll(loaded)
        } catch (_: Exception) { }
    }
    private fun dir(): File {
        val ctx = appContext ?: throw IllegalStateException("DownloadManager chưa init")
        return File(ctx.filesDir, "KinoXDownloads").apply { mkdirs() }
    }
    private fun persist() {
        runCatching { Prefs.sp.edit().putString("downloads_json", gson.toJson(items)).apply() }
        Handler(Looper.getMainLooper()).post { onChanged?.invoke() }
    }
    fun enqueue(context: Context, title: String, url: String, headers: Map<String, String>): DownloadItem {
        init(context)
        items.firstOrNull { it.url == url && it.status == "done" }?.let { return it }
        val item = DownloadItem(
            title = title.ifBlank { Uri.parse(url).host ?: "Phim đã tải" },
            url = url,
            headersJson = gson.toJson(headers)
        )
        items.add(0, item); persist()
        jobs[item.id] = scope.launch {
            try {
                if (item.isHls) downloadHls(item, headers) else downloadMp4(item, headers)
                item.status = "done"; item.progress = 100
            } catch (e: CancellationException) {
                item.status = "error"
            } catch (e: Exception) {
                item.status = "error"
            } finally {
                jobs.remove(item.id); persist()
            }
        }
        return item
    }
    private fun downloadMp4(item: DownloadItem, headers: Map<String, String>) {
        val out = File(dir(), item.id + ".mp4")
        val conn = URL(item.url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        headers.forEach { (k, v) -> if (v.isNotBlank()) conn.setRequestProperty(k, v) }
        if (headers.keys.none { it.equals("User-Agent", true) })
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) KinoX/3.4.1")
        conn.connect()
        if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
        val total = conn.contentLengthLong
        var done = 0L; var lastPct = -1
        conn.inputStream.use { input ->
            FileOutputStream(out).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n <= 0) break
                    output.write(buf, 0, n); done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt().coerceIn(0, 99)
                        if (pct != lastPct) { lastPct = pct; item.progress = pct; item.sizeBytes = done; persist() }
                    }
                }
            }
        }
        item.localPath = out.absolutePath; item.sizeBytes = out.length()
    }
    private fun downloadHls(item: DownloadItem, headers: Map<String, String>) {
        val ctx = appContext ?: throw IllegalStateException("no context")
        val factory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000).setReadTimeoutMs(30000)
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
        val downloader = HlsDownloader.Factory(cacheFactory).create(mediaItem)
        var lastPct = -1
        downloader.download { _, bytesDownloaded, percent ->
            item.sizeBytes = bytesDownloaded
            val pct = if (percent.isNaN()) item.progress else percent.toInt().coerceIn(0, 99)
            if (pct != lastPct) { lastPct = pct; item.progress = pct; persist() }
        }
        item.localPath = "hls-cache:" + item.url
        if (item.sizeBytes <= 0) item.sizeBytes = DownloadCache.get(ctx).getCachedBytes(item.url, 0, Long.MAX_VALUE)
    }
    fun delete(context: Context, item: DownloadItem) {
        init(context)
        jobs.remove(item.id)?.cancel()
        scope.launch {
            try {
                if (item.isHls) {
                    val mediaItem = MediaItem.Builder().setUri(Uri.parse(item.url))
                        .setMimeType(MimeTypes.APPLICATION_M3U8).setCustomCacheKey(item.url).build()
                    val cacheFactory = CacheDataSource.Factory().setCache(DownloadCache.get(context))
                    HlsDownloader.Factory(cacheFactory).create(mediaItem).remove()
                } else if (item.localPath.isNotBlank()) File(item.localPath).delete()
            } catch (_: Exception) { }
        }
        items.remove(item); persist()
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
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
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
        head.addView(label("Phim đã tải", 22f, Theme.text(this), true), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(head)
        val scroll = ScrollView(this)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(14), 0, dp(20)) }
        scroll.addView(listBox)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        DownloadManager.onChanged = { runOnUiThread { refresh() } }
        refresh()
    }
    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { handler.removeCallbacks(ticker); super.onPause() }
    override fun onDestroy() { DownloadManager.onChanged = null; super.onDestroy() }

    private fun refresh() {
        if (!::listBox.isInitialized) return
        listBox.removeAllViews()
        if (DownloadManager.items.isEmpty()) {
            listBox.addView(label("Chưa có phim nào được tải.\nMở trình phát, bấm menu … → Tải phim về máy.",
                15f, Theme.sub(this)).apply { gravity = Gravity.CENTER; setPadding(dp(10), dp(60), dp(10), 0) })
            return
        }
        for (item in DownloadManager.items.toList()) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat(); setColor(Theme.card(this@DownloadsActivity))
                    setStroke(1, Theme.border(this@DownloadsActivity))
                }
                setPadding(dp(16), dp(14), dp(10), dp(14))
                isClickable = true
                setOnClickListener { open(item) }
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label(item.title, 16f, Theme.text(this), true).apply { maxLines = 2 })
            val status = when (item.status) {
                "done" -> "${DownloadManager.fmtSize(item.sizeBytes)} • Xem offline"
                "downloading" -> "Đang tải ${item.progress}% • ${DownloadManager.fmtSize(item.sizeBytes)}"
                else -> "Tải lỗi — chạm để thử mở, hoặc xóa tải lại"
            }
            texts.addView(label(status, 13f, Theme.sub(this)))
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "Xóa"; background = null; setTextColor(Color.parseColor("#FF453A"))
                setOnClickListener {
                    DownloadManager.delete(this@DownloadsActivity, item)
                    Toast.makeText(this@DownloadsActivity, "Đã xóa", Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }, LinearLayout.LayoutParams(-2, dp(44)))
            card.addView(row)
            if (item.status == "downloading") {
                card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100; progress = item.progress
                    progressTintList = android.content.res.ColorStateList.valueOf(Theme.accent(this@DownloadsActivity))
                }, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(10); rightMargin = dp(6) })
            }
            listBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }
    }
    private fun open(item: DownloadItem) {
        if (item.status == "downloading") {
            Toast.makeText(this, "Đang tải ${item.progress}%", Toast.LENGTH_SHORT).show(); return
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
