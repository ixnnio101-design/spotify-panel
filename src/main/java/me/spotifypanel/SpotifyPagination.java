package me.spotifypanel;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validates Spotify offset pagination and prevents stalled/repeating page loops. */
final class SpotifyPagination {
    private static final Pattern OFFSET_PARAMETER =
            Pattern.compile("(?:^|&)offset=(\\d+)(?:&|$)");

    private SpotifyPagination() {}

    static long nextOffset(JsonObject page, long currentOffset, int received) throws IOException {
        if (received <= 0 || page == null || !page.has("next") || page.get("next").isJsonNull()) {
            return -1L;
        }

        String nextUrl = page.get("next").getAsString();
        if (nextUrl == null || nextUrl.isBlank()) return -1L;

        long next = currentOffset + received;
        try {
            String query = URI.create(nextUrl).getRawQuery();
            if (query != null) {
                Matcher matcher = OFFSET_PARAMETER.matcher(query);
                if (matcher.find()) next = Long.parseLong(matcher.group(1));
            }
        } catch (IllegalArgumentException | NumberFormatException invalidNextLink) {
            throw new IOException("Spotify returned an invalid pagination link", invalidNextLink);
        }

        if (next <= currentOffset || next > Integer.MAX_VALUE) {
            throw new IOException("Spotify returned a non-advancing or unsupported page offset: " + next);
        }
        return next;
    }
}
