package com.phuc.kinox

import org.junit.Assert.*
import org.junit.Test

class NetworkWorkPolicyTest {
    @Test fun parallelRequiresValidatedUnmeteredLinkAndResources() {
        val strong = networkProfile(true, true, 10_000, false)
        assertTrue(strong.strong)
        assertEquals(3, downloadWorkers(strong, false))
        assertEquals(1, downloadWorkers(strong, true))
        for (weak in listOf(networkProfile(false, true, 100_000, false),
                networkProfile(true, false, 100_000, false),
                networkProfile(true, true, 9_999, false),
                networkProfile(true, true, 100_000, true))) {
            assertFalse(weak.strong)
            assertEquals(1, downloadWorkers(weak, false))
        }
    }

    @Test fun bufferingKeepsOfflineAndCapsWeakDeviceMemory() {
        val strong = networkProfile(true, true, 20_000, false)
        assertEquals(400, playerBufferProfile(false, strong).startMs)
        val low = playerBufferProfile(false, networkProfile(true, true, 20_000, true))
        assertEquals(24 * 1024 * 1024, low.maxBytes)
        assertFalse(low.prioritizeTime)
        assertEquals(30_000, low.maxMs)
        val offline = playerBufferProfile(true, strong)
        assertEquals(700, offline.startMs)
        assertEquals(1200, offline.rebufferMs)
        assertEquals("PlayerBufferProfile", offline.toString())
        assertEquals(offline, offline.copy())
    }

    @Test fun freshEmbeddedTargetUsesExistingFrameButDirectAndManualRemainNative() {
        assertTrue(preferInPlacePlayback(false, true, true, 500))
        assertFalse(preferInPlacePlayback(true, true, true, 500))
        assertFalse(preferInPlacePlayback(false, false, true, 500))
        assertFalse(preferInPlacePlayback(false, true, false, 500))
        assertFalse(preferInPlacePlayback(false, true, true, 6501))
    }

    @Test fun bufferingDoesNotFlipPlayPauseIcon() {
        assertFalse(playbackControlsPaused(true, false, false))
        assertTrue(playbackControlsPaused(false, false, false))
        assertTrue(playbackControlsPaused(true, true, false))
        assertTrue(playbackControlsPaused(true, false, true))
    }

    @Test fun noPostFrameFallbackForBoundedTransientRetry() {
        assertTrue(isTransientPlaybackError(true, null))
        assertTrue(isTransientPlaybackError(false, 503))
        assertFalse(isTransientPlaybackError(true, 403))
        assertFalse(isTransientPlaybackError(false, 429))
        assertTrue(recoverInPlace(true, false, true, 0))
        assertTrue(recoverInPlace(true, false, true, 1))
        assertFalse(recoverInPlace(true, false, true, 2))
        assertFalse(recoverInPlace(false, false, true, 0))
        assertFalse(recoverInPlace(true, true, true, 0))
        assertFalse(recoverInPlace(true, false, false, 0))
    }
    @Test fun compatibilityHintNeedsActualReadyAndExactNormalTabSource() {
        val routes = PlaybackRouteMemory()
        val tab = "tab"
        val page = "https://site.test/episode"
        val stream = "https://media.test/movie.mp4"
        routes.beginNative(tab, page, stream, false)
        routes.nativeFinished(true)
        assertFalse(routes.prefersTheater(tab, page, stream, false))
        routes.theaterReady(tab, page, false)
        assertTrue(routes.prefersTheater(tab, page, stream, false))
        assertFalse(routes.prefersTheater("other", page, stream, false))
        assertFalse(routes.prefersTheater(tab, page + "2", stream, false))
        assertFalse(routes.prefersTheater(tab, page, stream + "?quality=2", false))
        assertFalse(routes.prefersTheater(tab, page, stream, true))
        routes.reset()
        routes.beginNative(tab, page, stream, true)
        routes.nativeFinished(true)
        routes.theaterReady(tab, page, true)
        assertFalse(routes.prefersTheater(tab, page, stream, false))
    }
}
