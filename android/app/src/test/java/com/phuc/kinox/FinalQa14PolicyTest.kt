package com.phuc.kinox

import org.junit.Assert.*
import org.junit.Test

class FinalQa14PolicyTest {
    @Test fun profilesAreSiteScopedAndPrivateNeverHasAKey() {
        assertEquals("example.test", watchingSiteHost("https://EXAMPLE.test/video?token=test#time", false))
        assertEquals("m.example.test", watchingSiteHost("https://m.example.test/other", false))
        assertNull(watchingSiteHost("https://example.test/p", true))
        assertNull(watchingSiteHost("file:///video.mp4", false))
        assertNull(watchingSiteHost("https://user:pass@example.test/p", false))
        val profile = WatchingProfile(WatchingMode.VIVID, 65, 40)
        assertEquals(profile, WatchingProfile.parse(profile.serialize()))
        assertEquals(WatchingMode.NATURAL, profile.effectiveMode(false))
        assertEquals(WatchingMode.VIVID, profile.effectiveMode(true))
        assertEquals(WatchingMode.GENTLE, WatchingProfile(WatchingMode.GENTLE).effectiveMode(false))
        assertEquals(WatchingProfile(), WatchingProfile.parse("invalid"))
        assertEquals(WatchingProfile(WatchingMode.NATURAL, 5, 100),
            WatchingProfile(WatchingMode.NATURAL, 1, 200).normalized())
        assertEquals(-1, WatchingProfile().brightness)
        assertEquals(-1, WatchingProfile().volume)
    }

    @Test fun closedTabUndoNeverRetainsIncognitoAndPreservesNormalUrl() {
        val url = "https://example.test/video?episode=2#now"
        assertNull(closedTabSnapshot(url, "private", 23, false, true))
        assertNull(closedTabSnapshot("javascript:alert(1)", "bad", 23, false, false))
        assertNull(closedTabSnapshot("https://user:secret@example.test", "bad", 23, false, false))
        val tab = closedTabSnapshot(url, "Title", 123, false, false)
        assertEquals(ClosedTabSnapshot(url, "Title", 123, false), tab)
        assertEquals(ClosedTabSnapshot("", "Trang chủ", 0, true),
            closedTabSnapshot(url, "hidden", 123, true, false))
    }

    @Test fun actualPayloadRateAndEtaRemainUnknownUntilSample() {
        val meter = DownloadRateMeter(0L)
        assertFalse(meter.hasSample)
        meter.record(1048576L, 500L)
        assertFalse(meter.hasSample)
        assertEquals(1048576.0, meter.sample(1000), .0001)
        assertTrue(meter.hasSample)
        assertEquals(3L, downloadEtaSeconds(1048576, 4 * 1048576L, 1048576.0))
        assertNull(downloadEtaSeconds(100, 0, 200.0))
        assertNull(downloadEtaSeconds(100, 1000, 0.0))
        assertEquals(0.0, meter.sample(2000), .0001)
        assertNull(downloadEtaSeconds(100, 1000, Double.NaN))
    }
}
