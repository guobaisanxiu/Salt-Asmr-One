/*
 * Salt ASMR One - native UI integration.
 *
 * Small weighted LRU cache used by the native page: decoded cover bitmaps, list pages and
 * detail snapshots. The budget comes from the `cache.maxMb` plugin setting (v6). Entries can
 * have a TTL so stale catalog data is not served forever; eviction optionally releases the
 * value (e.g. closing a skiko bitmap owner).
 */
package io.github.saltasmr.nativeui;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** 带字节预算 + TTL + 淘汰回调的 LRU 缓存（线程安全）。 */
public final class NativeUiCache {

    private record Entry(Object value, long bytes, long expiresAtNanos) {
    }

    private final String name;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Consumer<Object> onEvict;
    private long maxBytes;
    private long usedBytes;
    private long hits;
    private long misses;
    private long evictions;

    public NativeUiCache(String name, long maxBytes) {
        this(name, maxBytes, null);
    }

    public NativeUiCache(String name, long maxBytes, Consumer<Object> onEvict) {
        this.name = name == null ? "cache" : name;
        this.maxBytes = Math.max(0L, maxBytes);
        this.onEvict = onEvict;
    }

    public synchronized String name() {
        return name;
    }

    public synchronized long maxBytes() {
        return maxBytes;
    }

    /** 调整预算并立即按 LRU 裁剪。 */
    public synchronized void maxBytes(long value) {
        maxBytes = Math.max(0L, value);
        trim();
    }

    public synchronized void put(String key, Object value, long bytes) {
        put(key, value, bytes, 0L);
    }

    /**
     * 写入一条缓存。
     *
     * @param ttlMillis 0 表示不过期；否则到期后 {@link #get(String)} 返回 null 并淘汰
     */
    public synchronized void put(String key, Object value, long bytes, long ttlMillis) {
        if (key == null || value == null) {
            return;
        }
        Entry previous = entries.remove(key);
        if (previous != null) {
            usedBytes -= previous.bytes();
            evictValue(previous.value(), false);
        }
        long expiresAt = ttlMillis > 0L
                ? System.nanoTime() + ttlMillis * 1_000_000L
                : 0L;
        Entry entry = new Entry(value, Math.max(0L, bytes), expiresAt);
        entries.put(key, entry);
        usedBytes += entry.bytes();
        trim();
    }

    public synchronized Object get(String key) {
        if (key == null) {
            return null;
        }
        Entry entry = entries.get(key);
        if (entry == null) {
            misses++;
            return null;
        }
        if (entry.expiresAtNanos() > 0L && System.nanoTime() > entry.expiresAtNanos()) {
            entries.remove(key);
            usedBytes -= entry.bytes();
            evictValue(entry.value(), true);
            misses++;
            return null;
        }
        hits++;
        return entry.value();
    }

    public synchronized void remove(String key) {
        Entry entry = entries.remove(key);
        if (entry != null) {
            usedBytes -= entry.bytes();
            evictValue(entry.value(), false);
        }
    }

    public synchronized void clear() {
        for (Entry entry : entries.values()) {
            evictValue(entry.value(), true);
        }
        entries.clear();
        usedBytes = 0L;
    }

    public synchronized long usedBytes() {
        return usedBytes;
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized String describe() {
        return name + "{items=" + entries.size() + ", used=" + human(usedBytes)
                + ", max=" + human(maxBytes) + ", hits=" + hits + ", misses=" + misses
                + ", evict=" + evictions + "}";
    }

    private void trim() {
        if (usedBytes <= maxBytes) {
            return;
        }
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (usedBytes > maxBytes && iterator.hasNext()) {
            Map.Entry<String, Entry> eldest = iterator.next();
            iterator.remove();
            usedBytes -= eldest.getValue().bytes();
            evictions++;
            evictValue(eldest.getValue().value(), true);
        }
        if (usedBytes < 0L) {
            usedBytes = 0L;
        }
    }

    private void evictValue(Object value, boolean evicted) {
        if (!evicted || onEvict == null || value == null) {
            return;
        }
        try {
            onEvict.accept(value);
        } catch (Throwable ignored) {
            // 释放失败不影响缓存继续使用。
        }
    }

    private static String human(long bytes) {
        if (bytes < 1024L) {
            return bytes + "B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(java.util.Locale.ROOT, "%.1fKB", kb);
        }
        return String.format(java.util.Locale.ROOT, "%.1fMB", kb / 1024.0);
    }
}
