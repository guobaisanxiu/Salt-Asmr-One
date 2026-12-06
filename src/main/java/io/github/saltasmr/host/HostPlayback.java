/*
 * Salt ASMR One - host integration.
 *
 * The queue/engine assembly in this file is ported from Salt Extend Online
 * (https://github.com/YGHFv/Salt-Extend-Online), Copyright (C) Salt Extend Online
 * contributors, GNU GPL v3.0. Rewritten for Salt ASMR One; see docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.host;

import com.xuncorp.spw.workshop.api.hook.HookRegistrar;
import io.github.saltasmr.media.AsmrLocalTrack;
import io.github.saltasmr.media.AsmrMedia;
import io.github.saltasmr.nativeui.NativeUiLog;
import io.github.saltasmr.playback.AsmrPlayback;
import io.github.saltasmr.transport.LoopbackRangeServer;
import io.github.saltasmr.transport.MediaLease;
import io.github.saltasmr.transport.UpstreamProxy;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * {@link AsmrPlayback} implementation backed by Salt's native play queue and a private loopback
 * range transport.
 *
 * <p>Flow: probe host ABI -> loopback range server -> stream interceptor adapter -> engine link ->
 * per-track {@code PiscesMediaItem} with a private/cover path -> native
 * {@code setPlaybackQueue/addToPlay} + {@code play}.</p>
 *
 * <p>Threading: {@link #replaceQueue}/{@link #playNow} may run on a worker thread and perform disk
 * and network preparation; they must not be called on the UI thread. {@link #close()} is
 * idempotent.</p>
 */
public final class HostPlayback implements AsmrPlayback {
    /** Salt's native queue limit used as the plugin queue bound. */
    public static final int MAX_TRACKS = 10000;
    private static final String PATH_SCHEME = "saltasmr://media/";
    private static final String ID_PREFIX = "saltasmr:";
    private static final Duration LEASE_LIFETIME = Duration.ofHours(6);
    private static final long PERMISSION_POLL_MILLIS = 500;

    private record Prepared(AsmrMedia media, PlaybackCoverFile cover, String path, URI local, Object item) { }

    private final HostProbe.Result probe;
    private final HostProbe.Abi abi;
    private final BooleanSupplier permissionGranted;
    private final LoopbackRangeServer transport;
    private final HostStreamAdapter adapter;
    private final HostEngineLink engineLink;
    private final PlaybackStartBindings startBindings;
    private final PlaybackCoverRefresh coverRefresh;
    private final ScheduledExecutorService permissionWatcher;
    private final ScheduledExecutorService coverTimers;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lock = new Object();
    private List<Prepared> retained = new ArrayList<>();
    /** Current local-playback resources (cover FLACs + local audio bindings), if any. */
    private LocalPlaybackPlan localPlan;

