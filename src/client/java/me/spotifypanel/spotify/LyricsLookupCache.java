package me.spotifypanel.spotify;

import me.spotifypanel.spotify.SpotifyClient.Lyrics;
import me.spotifypanel.spotify.SpotifyClient.LyricsStatus;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Short-lived cache for definitive negative lyric lookups.
 * Transient provider/network errors are deliberately not cached.
 */
final class LyricsLookupCache {
    static final int MAX_ENTRIES = 128;
    static final long NOT_FOUND_TTL_MS = 30_000L;
    static final long INSTRUMENTAL_TTL_MS = 10L * 60L * 1_000L;

    private record Entry(Lyrics value, long expiresAtMs) {}

    private final LinkedHashMap<String, Entry> entries =
            new LinkedHashMap<>(16, 0.75f, true);

    synchronized Lyrics get(String trackUri, long nowMs) {
        if (trackUri == null || trackUri.isBlank()) return null;
        Entry entry = entries.get(trackUri);
        if (entry == null) return null;
        if (nowMs >= entry.expiresAtMs()) {
            entries.remove(trackUri);
            return null;
        }
        return entry.value();
    }

    synchronized void put(Lyrics lyrics, long nowMs) {
        if (lyrics == null || lyrics.trackUri() == null || lyrics.trackUri().isBlank()) return;

        long ttlMs = switch (lyrics.status()) {
            case NOT_FOUND -> NOT_FOUND_TTL_MS;
            case INSTRUMENTAL -> INSTRUMENTAL_TTL_MS;
            default -> 0L;
        };
        if (ttlMs == 0L) return;

        entries.put(lyrics.trackUri(), new Entry(lyrics, nowMs + ttlMs));
        while (entries.size() > MAX_ENTRIES) {
            Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    synchronized void remove(String trackUri) {
        if (trackUri != null) entries.remove(trackUri);
    }

    synchronized void clear() {
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }
}
