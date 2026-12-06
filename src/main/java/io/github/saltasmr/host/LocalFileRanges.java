/*
 * Salt ASMR One - host integration.
 */
package io.github.saltasmr.host;

import io.github.saltasmr.transport.ByteRange;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * HTTP-like single-range reads from a downloaded local audio file.
 *
 * <p>This is the offline counterpart of {@code LoopbackRangeServer}: it never touches the network.
 * The same range rules the host native player uses (206 partial content, absolute seek positions,
 * 416 for unsatisfiable ranges) are exposed here so the local-file binding can be verified without
 * starting the host. Production native callbacks read through a private {@link FileChannel} with
 * exactly these bounds checks.</p>
 */
public final class LocalFileRanges {
    /** Result of one local range read; {@code contentRange} is null for a full 200 body. */
    public record Result(int status, long total, long first, long last, String contentRange, byte[] body) {
        public boolean partial() {
            return status == 206;
        }
    }

    private LocalFileRanges() { }

    /** Reads the whole file (status 200). */
    public static Result readAll(Path audioFile) throws IOException {
        long total = size(audioFile);
        try (FileChannel channel = FileChannel.open(audioFile, StandardOpenOption.READ)) {
            byte[] body = new byte[(int) total];
            readFully(channel, 0L, body, 0, body.length);
            return new Result(200, total, 0, total - 1, null, body);
        }
    }

    /**
     * Parses one HTTP Range header against the local file and reads the bytes.
     *
     * @return 206 with matching {@code Content-Range}, or 416 with {@code bytes * /<total>}
     */
    public static Result read(Path audioFile, String rangeHeader) throws IOException {
        long total = size(audioFile);
        if (rangeHeader == null) return readAll(audioFile);
        ByteRange range;
        try {
            range = ByteRange.parse(rangeHeader, total);
        } catch (IllegalArgumentException invalid) {
            return new Result(416, total, -1, -1, "bytes */" + total, new byte[0]);
        }
        return read(audioFile, total, range.first(), range.last());
    }

    /** Reads {@code first..last} inclusive; invalid/out-of-bounds ranges return 416. */
    public static Result read(Path audioFile, long first, long last) throws IOException {
        return read(audioFile, size(audioFile), first, last);
    }

    private static Result read(Path audioFile, long total, long first, long last) throws IOException {
        if (first < 0 || last < first || first >= total) {
            return new Result(416, total, -1, -1, "bytes */" + total, new byte[0]);
        }
        long end = Math.min(last, total - 1);
        int length = Math.toIntExact(end - first + 1);
        byte[] body = new byte[length];
        try (FileChannel channel = FileChannel.open(audioFile, StandardOpenOption.READ)) {
            readFully(channel, first, body, 0, length);
        }
        return new Result(206, total, first, end, "bytes " + first + "-" + end + "/" + total, body);
    }

    /** Copies a file range into {@code destination}; returns bytes copied (may be short at EOF). */
    public static int readInto(FileChannel channel, long position, byte[] destination, int offset, int length)
            throws IOException {
        if (channel == null || destination == null || length <= 0) return 0;
        int copied = 0;
        while (copied < length) {
            int read = channel.read(ByteBuffer.wrap(destination, offset + copied, length - copied), position + copied);
            if (read <= 0) break;
            copied += read;
        }
        return copied;
    }

    private static void readFully(FileChannel channel, long position, byte[] destination, int offset, int length)
            throws IOException {
        int copied = readInto(channel, position, destination, offset, length);
        if (copied != length) throw new IOException("Local audio file truncated");
    }

    private static long size(Path audioFile) throws IOException {
        if (audioFile == null || !audioFile.isAbsolute()
                || !Files.isRegularFile(audioFile, LinkOption.NOFOLLOW_LINKS)) {
            // Never echo the path in the message.
            throw new IOException("Local audio file unavailable");
        }
        long total = Files.size(audioFile);
        if (total <= 0) throw new IOException("Local audio file empty");
        return total;
    }
}
