/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: installation degrades to direct controller calls when the host
 * does not expose every optional start/cancel hook. See docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.host;

import com.xuncorp.spw.workshop.api.hook.HookHandle;
import com.xuncorp.spw.workshop.api.hook.HookRegistrar;
import com.xuncorp.spw.workshop.api.hook.MethodHook;
import com.xuncorp.spw.workshop.api.hook.MethodHookParam;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Reasserts one explicit start at the player's loaded callback, after obsolete control commands
 * are drained. Optional: if any hook target is unavailable the binding is not installed and the
 * caller falls back to plain {@code setPlaybackQueue/play} or {@code addToPlay/play}.
 */
final class PlaybackStartBindings implements AutoCloseable {
    private final PlaybackStartGate gate = new PlaybackStartGate();
    private final ThreadLocal<Boolean> submitting = ThreadLocal.withInitial(() -> false);
    private final HostEngineLink.HostAccess host;
    private final BooleanSupplier authorized;
    private final Method current;
    private final Method identity;
    private final Method play;
    private final List<HookHandle> handles = new ArrayList<>();
    private volatile boolean closed;

    /** Returns null (and closes partial hooks) when the optional binding cannot be installed. */
    static PlaybackStartBindings install(ClassLoader loader, HostProbe.Result profile, HookRegistrar hooks,
                                         BooleanSupplier authorized) {
        if (hooks == null) return null;
        PlaybackStartBindings bindings;
        try {
            bindings = new PlaybackStartBindings(loader, profile, hooks, authorized);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return null;
        }
        return bindings;
    }

    private PlaybackStartBindings(ClassLoader loader, HostProbe.Result profile, HookRegistrar hooks,
                                  BooleanSupplier authorized) throws ReflectiveOperationException {
        this.authorized = authorized;
        this.host = HostEngineLink.nativeHost(loader, profile);
        Class<?> player = Class.forName(HostProbe.PLAYER, false, loader);
        this.current = player.getMethod("\u0796");
        this.play = player.getMethod("\u07fe");
        this.identity = Class.forName(HostProbe.ITEM, false, loader).getMethod(HostProbe.ID);
        player.getDeclaredMethod("\u07a3");
        try {
            handles.add(hooks.hookMethod(HostProbe.PLAYER, "\u07a3", List.of(), new MethodHook() {
                @Override
                public void after(MethodHookParam call) {
                    if (call.getThrowable() != null) return;
                    try {
                        Object player = call.getThisObject();
                        if (player != host.player(host.service())) return;
                        Object item = current.invoke(player);
                        if (item != null && gate.loaded(id(item), authorized)) play.invoke(player);
                    } catch (ReflectiveOperationException | RuntimeException failure) {
                        gate.cancel();
                    }
                }
            }));
            MethodHook cancel = new MethodHook() {
                @Override
                public void before(MethodHookParam call) {
                    if (!submitting.get()) gate.cancel();
                }
            };
            for (String action : List.of("pause", "stop", "previous", "next", "play",
                    "releaseAudioEngine", "clearPlaybackQueue")) {
                handles.add(hooks.hookMethod(HostProbe.CONTROLLER, action, List.of(), cancel));
            }
            handles.add(hooks.hookMethod(HostProbe.CONTROLLER, "setPlaybackQueue",
                    List.of("java.util.List", "int"), cancel));
            handles.add(hooks.hookMethod(HostProbe.CONTROLLER, "addToPlay",
                    List.of(HostProbe.ITEM), cancel));
            handles.add(hooks.hookMethod(HostProbe.CONTROLLER, "playMusicAt",
                    List.of("int", "boolean"), cancel));
            handles.add(hooks.hookMethod(HostProbe.CONTROLLER, "seekTo", List.of("long"), cancel));
            handles.add(hooks.hookMethod(HostProbe.CONTROLLER, "seekToQueued", List.of("long"), cancel));
            // A queued native pause/stop also wins if it reaches the player after submission.
            for (String action : List.of("\u07ff", "\u0860")) {
                handles.add(hooks.hookMethod(HostProbe.PLAYER, action, List.of(), cancel));
            }
            handles.add(hooks.hookMethod(HostProbe.PLAYER, "\u052a", List.of("long"), cancel));
        } catch (RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    private String id(Object item) throws ReflectiveOperationException {
        return (String) identity.invoke(item);
    }

    interface Submission {
        void run() throws ReflectiveOperationException;
    }

    void submit(Object item, Submission submission) throws ReflectiveOperationException {
        if (!authorized.getAsBoolean()) throw new SecurityException("Queue permission revoked");
        gate.arm(id(item));
        submitting.set(true);
        try {
            submission.run();
        } catch (ReflectiveOperationException | RuntimeException failure) {
            gate.cancel();
            throw failure;
        } finally {
            submitting.remove();
        }
    }

    void cancel() {
        gate.cancel();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        gate.cancel();
        for (int index = handles.size() - 1; index >= 0; index--) {
            try {
                handles.get(index).close();
            } catch (RuntimeException ignored) {
                // Unhook best effort; the host drops plugin hooks on unload anyway.
            }
        }
        handles.clear();
    }
}
