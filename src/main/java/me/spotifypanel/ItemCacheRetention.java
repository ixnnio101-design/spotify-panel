package me.spotifypanel;

import java.util.Set;

/** Defines which library collections must remain in the item cache. */
final class ItemCacheRetention {
    private static final Set<String> CORE_COLLECTIONS = Set.of(
            "saved_tracks:liked",
            "saved_episodes:episodes"
    );

    private ItemCacheRetention() {
    }

    static boolean canEvict(String candidateKey, String visibleKey, Set<String> loadingKeys) {
        if (candidateKey == null || candidateKey.isBlank()) {
            return false;
        }
        if (CORE_COLLECTIONS.contains(candidateKey)) {
            return false;
        }
        if (candidateKey.equals(visibleKey)) {
            return false;
        }
        return loadingKeys == null || !loadingKeys.contains(candidateKey);
    }
}
