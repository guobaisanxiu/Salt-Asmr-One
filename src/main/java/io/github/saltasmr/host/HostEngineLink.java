/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One; see docs/HOST_ABI_REPORT.md for provenance.
 */
package io.github.saltasmr.host;

import com.xuncorp.spw.workshop.api.hook.HookHandle;
import com.xuncorp.spw.workshop.api.hook.HookRegistrar;
import com.xuncorp.spw.workshop.api.hook.MethodHook;
import com.xuncorp.spw.workshop.api.hook.MethodHookParam;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Owns the selected {@code PlaybackService} engine link and the {@code onPlayerSet} hook.
 *
 * <p>Only the controller's own playback service is touched; standalone playback services are
 * never inspected. The native interceptor is installed on explicit plugin actions only.</p>
 */
public final class HostEngineLink implements AutoCloseable {
    public interface HostAccess {
        Object service() throws ReflectiveOperationException;
        Object player(Object service) throws ReflectiveOperationException;
    }

    @FunctionalInterface
    public interface HookInstaller {
        HookHandle install(String type, String method, List<String> parameters, MethodHook callback);
    }

    private final HostProbe.Result profile;
    private final HostProbe.Abi abi;
    private final StreamBinding binding;
    private final BooleanSupplier authorized;
    private HookHandle hook;
    private Object service;
    private boolean closed;

    public HostEngineLink(HostProbe.Result profile, StreamBinding binding, BooleanSupplier authorized) {
        if (!Objects.requireNonNull(profile).matched() || profile.abi() == null) {
            throw new IllegalArgumentException("Host profile not verified");
        }
        this.profile = profile;
        this.abi = profile.abi();
        this.binding = Objects.requireNonNull(binding, "binding");
        this.authorized = Objects.requireNonNull(authorized, "authorized");
    }

    /**
     * Called from an explicit plugin action (HostPlayback.open), never from the passive probe.
     * Installs the start hook and attaches the interceptor when the engine already exists. When
     * Salt has not created its player yet, attachment stays deferred until the first enqueue; the
     * deferred state is reported by {@link #isAttached()}.
     */
    public synchronized void connect(HookInstaller installer) throws ReflectiveOperationException {
        try {
            requireActive();
            if (hook == null && installer != null) {
                hook = Objects.requireNonNull(installer.install(HostProbe.SERVICE, "onPlayerSet",
                        List.of(HostProbe.PLAYER), new MethodHook() {
                            @Override
                            public void after(MethodHookParam call) {
                                synchronized (HostEngineLink.this) {
                                    if (closed || service == null || call.getThisObject() != service
                                            || call.getThrowable() != null) {
                                        return;
                                    }
                                    // The context belongs to this synchronous call; retain only the
                                    // actual player and never call back into the service.
                                    Object[] args = call.getArgs();
                                    if (args.length != 1) {
                                        failClosed();
                                        return;
                                    }
                                    try {
                                        requireActive();
                                        binding.attach(args[0]);
                                    } catch (ReflectiveOperationException | RuntimeException failure) {
                                        failClosed();
                                    }
                                }
                            }
                        }), "Missing hook handle");
            }
            requireActive();
            attachIfReady();
        } catch (ReflectiveOperationException | RuntimeException failure) {
            failClosed();
            throw failure;
        }
    }

    /** Re-resolves and rechecks before each explicit enqueue; missing engine is a hard failure. */
    public synchronized void ensureAttached() throws ReflectiveOperationException {
        try {
            requireActive();
            Object current = attachIfReady();
            if (current == null) {
                throw new IllegalStateException("Host playback engine not initialized");
            }
            if (!binding.isAttached()) {
                throw new IllegalStateException("Native interceptor installation unavailable");
            }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            failClosed();
            throw failure;
        }
    }

    /** Resolves the service/player when Salt has initialized them; returns the player or null. */
    private Object attachIfReady() throws ReflectiveOperationException {
        Object current = abi.controllerService.get(null);
        if (current == null) return null;
        if (service != null && current != service) {
            throw new IllegalStateException("Controller service identity changed");
        }
        service = current;
        Object player = abi.serviceGetPlayer.invoke(service);
        if (player == null) return null;
        binding.attach(player);
        return player;
    }

    /** Current native player, or null when the host has not created it yet. */
    public synchronized Object playerOrNull() {
        if (closed || service == null) return null;
        try {
            return abi.serviceGetPlayer.invoke(service);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    public synchronized Object serviceOrNull() {
        return closed ? null : service;
    }

    public static HookInstaller hooks(HookRegistrar registrar) {
        return (type, method, parameters, callback) -> registrar.hookMethod(type, method, parameters, callback);
    }

    /** Native host access for tests/tools that only need the controller's playback service. */
    public static HostAccess nativeHost(ClassLoader loader, HostProbe.Result profile)
            throws ReflectiveOperationException {
        if (!Objects.requireNonNull(profile).matched() || profile.abi() == null) {
            throw new IllegalArgumentException("Host profile not verified");
        }
        HostProbe.Abi abi = profile.abi();
        Field serviceField = abi.controllerService;
        java.lang.reflect.Method getter = abi.serviceGetPlayer;
        return new HostAccess() {
            @Override
            public Object service() throws IllegalAccessException {
                return serviceField.get(null);
            }

            @Override
            public Object player(Object service) throws ReflectiveOperationException {
                return getter.invoke(service);
            }
        };
    }

    private void requireActive() {
        if (closed) throw new IllegalStateException("Engine link stopped");
        boolean granted;
        try {
            granted = authorized.getAsBoolean();
        } catch (RuntimeException failure) {
            granted = false;
        }
        if (!granted) throw new SecurityException("CLASS_TRANSFORM not granted");
    }

    private void failClosed() {
        try {
            close();
        } catch (RuntimeException ignored) {
            // Best effort.
        }
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized boolean isLinked() {
        return !closed && (hook != null || binding.isAttached());
    }

    /** Whether the native interceptor is currently installed on the host player. */
    public boolean isAttached() {
        return binding.isAttached();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        service = null;
        try {
            if (hook != null) hook.close();
        } finally {
            hook = null;
            binding.close();
        }
    }
}
