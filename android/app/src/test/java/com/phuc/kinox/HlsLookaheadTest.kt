package com.phuc.kinox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsLookaheadTest {
    private val url = "https://cdn.example/movie/list.m3u8"
    private val vod = "#EXTM3U\n#EXTINF:4,\n1.ts\n#EXTINF:4,\n2.ts\n#EXTINF:4,\n3.ts\n#EXT-X-ENDLIST"

    @Test fun resolvesOnlyClearVodSegments() {
        assertEquals(listOf("https://cdn.example/movie/1.ts", "https://cdn.example/movie/2.ts",
            "https://cdn.example/movie/3.ts"), hlsVodSegments(url, vod))
    }
    @Test fun rejectsLiveProtectedAndForeignHost() {
        assertTrue(hlsVodSegments(url, vod.replace("#EXT-X-ENDLIST", "")).isEmpty())
        assertTrue(hlsVodSegments(url, vod.replace("#EXTINF:4,", "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:4,")).isEmpty())
        assertTrue(hlsVodSegments(url, vod.replace("2.ts", "https://other.example/2.ts")).isEmpty())
        assertTrue(hlsVodSegments(url, vod.replace("2.ts", "2.m4s")).isEmpty())
        assertTrue(hlsVodSegments(url, vod.replace("2.ts", "1.ts")).isEmpty())
    }
}
