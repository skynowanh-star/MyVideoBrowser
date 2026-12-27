package com.phuc.kinox

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** Offline navigation policy. Never starts an external activity or logs URLs. */
internal object LinkRouter {
    sealed class Decision {
        object Allow : Decision()
        data class Rewrite(val url: String) : Decision()
        object Block : Decision()
    }

    private val numericId = Regex("[0-9]{1,24}")
    private val youtubeId = Regex("[A-Za-z0-9_-]{11}")
    private val instagramCode = Regex("[A-Za-z0-9_-]{3,40}")
    private val tiktokUser = Regex("[A-Za-z0-9._]{1,32}")
    private val schemePrefix = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val hostPort = Regex("^[A-Za-z0-9.-]+:[0-9]+(?:[/?#].*)?$")
    private fun domain(host: String?, base: String): Boolean {
        val h = host?.lowercase(Locale.ROOT) ?: return false
        return h == base || h.endsWith(".$base")
    }
    private fun platformHost(host: String?, platform: String): Boolean = when (platform) {
        "fb" -> domain(host, "facebook.com") || domain(host, "fb.watch")
        "yt" -> domain(host, "youtube.com") || domain(host, "youtu.be")
        "ig" -> domain(host, "instagram.com")
        "tt" -> domain(host, "tiktok.com")
        else -> false
    }
    private fun packagePlatform(pkg: String?) = when (pkg) {
        "com.facebook.katana", "com.facebook.lite" -> "fb"
        "com.google.android.youtube" -> "yt"
        "com.instagram.android", "com.instagram.lite" -> "ig"
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go" -> "tt"
        else -> null
    }
    private fun uri(s: String): URI? = runCatching { URI(s) }.getOrNull()
    private fun safe(raw: String): Boolean =
        raw.length in 1..8192 && raw.none { it <= ' ' || it == '\\' || it == '\u007f' }
    private fun decode(raw: String): String? =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull()

    fun hasExplicitScheme(input: String): Boolean =
        schemePrefix.containsMatchIn(input) && !hostPort.matches(input)

    fun isHttp(raw: String): Boolean =
        raw.startsWith("https://", true) || raw.startsWith("http://", true)

    /** Normal HTTP(S) navigation does not parse, normalize or fetch anything here. */
    fun route(raw: String, sourceHost: String?, explicit: Boolean = false): Decision {
        if (isHttp(raw)) return Decision.Allow
        if (!safe(raw)) return Decision.Block
        if (raw.startsWith("intent://", true)) return intentRoute(raw, sourceHost, explicit)
        return nativeRoute(raw, sourceHost, explicit)
    }

    /** Only an already validated canonical Facebook video URL gets a second web variant. */
    fun facebookAlternate(target: String): String? {
        val u = uri(target) ?: return null
        if (u.scheme != "https" || u.host != "www.facebook.com" || u.rawUserInfo != null || u.port != -1) return null
        val watch = u.path == "/watch/" && query(u, "v")?.let(numericId::matches) == true
        val reel = u.path?.matches(Regex("/reel/[0-9]{1,24}/")) == true
        return if (watch || reel) target.replaceFirst("https://www.facebook.com/", "https://m.facebook.com/") else null
    }

    fun allowedFrameScheme(scheme: String?): Boolean = when (scheme?.lowercase(Locale.ROOT)) {
        "http", "https", "about", "blob", "data" -> true
        else -> false
    }

    private fun query(u: URI, key: String): String? {
        val q = u.rawQuery ?: return null
        return q.split('&').mapNotNull { term ->
            val k = term.substringBefore('=')
            if (!k.equals(key, true) || !term.contains('=')) null else decode(term.substringAfter('='))
        }.singleOrNull()
    }

