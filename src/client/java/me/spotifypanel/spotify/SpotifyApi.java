package me.spotifypanel.spotify;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Owns Spotify Web API transport, ETag caching, and shared rate-limit state. */
public final class SpotifyApi {
    private static final long RATE_LIMIT_FALLBACK_MS = 5_000L;
    private static final long RATE_LIMIT_MAX_COOLDOWN_MS = 5 * 60_000L;
    private static final long QUOTA_FALLBACK_COOLDOWN_MS = TimeUnit.HOURS.toMillis(24);
    private static final long QUOTA_MAX_COOLDOWN_MS = TimeUnit.DAYS.toMillis(7);
    private static final int MAX_LIBRARY_HTTP_CACHE_ENTRIES = 1_000;
    private static final long MAX_LIBRARY_HTTP_CACHE_BYTES = 96L * 1024L * 1024L;

    private record CachedGet(HttpResponse<String> response, String etag, long expiresAtMs) {}
    private final SpotifyAuth auth;
    private final BoundedLruCache<String, CachedGet> libraryHttpCache = new BoundedLruCache<>(
            MAX_LIBRARY_HTTP_CACHE_ENTRIES, MAX_LIBRARY_HTTP_CACHE_BYTES, SpotifyApi::cachedResponseWeight);
    private volatile long rateLimitCooldownUntilMs;
    private volatile long quotaCooldownUntilMs;
    private volatile long retryAfterMs;

    public SpotifyApi(SpotifyAuth auth) { this.auth = auth; }

    /** Approximate retained heap: response text plus headers/key bookkeeping overhead. */
    private static long cachedResponseWeight(CachedGet cached) {
        String body = cached.response().body();
        long bodyBytes = body == null ? 0L : (long) body.length() * Character.BYTES;
        long etagBytes = cached.etag() == null ? 0L : (long) cached.etag().length() * Character.BYTES;
        return 1_024L + bodyBytes + etagBytes;
    }

    /** Sends one Spotify request. All endpoints share the same cooldown. */
    public HttpResponse<String> send(String method, String path, String jsonBody)
            throws IOException, InterruptedException {
        long nowMs = System.currentTimeMillis();
        long remainingCooldown = cooldownRemainingMs(nowMs);
        if (remainingCooldown > 0) {
            retryAfterMs = Math.max(retryAfterMs, remainingCooldown);
            throw new IOException(cooldownMessage(nowMs));
        }
        String cacheKey = method.toUpperCase(Locale.ROOT) + " " + path;
        boolean cacheableGet = "GET".equalsIgnoreCase(method) && isLibraryCacheablePath(path);
        CachedGet cached = cacheableGet ? libraryHttpCache.get(cacheKey) : null;
        if (cached != null && nowMs < cached.expiresAtMs()) return cached.response();
        // Expired entries without validators can never be reused; remove them now.
        // Entries with an ETag stay available for a conditional revalidation request.
        if (cached != null && cached.etag().isEmpty()) {
            libraryHttpCache.remove(cacheKey);
            cached = null;
        }

        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://api.spotify.com/v1" + path))
                .header("Authorization", "Bearer " + auth.accessToken())
                .timeout(Duration.ofSeconds(10));
        if (cacheableGet && cached != null && !cached.etag().isEmpty()) request.header("If-None-Match", cached.etag());
        if (jsonBody == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(jsonBody));

        HttpResponse<String> response = Net.http().send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429) register429(response);

