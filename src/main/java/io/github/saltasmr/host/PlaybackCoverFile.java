/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: accepts JPEG as well as PNG cover bytes and always removes the
 * exact temporary directory it created. See docs/HOST_ABI_REPORT.md.
 */
package io.github.saltasmr.host;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A metadata-only FLAC file used as the native queue item path.
 *
 * <p>Salt reads artwork from the queue item's path, so the cover image is embedded in a minimal
 * valid FLAC metadata chain. Audio never comes from this file; the stream interceptor maps the
 * same path to a loopback range lease.</p>
 */
public final class PlaybackCoverFile implements AutoCloseable {
    public static final int MAX_COVER_BYTES = 5 * 1024 * 1024;
    /** Optional artwork root override; defaults to {@code java.io.tmpdir}. */
    public static final String TEMP_ROOT_PROPERTY = "saltasmr.tmpdir";
    private static final ConcurrentHashMap<String, PlaybackCoverFile> RESERVED = new ConcurrentHashMap<>();
    private static final byte[] PNG_MAGIC = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final byte[] FLAC_MAGIC = {'f', 'L', 'a', 'C'};

    private final Path directory;
    private final Path file;
    private volatile boolean closed;

    private PlaybackCoverFile(Path directory, Path file) {
        this.directory = directory;
        this.file = file;
    }

    public String path() {
        return file.toString();
    }

    /** Reserves a unique path; the file itself is materialized by {@link #create(byte[])}. */
    public static PlaybackCoverFile reserve() throws IOException {
        Path parent = tempRoot();
        Path directory = parent.resolve("saltasmr-cover-" + UUID.randomUUID());
        PlaybackCoverFile cover = new PlaybackCoverFile(directory, directory.resolve(UUID.randomUUID() + ".flac"));
        if (RESERVED.putIfAbsent(cover.path(), cover) != null) {
            throw new IOException("Artwork reservation collision");
        }
        return cover;
    }

    private static Path tempRoot() throws IOException {
        String override = System.getProperty(TEMP_ROOT_PROPERTY);
        Path root = override == null || override.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir")) : Path.of(override);
        return root.toRealPath();
    }

    /** Creates a materialized FLAC carrying {@code image} (JPEG or PNG). */
    public static PlaybackCoverFile create(byte[] image) throws IOException {
        PlaybackCoverFile cover = reserve();
        try {
            cover.replace(image);
            return cover;
        } catch (IOException | RuntimeException failure) {
            cover.close();
            throw failure;
        }
    }

    /** Writes the FLAC atomically; {@code null} produces a metadata-only file. */
    public synchronized void replace(byte[] image) throws IOException {
        if (closed) throw new IOException("Artwork retired");
        byte[] picture = image == null ? null : encodePicture(image);
        Files.createDirectories(directory);
        Path next = directory.resolve(UUID.randomUUID() + ".tmp");
        try {
            write(next, picture);
            if (closed) throw new IOException("Artwork retired");
            Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(next);
        }
    }

