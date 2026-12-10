package me.spotifypanel.spotify;

import me.spotifypanel.SpotifyPanelMod;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import static me.spotifypanel.spotify.SpotifyClient.*;
import static me.spotifypanel.spotify.SpotifyData.*;
public final class LyricsManager {
 private static final Logger LOG=LoggerFactory.getLogger("spotifypanel");
    /** Команды управления идут строго по очереди, чтобы громкость/перемотка не приходили в перепутанном порядке. */
    /** One coordinator, four providers, and a single end-to-end search deadline. */
    private static final long LYRICS_MAX_SEARCH_MS = 8_000L;
    private static final long LYRICS_FAST_PASS_TIMEOUT_MS = 3_000L;
    private static final long LYRICS_PROVIDER_TIMEOUT_MS = 6_500L;
    private static final Pattern LRC_TIMESTAMP_PATTERN = Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern TTML_CLOCK_PATTERN = Pattern.compile("^(?:(\\d+):)?(\\d{2}):(\\d{2})(?:\\.(\\d+))?$");
    private static final Pattern TTML_OFFSET_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)(ms|s|m|h)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LRC_METADATA_TAG_PATTERN = Pattern.compile("(?i)\\[([a-z]+):([^\\]]*)\\]");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern DIACRITIC_PATTERN = Pattern.compile("\\p{M}+");
    private static final Pattern FEATURE_SUFFIX_PATTERN = Pattern.compile("\\b(?:feat(?:uring)?|ft)\\.?\\s+.*$");
    private static final Pattern NON_ALPHANUMERIC_PATTERN = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern ARTIST_SEPARATOR_PATTERN = Pattern.compile("[,&;/]+");
    private static final Pattern LRC_LINE_BREAK_PATTERN = Pattern.compile("\\n");
    private final ExecutorService lyricsExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "spotifypanel-lyrics-coordinator");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService lyricsProviderExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "spotifypanel-lyrics-provider");
        t.setDaemon(true);
        return t;
    });
    private volatile Future<?> lyricsFuture;
    private volatile long lyricsResumeRetryAfterMs;
    private final AtomicLong lyricsRequestSequence = new AtomicLong();
    private volatile String lyricsRequestedUri = "";
    private volatile String lyricsRequestedIsrc = "";
    private volatile Lyrics lyrics = Lyrics.empty();
    private static final int MAX_CACHED_LYRICS_TRACKS = 200;
    private static final long MAX_CACHED_LYRICS_BYTES = 8L * 1024L * 1024L;
    private final BoundedLruCache<String, Lyrics> lyricsRamCache = new BoundedLruCache<>(
            MAX_CACHED_LYRICS_TRACKS, MAX_CACHED_LYRICS_BYTES, LyricsManager::estimateLyricsWeight);
    // Briefly memoize misses/instrumental results so revisiting a track does not fan out
    // to all remote providers again. Explicit resume retries bypass this cache.
    private final LyricsLookupCache recentLookupCache = new LyricsLookupCache();

    // Provider cooldowns are shared across track changes; honor Retry-After per service.
    private volatile long liriqoCooldownUntilMs;
    private volatile long lyricaCooldownUntilMs;
    private volatile long betterLyricsCooldownUntilMs;


 private volatile Predicate<String> currentTrackChecker=ignored->false;
    private static long estimateLyricsWeight(Lyrics value) {
        long weight = 128L;
        weight += (long) value.trackUri().length() * 2L;
        weight += (long) value.message().length() * 2L;
        for (String line : value.plainLines()) {
            weight += 40L + (long) line.length() * 2L;
        }
        for (LyricLine line : value.syncedLines()) {
            weight += 48L + (long) line.text().length() * 2L;
        }
        return weight;
    }

    private static boolean isCacheableLyrics(Lyrics value) {
        return value != null && value.status() == LyricsStatus.FOUND
                && !value.syncedLines().isEmpty();
    }


 private boolean isLyricsTrackCurrent(String uri){return currentTrackChecker.test(uri);}
    public void clearCurrentLyrics() {
        lyricsRequestSequence.incrementAndGet();
        Future<?> previous = lyricsFuture;
        if (previous != null) previous.cancel(true);
        lyricsFuture = null;
        lyricsResumeRetryAfterMs = 0L;
        lyricsRequestedUri = "";
        lyricsRequestedIsrc = "";
        if (lyrics.status() != LyricsStatus.IDLE || !lyrics.trackUri().isEmpty()) {
            lyrics = Lyrics.empty();
        }
    }

    /** Start an on-demand lookup when Spotify reports a new track. Lyrics stay in RAM only. */
    private void requestLyricsForTrack(Track track) {
        if (track == null || track.uri() == null || track.uri().isBlank()) {
            clearCurrentLyrics();
            return;
        }
        String uri = track.uri();
        String incomingIsrc = track.isrc() == null ? "" : track.isrc().trim();
        boolean sameUri = uri.equals(lyricsRequestedUri);
        boolean improvedIsrc = sameUri && !incomingIsrc.isBlank()
                && !incomingIsrc.equalsIgnoreCase(lyricsRequestedIsrc);

        if (sameUri) {
            Future<?> active = lyricsFuture;
            if (isCacheableLyrics(lyrics) && uri.equals(lyrics.trackUri())) return;
            if (active != null && !active.isDone() && !improvedIsrc) return;
        }

        lyricsRequestedUri = uri;
        lyricsRequestedIsrc = incomingIsrc;
        long requestId = lyricsRequestSequence.incrementAndGet();
        Future<?> previous = lyricsFuture;
        if (previous != null) previous.cancel(true);
        lyricsFuture = null;
        lyricsResumeRetryAfterMs = 0L;

        // A found result in the bounded RAM cache is displayed without any network request.
        Lyrics cached = lyricsRamCache.get(uri);
        if (cached != null && isCacheableLyrics(cached)) {
            recentLookupCache.remove(uri);
            lyrics = cached;
            LOG.debug("Using cached synced lyrics for {} ({} timed lines)",
                    track.title(), cached.syncedLines().size());
            return;
        }
        if (!improvedIsrc) {
            Lyrics recent = recentLookupCache.get(uri, System.currentTimeMillis());
            if (recent != null) {
                lyrics = recent;
                LOG.debug("Using recent cached lyrics lookup for {} ({})", track.title(), recent.status());
                return;
            }
        } else {
            recentLookupCache.remove(uri);
        }
        submitLyricsLookup(track, requestId);
    }

    private void retryLyricsOnResume(Track track) {
        if (track == null || track.uri() == null || track.uri().isBlank()) return;
        long now = System.currentTimeMillis();
        if (now < lyricsResumeRetryAfterMs) return;
        Future<?> active = lyricsFuture;
        if (active != null && !active.isDone()) return;
        lyricsResumeRetryAfterMs = now + 15_000L;
        long requestId = lyricsRequestSequence.incrementAndGet();
        lyricsRequestedUri = track.uri();
        lyricsRequestedIsrc = track.isrc() == null ? "" : track.isrc().trim();
        recentLookupCache.remove(track.uri());
        submitLyricsLookup(track, requestId);
    }



    private void submitLyricsLookup(Track track, long requestId) {
        String uri = track.uri();
        if (requestId != lyricsRequestSequence.get()) return;
        lyrics = new Lyrics(uri, LyricsStatus.LOADING, false, List.of(), List.of(),
                "Ищем текст в нескольких источниках...");
        try {
            lyricsFuture = lyricsExecutor.submit(() -> {
                if (requestId != lyricsRequestSequence.get()) return;
                Lyrics result = fetchLyrics(track);
                if (requestId != lyricsRequestSequence.get() || !isLyricsTrackCurrent(uri)) return;

                if (isCacheableLyrics(result)) {
                    lyricsRamCache.put(uri, result);
                    recentLookupCache.remove(uri);
                } else {
                    recentLookupCache.put(result, System.currentTimeMillis());
                }
                lyrics = result;
                lyricsFuture = null;
            });
        } catch (RuntimeException rejected) {
            if (requestId == lyricsRequestSequence.get()) {
                lyrics = new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                        "Не удалось запустить поиск текста");
            }
            LOG.debug("Lyrics lookup could not be queued", rejected);
        }
    }

    private Lyrics fetchLyrics(Track track) {
        String uri = track.uri();
        String title = track.title() == null ? "" : track.title().trim();
        String artists = track.artists() == null ? "" : track.artists().trim();
        String artist = artists.contains(",") ? artists.substring(0, artists.indexOf(',')).trim() : artists;
        String album = track.albumName() == null ? "" : track.albumName().trim();
        String isrc = track.isrc() == null ? "" : track.isrc().trim();
        long durationSeconds = Math.max(0L, Math.round(track.durationMs() / 1000.0));
        if (title.isEmpty() || artist.isEmpty() || durationSeconds <= 0 || durationSeconds > 3600) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Недостаточно данных для поиска текста");
        }

        CompletionService<Lyrics> completion = new ExecutorCompletionService<>(lyricsProviderExecutor);
        List<Future<Lyrics>> requests = new ArrayList<>(5);
        Future<Lyrics> liriQoFast = completion.submit(() -> fetchProviderSafely(uri, "LiriQo fast", () ->
                fetchLyricsFromLiriQo(uri, title, artist, album, durationSeconds, isrc, false)));
        requests.add(liriQoFast);
        requests.add(completion.submit(() -> fetchProviderSafely(uri, "Lyrica", () ->
                fetchLyricsFromLyrica(uri, title, artist, album, durationSeconds))));
        requests.add(completion.submit(() -> fetchProviderSafely(uri, "Better Lyrics TTML", () ->
                fetchLyricsFromBetterLyricsTtml(uri, title, artist, album, durationSeconds))));
        requests.add(completion.submit(() -> fetchProviderSafely(uri, "Better Lyrics / Kugou", () ->
                fetchLyricsFromBetterLyrics(uri, title, artist, album, durationSeconds))));

        Lyrics lastError = null;
        Lyrics instrumentalCandidate = null;
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LYRICS_MAX_SEARCH_MS);
        int completed = 0;
        int total = requests.size();
        boolean fullLiriQoStarted = false;

        try {
            while (completed < total) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0L) break;
                Future<Lyrics> finished = completion.poll(remaining, TimeUnit.NANOSECONDS);
                if (finished == null) break;
                completed++;

                try {
                    Lyrics candidate = finished.get();

                    // fast=1 is latency-oriented and can return fewer candidates.
                    // On a miss, run one completeness-oriented full search in the
                    // remaining portion of this same deadline (never add a second wait).
                    boolean fastSearchMissed = candidate != null
                            && (candidate.status() == LyricsStatus.NOT_FOUND
                            || (candidate.status() == LyricsStatus.ERROR
                            && !isProviderAuthorizationError(candidate.message())
                            && !candidate.message().toLowerCase(java.util.Locale.ROOT).contains("ограничил")
                            && !candidate.message().contains("429")));
                    if (finished == liriQoFast && !fullLiriQoStarted && fastSearchMissed) {
                        fullLiriQoStarted = true;
                        Future<Lyrics> full = completion.submit(() -> fetchProviderSafely(
                                uri, "LiriQo full", () -> fetchLyricsFromLiriQo(
                                        uri, title, artist, album, durationSeconds, isrc, true)));
                        requests.add(full);
                        total++;
                        // The full pass has its own 6.5s HTTP timeout. Extend the overall
                        // deadline so it is not cancelled merely because the fast pass
                        // already consumed most of the original 8s search budget.
                        long fullPassDeadline = System.nanoTime()
                                + TimeUnit.MILLISECONDS.toNanos(LYRICS_PROVIDER_TIMEOUT_MS + 250L);
                        deadlineNanos = Math.max(deadlineNanos, fullPassDeadline);
                        LOG.debug("LiriQo fast pass missed {}; started full search with its own time budget", title);
                    }

                    if (candidate != null && candidate.status() == LyricsStatus.FOUND
                            && !candidate.syncedLines().isEmpty()) {
                        LOG.debug("Synced lyrics found by {} for {} ({} lines)",
                                candidate.message().isBlank() ? "provider" : candidate.message(),
                                title, candidate.syncedLines().size());
                        return candidate;
                    }
                    if (candidate != null && candidate.status() == LyricsStatus.INSTRUMENTAL) {
                        instrumentalCandidate = candidate;
                    }
                    if (candidate != null && candidate.status() == LyricsStatus.ERROR) {
                        if (isProviderAuthorizationError(candidate.message())) {
                            LOG.debug("{} declined the request; other sources continue", candidate.message());
                        } else {
                            lastError = candidate;
                        }
                    }
                } catch (ExecutionException failedProvider) {
                    LOG.debug("Lyrics provider failed for {}", title, failedProvider.getCause());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Поиск текста прерван");
        } finally {
            for (Future<Lyrics> request : requests) request.cancel(true);
        }

        if (instrumentalCandidate != null) return instrumentalCandidate;
        if (completed < total) {
            LOG.debug("Lyrics search for {} ended with {}/{} providers completed; last provider error: {}",
                    title, completed, total, lastError == null ? "none" : lastError.message());
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Часть источников не успела ответить; текст не удалось подтвердить");
        }
        if (lastError != null) {
            LOG.debug("No synced lyrics found for {}; at least one provider failed: {}",
                    title, lastError.message());
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Часть источников временно недоступна; остальные не нашли синхронизированный текст");
        }
        return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                "Синхронизированный текст не найден");
    }

    private static boolean isProviderAuthorizationError(String message) {
        if (message == null) return false;
        String normalized = message.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("401") || normalized.contains("403")
                || normalized.contains("unauthorized") || normalized.contains("forbidden")
                || normalized.contains("отклонил запрос")
                || normalized.contains("api key") || normalized.contains("api-key");
    }

    @FunctionalInterface
    private interface LyricsLookup { Lyrics run() throws Exception; }

    private Lyrics fetchProviderSafely(String uri, String provider, LyricsLookup lookup) {
        long startedNanos = System.nanoTime();
        try {
            Lyrics result = lookup.run();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            LOG.debug("{} lyrics lookup finished in {} ms: {} ({} synced lines)",
                    provider, elapsedMs, result.status(), result.syncedLines().size());
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    provider + ": запрос отменён");
        } catch (Exception failure) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            LOG.debug("{} lyrics lookup failed after {} ms", provider, elapsedMs, failure);
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    provider + " временно недоступен: " + errText(failure));
        }
    }

    private Lyrics fetchLyricsFromLyrica(String uri, String title, String artist,
                                         String album, long durationSeconds) throws Exception {
        long now = System.currentTimeMillis();
        if (lyricaCooldownUntilMs > now) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Lyrica временно ограничил запросы");
        }
        String query = "artist=" + encodeQuery(artist)
                + "&song=" + encodeQuery(title)
                + "&timestamps=true&fast=true";
        if (!album.isBlank()) query += "&album=" + encodeQuery(album);
        if (durationSeconds > 0) query += "&duration=" + durationSeconds;
        URI endpoint = URI.create("https://wilooper-lyrica.hf.space/lyrics/?" + query);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(LYRICS_PROVIDER_TIMEOUT_MS))
                .header("Accept", "application/json")
                .header("User-Agent", "SpotifyPanelMod/1.0 (Lyrica lyrics integration)")
                .GET().build();
        HttpResponse<String> response = Net.http().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429 || response.statusCode() == 503) {
            long delay = Net.retryAfterDelayMillis(response.headers().firstValue("Retry-After").orElse(""),
                    15_000L, 300_000L);
            lyricaCooldownUntilMs = Math.max(lyricaCooldownUntilMs, System.currentTimeMillis() + delay);
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Lyrica временно ограничил запросы");
        }
        if (response.statusCode() == 404) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(), "Lyrica не нашёл текст");
        }
        if (response.statusCode() != 200) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Lyrica: HTTP " + response.statusCode());
        }
        JsonElement parsed = JsonParser.parseString(response.body());
        if (!parsed.isJsonObject()) return new Lyrics(uri, LyricsStatus.NOT_FOUND, false,
                List.of(), List.of(), "Lyrica вернул пустой ответ");
        JsonObject root = parsed.getAsJsonObject();
        JsonObject data = root.has("data") && root.get("data").isJsonObject()
                ? root.getAsJsonObject("data") : root;
        String status = str(root, "status");
        if (!status.isBlank() && !"success".equalsIgnoreCase(status)) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(), "Lyrica не нашёл текст");
        }
        if (!matchesTrackMetadata(title, artist, durationSeconds * 1000L, data)) {
            LOG.debug("Rejected Lyrica result because its title/artist metadata does not match: {} / {}",
                    metadataText(data, "title", "song"), metadataText(data, "artist", "artists"));
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Lyrica вернул текст другого трека; совпадение отклонено");
        }
        List<LyricLine> timed = parseLyricaTimedLines(data);
        if (timed.isEmpty()) {
            if (bool(data, "instrumental")) return new Lyrics(uri, LyricsStatus.INSTRUMENTAL,
                    true, List.of(), List.of(), "Инструментальная композиция");
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Lyrica не нашёл синхронизированный текст");
        }
        return new Lyrics(uri, LyricsStatus.FOUND, false, List.of(), timed, "Lyrica");
    }

    private Lyrics fetchLyricsFromBetterLyricsTtml(String uri, String title, String artist,
                                                    String album, long durationSeconds) throws Exception {
        long now = System.currentTimeMillis();
        if (betterLyricsCooldownUntilMs > now) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics временно ограничил запросы");
        }

        String query = "s=" + encodeQuery(title)
                + "&a=" + encodeQuery(artist)
                + "&al=" + encodeQuery(album)
                + "&d=" + durationSeconds;
        URI endpoint = URI.create("https://api.betterlyrics.org/getLyrics?" + query);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(LYRICS_PROVIDER_TIMEOUT_MS))
                .header("Accept", "application/json")
                .header("User-Agent", "SpotifyPanelMod/1.0 (Better Lyrics TTML integration)")
                .GET().build();

        HttpResponse<String> response = Net.http().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429 || response.statusCode() == 503) {
            long delay = Net.retryAfterDelayMillis(response.headers().firstValue("Retry-After").orElse(""),
                    15_000L, 300_000L);
            betterLyricsCooldownUntilMs = Math.max(betterLyricsCooldownUntilMs,
                    System.currentTimeMillis() + delay);
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics временно ограничил запросы");
        }
        if (response.statusCode() == 404) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Better Lyrics TTML не нашёл текст");
        }
        if (response.statusCode() == 401) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics TTML требует ключ для нового текста");
        }
        if (response.statusCode() != 200) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics TTML: HTTP " + response.statusCode());
        }

        JsonElement parsed = JsonParser.parseString(response.body());
        if (!parsed.isJsonObject()) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Better Lyrics TTML вернул пустой ответ");
        }
        JsonObject root = parsed.getAsJsonObject();
        String ttml = str(root, "ttml");
        if (ttml.isBlank()) ttml = str(root, "lyrics");
        List<LyricLine> timed = parseTtmlTimedLines(ttml);
        if (timed.isEmpty()) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Better Lyrics TTML не вернул синхронизированные строки");
        }
        return new Lyrics(uri, LyricsStatus.FOUND, false, List.of(), timed, "Better Lyrics / TTML");
    }

    private Lyrics fetchLyricsFromBetterLyrics(String uri, String title, String artist,
                                               String album, long durationSeconds) throws Exception {
        long now = System.currentTimeMillis();
        if (betterLyricsCooldownUntilMs > now) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics временно ограничил запросы");
        }
        String query = "s=" + encodeQuery(title)
                + "&a=" + encodeQuery(artist)
                + "&al=" + encodeQuery(album)
                + "&d=" + durationSeconds;
        URI endpoint = URI.create("https://api.betterlyrics.org/kugou/getLyrics?" + query);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(LYRICS_PROVIDER_TIMEOUT_MS))
                .header("Accept", "application/json")
                .header("User-Agent", "SpotifyPanelMod/1.0 (Better Lyrics integration)")
                .GET().build();
        HttpResponse<String> response = Net.http().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429 || response.statusCode() == 503) {
            long delay = Net.retryAfterDelayMillis(response.headers().firstValue("Retry-After").orElse(""),
                    15_000L, 300_000L);
            betterLyricsCooldownUntilMs = Math.max(betterLyricsCooldownUntilMs,
                    System.currentTimeMillis() + delay);
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics временно ограничил запросы");
        }
        if (response.statusCode() == 404) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Better Lyrics не нашёл текст");
        }
        if (response.statusCode() == 401) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics: HTTP 401 (источник временно отклонил запрос)");
        }
        if (response.statusCode() != 200) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "Better Lyrics: HTTP " + response.statusCode());
        }
        JsonElement parsed = JsonParser.parseString(response.body());
        if (!parsed.isJsonObject()) return new Lyrics(uri, LyricsStatus.NOT_FOUND, false,
                List.of(), List.of(), "Better Lyrics вернул пустой ответ");
        JsonObject root = parsed.getAsJsonObject();
        String lrc = str(root, "lyrics");
        if (lrc.isBlank()) lrc = str(root, "lrc");
        String returnedTitle = extractLrcTag(lrc, "ti");
        String returnedArtist = extractLrcTag(lrc, "ar");
        if ((!returnedTitle.isBlank() && !sameTrackTitle(title, returnedTitle))
                || (!returnedArtist.isBlank() && !sameTrackArtist(artist, returnedArtist))) {
            LOG.debug("Rejected Better Lyrics/Kugou result because its available LRC title/artist tags do not match");
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Better Lyrics вернул текст другого трека; совпадение отклонено");
        }
        LrcResult result = parseLrc(lrc);
        if (result.syncedLines().isEmpty()) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Better Lyrics не нашёл синхронизированный текст");
        }
        return new Lyrics(uri, LyricsStatus.FOUND, false,
                List.of(), result.syncedLines(), "Better Lyrics / Kugou");
    }

    private record LrcResult(List<LyricLine> syncedLines) {}

    private static LrcResult parseLrc(String lrc) {
        if (lrc == null || lrc.isBlank()) return new LrcResult(List.of());
        List<LyricLine> timed = new ArrayList<>();
        for (String raw : LRC_LINE_BREAK_PATTERN.split(lrc.replace("\r", ""))) {
            Matcher matcher = LRC_TIMESTAMP_PATTERN.matcher(raw);
            List<Long> times = new ArrayList<>();
            int lastEnd = -1;
            while (matcher.find()) {
                try {
                    long minutes = Long.parseLong(matcher.group(1));
                    long seconds = Long.parseLong(matcher.group(2));
                    String fraction = matcher.group(3);
                    long fractionMs = 0;
                    if (fraction != null) {
                        fractionMs = Long.parseLong(fraction);
                        if (fraction.length() == 1) fractionMs *= 100;
                        else if (fraction.length() == 2) fractionMs *= 10;
                    }
                    times.add(minutes * 60_000L + seconds * 1_000L + fractionMs);
                    lastEnd = matcher.end();
                } catch (NumberFormatException ignored) {}
            }
            String text = (lastEnd >= 0 ? raw.substring(lastEnd) : raw).strip();
            if (text.isEmpty() || text.startsWith("[ar:") || text.startsWith("[ti:")
                    || text.startsWith("[al:") || text.startsWith("[by:")
                    || text.startsWith("[offset:") || text.startsWith("[length:")) continue;
            // Untimed lines are intentionally ignored.
            for (long time : times) timed.add(new LyricLine(time, text));
        }
        timed.sort(java.util.Comparator.comparingLong(LyricLine::timeMs));
        return new LrcResult(timed);
    }

    private static List<LyricLine> parseTtmlTimedLines(String ttml) {
        if (ttml == null || ttml.isBlank()) return List.of();

        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            var builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            var document = builder.parse(new InputSource(new StringReader(ttml)));
            NodeList paragraphs = document.getElementsByTagNameNS("*", "p");
            if (paragraphs.getLength() == 0) paragraphs = document.getElementsByTagName("p");

            List<LyricLine> timed = new ArrayList<>();
            for (int i = 0; i < paragraphs.getLength(); i++) {
                if (!(paragraphs.item(i) instanceof Element paragraph)) continue;
                String lineText = WHITESPACE_PATTERN.matcher(paragraph.getTextContent()).replaceAll(" ").trim();
                if (lineText.isEmpty()) continue;

                long startMs = parseTtmlTimestamp(paragraph.getAttribute("begin"));
                if (startMs < 0L) {
                    NodeList spans = paragraph.getElementsByTagNameNS("*", "span");
                    for (int j = 0; j < spans.getLength(); j++) {
                        if (spans.item(j) instanceof Element span) {
                            startMs = parseTtmlTimestamp(span.getAttribute("begin"));
                            if (startMs >= 0L) break;
                        }
                    }
                }
                if (startMs >= 0L) timed.add(new LyricLine(startMs, lineText));
            }

            if (timed.isEmpty() && paragraphs.getLength() == 0) {
                NodeList spans = document.getElementsByTagNameNS("*", "span");
                if (spans.getLength() == 0) spans = document.getElementsByTagName("span");
                for (int i = 0; i < spans.getLength(); i++) {
                    if (!(spans.item(i) instanceof Element span)) continue;
                    String lineText = WHITESPACE_PATTERN.matcher(span.getTextContent()).replaceAll(" ").trim();
                    long startMs = parseTtmlTimestamp(span.getAttribute("begin"));
                    if (!lineText.isEmpty() && startMs >= 0L) {
                        timed.add(new LyricLine(startMs, lineText));
                    }
                }
            }

            timed.sort(java.util.Comparator.comparingLong(LyricLine::timeMs));
            return timed;
        } catch (Exception malformedTtml) {
            LOG.debug("Could not parse Better Lyrics TTML response", malformedTtml);
            return List.of();
        }
    }

    private static long parseTtmlTimestamp(String value) {
        if (value == null || value.isBlank()) return -1L;
        String timestamp = value.trim();

        Matcher clock = TTML_CLOCK_PATTERN.matcher(timestamp);
        try {
            if (clock.matches()) {
                long hours = clock.group(1) == null ? 0L : Long.parseLong(clock.group(1));
                long minutes = Long.parseLong(clock.group(2));
                long seconds = Long.parseLong(clock.group(3));
                String fraction = clock.group(4);
                long fractionMs = 0L;
                if (fraction != null) {
                    fractionMs = Long.parseLong((fraction + "000").substring(0, 3));
                }
                return ((hours * 60L + minutes) * 60L + seconds) * 1_000L + fractionMs;
            }

            Matcher offset = TTML_OFFSET_PATTERN.matcher(timestamp);
            if (offset.matches()) {
                double amount = Double.parseDouble(offset.group(1));
                double multiplier = switch (offset.group(2).toLowerCase(java.util.Locale.ROOT)) {
                    case "ms" -> 1.0d;
                    case "s" -> 1_000.0d;
                    case "m" -> 60_000.0d;
                    case "h" -> 3_600_000.0d;
                    default -> 1.0d;
                };
                double result = amount * multiplier;
                return Double.isFinite(result) && result >= 0.0d ? Math.round(result) : -1L;
            }
        } catch (NumberFormatException ignored) {
            return -1L;
        }
        return -1L;
    }

    private static List<LyricLine> parseLyricaTimedLines(JsonObject data) {
        List<LyricLine> lines = new ArrayList<>();
        JsonElement array = data.get("timed_lyrics");
        if (array == null || !array.isJsonArray()) return lines;
        for (JsonElement element : array.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject line = element.getAsJsonObject();
            String text = str(line, "text").strip();
            if (text.isEmpty()) continue;
            long start = firstLong(line, "start_time", "startTimeMs", "start");
            if (start < 0) continue;
            lines.add(new LyricLine(start, text));
        }
        lines.sort(java.util.Comparator.comparingLong(LyricLine::timeMs));
        return lines;
    }

    private static long firstLong(JsonObject object, String... keys) {
        for (String key : keys) {
            JsonElement value = object.get(key);
            if (value == null || value.isJsonNull()) continue;
            try { return Math.max(0L, Math.round(value.getAsDouble())); }
            catch (RuntimeException ignored) {}
        }
        return -1L;
    }

    /** Fetch and normalize LiriQo's multi-provider response. */
    private Lyrics fetchLyricsFromLiriQo(String uri, String title, String artist,
                                         String album, long durationSeconds, String isrc,
                                         boolean fullSearch) throws Exception {
        if (liriqoCooldownUntilMs > System.currentTimeMillis()) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "LiriQo временно ограничил запросы. Повтори позже");
        }
        String query = "title=" + encodeQuery(title)
                + "&artist=" + encodeQuery(artist)
                + "&duration=" + durationSeconds;
        if (!album.isEmpty()) query += "&album=" + encodeQuery(album);
        if (isrc != null && !isrc.isBlank()) query += "&isrc=" + encodeQuery(isrc);
        query += fullSearch ? "&full=1" : "&fast=1";
        URI endpoint = URI.create("https://api.liriqo-alfarrizi.my.id/v1/lyrics?" + query);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(fullSearch
                        ? LYRICS_PROVIDER_TIMEOUT_MS : LYRICS_FAST_PASS_TIMEOUT_MS))
                .header("Accept", "application/json")
                .header("User-Agent", "SpotifyPanelMod/1.0 (LiriQo lyrics integration)")
                .GET().build();

        HttpResponse<String> response = Net.http().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429 || response.statusCode() == 503) {
            long retryDelayMs = Net.retryAfterDelayMillis(
                    response.headers().firstValue("Retry-After").orElse(""), 5_000L, 300_000L);
            liriqoCooldownUntilMs = Math.max(liriqoCooldownUntilMs,
                    System.currentTimeMillis() + Math.max(1_000L, retryDelayMs));
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "LiriQo временно ограничил запросы. Повтори позже");
        }
        if (response.statusCode() == 404) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Текст для этого трека не найден в LiriQo");
        }
        if (response.statusCode() == 403) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "LiriQo отклонил запрос");
        }
        if (response.statusCode() != 200) {
            return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                    "LiriQo: HTTP " + response.statusCode());
        }

        JsonElement rootElement = JsonParser.parseString(response.body());
        if (!rootElement.isJsonObject()) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "LiriQo вернул пустой ответ");
        }
        JsonObject root = rootElement.getAsJsonObject();
        if (root.has("error") && !root.get("error").isJsonNull()) {
            JsonElement error = root.get("error");
            String message = error.isJsonObject()
                    ? str(error.getAsJsonObject(), "message")
                    : (error.isJsonPrimitive() ? error.getAsString() : "");
            if (!message.isBlank()) {
                return new Lyrics(uri, LyricsStatus.ERROR, false, List.of(), List.of(),
                        "LiriQo: " + message);
            }
        }

        JsonObject responseMetadata = root.has("metadata") && root.get("metadata").isJsonObject()
                ? root.getAsJsonObject("metadata") : null;
        JsonObject primary = root.has("primary") && root.get("primary").isJsonObject()
                ? root.getAsJsonObject("primary") : null;
        List<JsonObject> candidates = new ArrayList<>();
        if (primary != null) candidates.add(primary);
        // LiriQo returns provider candidates in ranked order. The selected primary can
        // be plain-only while another provider in tracks[] has usable timestamps.
        if (root.has("tracks") && root.get("tracks").isJsonArray()) {
            for (JsonElement candidate : root.getAsJsonArray("tracks")) {
                if (candidate != null && candidate.isJsonObject()) {
                    JsonObject object = candidate.getAsJsonObject();
                    if (object != primary) candidates.add(object);
                }
            }
        }
        if (candidates.isEmpty()) {
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "Текст для этого трека не найден в LiriQo");
        }

        // LiriQo may return several candidates. Select only one with real timed[] rows;
        // a plain-only primary candidate must never block a synced candidate or win.
        JsonObject selected = null;
        List<LyricLine> selectedTimed = List.of();
        JsonObject instrumentalCandidate = null;
        for (JsonObject candidate : candidates) {
            JsonObject candidateMetadata = candidate.has("metadata") && candidate.get("metadata").isJsonObject()
                    ? candidate.getAsJsonObject("metadata") : candidate;
            String candidateTitle = firstNonBlank(
                    metadataText(candidateMetadata, "title", "song", "track"),
                    metadataText(responseMetadata, "title", "song", "track"));
            String candidateArtist = firstNonBlank(
                    metadataText(candidateMetadata, "artist", "artists", "artist_name"),
                    metadataText(responseMetadata, "artist", "artists", "artist_name"));
            long candidateDurationMs = metadataDurationMs(candidateMetadata);
            if (candidateDurationMs <= 0L) candidateDurationMs = metadataDurationMs(responseMetadata);
            String candidateIsrc = str(candidateMetadata, "isrc");
            if (candidateIsrc.isBlank() && candidate == primary && responseMetadata != null) {
                candidateIsrc = str(responseMetadata, "isrc");
            }
            boolean exactIsrc = !isrc.isBlank() && !candidateIsrc.isBlank()
                    && isrc.equalsIgnoreCase(candidateIsrc);
            if (!candidateIsrc.isBlank() && !isrc.isBlank() && !exactIsrc) {
                LOG.debug("Rejected LiriQo candidate with a different ISRC for {} / {}", title, artist);
                continue;
            }

            if (!exactIsrc && !matchesTrackMetadata(title, artist, durationSeconds * 1000L,
                    candidateTitle, candidateArtist, candidateDurationMs)) {
                LOG.debug("Rejected LiriQo candidate with mismatched metadata for {} / {}",
                        title, artist);
                continue;
            }

            List<LyricLine> timed = parseLiriQoTimedLines(candidate);
            if (!timed.isEmpty()) {
                selected = candidate;
                selectedTimed = timed;
                break;
            }
            if (instrumentalCandidate == null
                    && (bool(candidate, "instrumental") || bool(candidate, "isInstrumental"))) {
                instrumentalCandidate = candidate;
            }
        }
        if (selected == null) {
            if (instrumentalCandidate != null) {
                return new Lyrics(uri, LyricsStatus.INSTRUMENTAL, true, List.of(), List.of(),
                        "Инструментальная композиция");
            }
            return new Lyrics(uri, LyricsStatus.NOT_FOUND, false, List.of(), List.of(),
                    "LiriQo не нашёл синхронизированный текст");
        }

        return new Lyrics(uri, LyricsStatus.FOUND, false, List.of(), selectedTimed, "LiriQo");
    }

    private static List<LyricLine> parseLiriQoTimedLines(JsonObject candidate) {
        List<LyricLine> lines = new ArrayList<>();
        if (candidate == null || !candidate.has("timed") || !candidate.get("timed").isJsonArray()) {
            return lines;
        }
        for (JsonElement lineElement : candidate.getAsJsonArray("timed")) {
            if (lineElement == null || !lineElement.isJsonObject()) continue;
            JsonObject line = lineElement.getAsJsonObject();
            if (bool(line, "isInstrumental")) continue;
            String text = str(line, "text").strip();
            if (text.isEmpty() || !line.has("start") || line.get("start").isJsonNull()) continue;
            try {
                // LiriQo normalized timed[].start values are absolute milliseconds.
                long startMs = Math.max(0L, Math.round(line.get("start").getAsDouble()));
                lines.add(new LyricLine(startMs, text));
            } catch (RuntimeException malformedTime) {
                // Ignore malformed individual lines without discarding valid neighbors.
            }
        }
        lines.sort(java.util.Comparator.comparingLong(LyricLine::timeMs));
        return lines;
    }


    private static boolean matchesTrackMetadata(String expectedTitle, String expectedArtist,
                                                 long expectedDurationMs, JsonObject metadata) {
        if (metadata == null) return false;
        return matchesTrackMetadata(expectedTitle, expectedArtist, expectedDurationMs,
                metadataText(metadata, "title", "song", "track"),
                metadataText(metadata, "artist", "artists", "artist_name"),
                metadataDurationMs(metadata));
    }

    private static boolean matchesTrackMetadata(String expectedTitle, String expectedArtist,
                                                 long expectedDurationMs, String returnedTitle,
                                                 String returnedArtist, long returnedDurationMs) {
        if (expectedTitle == null || expectedTitle.isBlank()
                || expectedArtist == null || expectedArtist.isBlank()
                || returnedTitle == null || returnedTitle.isBlank()
                || returnedArtist == null || returnedArtist.isBlank()) {
            return false;
        }
        if (!sameTrackTitle(expectedTitle, returnedTitle)
                || !sameTrackArtist(expectedArtist, returnedArtist)) {
            return false;
        }
        if (expectedDurationMs > 0L && returnedDurationMs > 0L) {
            long toleranceMs = Math.max(5_000L, Math.round(expectedDurationMs * 0.04d));
            if (Math.abs(expectedDurationMs - returnedDurationMs) > toleranceMs) return false;
        }
        return true;
    }

    private static String metadataText(JsonObject object, String... keys) {
        if (object == null) return "";
        for (String key : keys) {
            JsonElement value = object.get(key);
            if (value == null || value.isJsonNull()) continue;
            if (value.isJsonPrimitive()) {
                String text = value.getAsString().trim();
                if (!text.isEmpty()) return text;
            } else if (value.isJsonArray()) {
                List<String> names = new ArrayList<>();
                for (JsonElement element : value.getAsJsonArray()) {
                    if (element == null || element.isJsonNull()) continue;
                    String name = "";
                    if (element.isJsonPrimitive()) name = element.getAsString().trim();
                    else if (element.isJsonObject()) {
                        name = metadataText(element.getAsJsonObject(), "name", "artist", "title");
                    }
                    if (!name.isBlank()) names.add(name);
                }
                if (!names.isEmpty()) return String.join(", ", names);
            } else if (value.isJsonObject()) {
                String nested = metadataText(value.getAsJsonObject(), "name", "artist", "title");
                if (!nested.isBlank()) return nested;
            }
        }
        return "";
    }

    private static long metadataDurationMs(JsonObject object) {
        if (object == null) return 0L;
        for (String key : new String[]{"duration_ms", "durationMs", "duration"}) {
            JsonElement value = object.get(key);
            if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) continue;
            try {
                String raw = value.getAsString().trim();
                if (raw.isEmpty()) continue;
                if (raw.contains(":")) {
                    String[] parts = raw.split(":");
                    long seconds = 0L;
                    for (String part : parts) seconds = seconds * 60L + Long.parseLong(part);
                    return seconds * 1000L;
                }
                double number = Double.parseDouble(raw);
                if (!Double.isFinite(number) || number <= 0d) continue;
                boolean explicitlyMs = key.endsWith("_ms") || key.endsWith("Ms");
                return Math.round(explicitlyMs || number > 10_000d ? number : number * 1000d);
            } catch (RuntimeException ignored) {
                // Try another documented duration field.
            }
        }
        return 0L;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }

    private static String extractLrcTag(String lrc, String tag) {
        if (lrc == null || lrc.isBlank()) return "";
        Matcher matcher = LRC_METADATA_TAG_PATTERN.matcher(lrc);
        while (matcher.find()) {
            if (tag.equalsIgnoreCase(matcher.group(1))) return matcher.group(2).trim();
        }
        return "";
    }

    private static boolean sameTrackTitle(String expected, String actual) {
        Set<String> expectedForms = comparisonForms(expected);
        Set<String> actualForms = comparisonForms(actual);
        for (String left : expectedForms) {
            for (String right : actualForms) {
                if (left.equals(right)) return true;
                // Do not accept extra title tokens such as "remix", "live" or "slowed".
                if (left.indexOf(' ') >= 0 && right.indexOf(' ') >= 0
                        && tokenDiceSimilarity(left, right) >= 0.82d) return true;
            }
        }
        return false;
    }

    private static boolean sameTrackArtist(String expected, String actual) {
        String[] expectedParts = ARTIST_SEPARATOR_PATTERN.split(expected);
        String[] actualParts = ARTIST_SEPARATOR_PATTERN.split(actual);
        for (String expectedPart : expectedParts) {
            Set<String> expectedForms = comparisonForms(expectedPart);
            for (String actualPart : actualParts) {
                Set<String> actualForms = comparisonForms(actualPart);
                for (String left : expectedForms) {
                    for (String right : actualForms) {
                        if (left.equals(right)) return true;
                        if (editSimilarity(left, right) >= 0.88d) return true;
                    }
                }
            }
        }
        return false;
    }

    private static Set<String> comparisonForms(String value) {
        Set<String> forms = new HashSet<>();
        if (value == null || value.isBlank()) return forms;
        String normalized = DIACRITIC_PATTERN.matcher(Normalizer.normalize(
                value.toLowerCase(java.util.Locale.ROOT), Normalizer.Form.NFKD)).replaceAll("");
        normalized = FEATURE_SUFFIX_PATTERN.matcher(normalized).replaceFirst(" ");
        normalized = WHITESPACE_PATTERN.matcher(
                NON_ALPHANUMERIC_PATTERN.matcher(normalized).replaceAll(" ").trim()).replaceAll(" ");
        if (!normalized.isEmpty()) {
            forms.add(normalized);
            String transliterated = transliterateCyrillic(normalized);
            if (!transliterated.equals(normalized)) forms.add(transliterated);
        }
        return forms;
    }

    private static String transliterateCyrillic(String value) {
        StringBuilder result = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            result.append(switch (c) {
                case 'а' -> "a"; case 'б' -> "b"; case 'в' -> "v"; case 'г' -> "g";
                case 'д' -> "d"; case 'е', 'э' -> "e"; case 'ё' -> "yo"; case 'ж' -> "zh";
                case 'з' -> "z"; case 'и', 'й' -> "i"; case 'к' -> "k"; case 'л' -> "l";
                case 'м' -> "m"; case 'н' -> "n"; case 'о' -> "o"; case 'п' -> "p";
                case 'р' -> "r"; case 'с' -> "s"; case 'т' -> "t"; case 'у' -> "u";
                case 'ф' -> "f"; case 'х' -> "kh"; case 'ц' -> "ts"; case 'ч' -> "ch";
                case 'ш' -> "sh"; case 'щ' -> "shch"; case 'ъ', 'ь' -> "";
                case 'ы' -> "y"; case 'ю' -> "yu"; case 'я' -> "ya";
                case 'і' -> "i"; case 'ї' -> "yi"; case 'є' -> "ye"; case 'ґ' -> "g";
                default -> String.valueOf(c);
            });
        }
        return result.toString();
    }

    private static double tokenDiceSimilarity(String first, String second) {
        Set<String> a = new HashSet<>(List.of(WHITESPACE_PATTERN.split(first)));
        Set<String> b = new HashSet<>(List.of(WHITESPACE_PATTERN.split(second)));
        if (a.isEmpty() || b.isEmpty()) return 0d;
        int common = 0;
        for (String token : a) if (b.contains(token)) common++;
        return (2d * common) / (a.size() + b.size());
    }

    private static double editSimilarity(String first, String second) {
        if (first.equals(second)) return 1d;
        int max = Math.max(first.length(), second.length());
        if (max == 0) return 1d;
        int[] previous = new int[second.length() + 1];
        int[] current = new int[second.length() + 1];
        for (int j = 0; j <= second.length(); j++) previous[j] = j;
        for (int i = 1; i <= first.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= second.length(); j++) {
                int cost = first.charAt(i - 1) == second.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return 1d - ((double) previous[second.length()] / max);
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value == null ? "" : value, java.nio.charset.StandardCharsets.UTF_8);
    }


 public void setCurrentTrackChecker(Predicate<String> checker){currentTrackChecker=checker==null?ignored->false:checker;}
 public Lyrics lyrics(){return lyrics;}
 public String requestedUri(){return lyricsRequestedUri;}
 public boolean isRequestedUri(String uri){return uri!=null&&uri.equals(lyricsRequestedUri);}
 public void requestForTrack(Track track){requestLyricsForTrack(track);}
 public void retryOnResume(Track track){retryLyricsOnResume(track);}
 public void clearRamCache(){lyricsRamCache.clear();recentLookupCache.clear();}
 public int cachedTrackCount(){return lyricsRamCache.size();}
 public double cachedMegabytes(){return lyricsRamCache.currentWeight()/(1024.0*1024.0);}
 public int maxCachedTracks(){return MAX_CACHED_LYRICS_TRACKS;}
}
