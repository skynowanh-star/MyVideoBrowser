package com.phuc.kinox

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.webkit.WebResourceResponse
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.*
import java.net.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.random.Random

object Prefs {
    lateinit var sp: SharedPreferences
    fun init(c: Context) { if (!::sp.isInitialized) sp = c.getSharedPreferences("kinox", Context.MODE_PRIVATE) }
    var adBlock: Boolean get() = sp.getBoolean("pref_adblock_enabled", true); set(v) = sp.edit().putBoolean("pref_adblock_enabled", v).apply()
    var addressBottom: Boolean get() = sp.getString("pref_address_bar_pos", "top") == "bottom"; set(v) = sp.edit().putString("pref_address_bar_pos", if (v) "bottom" else "top").apply()
    var theme: String get() = sp.getString("pref_app_theme", "dark") ?: "dark"; set(v) = sp.edit().putString("pref_app_theme", v).apply()
    var introSkip: Int get() = sp.getInt("pref_intro_skip_seconds", 90); set(v) = sp.edit().putInt("pref_intro_skip_seconds", v).apply()
    var seekInterval: Int get() = seekSeconds; set(v) { seekSeconds = v }
    var seekSeconds: Int
        get() = sp.getInt("pref_seek_seconds", sp.getInt("pref_seek_interval", 10)).takeIf { it > 0 } ?: 10
        set(v) = sp.edit().putInt("pref_seek_seconds", v).apply()
    var longPressSpeed: Float get() = holdSpeed; set(v) { holdSpeed = v }
    var holdSpeed: Float
        get() = sp.getFloat("pref_hold_speed", sp.getFloat("pref_long_press_speed", 2f)).takeIf { it > 0 } ?: 2f
        set(v) = sp.edit().putFloat("pref_hold_speed", v).apply()
    var swipeGestures: Boolean get() = sp.getBoolean("pref_swipe_gestures", true); set(v) = sp.edit().putBoolean("pref_swipe_gestures", v).apply()
    var lastUrl: String get() = sp.getString("last_visited_url", "") ?: ""; set(v) = sp.edit().putString("last_visited_url", v).apply()
    var lastTitle: String get() = sp.getString("last_visited_title", "") ?: ""; set(v) = sp.edit().putString("last_visited_title", v).apply()
    var forceDarkWeb: Boolean get() = sp.getBoolean("pref_force_dark_web", false); set(v) = sp.edit().putBoolean("pref_force_dark_web", v).apply()
    var desktopSite: Boolean get() = sp.getBoolean("pref_desktop_site", false); set(v) = sp.edit().putBoolean("pref_desktop_site", v).apply()
    var appLock: Boolean get() = sp.getBoolean("pref_app_lock_biometric", false); set(v) = sp.edit().putBoolean("pref_app_lock_biometric", v).apply()
    var adBlockLevel: AdBlockLevel
        get() = try { AdBlockLevel.valueOf(sp.getString("pref_adblock_level", null) ?: if (adBlock) "MEDIUM" else "OFF") } catch (e: Exception) { AdBlockLevel.MEDIUM }
        set(v) { sp.edit().putString("pref_adblock_level", v.name).apply(); adBlock = v != AdBlockLevel.OFF }
    var adBlockLastLevel: AdBlockLevel
        get() = try { AdBlockLevel.valueOf(sp.getString("pref_adblock_last_level", "MEDIUM") ?: "MEDIUM") } catch (e: Exception) { AdBlockLevel.MEDIUM }
        set(v) = sp.edit().putString("pref_adblock_last_level", v.name).apply()
    var adBlockHostLevels: Set<String>
        get() = sp.getStringSet("pref_adblock_host_levels", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("pref_adblock_host_levels", v).apply()
    var adBlockWhitelist: Set<String>
        get() = sp.getStringSet("pref_adblock_whitelist_domains", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("pref_adblock_whitelist_domains", v).apply()
    /** Độ xuyên thấu kính 10–100 (%), mặc định 68 ≈ mức kính v1.1.3. */
    var glassTransparency: Int
        get() = sp.getInt("pref_glass_transparency", 68).coerceIn(10, 100)
        set(v) = sp.edit().putInt("pref_glass_transparency", v.coerceIn(10, 100)).apply()
    /** URL danh sách chặn từ xa; trống = chỉ dùng danh sách tích hợp. */
    var remoteBlocklistUrl: String
        get() = sp.getString("pref_remote_blocklist_url", "") ?: ""
        set(v) = sp.edit().putString("pref_remote_blocklist_url", v.trim()).apply()
    var remoteBlocklistEtag: String
        get() = sp.getString("pref_remote_blocklist_etag", "") ?: ""
        set(v) = sp.edit().putString("pref_remote_blocklist_etag", v).apply()
    var remoteBlocklistCache: String
        get() = sp.getString("pref_remote_blocklist_cache", "") ?: ""
        set(v) = sp.edit().putString("pref_remote_blocklist_cache", v).apply()
    /** Hồ sơ Vượt chặn theo host: "host=MODE". */
    var proxyHostProfiles: Set<String>
        get() = sp.getStringSet("pref_proxy_host_profiles", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("pref_proxy_host_profiles", v).apply()
    /** Bộ đếm sessionId Sniffer bền qua khởi động lại: id phiên mới luôn lớn hơn phiên cũ. */
    var sessionCounter: Long
        get() = sp.getLong("pref_sniffer_session_counter", 0L)
        set(v) = sp.edit().putLong("pref_sniffer_session_counter", v).apply()
    var savedTabsJson: String
        get() = sp.getString("pref_saved_tabs_json", "") ?: ""
        set(v) = sp.edit().putString("pref_saved_tabs_json", v).apply()
}

object Theme {
    fun dark(c: Context): Boolean = when (Prefs.theme) {
        "light" -> false; "dark" -> true
        else -> (c.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
    fun bg(c: Context) = if (dark(c)) Color.parseColor("#090C12") else Color.parseColor("#F2F4F8")
    fun bgTop(c: Context) = if (dark(c)) Color.parseColor("#14161C") else Color.parseColor("#F8FAFC")
    fun bgBottom(c: Context) = if (dark(c)) Color.parseColor("#090C12") else Color.parseColor("#EEF2F7")
    fun text(c: Context) = if (dark(c)) Color.WHITE else Color.parseColor("#0F172A")
    fun sub(c: Context) = if (dark(c)) Color.argb(140, 255, 255, 255) else Color.parseColor("#64748B")
    fun card(c: Context) = if (dark(c)) Color.argb(15, 255, 255, 255) else Color.argb(235, 255, 255, 255)
    fun pill(c: Context) = if (dark(c)) Color.argb(23, 255, 255, 255) else Color.argb(15, 0, 0, 0)
    fun border(c: Context) = if (dark(c)) Color.argb(26, 255, 255, 255) else Color.argb(18, 0, 0, 0)
    fun accent(c: Context) = if (dark(c)) Color.parseColor("#38BDF8") else Color.parseColor("#0284C7")
}

fun normalizeUrl(raw: String): String {
    return try {
        val u = Uri.parse(raw); val host = when (u.host?.lowercase()) {
            "www.youtube.com", "youtube.com" -> "m.youtube.com"
            "www.facebook.com", "web.facebook.com", "facebook.com" -> "m.facebook.com"
            else -> u.host
        }
        u.buildUpon().authority(host).fragment(null).build().toString()
    } catch (e: Exception) { raw }
}
fun mainDomain(host: String?): String {
    if (host.isNullOrBlank()) return ""
    val p = host.lowercase().removePrefix("www.").removePrefix("m.").split(".")
    return if (p.size >= 2) p.takeLast(2).joinToString(".") else host.lowercase()
}
fun fmtTime(sec: Double): String {
    if (!sec.isFinite() || sec < 0) return "00:00"
    val s = sec.toInt(); return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

enum class AdBlockLevel(val label: String) { OFF("Tắt"), LIGHT("Nhẹ"), MEDIUM("Vừa"), STRICT("Mạnh") }
object AdBlockManager {
    fun init() {
        domains.size
        runCatching { remoteDomains = RemoteBlocklist.cachedDomains() }
    }
    /** Domain từ danh sách chặn từ xa (cache cục bộ), áp cho mọi nấc khác OFF. */
    @Volatile var remoteDomains: Set<String> = emptySet()
    private val domains = listOf("doubleclick.net","googlesyndication.com","googleadservices.com","adservice.google","popads.net","popcash.net","exoclick.com","juicyads.com","propellerads.com","mgid.com","taboola.com","outbrain.com","adsterra.com","clickadu.com","hilltopads.net","tsyndicate.com","acscdn.com","onclkds.com","monetag.com","trafficjunky.com")
    private val patterns = listOf("popads","popcash","adsterra","propellerads","exoclick","clickadu","hilltopads","juicyads","mgid","tsyndicate","acscdn","onclkds","monetag","trafficjunky","doubleclick","googlesyndication","adserver","vast","banner")
    private val cleanDomains = listOf("youtube.com","google.com","facebook.com","x.com","github.com")
    fun isCleanDomain(url: String?): Boolean {
        val host = try { Uri.parse(url ?: "").host?.lowercase() ?: "" } catch (e: Exception) { "" }
        return isCleanHost(host)
    }
    private fun isCleanHost(host: String) =
        WebCompatibility.lightPage(host) || cleanDomains.any { host == it || host.endsWith(".$it") }
    fun hostOf(url: String?): String = try { Uri.parse(url ?: "").host?.lowercase() ?: "" } catch (e: Exception) { "" }
    fun levelFor(url: String?): AdBlockLevel {
        val raw = rawLevelFor(url)
        if (raw.ordinal <= AdBlockLevel.LIGHT.ordinal) return raw
        val canFull = com.phuc.kinox.license.LicenseManager.tryGetInstance()?.hasFullAdBlockFast() == true
        return com.phuc.kinox.license.KinoXVipGate.effectiveAdBlockLevel(raw, canFull)
    }
    fun rawLevelFor(url: String?): AdBlockLevel = rawLevelForHost(hostOf(url))
    private fun rawLevelForHost(host: String): AdBlockLevel {
        if (host.isNotBlank()) {
            for (e in Prefs.adBlockHostLevels) {
                val h = e.substringBefore("="); val lv = e.substringAfter("=", "")
                if (host == h || host.endsWith(".$h"))
                    return try { AdBlockLevel.valueOf(lv) } catch (ex: Exception) { Prefs.adBlockLevel }
            }
            if (Prefs.adBlockWhitelist.any { host == it || host.endsWith(".$it") }) return AdBlockLevel.OFF
        }
        return Prefs.adBlockLevel
    }
    fun setLevelForHost(url: String?, level: AdBlockLevel?) {
        val host = hostOf(url); if (host.isBlank()) return
        val next = Prefs.adBlockHostLevels.filterNot { it.substringBefore("=") == host }.toMutableSet()
        if (level != null) next.add("$host=${level.name}")
        Prefs.adBlockHostLevels = next
        val wl = Prefs.adBlockWhitelist.toMutableSet()
        if (level == AdBlockLevel.OFF) wl.add(host) else wl.remove(host)
        Prefs.adBlockWhitelist = wl
        if (level != null && level != AdBlockLevel.OFF) Prefs.adBlockLastLevel = level
    }
    fun isWhitelisted(url: String?): Boolean = levelFor(url) == AdBlockLevel.OFF
    fun setWhitelisted(url: String?, off: Boolean) =
        setLevelForHost(url, if (off) AdBlockLevel.OFF else Prefs.adBlockLastLevel)
    private val lightDomains = listOf("doubleclick.net","googlesyndication.com","googleadservices.com","adservice.google","google-analytics.com","googletagmanager.com","connect.facebook.net")
    private val strictPatterns = listOf("catfish","sticky-ad","balloon","quangcao","ad-banner","banner-ad","popup-ad")
    private val mediaMarkers = arrayOf(".m3u8", ".mp4", ".ts", ".m4s")
    private val domainSet = domains.toHashSet()
    private val lightDomainSet = lightDomains.toHashSet()
    private fun isStreamUrl(lower: String): Boolean = mediaMarkers.any { lower.contains(it) }
    private fun hostMatches(host: String, rules: Set<String>): Boolean {
        var h = host
        while (h.isNotEmpty()) {
            if (h in rules) return true
            val dot = h.indexOf('.')
            if (dot < 0) return false
            h = h.substring(dot + 1)
        }
        return false
    }
    fun isAdUrl(url: String?, pageUrl: String? = null): Boolean = shouldBlock(url, pageUrl)
    fun shouldBlock(url: String?, pageUrl: String? = null): Boolean {
        if (url.isNullOrBlank()) return false
        val host = hostOf(url)
        val pageHost = if (pageUrl != null) hostOf(pageUrl) else host
        if (pageUrl != null && WebCompatibility.firstParty(pageHost, host)) return false
        val raw = rawLevelForHost(pageHost)
        if (raw == AdBlockLevel.OFF) return false
        val lower = url.lowercase()
        if (isStreamUrl(lower)) return false
        val canFull = (raw.ordinal > AdBlockLevel.LIGHT.ordinal || remoteDomains.isNotEmpty()) &&
            com.phuc.kinox.license.LicenseManager.tryGetInstance()?.hasFullAdBlockFast() == true
        val level = com.phuc.kinox.license.KinoXVipGate.effectiveAdBlockLevel(raw, canFull)
        val doms = if (level == AdBlockLevel.LIGHT) lightDomainSet else domainSet
        if (hostMatches(host, doms)) return true
        val canRemote = com.phuc.kinox.license.KinoXVipGate.allowRemoteBlocklist(canFull)
        val remote = remoteDomains
        if (canRemote && remote.isNotEmpty() && hostMatches(host, remote)) return true
        if (isCleanHost(host)) return false
        if (level == AdBlockLevel.LIGHT) return false
        if (patterns.any { lower.contains(it) }) return true
        return level == AdBlockLevel.STRICT && strictPatterns.any { lower.contains(it) }
    }
    fun cssJs(level: AdBlockLevel): String = when (level) {
        AdBlockLevel.OFF -> ""
        AdBlockLevel.LIGHT -> CSS_JS
        AdBlockLevel.MEDIUM -> CSS_JS.replace("display:none!important}",
            "display:none!important}.ad-banner,.banner-ad,.popup-ad,.popunder{display:none!important}")
        AdBlockLevel.STRICT -> CSS_JS.replace("display:none!important}",
            "display:none!important}.ad-banner,.banner-ad,.popup-ad,.popunder,.catfish,.sticky-ad,.balloon-ad,[class*=quangcao]{display:none!important}")
    }
    fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    const val CSS_JS = """(function(){var s=document.getElementById('kinox-adblock-css');if(!s){s=document.createElement('style');s.id='kinox-adblock-css';s.textContent='.adsbygoogle,[id^=div-gpt-ad],.ad-banner,.popup-ad,#ad-overlay{display:none!important}';(document.head||document.documentElement).appendChild(s);}})();"""
}

/**
 * Danh sách chặn cập nhật từ xa: chỉ fetch khi người dùng tự nhập URL HTTPS
 * trong Cài đặt (mặc định trống = danh sách tích hợp, không bịa nguồn).
 * If-None-Match/ETag + cache cục bộ tối đa 5000 domain; offline/304/lỗi giữ cache cũ.
 */
object RemoteBlocklist {
    private const val MAX_DOMAINS = 5000
    private val domainRegex = Regex("""^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$""")
    fun cachedDomains(): Set<String> =
        Prefs.remoteBlocklistCache.split('\n').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    fun parse(text: String): Set<String> {
        val out = LinkedHashSet<String>()
        for (raw in text.lineSequence()) {
            if (out.size >= MAX_DOMAINS) break
            var line = raw.trim().lowercase()
            if (line.isBlank() || line.startsWith("#") || line.startsWith("!") ||
                line.startsWith("[") || line.contains("##") || line.contains("#@#")) continue
            // hosts format: 0.0.0.0 domain / 127.0.0.1 domain
            val parts = line.split(Regex("""\s+"""))
            if (parts.size >= 2 && parts[0].matches(Regex("""\d+\.\d+\.\d+\.\d+"""))) line = parts[1]
            // adblock format: ||domain^$options
            if (line.startsWith("||")) line = line.removePrefix("||")
            line = line.substringBefore("^").substringBefore("$").substringBefore("/")
                .substringBefore(":").removePrefix("*.").trim().trim('.')
            if (line in setOf("localhost", "broadcasthost", "local")) continue
            if (domainRegex.matches(line)) out.add(line)
        }
        return out
    }
    /** Trả về số domain sau cập nhật, hoặc null khi lỗi/304 (giữ cache cũ). Chạy trên IO thread. */
    fun refresh(): Int? {
        val url = Prefs.remoteBlocklistUrl
        if (!url.startsWith("https://")) return null
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000; conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "KinoX-Android")
            val etag = Prefs.remoteBlocklistEtag
            if (etag.isNotBlank()) conn.setRequestProperty("If-None-Match", etag)
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> null
                HttpURLConnection.HTTP_OK -> {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val domains = parse(text)
                    if (domains.isEmpty()) return null
                    Prefs.remoteBlocklistCache = domains.joinToString("\n")
                    conn.getHeaderField("ETag")?.let { Prefs.remoteBlocklistEtag = it }
                    AdBlockManager.remoteDomains = domains
                    domains.size
                }
                else -> null
            }
        } catch (e: Exception) { null }
    }
}

/** Hồ sơ Vượt chặn theo từng host: lưu mode, điều hướng tới host tự áp qua BypassManager. */
object ProxyProfiles {
    fun profileFor(url: String?): BypassMode? {
        val host = AdBlockManager.hostOf(url); if (host.isBlank()) return null
        for (e in Prefs.proxyHostProfiles) {
            val h = e.substringBefore("="); val m = e.substringAfter("=", "")
            if (host == h || host.endsWith(".$h"))
                return try { BypassMode.valueOf(m) } catch (ex: Exception) { null }
        }
        return null
    }
    fun save(url: String?, mode: BypassMode) {
        val host = AdBlockManager.hostOf(url); if (host.isBlank()) return
        Prefs.proxyHostProfiles =
            Prefs.proxyHostProfiles.filterNot { it.substringBefore("=") == host }.toMutableSet()
                .apply { add("$host=${mode.name}") }
    }
    fun clear(url: String?) {
        val host = AdBlockManager.hostOf(url); if (host.isBlank()) return
        Prefs.proxyHostProfiles =
            Prefs.proxyHostProfiles.filterNot { it.substringBefore("=") == host }.toSet()
    }
}

data class SavedTab(val url: String, val title: String, val scrollY: Int, val homeVisible: Boolean)

/** Khôi phục phiên: lưu tab thường (không ẩn danh) + vị trí cuộn + tab đang mở. */
object SessionStore {
    private val gson = Gson()
    data class Payload(val tabs: List<SavedTab>, val activeIndex: Int)
    fun save(tabs: List<SavedTab>, activeIndex: Int) {
        runCatching { Prefs.savedTabsJson = gson.toJson(Payload(tabs, activeIndex)) }
    }
    fun load(): Pair<List<SavedTab>, Int> {
        val json = Prefs.savedTabsJson
        if (json.isBlank()) return emptyList<SavedTab>() to 0
        return try {
            val p = gson.fromJson(json, Payload::class.java)
            (p?.tabs ?: emptyList()) to (p?.activeIndex ?: 0)
        } catch (e: Exception) { emptyList<SavedTab>() to 0 }
    }
}

data class WatchHistoryItem(val url: String, var title: String, var currentTime: Double, var duration: Double, var updatedAt: Long)
object WatchHistoryManager {
    private val gson = Gson(); private var items: MutableList<WatchHistoryItem> = mutableListOf()
    fun load() {
        val json = Prefs.sp.getString("watch_history_json", null) ?: return
        try { items = gson.fromJson(json, object : TypeToken<MutableList<WatchHistoryItem>>() {}.type) ?: mutableListOf() } catch (e: Exception) { items = mutableListOf() }
        val merged = linkedMapOf<String, WatchHistoryItem>()
        for (it in items) { val k = normalizeUrl(it.url); if (!merged.containsKey(k)) merged[k] = it.copy(url = k) }
        items = merged.values.toMutableList()
    }
    private fun persist() = Prefs.sp.edit().putString("watch_history_json", gson.toJson(items)).apply()
    fun save(url: String, title: String, currentTime: Double, duration: Double) {
        if (duration <= 30 || currentTime < 5 || url.isBlank()) return
        val key = normalizeUrl(url); val saved = if (currentTime / duration >= 0.95) 0.0 else currentTime
        items.removeAll { it.url == key }
        items.add(0, WatchHistoryItem(key, title.ifBlank { Uri.parse(key).host ?: key }, saved, duration, System.currentTimeMillis()))
        if (items.size > 100) items = items.take(100).toMutableList(); persist()
    }
    fun item(url: String) = items.firstOrNull { it.url == normalizeUrl(url) }
    fun all(): List<WatchHistoryItem> = items.toList()
    fun delete(url: String) { items.removeAll { it.url == normalizeUrl(url) }; persist() }
    fun clearSince(dateMs: Long) { items.removeAll { it.updatedAt >= dateMs }; persist() }
    fun clearAll() { items.clear(); persist() }
}

data class SpeedDialItem(val id: String = UUID.randomUUID().toString(), var title: String, var url: String)
object SpeedDialManager {
    private val gson = Gson(); private var items: MutableList<SpeedDialItem> = mutableListOf()
    fun load() {
        val json = Prefs.sp.getString("speed_dial_json", null)
        items = if (json == null) mutableListOf(
            SpeedDialItem(title = "YouTube", url = "https://m.youtube.com"),
            SpeedDialItem(title = "Google", url = "https://www.google.com"),
            SpeedDialItem(title = "Facebook", url = "https://m.facebook.com"))
        else try { gson.fromJson(json, object : TypeToken<MutableList<SpeedDialItem>>() {}.type) ?: mutableListOf() } catch (e: Exception) { mutableListOf() }
        persist()
    }
    private fun persist() = Prefs.sp.edit().putString("speed_dial_json", gson.toJson(items)).apply()
    fun all(): List<SpeedDialItem> = items.toList()
    fun add(title: String, url: String) { items.add(SpeedDialItem(title = title, url = normalizeUrl(url))); persist() }
    fun update(item: SpeedDialItem) { val i = items.indexOfFirst { it.id == item.id }; if (i >= 0) items[i] = item; persist() }
    fun delete(id: String) { items.removeAll { it.id == id }; persist() }
    fun contains(url: String) = items.any { normalizeUrl(it.url) == normalizeUrl(url) }
    fun toggle(title: String, url: String): Boolean {
        val ex = items.firstOrNull { normalizeUrl(it.url) == normalizeUrl(url) }
        return if (ex != null) { delete(ex.id); false } else { add(title.ifBlank { Uri.parse(url).host ?: url }, url); true }
    }
}

enum class BypassMode { OFF, DPI, AUTO_PROXY, MANUAL_PROXY }
object BypassManager {
    private val proxyExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var authenticatorInstalled = false
    var mode: BypassMode
        get() = try { BypassMode.valueOf(Prefs.sp.getString("bypass_mode", "OFF") ?: "OFF") } catch (e: Exception) { BypassMode.OFF }
        set(v) = Prefs.sp.edit().putString("bypass_mode", v.name).apply()
    var autoFallback: Boolean get() = Prefs.sp.getBoolean("bypass_auto_fallback", false); set(v) = Prefs.sp.edit().putBoolean("bypass_auto_fallback", v).apply()
    var autoHost: String get() = Prefs.sp.getString("bypass_auto_host", "") ?: ""; set(v) = Prefs.sp.edit().putString("bypass_auto_host", v).apply()
    var autoPort: Int get() = Prefs.sp.getInt("bypass_auto_port", 0); set(v) = Prefs.sp.edit().putInt("bypass_auto_port", v).apply()
    var manualType: String get() = Prefs.sp.getString("bypass_manual_type", "HTTP") ?: "HTTP"; set(v) = Prefs.sp.edit().putString("bypass_manual_type", v).apply()
    var manualHost: String get() = Prefs.sp.getString("bypass_manual_host", "") ?: ""; set(v) = Prefs.sp.edit().putString("bypass_manual_host", v).apply()
    var manualPort: Int get() = Prefs.sp.getInt("bypass_manual_port", 0); set(v) = Prefs.sp.edit().putInt("bypass_manual_port", v).apply()
    var manualUser: String get() = Prefs.sp.getString("bypass_manual_user", "") ?: ""; set(v) = Prefs.sp.edit().putString("bypass_manual_user", v).apply()
    var manualPass: String get() = Prefs.sp.getString("bypass_manual_pass", "") ?: ""; set(v) = Prefs.sp.edit().putString("bypass_manual_pass", v).apply()

    /** Mode hiệu lực sau VIP gate bit12: Free luôn OFF, VIP mở DPI/Auto/Manual Proxy. */
    fun canUseDpiOrProxy(): Boolean =
        com.phuc.kinox.license.KinoXVipGate.canUseDpiOrProxy(
            com.phuc.kinox.license.LicenseManager.tryGetInstance()?.hasBypassProxyRelay() == true)

    /** Free ép false: không start LocalDpiProxy, kết nối/phát trực tiếp. */
    val dpiEnabled: Boolean get() = canUseDpiOrProxy() && effectiveMode() == BypassMode.DPI

    fun effectiveMode(): BypassMode {
        val canVip = com.phuc.kinox.license.LicenseManager.tryGetInstance()?.hasBypassProxyRelay() == true
        return com.phuc.kinox.license.KinoXVipGate.effectiveBypassMode(mode, canVip)
    }

    /** Proxy java.net cho ExoPlayer đi xuyên cùng cấu hình Vượt chặn; null khi tắt/thiếu endpoint. */
    fun currentProxy(): Proxy? = when (effectiveMode()) {
        BypassMode.OFF -> null
        BypassMode.DPI -> if (LocalDpiProxy.port > 0)
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", LocalDpiProxy.port)) else null
        BypassMode.AUTO_PROXY -> if (autoHost.isNotBlank() && autoPort > 0)
            Proxy(Proxy.Type.HTTP, InetSocketAddress(autoHost, autoPort)) else null
        BypassMode.MANUAL_PROXY -> if (manualHost.isNotBlank() && manualPort > 0)
            Proxy(if (manualType == "SOCKS5") Proxy.Type.SOCKS else Proxy.Type.HTTP,
                InetSocketAddress(manualHost, manualPort)) else null
    }

    /** Proxy/relay riêng cho Trình phát ExoPlayer (cần VIP bit12); Free trả null để phát trực tiếp êm ái. */
    fun currentProxyForPlayer(): Proxy? {
        val canVip = com.phuc.kinox.license.LicenseManager.tryGetInstance()?.hasBypassProxyRelay() == true
        if (!com.phuc.kinox.license.KinoXVipGate.allowPlayerProxyRelay(canVip)) return null
        return currentProxy()
    }

    fun installProxyAuthenticator() {
        if (effectiveMode() != BypassMode.MANUAL_PROXY || manualUser.isBlank()) { clearProxyAuthenticator(); return }
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? =
                if (requestorType == Authenticator.RequestorType.PROXY && requestingHost == manualHost && requestingPort == manualPort && canUseDpiOrProxy()) PasswordAuthentication(manualUser, manualPass.toCharArray()) else null
        })
        authenticatorInstalled = true
    }
    private fun clearProxyAuthenticator() {
        if (authenticatorInstalled) { Authenticator.setDefault(null); authenticatorInstalled = false }
    }
    fun apply() {
        val effective = effectiveMode()
        if (effective != BypassMode.MANUAL_PROXY) clearProxyAuthenticator()
        if (effective != BypassMode.DPI) LocalDpiProxy.stop()
        LocalDpiProxy.clearDnsCache()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        val exec = proxyExecutor
        when (effective) {
            BypassMode.OFF -> { LocalDpiProxy.stop(); ProxyController.getInstance().clearProxyOverride(exec) {} }
            BypassMode.DPI -> { val port = LocalDpiProxy.start(); if (port > 0) setProxy("127.0.0.1", port, exec) }
            BypassMode.AUTO_PROXY -> { LocalDpiProxy.stop(); if (autoHost.isNotBlank() && autoPort > 0) setProxy(autoHost, autoPort, exec) }
            BypassMode.MANUAL_PROXY -> { LocalDpiProxy.stop(); if (manualHost.isNotBlank() && manualPort > 0) setProxy(manualHost, manualPort, exec) }
        }
    }
    private fun setProxy(host: String, port: Int, exec: java.util.concurrent.Executor) {
        val scheme = if (effectiveMode() == BypassMode.MANUAL_PROXY && manualType == "SOCKS5") "socks5" else "http"
        val builder = ProxyConfig.Builder().addProxyRule("$scheme://$host:$port")
        ProxyController.getInstance().setProxyOverride(builder.build(), exec) {}
    }
}

object LocalDpiProxy {
    private val activeSockets = mutableSetOf<Socket>()
    @Volatile private var server: ServerSocket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile var port: Int = 0; private set
    private data class DnsEntry(val ip: String, val expiresAt: Long)
    private val dnsCache = ConcurrentHashMap<String, DnsEntry>()
    private val dnsLocks = Array(32) { kotlinx.coroutines.sync.Mutex() }
    private val dnsGeneration = java.util.concurrent.atomic.AtomicLong()
    fun clearDnsCache() { dnsGeneration.incrementAndGet(); dnsCache.clear() }
    @Synchronized fun start(): Int {
        if (!BypassManager.canUseDpiOrProxy()) { stop(); return 0 }
        if (server != null && !server!!.isClosed) return port
        return try {
            val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")); server = s; port = s.localPort
            scope.launch {
                while (!s.isClosed) {
                    try {
                        val client = s.accept()
                        val accepted = synchronized(this@LocalDpiProxy) {
                            if (server === s && !s.isClosed) { activeSockets.add(client); true } else false
                        }
                        if (accepted) launch { handle(client, s) } else client.close()
                    } catch (_: Exception) { break }
                }
            }
            port
        } catch (e: Exception) { 0 }
    }
    @Synchronized fun stop() {
        runCatching { server?.close() }; server = null; port = 0
        activeSockets.forEach { runCatching { it.close() } }; activeSockets.clear()
        clearDnsCache()
    }
    private suspend fun doh(host: String): String = withContext(Dispatchers.IO) {
        if (host.matches(Regex("""\d+\.\d+\.\d+\.\d+"""))) return@withContext host
        val key = host.lowercase(java.util.Locale.ROOT)
        fun cached(): String? = dnsCache[key]?.takeIf {
            it.expiresAt > android.os.SystemClock.elapsedRealtime()
        }?.ip
        cached()?.let { return@withContext it }
        val lock = dnsLocks[(key.hashCode() and Int.MAX_VALUE) % dnsLocks.size]
        lock.lock()
        try {
            cached()?.let { return@withContext it }
            val generation = dnsGeneration.get()
            var ip = host
            var ttlMs = 2000L // Short failure cache only; retry DoH shortly.
            try {
                val conn = URL("https://1.1.1.1/dns-query?name=${URLEncoder.encode(host, "UTF-8")}&type=A").openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/dns-json"); conn.connectTimeout = 3000; conn.readTimeout = 3000
                val text = try { conn.inputStream.bufferedReader().use { it.readText() } }
                    finally { conn.disconnect() }
                val answers = JSONObject(text).optJSONArray("Answer")
                if (answers != null) for (i in 0 until answers.length()) {
                    val answer = answers.getJSONObject(i)
                    if (answer.optInt("type") == 1) {
                        val address = answer.optString("data", "").trim()
                        if (address.isNotEmpty()) {
                            ip = address
                            ttlMs = answer.optLong("TTL", 60L).coerceIn(0L, 300L) * 1000L
                            break
                        }
                    }
                }
            } catch (_: Exception) { }
            // A mode change/stop invalidates in-flight lookups; don't resurrect stale cache.
            if (generation == dnsGeneration.get() && ttlMs > 0) {
                if (dnsCache.size >= 512) dnsCache.entries.removeIf {
                    it.value.expiresAt <= android.os.SystemClock.elapsedRealtime()
                }
                if (dnsCache.size < 512) dnsCache[key] = DnsEntry(ip, android.os.SystemClock.elapsedRealtime() + ttlMs)
            }
            ip
        } finally { lock.unlock() }
    }
    private suspend fun handle(client: Socket, owner: ServerSocket) {
        var remote: Socket? = null
        try {
            val input = client.getInputStream(); val reader = BufferedReader(InputStreamReader(input))
            val first = reader.readLine() ?: return
            var line: String?; do { line = reader.readLine() } while (!line.isNullOrEmpty())
            val parts = first.split(" ")
            if (parts.size < 2 || parts[0] != "CONNECT") return
            val target = parts[1]; val host = target.substringBeforeLast(":"); val tPort = target.substringAfterLast(":").toIntOrNull() ?: 443
            val ip = doh(host)
            val connectedSocket = Socket().apply { tcpNoDelay = true }
            remote = connectedSocket
            val accepted = synchronized(this@LocalDpiProxy) {
                if (server === owner && !owner.isClosed) { activeSockets.add(connectedSocket); true } else false
            }
            if (!accepted) return
            client.tcpNoDelay = true
            connectedSocket.connect(InetSocketAddress(ip, tPort), 5000)
            client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()); client.getOutputStream().flush()
            val r = connectedSocket
            val up = scope.async {
                val buf = ByteArray(16384); var firstPacket = true
                try { while (true) { val n = input.read(buf); if (n <= 0) break
                    if (firstPacket && n > 5 && buf[0] == 0x16.toByte()) {
                        r.getOutputStream().write(buf, 0, 2); r.getOutputStream().flush(); delay(5)
                        r.getOutputStream().write(buf, 2, n - 2)
                    } else r.getOutputStream().write(buf, 0, n)
                    r.getOutputStream().flush(); firstPacket = false } } catch (e: Exception) {}
                finally { runCatching { r.shutdownOutput() } }
            }
            val down = scope.async {
                val buf = ByteArray(16384)
                try { while (true) { val n = r.getInputStream().read(buf); if (n <= 0) break
                    client.getOutputStream().write(buf, 0, n); client.getOutputStream().flush() } } catch (e: Exception) {}
                finally { runCatching { client.close() }; runCatching { r.close() } }
            }
            // Let the final response drain after upstream half-close; downstream EOF closes both.
            up.await(); down.await()
        } catch (e: Exception) {
        } finally {
            runCatching { client.close() }; runCatching { remote?.close() }
            synchronized(this@LocalDpiProxy) { activeSockets.remove(client); remote?.let { activeSockets.remove(it) } }
        }
    }
}

object FreeProxyHunter {
    suspend fun findFastest(): Pair<String, Int>? = withContext(Dispatchers.IO) {
        val lines = try {
            URL("https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt").readText().lines()
                .map { it.trim() }.filter { it.matches(Regex("""\d+\.\d+\.\d+\.\d+:\d+""")) }
        } catch (e: Exception) { return@withContext null }
        val sample = lines.shuffled(Random).take(20)
        coroutineScope {
            val jobs = sample.map { entry ->
                async {
                    val host = entry.substringBefore(":"); val port = entry.substringAfter(":").toIntOrNull() ?: return@async null
                    try { Socket().use { it.connect(InetSocketAddress(host, port), 2000) }; host to port } catch (e: Exception) { null }
                }
            }
            var result: Pair<String, Int>? = null
            for (j in jobs) { val r = withTimeoutOrNull(2500) { j.await() }; if (r != null) { result = r; break } }
            jobs.forEach { it.cancel() }; result
        }
    }
}
