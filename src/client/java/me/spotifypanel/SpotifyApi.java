package me.spotifypanel;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spotify Web API transport, conditional GET cache and shared rate-limit policy.
 * Keeps HTTP details out of the playback/library coordinator.
 */
final class SpotifyApi {
    private static final long DEFAULT_RATE_LIMIT_MS = 5_000L;
    private static final long MAX_RATE_LIMIT_MS = 5 * 60_000L;
    private static final long DEFAULT_QUOTA_BACKOFF_MS = 60_000L;
    private static final long MAX_QUOTA_BACKOFF_MS = 15 * 60_000L;
    private static final long MAX_QUOTA_RETRY_AFTER_MS = 24 * 60 * 60_000L;

    private record CachedGet(HttpResponse<String> response, String etag, long expiresAtMs) {}

    private final SpotifyAuth auth;
    private final LongConsumer rateLimitListener;
    private final Map<String, CachedGet> libraryHttpCache = new ConcurrentHashMap<>();
    private final AtomicInteger quotaBackoffStep = new AtomicInteger();

    private volatile long cooldownUntilMs;
    private volatile boolean quotaCooldown;

    SpotifyApi(SpotifyAuth auth, LongConsumer rateLimitListener) {
        this.auth = auth;
        this.rateLimitListener = rateLimitListener == null ? ignored -> {} : rateLimitListener;
    }

    long cooldownUntilMs() {
        return cooldownUntilMs;
    }

    String cooldownMessage() {
        return quotaCooldown
                ? "Квота Spotify API исчерпана (QUOTA_EXCEEDED). Повторная проверка будет позже."
                : "Spotify временно ограничил частоту запросов. Повторная проверка будет позже.";
    }

    HttpResponse<String> send(String method, String path, String jsonBody) throws Exception {
        long now = System.currentTimeMillis();
        long remainingCooldown = cooldownUntilMs - now;
        if (remainingCooldown > 0L) {
            String cause = quotaCooldown ? "Квота Spotify API исчерпана (QUOTA_EXCEEDED)"
                    : "Spotify временно ограничил запросы";
            throw new IOException(cause + ". Повтори через "
                    + Math.max(1L, (remainingCooldown + 999L) / 1_000L) + " сек.");
        }

        String cacheKey = method.toUpperCase(Locale.ROOT) + " " + path;
        boolean cacheableGet = "GET".equalsIgnoreCase(method) && isLibraryCacheablePath(path);
        CachedGet cached = cacheableGet ? libraryHttpCache.get(cacheKey) : null;
        if (cached != null && now < cached.expiresAtMs()) return cached.response();

        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("https://api.spotify.com/v1" + path))
                .header("Authorization", "Bearer " + auth.accessToken())
                .timeout(Duration.ofSeconds(10));
        if (cacheableGet && cached != null && !cached.etag().isEmpty()) {
            request.header("If-None-Match", cached.etag());
        }
        if (jsonBody == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        }

        HttpResponse<String> response = Net.http().send(
                request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429) {
            handleRateLimit(response);
        } else if (response.statusCode() >= 200 && response.statusCode() < 300) {
            // A successful request after the cooldown is evidence that the quota window
            // has recovered; start a fresh exponential fallback if Spotify limits us again.
            if (System.currentTimeMillis() >= cooldownUntilMs) {
                quotaCooldown = false;
                quotaBackoffStep.set(0);
            }
        }

