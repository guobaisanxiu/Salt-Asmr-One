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

    /** Binds a generated cover-FLAC path to the real downloaded audio file (offline reads). */
    default void registerLocalFile(String path, java.nio.file.Path audioFile) {
        throw new UnsupportedOperationException("Local file streams unavailable");
    }

    /** Removes a local-file binding; existing native streams keep their own file handles. */
    default void unregisterLocalFile(String path) { }

    default void revoke(URI localUri) { }

    ReversibleInterceptorLists attach(Object engine) throws ReflectiveOperationException;

    boolean isAttached();

    @Override
    void close();
}
