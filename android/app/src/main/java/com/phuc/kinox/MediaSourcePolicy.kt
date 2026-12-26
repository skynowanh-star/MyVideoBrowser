package com.phuc.kinox

import java.net.URI
import java.util.Locale

// Only complete media paths; a media-looking query parameter is not evidence.
internal fun mediaCandidate(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.scheme?.lowercase(Locale.ROOT) !in listOf("http", "https") || uri.host.isNullOrBlank()) return false
    val path = uri.path.orEmpty().lowercase(Locale.ROOT)
    return path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".webm")
}

internal fun mediaManifest(url: String): Boolean =
    runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT).endsWith(".m3u8") }.getOrDefault(false)

// Reject HTML, errors, individual TS segments and invalid HLS responses before Exo prepare.
internal fun mediaPayload(url: String, contentType: String, bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    val prefix = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
    if (mime.contains("html") || prefix.startsWith("<") || mime.contains("mp2t")) return false
    val hls = prefix.startsWith("#EXTM3U")
    if (mediaManifest(url) || mime.contains("mpegurl")) return hls
    val mp4 = bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
    val webm = bytes.size >= 4 && bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() &&
        bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()
    return hls || mp4 || webm
}

// Read just enough to identify a root media payload; callers replay these bytes.
// The callback reads from the already-open media response, never opens another request.
internal fun readMediaPrefix(url: String, contentType: String,
                             read: (ByteArray, Int, Int) -> Int): ByteArray? {
    val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    if (mime.contains("html") || mime.contains("mp2t")) return null
    val bytes = ByteArray(512)
    var size = 0
    while (size < bytes.size) {
        val count = read(bytes, size, bytes.size - size)
        if (count <= 0) break
        size += count
        if (mediaPayload(url, mime, bytes.copyOf(size))) return bytes.copyOf(size)
    }
    return null
}

/** Credentials belong to the exact media origin; never send them to a different host or scheme. */
internal fun scopedMediaHeaders(root: String, target: String, headers: Map<String, String>): Map<String, String> {
    fun origin(raw: String): Triple<String, String, Int>? = runCatching {
        val u = URI(raw)
        val scheme = u.scheme.lowercase(Locale.ROOT)
        Triple(scheme, u.host.lowercase(Locale.ROOT), if (u.port >= 0) u.port else if (scheme == "https") 443 else 80)
    }.getOrNull()
    val source = origin(root)
    if (source != null && source == origin(target)) return headers
    // Allow only noncredential transport metadata cross-origin; unknown custom headers may be tokens.
    val safe = setOf("user-agent", "accept", "accept-language", "range", "referer", "origin")
    return headers.filterKeys { it.lowercase(Locale.ROOT) in safe }
}
internal class ScopedHttpStatus(val status: Int) : java.io.IOException("Media HTTP error")

/** QA9: modest fast-start on validated unmetered links; rebuffer policy is unchanged. */
internal fun startupBufferMs(offline: Boolean, validatedUnmetered: Boolean): Int =
    if (!offline && validatedUnmetered) 500 else 700
