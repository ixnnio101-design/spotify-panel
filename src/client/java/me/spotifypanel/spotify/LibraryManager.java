package me.spotifypanel.spotify;

import me.spotifypanel.SpotifyPanelMod;
import me.spotifypanel.WorldPanel;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import static me.spotifypanel.spotify.SpotifyClient.*;
import static me.spotifypanel.spotify.SpotifyData.*;
public final class LibraryManager {
 private static final Logger LOG=LoggerFactory.getLogger("spotifypanel");
 private final SpotifyAuth auth;
 private final SpotifyApi spotifyApi;
 private final ScheduledExecutorService exec;
 private volatile Consumer<List<Item>> likedQueueUpdater=ignored->{};
    // плейлисты и треки
    // playlists() оставлен для старого HUD-кода; WorldPanel использует общую library().
    private volatile List<Playlist> playlists = List.of();
    private volatile List<LibraryEntry> library = List.of();
    private volatile String playlistsError = "";
    private volatile long nextPlaylistTry = 0;
    private volatile int playlistFails = 0;

    private final java.util.concurrent.atomic.AtomicBoolean playlistsLoading = new java.util.concurrent.atomic.AtomicBoolean();
    private final AtomicBoolean coreLibraryLoading = new AtomicBoolean();
    private static final int MAX_CACHED_ITEM_RECORDS = 500;
    private final Map<String, List<Item>> items = new ConcurrentHashMap<>();
    private final Object itemCacheLock = new Object();
    // Access-ordered key index for the combined item-list cache; the cap is by records,
    // not by playlist count, because list sizes can vary from a few entries to 1,000.
    private final LinkedHashMap<String, Boolean> itemCacheLru = new LinkedHashMap<>(16, 0.75f, true);
    private int cachedItemRecords;
    private final Map<String, String> itemErrors = new ConcurrentHashMap<>();
    private final Map<String, Long> itemsTime = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<List<Item>>> itemLoads = new ConcurrentHashMap<>();
    private final Map<String, String> playlistSnapshotIds = new ConcurrentHashMap<>();
    private final Map<String, String> loadedPlaylistSnapshotIds = new ConcurrentHashMap<>();
    private volatile long lastCoreLibraryRefreshAtMs;
    private volatile LibraryEntry visibleSelection;
    private static final long CORE_LIBRARY_REFRESH_INTERVAL_MS = 120_000L;
    private static final long PLAYLIST_ITEMS_REFRESH_INTERVAL_MS = 120_000L;
    private static final long FULL_LIBRARY_REFRESH_INTERVAL_MS = 30 * 60_000L;

 public LibraryManager(SpotifyAuth auth,SpotifyApi spotifyApi,ScheduledExecutorService exec){this.auth=auth;this.spotifyApi=spotifyApi;this.exec=exec;}
 public void setLikedQueueUpdater(Consumer<List<Item>> updater){likedQueueUpdater=updater==null?ignored->{}:updater;}
 public void start(){exec.scheduleWithFixedDelay(this::refreshVisibleCoreLibrary,120,120,TimeUnit.SECONDS);}
 public void refreshIfDue(long now){if(now>=nextPlaylistTry&&(library.isEmpty()||(SpotifyPanelMod.config!=null&&SpotifyPanelMod.config.visible)))tryLoadPlaylists();}
 private void refreshLikedQueue(List<Item> refreshedItems){likedQueueUpdater.accept(refreshedItems);}
    /** Called once when the in-world panel becomes visible again. */
    public void onPanelOpened() {
        if (!auth.isLoggedIn()) return;
        exec.execute(() -> {
            long now = System.currentTimeMillis();
            if (library.isEmpty()) {
                if (!playlistsLoading.get()) {
                    nextPlaylistTry = 0;
                    tryLoadPlaylists();
                }
            } else if (now >= nextPlaylistTry && !playlistsLoading.get()) {
                tryLoadPlaylists();
            } else {
                refreshVisibleCoreLibrary(true);
            }
        });
    }

    /** Revalidate metadata when the user switches to another library section. */
    public void onLibrarySectionOpened(LibraryEntry entry) {
        visibleSelection = entry;
        if (!auth.isLoggedIn()) return;
        exec.execute(() -> refreshVisibleCoreLibrary(true));
    }

    /** Current selection is used to refresh its contents after a playlist snapshot changes. */
    public void setVisibleSelection(LibraryEntry entry) {
        visibleSelection = entry;
    }



    public List<Playlist> playlists() { return playlists; }

    public List<LibraryEntry> library() { return library; }

    public String playlistsError() { return playlistsError; }

    public String libraryError() { return playlistsError; }

    public List<Item> items(String key) { return cachedItems(key); }

    public List<Item> items(LibraryEntry entry) { return entry == null ? null : cachedItems(entry.key()); }

    private List<Item> cachedItems(String key) {
        synchronized (itemCacheLock) {
            List<Item> value = items.get(key);
            if (value != null) itemCacheLru.get(key); // refresh access order
            return value;
        }
    }

    private List<Item> cachedItemsOrEmpty(String key) {
        List<Item> value = cachedItems(key);
        return value == null ? List.of() : value;
    }

    private void cacheItems(String key, List<Item> value) {
        cacheItems(key, value, false);
    }

    private void cacheItemsAndTimestamp(String key, List<Item> value) {
        cacheItems(key, value, true);
    }

