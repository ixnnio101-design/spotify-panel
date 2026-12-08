package me.spotifypanel.spotify;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
public final class SpotifyClient {
    public enum Status { NO_CLIENT_ID, LOGGED_OUT, IDLE, ACTIVE, ERROR }

    public record Track(String title, String artists, String coverUrl, long durationMs,
                        String uri, String albumName, String isrc) {
        public Track(String title, String artists, String coverUrl, long durationMs,
                     String uri, String albumName) {
            this(title, artists, coverUrl, durationMs, uri, albumName, "");
        }
        public Track(String title, String artists, String coverUrl, long durationMs, String uri) {
            this(title, artists, coverUrl, durationMs, uri, "", "");
        }
    }

    public enum LyricsStatus { IDLE, LOADING, FOUND, NOT_FOUND, INSTRUMENTAL, ERROR }

    /** Timed lyrics are kept in a bounded in-memory LRU cache; they are never written to SSD. */
    public record LyricLine(long timeMs, String text) {}
    public record Lyrics(String trackUri, LyricsStatus status, boolean instrumental,
                         List<String> plainLines, List<LyricLine> syncedLines, String message) {
        public Lyrics {
            plainLines = plainLines == null ? List.of() : List.copyOf(plainLines);
            syncedLines = syncedLines == null ? List.of() : List.copyOf(syncedLines);
            message = message == null ? "" : message;
        }
        public static Lyrics empty() {
            return new Lyrics("", LyricsStatus.IDLE, false, List.of(), List.of(), "");
        }
    }

    public record Playlist(String id, String name, String owner, int total, String coverUrl, String uri) {}

    /** Единый элемент медиатеки: плейлист, альбом, артист, коллекция треков, подкаст или аудиокнига. */
    public record LibraryEntry(String id, String name, String owner, int total, String coverUrl, String uri, String kind) {
        public String key() { return "playlist".equals(kind) ? id : kind + ":" + id; }
        public String kindLabel() {
            return switch (kind) {
                case "playlist" -> "ПЛЕЙЛИСТ";
                case "album" -> "АЛЬБОМ";
                case "artist" -> "ИСПОЛНИТЕЛЬ";
                case "saved_tracks" -> "ЛЮБИМЫЕ ТРЕКИ";
                case "show" -> "ПОДКАСТ";
                case "saved_episodes" -> "СОХРАНЁННЫЕ ЭПИЗОДЫ";
                case "audiobook" -> "АУДИОКНИГА";
                default -> "МЕДИАТЕКА";
            };
        }
        public String iconMark() {
            return switch (kind) {
                case "playlist" -> "≡";
                case "album" -> "▣";
                case "artist" -> "♪";
                case "saved_tracks" -> "♥";
                case "show", "saved_episodes" -> "◖";
                case "audiobook" -> "▤";
                default -> "•";
            };
        }
    }

    public record Item(String title, String artists, long durationMs, String uri, String albumUri,
                       String coverUrl, String albumName, String isrc, String artistUri, String artistName) {
        public Item(String title, String artists, long durationMs, String uri, String albumUri,
                    String coverUrl, String albumName, String isrc) {
            this(title, artists, durationMs, uri, albumUri, coverUrl, albumName, isrc, "", "");
        }
        public Item(String title, String artists, long durationMs, String uri, String albumUri,
                    String coverUrl, String albumName) {
            this(title, artists, durationMs, uri, albumUri, coverUrl, albumName, "", "", "");
        }
        public Item(String title, String artists, long durationMs, String uri, String albumUri) {
            this(title, artists, durationMs, uri, albumUri, "", "", "", "", "");
        }
        public Item(String title, String artists, long durationMs, String uri) {
            this(title, artists, durationMs, uri, "", "", "", "", "", "");
        }
    }

    /** Результаты поиска Spotify: список найденных треков и сообщение об ошибке, если запрос не прошёл. */
    public record SearchResults(List<Item> items, String error) {}

