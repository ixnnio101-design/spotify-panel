package me.spotifypanel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Paginated reads for Spotify library collections, separated from playback state. */
final class SpotifyLibraryApi {
    record PageData(List<JsonObject> objects, int total) {
        PageData {
            objects = objects == null ? List.of() : List.copyOf(objects);
        }
    }

    private static final Pattern OFFSET_PARAMETER =
            Pattern.compile("(?:^|&)offset=(\\d+)(?:&|$)");

    private final SpotifyApi api;
    private final SpotifyAuth auth;

    SpotifyLibraryApi(SpotifyApi api, SpotifyAuth auth) {
        this.api = api;
        this.auth = auth;
    }

    /** Fetch every page advertised by Spotify's next link; there is no client-side 1,000-item cap. */
    PageData fetchOffsetPages(String endpoint) throws Exception {
        List<JsonObject> out = new ArrayList<>();
        long offset = 0L;
        int total = 0;
        boolean first = true;

        while (true) {
            String separator = endpoint.contains("?") ? "&" : "?";
            String path = endpoint + separator + "limit=50&offset=" + offset;
            var response = api.send("GET", path, null);
            requireSuccess(response.statusCode(), response.body());

            JsonObject page = JsonParser.parseString(response.body()).getAsJsonObject();
            if (first) {
                total = safeInt(page, "total");
                first = false;
            }
            JsonArray items = page.has("items") && page.get("items").isJsonArray()
                    ? page.getAsJsonArray("items") : new JsonArray();
            int received = items.size();
            for (JsonElement element : items) {
                if (element.isJsonObject()) out.add(element.getAsJsonObject());
            }

            long next = nextOffset(page, offset, received);
            if (next < 0L) break;
            offset = next;
        }
        return new PageData(out, total);
    }

    /** Fetch only the newest 50 saved tracks for near-live synchronization. */
    PageData fetchFirstPage(String endpoint) throws Exception {
        String separator = endpoint.contains("?") ? "&" : "?";
        var response = api.send("GET", endpoint + separator + "limit=50&offset=0", null);
        requireSuccess(response.statusCode(), response.body());

        JsonObject page = JsonParser.parseString(response.body()).getAsJsonObject();
        List<JsonObject> objects = new ArrayList<>();
        JsonArray items = page.has("items") && page.get("items").isJsonArray()
                ? page.getAsJsonArray("items") : new JsonArray();
        for (JsonElement element : items) {
            if (element.isJsonObject()) objects.add(element.getAsJsonObject());
        }
        return new PageData(objects, safeInt(page, "total"));
    }

    /** Cursor pagination has no page-count cap; repeated cursors are treated as a broken response. */
    PageData fetchFollowedArtists() throws Exception {
        List<JsonObject> out = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String after = "";
        int total = 0;
        boolean first = true;

        while (true) {
            String path = "/me/following?type=artist&limit=50"
                    + (after.isEmpty() ? "" : "&after=" + URLEncoder.encode(after, StandardCharsets.UTF_8));
            var response = api.send("GET", path, null);
            requireSuccess(response.statusCode(), response.body());

            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject artists = root.has("artists") && root.get("artists").isJsonObject()
                    ? root.getAsJsonObject("artists") : new JsonObject();
            if (first) {
                total = safeInt(artists, "total");
                first = false;
            }

            JsonArray items = artists.has("items") && artists.get("items").isJsonArray()
                    ? artists.getAsJsonArray("items") : new JsonArray();
            int received = items.size();
            for (JsonElement element : items) {
                if (element.isJsonObject()) out.add(element.getAsJsonObject());
            }

            JsonObject cursors = artists.has("cursors") && artists.get("cursors").isJsonObject()
                    ? artists.getAsJsonObject("cursors") : new JsonObject();
            String nextAfter = str(cursors, "after");
            if (received == 0 || nextAfter.isEmpty() || !seenCursors.add(nextAfter)) break;
            after = nextAfter;
        }
        return new PageData(out, total);
    }

    /**
     * Returns -1 when there is no next page. Prefer the offset in Spotify's next URL;
     * fall back to current offset + returned count for older/partial response shapes.
     */
    static long nextOffset(JsonObject page, long currentOffset, int received) throws IOException {
        if (received <= 0 || !page.has("next") || page.get("next").isJsonNull()) return -1L;
        String nextUrl = str(page, "next");
        if (nextUrl.isBlank()) return -1L;

        long next = currentOffset + received;
        try {
            URI uri = URI.create(nextUrl);
            String query = uri.getRawQuery();
            if (query != null) {
                Matcher matcher = OFFSET_PARAMETER.matcher(query);
                if (matcher.find()) next = Long.parseLong(matcher.group(1));
            }
        } catch (RuntimeException ignored) {
            // The next link is used as a continuation signal; offset can still advance by page size.
        }

        if (next <= currentOffset || next > Integer.MAX_VALUE) {
            throw new IOException("Spotify вернул некорректное смещение следующей страницы: " + next);
        }
        return next;
    }

    private void requireSuccess(int status, String body) throws IOException {
        if (status == 401) auth.invalidate();
        if (status != 200) {
            String message = SpotifyApi.apiMessage(body);
            throw new IOException("HTTP " + status + (message.isEmpty() ? "" : ": " + message));
        }
    }

    private static int safeInt(JsonObject object, String key) {
        try {
            long value = object.has(key) && !object.get(key).isJsonNull()
                    ? object.get(key).getAsLong() : 0L;
            return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static String str(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) return "";
        try {
            return object.get(key).getAsString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }
}
