/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One. See docs/HOST_ABI_REPORT.md for provenance and changes.
 */
package io.github.saltasmr.host;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Private-path stream adapter for Salt's {@code BassStreamInterceptor}.
 *
 * <p>Only paths registered by this plugin are taken over. Every other path (local songs, other
 * plugins, streaming providers) returns {@code null} so the host continues down its normal
 * interceptor chain.</p>
 */
public final class HostStreamAdapter implements StreamBinding {
    private static final String SCHEME_PREFIX = "saltasmr://";
    private static final String LOCAL_PREFIX = "http://127.0.0.1:";

    @FunctionalInterface
    public interface StreamFactory {
        /** Raw (unboxed) Kotlin {@code Result<Int>} representation from HttpRangeBassStream. */
        Object create(URI localUri, int flags) throws Exception;

        default Object create(URI localUri, int flags, BooleanSupplier active) throws Exception {
            return create(localUri, flags);
        }

        default void revoke(URI localUri) { }

        default void close() { }
    }

    private final Map<String, URI> paths = new ConcurrentHashMap<>();
    private final Map<Object, ReversibleInterceptorLists> attachments = new IdentityHashMap<>();
    private final BooleanSupplier authorized;
    private final StreamFactory factory;
    private final Object interceptor;
    private final Method itemPath;
    private final Method box;
    private final Method ensureActive;
    private final Class<?> resultFailure;
    private final Method createFailure;
    private final Class<?> engineClass;
    private ReversibleInterceptorLists currentAttachment;
    private volatile boolean closed;

