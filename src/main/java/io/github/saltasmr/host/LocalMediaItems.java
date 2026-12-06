/*
 * Salt ASMR One - host integration.
 */
package io.github.saltasmr.host;

import io.github.saltasmr.media.AsmrLocalTrack;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Builds native media items for downloaded local files.
 *
 * <p>Kept separate from {@link HostPlayback} so the mapping (id/title/artist/album/albumArtist/
 * path) is unit-testable without starting the host: no loopback URL, media lease, cover FLAC or
 * stream interceptor is involved, the real audio file path is passed straight through.</p>
 */
public final class LocalMediaItems {
    /** Upper bound matching the native queue limit used by {@link HostPlayback#maxTracks()}. */
    public static final int MAX_TRACKS = HostPlayback.MAX_TRACKS;

    private LocalMediaItems() { }

    /**
     * Validates local tracks (absolute, existing regular files) and creates native items.
     *
     * @throws IllegalArgumentException empty list, too many tracks, or unusable local file; the
     *                                  message never contains the file path
     */
    public static List<Object> create(HostProbe.MediaFactory factory, List<AsmrLocalTrack> tracks)
            throws ReflectiveOperationException {
        List<AsmrLocalTrack> copy = validate(tracks);
        List<Object> items = new ArrayList<>(copy.size());
        for (AsmrLocalTrack track : copy) {
            items.add(factory.create(track.key(), track.title(), track.artist(), track.album(),
                    track.albumArtist(), track.path().toString()));
        }
        return items;
    }

    /** Creates a single native item; used by tests and callers adding one local track. */
    public static Object create(HostProbe.MediaFactory factory, AsmrLocalTrack track)
            throws ReflectiveOperationException {
        Objects.requireNonNull(factory, "factory");
        AsmrLocalTrack value = Objects.requireNonNull(track, "track");
        requirePlayable(value);
        return factory.create(value.key(), value.title(), value.artist(), value.album(),
                value.albumArtist(), value.path().toString());
    }

    /** Returns a defensive copy after validating size/start-index-independent constraints. */
    public static List<AsmrLocalTrack> validate(List<AsmrLocalTrack> tracks) {
        Objects.requireNonNull(tracks, "tracks");
        if (tracks.isEmpty()) throw new IllegalArgumentException("Empty local track list");
        if (tracks.size() > MAX_TRACKS) throw new IllegalArgumentException("Too many local tracks");
        List<AsmrLocalTrack> copy = new ArrayList<>(tracks.size());
        for (AsmrLocalTrack track : tracks) {
            AsmrLocalTrack value = Objects.requireNonNull(track, "track");
            requirePlayable(value);
            copy.add(value);
        }
        return copy;
    }

    private static void requirePlayable(AsmrLocalTrack track) {
        Path path = track.path();
        // Never echo the path in the message: it may contain user directory names.
        if (!path.isAbsolute() || !Files.isRegularFile(path)) {
            throw new IllegalArgumentException("Local audio file unavailable");
        }
    }
}
