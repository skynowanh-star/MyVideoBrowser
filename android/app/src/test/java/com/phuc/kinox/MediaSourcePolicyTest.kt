package com.phuc.kinox

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSourcePolicyTest {
    @Test fun fastStartOnlyOnValidatedUnmeteredOnlinePlayback() {
        assertEquals(500, startupBufferMs(false, true))
        assertEquals(700, startupBufferMs(false, false))
        assertEquals(700, startupBufferMs(true, true))
        assertEquals(700, startupBufferMs(true, false))
    }

    @Test fun credentialsStayOnExactMediaOrigin() {
        val headers = mapOf("Cookie" to "session=test", "Authorization" to "Bearer test", "X-Token" to "test", "User-Agent" to "KinoX")
        assertEquals(headers, scopedMediaHeaders("https://cdn.example/a", "https://cdn.example:443/b", headers))
        val safe = mapOf("User-Agent" to "KinoX")
        assertEquals(safe, scopedMediaHeaders("https://cdn.example/a", "https://other.example/b", headers))
        assertEquals(safe, scopedMediaHeaders("https://cdn.example/a", "https://cdn.example:8443/b", headers))
        assertEquals(safe, scopedMediaHeaders("https://cdn.example/a", "http://cdn.example/b", headers))
    }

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

    @Test fun inlinePeekPreservesPartialReads() {
        val manifest = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray()
        var offset = 0
        val prefix = readMediaPrefix("https://cdn.example/stream.m3u8", "application/vnd.apple.mpegurl") { buffer, start, length ->
            val n = minOf(3, length, manifest.size - offset)
            if (n <= 0) -1 else {
                manifest.copyInto(buffer, start, offset, offset + n)
                offset += n
                n
            }
        }
        assertTrue(offset < manifest.size)
        assertArrayEquals(manifest, prefix!! + manifest.copyOfRange(offset, manifest.size))
    }

    @Test fun inlinePeekRejectsHtmlWithoutReading() {
        var reads = 0
        assertNull(readMediaPrefix("https://cdn.example/stream.m3u8", "text/html") { _, _, _ ->
            reads++; -1
        })
        assertEquals(0, reads)
    }
}
