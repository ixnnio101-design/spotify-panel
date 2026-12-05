package me.spotifypanel.integrations.spotify;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ItemCachePolicyTest {
    @Test
    void pinsCollectionsThatAreCurrentlyLoading() {
        assertTrue(ItemCachePolicy.isPinned("playlist-123", true, null));
    }

    @Test
    void pinsTheVisibleCollection() {
        assertTrue(ItemCachePolicy.isPinned("playlist-123", false, "playlist-123"));
    }

    @Test
    void keepsCoreLibraryCollectionsPinned() {
        assertTrue(ItemCachePolicy.isPinned("saved_tracks:liked", false, null));
        assertTrue(ItemCachePolicy.isPinned("saved_episodes:episodes", false, null));
    }

    @Test
    void allowsOrdinaryInactiveCollectionsToBeEvicted() {
        assertFalse(ItemCachePolicy.isPinned("playlist-older", false, "playlist-current"));
    }
}
