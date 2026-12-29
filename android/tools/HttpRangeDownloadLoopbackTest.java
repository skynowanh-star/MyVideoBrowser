package com.phuc.kinox;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.sun.net.httpserver.*;

/** Pure JVM fixture: synthetic bytes and loopback only; no real media/site. */
public class HttpRangeDownloadLoopbackTest {
    private static HttpRangeDownload.Control allowed() { return new HttpRangeDownload.Control() {
        public boolean active() { return true; }
        public boolean allowParallel() { return true; }
    }; }
    private static long download(String url, File f, int workers, HttpRangeDownload.Control c) throws IOException {
        AtomicLong received = new AtomicLong();
        HttpRangeDownload.download(url, Collections.emptyMap(), f, workers, c, new HttpRangeDownload.Progress() {
            public void update(long saved,long total) {}
            public void transferred(long n) { received.addAndGet(n); }
        });
        return received.get();
    }

    @Test public void exactBytesFallbackAndResume() throws Exception {
        byte[] data = new byte[17 * 1024 * 1024 + 123];
        new Random(42).nextBytes(data);
        data[4]='f'; data[5]='t'; data[6]='y'; data[7]='p';
        AtomicInteger segments = new AtomicInteger(), active = new AtomicInteger(), peak = new AtomicInteger();
        AtomicInteger ignored = new AtomicInteger(), changedFull = new AtomicInteger(), weakFull = new AtomicInteger();
        AtomicInteger firstResume = new AtomicInteger();
        AtomicBoolean failResume = new AtomicBoolean(true);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", x -> {
            String path = x.getRequestURI().getPath(), range = x.getRequestHeaders().getFirst("Range");
            String etag = x.getRequestHeaders().getFirst("If-Range");
            int a=0, b=data.length-1, status=200;
            if (path.equals("/ignore")) ignored.incrementAndGet();
            else if (range != null) {
                String[] p=range.substring(6).split("-", -1);
                a=Integer.parseInt(p[0]); b=Math.min(b,Integer.parseInt(p[1])); status=206;
                if (path.equals("/changed") && etag!=null) { a=0; b=data.length-1; status=200; }
                if (path.equals("/resume") && etag!=null) {
                    if (a==0) firstResume.incrementAndGet();
                    if (a>=HttpRangeDownload.CHUNK && failResume.get()) { x.sendResponseHeaders(503,-1); x.close(); return; }
                }
            }
            if (path.equals("/changed") && range==null) changedFull.incrementAndGet();
            if (path.equals("/weak") && range==null) weakFull.incrementAndGet();
            x.getResponseHeaders().add("Content-Type", "video/mp4");
            x.getResponseHeaders().add("ETag", path.equals("/weak") ? "W/\"weak\"" :
                path.equals("/changed") && etag!=null ? "\"v2\"" : "\"v1\"");
            if (status==206) x.getResponseHeaders().add("Content-Range", "bytes "+a+"-"+b+"/"+data.length);
            boolean worker = path.equals("/normal") && etag != null;
            if (worker) { segments.incrementAndGet(); peak.accumulateAndGet(active.incrementAndGet(), Math::max); }
            try {
                x.sendResponseHeaders(status, b-a+1);
                try (OutputStream output = x.getResponseBody()) { output.write(data, a, b-a+1); }
            } catch (IOException ignoredWrite) { } finally {
                if (worker) active.decrementAndGet();
                x.close();
            }
        });
        server.start();
        File dir = Files.createTempDirectory("kinox-range-test").toFile();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            File a = new File(dir,"range.mp4"); assertEquals(data.length + 512L, download(base+"/normal",a,3,allowed()));
            assertArrayEquals(data, Files.readAllBytes(a.toPath()));
            assertEquals(3, segments.get()); assertTrue(peak.get() <= 3);
            File b = new File(dir,"ignore.mp4"); assertEquals(data.length, download(base+"/ignore",b,3,allowed()));
            assertArrayEquals(data, Files.readAllBytes(b.toPath())); assertEquals(1, ignored.get());
            File c = new File(dir,"change.mp4"); download(base+"/changed",c,3,allowed());
            assertArrayEquals(data, Files.readAllBytes(c.toPath())); assertEquals(1, changedFull.get());
            File e = new File(dir,"weak.mp4"); download(base+"/weak",e,3,allowed());
            assertArrayEquals(data, Files.readAllBytes(e.toPath())); assertEquals(1, weakFull.get());
            AtomicInteger calls = new AtomicInteger();
            HttpRangeDownload.Control oneAfterProbe = new HttpRangeDownload.Control() {
                public boolean active() { return true; }
                public boolean allowParallel() { return calls.incrementAndGet()==1; }
            };
            File d = new File(dir,"resume.mp4");
            try { download(base+"/resume",d,2,oneAfterProbe); fail("Expected HTTP 503"); } catch (IOException expected) {}
            assertFalse(d.exists()); assertTrue(new File(d+".range").exists()); assertEquals(1,firstResume.get());
            failResume.set(false);
            assertEquals(data.length - HttpRangeDownload.CHUNK + 512L, download(base+"/resume",d,1,allowed()));
            assertArrayEquals(data, Files.readAllBytes(d.toPath()));
            assertEquals(1,firstResume.get()); assertFalse(new File(d+".range").exists());
        } finally {
            server.stop(0); executor.shutdownNow();
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            dir.delete();
        }
    }
}