        if (cacheableGet && response.statusCode() == 304 && cached != null) {
            long expiresAt = cacheExpiry(response.headers(), System.currentTimeMillis());
            if (isNoStore(response.headers())) libraryHttpCache.remove(cacheKey);
            else libraryHttpCache.put(cacheKey, new CachedGet(cached.response(), cached.etag(), expiresAt));
            return cached.response();
        }
        if (cacheableGet && response.statusCode() == 200) {
            String etag = response.headers().firstValue("ETag").orElse("");
            long expiresAt = cacheExpiry(response.headers(), System.currentTimeMillis());
            if (!isNoStore(response.headers()) && (!etag.isEmpty() || expiresAt > System.currentTimeMillis()))
                libraryHttpCache.put(cacheKey, new CachedGet(response, etag, expiresAt));
            else libraryHttpCache.remove(cacheKey);
        }
        return response;
    }

    private synchronized void register429(HttpResponse<String> response) {
        long nowMs = System.currentTimeMillis();
        String retryAfter = response.headers().firstValue("Retry-After").orElse("");
        boolean quotaExceeded = "QUOTA_EXCEEDED".equals(apiErrorReason(response.body()));
        long delayMs = quotaExceeded
                ? Net.retryAfterDelayMillis(retryAfter, QUOTA_FALLBACK_COOLDOWN_MS, QUOTA_MAX_COOLDOWN_MS)
                : Net.retryAfterDelayMillis(retryAfter, RATE_LIMIT_FALLBACK_MS, RATE_LIMIT_MAX_COOLDOWN_MS);
        long untilMs = nowMs + Math.max(1_000L, delayMs);
        if (quotaExceeded) {
            quotaCooldownUntilMs = Math.max(quotaCooldownUntilMs, untilMs);
            delayMs = Math.max(1_000L, quotaCooldownUntilMs - nowMs);
        } else {
            rateLimitCooldownUntilMs = Math.max(rateLimitCooldownUntilMs, untilMs);
            delayMs = Math.max(1_000L, rateLimitCooldownUntilMs - nowMs);
        }
        retryAfterMs = Math.max(retryAfterMs, delayMs);
    }

    public long cooldownRemainingMs(long nowMs) {
        return Math.max(0L, Math.max(rateLimitCooldownUntilMs, quotaCooldownUntilMs) - nowMs);
    }
    public String cooldownMessage(long nowMs) {
        long quotaRemaining = quotaCooldownUntilMs - nowMs;
        long rateRemaining = rateLimitCooldownUntilMs - nowMs;
        if (quotaRemaining > rateRemaining && quotaRemaining > 0) return quotaCooldownMessage(quotaRemaining);
        if (rateRemaining > 0) return rateLimitCooldownMessage(rateRemaining);
        return quotaRemaining > 0 ? quotaCooldownMessage(quotaRemaining) : "";
    }
    public String messageFor429(String body) {
        long nowMs = System.currentTimeMillis();
        if ("QUOTA_EXCEEDED".equals(apiErrorReason(body)))
            return quotaCooldownMessage(Math.max(1_000L, quotaCooldownUntilMs - nowMs));
        return rateLimitCooldownMessage(Math.max(1_000L, rateLimitCooldownUntilMs - nowMs));
    }
    public long retryAfterMs() { return retryAfterMs; }
    public void beginLibraryRefresh() { retryAfterMs = 0L; }
    public void clearLibraryCache() { libraryHttpCache.clear(); }
    public void invalidatePlaylistItems(String playlistId) {
        if (playlistId == null || playlistId.isEmpty()) return;
        String prefix = "GET /playlists/" + playlistId + "/items";
        libraryHttpCache.removeIf(key -> key.startsWith(prefix));
    }

    private static boolean isLibraryCacheablePath(String path) {
        return path.startsWith("/me/playlists") || path.startsWith("/me/albums")
                || path.startsWith("/me/tracks") || path.startsWith("/playlists/")
                || path.startsWith("/albums/");
    }
    private static boolean isNoStore(HttpHeaders headers) {
        return headers.firstValue("Cache-Control").orElse("").toLowerCase(Locale.ROOT).contains("no-store");
    }
    private static long cacheExpiry(HttpHeaders headers, long nowMs) {
        String cacheControl = headers.firstValue("Cache-Control").orElse("");
        Matcher matcher = Pattern.compile("(?:s-maxage|max-age)\\s*=\\s*(\\d+)", Pattern.CASE_INSENSITIVE)
                .matcher(cacheControl);
        if (!matcher.find()) return nowMs;
        try {
            long maxAge = Long.parseLong(matcher.group(1));
            long age = Long.parseLong(headers.firstValue("Age").orElse("0"));
            return nowMs + Math.max(0L, maxAge - age) * 1_000L;
        } catch (NumberFormatException ignored) { return nowMs; }
    }
    private static String apiErrorReason(String body) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonElement error = root.get("error");
            if (error != null && error.isJsonObject())
                return str(error.getAsJsonObject(), "reason").trim().toUpperCase(Locale.ROOT);
        } catch (Exception ignored) {}
        return "";
    }
    public static String apiMessage(String body) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            if (root.has("error") && root.get("error").isJsonObject()) return str(root.getAsJsonObject("error"), "message");
            if (root.has("error_description")) return str(root, "error_description");
        } catch (Exception ignored) {}
        return "";
    }
    private static String str(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element == null || element.isJsonNull() ? "" : element.getAsString();
    }
    private static String quotaCooldownMessage(long ms) {
        return "Квота Spotify Web API приложения исчерпана (QUOTA_EXCEEDED). Повторная проверка не раньше чем через "
                + formatCooldownDuration(ms) + ". Проверь квоту приложения в Spotify Developer Dashboard.";
    }
    private static String rateLimitCooldownMessage(long ms) {
        return "Spotify ограничил частоту запросов (HTTP 429). Повторная попытка не раньше чем через "
                + formatCooldownDuration(ms) + ".";
    }
    private static String formatCooldownDuration(long ms) {
        long seconds = Math.max(1L, (ms + 999L) / 1_000L);
        if (seconds < 60L) return seconds + " сек.";
        long minutes = (seconds + 59L) / 60L;
        if (minutes < 60L) return minutes + " мин.";
        long hours = (minutes + 59L) / 60L;
        if (hours < 24L) return hours + " ч.";
        return ((hours + 23L) / 24L) + " дн.";
    }
}
