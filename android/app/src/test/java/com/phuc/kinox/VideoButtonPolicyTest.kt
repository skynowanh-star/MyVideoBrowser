package com.phuc.kinox

import org.junit.Assert.*
import org.junit.Test

class VideoButtonPolicyTest {
    @Test fun stableVideoDoesNotRestartCycle() {
        val cycle = VideoButtonCycle()
        cycle.observe("video1", 1000)
        assertEquals(VideoButtonCycle.Phase.EXPANDED, cycle.phase(3999))
        assertEquals(1L, cycle.nextDelay(3999))
        cycle.observe("video1", 4000)
        assertEquals(VideoButtonCycle.Phase.ICON, cycle.phase(4000))
        assertEquals(VideoButtonCycle.Phase.ICON, cycle.phase(6999))
        assertEquals(VideoButtonCycle.Phase.HIDDEN, cycle.phase(7000))
        cycle.observe("video1", 9000)
        assertEquals(VideoButtonCycle.Phase.HIDDEN, cycle.phase(9000))
        assertNull(cycle.nextDelay(9000))
        cycle.touch(9500)
        assertEquals(VideoButtonCycle.Phase.EXPANDED, cycle.phase(9500))
        cycle.observe("video2", 16000)
        assertEquals(VideoButtonCycle.Phase.EXPANDED, cycle.phase(16000))
        cycle.reset()
        cycle.touch(17000)
        assertEquals(VideoButtonCycle.Phase.HIDDEN, cycle.phase(17000))
    }

    @Test fun buttonInsideVideoReservesSeekbarAndAvoidsChrome() {
        assertEquals(304 to 204, VideoButtonGeometry.inside(0f, 80f, 360f, 300f, 360, 70, 600, 48, 48, 8, 48))
        assertNull(VideoButtonGeometry.inside(0f, -200f, 360f, -10f, 360, 70, 600, 48, 48, 8, 48))
        assertNull(VideoButtonGeometry.inside(0f, 80f, 80f, 150f, 360, 70, 600, 48, 48, 8, 48))
        assertEquals(304 to 536, VideoButtonGeometry.inside(0f, 80f, 360f, 800f, 360, 70, 592, 48, 48, 8, 48))
    }

    @Test fun addressChromeReservesProgressAndStableInsets() {
        assertEquals(82, BrowserChromeGeometry.contentTop(24, 4, 48, 2, 4))
        assertEquals(58, BrowserChromeGeometry.contentTop(0, 4, 48, 2, 4))
        assertEquals(106, BrowserChromeGeometry.contentTop(48, 4, 48, 2, 4))
        assertEquals(174, BrowserChromeGeometry.contentTop(0, 12, 144, 6, 12))
    }

    @Test fun firstPartyCompatibilityDoesNotExemptThirdPartyAds() {
        assertTrue(WebCompatibility.googlePage("www.google.com.vn"))
        assertTrue(WebCompatibility.firstParty("www.google.com.vn", "fonts.gstatic.com"))
        assertFalse(WebCompatibility.firstParty("www.google.com.vn", "doubleclick.net"))
        assertFalse(WebCompatibility.googlePage("evilgoogle.com"))
        assertFalse(WebCompatibility.googlePage("google.com.evil.net"))
        assertTrue(WebCompatibility.firstParty("m.facebook.com", "video.xx.fbcdn.net"))
        assertFalse(WebCompatibility.firstParty("m.facebook.com", "fbcdn.net.evil.net"))
        assertFalse(WebCompatibility.firstParty("example.org", "fbcdn.net"))
    }
    @org.junit.Test fun bottomChromeReservesOnlyVisiblePillAndSystemInset() {
        org.junit.Assert.assertEquals(94, BrowserChromeGeometry.contentBottom(24, 54, 8, 8, true))
        org.junit.Assert.assertEquals(24, BrowserChromeGeometry.contentBottom(24, 54, 8, 8, false))
        org.junit.Assert.assertEquals(70, BrowserChromeGeometry.contentBottom(-1, 54, 8, 8, true))
    }
}
