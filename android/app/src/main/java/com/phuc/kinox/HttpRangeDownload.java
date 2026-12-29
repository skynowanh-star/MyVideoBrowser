package com.phuc.kinox;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/**
 * User-requested media only. Accelerate large downloads on capable links with
 * a strictly validated strong-ETag range representation; otherwise use one GET.
 * Partial data is never exposed as a playable file.
 */
final class HttpRangeDownload {
    static final long CHUNK = 8L * 1024 * 1024;
    static final long MIN_PARALLEL = 16L * 1024 * 1024;
    static final int MAX_CHUNKS = 16384;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> CROSS_ORIGIN_SAFE = new HashSet<>(Arrays.asList("user-agent", "accept", "accept-language", "referer", "origin"));
    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList("range", "if-range", "if-none-match", "if-match", "if-modified-since", "if-unmodified-since", "accept-encoding", "content-length", "host", "connection", "transfer-encoding"));

    interface Control {
        boolean active();
        boolean allowParallel();
    }
    interface Progress {
        void update(long bytes, long total);
        default void transferred(long payloadBytes) {}
    }

    static final class Range {
        final long start, end, total;
        Range(long start, long end, long total) { this.start = start; this.end = end; this.total = total; }
        long length() { return end - start + 1; }
    }

    static Range parseRange(String value) {
        if (value == null) return null;
        Matcher m = CONTENT_RANGE.matcher(value.trim());
        if (!m.matches()) return null;
        try {
            long s = Long.parseLong(m.group(1)), e = Long.parseLong(m.group(2)), t = Long.parseLong(m.group(3));
            return s <= e && e < t ? new Range(s, e, t) : null;
        } catch (NumberFormatException e) { return null; }
    }

    static boolean strongEtag(String etag) {
        if (etag == null || etag.length() < 2 || etag.length() > 512 ||
                etag.charAt(0) != '"' || etag.charAt(etag.length() - 1) != '"') return false;
        for (int i = 1; i < etag.length() - 1; i++) {
            char c = etag.charAt(i);
            if (!(c == 0x21 || (c >= 0x23 && c <= 0x7e) || (c >= 0x80 && c <= 0xff)))
                return false;
        }
        return true;
    }

    static boolean matchesRange(String value, long start, long end, long total) {
        Range parsed = parseRange(value);
        return parsed != null && parsed.start == start && parsed.end == end && parsed.total == total;
    }

    private static boolean identity(HttpURLConnection c) {
        String encoding = c.getHeaderField("Content-Encoding");
        return encoding == null || encoding.isEmpty() || "identity".equalsIgnoreCase(encoding);
    }

    private static boolean sameOrigin(URL a, URL b) {
        int p = a.getPort() >= 0 ? a.getPort() : a.getDefaultPort();
        int q = b.getPort() >= 0 ? b.getPort() : b.getDefaultPort();
        return a.getProtocol().equalsIgnoreCase(b.getProtocol()) && a.getHost().equalsIgnoreCase(b.getHost()) && p == q;
    }

    static Map<String, String> requestHeaders(URL root, URL target, Map<String, String> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> kv : headers.entrySet()) {
            if (kv.getKey() == null || kv.getValue() == null || kv.getValue().trim().isEmpty()) continue;
            String key = kv.getKey().toLowerCase(Locale.ROOT);
            if (RESERVED.contains(key) || (!sameOrigin(root, target) && !CROSS_ORIGIN_SAFE.contains(key))) continue;
            result.put(kv.getKey(), kv.getValue());
        }
        return result;
    }

    private static void check(Control control) throws InterruptedIOException {
        if (!control.active() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Download cancelled");
    }

    private static HttpURLConnection open(URL root, Map<String, String> headers, String range, String etag, Control control) throws IOException {
        URL target = root;
        for (int redirects = 0; redirects <= 5; redirects++) {
            check(control);
            if (!("http".equalsIgnoreCase(target.getProtocol()) || "https".equalsIgnoreCase(target.getProtocol()))
                    || target.getHost().isEmpty() || target.getUserInfo() != null)
                throw new IOException("Invalid download route");
            HttpURLConnection c = (HttpURLConnection) target.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setRequestMethod("GET");
            try {
                Map<String, String> safe = requestHeaders(root, target, headers);
                boolean userAgent = false;
                for (Map.Entry<String, String> kv : safe.entrySet()) {
                    c.setRequestProperty(kv.getKey(), kv.getValue());
                    userAgent |= "User-Agent".equalsIgnoreCase(kv.getKey());
                }
                if (!userAgent) c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) KinoX");
                c.setRequestProperty("Accept-Encoding", "identity");
                if (range != null) c.setRequestProperty("Range", range);
                if (etag != null) c.setRequestProperty("If-Range", etag);
                int status = c.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = c.getHeaderField("Location");
                    if (location == null || redirects == 5) throw new IOException("Download redirect unavailable");
                    URL next = new URL(target, location);
                    if ("https".equalsIgnoreCase(target.getProtocol()) && !"https".equalsIgnoreCase(next.getProtocol()))
                        throw new IOException("Insecure redirect");
                    c.disconnect();
                    target = next;
                    continue;
                }
                return c;
            } catch (IOException | RuntimeException e) {
                c.disconnect();
                throw e;
            }
        }
        throw new IOException("Download redirect limit");
    }

    private static boolean mediaResponse(HttpURLConnection c) {
        String type = c.getContentType();
        return identity(c) && (type == null || !type.toLowerCase(Locale.ROOT).contains("html"));
    }

    private static boolean mediaPrefix(byte[] b) {
        boolean mp4 = b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
        boolean webm = b.length >= 4 && b[0] == 0x1a && b[1] == 0x45 && b[2] == (byte) 0xdf && b[3] == (byte) 0xa3;
        return mp4 || webm;
    }

    private static String digest(URL url) throws IOException {
        try {
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(url.toExternalForm().getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : sha) out.append(String.format(Locale.ROOT, "%02x", b & 255));
            return out.toString();
        } catch (Exception e) { throw new IOException("Download identity unavailable", e); }
    }

    private static final class UnsupportedRange extends IOException {
        UnsupportedRange() { super("Range representation changed or unsupported"); }
    }
    private static final class HttpFailure extends IOException {
        HttpFailure(int status) { super("HTTP download error " + status); }
    }
    private static final class Identity {
        final String etag, target;
        final long total;
        Identity(String etag, String target, long total) { this.etag = etag; this.target = target; this.total = total; }
    }

    private static int count(long total) {
        return (int) (total / CHUNK + (total % CHUNK == 0 ? 0 : 1));
    }

    private static File part(File out) { return new File(out.getPath() + ".part"); }
    private static File metadata(File out) { return new File(out.getPath() + ".range"); }
    private static File metadataTmp(File out) { return new File(out.getPath() + ".range.tmp"); }

    static void removePartial(File out) {
        part(out).delete(); metadata(out).delete(); metadataTmp(out).delete();
    }

    private static void replace(File from, File to) throws IOException {
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }

    private static final class State {
        final File output;
        final Identity identity;
        final BitSet completed;
        final AtomicLong written;
        State(File output, Identity identity, BitSet completed) {
            this.output = output; this.identity = identity; this.completed = completed;
            long bytes = 0;
            for (int i = completed.nextSetBit(0); i >= 0; i = completed.nextSetBit(i + 1))
                bytes += Math.min(CHUNK, identity.total - i * CHUNK);
            written = new AtomicLong(bytes);
        }

        synchronized boolean has(int index) { return completed.get(index); }
        synchronized void mark(int index) throws IOException {
            completed.set(index);
            save();
        }
        synchronized void save() throws IOException {
            Properties props = new Properties();
            props.setProperty("etag", identity.etag);
            props.setProperty("target", identity.target);
            props.setProperty("total", Long.toString(identity.total));
            props.setProperty("chunk", Long.toString(CHUNK));
            props.setProperty("completed", Base64.getEncoder().encodeToString(completed.toByteArray()));
            try (FileOutputStream out = new FileOutputStream(metadataTmp(output))) {
                props.store(out, null);
                out.getFD().sync();
            }
            replace(metadataTmp(output), metadata(output));
        }
        synchronized boolean all() { return completed.cardinality() == count(identity.total); }
    }

    private static State resume(File out, Identity identity) throws IOException {
        BitSet complete = new BitSet();
        if (part(out).isFile() && metadata(out).isFile()) {
            try (FileInputStream input = new FileInputStream(metadata(out))) {
                Properties p = new Properties(); p.load(input);
                if (identity.etag.equals(p.getProperty("etag")) && identity.target.equals(p.getProperty("target")) &&
                    identity.total == Long.parseLong(p.getProperty("total", "0")) && CHUNK == Long.parseLong(p.getProperty("chunk", "0")) &&
                    part(out).length() == identity.total) {
                    BitSet bits = BitSet.valueOf(Base64.getDecoder().decode(p.getProperty("completed", "")));
                    if (bits.length() <= count(identity.total)) complete = bits;
                }
            } catch (Exception ignored) { complete.clear(); }
        }
        if (complete.isEmpty()) {
            removePartial(out);
            try (RandomAccessFile f = new RandomAccessFile(part(out), "rw")) { f.setLength(identity.total); }
        }
        State state = new State(out, identity, complete);
        // A sparse partial file can have the final length before the disk is filled.
        long missing = identity.total - state.written.get();
        File dir = out.getParentFile();
        if (dir != null && dir.getUsableSpace() > 0 && dir.getUsableSpace() < missing)
            throw new IOException("Not enough space");
        state.save();
        return state;
    }

    static void download(String rawUrl, Map<String, String> headers, File output, int requestedWorkers,
                         Control control, Progress progress) throws IOException {
        URL root = new URL(rawUrl);
        File parent = output.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) throw new IOException("Download folder unavailable");
        if ((requestedWorkers > 1 && control.allowParallel()) || (part(output).isFile() && metadata(output).isFile())) {
            HttpURLConnection probe = open(root, headers, "bytes=0-511", null, control);
            try {
                int code = probe.getResponseCode();
                // Reuse an ignored Range's full response; do not redownload its first bytes.
                if (code == 200) { sequential(probe, output, control, progress); return; }
                if (code != 206 && code != 416) throw new HttpFailure(code);
                Range r = parseRange(probe.getHeaderField("Content-Range"));
                String etag = probe.getHeaderField("ETag");
                if (code == 206 && r != null && r.start == 0 && r.end == Math.min(511L, r.total - 1)
                    && r.total >= MIN_PARALLEL && r.total <= MAX_CHUNKS * CHUNK &&
                    strongEtag(etag) && mediaResponse(probe) &&
                    (probe.getContentLengthLong() < 0 || probe.getContentLengthLong() == r.length())) {
                    byte[] prefix = new byte[(int) r.length()];
                    try (InputStream input = probe.getInputStream()) {
                        int pos = 0; while (pos < prefix.length) {
                            check(control);
                            int n = input.read(prefix, pos, prefix.length - pos);
                            if (n < 0) throw new EOFException("Truncated range probe");
                            pos += n; progress.transferred(n);
                        }
                        if (input.read() != -1) throw new UnsupportedRange();
                    }
                    if (mediaPrefix(prefix)) {
                        Identity identity = new Identity(etag, digest(probe.getURL()), r.total);
                        probe.disconnect(); probe = null;
                        try {
                            segmented(root, headers, output, identity, requestedWorkers, control, progress);
                            return;
                        } catch (UnsupportedRange ignored) {
                            // A server stopped honoring range/identity. Discard all partial chunks.
                            removePartial(output);
                        }
                    }
                }
            } catch (UnsupportedRange ignored) {
                removePartial(output);
            } finally { if (probe != null) probe.disconnect(); }
        }
        check(control);
        HttpURLConnection c = open(root, headers, null, null, control);
        try { sequential(c, output, control, progress); } finally { c.disconnect(); }
    }

    private static void sequential(HttpURLConnection c, File out, Control control, Progress progress) throws IOException {
        if (c.getResponseCode() != 200) throw new HttpFailure(c.getResponseCode());
        if (!mediaResponse(c)) throw new IOException("Invalid media response");
        removePartial(out);
        long total = c.getContentLengthLong(), done = 0;
        progress.update(0, total);
        try (InputStream in = c.getInputStream(); FileOutputStream output = new FileOutputStream(part(out))) {
            byte[] buffer = new byte[128 * 1024];
            for (;;) {
                check(control);
                int n = in.read(buffer);
                if (n < 0) break;
                if (n == 0) continue;
                if (!control.active()) throw new InterruptedIOException("Download cancelled");
                if (total >= 0 && n > total - done) throw new IOException("Unexpected media length");
                progress.transferred(n);
                output.write(buffer, 0, n);
                done += n; progress.update(done, total);
            }
            if (done == 0 || (total >= 0 && done != total)) throw new EOFException("Incomplete media");
            output.getFD().sync();
        } catch (IOException e) { removePartial(out); throw e; }
        check(control);
        replace(part(out), out);
        progress.update(done, total);
    }

    private static void segmented(URL root, Map<String, String> headers, File out, Identity identity,
                                  int requestedWorkers, Control control, Progress progress) throws IOException {
        State state = resume(out, identity);
        progress.update(state.written.get(), identity.total);
        int workers = control.allowParallel() ? Math.max(1, Math.min(3, requestedWorkers)) : 1;
        AtomicInteger next = new AtomicInteger();
        AtomicReference<IOException> failure = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        ArrayList<Future<?>> futures = new ArrayList<>();
        try {
            for (int w = 0; w < workers; w++) {
                final int worker = w;
                futures.add(pool.submit(() -> {
                    try {
                        for (;;) {
                            check(control);
                            if (failure.get() != null || (worker > 0 && !control.allowParallel())) return;
                            int i = next.getAndIncrement();
                            if (i >= count(identity.total)) return;
                            if (state.has(i)) continue;
                            chunkWithRetry(root, headers, state, i, control, failure, progress);
                            check(control);
                            synchronized (state) {
                                state.mark(i);
                                long bytes = Math.min(CHUNK, identity.total - i * CHUNK);
                                progress.update(state.written.addAndGet(bytes), identity.total);
                            }
                        }
                    } catch (IOException e) { failure.compareAndSet(null, e); }
                }));
            }
            boolean interrupted = false;
            for (Future<?> future : futures) {
                for (;;) {
                    try { future.get(); break; }
                    catch (InterruptedException e) {
                        interrupted = true;
                        failure.compareAndSet(null, new InterruptedIOException("Download cancelled"));
                    } catch (ExecutionException e) {
                        failure.compareAndSet(null, new IOException("Download worker failed", e.getCause()));
                        break;
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        } finally { pool.shutdown(); }
        if (failure.get() != null) throw failure.get();
        check(control);
        if (!state.all()) throw new IOException("Incomplete range download");
        replace(part(out), out);
        metadata(out).delete(); metadataTmp(out).delete();
        progress.update(identity.total, identity.total);
    }

    private static void chunkWithRetry(URL root, Map<String, String> headers, State state, int i,
                                       Control control, AtomicReference<IOException> failure, Progress progress) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try { chunk(root, headers, state, i, control, failure, progress); return; }
            catch (UnsupportedRange | HttpFailure e) { throw e; }
            catch (IOException e) {
                check(control);
                if (failure.get() != null || attempt >= 1) throw e;
                try { Thread.sleep(400); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); throw new InterruptedIOException("Download cancelled");
                }
            }
        }
    }

    private static void chunk(URL root, Map<String, String> headers, State state, int i,
                              Control control, AtomicReference<IOException> failure, Progress progress) throws IOException {
        Identity id = state.identity;
        long start = i * CHUNK, end = Math.min(id.total - 1, start + CHUNK - 1), expected = end - start + 1;
        HttpURLConnection c = open(root, headers, "bytes=" + start + "-" + end, id.etag, control);
        boolean complete = false;
        try {
            int code = c.getResponseCode();
            if (code == 200 || code == 416) throw new UnsupportedRange();
            if (code != 206) throw new HttpFailure(code);
            if (!mediaResponse(c) || !id.etag.equals(c.getHeaderField("ETag")) ||
                !id.target.equals(digest(c.getURL())) ||
                !matchesRange(c.getHeaderField("Content-Range"), start, end, id.total) ||
                (c.getContentLengthLong() >= 0 && expected != c.getContentLengthLong()))
                throw new UnsupportedRange();
            try (InputStream input = c.getInputStream(); RandomAccessFile f = new RandomAccessFile(part(state.output), "rw")) {
                f.seek(start);
                byte[] buffer = new byte[128 * 1024];
                long left = expected;
                while (left > 0) {
                    check(control);
                    if (failure.get() != null) throw new IOException("Download peer stopped");
                    int n = input.read(buffer, 0, (int) Math.min((long) buffer.length, left));
                    if (n < 0) throw new EOFException("Truncated range");
                    if (n == 0) continue;
                    progress.transferred(n); f.write(buffer, 0, n); left -= n;
                }
                if (input.read() != -1) throw new UnsupportedRange();
                f.getFD().sync();
            }
            complete = true;
        } finally {
            // A fully consumed and closed response is eligible for the platform
            // HTTP keep-alive pool; abort incomplete or invalid responses.
            if (!complete) c.disconnect();
        }
    }
}
