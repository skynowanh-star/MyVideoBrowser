package com.phuc.kinox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSourcePolicyTest {
    @Test fun onlyRealMediaPathsAreCandidates() {
        assertTrue(mediaCandidate("https://cdn.example/video.M3U8?token=abc"))
        assertTrue(mediaCandidate("https://cdn.example/video.mp4"))
        assertFalse(mediaCandidate("https://site.example/embed?file=video.m3u8"))
        assertFalse(mediaCandidate("https://cdn.example/episode/segment001.ts"))
        assertFalse(mediaCandidate("blob:https://site.example/video.mp4"))
    }

    @Test fun rejectMislabelledHtmlAndSegments() {
        val url = "https://cdn.example/video.m3u8"
        assertFalse(mediaPayload(url, "text/html", "<html>Access denied</html>".toByteArray()))
        assertFalse(mediaPayload(url, "application/vnd.apple.mpegurl", "<html>Denied</html>".toByteArray()))
        assertFalse(mediaPayload(url, "video/mp4", "not a video".toByteArray()))
        assertFalse(mediaPayload(url, "video/mp2t", ByteArray(188) { 0x47.toByte() }))
    }

    @Test fun validatesHlsAndMp4Signatures() {
        assertTrue(mediaPayload("https://cdn.example/video.m3u8", "application/vnd.apple.mpegurl",
            "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray()))
        assertTrue(mediaPayload("https://cdn.example/movie.mp4", "video/mp4",
            byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()))
        assertFalse(mediaPayload("https://cdn.example/movie.mp4", "video/mp4", ByteArray(12)))
    }
}