    private void cacheItems(String key, List<Item> value, boolean refreshTimestamp) {
        if (key == null || value == null) return;
        List<Item> stable = List.copyOf(value);
        synchronized (itemCacheLock) {
            List<Item> previous = items.put(key, stable);
            if (previous != null) cachedItemRecords -= Math.max(1, previous.size());
            cachedItemRecords += Math.max(1, stable.size());
            itemCacheLru.put(key, Boolean.TRUE);
            if (refreshTimestamp) itemsTime.put(key, System.currentTimeMillis());

            while (cachedItemRecords > MAX_CACHED_ITEM_RECORDS && !itemCacheLru.isEmpty()) {
                Iterator<String> iterator = itemCacheLru.keySet().iterator();
                String oldestKey = null;
                while (iterator.hasNext()) {
                    String candidate = iterator.next();
                    // Favorites and saved episodes are core library sections. Keep them
                    // available even when their combined size is above the soft LRU cap.
                    if (!"saved_tracks:liked".equals(candidate)
                            && !"saved_episodes:episodes".equals(candidate)) {
                        oldestKey = candidate;
                        iterator.remove();
                        break;
                    }
                }
                if (oldestKey == null) break;
                List<Item> removed = items.remove(oldestKey);
                if (removed != null) {
                    cachedItemRecords -= Math.max(1, removed.size());
                    itemsTime.remove(oldestKey);
                    itemErrors.remove(oldestKey);
                    loadedPlaylistSnapshotIds.remove(oldestKey);
                }
            }
        }
    }

    private int cachedItemRecordCount() {
        synchronized (itemCacheLock) {
            return cachedItemRecords;
        }
    }

    public String itemError(String key) { return itemErrors.getOrDefault(key, ""); }

    public String itemError(LibraryEntry entry) { return entry == null ? "" : itemErrors.getOrDefault(entry.key(), ""); }

