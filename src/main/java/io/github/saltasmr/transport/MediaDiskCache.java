/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One as a single plugin-owned media disk cache: ranged audio segments and
 * preview/cover images share one byte budget. See docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.transport;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plugin-owned media disk cache: validated audio byte ranges plus cover/preview images, sharing a
 * single LRU byte budget.
 *
 * <p>Only complete, already validated media bytes reach disk; URLs, tokens and request headers are
 * never written. Files live in a caller-owned directory (for example
 * {@code <plugin-data>/cache}) and are named from a SHA-256 of the logical key:</p>
 *
 * <ul>
 *   <li>audio: {@code a-<sha256(cacheKey)[:32]>-<first>-<last>.rng}</li>
 *   <li>image: {@code i-<sha256(imageKey)[:32]>.img}</li>
 * </ul>
 *
 * <p>The directory is scanned non-recursively and only files with those exact shapes are ever
 * touched. All public methods are thread-safe; a single daemon maintenance thread
 * ({@code saltasmr-media-cache}) performs asynchronous deletion and retries for files whose
 * Windows handle is still open. {@link #close()} stops that thread and keeps cache files for the
 * next session; {@link #clear()} empties them.</p>
 */
public final class MediaDiskCache implements AutoCloseable {
    /** Default byte budget (2 GiB) when a caller does not specify one. */
    public static final long DEFAULT_LIMIT_BYTES = 2L * 1024 * 1024 * 1024;
    /** Sentinel budget meaning "unlimited": no LRU eviction, bytes still accounted. */
    public static final long UNLIMITED_LIMIT_BYTES = -1L;
    /** Legacy compatibility constant; the cache no longer enforces an upper cap. */
    @Deprecated
    public static final long MAX_LIMIT_BYTES = 8L * 1024 * 1024 * 1024;
    /** Largest single image accepted (cover/preview assets are far smaller). */
    public static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    private static final long MAX_RANGE_BYTES = ByteRange.MAX_REQUEST_BYTES;
    private static final int MAX_FILES = 8192;
    private static final Pattern AUDIO_NAME = Pattern.compile("a-([0-9a-f]{32})-([0-9]+)-([0-9]+)\\.rng");
    private static final Pattern IMAGE_NAME = Pattern.compile("i-([0-9a-f]{32})\\.img");
    private static final int LIVE_DELETE_ATTEMPTS = 5;
    private static final long DELETE_RETRY_MILLIS = 100;

    private enum Kind { AUDIO, IMAGE }

    private record Key(String keyId, ByteRange range) { }

    private record ImageKey(String keyId) { }

    private record Entry(Kind kind, Path path, int bytes, Key audio, ImageKey image) { }

    /** Small immutable snapshot for diagnostics/UI. */
    public record Stats(long usedBytes, long limitBytes, int audioFiles, int imageFiles) { }

    private final Path directory;
    private final Object lock = new Object();
    private final LinkedHashMap<Object, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, NavigableMap<Long, Set<Key>>> ranges = new HashMap<>();
    private final ExecutorService maintenance;
    private volatile long used;
    private volatile long limit;
    private int audioFiles;
    private int imageFiles;
    private boolean initialised;
    private boolean disabled;
    private boolean closed;

    /**
     * @param directory  cache root owned by the caller (for example {@code <plugin-data>/cache});
     *                   created lazily on first use
     * @param limitBytes total byte budget shared by audio and images; {@code 0} disables new
     *                   writes; {@code -1} means unlimited (no eviction)
     */
    public MediaDiskCache(Path directory, long limitBytes) {
        this.directory = Objects.requireNonNull(directory, "directory");
        if (limitBytes < UNLIMITED_LIMIT_BYTES) {
            throw new IllegalArgumentException("Invalid media cache limit");
        }
        this.limit = limitBytes;
        this.maintenance = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "saltasmr-media-cache");
            thread.setDaemon(true);
            return thread;
        });
    }

    public Path directory() {
        return directory;
    }

    public long usedBytes() {
        return used;
    }

    public long limitBytes() {
        return limit;
    }

    public Stats stats() {
        long usedNow = used;
        long limitNow = limit;
        synchronized (lock) {
            return new Stats(usedNow, limitNow, audioFiles, imageFiles);
        }
    }

    /**
     * Immediate budget change. {@code 0} disables new writes but keeps existing entries readable
     * until {@link #clear()}; {@code -1} means unlimited (no eviction, bytes still accounted);
     * any positive {@code long} is a byte budget with global LRU eviction.
     */
    public void setLimit(long bytes) {
        if (bytes < UNLIMITED_LIMIT_BYTES) {
            throw new IllegalArgumentException("Invalid media cache limit");
        }
        synchronized (lock) {
            if (closed || limit == bytes) return;
            limit = bytes;
            if (bytes > 0 && initialised) trimLocked(0);
        }
    }

    // ------------------------------------------------------------------ audio ranges

    /** Returns a cached copy of exactly {@code range} (or a covering cached range), else null. */
    public byte[] get(String cacheKey, ByteRange range) {
        if (cacheKey == null || cacheKey.isEmpty() || range == null) return null;
        synchronized (lock) {
            if (closed || disabled) return null;
            initialiseLocked();
            if (disabled) return null;
            String keyId = keyId(cacheKey);
            if (keyId == null) return null;
            Key key = findKeyLocked(keyId, range);
            if (key == null) return null;
            Entry entry = entries.get(key);
            if (entry == null) {
                dropAudioIndexLocked(key, null);
                return null;
            }
            try (InputStream input = Files.newInputStream(entry.path(), LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(entry.bytes() + 1);
                if (bytes.length != entry.bytes()) {
                    dropAudioIndexLocked(key, entry);
                    scheduleDelete(entry.path());
                    return null;
                }
                touch(entry.path());
                ByteRange cached = key.range();
                if (cached.equals(range)) return bytes;
                if (cached.first() > range.first() || cached.last() < range.last()) return null;
                int from = (int) (range.first() - cached.first());
                int to = (int) (range.last() - cached.first() + 1);
                return Arrays.copyOfRange(bytes, from, to);
            } catch (IOException | RuntimeException failure) {
                dropAudioIndexLocked(key, entry);
                scheduleDelete(entry.path());
                return null;
            }
        }
    }

    /** Stores one complete audio range; false when disabled, too large, or the write failed. */
    public boolean put(String cacheKey, ByteRange range, byte[] bytes) {
        if (cacheKey == null || cacheKey.isEmpty() || range == null || bytes == null) return false;
        if (bytes.length < 1 || bytes.length > MAX_RANGE_BYTES || bytes.length != range.length()) return false;
        return storeAudio(cacheKey, range, bytes);
    }

    private boolean storeAudio(String cacheKey, ByteRange range, byte[] bytes) {
        synchronized (lock) {
            if (closed || limit == 0 || disabled) return false;
            if (limit > 0 && bytes.length > limit) return false;
            initialiseLocked();
            if (disabled) return false;
            String keyId = keyId(cacheKey);
            if (keyId == null) return false;
            Key key = new Key(keyId, range);
            if (entries.containsKey(key)) return true;
            if (!trimLocked(bytes.length)) return false;
            Path target = directory.resolve("a-" + keyId + "-" + range.first() + "-" + range.last() + ".rng");
            if (!writeNew(target, bytes)) {
                // A just-cleared range can still be awaiting asynchronous deletion; retry once.
                try {
                    Files.deleteIfExists(target);
                    if (!writeNew(target, bytes)) return false;
                } catch (IOException | RuntimeException failure) {
                    return false;
                }
            }
            Entry entry = new Entry(Kind.AUDIO, target, bytes.length, key, null);
            entries.put(key, entry);
            used += bytes.length;
            audioFiles++;
            ranges.computeIfAbsent(keyId, ignored -> new TreeMap<>())
                    .computeIfAbsent(range.first(), ignored -> new LinkedHashSet<>())
                    .add(key);
            return true;
        }
    }

    // ------------------------------------------------------------------ images

    /** Returns a cached image/asset copy, or null when absent/disabled/read failed. */
    public byte[] getImage(String imageKey) {
        if (imageKey == null || imageKey.isEmpty()) return null;
        synchronized (lock) {
            if (closed || disabled) return null;
            initialiseLocked();
            if (disabled) return null;
            String keyId = keyId(imageKey);
            if (keyId == null) return null;
            ImageKey key = new ImageKey(keyId);
            Entry entry = entries.get(key);
            if (entry == null) return null;
            try (InputStream input = Files.newInputStream(entry.path(), LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(entry.bytes() + 1);
                if (bytes.length != entry.bytes()) {
                    dropImageLocked(key, entry);
                    scheduleDelete(entry.path());
                    return null;
                }
                touch(entry.path());
                return bytes;
            } catch (IOException | RuntimeException failure) {
                dropImageLocked(key, entry);
                scheduleDelete(entry.path());
                return null;
            }
        }
    }

    /** Stores one image/asset; false when disabled, too large, or the write failed. */
    public boolean putImage(String imageKey, byte[] data) {
        if (imageKey == null || imageKey.isEmpty() || data == null) return false;
        if (data.length < 1 || data.length > MAX_IMAGE_BYTES) return false;
        synchronized (lock) {
            if (closed || limit == 0 || disabled) return false;
            if (limit > 0 && data.length > limit) return false;
            initialiseLocked();
            if (disabled) return false;
            String keyId = keyId(imageKey);
            if (keyId == null) return false;
            ImageKey key = new ImageKey(keyId);
            Entry existing = entries.get(key);
            if (existing != null && existing.bytes() == data.length) return true;
            if (!trimLocked(data.length)) return false;
            Path target = directory.resolve("i-" + keyId + ".img");
            if (!writeNew(target, data)) {
                try {
                    Files.deleteIfExists(target);
                    if (!writeNew(target, data)) return false;
                } catch (IOException | RuntimeException failure) {
                    return false;
                }
            }
            if (existing != null) {
                entries.remove(key);
                used -= existing.bytes();
                imageFiles--;
                scheduleDelete(existing.path());
            }
            Entry entry = new Entry(Kind.IMAGE, target, data.length, null, key);
            entries.put(key, entry);
            used += data.length;
            imageFiles++;
            return true;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** Empties the cache index immediately and deletes the owned files asynchronously. */
    public long clear() {
        synchronized (lock) {
            return clearIndexLocked();
        }
    }

    private long clearIndexLocked() {
        long freed = used;
        List<Path> paths = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) paths.add(entry.path());
        entries.clear();
        ranges.clear();
        used = 0;
        audioFiles = 0;
        imageFiles = 0;
        scheduleDelete(paths);
        return freed;
    }

    /**
     * Stops the daemon maintenance thread but deliberately keeps cached files for the next session.
     * Safe to call multiple times.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
        }
        maintenance.shutdownNow();
        try {
            maintenance.awaitTermination(1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ internals

    private void initialiseLocked() {
        if (initialised || disabled || closed) return;
        initialised = true;
        try {
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                        || !directory.equals(directory.toRealPath())) {
                    disabled = true;
                    return;
                }
            } else {
                Files.createDirectories(directory);
                if (!directory.equals(directory.toRealPath())) {
                    disabled = true;
                    return;
                }
            }
            List<Path> owned = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
                for (Path path : stream) {
                    String name = path.getFileName().toString();
                    if (!AUDIO_NAME.matcher(name).matches() && !IMAGE_NAME.matcher(name).matches()) continue;
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (!path.toRealPath().equals(path)) continue;
                    owned.add(path);
                }
            }
            if (owned.size() > MAX_FILES) {
                // Keep the newest entries; delete the oldest owned files first.
                owned.sort(Comparator.comparingLong(MediaDiskCache::lastModified));
                while (owned.size() > MAX_FILES) scheduleDelete(owned.remove(0));
            }
            for (Path path : owned) indexFileLocked(path);
            if (limit > 0) trimLocked(0);
        } catch (IOException | RuntimeException failure) {
            // Cache failures must never break playback: fall back to direct upstream reads.
            disabled = true;
            entries.clear();
            ranges.clear();
            used = 0;
            audioFiles = 0;
            imageFiles = 0;
        }
    }

    private void indexFileLocked(Path path) {
        String name = path.getFileName().toString();
        try {
            Matcher image = IMAGE_NAME.matcher(name);
            if (image.matches()) {
                long size = Files.size(path);
                if (size < 1 || size > MAX_IMAGE_BYTES) {
                    scheduleDelete(path);
                    return;
                }
                ImageKey key = new ImageKey(image.group(1));
                Entry entry = new Entry(Kind.IMAGE, path, (int) size, null, key);
                entries.put(key, entry);
                used += size;
                imageFiles++;
                return;
            }
            Matcher audio = AUDIO_NAME.matcher(name);
            if (!audio.matches()) return;
            long first = Long.parseLong(audio.group(2));
            long last = Long.parseLong(audio.group(3));
            if (first < 0 || last < first || last - first >= MAX_RANGE_BYTES) return;
            long size = Files.size(path);
            if (size != last - first + 1) {
                scheduleDelete(path);
                return;
            }
            Key key = new Key(audio.group(1), new ByteRange(first, last));
            Entry entry = new Entry(Kind.AUDIO, path, (int) size, key, null);
            entries.put(key, entry);
            ranges.computeIfAbsent(key.keyId(), ignored -> new TreeMap<>())
                    .computeIfAbsent(first, ignored -> new LinkedHashSet<>())
                    .add(key);
            used += size;
            audioFiles++;
        } catch (IOException | RuntimeException failure) {
            scheduleDelete(path);
        }
    }

    private Key findKeyLocked(String keyId, ByteRange range) {
        Key exact = new Key(keyId, range);
        if (entries.containsKey(exact)) return exact;
        if (range.length() > MAX_RANGE_BYTES) return null;
        NavigableMap<Long, Set<Key>> index = ranges.get(keyId);
        if (index == null) return null;
        long floor = Math.max(0, range.first() - MAX_RANGE_BYTES + 1);
        for (Set<Key> candidates : index.subMap(floor, true, range.first(), true).descendingMap().values()) {
            for (Key candidate : candidates) {
                if (candidate.range().last() >= range.last()) return candidate;
            }
        }
        return null;
    }

    private boolean trimLocked(long incoming) {
        if (limit < 0) return true; // Unlimited: account bytes but never evict.
        while (!entries.isEmpty() && (used + incoming > limit || incoming > 0 && entries.size() >= MAX_FILES)) {
            Map.Entry<Object, Entry> eldest = entries.entrySet().iterator().next();
            if (!removeEntryLocked(eldest.getKey(), eldest.getValue())) return false;
        }
        return used + incoming <= limit;
    }

    private boolean removeEntryLocked(Object key, Entry entry) {
        if (!safeDirectoryLocked()) return false;
        try {
            Files.deleteIfExists(entry.path());
        } catch (IOException failure) {
            scheduleDelete(entry.path());
            return false;
        }
        dropEntryLocked(key, entry);
        return true;
    }

    private void dropEntryLocked(Object key, Entry entry) {
        Entry current = entries.get(key);
        if (current != entry) return;
        entries.remove(key);
        used -= entry.bytes();
        if (entry.kind() == Kind.AUDIO) {
            audioFiles--;
            removeAudioIndexLocked(entry.audio());
        } else {
            imageFiles--;
        }
    }

    private void dropAudioIndexLocked(Key key, Entry entry) {
        if (entry != null) {
            Entry current = entries.get(key);
            if (current != entry) return;
            entries.remove(key);
            used -= entry.bytes();
            audioFiles--;
        }
        removeAudioIndexLocked(key);
    }

    private void removeAudioIndexLocked(Key key) {
        NavigableMap<Long, Set<Key>> index = ranges.get(key.keyId());
        if (index != null) {
            Set<Key> keys = index.get(key.range().first());
            if (keys != null) {
                keys.remove(key);
                if (keys.isEmpty()) index.remove(key.range().first());
            }
            if (index.isEmpty()) ranges.remove(key.keyId());
        }
    }

    private void dropImageLocked(ImageKey key, Entry entry) {
        Entry current = entries.get(key);
        if (current != entry) return;
        entries.remove(key);
        used -= entry.bytes();
        imageFiles--;
    }

    private boolean writeNew(Path target, byte[] bytes) {
        try {
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return true;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private boolean safeDirectoryLocked() {
        try {
            return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                    && directory.equals(directory.toRealPath());
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private void scheduleDelete(Path path) {
        scheduleDelete(List.of(path));
    }

    /**
     * Asynchronous deletion keeps {@code clear()}/eviction off the player/UI path and retries
     * Windows files that are still open. The maintenance thread is a daemon and is stopped by
     * {@link #close()}; failures are silently ignored (cache is best effort).
     */
    private void scheduleDelete(List<Path> paths) {
        List<Path> owned = List.copyOf(paths);
        try {
            maintenance.execute(() -> {
                for (Path path : owned) {
                    deleteWithRetry(path);
                }
            });
        } catch (RejectedExecutionException stopped) {
            // Cache already closed; files stay for the next session.
        }
    }

    private boolean deleteWithRetry(Path path) {
        for (int attempt = 0; attempt < LIVE_DELETE_ATTEMPTS; attempt++) {
            try {
                Files.deleteIfExists(path);
                if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true;
            } catch (IOException | RuntimeException ignored) {
                // Windows may still hold a host read handle; retry briefly.
            }
            if (attempt + 1 < LIVE_DELETE_ATTEMPTS) {
                try {
                    Thread.sleep(DELETE_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** SHA-256(cacheKey)[:32]; no media URL/token is stored in a file name. */
    private static String keyId(String cacheKey) {
        if (cacheKey == null || cacheKey.isEmpty() || cacheKey.length() > 1024) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(cacheKey.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException impossible) {
            return null;
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (IOException | RuntimeException failure) {
            return Long.MIN_VALUE;
        }
    }

    private static void touch(Path path) {
        try {
            Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException | RuntimeException ignored) {
            // LRU persistence is best effort.
        }
    }
}
