/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One; see docs/HOST_ABI_REPORT.md for provenance.
 */
package io.github.saltasmr.host;

import java.net.URI;

/** Session port; the native attachment and an offline test double share the same lifecycle. */
public interface StreamBinding extends AutoCloseable {
    @FunctionalInterface
    interface Deferred {
        URI resolve() throws Exception;
    }

    void register(String path, URI localUri);

    default void registerDeferred(String path, Deferred source) {
        throw new UnsupportedOperationException("Deferred streams unavailable");
    }

    void unregister(String path);

    default void revoke(URI localUri) { }

    ReversibleInterceptorLists attach(Object engine) throws ReflectiveOperationException;

    boolean isAttached();

    @Override
    void close();
}
