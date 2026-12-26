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

    @Test fun buttonOutsideVideoNeverOverlapsToolbar() {
        assertEquals(248 to 206, VideoButtonGeometry.outside(0f, 50f, 360f, 200f, 360, 600, 106, 32, 6))
        assertNull(VideoButtonGeometry.outside(0f, 200f, 360f, 580f, 360, 600, 106, 32, 6))
        assertNull(VideoButtonGeometry.outside(0f, -200f, 360f, -10f, 360, 600, 106, 32, 6))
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
}