    /**
     * Асинхронно ищет треки в каталоге Spotify. Запрос выполняется в общем пуле API,
     * поэтому поток отрисовки Minecraft не ждёт ответа сети.
     */
    public CompletableFuture<SearchResults> searchTracks(String query) {
        String normalized = query == null ? "" : query.trim();
        if (normalized.isEmpty()) return CompletableFuture.completedFuture(new SearchResults(List.of(), ""));
        if (auth.clientId().isBlank()) {
            return CompletableFuture.completedFuture(new SearchResults(List.of(), "Сначала настрой Spotify: /spotify setup <client_id>."));
        }
        if (!auth.isLoggedIn()) {
            return CompletableFuture.completedFuture(new SearchResults(List.of(), "Сначала подключи Spotify: /spotify login."));
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                String encoded = URLEncoder.encode(normalized, java.nio.charset.StandardCharsets.UTF_8);
                HttpResponse<String> response = spotifyApi.send("GET", "/search?q=" + encoded + "&type=track&limit=10", null);
                if (response.statusCode() != 200) {
                    String detail = SpotifyApi.apiMessage(response.body());
                    String message;
                    if (response.statusCode() == 403) {
                        message = "Spotify отклонил поиск (HTTP 403). Проверь доступность Web API для приложения и аккаунта.";
                    } else if (response.statusCode() == 429) {
                        message = "Поиск Spotify: " + spotifyApi.messageFor429(response.body());
                    } else {
                        message = "Поиск Spotify: HTTP " + response.statusCode()
                                + (detail.isEmpty() ? "" : " — " + detail);
                    }
                    return new SearchResults(List.of(), message);
                }

                JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
                JsonObject tracks = root.has("tracks") && root.get("tracks").isJsonObject()
                        ? root.getAsJsonObject("tracks") : new JsonObject();
                JsonArray results = tracks.has("items") && tracks.get("items").isJsonArray()
                        ? tracks.getAsJsonArray("items") : new JsonArray();
                List<Item> found = new ArrayList<>();
                for (JsonElement element : results) {
                    if (!element.isJsonObject()) continue;
                    Item item = SpotifyData.parseTrackItem(element.getAsJsonObject());
                    if (item != null) found.add(item);
                }
                return new SearchResults(List.copyOf(found), "");
            } catch (Exception e) {
                return new SearchResults(List.of(), "Поиск Spotify: " + SpotifyData.errText(e));
            }
        }, exec);
    }



    /** True when the current saved-tracks cache contains this track. */
    public boolean isTrackLiked(Item track) {
        if (track == null || track.uri() == null || !track.uri().startsWith("spotify:track:")) return false;
        List<Item> liked = cachedItems("saved_tracks:liked");
        if (liked == null) return false;
        for (Item item : liked) if (track.uri().equals(item.uri())) return true;
        return false;
    }

    /** Save or remove a track from the user's Spotify library without blocking the render thread. */
    public void setTrackSaved(Item track, boolean saved, Consumer<String> result) {
        Consumer<String> callback = result == null ? ignored -> {} : result;
        if (track == null || track.uri() == null || !track.uri().startsWith("spotify:track:")) {
            callback.accept("Это действие доступно только для музыкальных треков.");
            return;
        }
        if (!auth.isLoggedIn()) {
            callback.accept("Сначала войди в Spotify: /spotify login.");
            return;
        }
        exec.submit(() -> {
            try {
                String encodedUri = URLEncoder.encode(track.uri(), java.nio.charset.StandardCharsets.UTF_8);
                HttpResponse<String> response = spotifyApi.send(
                        saved ? "PUT" : "DELETE", "/me/library?uris=" + encodedUri, null);
                int status = response.statusCode();
                if (status != 200 && status != 204) {
                    if (status == 401) auth.invalidate();
                    String detail = SpotifyApi.apiMessage(response.body());
                    callback.accept("Spotify: HTTP " + status + (detail.isEmpty() ? "" : " — " + detail));
                    return;
                }

                spotifyApi.clearLibraryCache();
                List<Item> current = cachedItems("saved_tracks:liked");
                if (current != null) {
                    ArrayList<Item> updated = new ArrayList<>(current);
                    updated.removeIf(existing -> track.uri().equals(existing.uri()));
                    if (saved) updated.add(0, track);
                    List<Item> immutable = List.copyOf(updated);
                    cacheItemsAndTimestamp("saved_tracks:liked", immutable);
                    refreshLikedQueue(immutable);
                }
                callback.accept(saved ? "Трек добавлен в «Любимые треки»." : "Трек удалён из «Любимых треков».");
            } catch (Exception e) {
                callback.accept("Не удалось изменить медиатеку Spotify: " + SpotifyData.errText(e));
            }
        });
    }

    /** Append a track to one of the user's playlists using Spotify's current /items endpoint. */
    public void addToPlaylist(LibraryEntry playlist, Item track, Consumer<String> result) {
        Consumer<String> callback = result == null ? ignored -> {} : result;
        if (playlist == null || !"playlist".equals(playlist.kind()) || playlist.id() == null
                || playlist.id().isBlank() || track == null || track.uri() == null
                || !track.uri().startsWith("spotify:track:")) {
            callback.accept("Не удалось определить плейлист или трек.");
            return;
        }
        if (!auth.isLoggedIn()) {
            callback.accept("Сначала войди в Spotify: /spotify login.");
            return;
        }
        exec.submit(() -> {
            try {
                JsonObject body = new JsonObject();
                JsonArray uris = new JsonArray();
                uris.add(track.uri());
                body.add("uris", uris);
                HttpResponse<String> response = spotifyApi.send(
                        "POST", "/playlists/" + playlist.id() + "/items", body.toString());
                int status = response.statusCode();
                if (status != 201 && status != 200 && status != 204) {
                    if (status == 401) auth.invalidate();
                    String detail = SpotifyApi.apiMessage(response.body());
                    callback.accept("Не удалось добавить трек: HTTP " + status
                            + (detail.isEmpty() ? "" : " — " + detail));
                    return;
                }

                String snapshotId = "";
                try {
                    if (response.body() != null && !response.body().isBlank()) {
                        JsonObject payload = JsonParser.parseString(response.body()).getAsJsonObject();
                        snapshotId = str(payload, "snapshot_id");
                    }
                } catch (RuntimeException ignored) {
                }
                if (!snapshotId.isEmpty()) playlistSnapshotIds.put(playlist.id(), snapshotId);
                loadedPlaylistSnapshotIds.remove(playlist.key());
                itemsTime.remove(playlist.key());
                spotifyApi.invalidatePlaylistItems(playlist.id());
                LibraryEntry active = visibleSelection;
                if (active != null && active.key().equals(playlist.key())) requestItemsAsync(active, true);
                callback.accept("Трек добавлен в плейлист «" + playlist.name() + "».");
            } catch (Exception e) {
                callback.accept("Не удалось добавить трек в плейлист: " + SpotifyData.errText(e));
            }
        });
    }

    public void reloadPlaylists() {
        // Re-authentication or explicit library commands should observe the latest server state.
        spotifyApi.clearLibraryCache();
        playlistSnapshotIds.clear();
        loadedPlaylistSnapshotIds.clear();
        itemsTime.keySet().removeIf(key -> key.startsWith("playlist:"));
        nextPlaylistTry = 0;
        tryLoadPlaylists();
    }

    public int playlistFails() { return playlistFails; }

    private void tryLoadPlaylists() {
        if (!playlistsLoading.compareAndSet(false, true)) return;
        nextPlaylistTry = Long.MAX_VALUE;
        exec.submit(() -> {
            spotifyApi.beginLibraryRefresh();
            try {
                loadLibrary();
            } finally {
                long now = System.currentTimeMillis();
                if (playlistsError.isEmpty()) {
                    playlistFails = 0;
                    nextPlaylistTry = now + FULL_LIBRARY_REFRESH_INTERVAL_MS;
                } else {
                    playlistFails++;
                    nextPlaylistTry = now + Math.max(60_000, spotifyApi.retryAfterMs());
                }
                playlistsLoading.set(false);
            }
        });
    }

    private record PageData(List<JsonObject> objects, int total) {}

    /** Offset pagination used by Spotify's saved albums/tracks/shows/episodes/audiobooks endpoints. */
    private PageData fetchOffsetPages(String endpoint) throws Exception {
        List<JsonObject> out = new ArrayList<>();
        int offset = 0;
        int total = 0;
        boolean first = true;
        while (offset < 1000) {
            String separator = endpoint.contains("?") ? "&" : "?";
            HttpResponse<String> r = spotifyApi.send("GET", endpoint + separator + "limit=50&offset=" + offset, null);
            if (r.statusCode() != 200) {
                if (r.statusCode() == 429) throw new IOException(spotifyApi.messageFor429(r.body()));
                if (r.statusCode() == 401) auth.invalidate();
                throw new IOException("HTTP " + r.statusCode() + (SpotifyApi.apiMessage(r.body()).isEmpty() ? "" : ": " + SpotifyApi.apiMessage(r.body())));
            }
            JsonObject page = JsonParser.parseString(r.body()).getAsJsonObject();
            if (first) { total = (int) lng(page, "total"); first = false; }
            JsonArray arr = page.has("items") && page.get("items").isJsonArray() ? page.getAsJsonArray("items") : new JsonArray();
            int got = 0;
            for (JsonElement el : arr) {
                got++;
                if (el.isJsonObject()) out.add(el.getAsJsonObject());
            }
            boolean hasNext = page.has("next") && !page.get("next").isJsonNull();
            if (!hasNext || got == 0) break;
            offset += got;
        }
        return new PageData(out, total);
    }

    /** Fetch only the newest 50 saved tracks for lightweight near-live synchronization. */
    private PageData fetchFirstPage(String endpoint) throws Exception {
        String separator = endpoint.contains("?") ? "&" : "?";
        HttpResponse<String> response = spotifyApi.send("GET", endpoint + separator + "limit=50&offset=0", null);
        if (response.statusCode() != 200) {
            if (response.statusCode() == 401) auth.invalidate();
            if (response.statusCode() == 429) throw new IOException(spotifyApi.messageFor429(response.body()));
            throw new IOException("HTTP " + response.statusCode()
                    + (SpotifyApi.apiMessage(response.body()).isEmpty() ? "" : ": " + SpotifyApi.apiMessage(response.body())));
        }
        JsonObject page = JsonParser.parseString(response.body()).getAsJsonObject();
        List<JsonObject> objects = new ArrayList<>();
        JsonArray array = page.has("items") && page.get("items").isJsonArray()
                ? page.getAsJsonArray("items") : new JsonArray();
        for (JsonElement element : array) if (element.isJsonObject()) objects.add(element.getAsJsonObject());
        return new PageData(objects, (int) lng(page, "total"));
    }

    private void refreshVisibleCoreLibrary() {
        refreshVisibleCoreLibrary(false);
    }

    private void refreshVisibleCoreLibrary(boolean immediate) {
        long refreshStartedAt = System.currentTimeMillis();
        if (!auth.isLoggedIn() || SpotifyPanelMod.config == null || !SpotifyPanelMod.config.visible
                || visibleSelection == null || playlistsLoading.get() || spotifyApi.cooldownRemainingMs(refreshStartedAt) > 0
                || (immediate && refreshStartedAt - lastCoreLibraryRefreshAtMs < 5_000L)
                || (!immediate && refreshStartedAt - lastCoreLibraryRefreshAtMs < CORE_LIBRARY_REFRESH_INTERVAL_MS)
                || !coreLibraryLoading.compareAndSet(false, true)) return;
        try {
            // A full first-time load is already in progress; let it populate all categories.
            if (library.isEmpty()) return;

            PageData playlistPage = fetchOffsetPages("/me/playlists");
            PageData albumPage = fetchOffsetPages("/me/albums");
            PageData likedPage = fetchFirstPage("/me/tracks");

            List<LibraryEntry> freshPlaylists = new ArrayList<>();
            List<Playlist> freshPlaylistOnly = new ArrayList<>();
            Set<String> playlistIds = new HashSet<>();
            for (JsonObject object : playlistPage.objects()) {
                Playlist playlist = parsePlaylist(object);
                if (playlist != null && playlistIds.add(playlist.id())) {
                    updatePlaylistSnapshot(playlist.id(), str(object, "snapshot_id"));
                    freshPlaylistOnly.add(playlist);
                    freshPlaylists.add(asEntry(playlist));
                }
            }
            // Keep manually configured playlist URLs that are not returned by /me/playlists.
            Set<String> configuredExtras = new HashSet<>(SpotifyPanelMod.config.extraPlaylists);
            for (LibraryEntry previous : library) {
                if ("playlist".equals(previous.kind()) && configuredExtras.contains(previous.id())
                        && playlistIds.add(previous.id())) {
                    freshPlaylists.add(previous);
                    freshPlaylistOnly.add(new Playlist(previous.id(), previous.name(), previous.owner(),
                            previous.total(), previous.coverUrl(), previous.uri()));
                }
            }
            playlistSnapshotIds.keySet().retainAll(playlistIds);
            loadedPlaylistSnapshotIds.keySet().retainAll(playlistIds.stream()
                    .map(id -> "playlist:" + id).collect(java.util.stream.Collectors.toSet()));

            List<LibraryEntry> freshAlbums = new ArrayList<>();
            Set<String> albumIds = new HashSet<>();
            for (JsonObject wrapper : albumPage.objects()) {
                LibraryEntry album = albumEntry(nested(wrapper, "album"));
                if (album != null && albumIds.add(album.id())) freshAlbums.add(album);
            }

            List<Item> freshLikedHead = new ArrayList<>();
            String likedCover = "";
            for (JsonObject wrapper : likedPage.objects()) {
                JsonObject track = nested(wrapper, "track");
                Item parsed = SpotifyData.parseTrackItem(track);
                if (parsed != null) freshLikedHead.add(parsed);
                if (likedCover.isEmpty() && track.has("album") && track.get("album").isJsonObject()) {
                    likedCover = bestImage(track.getAsJsonObject("album"));
                }
            }

            // Replace the cached first page while preserving deeper cached pages. This
            // immediately reflects recent likes/unlikes without re-downloading hundreds
            // of older tracks on every lightweight two-minute check; the full sync refreshes all pages.
            String likedKey = "saved_tracks:liked";
            List<Item> oldLiked = cachedItemsOrEmpty(likedKey);
            int oldHeadSize = Math.min(50, oldLiked.size());
            Set<String> newLikedUris = new HashSet<>();
            List<Item> mergedLiked = new ArrayList<>(freshLikedHead);
            for (Item item : freshLikedHead) newLikedUris.add(item.uri());
            if (likedPage.total() > freshLikedHead.size()) {
                for (int i = oldHeadSize; i < oldLiked.size(); i++) {
                    Item old = oldLiked.get(i);
                    if (old != null && old.uri() != null && newLikedUris.add(old.uri())) mergedLiked.add(old);
                }
            }
            List<Item> immutableLiked = List.copyOf(mergedLiked);
            cacheItemsAndTimestamp(likedKey, immutableLiked);
            refreshLikedQueue(immutableLiked);

            List<LibraryEntry> updatedLibrary = new ArrayList<>();
            updatedLibrary.add(new LibraryEntry("liked", "Любимые треки", "Твоя медиатека",
                    likedPage.total(), likedCover, "", "saved_tracks"));
            updatedLibrary.addAll(freshPlaylists);
            updatedLibrary.addAll(freshAlbums);
            for (LibraryEntry old : library) {
                if (!"playlist".equals(old.kind()) && !"album".equals(old.kind())
                        && !"saved_tracks".equals(old.kind())) updatedLibrary.add(old);
            }
            updatedLibrary.sort((a, b) -> Integer.compare(libraryOrder(a.kind()), libraryOrder(b.kind())));
            library = List.copyOf(updatedLibrary);
            playlists = List.copyOf(freshPlaylistOnly);
            lastCoreLibraryRefreshAtMs = System.currentTimeMillis();

            // If the currently open playlist changed, refresh its visible rows immediately.
            LibraryEntry selected = visibleSelection;
            if (selected != null && "playlist".equals(selected.kind())) {
                LibraryEntry currentEntry = updatedLibrary.stream()
                        .filter(entry -> entry.key().equals(selected.key())).findFirst().orElse(null);
                if (currentEntry != null) requestItemsAsync(currentEntry, false);
            }
        } catch (Exception e) {
            // Keep the last good snapshot, but surface Spotify's explicit 429 reason.
            String cooldownMessage = spotifyApi.cooldownMessage(System.currentTimeMillis());
            if (!cooldownMessage.isEmpty()) {
                playlistsError = cooldownMessage;
                SpotifyPanelMod.say(cooldownMessage + " Данные медиатеки оставлены без изменений.");
            }
            LOG.debug("Core Spotify library refresh failed", e);
        } finally {
            coreLibraryLoading.set(false);
        }
    }

    private void updatePlaylistSnapshot(String playlistId, String snapshotId) {
        if (playlistId == null || playlistId.isEmpty() || snapshotId == null || snapshotId.isEmpty()) return;
        String previous = playlistSnapshotIds.put(playlistId, snapshotId);
        if (previous == null || !previous.equals(snapshotId)) {
            itemsTime.remove("playlist:" + playlistId);
            spotifyApi.invalidatePlaylistItems(playlistId);
        }
    }



    private PageData fetchFollowedArtists() throws Exception {
        List<JsonObject> out = new ArrayList<>();
        String after = "";
        int total = 0;
        boolean first = true;
        while (out.size() < 1000) {
            String path = "/me/following?type=artist&limit=50" + (after.isEmpty() ? "" : "&after=" + after);
            HttpResponse<String> r = spotifyApi.send("GET", path, null);
            if (r.statusCode() != 200) {
                if (r.statusCode() == 429) throw new IOException(spotifyApi.messageFor429(r.body()));
                if (r.statusCode() == 401) auth.invalidate();
                throw new IOException("HTTP " + r.statusCode() + (SpotifyApi.apiMessage(r.body()).isEmpty() ? "" : ": " + SpotifyApi.apiMessage(r.body())));
            }
            JsonObject root = JsonParser.parseString(r.body()).getAsJsonObject();
            JsonObject artists = root.has("artists") && root.get("artists").isJsonObject() ? root.getAsJsonObject("artists") : new JsonObject();
            if (first) { total = (int) lng(artists, "total"); first = false; }
            JsonArray arr = artists.has("items") && artists.get("items").isJsonArray() ? artists.getAsJsonArray("items") : new JsonArray();
            int got = 0;
            for (JsonElement el : arr) { got++; if (el.isJsonObject()) out.add(el.getAsJsonObject()); }
            JsonObject cursors = artists.has("cursors") && artists.get("cursors").isJsonObject() ? artists.getAsJsonObject("cursors") : new JsonObject();
            String nextAfter = str(cursors, "after");
            if (got == 0 || nextAfter.isEmpty() || nextAfter.equals(after)) break;
            after = nextAfter;
        }
        return new PageData(out, total);
    }

    private Playlist parsePlaylist(JsonObject p) {
        String id = str(p, "id");
        if (id.isEmpty()) return null;
        String owner = "";
        if (p.has("owner") && p.get("owner").isJsonObject()) owner = str(p.getAsJsonObject("owner"), "display_name");
        int total = 0;
        if (p.has("items") && p.get("items").isJsonObject()) total = (int) lng(p.getAsJsonObject("items"), "total");
        else if (p.has("tracks") && p.get("tracks").isJsonObject()) total = (int) lng(p.getAsJsonObject("tracks"), "total");
        return new Playlist(id, str(p, "name"), owner, total, bestImage(p), "spotify:playlist:" + id);
    }

    private static LibraryEntry asEntry(Playlist p) {
        return new LibraryEntry(p.id(), p.name(), p.owner(), p.total(), p.coverUrl(), p.uri(), "playlist");
    }

    private static JsonObject nested(JsonObject wrapper, String key) {
        return wrapper.has(key) && wrapper.get(key).isJsonObject() ? wrapper.getAsJsonObject(key) : wrapper;
    }

    private static LibraryEntry albumEntry(JsonObject album) {
        String id = str(album, "id");
        if (id.isEmpty()) return null;
        String uri = str(album, "uri");
        if (uri.isEmpty()) uri = "spotify:album:" + id;
        return new LibraryEntry(id, str(album, "name"), artistsOf(album),
                (int) lng(album, "total_tracks"), bestImage(album), uri, "album");
    }

    private static LibraryEntry artistEntry(JsonObject artist) {
        String id = str(artist, "id");
        if (id.isEmpty()) return null;
        String uri = str(artist, "uri");
        if (uri.isEmpty()) uri = "spotify:artist:" + id;
        return new LibraryEntry(id, str(artist, "name"), "Исполнитель", 0, bestImage(artist), uri, "artist");
    }

    private static LibraryEntry showEntry(JsonObject show) {
        String id = str(show, "id");
        if (id.isEmpty()) return null;
        String uri = str(show, "uri");
        if (uri.isEmpty()) uri = "spotify:show:" + id;
        return new LibraryEntry(id, str(show, "name"), "Подкаст",
                (int) lng(show, "total_episodes"), bestImage(show), uri, "show");
    }

    private static LibraryEntry audiobookEntry(JsonObject book) {
        String id = str(book, "id");
        if (id.isEmpty()) return null;
        String uri = str(book, "uri");
        if (uri.isEmpty()) uri = "spotify:audiobook:" + id;
        String author = "";
        if (book.has("authors") && book.get("authors").isJsonArray()) {
            for (JsonElement el : book.getAsJsonArray("authors")) {
                if (el.isJsonObject()) {
                    if (!author.isEmpty()) author += ", ";
                    author += str(el.getAsJsonObject(), "name");
                }
            }
        }
        return new LibraryEntry(id, str(book, "name"), author,
                (int) lng(book, "total_chapters"), bestImage(book), uri, "audiobook");
    }



    private void loadLibrary() {
        List<LibraryEntry> previousLibrary = library;
        List<LibraryEntry> all = new ArrayList<>();
        List<Playlist> playlistOnly = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        // Regular and private/collaborative playlists.
        try {
            PageData page = fetchOffsetPages("/me/playlists");
            for (JsonObject obj : page.objects()) {
                Playlist p = parsePlaylist(obj);
                if (p != null && seen.add("playlist:" + p.id())) {
                    updatePlaylistSnapshot(p.id(), str(obj, "snapshot_id"));
                    playlistOnly.add(p);
                    all.add(asEntry(p));
                }
            }
        } catch (Exception e) {
            errors.add("плейлисты: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Saved albums.
        try {
            PageData page = fetchOffsetPages("/me/albums");
            for (JsonObject wrapper : page.objects()) {
                LibraryEntry entry = albumEntry(nested(wrapper, "album"));
                if (entry != null && seen.add(entry.key())) all.add(entry);
            }
        } catch (Exception e) {
            errors.add("альбомы: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Followed artists (cursor pagination rather than offset pagination).
        try {
            PageData page = fetchFollowedArtists();
            for (JsonObject obj : page.objects()) {
                LibraryEntry entry = artistEntry(obj);
                if (entry != null && seen.add(entry.key())) all.add(entry);
            }
        } catch (Exception e) {
            errors.add("исполнители: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Liked songs are a synthetic collection backed by /me/tracks.
        try {
            PageData page = fetchOffsetPages("/me/tracks");
            List<Item> liked = new ArrayList<>();
            String cover = "";
            for (JsonObject wrapper : page.objects()) {
                JsonObject track = nested(wrapper, "track");
                Item item = SpotifyData.parseTrackItem(track);
                if (item != null) liked.add(item);
                if (cover.isEmpty() && track.has("album") && track.get("album").isJsonObject()) cover = bestImage(track.getAsJsonObject("album"));
            }
            String key = "saved_tracks:liked";
            cacheItemsAndTimestamp(key, liked);
            all.add(new LibraryEntry("liked", "Любимые треки", "Твоя медиатека", page.total(), cover, "", "saved_tracks"));
        } catch (Exception e) {
            errors.add("любимые треки: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Saved podcast shows.
        try {
            PageData page = fetchOffsetPages("/me/shows");
            for (JsonObject wrapper : page.objects()) {
                LibraryEntry entry = showEntry(nested(wrapper, "show"));
                if (entry != null && seen.add(entry.key())) all.add(entry);
            }
        } catch (Exception e) {
            errors.add("подкасты: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Saved episodes as a single collection.
        try {
            PageData page = fetchOffsetPages("/me/episodes");
            List<Item> savedEpisodes = new ArrayList<>();
            String cover = "";
            for (JsonObject wrapper : page.objects()) {
                JsonObject episode = nested(wrapper, "episode");
                String uri = str(episode, "uri");
                if (uri.isEmpty()) continue;
                String showName = episode.has("show") && episode.get("show").isJsonObject()
                        ? str(episode.getAsJsonObject("show"), "name") : "Подкаст";
                savedEpisodes.add(new Item(str(episode, "name"), showName, lng(episode, "duration_ms"), uri));
                if (cover.isEmpty() && episode.has("images")) cover = bestImage(episode);
                if (cover.isEmpty() && episode.has("show") && episode.get("show").isJsonObject()) cover = bestImage(episode.getAsJsonObject("show"));
            }
            String key = "saved_episodes:episodes";
            cacheItemsAndTimestamp(key, savedEpisodes);
            all.add(new LibraryEntry("episodes", "Сохранённые эпизоды", "Твоя медиатека", page.total(), cover, "", "saved_episodes"));
        } catch (Exception e) {
            errors.add("эпизоды: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Audiobooks.
        try {
            PageData page = fetchOffsetPages("/me/audiobooks");
            for (JsonObject wrapper : page.objects()) {
                LibraryEntry entry = audiobookEntry(nested(wrapper, "audiobook"));
                if (entry != null && seen.add(entry.key())) all.add(entry);
            }
        } catch (Exception e) {
            errors.add("аудиокниги: " + SpotifyData.errText(e));
            if (spotifyApi.retryAfterMs() > 0) {
                // Spotify applies a shared API rate limit. Stop this refresh immediately
                // instead of hammering every remaining library endpoint with HTTP 429.
                playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                return;
            }
        }

        // Extra playlists manually added by Spotify URL.
        for (String id : new ArrayList<>(SpotifyPanelMod.config.extraPlaylists)) {
            if (!seen.add("playlist:" + id)) continue;
            Playlist p = null;
            try {
                HttpResponse<String> r = spotifyApi.send("GET", "/playlists/" + id, null);
                if (r.statusCode() == 429) {
                    playlistsError = spotifyApi.messageFor429(r.body());
                    SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                    return;
                }
                if (r.statusCode() == 200) {
                    JsonObject detail = JsonParser.parseString(r.body()).getAsJsonObject();
                    p = parsePlaylist(detail);
                    updatePlaylistSnapshot(id, str(detail, "snapshot_id"));
                }
            } catch (Exception e) {
                if (spotifyApi.retryAfterMs() > 0) {
                    playlistsError = spotifyApi.cooldownMessage(System.currentTimeMillis());
                    SpotifyPanelMod.say(playlistsError + " Медиатека сохранена; повторная загрузка будет позже.");
                    return;
                }
            }
            if (p == null) p = new Playlist(id, "Плейлист " + id.substring(0, Math.min(6, id.length())), "", 0, "", "spotify:playlist:" + id);
            playlistOnly.add(p);
            all.add(asEntry(p));
        }

        playlists = List.copyOf(playlistOnly);
        if (errors.stream().noneMatch(error -> error.startsWith("плейлисты:"))) {
            Set<String> livePlaylistIds = new HashSet<>();
            for (Playlist playlist : playlistOnly) livePlaylistIds.add(playlist.id());
            playlistSnapshotIds.keySet().retainAll(livePlaylistIds);
            loadedPlaylistSnapshotIds.keySet().retainAll(livePlaylistIds.stream()
                    .map(id -> "playlist:" + id).collect(java.util.stream.Collectors.toSet()));
        }
        String newError = errors.isEmpty() ? "" : "Часть медиатеки недоступна: " + String.join("; ", errors);
        if (!newError.equals(playlistsError)) {
            if (!newError.isEmpty()) LOG.warn("Spotify library partially unavailable: {}", newError);
            playlistsError = newError;
            if (!newError.isEmpty()) SpotifyPanelMod.say(newError + ". Проверь права /spotify login; доступные разделы всё равно показаны.");
        }
        // Keep the special "Liked Songs" collection at the top, then show the user's
        // playlists, albums, followed artists, podcasts, saved episodes and audiobooks.
        all.sort((a, b) -> Integer.compare(libraryOrder(a.kind()), libraryOrder(b.kind())));
        library = List.copyOf(all);
        lastCoreLibraryRefreshAtMs = System.currentTimeMillis();
        LibraryEntry activeSelection = visibleSelection;
        if (activeSelection != null && "playlist".equals(activeSelection.kind())) {
            LibraryEntry currentEntry = all.stream()
                    .filter(entry -> entry.key().equals(activeSelection.key())).findFirst().orElse(null);
            if (currentEntry != null) requestItemsAsync(currentEntry, false);
        }
        if (!all.isEmpty() || errors.isEmpty()) {
            if (previousLibrary.isEmpty() || previousLibrary.size() != all.size()
                    || !previousLibrary.stream().map(LibraryEntry::key).toList().equals(all.stream().map(LibraryEntry::key).toList())) {
                SpotifyPanelMod.say("Медиатека обновлена: " + all.size() + " элементов — любимые треки, плейлисты, альбомы, исполнители, подкасты и аудиокниги.");
            }
        }
    }

    private static int libraryOrder(String kind) {
        return switch (kind) {
            case "saved_tracks" -> 0;
            case "playlist" -> 1;
            case "album" -> 2;
            case "artist" -> 3;
            case "show" -> 4;
            case "saved_episodes" -> 5;
            case "audiobook" -> 6;
            default -> 7;
        };
    }

    /** Прочитать ID из Spotify URL/URI с указанным типом. */


    /** Сохраняем старый helper для существующей команды добавления плейлистов. */


    public void requestItems(String playlistId, boolean force) {
        requestItems(new LibraryEntry(playlistId, "", "", 0, "", "spotify:playlist:" + playlistId, "playlist"), force);
    }

    public void requestItems(LibraryEntry entry, boolean force) {
        requestItemsAsync(entry, force);
    }

    /** Выполняет callback после загрузки содержимого, повторно используя уже идущий запрос. */
    public void requestItemsAndThen(LibraryEntry entry, boolean force, Consumer<List<Item>> callback) {
        if (callback == null) {
            requestItems(entry, force);
            return;
        }
        requestItemsAsync(entry, force).thenAccept(callback);
    }

    private CompletableFuture<List<Item>> requestItemsAsync(LibraryEntry entry, boolean force) {
        if (entry == null) return CompletableFuture.completedFuture(null);
        if ("saved_tracks".equals(entry.kind()) || "saved_episodes".equals(entry.kind())) {
            return CompletableFuture.completedFuture(items(entry));
        }

        String key = entry.key();
        long now = System.currentTimeMillis();
        Long cachedAt = itemsTime.get(key);
        List<Item> cached = cachedItems(key);
        if (cached != null) {
            if ("album".equals(entry.kind())) {
                // Album tracklists are immutable; keep them cached for the entire session.
                return CompletableFuture.completedFuture(cached);
            }
            if ("playlist".equals(entry.kind())) {
                String currentSnapshot = playlistSnapshotIds.getOrDefault(entry.id(), "");
                String loadedSnapshot = loadedPlaylistSnapshotIds.getOrDefault(key, "");
                if (!currentSnapshot.isEmpty() && currentSnapshot.equals(loadedSnapshot)) {
                    return CompletableFuture.completedFuture(cached);
                }
            }
            if (!force && cachedAt != null && now - cachedAt < PLAYLIST_ITEMS_REFRESH_INTERVAL_MS) {
                return CompletableFuture.completedFuture(cached);
            }
        }

        AtomicBoolean shouldStart = new AtomicBoolean(false);
        CompletableFuture<List<Item>> future = itemLoads.compute(key, (ignored, current) -> {
            if (current != null && !current.isDone()) return current;
            shouldStart.set(true);
            return new CompletableFuture<>();
        });

        if (shouldStart.get()) {
            exec.submit(() -> {
                try {
                    loadItems(entry, key);
                } catch (Exception e) {
                    itemErrors.put(key, "Содержимое: " + SpotifyData.errText(e));
                } finally {
                    future.complete(cachedItems(key));
                    itemLoads.remove(key, future);
                }
            });
        }
        return future;
    }

    private void loadItems(LibraryEntry entry, String key) throws Exception {
        List<Item> out = new ArrayList<>();
        String playlistSnapshotAtStart = "playlist".equals(entry.kind())
                ? playlistSnapshotIds.getOrDefault(entry.id(), "") : "";
        int offset = 0;
        boolean failed = false;
        while (offset < 1000) {
            String endpoint;
            switch (entry.kind()) {
                case "playlist" -> endpoint = "/playlists/" + entry.id() + "/items";
                case "album" -> endpoint = "/albums/" + entry.id() + "/tracks";
                case "artist" -> endpoint = "/artists/" + entry.id() + "/albums?include_groups=album,single,compilation";
                case "show" -> endpoint = "/shows/" + entry.id() + "/episodes";
                case "audiobook" -> endpoint = "/audiobooks/" + entry.id() + "/chapters";
                default -> {
                    itemErrors.put(key, "Для этого раздела список элементов не поддерживается.");
                    return;
                }
            }
            String separator = endpoint.contains("?") ? "&" : "?";
            HttpResponse<String> r = spotifyApi.send("GET", endpoint + separator + "limit=50&offset=" + offset, null);
            if (r.statusCode() != 200) {
                if (r.statusCode() == 429) {
                    itemErrors.put(key, spotifyApi.messageFor429(r.body()));
                } else {
                    String detail = SpotifyApi.apiMessage(r.body());
                    String prefix = offset == 0
                            ? "Не удалось загрузить содержимое: HTTP "
                            : "Не удалось загрузить оставшиеся элементы: HTTP ";
                    itemErrors.put(key, prefix + r.statusCode()
                            + (detail.isEmpty() ? "" : " — " + detail));
                }
                failed = true;
                break;
            }
            JsonObject page = JsonParser.parseString(r.body()).getAsJsonObject();
            JsonArray arr = page.has("items") && page.get("items").isJsonArray()
                    ? page.getAsJsonArray("items") : new JsonArray();
            int got = 0;
            for (JsonElement el : arr) {
                got++;
                if (!el.isJsonObject()) continue;
                JsonObject wrapper = el.getAsJsonObject();
                JsonObject obj = switch (entry.kind()) {
                    case "playlist" -> nested(wrapper, "item").equals(wrapper)
                            ? nested(wrapper, "track") : nested(wrapper, "item");
                    case "show" -> nested(wrapper, "episode");
                    default -> wrapper;
                };
                String uri = str(obj, "uri");
                if (uri.isEmpty()) continue;
                if ("artist".equals(entry.kind())) {
                    out.add(new Item(str(obj, "name"), artistsOf(obj), 0, uri));
                } else if ("show".equals(entry.kind())) {
                    out.add(new Item(str(obj, "name"), entry.name(), lng(obj, "duration_ms"), uri));
                } else if ("audiobook".equals(entry.kind())) {
                    out.add(new Item(str(obj, "name"), entry.owner(), lng(obj, "duration_ms"), uri));
                } else {
                    Item item = SpotifyData.parseTrackItem(obj);
                    if (item != null) out.add(item);
                }
            }
            cacheItems(key, new ArrayList<>(out));
            boolean hasNext = page.has("next") && !page.get("next").isJsonNull();
            if (!hasNext || got == 0) break;
            offset += got;
        }
        if (!failed) {
            cacheItemsAndTimestamp(key, List.copyOf(out));
            itemErrors.remove(key);
            if ("playlist".equals(entry.kind())) {
                String snapshotNow = playlistSnapshotIds.getOrDefault(entry.id(), "");
                if (playlistSnapshotAtStart.equals(snapshotNow) && !playlistSnapshotAtStart.isEmpty()) {
                    loadedPlaylistSnapshotIds.put(key, playlistSnapshotAtStart);
                } else if (!playlistSnapshotAtStart.equals(snapshotNow)) {
                    // The playlist changed while its pages were loading. Do not bless
                    // this potentially mixed-version result as current; retry once the
                    // in-flight load has been removed from itemLoads.
                    loadedPlaylistSnapshotIds.remove(key);
                    itemsTime.remove(key);
                    exec.schedule(() -> requestItemsAsync(entry, true), 250, TimeUnit.MILLISECONDS);
                }
            }
        } else if (!out.isEmpty()) {
            // Keep successfully fetched pages visible, but retain the API error and do not
            // mark the incomplete result as a fresh cache entry.
            cacheItems(key, List.copyOf(out));
        }
    }

    /**
     * Запускает выбранный раздел медиатеки с его первого доступного элемента.
     * Повторные клики во время загрузки списка заменяют предыдущее намерение.
     */


 public void clearRamCaches(){synchronized(itemCacheLock){itemErrors.clear();itemsTime.clear();items.clear();itemCacheLru.clear();cachedItemRecords=0;}}
 public String ramCacheSummary(){return cachedItemRecordCount()+" (LRU-лимит "+MAX_CACHED_ITEM_RECORDS+"; избранное и сохранённые эпизоды закреплены)";}
}
