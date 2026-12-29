package com.phuc.kinox

import java.net.URI
import java.util.Locale

/** One regular tab only, in memory: no WebView, cookies, screenshots or forms. */
internal data class ClosedTabSnapshot(val url: String, val title: String, val scrollY: Int, val homeVisible: Boolean)

internal fun closedTabSnapshot(url: String, title: String, scrollY: Int, home: Boolean,
                               incognito: Boolean): ClosedTabSnapshot? {
    if (incognito) return null
    if (home) return ClosedTabSnapshot("", "Trang chủ", 0, true)
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in listOf("http", "https") || uri.host.isNullOrBlank() ||
        uri.userInfo != null || url.length > 8192) return null
    return ClosedTabSnapshot(url, title.take(256), scrollY.coerceAtLeast(0), false)
}
