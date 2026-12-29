package com.phuc.kinox;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.net.*;
import java.util.*;

/** Protocol checks run in normal Android JVM unit tests. */
public class HttpRangeDownloadTest {
    @Test public void strictRangeAndCredentialScope() throws Exception {
        assertNotNull(HttpRangeDownload.parseRange("bytes 0-511/1000"));
        assertNull(HttpRangeDownload.parseRange("bytes 3-2/10"));
        assertNull(HttpRangeDownload.parseRange("bytes 3-10/10"));
        assertNull(HttpRangeDownload.parseRange("bytes 0-1/*"));
        assertNull(HttpRangeDownload.parseRange("bytes 9223372036854775808-9223372036854775809/100"));
        assertFalse(HttpRangeDownload.strongEtag("W/\"weak\""));
        assertTrue(HttpRangeDownload.strongEtag("\"v1\""));
        assertFalse(HttpRangeDownload.matchesRange("bytes 1-2/10", 0, 1, 10));
        Map<String,String> h = new HashMap<>();
        h.put("Cookie", "test"); h.put("Authorization", "test"); h.put("X-Token", "test");
        h.put("User-Agent", "test"); h.put("Range", "bytes=0-1"); h.put("If-None-Match", "\"old\"");
        assertEquals(Collections.singletonMap("User-Agent", "test"),
            HttpRangeDownload.requestHeaders(new URL("https://example.test/a"), new URL("https://other.test/a"), h));
        assertEquals(4, HttpRangeDownload.requestHeaders(
            new URL("https://example.test/a"), new URL("https://example.test:443/b"), h).size());
    }

}