    private static byte[] encodePicture(byte[] image) throws IOException {
        if (image.length < 12 || image.length > MAX_COVER_BYTES) {
            throw new IOException("Invalid playback cover size");
        }
        String mime;
        int width;
        int height;
        if (startsWith(image, PNG_MAGIC)) {
            mime = "image/png";
            width = readInt(image, 16);
            height = readInt(image, 20);
        } else if (image.length > 3 && (image[0] & 0xff) == 0xFF && (image[1] & 0xff) == 0xD8
                && (image[2] & 0xff) == 0xFF) {
            mime = "image/jpeg";
            int[] size = jpegSize(image);
            width = size[0];
            height = size[1];
        } else {
            throw new IOException("Unsupported playback cover format");
        }
        if (width < 0) width = 0;
        if (height < 0) height = 0;
        if (width > 16384 || height > 16384) {
            throw new IOException("Invalid playback cover dimensions");
        }
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            // FLAC PICTURE block body: type 3 = front cover.
            out.writeInt(3);
            byte[] mimeBytes = mime.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            out.writeInt(mimeBytes.length);
            out.write(mimeBytes);
            out.writeInt(0);
            out.writeInt(width);
            out.writeInt(height);
            out.writeInt(32);
            out.writeInt(0);
            out.writeInt(image.length);
            out.write(image);
            return bytes.toByteArray();
        }
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        if (value.length < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++) {
            if (value[index] != prefix[index]) return false;
        }
        return true;
    }

    private static int readInt(byte[] value, int offset) throws IOException {
        if (offset < 0 || offset + 4 > value.length) throw new IOException("Truncated playback cover");
        return ((value[offset] & 0xff) << 24) | ((value[offset + 1] & 0xff) << 16)
                | ((value[offset + 2] & 0xff) << 8) | (value[offset + 3] & 0xff);
    }

    /** Minimal JPEG SOF parser; returns {width, height} or {-1, -1} when the header is unusual. */
    private static int[] jpegSize(byte[] value) {
        int offset = 2;
        while (offset + 9 < value.length) {
            if ((value[offset] & 0xff) != 0xFF) {
                offset++;
                continue;
            }
            int marker = value[offset + 1] & 0xff;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                offset += 2;
                continue;
            }
            if (marker == 0xD9 || marker == 0xDA) break;
            int length = ((value[offset + 2] & 0xff) << 8) | (value[offset + 3] & 0xff);
            if (length < 2 || offset + 2 + length > value.length) break;
            boolean startOfFrame = marker >= 0xC0 && marker <= 0xCF
                    && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
            if (startOfFrame) {
                int height = ((value[offset + 5] & 0xff) << 8) | (value[offset + 6] & 0xff);
                int width = ((value[offset + 7] & 0xff) << 8) | (value[offset + 8] & 0xff);
                return new int[]{width, height};
            }
            offset += 2 + length;
        }
        return new int[]{-1, -1};
    }

    private static void write(Path target, byte[] picture) throws IOException {
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(target,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            out.write(FLAC_MAGIC);
            out.writeInt(picture == null ? 0x80000022 : 0x00000022);
            out.writeShort(4096);
            out.writeShort(4096);
            out.write(new byte[6]);
            out.writeLong((44100L << 44) | (1L << 41) | (15L << 36));
            out.write(new byte[16]);
            if (picture != null) {
                out.writeInt(0x86000000 | picture.length);
                out.write(picture);
            }
        }
    }

    /** True when {@code value} is a path this class owns (reserved or structurally matching). */
    public static boolean isPath(String value) {
        if (value == null || value.isEmpty()) return false;
        PlaybackCoverFile reservation = RESERVED.get(value);
        if (reservation != null && !reservation.closed) return true;
        try {
            Path path = Path.of(value);
            return path.isAbsolute() && path.equals(path.normalize())
                    && path.getFileName().toString().matches("[0-9a-f-]{36}\\.flac")
                    && path.getParent().getFileName().toString().matches("saltasmr-cover-[0-9a-f-]{36}")
                    && path.getParent().getParent().equals(tempRoot())
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && path.toRealPath().equals(path);
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        RESERVED.remove(path(), this);
        // Remove only these exact owned paths. Windows may still hold a host read handle; then a
        // bounded retry is attempted from a daemon thread instead of blocking close().
        if (!deleteOwned(directory, file)) {
            Thread retry = new Thread(() -> {
                for (int attempt = 0; attempt < 5; attempt++) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (deleteOwned(directory, file)) return;
                }
            }, "saltasmr-cover-retire");
            retry.setDaemon(true);
            retry.start();
        }
    }

    private static boolean deleteOwned(Path directory, Path file) {
        try {
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return true;
            if (!directory.toRealPath(LinkOption.NOFOLLOW_LINKS).equals(directory)) return true;
            Files.deleteIfExists(file);
            Files.deleteIfExists(directory);
            return true;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }
}
