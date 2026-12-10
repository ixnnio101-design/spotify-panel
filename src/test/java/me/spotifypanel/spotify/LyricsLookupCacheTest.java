package me.spotifypanel.spotify;

import me.spotifypanel.spotify.SpotifyClient.Lyrics;
import me.spotifypanel.spotify.SpotifyClient.LyricsStatus;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class LyricsLookupCacheTest {
    private static Lyrics result(String uri, LyricsStatus status) {
        return new Lyrics(uri, status, status == LyricsStatus.INSTRUMENTAL,
                List.of(), List.of(), status.name());
    }

    @Test
    public void notFoundEntriesExpireQuickly() {
        LyricsLookupCache cache = new LyricsLookupCache();
        cache.put(result("track:a", LyricsStatus.NOT_FOUND), 1_000L);

        assertEquals(LyricsStatus.NOT_FOUND, cache.get("track:a", 1_001L).status());
        assertNull(cache.get("track:a", 1_000L + LyricsLookupCache.NOT_FOUND_TTL_MS));
        assertEquals(0, cache.size());
    }

    @Test
    public void instrumentalEntriesLiveLongerThanMisses() {
        LyricsLookupCache cache = new LyricsLookupCache();
        cache.put(result("track:instrumental", LyricsStatus.INSTRUMENTAL), 1_000L);

        assertNotNull(cache.get("track:instrumental",
                1_000L + LyricsLookupCache.NOT_FOUND_TTL_MS + 1L));
        assertNull(cache.get("track:instrumental",
                1_000L + LyricsLookupCache.INSTRUMENTAL_TTL_MS));
    }

    @Test
    public void transientErrorsAreNotCached() {
        LyricsLookupCache cache = new LyricsLookupCache();
        cache.put(result("track:error", LyricsStatus.ERROR), 1_000L);
        assertNull(cache.get("track:error", 1_001L));
    }

    @Test
    public void explicitRemovalAllowsAnImmediateRetry() {
        LyricsLookupCache cache = new LyricsLookupCache();
        cache.put(result("track:a", LyricsStatus.NOT_FOUND), 1_000L);
        cache.remove("track:a");
        assertNull(cache.get("track:a", 1_001L));
    }

    @Test
    public void cacheUsesLruEviction() {
        LyricsLookupCache cache = new LyricsLookupCache();
        for (int i = 0; i < LyricsLookupCache.MAX_ENTRIES; i++) {
            cache.put(result("track:" + i, LyricsStatus.NOT_FOUND), 1_000L);
        }
        assertNotNull(cache.get("track:0", 1_001L));
        cache.put(result("track:new", LyricsStatus.NOT_FOUND), 1_000L);

        assertNull(cache.get("track:1", 1_001L));
        assertNotNull(cache.get("track:0", 1_001L));
        assertEquals(LyricsLookupCache.MAX_ENTRIES, cache.size());
    }
}
