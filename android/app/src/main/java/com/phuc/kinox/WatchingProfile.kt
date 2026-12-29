package com.phuc.kinox

import java.net.URI
import java.util.Locale

internal enum class WatchingMode(val label: String) {
    NATURAL("Natural"), VIVID("Vivid"), GENTLE("Gentle")
}

/** -1 means original/system, not an arbitrary fixed level. */
internal data class WatchingProfile(
    val mode: WatchingMode = WatchingMode.NATURAL,
    val brightness: Int = -1,
    val volume: Int = -1
) {
    fun normalized() = copy(
        brightness = if (brightness < 0) -1 else brightness.coerceIn(5, 100),
        volume = if (volume < 0) -1 else volume.coerceIn(0, 100)
    )
    fun effectiveMode(vividAvailable: Boolean): WatchingMode =
        if (mode == WatchingMode.VIVID && !vividAvailable) WatchingMode.NATURAL else mode
    fun serialize(): String = "${mode.name}|${brightness}|${volume}"

    companion object {
        fun parse(raw: String?): WatchingProfile = runCatching {
            val parts = raw.orEmpty().split('|')
            if (parts.size != 3) return@runCatching WatchingProfile()
            WatchingProfile(WatchingMode.valueOf(parts[0]), parts[1].toInt(), parts[2].toInt()).normalized()
        }.getOrDefault(WatchingProfile())
    }
}

/** Exact HTTP(S) site host; never save URLs, paths, query strings or private sessions. */
internal fun watchingSiteHost(url: String, privateSession: Boolean): String? {
    if (privateSession) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in listOf("http", "https") || uri.userInfo != null) return null
    return uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')?.takeIf { it.isNotBlank() }
}
