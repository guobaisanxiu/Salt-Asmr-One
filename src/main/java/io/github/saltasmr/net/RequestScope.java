/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One; see docs/HOST_ABI_REPORT.md for provenance.
 */
package io.github.saltasmr.net;

import java.net.HttpURLConnection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * One bounded network operation. Cancels its sockets on timeout, permission loss or close.
 *
 * <p>Uses only {@code java.base} so it also runs in Salt's trimmed JRE. Nothing here is allowed
 * to hold the UI or transport monitor while a socket is being torn down.</p>
 */
public final class RequestScope implements AutoCloseable {
    private final Set<HttpURLConnection> connections = new HashSet<>();
    private final BooleanSupplier active;
    private static final ScheduledThreadPoolExecutor TIMER = timer();
    private static final java.util.concurrent.ExecutorService DISCONNECTS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "saltasmr-network-disconnect");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledFuture<?> deadline;
    private final ScheduledFuture<?> permission;
    private volatile boolean closed;
    private volatile boolean timedOut;

    /** Thrown (as a {@link CancellationException} subtype) when the operation deadline elapsed. */
    public static final class DeadlineExceeded extends CancellationException {
        DeadlineExceeded() {
            super("Network operation timed out");
        }
    }

    public RequestScope(BooleanSupplier active) {
        this(active, 30000);
    }

    public RequestScope(BooleanSupplier active, long deadlineMillis) {
        this(active, deadlineMillis, 300000);
    }

    private RequestScope(BooleanSupplier active, long deadlineMillis, long maximum) {
        if (deadlineMillis < 1 || deadlineMillis > maximum) {
            throw new IllegalArgumentException("Invalid operation deadline");
        }
        this.active = Objects.requireNonNull(active);
        deadline = TIMER.schedule(() -> {
            timedOut = true;
            close();
        }, deadlineMillis, TimeUnit.MILLISECONDS);
        permission = TIMER.scheduleWithFixedDelay(() -> {
            if (!permitted()) {
                close();
            }
        }, 250, 250, TimeUnit.MILLISECONDS);
        // A tiny deadline may fire before the scheduled handles are assigned.
        if (closed) {
            deadline.cancel(false);
            permission.cancel(false);
        }
    }

    private static ScheduledThreadPoolExecutor timer() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(2, runnable -> {
            Thread thread = new Thread(runnable, "saltasmr-network-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(5, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
    }

    private boolean permitted() {
        try {
            return active.getAsBoolean();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    public void check() {
        if (closed) {
            if (timedOut) {
                throw new DeadlineExceeded();
            }
            throw new CancellationException("Network operation cancelled");
        }
        if (Thread.currentThread().isInterrupted() || !permitted()) {
            throw new CancellationException("Network operation cancelled");
        }
        if (closed) {
            if (timedOut) {
                throw new DeadlineExceeded();
            }
            throw new CancellationException("Network operation cancelled");
        }
    }

    public void attach(HttpURLConnection connection) {
        Objects.requireNonNull(connection);
        try {
            check();
            synchronized (this) {
                if (closed) {
                    throw new CancellationException("Network operation cancelled");
                }
                connections.add(connection);
            }
        } catch (CancellationException failure) {
            cancelConnection(connection);
            throw failure;
        }
    }

    public void release(HttpURLConnection connection) {
        synchronized (this) {
            connections.remove(connection);
        }
        cancelConnection(connection);
    }

    @Override
    public void close() {
        Set<HttpURLConnection> pending;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            pending = new HashSet<>(connections);
            connections.clear();
        }
        if (deadline != null) {
            deadline.cancel(false);
        }
        if (permission != null) {
            permission.cancel(false);
        }
        pending.forEach(RequestScope::cancelConnection);
    }

    /**
     * {@link HttpURLConnection#disconnect()} can wait for an in-progress read's internal monitor.
     * Publish cancellation immediately and never wait for that monitor on a UI or native thread.
     */
    public static void cancelConnection(HttpURLConnection connection) {
        DISCONNECTS.execute(() -> disconnect(connection));
    }

    private static void disconnect(HttpURLConnection connection) {
        try {
            connection.disconnect();
        } catch (RuntimeException ignored) {
            // Best effort only.
        }
    }
}
