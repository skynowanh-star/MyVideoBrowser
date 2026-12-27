package com.phuc.kinox

import org.junit.Assert.*
import org.junit.Test

class LinkRouterTest {
    private fun result(url: String, source: String? = "www.facebook.com", explicit: Boolean = false) =
        LinkRouter.route(url, source, explicit)
    private fun rewrite(url: String, target: String, source: String? = "www.facebook.com", explicit: Boolean = false) =
        assertEquals(LinkRouter.Decision.Rewrite(target), result(url, source, explicit))
    private fun block(url: String, source: String? = "www.facebook.com", explicit: Boolean = false) =
        assertEquals(LinkRouter.Decision.Block, result(url, source, explicit))

    @Test fun normalWebAndShareLinksPassThrough() {
        listOf("https://www.facebook.com/share/v/18dwZgD8zc/?mibextid=example",
            "https://www.facebook.com/share/r/abc/", "https://www.youtube.com/watch?v=abcdefghijk",
            "https://www.instagram.com/reel/Abc123/", "https://example.org/path#anchor",
            "http://example.org:8080/").forEach { assertEquals(LinkRouter.Decision.Allow, result(it)) }
        assertFalse(LinkRouter.hasExplicitScheme("example.org:8080/path"))
        assertTrue(LinkRouter.hasExplicitScheme("fb://fullscreen_video/123"))
    }

    @Test fun facebookVideoAndReelDeepLinks() {
        rewrite("fb://fullscreen_video/1833923441091362?loop=false&wtsid=ignored",
            "https://www.facebook.com/watch/?v=1833923441091362")
        rewrite("fb://watch/?v=123", "https://www.facebook.com/watch/?v=123", "m.facebook.com")
        rewrite("fb://reel/123", "https://www.facebook.com/reel/123/", "fb.watch")
        rewrite("fb://video/123", "https://www.facebook.com/watch/?v=123", null, true)
        assertEquals("https://m.facebook.com/watch/?v=123", LinkRouter.facebookAlternate("https://www.facebook.com/watch/?v=123"))
        assertEquals("https://m.facebook.com/reel/123/", LinkRouter.facebookAlternate("https://www.facebook.com/reel/123/"))
        assertNull(LinkRouter.facebookAlternate("https://www.facebook.com.evil.org/watch/?v=123"))
        block("fb://fullscreen_video/123", "facebook.com.evil.org")
        block("fb://fullscreen_video/123/456")
        block("fb://watch/?v=123&v=456")
        block("fb://fullscreen_video/abc")
        block("fb://fullscreen_video/123", null)
    }

    @Test fun knownSocialLinksOnlyWhenUnambiguous() {
        rewrite("vnd.youtube://abcdefghij_", "https://m.youtube.com/watch?v=abcdefghij_", "youtube.com")
        rewrite("vnd.youtube:abcdefghijk", "https://m.youtube.com/watch?v=abcdefghijk", "m.youtube.com")
        rewrite("youtube://shorts/abcdefghijk", "https://m.youtube.com/shorts/abcdefghijk", "youtube.com")
        rewrite("instagram://reel/AaBb_123", "https://www.instagram.com/reel/AaBb_123/", "instagram.com")
        block("instagram://media?id=123", "instagram.com")
        block("instagram://reel/123456", "instagram.com")
        rewrite("tiktok://video/123?username=user.name", "https://www.tiktok.com/@user.name/video/123", "tiktok.com")
        block("snssdk1233://aweme/detail/123", "tiktok.com")
    }

    @Test fun intentFallbackValidatesDestinationAndPackage() {
        rewrite("intent://fullscreen_video/123#Intent;scheme=fb;package=com.facebook.katana;end",
            "https://www.facebook.com/watch/?v=123")
        rewrite("intent://unused#Intent;package=com.zhiliaoapp.musically;S.browser_fallback_url=https%3A%2F%2Fwww.tiktok.com%2F%40u%2Fvideo%2F123;end",
            "https://www.tiktok.com/@u/video/123", "www.tiktok.com")
        rewrite("intent://unused#Intent;package=com.example;S.browser_fallback_url=https%3A%2F%2Fexample.org%2Fpage;end",
            "https://example.org/page", "example.org")
        block("intent://unused#Intent;package=com.facebook.katana;S.browser_fallback_url=https%3A%2F%2Ffacebook.com.evil.org%2Fz;end")
        block("intent://unused#Intent;package=com.facebook.katana;S.browser_fallback_url=https%3A%2F%2Fwww.facebook.com%40evil.org%2Fz;end")
        block("intent://unused#Intent;S.browser_fallback_url=javascript%3Aalert%281%29;end")
        block("intent://fullscreen_video/123#Intent;scheme=fb;package=com.instagram.android;end")
        block("intent://fullscreen_video/123#Intent;scheme=fb;scheme=https;end")
        block("intent://#Intent;end")
        block("intent://fullscreen_video/123#Intent;scheme=fb;package=com.facebook.katana;end","evil.org")
    }

    @Test fun unsafeSchemesAndFramesDoNotLaunchApps() {
        listOf("javascript:alert(1)", "file:///sdcard/test", "content://test/a", "tel:123",
            "mailto:a@example.org", "market://details?id=x", "unknown://test",
            "fb://fullscreen_video/123\n", "fb://fullscreen_video/%2F123").forEach { block(it, explicit = true) }
        assertTrue(LinkRouter.allowedFrameScheme("blob"))
        assertTrue(LinkRouter.allowedFrameScheme("data"))
        assertFalse(LinkRouter.allowedFrameScheme("intent"))
        assertFalse(LinkRouter.allowedFrameScheme("fb"))
    }

    @Test fun boundedGuardExpiresAndResetsPerNavigation() {
        val g = LinkRewriteGuard()
        assertTrue(g.allow("a",100))
        assertFalse(g.allow("a",200))
        assertTrue(g.allow("b",300))
        assertTrue(g.allow("c",400))
        assertFalse(g.allow("d",500))
        assertTrue(g.allow("d",20_100))
        g.reset()
        assertTrue(g.allow("d",20_101))
    }
}
