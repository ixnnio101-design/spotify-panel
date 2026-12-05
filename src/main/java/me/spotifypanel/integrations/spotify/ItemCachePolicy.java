package me.spotifypanel.integrations.spotify;

import java.util.Objects;

/** Shared eviction policy for playlist and library item caches. */
final class ItemCachePolicy {
    private ItemCachePolicy() {}

    static boolean isPinned(String key, boolean inFlight, String visibleKey) {
        return inFlight
                || Objects.equals(key, visibleKey)
                || "saved_tracks:liked".equals(key)
                || "saved_episodes:episodes".equals(key);
    }
}