    public record Snapshot(Status status, boolean playing, Track track, long progressMs, long fetchedAtMs,
                           String device, int volume, boolean shuffle, String repeat, String error) {
        static Snapshot of(Status s) {
            return new Snapshot(s, false, null, 0, System.currentTimeMillis(), "", 0, false, "off", "");
        }

        static Snapshot error(String m) {
            return new Snapshot(Status.ERROR, false, null, 0, System.currentTimeMillis(), "", 0, false, "off", m);
        }

        public long currentProgress() {
            if (track == null) return 0;
            long p = progressMs + (playing ? System.currentTimeMillis() - fetchedAtMs : 0);
            return Math.max(0, Math.min(p, track.durationMs()));
        }

        Snapshot withPlaying(boolean p) {
            return new Snapshot(status, p, track, currentProgress(), System.currentTimeMillis(), device, volume, shuffle, repeat, error);
        }

        Snapshot withProgress(long ms) {
            return new Snapshot(status, playing, track, ms, System.currentTimeMillis(), device, volume, shuffle, repeat, error);
        }

        Snapshot withVolume(int v) {
            return new Snapshot(status, playing, track, progressMs, fetchedAtMs, device, v, shuffle, repeat, error);
        }

        Snapshot withShuffle(boolean on) {
            return new Snapshot(status, playing, track, progressMs, fetchedAtMs, device, volume, on, repeat, error);
        }

        Snapshot withRepeat(String mode) {
            return new Snapshot(status, playing, track, progressMs, fetchedAtMs, device, volume, shuffle, mode, error);
        }
    }
 private final SpotifyApi spotifyApi;private final CacheManager cacheManager;private final ScheduledExecutorService exec;
 private final LyricsManager lyricsManager;private final ArtworkManager artworkManager;private final LibraryManager libraryManager;private final PlaybackController playbackController;
 public SpotifyClient(SpotifyAuth auth,CacheManager cacheManager){
  this.spotifyApi=new SpotifyApi(auth);this.cacheManager=cacheManager;this.exec=Executors.newScheduledThreadPool(4,task->{Thread t=new Thread(task,"spotifypanel");t.setDaemon(true);return t;});
  this.lyricsManager=new LyricsManager();this.artworkManager=new ArtworkManager(cacheManager);this.libraryManager=new LibraryManager(auth,spotifyApi,exec);
  this.playbackController=new PlaybackController(auth,spotifyApi,exec,libraryManager,lyricsManager);
  this.lyricsManager.setCurrentTrackChecker(playbackController::isLyricsTrackCurrent);this.libraryManager.setLikedQueueUpdater(playbackController::refreshActiveLikedQueue);
 }
 public void start(){playbackController.start();libraryManager.start();exec.scheduleWithFixedDelay(cacheManager::maintain,10,10,TimeUnit.MINUTES);}
 public void onPanelOpened(){libraryManager.onPanelOpened();}
 public void onLibrarySectionOpened(LibraryEntry entry){libraryManager.onLibrarySectionOpened(entry);}
 public void setVisibleSelection(LibraryEntry entry){libraryManager.setVisibleSelection(entry);}
 public Snapshot snapshot(){return playbackController.snapshot();}
 public String optimisticTrackUri(){return playbackController.optimisticTrackUri();}
 public Lyrics lyrics(){return lyricsManager.lyrics();}
 public void clearRamCaches(){artworkManager.clearRamCache();lyricsManager.clearRamCache();libraryManager.clearRamCaches();spotifyApi.clearLibraryCache();}
 public String ramCacheSummary(){return artworkManager.ramCacheSummary()+"; тексты: "+lyricsManager.cachedTrackCount()+"/"+lyricsManager.maxCachedTracks()+" треков ("+String.format(java.util.Locale.ROOT,"%.2f МБ",lyricsManager.cachedMegabytes())+" из 8 МБ); записи треков/списков: "+libraryManager.ramCacheSummary();}
 public List<Playlist> playlists(){return libraryManager.playlists();}public List<LibraryEntry> library(){return libraryManager.library();}
 public String playlistsError(){return libraryManager.playlistsError();}public String libraryError(){return libraryManager.libraryError();}
 public List<Item> items(String key){return libraryManager.items(key);}public List<Item> items(LibraryEntry entry){return libraryManager.items(entry);}
 public String itemError(String key){return libraryManager.itemError(key);}public String itemError(LibraryEntry entry){return libraryManager.itemError(entry);}
 public CompletableFuture<SearchResults> searchTracks(String query){return libraryManager.searchTracks(query);}
 public void reloadPlaylists(){libraryManager.reloadPlaylists();}public int playlistFails(){return libraryManager.playlistFails();}
 public void requestItems(String id,boolean force){libraryManager.requestItems(id,force);}public void requestItems(LibraryEntry entry,boolean force){libraryManager.requestItems(entry,force);}
 public void requestItemsAndThen(LibraryEntry entry,boolean force,Consumer<List<Item>> callback){libraryManager.requestItemsAndThen(entry,force,callback);}
 public void playLibraryEntry(LibraryEntry entry,Consumer<String> err){playbackController.playLibraryEntry(entry,err);}
 public void playLibraryItem(LibraryEntry entry,Item item,Consumer<String> err){playbackController.playLibraryItem(entry,item,err);}
 public void playSearchResult(Item item,Consumer<String> err){playbackController.playSearchResult(item,err);}
 public boolean isTrackLiked(Item item){return libraryManager.isTrackLiked(item);}
 public void setTrackSaved(Item item,boolean saved,Consumer<String> result){libraryManager.setTrackSaved(item,saved,result);}
 public void addToPlaylist(LibraryEntry playlist,Item item,Consumer<String> result){libraryManager.addToPlaylist(playlist,item,result);}
 public void addToQueue(Item item,Consumer<String> result){playbackController.addToQueue(item,result);}
 public int[] pixels(String url,int size){return artworkManager.pixels(url,size);}
 public List<String> drainCompletedCoverUrls(){return artworkManager.drainCompletedCoverUrls();}public int coverAccentColor(String url){return artworkManager.coverAccentColor(url);}
 public void togglePlay(Consumer<String> err){playbackController.togglePlay(err);}public void play(Consumer<String> err){playbackController.play(err);}
 public void pause(Consumer<String> err){playbackController.pause(err);}public void next(Consumer<String> err){playbackController.next(err);}
 public void previous(Consumer<String> err){playbackController.previous(err);}public void volume(int value,Consumer<String> err){playbackController.volume(value,err);}public void volume(int value,boolean flushNow,Consumer<String> err){playbackController.volume(value,flushNow,err);}
 public void seek(long value,Consumer<String> err){playbackController.seek(value,err);}public void shuffle(boolean on,Consumer<String> err){playbackController.shuffle(on,err);}
 public void repeat(String mode,Consumer<String> err){playbackController.repeat(mode,err);}
 public void playContext(String contextUri,String trackUri,Consumer<String> err){playbackController.playContext(contextUri,trackUri,err);}
 public void playUris(List<String> uris,Consumer<String> err){playbackController.playUris(uris,err);}
    public static String parseSpotifyId(String input, String type) {
        if (input == null || type == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:" + java.util.regex.Pattern.quote(type) + "[/:])([A-Za-z0-9]{10,40})").matcher(input.trim());
        return m.find() ? m.group(1) : null;
    }
    public static String parsePlaylistId(String input) { return parseSpotifyId(input, "playlist"); }
}
