package me.spotifypanel.integrations.spotify;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Spotify library pagination, kept outside the playback coordinator. */
final class SpotifyLibraryApi {
    record PageData(List<JsonObject> objects, int total) {
        PageData {
            objects = objects == null ? List.of() : List.copyOf(objects);
        }
    }

    private final SpotifyApi api;
    private final SpotifyAuth auth;

    SpotifyLibraryApi(SpotifyApi api, SpotifyAuth auth) {
        this.api = api;
        this.auth = auth;
    }

    /** Fetches every offset page advertised by Spotify; there is no local 1,000-item cap. */
    PageData fetchOffsetPages(String endpoint) throws Exception {
        List<JsonObject> out = new ArrayList<>();
        long offset = 0L;
        int total = 0;
        boolean first = true;

        while (true) {
            String separator = endpoint.contains("?") ? "&" : "?";
            HttpResponse<String> response = api.send("GET",
                    endpoint + separator + "limit=50&offset=" + offset, null);
            requireSuccess(response);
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

            long nextOffset = SpotifyPagination.nextOffset(page, offset, received);
            if (nextOffset < 0L) break;
            offset = nextOffset;
        }
        return new PageData(out, total);
    }

    /** Fetches only the first page when a lightweight library refresh is sufficient. */
    PageData fetchFirstPage(String endpoint) throws Exception {
        String separator = endpoint.contains("?") ? "&" : "?";
        HttpResponse<String> response = api.send("GET", endpoint + separator + "limit=50&offset=0", null);
        requireSuccess(response);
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
            HttpResponse<String> response = api.send("GET", path, null);
            requireSuccess(response);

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
            String nextAfter = text(cursors, "after");
            if (received == 0 || nextAfter.isBlank() || !seenCursors.add(nextAfter)) break;
            after = nextAfter;
        }
        return new PageData(out, total);
    }

    private void requireSuccess(HttpResponse<String> response) throws IOException {
        if (response.statusCode() == 401) auth.invalidate();
        if (response.statusCode() != 200) {
            String message = SpotifyApi.apiMessage(response.body());
            throw new IOException("HTTP " + response.statusCode()
                    + (message.isEmpty() ? "" : ": " + message));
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

    private static String text(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) return "";
        try {
            return object.get(key).getAsString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }
}
