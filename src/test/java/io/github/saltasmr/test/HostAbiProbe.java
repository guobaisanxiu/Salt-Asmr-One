/*
 * Salt ASMR One - host integration probe.
 *
 * Verifies the frozen Salt 1.20.0 host ABI against the real host class archive and exercises the
 * private loopback range transport against a controlled local fixture upstream. This is a plain
 * main program, not a unit-test framework dependency, because the plugin must not add libraries.
 */
package io.github.saltasmr.test;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.saltasmr.host.HostEngineLink;
import io.github.saltasmr.host.HostPlayback;
import io.github.saltasmr.host.HostProbe;
import io.github.saltasmr.host.HostStreamAdapter;
import io.github.saltasmr.host.LocalFileRanges;
import io.github.saltasmr.host.LocalMediaItems;
import io.github.saltasmr.host.LocalPlaybackPlan;
import io.github.saltasmr.media.AsmrLocalTrack;
import io.github.saltasmr.media.AsmrMedia;
import io.github.saltasmr.host.PlaybackCoverFile;
import io.github.saltasmr.net.RequestScope;
import io.github.saltasmr.transport.ByteRange;
import io.github.saltasmr.transport.LoopbackRangeServer;
import io.github.saltasmr.transport.MediaDiskCache;
import io.github.saltasmr.transport.MediaLease;
import io.github.saltasmr.transport.UpstreamProxy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public final class HostAbiProbe {
    private static final String PROFILE = "host-profiles/windows-steam-1.20.0.properties";
    private static final String ARCHIVE = "C:\\Program Files (x86)\\Steam\\steamapps\\common\\Salt Player"
            + " for Windows\\app\\ffmpeg-x64.dll";
    private static final int FIXTURE_BYTES = 256 * 1024;
    private static final AtomicInteger PASSED = new AtomicInteger();
    private static final AtomicInteger FAILED = new AtomicInteger();

    private interface Body {
        void run() throws Exception;
    }

    private static void check(String name, boolean condition, String detail) {
        if (condition) {
            PASSED.incrementAndGet();
            System.out.println("[PASS] " + name + " - " + detail);
        } else {
            FAILED.incrementAndGet();
            System.out.println("[FAIL] " + name + " - " + detail);
        }
    }

    private static void check(String name, Body body) {
        try {
            body.run();
            PASSED.incrementAndGet();
            System.out.println("[PASS] " + name);
        } catch (Throwable failure) {
            FAILED.incrementAndGet();
            System.out.println("[FAIL] " + name + " - " + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : ": " + failure.getMessage()));
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("Salt ASMR One host ABI probe");
        System.out.println("java.version=" + System.getProperty("java.version")
                + " vendor=" + System.getProperty("java.vendor"));
        System.out.println("host.archive=" + ARCHIVE);
        ClassLoader loader = HostAbiProbe.class.getClassLoader();

        Properties profile = new Properties();
        try (InputStream input = loader.getResourceAsStream(PROFILE)) {
            require(input != null, "profile resource missing");
            profile.load(input);
        }
        int classKeys = 0;
        for (String key : profile.stringPropertyNames()) {
            if (key.startsWith("class.")) classKeys++;
        }
        check("profile.class-count", classKeys == 20, classKeys + " class.* entries");
        Path archive = Path.of(ARCHIVE);
        if (Files.isRegularFile(archive)) {
            String expected = profile.getProperty("profile.packageSha256", "");
            String actual = sha256File(archive);
            check("profile.package-sha256", expected.equalsIgnoreCase(actual),
                    "installed archive SHA-256=" + actual);
        } else {
            check("profile.package-sha256", false, "host archive missing");
        }

        HostProbe.Result result = HostProbe.inspect(loader);
        for (HostProbe.Check item : result.checks()) {
            check(item.name(), item.passed(), item.detail());
        }
        check("HostProbe.inspect", result.matched(), result.detail());
        if (!result.matched()) {
            System.out.println("RESULT FAILED: host profile did not match; ABI probe aborted");
            System.out.flush();
            System.exit(1);
        }

        verifyMediaItem(loader, result);
        verifySignatures(loader);
        verifyInterceptor(loader, result);

        FakeUpstream upstream = new FakeUpstream(fixture());
        LoopbackRangeServer server = new LoopbackRangeServer(() -> true, upstream::open);
        try {
            verifyLoopback(server, upstream);
            verifyAuthHeaderPolicy(server, upstream);
            verifyServerShutdown(server);
        } finally {
            server.close();
            upstream.close();
        }
        verifyLeasePolicy();
        verifyProxyPolicy();
        verifyMediaDiskCache();
        verifyMediaCacheIntegration();
        verifyLocalPlayback(loader, result);
        verifyLocalCoverPlayback(loader, result);
        verifyHostPlaybackLifecycle(loader, result);
        verifyRequestScopeThreads();
        verifyCoverFile();
        verifyFinalThreadAudit();

        System.out.println();
        System.out.println("RESULT " + (FAILED.get() == 0 ? "PASSED" : "FAILED")
                + ": " + PASSED.get() + " passed, " + FAILED.get() + " failed");
        System.out.flush();
        System.exit(FAILED.get() == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ ABI

    private static void verifyMediaItem(ClassLoader loader, HostProbe.Result result) throws Exception {
        Class<?> itemClass = Class.forName("com.xuncorp.pisces.PiscesMediaItem", false, loader);
        Constructor<?> constructor = itemClass.getConstructor(String.class, String.class, String.class,
                String.class, String.class, String.class);
        check("PiscesMediaItem.<init>", true, "(String,String,String,String,String,String)");
        Object item = constructor.newInstance("ID-1", "TITLE-1", "ARTIST-1", "ALBUM-1", "ALBUMARTIST-1", "PATH-1");
        Map<String, String> getters = new LinkedHashMap<>();
        getters.put("\u037f", "ID-1");
        getters.put("\u0528", "TITLE-1");
        getters.put("\u0529", "ARTIST-1");
        getters.put("\u052a", "ALBUM-1");
        getters.put("\u052b", "ALBUMARTIST-1");
        getters.put("\u052c", "PATH-1");
        boolean allMatch = true;
        List<String> detail = new ArrayList<>();
        for (Map.Entry<String, String> entry : getters.entrySet()) {
            String actual = (String) itemClass.getMethod(entry.getKey()).invoke(item);
            boolean matches = entry.getValue().equals(actual);
            allMatch &= matches;
            detail.add("U+" + String.format("%04X", (int) entry.getKey().charAt(0)) + "=" + actual);
        }
        check("PiscesMediaItem.getters", allMatch, String.join(", ", detail));
        String[] mapped = result.mediaFactory().read(result.mediaFactory().create(
                "ID-2", "TITLE-2", "ARTIST-2", "ALBUM-2", "ALBUMARTIST-2", "PATH-2"));
        check("MediaFactory.round-trip", Arrays.equals(mapped,
                new String[]{"ID-2", "TITLE-2", "ARTIST-2", "ALBUM-2", "ALBUMARTIST-2", "PATH-2"}),
                Arrays.toString(mapped));
    }

    private static void verifySignatures(ClassLoader loader) throws Exception {        Class<?> item = Class.forName("com.xuncorp.pisces.PiscesMediaItem", false, loader);
        Class<?> player = Class.forName("com.xuncorp.pisces.PiscesPlayer", false, loader);
        Class<?> service = Class.forName("com.xuncorp.voxzen.service.PlaybackService", false, loader);
        Class<?> controller = Class.forName("com.xuncorp.voxzen.service.PlaybackController", false, loader);
        Class<?> interceptor = Class.forName("com.xuncorp.pisces.bass.BassStreamInterceptor", false, loader);
        Class<?> platformContext = Class.forName("com.xuncorp.pisces.PlatformContext", false, loader);
        Class<?> continuation = Class.forName("kotlin.coroutines.Continuation", false, loader);

        check("BassStreamInterceptor.interface", interceptor.isInterface(), "public interface");
        Method createStream = interceptor.getMethod("createStream-_2kQ-ls", platformContext, item,
                long.class, long.class, int.class, continuation);
        check("BassStreamInterceptor.createStream", createStream.getReturnType() == Object.class
                && Modifier.isAbstract(createStream.getModifiers()),
                "Object createStream-_2kQ-ls(PlatformContext,PiscesMediaItem,long,long,int,Continuation)");

        Method setQueue = controller.getMethod("setPlaybackQueue", List.class, int.class);
        Method addToPlay = controller.getMethod("addToPlay", item);
        Method play = controller.getMethod("play");
        check("PlaybackController.queue", setQueue.getReturnType() == void.class
                && addToPlay.getReturnType() == void.class && play.getReturnType() == void.class,
                "setPlaybackQueue(List,int), addToPlay(PiscesMediaItem), play() all void");
        Field instance = controller.getField("INSTANCE");
        check("PlaybackController.INSTANCE", Modifier.isStatic(instance.getModifiers())
                && instance.getType() == controller, "static PlaybackController INSTANCE");

        Method onPlayerSet = service.getDeclaredMethod("onPlayerSet", player);
        check("PlaybackService.onPlayerSet", onPlayerSet.getReturnType() == void.class
                && !Modifier.isStatic(onPlayerSet.getModifiers()), "void onPlayerSet(PiscesPlayer)");
        Class<?> simple = service.getSuperclass();
        check("PlaybackService.superclass", "androidx.compose.ui.\u0cbd".equals(simple.getName()),
                "androidx.compose.ui.U+0CBD");
        Method getPlayer = simple.getMethod("getPlayer");
        check("PlaybackService.getPlayer", getPlayer.getReturnType() == player, "PiscesPlayer getPlayer()");

        Method current = player.getMethod("\u0796");
        check("PiscesPlayer.currentItem", current.getReturnType() == item,
                "PiscesMediaItem current() [U+0796]");
        Method loaded = player.getDeclaredMethod("\u07a3");
        check("PiscesPlayer.onLoaded", loaded.getReturnType() == void.class
                && !Modifier.isStatic(loaded.getModifiers()), "void U+07A3()");
    }

    // ------------------------------------------------------------ interceptor

    private static void verifyInterceptor(ClassLoader loader, HostProbe.Result result) throws Exception {
        HostProbe.MediaFactory factory = result.mediaFactory();
        Class<?> continuationType = Class.forName("kotlin.coroutines.Continuation", false, loader);
        Object emptyContext = Class.forName("kotlin.coroutines.EmptyCoroutineContext", false, loader)
                .getField("INSTANCE").get(null);
        Object continuation = Proxy.newProxyInstance(loader, new Class<?>[]{continuationType},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContext" -> emptyContext;
                    case "resumeWith" -> null;
                    case "toString" -> "probe-continuation";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        List<URI> created = new ArrayList<>();
        HostStreamAdapter adapter = new HostStreamAdapter(result, () -> true, (uri, flags) -> {
            created.add(uri);
            return Integer.valueOf(7);
        });
        try {
            URI local = URI.create("http://127.0.0.1:12345/media/" + "a".repeat(64));
            Object pluginItem = factory.create("saltasmr:probe:1", "t", "a", "al", "aa",
                    "saltasmr://media/probe");
            Object foreignItem = factory.create("local:1", "t", "a", "al", "aa", "C:\\music\\local.flac");
            Object unregisteredItem = factory.create("saltasmr:probe:2", "t", "a", "al", "aa",
                    "saltasmr://media/unregistered");
            adapter.register("saltasmr://media/probe", local);
            Class<?> interceptor = Class.forName(HostProbe.INTERCEPTOR, false, loader);
            Class<?> itemClass = Class.forName(HostProbe.ITEM, false, loader);
            Class<?> platformContext = Class.forName(HostProbe.PLATFORM_CONTEXT, false, loader);
            Method createStream = interceptor.getMethod("createStream-_2kQ-ls", platformContext, itemClass,
                    long.class, long.class, int.class, continuationType);

            Object foreign = createStream.invoke(adapter.interceptor(), null, foreignItem, 0L, 0L, 0, continuation);
            check("interceptor.foreign-path-null", foreign == null,
                    "non-plugin path returns null so the host chain continues");

            Object accepted = createStream.invoke(adapter.interceptor(), null, pluginItem, 0L, 0L, 0, continuation);
            check("interceptor.private-path", accepted != null && kotlinResult(loader, accepted, "isSuccess-impl")
                            && created.size() == 1 && local.equals(created.get(0)),
                    "registered path mapped to loopback lease, native stream handle boxed as success");

            Object missing = createStream.invoke(adapter.interceptor(), null, unregisteredItem, 0L, 0L, 0, continuation);
            check("interceptor.missing-lease-failure", missing != null
                            && kotlinResult(loader, missing, "isFailure-impl"),
                    "unregistered private path fails closed as Kotlin Result.failure");

            Object subfile = createStream.invoke(adapter.interceptor(), null, pluginItem, 1L, 0L, 0, continuation);
            check("interceptor.subfile-failure", subfile != null
                            && kotlinResult(loader, subfile, "isFailure-impl"),
                    "non-zero subfile offsets rejected");

            Method canReopen = interceptor.getMethod("canReopenIndependently", itemClass);
            canReopen.invoke(adapter.interceptor(), pluginItem);
            Method buffering = interceptor.getMethod("playbackBuffering", itemClass);
            buffering.invoke(adapter.interceptor(), pluginItem);
            check("interceptor.default-methods", true,
                    "canReopenIndependently/playbackBuffering dispatched via default method");

            check("interceptor.register-policy", throwsIllegal(() ->
                            adapter.register("C:\\music\\local.flac", local)),
                    "arbitrary local path cannot be registered");
        } finally {
            adapter.close();
        }
    }

    private static boolean kotlinResult(ClassLoader loader, Object boxed, String method) throws Exception {
        Class<?> resultClass = Class.forName("kotlin.Result", false, loader);
        // Inline-class impl methods take the unboxed representation, not the boxed Result wrapper.
        Object unboxed = resultClass.getMethod("unbox-impl").invoke(boxed);
        Method probe = resultClass.getMethod(method, Object.class);
        return (boolean) probe.invoke(null, unboxed);
    }

    // ------------------------------------------------------------------ proxy

    private static void verifyProxyPolicy() throws Exception {
        URI target = new URI("https://upstream.test/data");
        check("proxy.direct", UpstreamProxy.DIRECT.proxyFor(target) == java.net.Proxy.NO_PROXY,
                "Proxy.NO_PROXY");
        java.net.Proxy explicit = UpstreamProxy.http("127.0.0.1", 7897).proxyFor(target);
        check("proxy.explicit", explicit.type() == java.net.Proxy.Type.HTTP
                        && InetSocketAddress.createUnresolved("127.0.0.1", 7897).equals(explicit.address()),
                "HTTP proxy 127.0.0.1:7897 for HTTPS CONNECT tunnel");
        check("proxy.host-port", UpstreamProxy.http("127.0.0.1:7897").proxyFor(target).type()
                        == java.net.Proxy.Type.HTTP, "host:port parser");

        System.setProperty(UpstreamProxy.MODE_PROPERTY, "http");
        System.setProperty(UpstreamProxy.HOST_PROPERTY, "127.0.0.1");
        System.setProperty(UpstreamProxy.PORT_PROPERTY, "7897");
        try {
            check("proxy.system-properties", UpstreamProxy.fromSystemProperties().proxyFor(target).type()
                    == java.net.Proxy.Type.HTTP, "saltasmr.proxy.mode=http");
        } finally {
            System.clearProperty(UpstreamProxy.MODE_PROPERTY);
            System.clearProperty(UpstreamProxy.HOST_PROPERTY);
            System.clearProperty(UpstreamProxy.PORT_PROPERTY);
        }
        System.setProperty(UpstreamProxy.MODE_PROPERTY, "direct");
        try {
            check("proxy.direct-property", UpstreamProxy.fromSystemProperties().proxyFor(target)
                    == java.net.Proxy.NO_PROXY, "saltasmr.proxy.mode=direct");
        } finally {
            System.clearProperty(UpstreamProxy.MODE_PROPERTY);
        }

        // End-to-end: an injected but unreachable proxy must fail closed instead of bypassing.
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        LoopbackRangeServer proxied = new LoopbackRangeServer(() -> true,
                UpstreamProxy.http("127.0.0.1", closedPort));
        try {
            URI local = proxied.register(new MediaLease(new URI("https://upstream.test/data"), Map.of(),
                    FIXTURE_BYTES, Instant.now().plusSeconds(60)));
            Response response = request(local, "GET", "bytes=0-0", Map.of());
            check("proxy.unreachable-fails-closed", response.code == 502, "HTTP " + response.code);
        } finally {
            proxied.close();
        }
    }

    // -------------------------------------------------------------- lifecycle

    private static void verifyHostPlaybackLifecycle(ClassLoader loader, HostProbe.Result result)
            throws Exception {
        boolean denied;
        try {
            HostPlayback.open(() -> false, null);
            denied = false;
        } catch (SecurityException expected) {
            denied = true;
        } catch (Throwable unexpected) {
            denied = false;
        }
        check("HostPlayback.open.permission", denied,
                "SecurityException before any host class initialization");

        // Build an unconnected playback port via its private constructor: this exercises close()
        // without initializing Salt's controller/engine singleton or starting the player.
        Constructor<?> constructor = null;
        for (Constructor<?> candidate : HostPlayback.class.getDeclaredConstructors()) {
            if (candidate.getParameterCount() == 6) {
                constructor = candidate;
                break;
            }
        }
        require(constructor != null, "HostPlayback constructor not found");
        constructor.setAccessible(true);
        LoopbackRangeServer transport = new LoopbackRangeServer(() -> true);
        HostStreamAdapter adapter = new HostStreamAdapter(result, () -> true,
                (uri, flags) -> Integer.valueOf(1));
        HostEngineLink link = new HostEngineLink(result, adapter, () -> true);
        BooleanSupplier permission = () -> true;
        HostPlayback playback = (HostPlayback) constructor.newInstance(result, permission, transport,
                adapter, link, null);
        check("HostPlayback.unconnected-available", !playback.isAvailable(),
                "not available until the engine link is attached");
        List<Thread> watchers = awaitThreads("saltasmr-permission-watch", 1, 2000);
        check("shutdown.watcher-started-daemon", !watchers.isEmpty()
                        && watchers.stream().allMatch(Thread::isDaemon),
                watchers.size() + " permission watcher thread(s), all daemon");
        playback.close();
        playback.close();
        check("shutdown.watcher-stopped", awaitNoThreads("saltasmr-permission-watch", 3000),
                "permission watcher terminated after close");
        check("shutdown.cover-timer-stopped", liveThreads("saltasmr-cover-refresh").isEmpty(),
                "cover refresh timer not running");
        boolean released;
        try {
            playback.replaceQueue(List.of(new AsmrMedia("asmr:probe:1", "title", "artist", "album",
                    "albumArtist", -1, "https://upstream.test/data", Map.of(), null, FIXTURE_BYTES)), 0);
            released = false;
        } catch (IllegalStateException expected) {
            released = true;
        } catch (Exception unexpected) {
            released = false;
        }
        check("HostPlayback.close-idempotent", released,
                "second close is a no-op and the port rejects further use");
    }

    // ------------------------------------------------------- media disk cache

    private static byte[] bytes(int length, int seed) {
        byte[] data = new byte[length];
        for (int index = 0; index < length; index++) data[index] = (byte) (index * 17 + seed);
        return data;
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted(java.util.Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException | RuntimeException ignored) {
                    // Best effort cleanup under build/ only.
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best effort cleanup under build/ only.
        }
    }

    private static int ownedFileCount(Path root) {
        if (!Files.isDirectory(root)) return 0;
        try (var stream = Files.list(root)) {
            return (int) stream.filter(Files::isRegularFile).count();
        } catch (IOException | RuntimeException failure) {
            return 0;
        }
    }

    /** The server writes cache entries after replying, so give the worker a short bounded wait. */
    private static long awaitCacheBytes(LoopbackRangeServer server, long expected, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        long current = server.cacheBytes();
        while (current != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            current = server.cacheBytes();
        }
        return current;
    }

    /** Single-budget LRU: audio ranges and images compete for the same byte limit. */
    private static void verifyMediaDiskCache() throws Exception {
        Path root = Path.of("build", "probe-media-cache-unit").toAbsolutePath();
        deleteTree(root);
        try {
            MediaDiskCache cache = new MediaDiskCache(root, 4096);
            try {
                byte[] audio = bytes(1000, 1);
                ByteRange first = new ByteRange(0, 999);
                check("cache.put-audio", cache.put("asmr:unit:1", first, audio), "1000B audio range stored");
                check("cache.get-audio", Arrays.equals(cache.get("asmr:unit:1", first), audio),
                        "exact audio hit");
                ByteRange sub = new ByteRange(100, 199);
                check("cache.get-subrange", Arrays.equals(cache.get("asmr:unit:1", sub),
                                Arrays.copyOfRange(audio, 100, 200)),
                        "200B subrange served from cached covering range");
                byte[] image = bytes(1500, 2);
                check("cache.put-image", cache.putImage("cover:unit:1", image), "1500B image stored");
                check("cache.get-image", Arrays.equals(cache.getImage("cover:unit:1"), image),
                        "image hit");
                check("cache.shared-used", cache.usedBytes() == 2500
                                && cache.stats().audioFiles() == 1 && cache.stats().imageFiles() == 1,
                        "audio+image share one budget: used=" + cache.usedBytes());

                byte[] secondAudio = bytes(2000, 3);
                ByteRange second = new ByteRange(0, 1999);
                check("cache.put-audio-2", cache.put("asmr:unit:2", second, secondAudio),
                        "2000B audio range stored (budget pressure)");
                boolean evictedOldest = cache.get("asmr:unit:1", first) == null;
                boolean imageKept = cache.getImage("cover:unit:1") != null;
                boolean secondKept = cache.get("asmr:unit:2", second) != null;
                check("cache.lru-mixed", evictedOldest && imageKept && secondKept
                                && cache.usedBytes() <= 4096,
                        "global LRU evicted oldest audio range; used=" + cache.usedBytes());
                cache.setLimit(2100);
                check("cache.set-limit-trim", cache.usedBytes() <= 2100,
                        "setLimit trimmed to used=" + cache.usedBytes());
                cache.get("asmr:unit:2", second);
                cache.setLimit(0);
                check("cache.limit-zero-no-write", !cache.putImage("cover:unit:2", bytes(64, 4)),
                        "limit=0 refuses new writes");
                check("cache.limit-zero-existing", cache.get("asmr:unit:2", second) != null,
                        "limit=0 keeps existing entries readable until clear");

                // -1 = unlimited: no eviction, bytes still accounted, getter reports -1.
                cache.setLimit(-1);
                byte[] huge1 = bytes(3000, 6);
                byte[] huge2 = bytes(3000, 7);
                boolean unlimitedPut1 = cache.put("asmr:unlimited:1", new ByteRange(0, 2999), huge1);
                boolean unlimitedPut2 = cache.put("asmr:unlimited:2", new ByteRange(0, 2999), huge2);
                boolean unlimitedKept = cache.get("asmr:unlimited:1", new ByteRange(0, 2999)) != null;
                check("cache.unlimited-limit", cache.limitBytes() == -1, "cacheLimitBytes()=-1");
                check("cache.unlimited-no-evict", unlimitedPut1 && unlimitedPut2 && unlimitedKept
                                && cache.usedBytes() >= 6000,
                        "no eviction at -1, used=" + cache.usedBytes());
                cache.setLimit(0);
                int filesAtZero = ownedFileCount(root);
                boolean zeroWriteRefused = !cache.putImage("cover:unit:zero", bytes(64, 8));
                check("cache.limit-zero-no-new-file", zeroWriteRefused
                                && ownedFileCount(root) == filesAtZero,
                        "limit=0 added no cache file (files=" + filesAtZero + ")");
                check("cache.negative-limit-rejected", throwsIllegal(() -> cache.setLimit(-2)),
                        "only -1 means unlimited; -2 rejected");
                long freed = cache.clear();
                check("cache.clear", freed > 0 && cache.usedBytes() == 0
                                && cache.getImage("cover:unit:1") == null,
                        "clear freed " + freed + " index bytes, used=0");

                cache.setLimit(1024);
                byte[] persisted = bytes(500, 5);
                ByteRange persistedRange = new ByteRange(0, 499);
                check("cache.put-persist", cache.put("asmr:persist", persistedRange, persisted),
                        "500B stored for persistence check");
            } finally {
                cache.close();
                cache.close();
            }
            MediaDiskCache reopened = new MediaDiskCache(root, 1024);
            try {
                check("cache.reopen-persist", Arrays.equals(
                                reopened.get("asmr:persist", new ByteRange(0, 499)), bytes(500, 5))
                                && reopened.usedBytes() == 500,
                        "new cache instance reused disk file, used=" + reopened.usedBytes());
            } finally {
                reopened.close();
            }

            Path concurrent = Path.of("build", "probe-media-cache-concurrent").toAbsolutePath();
            deleteTree(concurrent);
            MediaDiskCache shared = new MediaDiskCache(concurrent, 100_000);
            try {
                ExecutorService pool = Executors.newFixedThreadPool(4, runnable -> {
                    Thread thread = new Thread(runnable, "saltasmr-probe-cache-client");
                    thread.setDaemon(true);
                    return thread;
                });
                List<Future<?>> futures = new ArrayList<>();
                for (int worker = 0; worker < 4; worker++) {
                    final int id = worker;
                    futures.add(pool.submit(() -> {
                        for (int index = 0; index < 20; index++) {
                            String key = "asmr:concurrent:" + id + ":" + index;
                            byte[] payload = bytes(500, id * 31 + index);
                            ByteRange range = new ByteRange(0, 499);
                            if (!shared.put(key, range, payload)) {
                                throw new IllegalStateException("put rejected");
                            }
                            if (!Arrays.equals(shared.get(key, range), payload)) {
                                throw new IllegalStateException("get mismatch");
                            }
                        }
                    }));
                }
                boolean clean = true;
                for (Future<?> future : futures) {
                    try {
                        future.get();
                    } catch (Exception failure) {
                        clean = false;
                    }
                }
                pool.shutdownNow();
                check("cache.concurrent", clean && shared.usedBytes() <= 100_000,
                        "4 threads x 20 ranges, used=" + shared.usedBytes());
            } finally {
                shared.close();
            }
        } finally {
            deleteTree(root);
            deleteTree(Path.of("build", "probe-media-cache-concurrent").toAbsolutePath());
        }
    }

    /** Loopback transport integration: cache miss/hit, mixed budget, clear, fail-safe, close. */
    private static void verifyMediaCacheIntegration() throws Exception {
        Path root = Path.of("build", "probe-media-cache-integration").toAbsolutePath();
        deleteTree(root);
        byte[] fixture = fixture();
        FakeUpstream upstream = new FakeUpstream(fixture);
        int limit = 64 * 1024;
        LoopbackRangeServer server = new LoopbackRangeServer(() -> true, upstream::open, root, limit);
        try {
            String cacheKey = "asmr:cache:1";
            MediaLease lease = new MediaLease(new URI("https://upstream.test/api-data"), Map.of(),
                    FIXTURE_BYTES, Instant.now().plusSeconds(120), cacheKey);
            URI local = server.register(lease);
            upstream.resetOpenCount();
            Response miss = request(local, "GET", "bytes=1024-2047", Map.of());
            int opensAfterMiss = upstream.openCount();
            long cachedAfterMiss = awaitCacheBytes(server, 1024, 2000);
            check("cache.integration-miss", miss.code == 206 && opensAfterMiss >= 1
                            && cachedAfterMiss == 1024,
                    "miss wrote 1024B, upstream opens=" + opensAfterMiss
                            + ", cacheBytes=" + cachedAfterMiss);
            Response hit = request(local, "GET", "bytes=1024-2047", Map.of());
            check("cache.integration-hit", hit.code == 206
                            && Arrays.equals(hit.body, Arrays.copyOfRange(fixture, 1024, 2048))
                            && upstream.openCount() == opensAfterMiss,
                    "second read served from disk, upstream opens unchanged=" + opensAfterMiss);

            byte[] image = bytes(2048, 9);
            server.putCacheImage("cover:probe:1", image);
            long sharedUsed = awaitCacheBytes(server, 1024 + 2048, 2000);
            check("cache.integration-image", Arrays.equals(server.cacheImage("cover:probe:1"), image)
                            && sharedUsed == 1024 + 2048,
                    "image stored in shared budget, used=" + sharedUsed);

            server.setCacheLimit(0);
            long usedAtZero = server.cacheBytes();
            Response disabled = request(local, "GET", "bytes=2048-3071", Map.of());
            check("cache.integration-limit-zero", disabled.code == 206
                            && server.cacheBytes() == usedAtZero
                            && server.cacheImage("cover:probe:1") != null,
                    "limit=0 refuses new writes, existing entries remain readable");

            // -1 = unlimited: existing bytes keep growing, nothing is evicted.
            server.setCacheLimit(-1);
            request(local, "GET", "bytes=4096-5119", Map.of());
            request(local, "GET", "bytes=5120-6143", Map.of());
            long unlimitedUsed = awaitCacheBytes(server, usedAtZero + 2048, 2000);
            check("cache.integration-unlimited", server.cacheLimitBytes() == -1
                            && unlimitedUsed == usedAtZero + 2048
                            && server.cacheImage("cover:probe:1") != null,
                    "limit=-1 grows without eviction, used=" + unlimitedUsed);

            server.setCacheLimit(limit);
            server.clearCache();
            check("cache.integration-clear", server.cacheBytes() == 0
                            && server.cacheImage("cover:probe:1") == null, "clear emptied the index");
            int beforeRefetch = upstream.openCount();
            Response refetch = request(local, "GET", "bytes=1024-2047", Map.of());
            check("cache.integration-clear-refetch", refetch.code == 206
                            && upstream.openCount() == beforeRefetch + 1,
                    "clear forced a fresh upstream read");

            request(local, "GET", "bytes=4096-5119", Map.of());
            long beforeShrink = server.cacheBytes();
            server.setCacheLimit(1500);
            Response evictWrite = request(local, "GET", "bytes=5120-6143", Map.of());
            long afterEvict = server.cacheBytes();
            int beforeOld = upstream.openCount();
            Response oldRange = request(local, "GET", "bytes=4096-5119", Map.of());
            check("cache.integration-eviction", evictWrite.code == 206 && oldRange.code == 206
                            && afterEvict <= 1500 && upstream.openCount() == beforeOld + 1,
                    "used " + beforeShrink + " -> " + afterEvict + " (limit 1500); old range refetched");

            Path badDirectory = root.resolve("not-a-directory");
            Files.createDirectories(root);
            Files.writeString(badDirectory, "occupied");
            LoopbackRangeServer badServer = new LoopbackRangeServer(() -> true, upstream::open,
                    badDirectory, 1024);
            try {
                URI badLocal = badServer.register(new MediaLease(
                        new URI("https://upstream.test/api-data"), Map.of(), FIXTURE_BYTES,
                        Instant.now().plusSeconds(120), "asmr:cache:bad"));
                int beforeSafe = upstream.openCount();
                Response safe = request(badLocal, "GET", "bytes=0-99", Map.of());
                check("cache.fail-safe", safe.code == 206 && badServer.cacheBytes() == 0
                                && upstream.openCount() == beforeSafe + 1,
                        "unusable cache directory falls back to direct upstream reads");
            } finally {
                badServer.close();
            }

            server.setCacheLimit(limit);
            request(local, "GET", "bytes=8192-9215", Map.of());
            long persisted = server.cacheBytes();
            server.close();
            server.close();
            check("cache.close-keeps-files", persisted > 0 && Files.isDirectory(root)
                            && ownedFileCount(root) > 0,
                    "close kept " + ownedFileCount(root) + " cache file(s), used=" + persisted);
            check("cache.close-thread-gone", awaitNoThreads("saltasmr-media-cache", 3000),
                    "maintenance thread stopped on close");
        } finally {
            server.close();
            upstream.close();
        }

        FakeUpstream reopenedUpstream = new FakeUpstream(fixture);
        LoopbackRangeServer reopened = new LoopbackRangeServer(() -> true, reopenedUpstream::open,
                root, limit);
        try {
            URI local = reopened.register(new MediaLease(new URI("https://upstream.test/api-data"),
                    Map.of(), FIXTURE_BYTES, Instant.now().plusSeconds(120), "asmr:cache:1"));
            reopenedUpstream.resetOpenCount();
            Response persistedHit = request(local, "GET", "bytes=8192-9215", Map.of());
            check("cache.persist-reopen-hit", persistedHit.code == 206
                            && Arrays.equals(persistedHit.body, Arrays.copyOfRange(fixture, 8192, 9216))
                            && reopenedUpstream.openCount() == 0,
                    "new session served cached bytes with 0 upstream opens");
        } finally {
            reopened.close();
            reopenedUpstream.close();
            deleteTree(root);
        }
    }

    // ------------------------------------------------------- local playback

    private static byte[] wavBytes(int dataBytes) {
        ByteBuffer buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(36 + dataBytes);
        buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(16);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putInt(8000);
        buffer.putInt(8000);
        buffer.putShort((short) 1);
        buffer.putShort((short) 8);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(dataBytes);
        buffer.put(new byte[dataBytes]);
        return buffer.array();
    }

    private static boolean throwsType(Body body, Class<? extends Throwable> type) {
        try {
            body.run();
            return false;
        } catch (Throwable failure) {
            return type.isInstance(failure);
        }
    }

    private static HostPlayback newUnconnectedPlayback(HostProbe.Result result, BooleanSupplier permission)
            throws Exception {
        Constructor<?> constructor = null;
        for (Constructor<?> candidate : HostPlayback.class.getDeclaredConstructors()) {
            if (candidate.getParameterCount() == 6) {
                constructor = candidate;
                break;
            }
        }
        require(constructor != null, "HostPlayback constructor not found");
        constructor.setAccessible(true);
        LoopbackRangeServer transport = new LoopbackRangeServer(() -> true);
        HostStreamAdapter adapter = new HostStreamAdapter(result, () -> true,
                (uri, flags) -> Integer.valueOf(1));
        HostEngineLink link = new HostEngineLink(result, adapter, () -> true);
        return (HostPlayback) constructor.newInstance(result, permission, transport, adapter, link, null);
    }

    private static Object interceptorCreateStream(ClassLoader loader, HostStreamAdapter adapter, Object item)
            throws Exception {
        Class<?> continuationType = Class.forName("kotlin.coroutines.Continuation", false, loader);
        Object emptyContext = Class.forName("kotlin.coroutines.EmptyCoroutineContext", false, loader)
                .getField("INSTANCE").get(null);
        Object continuation = Proxy.newProxyInstance(loader, new Class<?>[]{continuationType},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContext" -> emptyContext;
                    case "resumeWith" -> null;
                    case "toString" -> "probe-continuation";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        Class<?> interceptor = Class.forName(HostProbe.INTERCEPTOR, false, loader);
        Class<?> itemClass = Class.forName(HostProbe.ITEM, false, loader);
        Class<?> platformContext = Class.forName(HostProbe.PLATFORM_CONTEXT, false, loader);
        Method createStream = interceptor.getMethod("createStream-_2kQ-ls", platformContext, itemClass,
                long.class, long.class, int.class, continuationType);
        return createStream.invoke(adapter.interceptor(), null, item, 0L, 0L, 0, continuation);
    }

    /**
     * Local playback: the real audio file path goes straight into the native queue item; no
     * loopback registration, media lease or stream-interceptor mapping is involved.
     */
    private static void verifyLocalPlayback(ClassLoader loader, HostProbe.Result result) throws Exception {
        Path directory = Path.of("build", "probe-local").toAbsolutePath();
        deleteTree(directory);
        Files.createDirectories(directory);
        try {
            Path firstFile = directory.resolve("track-1.wav");
            Path secondFile = directory.resolve("track-2.wav");
            Files.write(firstFile, wavBytes(256));
            Files.write(secondFile, wavBytes(128));
            List<AsmrLocalTrack> tracks = List.of(
                    new AsmrLocalTrack("saltasmr:local:42:101", "Title 1", "Circle", "Album",
                            "Circle", firstFile, 1000L, null),
                    new AsmrLocalTrack("saltasmr:local:42:102", "Title 2", "Circle", "Album",
                            "Circle", secondFile, -1L, bytes(8, 1)));

            List<Object> items = LocalMediaItems.create(result.mediaFactory(), tracks);
            String[] first = result.mediaFactory().read(items.get(0));
            check("local.item-id-path", Arrays.equals(first, new String[]{"saltasmr:local:42:101",
                            "Title 1", "Circle", "Album", "Circle", firstFile.toString()}),
                    "id/key and real file path mapped without loopback: id=" + first[0]
                            + ", file=" + firstFile.getFileName());
            String[] second = result.mediaFactory().read(items.get(1));
            check("local.item-second", "saltasmr:local:42:102".equals(second[0])
                            && secondFile.toString().equals(second[5]),
                    "second local item id/path mapped");
            check("local.cover-optional", tracks.get(1).coverJpeg() != null
                            && tracks.get(0).coverJpeg() == null,
                    "cover bytes optional and never used as the queue path");

            check("local.reject-empty", throwsIllegal(() -> LocalMediaItems.validate(List.of())),
                    "empty list rejected");
            check("local.reject-missing", throwsIllegal(() -> LocalMediaItems.create(
                            result.mediaFactory(), List.of(new AsmrLocalTrack("k", "t", "a", "al", "aa",
                                    directory.resolve("missing.wav"), -1, null)))),
                    "missing file rejected");
            check("local.reject-relative", throwsIllegal(() -> LocalMediaItems.create(
                            result.mediaFactory(), List.of(new AsmrLocalTrack("k", "t", "a", "al", "aa",
                                    Path.of("relative.wav"), -1, null)))),
                    "relative path rejected");
            String errorMessage = "";
            try {
                LocalMediaItems.create(result.mediaFactory(), List.of(new AsmrLocalTrack("k", "t", "a",
                        "al", "aa", directory.resolve("missing.wav"), -1, null)));
            } catch (IllegalArgumentException expected) {
                errorMessage = expected.getMessage() == null ? "" : expected.getMessage();
            }
            String finalMessage = errorMessage;
            check("local.no-path-in-error", !finalMessage.contains(directory.toString()),
                    "error text does not echo the local path");

            HostStreamAdapter adapter = new HostStreamAdapter(result, () -> true,
                    (uri, flags) -> Integer.valueOf(1));
            try {
                Object intercepted = interceptorCreateStream(loader, adapter, items.get(0));
                check("local.interceptor-null", intercepted == null,
                        "local file path returns null; host keeps its local loader");
            } finally {
                adapter.close();
            }

            HostPlayback denied = newUnconnectedPlayback(result, () -> false);
            try {
                check("local.unauthorized", throwsType(() -> denied.playLocal(tracks, 0),
                        SecurityException.class), "permission revoked -> SecurityException");
            } finally {
                denied.close();
            }
            HostPlayback closedPlayback = newUnconnectedPlayback(result, () -> true);
            closedPlayback.close();
            check("local.closed", throwsType(() -> closedPlayback.playLocal(tracks, 0),
                    IllegalStateException.class), "closed port -> IllegalStateException");
            HostPlayback indexPlayback = newUnconnectedPlayback(result, () -> true);
            try {
                check("local.start-index", throwsType(() -> indexPlayback.playLocal(tracks, 5),
                        IndexOutOfBoundsException.class), "startIndex outside queue rejected");
            } finally {
                indexPlayback.close();
            }
        } finally {
            deleteTree(directory);
        }
    }

    private static byte[] pngCover() {
        byte[] png = new byte[33];
        System.arraycopy(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10}, 0, png, 0, 8);
        png[11] = 13;
        png[12] = 'I';
        png[13] = 'H';
        png[14] = 'D';
        png[15] = 'R';
        png[16] = 0;
        png[17] = 0;
        png[18] = 0;
        png[19] = 32;
        png[20] = 0;
        png[21] = 0;
        png[22] = 0;
        png[23] = 16;
        return png;
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (haystack == null || needle == null || needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        for (int offset = 0; offset <= haystack.length - needle.length; offset++) {
            boolean match = true;
            for (int index = 0; index < needle.length; index++) {
                if (haystack[offset + index] != needle[index]) {
                    match = false;
                    break;
                }
            }
            if (match) return true;
        }
        return false;
    }

    /**
     * Local playback with cover: item path becomes a generated cover FLAC, the interceptor maps that
     * path back to the downloaded audio file through offline local-file callbacks. The fake local
     * stream factory proves no network stream factory is touched.
     */
    private static void verifyLocalCoverPlayback(ClassLoader loader, HostProbe.Result result)
            throws Exception {
        Path directory = Path.of("build", "probe-local-cover").toAbsolutePath();
        deleteTree(directory);
        Files.createDirectories(directory);
        Path coverRoot = Path.of("build", "probe-tmp").toAbsolutePath();
        Files.createDirectories(coverRoot);
        String previousTempRoot = System.getProperty(PlaybackCoverFile.TEMP_ROOT_PROPERTY);
        System.setProperty(PlaybackCoverFile.TEMP_ROOT_PROPERTY, coverRoot.toString());
        try {
            Path wav = directory.resolve("cover-track.wav");
            Files.write(wav, wavBytes(4096));
            Path plain = directory.resolve("plain-track.wav");
            Files.write(plain, wavBytes(128));
            byte[] cover = pngCover();
            List<AsmrLocalTrack> tracks = List.of(
                    new AsmrLocalTrack("saltasmr:local:7:1", "Covered", "Circle", "Album", "Circle",
                            wav, -1L, cover),
                    new AsmrLocalTrack("saltasmr:local:7:2", "Plain", "Circle", "Album", "Circle",
                            plain, -1L, null));
            AtomicInteger networkCalls = new AtomicInteger();
            Path[] localAudio = new Path[1];
            HostStreamAdapter adapter = new HostStreamAdapter(result, () -> true,
                    (uri, flags) -> {
                        networkCalls.incrementAndGet();
                        return Integer.valueOf(5);
                    },
                    (audioFile, flags) -> {
                        localAudio[0] = audioFile;
                        return Integer.valueOf(77);
                    });
            LocalPlaybackPlan plan = LocalPlaybackPlan.create(result.mediaFactory(), adapter, tracks);
            try {
                List<Object> items = plan.items();
                String[] covered = result.mediaFactory().read(items.get(0));
                String[] plainInfo = result.mediaFactory().read(items.get(1));
                Path coverPath = Path.of(covered[5]);
                check("local-cover.item-id", "saltasmr:local:7:1".equals(covered[0])
                        && "Covered".equals(covered[1]), "id=key kept for lyrics/UI");
                check("local-cover.path-is-flac", !covered[5].equals(wav.toString())
                                && PlaybackCoverFile.isPath(covered[5]) && Files.isRegularFile(coverPath),
                        "covered track path=generated cover FLAC");
                check("local-cover.binding", adapter.hasLocalBinding(covered[5])
                                && wav.equals(adapter.localBinding(covered[5])),
                        "cover FLAC path bound to the downloaded audio file");
                check("local-cover.plain-fallback", plain.toString().equals(plainInfo[5])
                                && !adapter.hasLocalBinding(plainInfo[5]),
                        "no cover -> direct local audio path and no binding");
                byte[] flac = Files.readAllBytes(coverPath);
                check("local-cover.flac-magic", flac.length > 42 && flac[0] == 'f' && flac[1] == 'L'
                                && flac[2] == 'a' && flac[3] == 'C',
                        flac.length + " bytes, fLaC cover container");
                check("local-cover.flac-picture", containsBytes(flac,
                                "image/png".getBytes(StandardCharsets.US_ASCII)) && containsBytes(flac, cover),
                        "FLAC PICTURE block embeds the cover image bytes");

                Object stream = interceptorCreateStream(loader, adapter, items.get(0));
                check("local-cover.interceptor-local", stream != null
                                && kotlinResult(loader, stream, "isSuccess-impl")
                                && wav.equals(localAudio[0]) && networkCalls.get() == 0,
                        "interceptor created a native stream from local audio, no network factory call");

                long total = Files.size(wav);
                byte[] all = Files.readAllBytes(wav);
                LocalFileRanges.Result head = LocalFileRanges.read(wav, "bytes=0-1023");
                check("local-cover.range-0-1023", head.status() == 206 && head.total() == total
                                && head.first() == 0 && head.last() == 1023
                                && Arrays.equals(head.body(), Arrays.copyOfRange(all, 0, 1024))
                                && ("bytes 0-1023/" + total).equals(head.contentRange()),
                        "206 + Content-Range, bytes match local file");
                LocalFileRanges.Result openEnded = LocalFileRanges.read(wav, "bytes=1000-");
                check("local-cover.range-1000-end", openEnded.status() == 206
                                && openEnded.first() == 1000 && openEnded.last() == total - 1
                                && Arrays.equals(openEnded.body(),
                                Arrays.copyOfRange(all, 1000, (int) total)),
                        "open-ended range -> 206 to EOF, seek position honored");
                LocalFileRanges.Result unsatisfiable = LocalFileRanges.read(wav, "bytes=" + total + "-");
                check("local-cover.range-416", unsatisfiable.status() == 416
                                && ("bytes */" + total).equals(unsatisfiable.contentRange()),
                        "out-of-bounds range -> 416 Content-Range");
                LocalFileRanges.Result suffix = LocalFileRanges.read(wav, "bytes=-256");
                check("local-cover.range-suffix", suffix.status() == 206
                                && Arrays.equals(suffix.body(),
                                Arrays.copyOfRange(all, (int) total - 256, (int) total)),
                        "suffix range -> 206 last 256 bytes");
                LocalFileRanges.Result whole = LocalFileRanges.readAll(wav);
                check("local-cover.range-full", whole.status() == 200
                                && Arrays.equals(whole.body(), all), "full local read -> 200");
                check("local-cover.no-network", networkCalls.get() == 0,
                        "no network stream factory calls for local cover playback");

                plan.close();
                plan.close();
                check("local-cover.close-idempotent", !adapter.hasLocalBinding(covered[5])
                                && !Files.exists(coverPath),
                        "binding removed, cover FLAC cleaned, repeated close safe");
            } finally {
                plan.close();
                adapter.close();
            }

            List<AsmrLocalTrack> invalid = List.of(new AsmrLocalTrack("saltasmr:local:7:3", "Bad",
                    "Circle", "Album", "Circle", wav, -1L, new byte[]{1, 2, 3}));
            HostStreamAdapter fallbackAdapter = new HostStreamAdapter(result, () -> true,
                    (uri, flags) -> Integer.valueOf(5), (audioFile, flags) -> Integer.valueOf(77));
            LocalPlaybackPlan fallback = LocalPlaybackPlan.create(result.mediaFactory(),
                    fallbackAdapter, invalid);
            try {
                String[] info = result.mediaFactory().read(fallback.items().get(0));
                check("local-cover.invalid-fallback", wav.toString().equals(info[5])
                                && !fallback.hasCovers() && !fallbackAdapter.hasLocalBinding(info[5]),
                        "unusable cover bytes -> direct local audio, no error");
            } finally {
                fallback.close();
                fallbackAdapter.close();
            }
        } finally {
            if (previousTempRoot == null) {
                System.clearProperty(PlaybackCoverFile.TEMP_ROOT_PROPERTY);
            } else {
                System.setProperty(PlaybackCoverFile.TEMP_ROOT_PROPERTY, previousTempRoot);
            }
            deleteTree(directory);
        }
    }

    // ------------------------------------------------------- shutdown / threads

    /** LoopbackRangeServer: close releases the port, joins accept, and stops every worker pool. */
    private static void verifyServerShutdown(LoopbackRangeServer server) throws Exception {
        int port = server.port();
        MediaLease lease = new MediaLease(new URI("https://api.asmr.one/api-data"), Map.of(),
                FIXTURE_BYTES, Instant.now().plusSeconds(60));
        URI local = server.register(lease);
        List<Thread> before = liveThreads("saltasmr-range-");
        check("shutdown.server-threads-daemon", !before.isEmpty()
                        && before.stream().allMatch(Thread::isDaemon),
                describeThreads(before));
        server.close();
        server.close();
        check("shutdown.server-idempotent", true, "second close returned without exception");
        check("shutdown.server-availability", !server.isAvailable(local), "lease unavailable after close");
        boolean refused = false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
        } catch (IOException expected) {
            refused = true;
        }
        check("shutdown.server-port-closed", refused, "127.0.0.1:" + port + " refuses connections");
        boolean registerRejected = false;
        try {
            server.register(new MediaLease(new URI("https://api.asmr.one/api-data"), Map.of(),
                    FIXTURE_BYTES, Instant.now().plusSeconds(60)));
        } catch (IllegalStateException expected) {
            registerRejected = true;
        }
        check("shutdown.server-register-rejected", registerRejected,
                "register after close throws IllegalStateException");
        check("shutdown.range-threads-gone", awaitNoThreads("saltasmr-range-", 3000),
                "listener/worker/deadline threads terminated");
    }

    /** RequestScope owns process-lifetime static helpers; every such thread must be daemon. */
    private static void verifyRequestScopeThreads() throws Exception {
        try (RequestScope scope = new RequestScope(() -> true, 5000)) {
            List<Thread> timers = liveThreads("saltasmr-network-deadlines");
            check("shutdown.requestscope-timer-daemon", !timers.isEmpty()
                            && timers.stream().allMatch(Thread::isDaemon),
                    describeThreads(timers));
            scope.check();
        }
        List<Thread> disconnects = liveThreads("saltasmr-network-disconnect");
        check("shutdown.requestscope-disconnect-daemon",
                disconnects.stream().allMatch(Thread::isDaemon),
                describeThreads(disconnects));
    }

    /** Final audit: no plugin worker survives close, and no non-daemon saltasmr thread remains. */
    private static void verifyFinalThreadAudit() throws Exception {
        boolean rangeGone = awaitNoThreads("saltasmr-range-", 3000);
        boolean watcherGone = awaitNoThreads("saltasmr-permission-watch", 3000);
        boolean coverGone = awaitNoThreads("saltasmr-cover-refresh", 2000);
        boolean retireGone = awaitNoThreads("saltasmr-cover-retire", 3000);
        boolean cacheGone = awaitNoThreads("saltasmr-media-cache", 3000);
        check("shutdown.no-plugin-worker-threads",
                rangeGone && watcherGone && coverGone && retireGone && cacheGone,
                "range listener/workers, permission watcher, cover timers and media cache thread are gone");
        List<Thread> live = liveThreads("saltasmr-");
        boolean allDaemon = live.stream().allMatch(Thread::isDaemon);
        check("shutdown.all-daemon", allDaemon,
                live.size() + " remaining saltasmr thread(s), all daemon: " + describeThreads(live));
    }

    private static List<Thread> liveThreads(String prefix) {
        List<Thread> result = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(prefix)) result.add(thread);
        }
        return result;
    }

    private static String describeThreads(List<Thread> threads) {
        List<String> names = new ArrayList<>();
        for (Thread thread : threads) {
            names.add(thread.getName() + "(daemon=" + thread.isDaemon() + ")");
        }
        return names.toString();
    }

    private static List<Thread> awaitThreads(String prefix, int minimum, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        List<Thread> threads = liveThreads(prefix);
        while (threads.size() < minimum && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
            threads = liveThreads(prefix);
        }
        return threads;
    }

    private static boolean awaitNoThreads(String prefix, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (liveThreads(prefix).isEmpty()) return true;
            Thread.sleep(25);
        }
        return liveThreads(prefix).isEmpty();
    }

    private static String sha256File(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // -------------------------------------------------------------- loopback

    private static void verifyLoopback(LoopbackRangeServer server, FakeUpstream upstream) throws Exception {
        byte[] fixture = upstream.data();
        int total = fixture.length;
        Instant expiry = Instant.now().plusSeconds(120);
        MediaLease lease = new MediaLease(new URI("https://upstream.test/data"),
                Map.of("User-Agent", "SaltAsmrProbe/1.0"), total, expiry);
        URI local = server.register(lease);
        check("loopback.register", local.getScheme().equals("http")
                && local.getHost().equals("127.0.0.1") && local.getPort() == server.port()
                && local.getRawPath().matches("/media/[0-9a-f]{64}"), "http://127.0.0.1:<port>/media/<64hex>");
        check("loopback.isAvailable", server.isAvailable(local), "registered token available");

        Response head = request(local, "HEAD", null, Map.of());
        check("loopback.HEAD", head.code == 200 && head.contentLength == total,
                "HTTP " + head.code + " Content-Length=" + head.contentLength);

        Response zero = request(local, "GET", "bytes=0-0", Map.of());
        check("loopback.range-0-0", zero.code == 206 && zero.body.length == 1
                && zero.body[0] == fixture[0] && ("bytes 0-0/" + total).equals(zero.contentRange),
                "HTTP " + zero.code + " body=" + zero.body.length + " Content-Range=" + zero.contentRange);

        Response random = request(local, "GET", "bytes=1000-2999", Map.of());
        check("loopback.range-random", random.code == 206
                && Arrays.equals(random.body, Arrays.copyOfRange(fixture, 1000, 3000)),
                "HTTP " + random.code + " body=" + random.body.length);

        Response tail = request(local, "GET", "bytes=-128", Map.of());
        check("loopback.range-tail", tail.code == 206 && Arrays.equals(tail.body,
                Arrays.copyOfRange(fixture, total - 128, total)),
                "HTTP " + tail.code + " body=" + tail.body.length);

        Response openEnded = request(local, "GET", "bytes=" + (total - 100) + "-", Map.of());
        check("loopback.range-open-ended", openEnded.code == 206 && Arrays.equals(openEnded.body,
                Arrays.copyOfRange(fixture, total - 100, total)),
                "HTTP " + openEnded.code + " body=" + openEnded.body.length);

        Response unsatisfiable = request(local, "GET", "bytes=" + total + "-", Map.of());
        check("loopback.range-416", unsatisfiable.code == 416
                && ("bytes */" + total).equals(unsatisfiable.contentRange),
                "HTTP " + unsatisfiable.code + " Content-Range=" + unsatisfiable.contentRange);

        // The private transport must never forward client headers to the upstream.
        request(local, "GET", "bytes=0-9", Map.of("X-Client-Secret", "leak-me", "User-Agent", "ProbeClient/9"));
        Headers seen = upstream.lastRequestHeaders();
        check("loopback.header-isolation", seen != null
                && seen.containsKey("X-client-secret") == false
                && "SaltAsmrProbe/1.0".equals(seen.getFirst("User-agent")),
                "client secret absent, lease User-Agent forwarded");

        // A cross-host redirect is rejected; a same-host redirect is followed.
        MediaLease crossHost = new MediaLease(new URI("https://upstream.test/redirect-cross"),
                Map.of(), total, Instant.now().plusSeconds(120));
        URI crossLocal = server.register(crossHost);
        Response cross = request(crossLocal, "GET", "bytes=0-0", Map.of());
        check("loopback.cross-host-redirect", cross.code == 502, "HTTP " + cross.code);
        MediaLease sameHost = new MediaLease(new URI("https://upstream.test/redirect-same"),
                Map.of(), total, Instant.now().plusSeconds(120));
        URI sameLocal = server.register(sameHost);
        Response same = request(sameLocal, "GET", "bytes=0-0", Map.of());
        check("loopback.same-host-redirect", same.code == 206 && same.body.length == 1,
                "HTTP " + same.code);

        // Unknown content length: the host's own first probe is bytes=0-0, so length stays lazy.
        MediaLease unknown = MediaLease.unknownLength(new URI("https://upstream.test/unknown"),
                Map.of(), Instant.now().plusSeconds(120));
        URI unknownLocal = server.register(unknown);
        Response discovered = request(unknownLocal, "GET", "bytes=0-0", Map.of());
        check("loopback.lazy-length", discovered.code == 206 && discovered.body.length == 1
                && ("bytes 0-0/" + total).equals(discovered.contentRange),
                "HTTP " + discovered.code + " Content-Range=" + discovered.contentRange);
        Response lazyRandom = request(unknownLocal, "GET", "bytes=7-8", Map.of());
        check("loopback.lazy-length-range", lazyRandom.code == 206 && lazyRandom.body.length == 2,
                "HTTP " + lazyRandom.code + " body=" + lazyRandom.body.length);

        // Expiry is enforced server-side; a lease beyond the transport policy is rejected.
        MediaLease shortLease = new MediaLease(new URI("https://upstream.test/data"), Map.of(),
                total, Instant.now().plusMillis(400));
        URI shortLocal = server.register(shortLease);
        Thread.sleep(900);
        Response expired = request(shortLocal, "GET", "bytes=0-0", Map.of());
        check("loopback.expiry", expired.code == 404, "HTTP " + expired.code);
        check("loopback.expiry-availability", !server.isAvailable(shortLocal), "expired token unavailable");
        boolean longLeaseRejected;
        try {
            server.register(new MediaLease(new URI("https://upstream.test/data"), Map.of(), total,
                    Instant.now().plusSeconds(2 * 24 * 3600)));
            longLeaseRejected = false;
        } catch (IllegalArgumentException expected) {
            longLeaseRejected = true;
        }
        check("loopback.lease-lifetime", longLeaseRejected, "over-long lease rejected");

        server.revoke(local);
        check("loopback.revoke", !server.isAvailable(local), "token revoked");
        Response revoked = request(local, "GET", "bytes=0-0", Map.of());
        check("loopback.revoke-rejected", revoked.code == 404, "HTTP " + revoked.code);

        ByteRange struct = ByteRange.parse("bytes=0-0", total);
        check("ByteRange.parse", struct.first() == 0 && struct.last() == 0 && struct.length() == 1,
                "bytes=0-0 -> [0,0]");
    }

    private static void verifyLeasePolicy() {
        check("MediaLease.rejects-http", throwsIllegal(() -> new MediaLease(
                new URI("http://upstream.test/data"), Map.of(), 10, Instant.now().plusSeconds(60))),
                "plain HTTP upstream rejected");
        check("MediaLease.rejects-credentials", throwsIllegal(() -> new MediaLease(
                new URI("https://user:pass@upstream.test/data"), Map.of(), 10,
                Instant.now().plusSeconds(60))), "userinfo rejected");
        check("MediaLease.rejects-unsafe-header", throwsIllegal(() -> new MediaLease(
                new URI("https://upstream.test/data"), Map.of("X-Evil", "1"), 10,
                Instant.now().plusSeconds(60))), "non-whitelisted header rejected");
        check("MediaLease.rejects-header-injection", throwsIllegal(() -> new MediaLease(
                new URI("https://upstream.test/data"), Map.of("User-Agent", "a\r\nX: y"), 10,
                Instant.now().plusSeconds(60))), "CRLF header rejected");
    }

    private static boolean throwsIllegal(Body body) {
        try {
            body.run();
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        } catch (Exception unexpected) {
            return false;
        }
    }

    private static void verifyCoverFile() throws Exception {
        Path root = Path.of("build", "probe-tmp").toAbsolutePath();
        Files.createDirectories(root);
        System.setProperty(PlaybackCoverFile.TEMP_ROOT_PROPERTY, root.toString());
        // 32x16 PNG header is enough for the cover container test.
        byte[] png = new byte[33];
        System.arraycopy(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10}, 0, png, 0, 8);
        png[11] = 13;
        png[12] = 'I';
        png[13] = 'H';
        png[14] = 'D';
        png[15] = 'R';
        png[16] = 0;
        png[17] = 0;
        png[18] = 0;
        png[19] = 32;
        png[20] = 0;
        png[21] = 0;
        png[22] = 0;
        png[23] = 16;
        PlaybackCoverFile cover = PlaybackCoverFile.create(png);
        Path path = Path.of(cover.path());
        check("PlaybackCoverFile.create", Files.isRegularFile(path) && PlaybackCoverFile.isPath(cover.path()),
                "metadata-only FLAC materialized under build/probe-tmp");
        byte[] bytes = Files.readAllBytes(path);
        check("PlaybackCoverFile.flac", bytes.length > 42 && bytes[0] == 'f' && bytes[1] == 'L'
                && bytes[2] == 'a' && bytes[3] == 'C', bytes.length + " bytes, fLaC container");
        cover.close();
        check("PlaybackCoverFile.close", !Files.exists(path) && !Files.exists(path.getParent()),
                "owned temp file and directory removed");
        Files.deleteIfExists(root);
    }

    // ------------------------------------------------------------------ HTTP

    private record Response(int code, String contentRange, long contentLength, byte[] body) { }

    private static Response request(URI uri, String method, String range, Map<String, String> headers)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection(java.net.Proxy.NO_PROXY);
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(8000);
            connection.setUseCaches(false);
            if (range != null) connection.setRequestProperty("Range", range);
            for (Map.Entry<String, String> header : headers.entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
            int code = connection.getResponseCode();
            InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            byte[] body = stream == null ? new byte[0] : readAll(stream);
            return new Response(code, connection.getHeaderField("Content-Range"),
                    connection.getContentLengthLong(), body);
        } finally {
            connection.disconnect();
        }
    }

    // -------------------------------------------------- login media authorization

    /**
     * Logged-in ASMR.ONE may return {@code https://api.asmr.one/api/media/stream/...}, which needs
     * {@code Authorization: Bearer <jwt>}. These checks prove the header reaches exactly that host,
     * is rejected for CDN hosts and never crosses a redirect boundary.
     */
    private static void verifyAuthHeaderPolicy(LoopbackRangeServer server, FakeUpstream upstream)
            throws Exception {
        String token = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJwcm9iZSJ9.c2lnbmF0dXJlLXZhbHVl";
        String bearer = "Bearer " + token;
        URI apiUpstream = new URI("https://api.asmr.one/api-data");
        URI cdnUpstream = new URI("https://raw.kiko-play-niptan.one/api-data");
        Map<String, String> headers = Map.of("User-Agent", "SaltAsmrProbe/1.0", "Authorization", bearer);
        check("auth.api-host.allowed", MediaLease.allowsAuthorization(apiUpstream),
                "Bearer allowed for https://api.asmr.one");
        check("auth.cdn-host.denied", !MediaLease.allowsAuthorization(cdnUpstream),
                "Bearer denied for raw.kiko-play-niptan.one and other CDN hosts");

        MediaLease apiLease = new MediaLease(apiUpstream, headers, FIXTURE_BYTES,
                Instant.now().plusSeconds(120));
        check("auth.api-host.lease", true, "api.asmr.one + Bearer lease accepted");
        check("auth.lowercase-header", new MediaLease(apiUpstream,
                Map.of("authorization", bearer), FIXTURE_BYTES, Instant.now().plusSeconds(60)) != null,
                "header name is case-insensitive");
        URI apiLocal = server.register(apiLease);
        upstream.clearHeaders();
        Response apiResponse = request(apiLocal, "GET", "bytes=0-0", Map.of());
        Headers apiSeen = upstream.headersFor("/api-data");
        check("auth.api-host.forwarded", apiResponse.code == 206 && apiSeen != null
                        && bearer.equals(apiSeen.getFirst("Authorization")),
                "upstream api.asmr.one fixture received Authorization: Bearer <jwt>");

        check("auth.cdn-host.rejected", throwsIllegal(() -> new MediaLease(cdnUpstream,
                        Map.of("Authorization", bearer), FIXTURE_BYTES, Instant.now().plusSeconds(60))),
                "CDN host + Authorization -> IllegalArgumentException");

        List<String> invalidValues = List.of(
                "Basic " + token,
                "Bearer",
                "bearer " + token,
                "Bearer " + token + " extra",
                "Bearer " + token + "\r\nX-Injected: 1",
                "Bearer " + "a".repeat(MediaLease.MAX_AUTHORIZATION_LENGTH));
        int rejected = 0;
        for (String value : invalidValues) {
            if (rejectedWithoutEcho(apiUpstream, value)) rejected++;
        }
        check("auth.invalid-values", rejected == invalidValues.size(),
                rejected + "/" + invalidValues.size() + " malformed/overlong values rejected without echo");

        // Cross-host redirect: the hop is rejected before any request reaches the other host.
        MediaLease crossLease = new MediaLease(new URI("https://api.asmr.one/api-redirect-cross"),
                headers, FIXTURE_BYTES, Instant.now().plusSeconds(120));
        URI crossLocal = server.register(crossLease);
        upstream.clearHeaders();
        Response crossResponse = request(crossLocal, "GET", "bytes=0-0", Map.of());
        Headers evilSeen = upstream.headersFor("/evil-data");
        check("auth.cross-host-redirect-blocked", crossResponse.code == 502 && evilSeen == null,
                "HTTP " + crossResponse.code + ", cross-host target never contacted");

        // Same-host redirect keeps the credential (the lease host is unchanged).
        MediaLease sameLease = new MediaLease(new URI("https://api.asmr.one/api-redirect-same"),
                headers, FIXTURE_BYTES, Instant.now().plusSeconds(120));
        URI sameLocal = server.register(sameLease);
        upstream.clearHeaders();
        Response sameResponse = request(sameLocal, "GET", "bytes=0-0", Map.of());
        Headers sameSeen = upstream.headersFor("/api-data");
        check("auth.same-host-redirect-retained", sameResponse.code == 206 && sameSeen != null
                        && bearer.equals(sameSeen.getFirst("Authorization")),
                "HTTP " + sameResponse.code + ", same-host hop retained Authorization");

        // CDN playback without credentials still works (no regression for anonymous/CDN media).
        MediaLease cdnLease = new MediaLease(cdnUpstream, Map.of("User-Agent", "SaltAsmrProbe/1.0"),
                FIXTURE_BYTES, Instant.now().plusSeconds(120));
        URI cdnLocal = server.register(cdnLease);
        upstream.clearHeaders();
        Response cdnResponse = request(cdnLocal, "GET", "bytes=0-0", Map.of());
        Headers cdnSeen = upstream.headersFor("/api-data");
        check("auth.cdn-no-credential", cdnResponse.code == 206 && cdnSeen != null
                        && cdnSeen.getFirst("Authorization") == null,
                "CDN lease plays without Authorization");

        Map<String, String> mixed = Map.of("User-Agent", "SaltAsmrProbe/1.0", "Authorization", bearer);
        check("auth.sanitize.api-keeps", bearer.equals(MediaLease.sanitizeHeaders(apiUpstream, mixed)
                        .get("Authorization")), "HostPlayback keeps the token for api.asmr.one");
        Map<String, String> sanitized = MediaLease.sanitizeHeaders(cdnUpstream, mixed);
        check("auth.sanitize.cdn-drops", !sanitized.containsKey("Authorization")
                        && "SaltAsmrProbe/1.0".equals(sanitized.get("User-Agent")),
                "HostPlayback drops the token for CDN hosts but keeps safe headers");
        check("auth.sanitize.cdn-lease", new MediaLease(cdnUpstream, sanitized, FIXTURE_BYTES,
                Instant.now().plusSeconds(60)) != null, "sanitized CDN lease constructs");
    }

    private static boolean rejectedWithoutEcho(URI upstream, String value) {
        try {
            new MediaLease(upstream, Map.of("Authorization", value), FIXTURE_BYTES,
                    Instant.now().plusSeconds(60));
            return false;
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            return message != null && !message.contains(value)
                    && !message.contains("eyJhbGciOiJIUzI1NiJ9");
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        try (InputStream body = input) {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = body.read(buffer)) >= 0) {
                if (read > 0) result.write(buffer, 0, read);
            }
            return result.toByteArray();
        }
    }

    private static byte[] fixture() {
        byte[] data = new byte[FIXTURE_BYTES];
        for (int index = 0; index < data.length; index++) {
            data[index] = (byte) (index * 31 + 7);
        }
        return data;
    }

    /** Controlled upstream fixture. Only the plugin's loopback server talks to it. */
    private static final class FakeUpstream implements AutoCloseable {
        private final byte[] data;
        private final HttpServer server;
        private final Map<String, Headers> lastHeaders = new ConcurrentHashMap<>();
        private final AtomicInteger openCount = new AtomicInteger();

        FakeUpstream(byte[] data) throws IOException {
            this.data = data;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/data", this::handle);
            server.createContext("/unknown", this::handle);
            server.createContext("/redirect-same", exchange -> {
                record(exchange);
                exchange.getResponseHeaders().set("Location", "/data");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            server.createContext("/redirect-cross", exchange -> {
                record(exchange);
                exchange.getResponseHeaders().set("Location", "https://evil.test/data");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            // Login-state media: api.asmr.one stream proxy and CDN hosts.
            server.createContext("/api-data", this::handle);
            server.createContext("/api-redirect-same", exchange -> {
                record(exchange);
                exchange.getResponseHeaders().set("Location", "/api-data");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            server.createContext("/api-redirect-cross", exchange -> {
                record(exchange);
                exchange.getResponseHeaders().set("Location", "https://evil.test/evil-data");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            server.createContext("/evil-data", exchange -> {
                record(exchange);
                exchange.getResponseHeaders().set("Content-Length", Integer.toString(data.length));
                exchange.sendResponseHeaders(200, data.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(data);
                }
                exchange.close();
            });
            server.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "saltasmr-probe-upstream");
                thread.setDaemon(true);
                return thread;
            }));
            server.start();
        }

        byte[] data() {
            return data;
        }

        Headers lastRequestHeaders() {
            return lastHeaders.get("/data");
        }

        Headers headersFor(String path) {
            return lastHeaders.get(path);
        }

        void clearHeaders() {
            lastHeaders.clear();
        }

        int openCount() {
            return openCount.get();
        }

        void resetOpenCount() {
            openCount.set(0);
        }

        private void record(HttpExchange exchange) {
            lastHeaders.put(exchange.getRequestURI().getPath(), exchange.getRequestHeaders());
        }

        HttpURLConnection open(URI uri) throws IOException {
            openCount.incrementAndGet();
            // Test seam: production media leases are HTTPS; this fixture is plain loopback HTTP.
            String path = uri.getRawPath() == null ? "/data" : uri.getRawPath();
            URL url = new URL("http://127.0.0.1:" + server.getAddress().getPort() + path);
            return (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        }

        private void handle(HttpExchange exchange) throws IOException {
            record(exchange);
            String range = exchange.getRequestHeaders().getFirst("Range");
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Content-Length", Integer.toString(data.length));
                exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            int first = 0;
            int last = data.length - 1;
            int code = 200;
            if (range != null) {
                ByteRange parsed;
                try {
                    parsed = ByteRange.parse(range, data.length);
                } catch (IllegalArgumentException invalid) {
                    exchange.getResponseHeaders().set("Content-Range", "bytes */" + data.length);
                    exchange.sendResponseHeaders(416, -1);
                    exchange.close();
                    return;
                }
                first = (int) parsed.first();
                last = (int) parsed.last();
                code = 206;
                exchange.getResponseHeaders().set("Content-Range",
                        "bytes " + first + "-" + last + "/" + data.length);
            }
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            int length = last - first + 1;
            exchange.sendResponseHeaders(code, length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(data, first, length);
            }
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
