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