        if (cacheableGet && response.statusCode() == 304 && cached != null) {
            long expiresAt = cacheExpiry(response.headers(), System.currentTimeMillis());
            if (isNoStore(response.headers())) {
                libraryHttpCache.remove(cacheKey);
            } else {
                libraryHttpCache.put(cacheKey,
                        new CachedGet(cached.response(), cached.etag(), expiresAt));
            }
            return cached.response();
        }
        if (cacheableGet && response.statusCode() == 200) {
            String etag = response.headers().firstValue("ETag").orElse("");
            long expiresAt = cacheExpiry(response.headers(), System.currentTimeMillis());
            if (!isNoStore(response.headers())
                    && (!etag.isEmpty() || expiresAt > System.currentTimeMillis())) {
                libraryHttpCache.put(cacheKey, new CachedGet(response, etag, expiresAt));
            } else {
                libraryHttpCache.remove(cacheKey);
            }
        }
        return response;
    }

    private void handleRateLimit(HttpResponse<String> response) {
        String retryAfter = response.headers().firstValue("Retry-After").orElse("").trim();
        boolean quotaExceeded = isQuotaExceeded(response.body());
        long delayMs;
        quotaCooldown = quotaExceeded;
        if (quotaExceeded) {
            if (retryAfter.isEmpty()) {
                int attempt = Math.min(20, quotaBackoffStep.getAndIncrement());
                delayMs = Math.min(MAX_QUOTA_BACKOFF_MS,
                        DEFAULT_QUOTA_BACKOFF_MS << Math.min(attempt, 4));
            } else {
                delayMs = Net.retryAfterDelayMillis(
                        retryAfter, DEFAULT_QUOTA_BACKOFF_MS, MAX_QUOTA_RETRY_AFTER_MS);
            }
        } else {
            quotaBackoffStep.set(0);
            delayMs = Net.retryAfterDelayMillis(
                    retryAfter, DEFAULT_RATE_LIMIT_MS, MAX_RATE_LIMIT_MS);
        }

        delayMs = Math.max(1_000L, delayMs);
        cooldownUntilMs = Math.max(cooldownUntilMs, System.currentTimeMillis() + delayMs);
        rateLimitListener.accept(delayMs);
    }

    void clearLibraryCache() {
        libraryHttpCache.clear();
    }

    void invalidatePlaylistItems(String playlistId) {
        if (playlistId == null || playlistId.isBlank()) return;
        String prefix = "GET /playlists/" + playlistId + "/items";
        libraryHttpCache.keySet().removeIf(key -> key.startsWith(prefix));
    }

    private static boolean isLibraryCacheablePath(String path) {
        return path.startsWith("/me/playlists") || path.startsWith("/me/albums")
                || path.startsWith("/me/tracks") || path.startsWith("/playlists/")
                || path.startsWith("/albums/");
    }

    private static boolean isNoStore(HttpHeaders headers) {
        return headers.firstValue("Cache-Control").orElse("")
                .toLowerCase(Locale.ROOT).contains("no-store");
    }

    /** Uses Spotify's Cache-Control max-age/Age headers when supplied. */
    private static long cacheExpiry(HttpHeaders headers, long nowMs) {
        String cacheControl = headers.firstValue("Cache-Control").orElse("");
        Matcher matcher = Pattern.compile(
                "(?:s-maxage|max-age)\\s*=\\s*(\\d+)", Pattern.CASE_INSENSITIVE)
                .matcher(cacheControl);
        if (!matcher.find()) return nowMs;
        try {
            long maxAgeSeconds = Long.parseLong(matcher.group(1));
            long ageSeconds = Long.parseLong(headers.firstValue("Age").orElse("0"));
            return nowMs + Math.max(0L, maxAgeSeconds - ageSeconds) * 1_000L;
        } catch (NumberFormatException ignored) {
            return nowMs;
        }
    }

    static boolean isQuotaExceeded(String body) {
        return "QUOTA_EXCEEDED".equals(apiErrorReason(body));
    }

    static String apiErrorReason(String body) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            if (root.has("error") && root.get("error").isJsonObject()) {
                return str(root.getAsJsonObject("error"), "reason");
            }
            return str(root, "reason");
        } catch (Exception ignored) {
            return "";
        }
    }

    static String apiMessage(String body) {
        if (isQuotaExceeded(body)) return "Квота Spotify API исчерпана (QUOTA_EXCEEDED)";
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            if (root.has("error") && root.get("error").isJsonObject()) {
                return str(root.getAsJsonObject("error"), "message");
            }
            if (root.has("error_description")) return str(root, "error_description");
        } catch (Exception ignored) {
        }
        return "";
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
