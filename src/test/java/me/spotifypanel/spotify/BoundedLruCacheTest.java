package me.spotifypanel.spotify;

import org.junit.Test;

import static org.junit.Assert.*;

public class BoundedLruCacheTest {
    @Test
    public void evictsLeastRecentlyUsedEntriesToRespectWeightLimit() {
        BoundedLruCache<String, byte[]> cache =
                new BoundedLruCache<>(10L, value -> value.length);

        cache.put("a", new byte[6]);
        cache.put("b", new byte[4]);
        assertNotNull(cache.get("a")); // "a" becomes most recently used.
        cache.put("c", new byte[5]);

        assertNull(cache.get("b"));
        assertNotNull(cache.get("a"));
        assertNotNull(cache.get("c"));
        assertTrue(cache.currentWeight() <= 10L);
    }

    @Test
    public void removeIfReleasesTheWeightOfRemovedEntries() {
        BoundedLruCache<String, byte[]> cache =
                new BoundedLruCache<>(10L, value -> value.length);
        cache.put("playlist:one:0", new byte[3]);
        cache.put("playlist:two:0", new byte[4]);
        cache.put("album:three:0", new byte[2]);

        cache.removeIf(key -> key.startsWith("playlist:"));

        assertEquals(1, cache.size());
        assertEquals(2L, cache.currentWeight());
        assertNotNull(cache.get("album:three:0"));
    }
}
