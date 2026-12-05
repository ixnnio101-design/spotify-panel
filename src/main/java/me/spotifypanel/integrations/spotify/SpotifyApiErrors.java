package me.spotifypanel.integrations.spotify;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Parses Spotify's documented error response shape without conflating rate limits and quota exhaustion. */
final class SpotifyApiErrors {
    private SpotifyApiErrors() {}

    static boolean isQuotaExceeded(String body) {
        return "QUOTA_EXCEEDED".equals(reason(body));
    }

    static String message(String body) {
        if (isQuotaExceeded(body)) return "Квота Spotify API исчерпана (QUOTA_EXCEEDED)";
        JsonObject root = parse(body);
        if (root == null) return "";
        JsonObject error = object(root.get("error"));
        String message = text(error, "message");
        if (message.isBlank()) message = text(root, "message");
        if (message.isBlank()) message = text(root, "error_description");
        return message;
    }

    static String reason(String body) {
        JsonObject root = parse(body);
        if (root == null) return "";
        JsonObject error = object(root.get("error"));
        String reason = text(error, "reason");
        return reason.isBlank() ? text(root, "reason") : reason;
    }

    private static JsonObject parse(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonElement parsed = JsonParser.parseString(body);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static JsonObject object(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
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
