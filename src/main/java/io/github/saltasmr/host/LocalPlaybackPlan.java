/*
 * Salt ASMR One - host integration.
 */
package io.github.saltasmr.host;

import io.github.saltasmr.media.AsmrLocalTrack;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Planned local playback resources: one native media item per downloaded track, plus the optional
 * cover FLAC and the stream-adapter binding that maps it back to the real audio file.
 *
 * <p>Kept separate from {@link HostPlayback} so the complete mapping (id/key, path=cover FLAC or
 * local audio, local binding, cleanup) is testable without starting the host native player.</p>
 */
public final class LocalPlaybackPlan implements AutoCloseable {
    private final List<Object> items;
    private final List<PlaybackCoverFile> covers;
    private final List<String> boundPaths;
    private final HostStreamAdapter adapter;
    private boolean closed;

    private LocalPlaybackPlan(List<Object> items, List<PlaybackCoverFile> covers,
                              List<String> boundPaths, HostStreamAdapter adapter) {
        this.items = List.copyOf(items);
        this.covers = List.copyOf(covers);
        this.boundPaths = List.copyOf(boundPaths);
        this.adapter = adapter;
    }

    /**
     * Builds items for {@link HostPlayback#playLocal}: when {@code coverJpeg()} is usable the item
     * path becomes a generated cover FLAC and the adapter maps that path to the real audio file
     * (offline range reads); otherwise the item path is the local audio file and no binding is
     * created. Cover failures fall back silently so playback never breaks.
     */
    public static LocalPlaybackPlan create(HostProbe.MediaFactory factory, HostStreamAdapter adapter,
                                           List<AsmrLocalTrack> tracks) throws ReflectiveOperationException {
        List<AsmrLocalTrack> validated = LocalMediaItems.validate(tracks);
        List<Object> items = new ArrayList<>(validated.size());
        List<PlaybackCoverFile> covers = new ArrayList<>(validated.size());
        List<String> boundPaths = new ArrayList<>(validated.size());
        try {
            for (AsmrLocalTrack track : validated) {
                PlaybackCoverFile cover = null;
                if (track.coverJpeg() != null && track.coverJpeg().length > 0) {
                    try {
                        cover = PlaybackCoverFile.create(track.coverJpeg());
                    } catch (IOException | RuntimeException ignored) {
                        cover = null; // No artwork is better than failed playback.
                    }
                }
                String path;
                if (cover != null) {
                    path = cover.path();
                    adapter.registerLocalFile(path, track.path());
                    covers.add(cover);
                    boundPaths.add(path);
                } else {
                    path = track.path().toString();
                }
                items.add(factory.create(track.key(), track.title(), track.artist(), track.album(),
                        track.albumArtist(), path));
            }
            return new LocalPlaybackPlan(items, covers, boundPaths, adapter);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            for (String path : boundPaths) adapter.unregisterLocalFile(path);
            for (PlaybackCoverFile cover : covers) cover.close();
            throw failure;
        }
    }

    /** Native media items in queue order (id=key, path=cover FLAC or local audio file). */
    public List<Object> items() {
        return items;
    }

    /** True when at least one track got a cover FLAC + local binding. */
    public boolean hasCovers() {
        return !covers.isEmpty();
    }

    /** Unregisters local bindings (closing adapter file handles lazily) and removes cover FLACs. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        for (String path : boundPaths) adapter.unregisterLocalFile(path);
        for (PlaybackCoverFile cover : covers) cover.close();
    }
}
