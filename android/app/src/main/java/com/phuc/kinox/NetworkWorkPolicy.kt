package com.phuc.kinox

/** OS link capability is a hint, not a speed test or a promise of ISP speed. */
internal data class NetworkProfile(val strong: Boolean, val constrained: Boolean)
internal data class PlayerBufferProfile(val minMs: Int, val maxMs: Int, val startMs: Int,
                                        val rebufferMs: Int, val maxBytes: Int, val prioritizeTime: Boolean) {
    // A data class otherwise emits a diagnostic field/value string in DEX.
    // Keep value equality/copy semantics but never serialize buffer diagnostics.
    override fun toString(): String = "PlayerBufferProfile"
}

internal fun networkProfile(validated: Boolean, unmetered: Boolean, downstreamKbps: Int,
                            lowResources: Boolean): NetworkProfile =
    NetworkProfile(validated && unmetered && downstreamKbps >= 10_000 && !lowResources, lowResources)

internal fun playerBufferProfile(offline: Boolean, profile: NetworkProfile): PlayerBufferProfile =
    when {
        offline -> PlayerBufferProfile(10_000, 30_000, 700, 1200, -1, true)
        profile.constrained -> PlayerBufferProfile(12_000, 30_000, 700, 2500, 24 * 1024 * 1024, false)
        profile.strong -> PlayerBufferProfile(15_000, 45_000, 400, 2500, -1, true)
        else -> PlayerBufferProfile(15_000, 45_000, 700, 2500, -1, true)
    }

/** The visible embedded target is fresher evidence than a sniffed CDN URL.
 * Explicit source choices and unsupported WebViews retain the Native route. */
internal fun preferInPlacePlayback(explicitSource: Boolean, agentAvailable: Boolean,
                                   embeddedTarget: Boolean, rectAgeMs: Long): Boolean =
    !explicitSource && agentAvailable && embeddedTarget && rectAgeMs in 0L..6500L

// Buffering is not a user pause: keep the pause button stable during a short stall.
internal fun playbackControlsPaused(playWhenReady: Boolean, ended: Boolean, failed: Boolean): Boolean =
    !playWhenReady || ended || failed

internal fun downloadWorkers(profile: NetworkProfile, streaming: Boolean): Int =
    if (profile.strong && !streaming) 3 else 1

internal fun isTransientPlaybackError(networkErrorCode: Boolean, httpStatus: Int?): Boolean =
    if (httpStatus != null) httpStatus in listOf(408, 500, 502, 503, 504) else networkErrorCode

internal fun recoverInPlace(firstFrameEver: Boolean, offline: Boolean, transient: Boolean, attempts: Int): Boolean =
    firstFrameEver && !offline && transient && attempts < 2


/** A single normal-tab, exact-source compatibility hint; never persisted. */
internal class PlaybackRouteMemory {
    private class Key(val tab: String, val page: String, val stream: String) {
        fun matches(tabId: String?, pageUrl: String?, streamUrl: String?) =
            tab == tabId && page == pageUrl && stream == streamUrl
    }
    private var native: Key? = null
    private var pending: Key? = null
    private var preferred: Key? = null

    fun beginNative(tab: String?, page: String, stream: String?, privateTab: Boolean) {
        pending = null
        native = if (privateTab || tab == null || stream == null) null else Key(tab, page, stream)
    }
    fun nativeFinished(fallback: Boolean) {
        pending = if (fallback) native else null
        native = null
    }
    fun theaterReady(tab: String?, page: String?, privateTab: Boolean) {
        val key = pending
        pending = null
        if (!privateTab && key != null && key.tab == tab && key.page == page) preferred = key
    }
    fun prefersTheater(tab: String?, page: String, stream: String?, privateTab: Boolean) =
        !privateTab && preferred?.matches(tab, page, stream) == true
    fun cancelPending() { pending = null; native = null }
    fun reset() { cancelPending(); preferred = null }
}
