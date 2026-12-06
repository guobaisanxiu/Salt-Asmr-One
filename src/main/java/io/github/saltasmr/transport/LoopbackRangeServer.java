/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: the reference disk cache, video/MPV mode, Apple Music
 * decoded-PCM source and pinned Kugou transport were removed. See docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.transport;

import io.github.saltasmr.net.RequestScope;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Private pull-only range transport on {@code 127.0.0.1}, implemented with {@code java.base}.
 *
 * <p>The host native decoder talks plain HTTP to a random loopback port with a random
 * 32-byte token path. Only the fixed {@link MediaLease} supplies upstream credentials; client
 * HTTP headers are never forwarded. This server never proxies arbitrary targets.</p>
 */
public final class LoopbackRangeServer implements AutoCloseable {
    /** Test/harness seam: production always opens the upstream URL itself. */
    @FunctionalInterface
    public interface ConnectionOpener {
        HttpURLConnection open(URI uri) throws IOException;
    }

    /** Longest lease lifetime accepted by the transport. */
    public static final Duration MAX_LEASE_LIFETIME = Duration.ofHours(12);
    private static final Pattern TOKEN_PATH = Pattern.compile("/media/[0-9a-f]{64}");
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private static final int TIMEOUT_MILLIS = 8000;
    private static final int CONNECT_TIMEOUT_MILLIS = 5000;
    private static final int REQUEST_DEADLINE_SECONDS = 12;
    private static final int MAX_LEASES = 10000;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_HEADER_BUDGET = 16 * 1024;
    private static final int COPY_BUFFER = 16 * 1024;

    private final ServerSocket listener;
    private final Thread acceptThread;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor deadlines;
    private final Clock clock;
    private final ConnectionOpener opener;
    private final UpstreamProxy upstreamProxy;
    private final MediaDiskCache cache;
    private final BooleanSupplier authorized;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Entry> leases = new ConcurrentHashMap<>();
    private final Set<Request> requests = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Consumer<URI> onRevoke = uri -> { };

    private static final class Entry {
        final MediaLease lease;
        final AtomicBoolean revoked = new AtomicBoolean();
        final Object lengthLock = new Object();
        volatile long length;
        Entry(MediaLease lease) {
            this.lease = lease;
            this.length = lease.contentLength();
        }
        long length() { return length; }
    }