    private fun nativeRoute(raw: String, sourceHost: String?, explicit: Boolean): Decision {
        val u = uri(raw) ?: return Decision.Block
        if (u.rawUserInfo != null || u.port != -1) return Decision.Block
        val s = u.scheme?.lowercase(Locale.ROOT)
        // Native action names are not DNS names (e.g. fullscreen_video).
        val host = u.rawAuthority?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }.orEmpty()
        val action = host.lowercase(Locale.ROOT)
        val segments = u.rawPath.orEmpty().trim('/').split('/').filter { it.isNotEmpty() }
        val first = segments.firstOrNull().orEmpty()
        val platform = when (s) {
            "fb" -> "fb"
            "vnd.youtube", "youtube" -> "yt"
            "instagram" -> "ig"
            "tiktok", "snssdk1233", "snssdk1180" -> "tt"
            else -> return Decision.Block
        }
        if (!explicit && !platformHost(sourceHost, platform)) return Decision.Block
        val target = when (platform) {
            "fb" -> {
                if (action !in setOf("fullscreen_video","video","watch","reel","reels")) return Decision.Block
                if (segments.size > 1) return Decision.Block
                val id = (first.ifBlank { query(u, "v") ?: query(u, "id") ?: "" })
                    .takeIf(numericId::matches) ?: return Decision.Block
                if (action == "reel" || action == "reels") "https://www.facebook.com/reel/$id/"
                else "https://www.facebook.com/watch/?v=$id"
            }
            "yt" -> {
                val id = when {
                    u.isOpaque -> u.rawSchemeSpecificPart.substringBefore('?')
                    action == "watch" -> query(u,"v").orEmpty()
                    action in setOf("shorts","video") && segments.size == 1 -> first
                    segments.isEmpty() -> u.rawAuthority.orEmpty()
                    else -> ""
                }.takeIf(youtubeId::matches) ?: return Decision.Block
                if (action == "shorts") "https://m.youtube.com/shorts/$id"
                else "https://m.youtube.com/watch?v=$id"
            }
            "ig" -> {
                if (action !in setOf("p","reel","reels") || segments.size != 1) return Decision.Block
                val code = first.takeIf(instagramCode::matches) ?: return Decision.Block
                // A numeric media ID is not a shortcode.
                if (numericId.matches(code)) return Decision.Block
                "https://www.instagram.com/" + (if (action == "p") "p" else "reel") + "/$code/"
            }
            "tt" -> {
                val id = when {
                    action == "video" && segments.size == 1 -> first
                    action == "aweme" && segments.size == 2 && first == "detail" -> segments[1]
                    else -> ""
                }.takeIf(numericId::matches) ?: return Decision.Block
                val user = query(u,"username")?.takeIf(tiktokUser::matches) ?: return Decision.Block
                "https://www.tiktok.com/@$user/video/$id"
            }
            else -> return Decision.Block
        }
        return Decision.Rewrite(target)
    }

    private fun intentRoute(raw: String, sourceHost: String?, explicit: Boolean): Decision {
        val marker = "#Intent;"
        val split = raw.indexOf(marker)
        if (split < 0 || !raw.endsWith(";end") || split + marker.length > raw.length - 4) return Decision.Block
        val fields = raw.substring(split + marker.length, raw.length - 4).split(';')
        fun field(key: String): String? = fields.filter { it.startsWith("$key=") }
            .singleOrNull()?.substringAfter('=')
        for (key in listOf("scheme", "package", "S.browser_fallback_url"))
            if (fields.count { it.startsWith("$key=") } > 1) return Decision.Block
        val pkg = field("package")
        val platform = packagePlatform(pkg)
        val fallback = field("S.browser_fallback_url")?.let(::decode)
        fun verifiedHttps(target: String): Decision {
            if (!safe(target) || !target.startsWith("https://", true)) return Decision.Block
            val dest = uri(target) ?: return Decision.Block
            val host = dest.host ?: return Decision.Block
            if (dest.rawUserInfo != null || dest.port !in listOf(-1,443)) return Decision.Block
            val trustedPlatform = platform != null && platformHost(host, platform) &&
                (explicit || platformHost(sourceHost, platform))
            val sameHost = !sourceHost.isNullOrBlank() && host.equals(sourceHost,true)
            return if (trustedPlatform || sameHost) Decision.Rewrite(target) else Decision.Block
        }
        if (fallback != null) {
            val result = verifiedHttps(fallback)
            if (result is Decision.Rewrite) return result
        }
        val scheme = field("scheme")?.lowercase(Locale.ROOT) ?: return Decision.Block
        val target = scheme + "://" + raw.substring("intent://".length, split)
        if (scheme == "https") return verifiedHttps(target)
        val schemePlatform = when (scheme) {
            "fb" -> "fb"
            "vnd.youtube", "youtube" -> "yt"
            "instagram" -> "ig"
            "tiktok", "snssdk1233", "snssdk1180" -> "tt"
            else -> return Decision.Block
        }
        if (pkg != null && platform != schemePlatform) return Decision.Block
        return nativeRoute(target, sourceHost, explicit)
    }
}

/** Bounded, per-WebView, in-memory custom rewrite guard. No timers or network. */
internal class LinkRewriteGuard {
    private var beganAt = Long.MIN_VALUE
    private val targets = HashSet<Int>()
    fun reset() { beganAt = Long.MIN_VALUE; targets.clear() }
    fun allow(target: String, now: Long): Boolean {
        if (beganAt == Long.MIN_VALUE || now < beganAt || now - beganAt >= 20_000L) {
            beganAt = now; targets.clear()
        }
        if (targets.size >= 3) return false
        return targets.add(target.hashCode())
    }
}
