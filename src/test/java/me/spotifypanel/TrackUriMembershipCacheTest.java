package me.spotifypanel;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.Assert.*;

public class TrackUriMembershipCacheTest {
    @Test
    public void reusesLookupForTheSameImmutableListAndUri() {
        TrackUriMembershipCache<String> cache = new TrackUriMembershipCache<>();
        List<String> items = List.of("track:a", "track:b", "track:c");
        AtomicInteger inspected = new AtomicInteger();
        Function<String, String> uri = item -> {
            inspected.incrementAndGet();
            return item;
        };

        assertTrue(cache.contains(items, "track:c", uri));
        assertEquals(3, inspected.get());

        assertTrue(cache.contains(items, "track:c", uri));
        assertEquals("Repeated render frames must reuse the previous lookup", 3, inspected.get());
    }

    @Test
    public void recalculatesWhenTheListOrPlayingUriChanges() {
        TrackUriMembershipCache<String> cache = new TrackUriMembershipCache<>();
        List<String> first = List.of("track:a", "track:b");
        List<String> second = List.of("track:c", "track:d");

        assertTrue(cache.contains(first, "track:b", Function.identity()));
        assertFalse(cache.contains(first, "track:c", Function.identity()));
        assertTrue(cache.contains(second, "track:c", Function.identity()));
    }

    @Test
    public void emptyUriAndNullListNeverMatch() {
        TrackUriMembershipCache<String> cache = new TrackUriMembershipCache<>();
        assertFalse(cache.contains(List.of("track:a"), "", Function.identity()));
        assertFalse(cache.contains(null, "track:a", Function.identity()));
    }
}