    private static final class Request implements AutoCloseable {
        final Socket socket;
        volatile Entry entry;
        volatile HttpURLConnection upstream;
        boolean replied;
        private boolean closed;
        Request(Socket socket) { this.socket = socket; }
        synchronized void attach(HttpURLConnection connection) throws IOException {
            if (closed) {
                RequestScope.cancelConnection(connection);
                throw new IOException("Request cancelled");
            }
            upstream = connection;
        }
        void detach(HttpURLConnection connection) {
            boolean release;
            synchronized (this) {
                release = upstream == connection;
                if (release) upstream = null;
            }
            if (release) connection.disconnect();
        }
        synchronized void check() throws IOException {
            if (closed) throw new IOException("Request cancelled");
        }
        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) { }
            }
            HttpURLConnection connection = upstream;
            upstream = null;
            if (connection != null) RequestScope.cancelConnection(connection);
        }
    }

    public LoopbackRangeServer(BooleanSupplier authorized) throws IOException {
        this(Clock.systemUTC(), authorized, UpstreamProxy.fromSystemProperties(), null, null, 0);
    }

    /** Production constructor with an explicit proxy policy injected by the plugin. */
    public LoopbackRangeServer(BooleanSupplier authorized, UpstreamProxy upstreamProxy) throws IOException {
        this(Clock.systemUTC(), authorized, upstreamProxy, null, null, 0);
    }

    /**
     * Production constructor with a caller-owned audio cache root (e.g.
     * {@code <plugin-data>/audio-cache}); {@code cacheLimitBytes == 0} disables caching.
     */
    public LoopbackRangeServer(BooleanSupplier authorized, UpstreamProxy upstreamProxy,
                               Path cacheDir, long cacheLimitBytes) throws IOException {
        this(Clock.systemUTC(), authorized, upstreamProxy, null, cacheDir, cacheLimitBytes);
    }

    /** Explicit harness constructor; production code uses the proxy-aware constructors. */
    public LoopbackRangeServer(BooleanSupplier authorized, ConnectionOpener opener) throws IOException {
        this(Clock.systemUTC(), authorized, UpstreamProxy.DIRECT, opener, null, 0);
    }

    /** Harness constructor with an audio cache root, used by the offline cache probe. */
    public LoopbackRangeServer(BooleanSupplier authorized, ConnectionOpener opener,
                               Path cacheDir, long cacheLimitBytes) throws IOException {
        this(Clock.systemUTC(), authorized, UpstreamProxy.DIRECT, opener, cacheDir, cacheLimitBytes);
    }

    /** Explicit harness constructor that also fixes the expiry clock. */
    public LoopbackRangeServer(Clock clock, BooleanSupplier authorized, ConnectionOpener opener) throws IOException {
        this(clock, authorized, UpstreamProxy.DIRECT, opener, null, 0);
    }

    private LoopbackRangeServer(Clock clock, BooleanSupplier authorized, UpstreamProxy upstreamProxy,
                                ConnectionOpener opener, Path cacheDir, long cacheLimitBytes) throws IOException {
        this.clock = Objects.requireNonNull(clock);
        this.authorized = Objects.requireNonNull(authorized);
        this.upstreamProxy = Objects.requireNonNull(upstreamProxy);
        this.opener = opener;
        this.cache = cacheDir == null ? null : new MediaDiskCache(cacheDir, cacheLimitBytes);
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
                runnable -> daemon(runnable, "saltasmr-range-worker"));
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
                runnable -> daemon(runnable, "saltasmr-range-deadline"));
        timer.setRemoveOnCancelPolicy(true);
        deadlines = timer;
        deadlines.scheduleWithFixedDelay(this::expire, 1, 1, TimeUnit.SECONDS);
        acceptThread = daemon(this::accept, "saltasmr-range-listener");
        acceptThread.start();
    }

    public Instant now() {
        return clock.instant();
    }

    public int port() {
        return listener.getLocalPort();
    }

    /** Bytes currently retained in the caller-owned media cache (0 when caching is off). */
    public long cacheBytes() {
        MediaDiskCache current = cache;
        return current == null ? 0 : current.usedBytes();
    }

    /** Configured media cache budget in bytes (0 = disabled for new writes). */
    public long cacheLimitBytes() {
        MediaDiskCache current = cache;
        return current == null ? 0 : current.limitBytes();
    }

    /**
     * Changes the media cache budget immediately (0 disables new writes). Only effective when the
     * server was created with a cache directory; otherwise this is a no-op.
     */
    public void setCacheLimit(long bytes) {
        MediaDiskCache current = cache;
        if (current == null) return;
        current.setLimit(bytes);
    }

    /** Empties the media cache index immediately and deletes owned cache files asynchronously. */
    public void clearCache() {
        MediaDiskCache current = cache;
        if (current != null) current.clear();
    }

    /** Cached cover/preview image (shared budget with ranged audio), or null. */
    public byte[] cacheImage(String key) {
        MediaDiskCache current = cache;
        return current == null ? null : current.getImage(key);
    }

    /** Stores a cover/preview image in the shared media cache; failures are ignored. */
    public void putCacheImage(String key, byte[] data) {
        MediaDiskCache current = cache;
        if (current == null || data == null) return;
        try {
            current.putImage(key, data);
        } catch (RuntimeException cacheFailure) {
            // Best effort: cache failures never affect playback/UI.
        }
    }

    /** Fast notification when a lease is revoked or expires; observers must not block. */
    public void onRevoke(Consumer<URI> observer) {
        onRevoke = Objects.requireNonNull(observer);
    }

    /** Registers a fixed lease and returns its random loopback URL. */
    public synchronized URI register(MediaLease lease) {
        Objects.requireNonNull(lease, "lease");
        if (closed.get()) throw new IllegalStateException("Transport stopped");
        if (!permitted()) throw new SecurityException("Transport permission revoked");
        Instant now = clock.instant();
        Duration lifetime = Duration.between(now, lease.expiresAt());
        if (lifetime.isNegative() || lifetime.isZero() || lifetime.compareTo(MAX_LEASE_LIFETIME) > 0) {
            throw new IllegalArgumentException("Lease lifetime outside transport policy");
        }
        expire();
        if (leases.size() >= MAX_LEASES) throw new IllegalStateException("Too many active media leases");
        byte[] bytes = new byte[32];
        String token;
        do {
            random.nextBytes(bytes);
            token = HexFormat.of().formatHex(bytes);
        } while (leases.putIfAbsent(token, new Entry(lease)) != null);
        return URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/media/" + token);
    }

    public synchronized void revoke(URI localUri) {
        if (!isOwnUri(localUri)) return;
        String token = localUri.getRawPath().substring("/media/".length());
        Entry entry = leases.get(token);
        if (entry != null) revoke(token, entry);
    }

    public boolean isAvailable(URI uri) {
        if (uri == null || !isOwnUri(uri)) return false;
        Entry entry = leases.get(uri.getRawPath().substring("/media/".length()));
        return entry != null && valid(entry);
    }

    private boolean isOwnUri(URI uri) {
        return uri != null && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
                && uri.getPort() == listener.getLocalPort() && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null && uri.getRawFragment() == null
                && uri.getRawPath() != null && TOKEN_PATH.matcher(uri.getRawPath()).matches();
    }

    private void revoke(String token, Entry entry) {
        if (!entry.revoked.compareAndSet(false, true)) return;
        try {
            onRevoke.accept(URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/media/" + token));
        } finally {
            leases.remove(token, entry);
            requests.forEach(request -> {
                if (request.entry == entry) request.close();
            });
        }
    }

    private void expire() {
        leases.forEach((token, entry) -> {
            if (!valid(entry)) revoke(token, entry);
        });
    }

    private boolean valid(Entry entry) {
        return !closed.get() && !entry.revoked.get() && permitted()
                && clock.instant().isBefore(entry.lease.expiresAt());
    }

    private boolean permitted() {
        try {
            return authorized.getAsBoolean();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private void ensureValid(Entry entry) throws IOException {
        if (!valid(entry)) throw new IOException("Media lease expired or revoked");
    }

    private void accept() {
        while (!closed.get()) {
            try {
                Request request = new Request(listener.accept());
                requests.add(request);
                if (closed.get()) {
                    request.close();
                    requests.remove(request);
                    break;
                }
                request.socket.setSoTimeout(TIMEOUT_MILLIS);
                ScheduledFuture<?> deadline = null;
                try {
                    deadline = deadlines.schedule(request::close, REQUEST_DEADLINE_SECONDS, TimeUnit.SECONDS);
                    ScheduledFuture<?> timeout = deadline;
                    workers.execute(() -> {
                        try {
                            serve(request);
                        } finally {
                            request.close();
                            requests.remove(request);
                            if (timeout != null) timeout.cancel(false);
                        }
                    });
                } catch (RejectedExecutionException failure) {
                    if (deadline != null) deadline.cancel(false);
                    request.close();
                    requests.remove(request);
                }
            } catch (SocketException failure) {
                if (!closed.get()) close();
            } catch (IOException failure) {
                if (!closed.get()) close();
            }
        }
    }

    private void serve(Request request) {
        try {
            if (!request.socket.getInetAddress().isLoopbackAddress()) {
                reply(request, 403, Map.of());
                return;
            }
            InputStream input = new BufferedInputStream(request.socket.getInputStream());
            int[] budget = {0};
            String[] start = line(input, budget).split(" ", -1);
            if (start.length != 3 || !start[2].equals("HTTP/1.1")) {
                reply(request, 400, Map.of());
                return;
            }
            Map<String, String> headers = new HashMap<>();
            String next;
            while (!(next = line(input, budget)).isEmpty()) {
                int colon = next.indexOf(':');
                if (colon <= 0 || headers.size() >= 32) {
                    reply(request, 400, Map.of());
                    return;
                }
                String key = next.substring(0, colon).toLowerCase(Locale.ROOT);
                if (!key.matches("[a-z0-9-]+") || headers.putIfAbsent(key, next.substring(colon + 1).trim()) != null) {
                    reply(request, 400, Map.of());
                    return;
                }
            }
            if (!headers.getOrDefault("host", "").equals("127.0.0.1:" + listener.getLocalPort())
                    || headers.containsKey("origin") || headers.containsKey("transfer-encoding")
                    || headers.containsKey("expect") || !headers.getOrDefault("content-length", "0").equals("0")) {
                reply(request, 403, Map.of());
                return;
            }
            if (!start[0].equals("GET") && !start[0].equals("HEAD")) {
                reply(request, 405, Map.of("Allow", "GET, HEAD"));
                return;
            }
            if (!TOKEN_PATH.matcher(start[1]).matches()) {
                reply(request, 404, Map.of());
                return;
            }
            Entry entry = leases.get(start[1].substring("/media/".length()));
            request.entry = entry;
            if (entry == null || !valid(entry)) {
                reply(request, 404, Map.of());
                return;
            }
            long total = entry.length();
            if (total < 0) total = resolveLength(request, entry);
            if (start[0].equals("HEAD")) {
                reply(request, 200, Map.of("Content-Length", Long.toString(total), "Accept-Ranges", "bytes"));
                return;
            }
            String rangeHeader = headers.get("range");
            if (rangeHeader == null) {
                proxyWhole(request, entry, total);
                return;
            }
            ByteRange range;
            try {
                range = ByteRange.parse(rangeHeader, total);
            } catch (IllegalArgumentException failure) {
                reply(request, 416, Map.of("Content-Range", "bytes */" + total));
                return;
            }
            fetchRange(request, entry, range, total);
        } catch (IOException | IllegalArgumentException failure) {
            if (!request.replied) {
                try {
                    reply(request, request.entry == null ? 400 : 502, Map.of());
                } catch (IOException ignored) {
                    // Peer already gone.
                }
            }
        }
    }

    private long resolveLength(Request request, Entry entry) throws IOException {
        synchronized (entry.lengthLock) {
            if (entry.length() >= 0) return entry.length();
            ensureValid(entry);
            request.check();
            long length = probeLength(request, entry);
            if (length < 1) throw new IOException("Upstream media length unavailable");
            entry.length = length;
            return length;
        }
    }

    /** The native host probes with {@code Range: bytes=0-0} first, so length may stay lazy here. */
    private long probeLength(Request request, Entry entry) throws IOException {
        try (RequestScope scope = new RequestScope(() -> valid(entry), TIMEOUT_MILLIS)) {
            HttpURLConnection head = null;
            try {
                head = open(entry, "HEAD", null);
                scope.attach(head);
                int code = head.getResponseCode();
                if (code == 200) {
                    long declared = head.getContentLengthLong();
                    if (declared > 0) return declared;
                }
            } catch (IOException failure) {
                // Some media edges reject HEAD; fall through to a one-byte range GET.
            } finally {
                if (head != null) scope.release(head);
            }
            scope.check();
            HttpURLConnection probe = null;
            try {
                probe = open(entry, "GET", new ByteRange(0, 0));
                scope.attach(probe);
                int code = probe.getResponseCode();
                if (code != 206) return -1;
                long total = parseTotal(probe.getHeaderField("Content-Range"));
                try (InputStream input = probe.getInputStream()) {
                    if (input.read() < 0) return -1;
                }
                return total;
            } finally {
                if (probe != null) scope.release(probe);
            }
        }
    }

    private static long parseTotal(String contentRange) {
        if (contentRange == null || contentRange.length() > 80) return -1;
        Matcher matcher = CONTENT_RANGE.matcher(contentRange);
        if (!matcher.matches()) return -1;
        try {
            long total = Long.parseLong(matcher.group(3));
            return total > 0 ? total : -1;
        } catch (NumberFormatException failure) {
            return -1;
        }
    }

    private void fetchRange(Request request, Entry entry, ByteRange range, long total) throws IOException {
        String cacheKey = entry.lease.cacheKey();
        MediaDiskCache diskCache = cache;
        if (cacheKey != null && diskCache != null) {
            byte[] cached;
            try {
                cached = diskCache.get(cacheKey, range);
            } catch (RuntimeException cacheFailure) {
                cached = null; // Cache failures fall back to a direct upstream read.
            }
            if (cached != null) {
                ensureValid(entry);
                request.check();
                replyRange(request, range, total, cached);
                return;
            }
        }
        byte[] data = null;
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            ensureValid(entry);
            request.check();
            HttpURLConnection connection = open(entry, "GET", range);
            request.attach(connection);
            try {
                int code = connection.getResponseCode();
                ensureValid(entry);
                if (code != 206
                        || !range.contentHeader(total).equals(connection.getHeaderField("Content-Range"))
                        || connection.getContentLengthLong() != range.length()) {
                    throw new IOException("Invalid upstream range response");
                }
                String encoding = connection.getHeaderField("Content-Encoding");
                if (encoding != null && !encoding.equalsIgnoreCase("identity")) {
                    throw new IOException("Compressed media range rejected");
                }
                data = readExact(request, entry, connection.getInputStream(), Math.toIntExact(range.length()));
                last = null;
                break;
            } catch (IOException failure) {
                last = failure;
            } finally {
                request.detach(connection);
            }
        }
        if (data == null) {
            throw last == null ? new IOException("Incomplete media range") : last;
        }
        ensureValid(entry);
        request.check();
        replyRange(request, range, total, data);
        if (cacheKey != null && diskCache != null && valid(entry)) {
            try {
                diskCache.put(cacheKey, range, data);
            } catch (RuntimeException cacheFailure) {
                // Best effort: a cache write failure never affects the already served stream.
            }
        }
    }

    private void replyRange(Request request, ByteRange range, long total, byte[] data) throws IOException {
        reply(request, 206, Map.of(
                "Content-Length", Long.toString(range.length()),
                "Content-Range", range.contentHeader(total),
                "Accept-Ranges", "bytes"));
        request.socket.getOutputStream().write(data);
        request.socket.getOutputStream().flush();
    }

    private byte[] readExact(Request request, Entry entry, InputStream input, int length) throws IOException {
        try (InputStream body = input) {
            byte[] result = new byte[length];
            int offset = 0;
            while (offset < length) {
                ensureValid(entry);
                request.check();
                int read = body.read(result, offset, length - offset);
                if (read < 0) throw new IOException("Truncated media range");
                if (read == 0) continue;
                offset += read;
            }
            return result;
        }
    }

    /** Plain GET without a Range header: stream the whole upstream once, bounded by client lifetime. */
    private void proxyWhole(Request request, Entry entry, long total) throws IOException {
        HttpURLConnection connection = open(entry, "GET", null);
        request.attach(connection);
        try {
            int code = connection.getResponseCode();
            ensureValid(entry);
            if (code != 200) throw new IOException("Invalid upstream response");
            reply(request, 200, Map.of("Content-Length", Long.toString(total), "Accept-Ranges", "bytes"));
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[COPY_BUFFER];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    ensureValid(entry);
                    request.check();
                    if (read == 0) continue;
                    request.socket.getOutputStream().write(buffer, 0, read);
                }
                request.socket.getOutputStream().flush();
            }
        } finally {
            request.detach(connection);
        }
    }

    /**
     * Opens the fixed lease upstream, following only same-host HTTPS redirects. The lease headers
     * are the only request properties forwarded; client headers never reach the upstream.
     */
    private HttpURLConnection open(Entry entry, String method, ByteRange range) throws IOException {
        URI uri = entry.lease.upstream();
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            ensureValid(entry);
            MediaLease.requireTarget(uri);
            HttpURLConnection connection = opener != null ? opener.open(uri) : openUpstream(uri);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
            connection.setReadTimeout(TIMEOUT_MILLIS);
            connection.setUseCaches(false);
            connection.setRequestMethod(method);
            // Bearer credentials are forwarded only to the exact API host; the replacement
            // redirect policy already rejects cross-host hops, this is a second independent guard.
            boolean forwardAuthorization = MediaLease.allowsAuthorization(uri)
                    && entry.lease.upstream().getHost().equalsIgnoreCase(uri.getHost());
            for (Map.Entry<String, String> header : entry.lease.headers().entrySet()) {
                if ("authorization".equalsIgnoreCase(header.getKey()) && !forwardAuthorization) continue;
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (range != null) connection.setRequestProperty("Range", range.requestHeader());
            int code = connection.getResponseCode();
            if (List.of(301, 302, 303, 307, 308).contains(code)) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null) throw new IOException("Media redirect without location");
                URI target = uri.resolve(location);
                try {
                    MediaLease.requireRedirect(uri, target);
                } catch (IllegalArgumentException rejected) {
                    throw new IOException("Unsafe media redirect");
                }
                uri = target;
                continue;
            }
            return connection;
        }
        throw new IOException("Too many media redirects");
    }

    private static String line(InputStream input, int[] budget) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        for (;;) {
            int value = input.read();
            if (value < 0 || ++budget[0] > MAX_HEADER_BUDGET) throw new IOException("Invalid HTTP header bounds");
            if (value == '\r') {
                if (input.read() != '\n' || ++budget[0] > MAX_HEADER_BUDGET) {
                    throw new IOException("Invalid HTTP line ending");
                }
                return result.toString(StandardCharsets.US_ASCII);
            }
            if (value < 32 || value >= 127 || result.size() >= 8192) throw new IOException("Invalid HTTP header");
            result.write(value);
        }
    }

    private static void reply(Request request, int code, Map<String, String> headers) throws IOException {
        StringBuilder text = new StringBuilder("HTTP/1.1 " + code + " " + switch (code) {
            case 200 -> "OK";
            case 206 -> "Partial Content";
            case 400 -> "Bad Request";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 416 -> "Range Not Satisfiable";
            default -> "Bad Gateway";
        } + "\r\nConnection: close\r\nCache-Control: no-store\r\nContent-Type: application/octet-stream\r\n");
        headers.forEach((key, value) -> text.append(key).append(": ").append(value).append("\r\n"));
        if (!headers.containsKey("Content-Length")) text.append("Content-Length: 0\r\n");
        request.replied = true;
        request.socket.getOutputStream().write(text.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Opens the upstream URL through the injected proxy policy. For HTTPS targets an HTTP proxy is
     * used as a CONNECT tunnel by the JDK; plain HTTP targets are forwarded normally.
     */
    private HttpURLConnection openUpstream(URI uri) throws IOException {
        java.net.Proxy proxy = upstreamProxy.proxyFor(uri);
        if (proxy == null) proxy = java.net.Proxy.NO_PROXY;
        return (HttpURLConnection) uri.toURL().openConnection(proxy);
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        leases.forEach(this::revoke);
        try {
            listener.close();
        } catch (IOException ignored) {
            // Listener already closed.
        }
        requests.forEach(Request::close);
        requests.clear();
        workers.shutdownNow();
        deadlines.shutdownNow();
        // Bounded waits only: every thread is a daemon, so a stuck host read must never block
        // plugin shutdown or JVM exit. The accept thread is joined because closing the listener
        // releases the port, and join confirms the loop has stopped before close() returns.
        awaitTermination(workers);
        awaitTermination(deadlines);
        Thread listenerThread = acceptThread;
        if (listenerThread != null && listenerThread != Thread.currentThread()) {
            try {
                listenerThread.join(1000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (listenerThread.isAlive()) listenerThread.interrupt();
        }
        // Stop the cache maintenance thread but keep the caller-owned cache files for reuse.
        MediaDiskCache diskCache = cache;
        if (diskCache != null) {
            try {
                diskCache.close();
            } catch (RuntimeException ignored) {
                // Best effort shutdown.
            }
        }
    }

    private static void awaitTermination(java.util.concurrent.ExecutorService pool) {
        if (pool == null) return;
        try {
            pool.awaitTermination(1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}

