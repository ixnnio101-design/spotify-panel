package me.spotifypanel;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItemCacheRetentionTest {

    @Test
    void keepsLikedSongsPinned() {
        assertFalse(ItemCacheRetention.canEvict(
                "saved_tracks:liked", "", Set.of()));
    }

    @Test
    void keepsSavedEpisodesPinned() {
        assertFalse(ItemCacheRetention.canEvict(
                "saved_episodes:episodes", "", Set.of()));
    }

    @Test
    void keepsCurrentlyVisibleCollectionPinned() {
        assertFalse(ItemCacheRetention.canEvict(
                "playlist:open", "playlist:open", Set.of()));
    }

    @Test
    void keepsCollectionPinnedWhileLoading() {
        assertFalse(ItemCacheRetention.canEvict(
                "playlist:loading", "", Set.of("playlist:loading")));
    }

    @Test
    void evictsInactiveCollectionsToRespectCacheLimit() {
        assertTrue(ItemCacheRetention.canEvict(
                "playlist:inactive", "playlist:open", Set.of()));
    }
}
