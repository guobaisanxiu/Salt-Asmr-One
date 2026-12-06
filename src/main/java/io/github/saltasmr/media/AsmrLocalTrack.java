/*
 * Salt ASMR One - host integration.
 */
package io.github.saltasmr.media;

import java.nio.file.Path;
import java.util.Objects;

/**
 * A downloaded, offline-playable track supplied to the host's native play queue.
 *
 * <p>Unlike {@link AsmrMedia}, the media bytes are a real local audio file: no loopback URL,
 * no media lease and no stream interceptor is involved. The path is passed straight to the host
 * as {@code PiscesMediaItem.path}, so Salt's normal local-file loading chain (including embedded
 * artwork tags) applies.</p>
 *
 * @param key         stable identity, e.g. {@code saltasmr:local:<workId>:<fileId>}; also used as
 *                    the native media item id by callers that need to align lyrics/UI state
 * @param title       title shown by Salt
 * @param artist      artist / circle name
 * @param album       album (usually the work title)
 * @param albumArtist album artist / circle name
 * @param path        absolute path of the downloaded audio file
 * @param durationMs  duration in milliseconds, or -1 when unknown
 * @param coverJpeg   optional cover bytes for the plugin UI; <b>not</b> used as the queue item
 *                    path (Salt reads artwork from the audio file's embedded tags)
 */
public record AsmrLocalTrack(
        String key,
        String title,
        String artist,
        String album,
        String albumArtist,
        Path path,
        long durationMs,
        byte[] coverJpeg
) {
    public AsmrLocalTrack {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(path, "path");
        artist = artist == null ? "" : artist;
        album = album == null ? "" : album;
        albumArtist = albumArtist == null ? "" : albumArtist;
        coverJpeg = coverJpeg == null ? null : coverJpeg.clone();
    }

    /** Returns a defensive copy of the optional cover bytes. */
    @Override
    public byte[] coverJpeg() {
        return coverJpeg == null ? null : coverJpeg.clone();
    }
}
