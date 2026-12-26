package com.phuc.kinox

import java.net.URI
import java.io.ByteArrayOutputStream
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import android.net.Uri

// Conservative: only complete, clear, same-origin HTTPS TS VOD playlists.
// No live playlists, keys, byte ranges, fMP4, variant guessing or foreign-host prefetch.
internal fun hlsVodSegments(manifestUrl: String, text: String): List<String> {
    val base = runCatching { URI(manifestUrl) }.getOrNull() ?: return emptyList()
    if (base.scheme != "https" || base.host.isNullOrEmpty() || base.userInfo != null) return emptyList()
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    if (lines.firstOrNull()?.removePrefix("\uFEFF") != "#EXTM3U" ||
        lines.lastOrNull() != "#EXT-X-ENDLIST" ||
        lines.any { it.startsWith("#EXT-X-KEY") || it.startsWith("#EXT-X-SESSION-KEY") ||
            it.startsWith("#EXT-X-MAP") || it.startsWith("#EXT-X-BYTERANGE") ||
            it.startsWith("#EXT-X-STREAM-INF") || it.startsWith("#EXT-X-DISCONTINUITY") ||
            it.startsWith("#EXT-X-GAP") || it.startsWith("#EXT-X-DEFINE") }) return emptyList()
    val result = ArrayList<String>()
    var expected = false
    for (line in lines) {
        if (line.startsWith("#EXTINF:")) { expected = true; continue }
        if (line.startsWith("#")) continue
        if (!expected) return emptyList()
        expected = false
        val uri = runCatching { base.resolve(line) }.getOrNull() ?: return emptyList()
        if (uri.scheme != "https" || !uri.host.equals(base.host, ignoreCase = true) ||
            uri.port != base.port || uri.userInfo != null || uri.fragment != null ||
            !uri.path.orEmpty().endsWith(".ts", ignoreCase = true)) return emptyList()
        result.add(uri.toString())
        if (result.size > 3000) return emptyList()
    }
    return result.takeIf { !expected && it.size >= 3 && it.distinct().size == it.size } ?: emptyList()
}

@UnstableApi
internal class HlsLookahead {
    private var segments: List<String> = emptyList()
    private var indices: Map<String, Int> = emptyMap()
    private var current = -1
    private val attempted = HashSet<String>()

    @Synchronized fun manifest(url: String, text: String) {
        val next = hlsVodSegments(url, text)
        if (next.isEmpty() || next == segments) return
        segments = next; indices = next.withIndex().associate { it.value to it.index }
        current = -1; attempted.clear()
    }
    @Synchronized fun observed(url: String) { indices[url]?.let { current = it } }
    @Synchronized fun claim(): String? {
        if (current < 0) return null
        // Stay two segments ahead to avoid competing with the immediate Exo load.
        val next = segments.getOrNull(current + 2) ?: return null
        return next.takeIf { attempted.add(it) }
    }

    fun wrap(factory: DataSource.Factory): DataSource.Factory = DataSource.Factory {
        CapturingSource(factory.createDataSource(), this)
    }

    private class CapturingSource(private val source: DataSource, private val owner: HlsLookahead) : DataSource {
        private var capture: ByteArrayOutputStream? = null
        private var url = ""
        override fun addTransferListener(listener: TransferListener) = source.addTransferListener(listener)
        override fun getUri(): Uri? = source.uri
        override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders
        override fun open(dataSpec: DataSpec): Long {
            capture = null
            url = dataSpec.uri.toString()
            owner.observed(url)
            val length = source.open(dataSpec)
            if (dataSpec.position == 0L && mediaManifest(url) && (length < 0L || length <= 131072L)) {
                url = source.uri?.toString() ?: url
                capture = ByteArrayOutputStream()
            }
            return length
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = source.read(buffer, offset, length)
            if (count > 0) capture?.let {
                if (it.size() + count <= 131072) it.write(buffer, offset, count) else capture = null
            }
            return count
        }
        override fun close() {
            val data = capture
            capture = null
            try {
                if (data != null) owner.manifest(url, data.toString("UTF-8"))
            } finally { source.close() }
        }
    }
}
