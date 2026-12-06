/*
 * Salt ASMR One - host integration.
 *
 * Replaces the reference ScopedNativeStreams (JNA/BassFileProcs lifecycle wrapper) with a
 * narrower factory: Salt's own HttpRangeBassStream already owns native handle lifetime, and this
 * plugin only needs to hand it the loopback URL. See docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.host;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Creates a native BASS stream from a loopback URL through the host's own
 * {@code HttpRangeBassStream}. The returned value is the raw (unboxed) Kotlin
 * {@code Result<Integer>} representation expected by {@link HostStreamAdapter}.
 */
final class NativeStreamFactory implements HostStreamAdapter.StreamFactory {
    private final ClassLoader loader;
    private final Class<?> streamClass;
    private final Class<?> ownerClass;
    private final Class<?> runtimeClass;
    private volatile Abi abi;

    private record Abi(Object instance, Object owner, Object runtime, Method create) { }

    NativeStreamFactory(ClassLoader loader) {
        this.loader = Objects.requireNonNull(loader, "loader");
        try {
            streamClass = Class.forName(HostProbe.STREAM, false, loader);
            ownerClass = Class.forName(HostProbe.STREAM_OWNER, false, loader);
            runtimeClass = Class.forName(HostProbe.STREAM_RUNTIME, false, loader);
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IllegalStateException("Native range stream ABI unavailable", failure);
        }
    }

    private Abi abi() throws ReflectiveOperationException {
        Abi current = abi;
        if (current != null) return current;
        synchronized (this) {
            current = abi;
            if (current != null) return current;
            Object instance = streamClass.getField("INSTANCE").get(null);
            Object owner = ownerClass.getField("Unspecified").get(null);
            Method defaultRuntime = streamClass.getDeclaredMethod("defaultRuntime");
            if (!defaultRuntime.trySetAccessible()) {
                throw new IllegalAccessException("Native runtime factory inaccessible");
            }
            Object runtime = defaultRuntime.invoke(instance);
            Method create = streamClass.getMethod("create-BWLJW6A$Voxzen_composeApp",
                    String.class, int.class, runtimeClass, ownerClass);
            current = new Abi(instance, owner, runtime, create);
            abi = current;
            return current;
        }
    }

    @Override
    public Object create(URI localUri, int flags) throws Exception {
        Objects.requireNonNull(localUri, "localUri");
        Abi current = abi();
        try {
            return current.create.invoke(current.instance, localUri.toString(), flags,
                    current.runtime, current.owner);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw failure;
        }
    }

    @Override
    public Object create(URI localUri, int flags, BooleanSupplier active) throws Exception {
        // The host owns native handle lifetime once created; cancellation is expressed by
        // revoking the lease so subsequent range reads fail.
        if (active != null && !active.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("Stream open cancelled");
        }
        return create(localUri, flags);
    }

    @Override
    public void revoke(URI localUri) {
        // Lease revocation happens in the transport; the host observes read failures.
    }

    @Override
    public void close() {
        // Host-owned streams are torn down by the host.
    }
}