    private HostPlayback(HostProbe.Result probe, BooleanSupplier permissionGranted,
                         LoopbackRangeServer transport, HostStreamAdapter adapter, HostEngineLink engineLink,
                         PlaybackStartBindings startBindings) {
        this.probe = probe;
        this.abi = probe.abi();
        this.permissionGranted = permissionGranted;
        this.transport = transport;
        this.adapter = adapter;
        this.engineLink = engineLink;
        this.startBindings = startBindings;
        this.coverRefresh = new PlaybackCoverRefresh(new PlaybackCoverRefresh.Host() {
            @Override
            public PlaybackCoverRefresh.Selection selection() throws ReflectiveOperationException {
                Object player = engineLink.playerOrNull();
                if (player == null) return null;
                Object item = abi.playerCurrentItem.invoke(player);
                if (item == null) return null;
                return new PlaybackCoverRefresh.Selection(
                        (String) abi.itemId.invoke(item), (String) abi.itemPath.invoke(item));
            }

            @Override
            public void refresh() throws ReflectiveOperationException {
                Object controller = controller();
                abi.controllerRefreshCover.invoke(controller);
            }
        }, javax.swing.SwingUtilities::invokeLater);
        this.permissionWatcher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "saltasmr-permission-watch");
            thread.setDaemon(true);
            return thread;
        });
        this.coverTimers = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "saltasmr-cover-refresh");
            thread.setDaemon(true);
            return thread;
        });
        this.permissionWatcher.scheduleWithFixedDelay(() -> {
            if (!permitted()) {
                try {
                    close();
                } catch (RuntimeException ignored) {
                    // Close is best effort from the watchdog.
                }
            }
        }, PERMISSION_POLL_MILLIS, PERMISSION_POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Opens the host playback port: verifies the host profile, starts the private transport,
     * installs the stream interceptor hook and connects the engine.
     *
     * <p>Upstream proxy policy resolves from {@code saltasmr.proxy.mode} /
     * {@code http(s).proxyHost} system properties, then the JDK system proxy selector. The plugin
     * should prefer {@link #open(BooleanSupplier, HookRegistrar, UpstreamProxy)} so its own
     * configuration is authoritative.</p>
     *
     * @param permissionGranted synchronous {@code CLASS_TRANSFORM} grant query
     * @param hooks              official hook registrar (may be null; start hooks are then skipped)
     * @throws Exception host profile mismatch, hook registration failure or engine attachment failure
     */
    public static AsmrPlayback open(BooleanSupplier permissionGranted, HookRegistrar hooks) throws Exception {
        return openInternal(permissionGranted, hooks, UpstreamProxy.fromSystemProperties(), null, 0);
    }

    /**
     * Proxy-aware open overload; the frozen two-argument contract delegates here.
     *
     * @param upstreamProxy outbound proxy policy for validated HTTPS media targets
     */
    public static AsmrPlayback open(BooleanSupplier permissionGranted, HookRegistrar hooks,
                                    UpstreamProxy upstreamProxy) throws Exception {
        return openInternal(permissionGranted, hooks, upstreamProxy, null, 0);
    }

    /**
     * Opens with a plugin-owned audio cache.
     *
     * @param cacheDir        audio cache root (e.g. {@code <plugin-data>/audio-cache}); created
     *                        lazily, cache failures fall back to direct upstream reads
     * @param cacheLimitBytes byte budget; {@code 0} disables the cache
     */
    public static AsmrPlayback open(BooleanSupplier permissionGranted, HookRegistrar hooks,
                                    java.nio.file.Path cacheDir, long cacheLimitBytes) throws Exception {
        return openInternal(permissionGranted, hooks, UpstreamProxy.fromSystemProperties(),
                cacheDir, cacheLimitBytes);
    }

    /** Proxy + audio cache overload. */
    public static AsmrPlayback open(BooleanSupplier permissionGranted, HookRegistrar hooks,
                                    UpstreamProxy upstreamProxy, java.nio.file.Path cacheDir,
                                    long cacheLimitBytes) throws Exception {
        return openInternal(permissionGranted, hooks, upstreamProxy, cacheDir, cacheLimitBytes);
    }

    private static AsmrPlayback openInternal(BooleanSupplier permissionGranted, HookRegistrar hooks,
                                             UpstreamProxy upstreamProxy, java.nio.file.Path cacheDir,
                                             long cacheLimitBytes) throws Exception {
        Objects.requireNonNull(permissionGranted, "permissionGranted");
        Objects.requireNonNull(upstreamProxy, "upstreamProxy");
        if (!permissionGranted.getAsBoolean()) {
            throw new SecurityException("CLASS_TRANSFORM not granted");
        }
        ClassLoader loader = HostPlayback.class.getClassLoader();
        HostProbe.Result probe = HostProbe.inspect(loader);
        if (!probe.matched() || probe.abi() == null || probe.mediaFactory() == null) {
            throw new IllegalStateException(probe.detail());
        }
        LoopbackRangeServer transport = cacheDir == null
                ? new LoopbackRangeServer(permissionGranted, upstreamProxy)
                : new LoopbackRangeServer(permissionGranted, upstreamProxy, cacheDir, cacheLimitBytes);
        try {
            HostStreamAdapter adapter = new HostStreamAdapter(probe, permissionGranted, new NativeStreamFactory(loader));
            try {
                HostEngineLink engineLink = new HostEngineLink(probe, adapter, permissionGranted);
                PlaybackStartBindings startBindings = PlaybackStartBindings.install(loader, probe, hooks, permissionGranted);
                HostPlayback playback = new HostPlayback(probe, permissionGranted, transport, adapter,
                        engineLink, startBindings);
                try {
                    engineLink.connect(hooks == null ? null : HostEngineLink.hooks(hooks));
                    return playback;
                } catch (Exception failure) {
                    playback.close();
                    throw failure;
                }
            } catch (Exception | LinkageError failure) {
                adapter.close();
                throw failure;
            }
        } catch (Exception | LinkageError failure) {
            transport.close();
            throw failure;
        }
    }

    @Override
    public boolean isAvailable() {
        return !closed.get() && probe.matched() && permitted() && engineLink.isLinked();
    }

    @Override
    public int maxTracks() {
        return MAX_TRACKS;
    }

    @Override
    public long cacheBytes() {
        return transport.cacheBytes();
    }

    @Override
    public long cacheLimitBytes() {
        return transport.cacheLimitBytes();
    }

    @Override
    public void setCacheLimit(long bytes) {
        if (bytes < io.github.saltasmr.transport.MediaDiskCache.UNLIMITED_LIMIT_BYTES) {
            throw new IllegalArgumentException("Invalid media cache limit");
        }
        transport.setCacheLimit(bytes);
    }

    @Override
    public void clearCache() {
        transport.clearCache();
    }

    @Override
    public byte[] cacheImage(String key) {
        return transport.cacheImage(key);
    }

    @Override
    public void putCacheImage(String key, byte[] data) {
        transport.putCacheImage(key, data);
    }

    @Override
    public void replaceQueue(List<AsmrMedia> tracks, int startIndex) throws Exception {
        List<AsmrMedia> media = validateTracks(tracks);
        if (startIndex < 0 || startIndex >= media.size()) {
            throw new IndexOutOfBoundsException("startIndex outside queue");
        }
        requireActive();
        engineLink.ensureAttached();
        requireActive();
        List<Prepared> prepared = new ArrayList<>(media.size());
        try {
            for (AsmrMedia item : media) {
                prepared.add(prepare(item));
            }
            requireActive();
            List<Object> items = new ArrayList<>(prepared.size());
            for (Prepared entry : prepared) items.add(entry.item());
            submitReplacement(items, startIndex);
            ScheduleCoverRefresh refresh = new ScheduleCoverRefresh(prepared.get(startIndex));
            List<Prepared> previous;
            LocalPlaybackPlan previousLocal;
            synchronized (lock) {
                if (closed.get()) throw new IllegalStateException("Playback closed");
                previous = retained;
                retained = prepared;
                previousLocal = localPlan;
                localPlan = null;
                prepared = null;
            }
            releaseAll(previous);
            if (previousLocal != null) previousLocal.close();
            refresh.schedule();
        } catch (Exception | LinkageError failure) {
            if (prepared != null) releaseAll(prepared);
            throw failure;
        }
    }

    @Override
    public void playNow(List<AsmrMedia> tracks) throws Exception {
        List<AsmrMedia> media = validateTracks(tracks);
        requireActive();
        engineLink.ensureAttached();
        requireActive();
        List<Prepared> prepared = new ArrayList<>(media.size());
        try {
            for (AsmrMedia item : media) {
                prepared.add(prepare(item));
            }
            requireActive();
            Object controller = controller();
            List<Object> items = new ArrayList<>(prepared.size());
            for (Prepared entry : prepared) items.add(entry.item());
            PlaybackStartBindings.Submission action = () -> {
                requireActive();
                for (Object item : items) {
                    abi.controllerAddToPlay.invoke(controller, item);
                    requireActive();
                }
                abi.controllerPlay.invoke(controller);
            };
            if (startBindings != null) {
                startBindings.submit(items.get(0), action);
            } else {
                action.run();
            }
            List<Prepared> evicted = new ArrayList<>();
            synchronized (lock) {
                if (closed.get()) throw new IllegalStateException("Playback closed");
                retained.addAll(prepared);
                while (retained.size() > MAX_TRACKS) {
                    evicted.add(retained.remove(0));
                }
            }
            new ScheduleCoverRefresh(prepared.get(0)).schedule();
            prepared = null;
            releaseAll(evicted);
        } catch (Exception | LinkageError failure) {
            if (prepared != null) releaseAll(prepared);
            throw failure;
        }
    }

    @Override
    public void playLocal(List<AsmrLocalTrack> tracks, int startIndex) throws Exception {
        List<AsmrLocalTrack> local = LocalMediaItems.validate(tracks);
        if (startIndex < 0 || startIndex >= local.size()) {
            throw new IndexOutOfBoundsException("startIndex outside queue");
        }
        requireActive();
        engineLink.ensureAttached();
        requireActive();
        LocalPlaybackPlan plan = LocalPlaybackPlan.create(probe.mediaFactory(), adapter, local);
        try {
            requireActive();
            submitReplacement(plan.items(), startIndex);
            List<Prepared> previousOnline;
            LocalPlaybackPlan previousLocal;
            synchronized (lock) {
                if (closed.get()) throw new IllegalStateException("Playback closed");
                previousOnline = retained;
                retained = List.of();
                previousLocal = localPlan;
                localPlan = plan;
                plan = null;
            }
            releaseAll(previousOnline);
            if (previousLocal != null) previousLocal.close();
        } finally {
            if (plan != null) plan.close();
        }
    }

    private void submitReplacement(List<Object> items, int startIndex) throws ReflectiveOperationException {
        Object controller = controller();
        requireActive();
        if (startBindings != null) {
            startBindings.submit(items.get(startIndex),
                    () -> replaceAndPlay(controller, items, startIndex));
        } else {
            replaceAndPlay(controller, items, startIndex);
        }
    }

    private void replaceAndPlay(Object controller, List<Object> items, int startIndex)
            throws ReflectiveOperationException {
        if (items.isEmpty() || items.size() > MAX_TRACKS) {
            throw new IllegalArgumentException("Invalid queue size");
        }
        Objects.checkIndex(startIndex, items.size());
        requireActive();
        try {
            abi.controllerSetQueue.invoke(controller, List.copyOf(items), startIndex);
            requireActive();
            abi.controllerPlay.invoke(controller);
        } catch (InvocationTargetException failure) {
            // Internal host exceptions can contain local paths; do not publish the cause.
            throw new ReflectiveOperationException("Native queue replacement failed");
        }
    }

    private Prepared prepare(AsmrMedia media) throws Exception {
        MediaLease lease = lease(media);
        URI local;
        synchronized (lock) {
            if (closed.get()) throw new IllegalStateException("Playback closed");
            local = transport.register(lease);
        }
        String nonce = UUID.randomUUID().toString();
        PlaybackCoverFile cover = null;
        String path;
        if (media.hasCover()) {
            try {
                cover = PlaybackCoverFile.create(media.coverJpeg());
            } catch (IOException | RuntimeException ignored) {
                // Artwork failure must not prevent explicit audio playback.
                cover = null;
            }
        }
        if (cover != null) {
            synchronized (lock) {
                if (closed.get()) {
                    cover.close();
                    transport.revoke(local);
                    throw new IllegalStateException("Playback closed");
                }
                path = cover.path();
            }
        } else {
            path = PATH_SCHEME + nonce;
        }
        try {
            String itemId = ID_PREFIX + media.key() + ":" + nonce;
            Object item = probe.mediaFactory().create(itemId,
                    media.title(), media.artist(), media.album(), media.albumArtist(), path);
            // 0.2.7 诊断版：只记 id / 是否 cover / 路径 scheme，不记完整本地路径与媒体 URL。
            NativeUiLog.log("media: id=" + itemId + " cover=" + (cover != null ? "yes" : "no")
                    + " pathScheme=" + (cover != null ? "cover-file" : "loopback"));
            adapter.register(path, local);
            return new Prepared(media, cover, path, local, item);
        } catch (Exception | LinkageError failure) {
            adapter.unregister(path);
            transport.revoke(local);
            if (cover != null) cover.close();
            throw failure;
        }
    }

    private MediaLease lease(AsmrMedia media) {
        URI upstream;
        try {
            upstream = new URI(media.url());
        } catch (URISyntaxException failure) {
            throw new IllegalArgumentException("Invalid media URL");
        }
        // Callers may build one header map for a whole work; only api.asmr.one may receive the
        // bearer token. Dropping it for CDN hosts keeps logged-in playback working without ever
        // leaking credentials to a media edge.
        return new MediaLease(upstream, MediaLease.sanitizeHeaders(upstream, media.headers()),
                media.contentLength(), Instant.now().plus(LEASE_LIFETIME), media.key());
    }

    private List<AsmrMedia> validateTracks(List<AsmrMedia> tracks) {
        Objects.requireNonNull(tracks, "tracks");
        if (tracks.isEmpty()) throw new IllegalArgumentException("Empty track list");
        if (tracks.size() > MAX_TRACKS) throw new IllegalArgumentException("Too many tracks");
        List<AsmrMedia> copy = new ArrayList<>(tracks.size());
        for (AsmrMedia media : tracks) copy.add(Objects.requireNonNull(media, "track"));
        return copy;
    }

    private Object controller() throws ReflectiveOperationException {
        requireActive();
        Object instance = abi.controllerInstance.get(null);
        if (instance == null) throw new IllegalStateException("Playback controller unavailable");
        return instance;
    }

    private void releaseAll(List<Prepared> entries) {
        for (Prepared entry : entries) release(entry);
    }

    private void release(Prepared entry) {
        adapter.unregister(entry.path());
        if (entry.local() != null) transport.revoke(entry.local());
        if (entry.cover() != null) entry.cover().close();
    }

    /** One deferred cover refresh; the identity is rechecked on the UI thread before refreshing. */
    private final class ScheduleCoverRefresh {
        private final Prepared prepared;

        ScheduleCoverRefresh(Prepared prepared) {
            this.prepared = prepared;
        }

        void schedule() {
            if (prepared == null) return;
            String expectedPath = prepared.path();
            String expectedId;
            try {
                expectedId = (String) abi.itemId.invoke(prepared.item());
            } catch (ReflectiveOperationException | RuntimeException failure) {
                return;
            }
            Runnable send = () -> {
                if (closed.get() || !permitted()) return;
                coverRefresh.changed(expectedId, expectedPath, HostPlayback.this::isAvailable);
            };
            send.run();
            try {
                coverTimers.schedule(send, 700, TimeUnit.MILLISECONDS);
            } catch (RuntimeException rejected) {
                // Timer already shut down (close happened concurrently).
            }
        }
    }

    private boolean permitted() {
        try {
            return permissionGranted.getAsBoolean();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private void requireActive() {
        if (closed.get()) throw new IllegalStateException("Playback closed");
        if (!permitted()) {
            try {
                close();
            } catch (RuntimeException ignored) {
                // Fail closed.
            }
            throw new SecurityException("CLASS_TRANSFORM revoked");
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        permissionWatcher.shutdownNow();
        coverTimers.shutdownNow();
        List<Prepared> pending;
        LocalPlaybackPlan pendingLocal;
        synchronized (lock) {
            pending = retained;
            retained = List.of();
            pendingLocal = localPlan;
            localPlan = null;
        }
        releaseAll(pending);
        if (pendingLocal != null) pendingLocal.close();
        try {
            if (startBindings != null) startBindings.close();
        } finally {
            try {
                engineLink.close();
            } finally {
                transport.close();
            }
        }
    }

    /** Diagnostics only: never exposes URLs or credentials. */
    @Override
    public String toString() {
        return "HostPlayback[available=" + isAvailable() + ", closed=" + closed.get() + "]";
    }
}