    public HostStreamAdapter(HostProbe.Result profile, BooleanSupplier authorized, StreamFactory factory)
            throws ReflectiveOperationException {
        if (!Objects.requireNonNull(profile).matched() || profile.abi() == null) {
            throw new IllegalArgumentException("Host profile not verified");
        }
        this.authorized = Objects.requireNonNull(authorized, "authorized");
        this.factory = Objects.requireNonNull(factory, "factory");
        HostProbe.Abi abi = profile.abi();
        this.engineClass = abi.engineClass;
        this.itemPath = abi.itemPath;
        Class<?> interceptorContract = abi.interceptorClass;
        this.box = Class.forName("kotlin.Result", false, abi.loader).getMethod("box-impl", Object.class);
        this.ensureActive = Class.forName("kotlinx.coroutines.JobKt", false, abi.loader).getMethod(
                "ensureActive", Class.forName("kotlin.coroutines.CoroutineContext", false, abi.loader));
        this.resultFailure = Class.forName("kotlin.Result$Failure", false, abi.loader);
        this.createFailure = Class.forName("kotlin.ResultKt", false, abi.loader)
                .getMethod("createFailure", Throwable.class);
        this.interceptor = Proxy.newProxyInstance(abi.loader, new Class<?>[]{interceptorContract},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "SaltAsmrOneStreamInterceptor";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> throw new UnsupportedOperationException();
                        };
                    }
                    // Salt 1.20 defines default replay/buffering policy methods; a Java proxy must
                    // dispatch them or the host fails before creating a stream.
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    if (!method.getName().equals("createStream-_2kQ-ls")) {
                        throw new UnsupportedOperationException();
                    }
                    return createStream(method, args);
                });
    }

    private Object createStream(Method method, Object[] args) throws Exception {
        Object item = args[1];
        String path = (String) itemPath.invoke(item);
        if (path == null) return null;
        // Ownership is decided by the path, never by the media id: downloaded local tracks use
        // ids such as "saltasmr:local:<work>:<file>" but must fall through to the host's normal
        // local-file loader. Only the private scheme, our registered cover paths and an explicit
        // registration are intercepted.
        boolean registered = paths.containsKey(path);
        if (!registered && !path.startsWith(SCHEME_PREFIX) && !PlaybackCoverFile.isPath(path)) {
            // Not ours: let the host continue down its regular interceptor chain.
            return null;
        }
        Object raw;
        try {
            ensureActive.invoke(null, ((kotlin.coroutines.Continuation<?>) args[5]).getContext());
            if (closed || !permitted()) {
                throw new SecurityException("Native stream adapter disabled");
            }
            URI local = paths.get(path);
            if (local == null) {
                throw new IllegalStateException("Media lease unavailable");
            }
            if ((long) args[2] != 0 || (long) args[3] != 0) {
                throw new IllegalArgumentException("Subfile streams unsupported");
            }
            raw = factory.create(local, (int) args[4], this::permitted);
            if (!(raw instanceof Integer handle && handle != 0) && !resultFailure.isInstance(raw)) {
                throw new IllegalStateException("Invalid native stream result");
            }
            if (resultFailure.isInstance(raw)) {
                Throwable cause = (Throwable) resultFailure.getField("exception").get(raw);
                if (cause instanceof CancellationException cancellation) throw cancellation;
                raw = createFailure.invoke(null, new IllegalStateException("Native stream creation failed"));
            }
        } catch (CancellationException cancellation) {
            throw cancellation;
        } catch (Exception failure) {
            raw = createFailure.invoke(null, new IllegalStateException("Native stream creation failed"));
        }
        return box.invoke(null, raw);
    }

    public synchronized void register(String path, URI localUri) {
        if (closed) throw new IllegalStateException("Stream adapter stopped");
        if (!(path.matches("saltasmr://[a-z0-9/-]+") || PlaybackCoverFile.isPath(path))
                || localUri == null || !"http".equals(localUri.getScheme())
                || !"127.0.0.1".equals(localUri.getHost()) || localUri.getPort() <= 0
                || localUri.getPort() > 65535 || localUri.getRawUserInfo() != null
                || localUri.getRawQuery() != null || localUri.getRawFragment() != null
                || localUri.getRawPath() == null
                || !localUri.getRawPath().matches("/media/[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid plugin stream mapping");
        }
        if (paths.putIfAbsent(path, localUri) != null) {
            throw new IllegalStateException("Stream path already registered");
        }
    }

    public void unregister(String path) {
        paths.remove(path);
    }

    @Override
    public void revoke(URI localUri) {
        factory.revoke(localUri);
    }

    public Object interceptor() {
        return interceptor;
    }

    @Override
    public synchronized boolean isAttached() {
        return !closed && currentAttachment != null && currentAttachment.isInstalled();
    }

    /** Explicit caller action only, after the host profile and CLASS_TRANSFORM grant are checked. */
    @Override
    public synchronized ReversibleInterceptorLists attach(Object bassPlayer) throws ReflectiveOperationException {
        if (closed || !permitted()) throw new SecurityException("CLASS_TRANSFORM not granted");
        if (bassPlayer == null || !engineClass.isInstance(bassPlayer)) {
            throw new IllegalArgumentException("Unsupported audio engine");
        }
        ReversibleInterceptorLists existing = attachments.get(bassPlayer);
        if (existing != null && existing.isInstalled()) {
            currentAttachment = existing;
            return existing;
        }
        currentAttachment = null;
        if (existing != null) existing.close();
        Class<?> player = bassPlayer.getClass();
        Object properties = read(bassPlayer, player.getDeclaredField("\u0528"));
        // Salt 1.20 relocated the Morvanium stream factory into the playback coordinator.
        Object coordinator = read(bassPlayer, player.getDeclaredField("\u0786"));
        Object morvanium = read(coordinator, coordinator.getClass().getDeclaredField("\u0528"));
        Object hash = read(bassPlayer, player.getDeclaredField("\u0789"));
        ReversibleInterceptorLists transaction = ReversibleInterceptorLists.install(List.of(
                ReversibleInterceptorLists.field(properties, properties.getClass().getDeclaredField("\u052f")),
                ReversibleInterceptorLists.field(morvanium, morvanium.getClass().getDeclaredField("\u0529")),
                ReversibleInterceptorLists.field(hash, hash.getClass().getDeclaredField("\u052a"))),
                interceptor, this::permitted);
        attachments.put(bassPlayer, transaction);
        currentAttachment = transaction;
        return transaction;
    }

    private static Object read(Object owner, Field field) throws IllegalAccessException {
        if (!field.trySetAccessible()) throw new IllegalAccessException("Native owner inaccessible");
        return field.get(owner);
    }

    private boolean permitted() {
        try {
            return authorized.getAsBoolean();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        factory.close();
        paths.clear();
        RuntimeException failure = null;
        for (ReversibleInterceptorLists transaction : new ArrayList<>(attachments.values())) {
            try {
                transaction.close();
            } catch (RuntimeException problem) {
                if (failure == null) {
                    failure = new IllegalStateException("Could not detach stream adapter");
                }
                failure.addSuppressed(problem);
            }
        }
        attachments.clear();
        currentAttachment = null;
        if (failure != null) throw failure;
    }
}
