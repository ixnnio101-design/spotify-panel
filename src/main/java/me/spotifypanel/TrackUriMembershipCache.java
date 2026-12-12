package me.spotifypanel;

import java.util.List;
import java.util.function.Function;

/**
 * Caches a URI membership lookup for an immutable list snapshot.
 * Callers must replace the list instance when its contents change.
 */
final class TrackUriMembershipCache<T> {
    private List<T> lastItems;
    private String lastUri = "";
    private boolean initialized;
    private boolean lastResult;

    boolean contains(List<T> items, String uri, Function<? super T, String> uriSelector) {
        if (items == null || uri == null || uri.isEmpty()) {
            clear();
            return false;
        }

        if (!initialized || items != lastItems || !uri.equals(lastUri)) {
            initialized = true;
            lastItems = items;
            lastUri = uri;
            lastResult = false;
            for (T item : items) {
                if (item != null && uri.equals(uriSelector.apply(item))) {
                    lastResult = true;
                    break;
                }
            }
        }
        return lastResult;
    }

    void clear() {
        lastItems = null;
        lastUri = "";
        initialized = false;
        lastResult = false;
    }
}
