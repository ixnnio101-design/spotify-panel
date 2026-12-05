package me.spotifypanel;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import static me.spotifypanel.SpotifyClient.*;
import static me.spotifypanel.SpotifyData.*;

/** Owns player polling, optimistic state, playback commands and the Liked Songs queue. */
public final class PlaybackController {
 private static final Logger LOG=LoggerFactory.getLogger("spotifypanel");
 private final SpotifyAuth auth;
 private final SpotifyApi spotifyApi;
 private final ScheduledExecutorService exec;
 private final LibraryManager libraryManager;
 private final LyricsManager lyricsManager;
 private final ExecutorService ctl=Executors.newSingleThreadExecutor(task->{Thread t=new Thread(task,"spotifypanel-ctl");t.setDaemon(true);return t;});
 private record LikedPlayback(List<Item> items,int index,long sessionId){}

    private final Object pollLock = new Object();
    // Serializes playback-intent changes with commits from /me/player responses.
    private final Object playbackStateLock = new Object();
    private final AtomicBoolean pollPending = new AtomicBoolean();
    // Track/collection clicks are debounced: rapid clicks collapse into the latest intent.
    private static final long PLAYBACK_DEBOUNCE_MS = 60;
    // Track selection is reconciled by URI confirmation, not by a fixed time delay.
    private final AtomicLong playbackIntentSequence = new AtomicLong();
    private final Object playbackScheduleLock = new Object();
    private ScheduledFuture<?> pendingPlaybackCommand;
    private final AtomicInteger pendingVolume = new AtomicInteger(-1);
    private final AtomicBoolean volumeFlushScheduled = new AtomicBoolean();
    private volatile long lastVolumeRequestAtMs;
    private static final long MIN_VOLUME_REQUEST_INTERVAL_MS = 120;
    /** До этого момента ответы опроса игнорируются: на экране то, что игрок только что нажал (без «отскока»). */
    private volatile long ignorePollUntil = 0;
    private volatile long lastLocalAt = 0;

    private volatile Snapshot snapshot = Snapshot.of(Status.LOGGED_OUT);

    // Liked Songs uses Spotify album-context playback for compatibility. Advance the
    // favorites queue before the album can continue, but never override a manual track
    // selection made directly in Spotify: verify the live player immediately first.
    private final Object likedAdvanceLock = new Object();
    private ScheduledFuture<?> likedAdvanceTask;
    private LikedPlayback scheduledLikedQueue;
    private String scheduledLikedUri = "";
    private long scheduledLikedAtMs;
    private static final long LIKED_ADVANCE_LEAD_MS = 450;
    private static final long LIKED_ADVANCE_RECHECK_MS = 1_200;
    // Optimistic UI target: highlight the last user-selected row immediately,
    // while waiting for Spotify to confirm the actual player state.
    private volatile String optimisticTrackUri = "";
    private volatile Track optimisticTrack;
    private volatile long optimisticTrackUntilMs = 0;
    private volatile long optimisticTrackSetAtMs = 0;

    public String optimisticTrackUri() {
        return System.currentTimeMillis() < optimisticTrackUntilMs ? optimisticTrackUri : "";
    }

    private boolean isAwaitingOptimisticTrack() {
        return !optimisticTrackUri.isEmpty()
                && System.currentTimeMillis() < optimisticTrackUntilMs;
    }

    private void setOptimisticTrack(Item item) {
        // Only track/episode rows identify a playable item. Artist rows contain album URIs,
        // whose now-playing item is the first track rather than the album itself.
        String uri = item == null ? "" : item.uri();
        boolean playableItem = uri.startsWith("spotify:track:") || uri.startsWith("spotify:episode:");
        optimisticTrackSetAtMs = System.currentTimeMillis();
        if (!playableItem) {
            clearOptimisticTrack();
            return;
        }
        Track selected = new Track(item.title(), item.artists(), item.coverUrl(),
                item.durationMs(), uri, item.albumName(), item.isrc());
        optimisticTrack = selected;
        optimisticTrackUri = uri;
        optimisticTrackUntilMs = optimisticTrackSetAtMs + 5_000L;

        // Start fetching as soon as the user selects a track instead of waiting for
        // the next /me/player poll to confirm the new URI. The optimistic selection
        // is used as a temporary validity guard until Spotify confirms playback.
        if (uri.startsWith("spotify:track:")) {
            requestLyricsForTrack(selected);
        } else {
            // Episodes do not have track lyrics; do not leave the previous song's
            // lyrics visible beside the newly selected episode.
            clearCurrentLyrics();
        }
    }

    private void clearOptimisticTrack() {
        Track pending = optimisticTrack;
        optimisticTrack = null;
        optimisticTrackUri = "";
        optimisticTrackUntilMs = 0L;
        if (pending != null && pending.uri().equals(lyricsRequestedUri)) {
            Track actual = snapshot.track();
            if (actual == null || !pending.uri().equals(actual.uri())) {
                // The optimistic play request failed or was abandoned. Cancel its
                // in-flight search without deleting any successfully cached lyrics.
                clearCurrentLyrics();
            }
        }
    }

    private void cancelLikedAdvanceTask() {
        synchronized (likedAdvanceLock) {
            cancelLikedAdvanceTaskLocked();
        }
    }

    private void cancelLikedAdvanceTaskLocked() {
        if (likedAdvanceTask != null) likedAdvanceTask.cancel(false);
        likedAdvanceTask = null;
        scheduledLikedQueue = null;
        scheduledLikedUri = "";
        scheduledLikedAtMs = 0;
    }

    private long endLikedSession() {
        long sessionId = likedSessionSequence.incrementAndGet();
        synchronized (likedAdvanceLock) {
            likedPlayback = null;
            cancelLikedAdvanceTaskLocked();
        }
        return sessionId;
    }

    private void endLikedSession(LikedPlayback expected) {
        synchronized (likedAdvanceLock) {
            if (expected == null || likedPlayback != expected) return;
            likedSessionSequence.incrementAndGet();
            likedPlayback = null;
            cancelLikedAdvanceTaskLocked();
        }
    }

    private boolean setLikedPlayback(LikedPlayback queue, long sessionId, long intentId) {
        synchronized (likedAdvanceLock) {
            if (sessionId != likedSessionSequence.get() || !isPlaybackIntentCurrent(intentId)) return false;
            likedPlayback = queue;
            cancelLikedAdvanceTaskLocked();
            return true;
        }
    }

    private boolean endLikedSession(long intentId) {
        synchronized (likedAdvanceLock) {
            if (!isPlaybackIntentCurrent(intentId)) return false;
            likedSessionSequence.incrementAndGet();
            likedPlayback = null;
            cancelLikedAdvanceTaskLocked();
            return true;
        }
    }

    /**
     * Schedule the next favorite slightly before the current album-context track ends.
     * The callback validates the live player state before issuing a new album-context
     * play command, so paused tracks and seeks do not advance the queue incorrectly.
     */
    private void scheduleLikedAdvance(Snapshot state) {
        LikedPlayback queue = likedPlayback;
        if (queue == null || queue.sessionId() != likedSessionSequence.get()
                || queue.items() == null || queue.items().isEmpty()
                || queue.index() < 0 || queue.index() >= queue.items().size()
                || state == null || state.status() != Status.ACTIVE || !state.playing()
                || state.track() == null || state.track().durationMs() <= 0
                || "track".equals(state.repeat())) {
            cancelLikedAdvanceTask();
            return;
        }

        String expectedUri = queue.items().get(queue.index()).uri();
        if (expectedUri == null || expectedUri.isEmpty() || !expectedUri.equals(state.track().uri())) {
            cancelLikedAdvanceTask();
            return;
        }

        long remainingMs = Math.max(0L, state.track().durationMs() - state.currentProgress());
        long delayMs = Math.max(75L, remainingMs - LIKED_ADVANCE_LEAD_MS);
        long fireAtMs = System.currentTimeMillis() + delayMs;

        synchronized (likedAdvanceLock) {
            if (likedPlayback != queue) return;
            if (scheduledLikedQueue == queue && expectedUri.equals(scheduledLikedUri)
                    && likedAdvanceTask != null && !likedAdvanceTask.isDone()
                    && Math.abs(fireAtMs - scheduledLikedAtMs) < 2_500L) {
                return;
            }
            cancelLikedAdvanceTaskLocked();
            scheduledLikedQueue = queue;
            scheduledLikedUri = expectedUri;
            scheduledLikedAtMs = fireAtMs;
            likedAdvanceTask = exec.schedule(() -> runLikedAdvance(queue, expectedUri),
                    delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void runLikedAdvance(LikedPlayback queue, String expectedUri) {
        synchronized (likedAdvanceLock) {
            if (scheduledLikedQueue != queue || !expectedUri.equals(scheduledLikedUri)) return;
            cancelLikedAdvanceTaskLocked();
        }
        if (likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;

        // The cached snapshot can be up to two seconds old. Query Spotify directly
        // before issuing an automatic command so a song manually started in Spotify
        // Desktop is never replaced by the old Liked Songs queue.
        try {
            HttpResponse<String> response = spotifyApi.send("GET", "/me/player", null);
            if (response.statusCode() == 204) {
                endLikedSession(queue);
                return;
            }
            if (response.statusCode() != 200) {
                // A rate limit or transient API failure must not trigger a blind play.
                if (response.statusCode() == 429) {
                    String message = spotifyApi.messageFor429(response.body());
                    synchronized (playbackStateLock) {
                        Snapshot current = snapshot;
                        if (current.status() == Status.ACTIVE) {
                            snapshot = new Snapshot(current.status(), current.playing(), current.track(),
                                    current.progressMs(), current.fetchedAtMs(), current.device(), current.volume(),
                                    current.shuffle(), current.repeat(), message);
                        } else {
                            snapshot = Snapshot.error(message);
                        }
                    }
                    SpotifyPanelMod.say(message);
                }
                endLikedSession(queue);
                return;
            }

            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonElement liveItem = root.get("item");
            if (liveItem == null || !liveItem.isJsonObject()) {
                endLikedSession(queue);
                return;
            }
            JsonObject track = liveItem.getAsJsonObject();
            String liveUri = str(track, "uri");
            String repeat = str(root, "repeat_state");
            if (repeat.isEmpty()) repeat = "off";
            if (!expectedUri.equals(liveUri)) {
                // A natural album-context transition can win the race against our
                // pre-end timer. Only recover when the previous snapshot proves that
                // the expected favorite had reached its end; otherwise this is an
                // external Spotify selection and the favorites queue must stand down.
                Snapshot previous = snapshot;
                if (wasAtNaturalTrackEnd(previous, expectedUri)) {
                    handleNaturalLikedTrackChange(queue, liveUri, repeat);
                } else {
                    endLikedSession(queue);
                }
                return;
            }
            if (!bool(root, "is_playing")) return;

            long duration = lng(track, "duration_ms");
            long progress = lng(root, "progress_ms");
            long remainingMs = Math.max(0L, duration - progress);
            if ("track".equals(repeat)) return;

            if (remainingMs > LIKED_ADVANCE_RECHECK_MS) {
                // For example, the user sought backwards after the timer was scheduled.
                String device = root.has("device") && root.get("device").isJsonObject()
                        ? str(root.getAsJsonObject("device"), "name") : "";
                int volume = root.has("device") && root.get("device").isJsonObject()
                        ? (int) lng(root.getAsJsonObject("device"), "volume_percent") : 0;
                Snapshot verified = new Snapshot(Status.ACTIVE, true,
                        new Track(str(track, "name"), artistsOf(track), "", duration, liveUri,
                                track.has("album") && track.get("album").isJsonObject()
                                        ? str(track.getAsJsonObject("album"), "name") : "",
                                isrcOf(track)),
                        progress, System.currentTimeMillis(), device, volume,
                        bool(root, "shuffle_state"), repeat, "");
                scheduleLikedAdvance(verified);
                return;
            }
            advanceLikedQueue(queue, repeat);
        } catch (Exception e) {
            // On network failure prefer ending this queue over risking an override of
            // a manual Spotify selection that the client could not verify.
            LOG.debug("Liked Songs auto-advance verification failed", e);
            endLikedSession(queue);
        }
    }

    /** True only when the previous favorite was effectively at its natural end. */
    private boolean wasAtNaturalTrackEnd(Snapshot previous, String expectedUri) {
        if (previous == null || !previous.playing() || previous.track() == null
                || previous.track().durationMs() <= 0 || expectedUri == null
                || !expectedUri.equals(previous.track().uri())) return false;
        // Polling runs every two seconds. A 2.5s window covers the last poll before
        // Spotify's own album-context transition without treating normal track picks
        // as end-of-track events in the usual case.
        return previous.currentProgress() >= Math.max(0L, previous.track().durationMs() - 2_500L);
    }

    /** Keep the favorites queue when Spotify naturally advances its album context. */
    private void handleNaturalLikedTrackChange(LikedPlayback queue, String liveUri, String repeat) {
        if (queue == null || likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;
        int nextIndex = queue.index() + 1;
        if (nextIndex < queue.items().size()) {
            String nextUri = queue.items().get(nextIndex).uri();
            if (nextUri != null && nextUri.equals(liveUri)) {
                // Spotify happened to choose exactly the next favorite. Adopt that
                // position instead of sending a redundant play command.
                synchronized (likedAdvanceLock) {
                    if (likedPlayback == queue && queue.sessionId() == likedSessionSequence.get()) {
                        likedPlayback = new LikedPlayback(queue.items(), nextIndex, queue.sessionId());
                        cancelLikedAdvanceTaskLocked();
                    }
                }
            } else {
                // Spotify continued to another album track; correct it to the next
                // favorite, but only because the previous favorite naturally ended.
                playLikedItem(queue, nextIndex, ignored -> {});
            }
        } else if ("context".equals(repeat)) {
            playLikedItem(queue, 0, ignored -> {});
        } else {
            pauseLikedQueue(queue, ignored -> {});
        }
    }

    /** Manual Spotify track changes end the temporary queue; natural endings do not. */
    private void releaseLikedQueueOnExternalTrackChange(Snapshot previous, Snapshot current) {
        LikedPlayback queue = likedPlayback;
        if (queue == null || queue.sessionId() != likedSessionSequence.get()
                || previous == null || current == null || previous.track() == null || current.track() == null
                || queue.index() < 0 || queue.index() >= queue.items().size()) return;

        String expectedUri = queue.items().get(queue.index()).uri();
        if (expectedUri.equals(current.track().uri())) return; // the panel's requested next favorite started
        if (System.currentTimeMillis() < optimisticTrackUntilMs
                && expectedUri.equals(optimisticTrackUri)) return; // our play command is still pending
        if (wasAtNaturalTrackEnd(previous, expectedUri)) {
            handleNaturalLikedTrackChange(queue, current.track().uri(), current.repeat());
            return;
        }
        endLikedSession(queue); // manual/external Spotify selection: relinquish control
    }

    private void pauseLikedQueue(LikedPlayback queue, Consumer<String> err) {
        long intentId;
        synchronized (likedAdvanceLock) {
            if (queue == null || likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;
            intentId = beginPlaybackIntent();
            cancelLikedAdvanceTaskLocked();
        }
        schedulePlaybackControl(intentId, "PUT", "/me/player/pause", null, err);
    }

    private void advanceLikedQueue(LikedPlayback queue, String repeat) {
        if (queue == null || likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()
                || queue.items().isEmpty()) return;
        if ("track".equals(repeat)) return;
        int nextIndex = queue.index() + 1;
        if (nextIndex < queue.items().size()) {
            playLikedItem(queue, nextIndex, ignored -> {});
        } else if ("context".equals(repeat)) {
            playLikedItem(queue, 0, ignored -> {});
        } else {
            // Do not let Spotify continue into the remainder of the current album
            // after the final saved track. Guard the pause like a track selection so
            // a newer user choice cannot be paused by a stale end-of-queue callback.
            pauseLikedQueue(queue, ignored -> {});
        }
    }



 public PlaybackController(SpotifyAuth auth,SpotifyApi spotifyApi,ScheduledExecutorService exec,LibraryManager libraryManager,LyricsManager lyricsManager){
  this.auth=auth;this.spotifyApi=spotifyApi;this.exec=exec;this.libraryManager=libraryManager;this.lyricsManager=lyricsManager;
 }
 public void start(){exec.scheduleWithFixedDelay(this::poll,1,2,TimeUnit.SECONDS);}
 boolean isLyricsTrackCurrent(String uri){
  Snapshot actual=snapshot;
  if(actual.track()!=null&&uri.equals(actual.track().uri()))return true;
  Track pending=optimisticTrack;
  return pending!=null&&uri.equals(pending.uri())&&System.currentTimeMillis()<optimisticTrackUntilMs;
 }

    public Snapshot snapshot() {
        Snapshot actual = snapshot;
        Track selected = optimisticTrack;
        long now = System.currentTimeMillis();
        if (selected == null || now >= optimisticTrackUntilMs
                || (actual.track() != null && selected.uri().equals(actual.track().uri()))) {
            return actual;
        }
        // Show the exact row the player was asked to start immediately. This prevents
        // the old cover/title from appearing beside newly playing audio while Spotify's
        // /me/player endpoint is still catching up. The authoritative snapshot is untouched.
        return new Snapshot(Status.ACTIVE, true, selected, 0L, optimisticTrackSetAtMs,
                actual.device(), actual.volume(), actual.shuffle(), actual.repeat(), "");
    }

    public String optimisticTrackUri() {
        return System.currentTimeMillis() < optimisticTrackUntilMs ? optimisticTrackUri : "";
    }

    private boolean isAwaitingOptimisticTrack() {
        return !optimisticTrackUri.isEmpty()
                && System.currentTimeMillis() < optimisticTrackUntilMs;
    }

    private void setOptimisticTrack(Item item) {
        // Only track/episode rows identify a playable item. Artist rows contain album URIs,
        // whose now-playing item is the first track rather than the album itself.
        String uri = item == null ? "" : item.uri();
        boolean playableItem = uri.startsWith("spotify:track:") || uri.startsWith("spotify:episode:");
        optimisticTrackSetAtMs = System.currentTimeMillis();
        if (!playableItem) {
            clearOptimisticTrack();
            return;
        }
        Track selected = new Track(item.title(), item.artists(), item.coverUrl(),
                item.durationMs(), uri, item.albumName(), item.isrc());
        optimisticTrack = selected;
        optimisticTrackUri = uri;
        optimisticTrackUntilMs = optimisticTrackSetAtMs + 5_000L;

        // Start fetching as soon as the user selects a track instead of waiting for
        // the next /me/player poll to confirm the new URI. The optimistic selection
        // is used as a temporary validity guard until Spotify confirms playback.
        if (uri.startsWith("spotify:track:")) {
            lyricsManager.requestForTrack(selected);
        } else {
            // Episodes do not have track lyrics; do not leave the previous song's
            // lyrics visible beside the newly selected episode.
            lyricsManager.clearCurrentLyrics();
        }
    }

    private void clearOptimisticTrack() {
        Track pending = optimisticTrack;
        optimisticTrack = null;
        optimisticTrackUri = "";
        optimisticTrackUntilMs = 0L;
        if (pending != null && pending.uri().equals(lyricsManager.requestedUri())) {
            Track actual = snapshot.track();
            if (actual == null || !pending.uri().equals(actual.uri())) {
                // The optimistic play request failed or was abandoned. Cancel its
                // in-flight search without deleting any successfully cached lyrics.
                lyricsManager.clearCurrentLyrics();
            }
        }
    }

    private void cancelLikedAdvanceTask() {
        synchronized (likedAdvanceLock) {
            cancelLikedAdvanceTaskLocked();
        }
    }

    private void cancelLikedAdvanceTaskLocked() {
        if (likedAdvanceTask != null) likedAdvanceTask.cancel(false);
        likedAdvanceTask = null;
        scheduledLikedQueue = null;
        scheduledLikedUri = "";
        scheduledLikedAtMs = 0;
    }

    private long endLikedSession() {
        long sessionId = likedSessionSequence.incrementAndGet();
        synchronized (likedAdvanceLock) {
            likedPlayback = null;
            cancelLikedAdvanceTaskLocked();
        }
        return sessionId;
    }

    private void endLikedSession(LikedPlayback expected) {
        synchronized (likedAdvanceLock) {
            if (expected == null || likedPlayback != expected) return;
            likedSessionSequence.incrementAndGet();
            likedPlayback = null;
            cancelLikedAdvanceTaskLocked();
        }
    }

    private boolean setLikedPlayback(LikedPlayback queue, long sessionId, long intentId) {
        synchronized (likedAdvanceLock) {
            if (sessionId != likedSessionSequence.get() || !isPlaybackIntentCurrent(intentId)) return false;
            likedPlayback = queue;
            cancelLikedAdvanceTaskLocked();
            return true;
        }
    }

    private boolean endLikedSession(long intentId) {
        synchronized (likedAdvanceLock) {
            if (!isPlaybackIntentCurrent(intentId)) return false;
            likedSessionSequence.incrementAndGet();
            likedPlayback = null;
            cancelLikedAdvanceTaskLocked();
            return true;
        }
    }

    /**
     * Schedule the next favorite slightly before the current album-context track ends.
     * The callback validates the live player state before issuing a new album-context
     * play command, so paused tracks and seeks do not advance the queue incorrectly.
     */
    private void scheduleLikedAdvance(Snapshot state) {
        LikedPlayback queue = likedPlayback;
        if (queue == null || queue.sessionId() != likedSessionSequence.get()
                || queue.items() == null || queue.items().isEmpty()
                || queue.index() < 0 || queue.index() >= queue.items().size()
                || state == null || state.status() != Status.ACTIVE || !state.playing()
                || state.track() == null || state.track().durationMs() <= 0
                || "track".equals(state.repeat())) {
            cancelLikedAdvanceTask();
            return;
        }

        String expectedUri = queue.items().get(queue.index()).uri();
        if (expectedUri == null || expectedUri.isEmpty() || !expectedUri.equals(state.track().uri())) {
            cancelLikedAdvanceTask();
            return;
        }

        long remainingMs = Math.max(0L, state.track().durationMs() - state.currentProgress());
        long delayMs = Math.max(75L, remainingMs - LIKED_ADVANCE_LEAD_MS);
        long fireAtMs = System.currentTimeMillis() + delayMs;

        synchronized (likedAdvanceLock) {
            if (likedPlayback != queue) return;
            if (scheduledLikedQueue == queue && expectedUri.equals(scheduledLikedUri)
                    && likedAdvanceTask != null && !likedAdvanceTask.isDone()
                    && Math.abs(fireAtMs - scheduledLikedAtMs) < 2_500L) {
                return;
            }
            cancelLikedAdvanceTaskLocked();
            scheduledLikedQueue = queue;
            scheduledLikedUri = expectedUri;
            scheduledLikedAtMs = fireAtMs;
            likedAdvanceTask = exec.schedule(() -> runLikedAdvance(queue, expectedUri),
                    delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void runLikedAdvance(LikedPlayback queue, String expectedUri) {
        synchronized (likedAdvanceLock) {
            if (scheduledLikedQueue != queue || !expectedUri.equals(scheduledLikedUri)) return;
            cancelLikedAdvanceTaskLocked();
        }
        if (likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;

        // The cached snapshot can be up to two seconds old. Query Spotify directly
        // before issuing an automatic command so a song manually started in Spotify
        // Desktop is never replaced by the old Liked Songs queue.
        try {
            HttpResponse<String> response = spotifyApi.send("GET", "/me/player", null);
            if (response.statusCode() == 204) {
                endLikedSession(queue);
                return;
            }
            if (response.statusCode() != 200) {
                // A rate limit or transient API failure must not trigger a blind play.
                if (response.statusCode() == 429) {
                    String message = spotifyApi.messageFor429(response.body());
                    synchronized (playbackStateLock) {
                        Snapshot current = snapshot;
                        if (current.status() == Status.ACTIVE) {
                            snapshot = new Snapshot(current.status(), current.playing(), current.track(),
                                    current.progressMs(), current.fetchedAtMs(), current.device(), current.volume(),
                                    current.shuffle(), current.repeat(), message);
                        } else {
                            snapshot = Snapshot.error(message);
                        }
                    }
                    SpotifyPanelMod.say(message);
                }
                endLikedSession(queue);
                return;
            }

            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonElement liveItem = root.get("item");
            if (liveItem == null || !liveItem.isJsonObject()) {
                endLikedSession(queue);
                return;
            }
            JsonObject track = liveItem.getAsJsonObject();
            String liveUri = str(track, "uri");
            String repeat = str(root, "repeat_state");
            if (repeat.isEmpty()) repeat = "off";
            if (!expectedUri.equals(liveUri)) {
                // A natural album-context transition can win the race against our
                // pre-end timer. Only recover when the previous snapshot proves that
                // the expected favorite had reached its end; otherwise this is an
                // external Spotify selection and the favorites queue must stand down.
                Snapshot previous = snapshot;
                if (wasAtNaturalTrackEnd(previous, expectedUri)) {
                    handleNaturalLikedTrackChange(queue, liveUri, repeat);
                } else {
                    endLikedSession(queue);
                }
                return;
            }
            if (!bool(root, "is_playing")) return;

            long duration = lng(track, "duration_ms");
            long progress = lng(root, "progress_ms");
            long remainingMs = Math.max(0L, duration - progress);
            if ("track".equals(repeat)) return;

            if (remainingMs > LIKED_ADVANCE_RECHECK_MS) {
                // For example, the user sought backwards after the timer was scheduled.
                String device = root.has("device") && root.get("device").isJsonObject()
                        ? str(root.getAsJsonObject("device"), "name") : "";
                int volume = root.has("device") && root.get("device").isJsonObject()
                        ? (int) lng(root.getAsJsonObject("device"), "volume_percent") : 0;
                Snapshot verified = new Snapshot(Status.ACTIVE, true,
                        new Track(str(track, "name"), artistsOf(track), "", duration, liveUri,
                                track.has("album") && track.get("album").isJsonObject()
                                        ? str(track.getAsJsonObject("album"), "name") : "",
                                isrcOf(track)),
                        progress, System.currentTimeMillis(), device, volume,
                        bool(root, "shuffle_state"), repeat, "");
                scheduleLikedAdvance(verified);
                return;
            }
            advanceLikedQueue(queue, repeat);
        } catch (Exception e) {
            // On network failure prefer ending this queue over risking an override of
            // a manual Spotify selection that the client could not verify.
            LOG.debug("Liked Songs auto-advance verification failed", e);
            endLikedSession(queue);
        }
    }

    /** True only when the previous favorite was effectively at its natural end. */
    private boolean wasAtNaturalTrackEnd(Snapshot previous, String expectedUri) {
        if (previous == null || !previous.playing() || previous.track() == null
                || previous.track().durationMs() <= 0 || expectedUri == null
                || !expectedUri.equals(previous.track().uri())) return false;
        // Polling runs every two seconds. A 2.5s window covers the last poll before
        // Spotify's own album-context transition without treating normal track picks
        // as end-of-track events in the usual case.
        return previous.currentProgress() >= Math.max(0L, previous.track().durationMs() - 2_500L);
    }

    /** Keep the favorites queue when Spotify naturally advances its album context. */
    private void handleNaturalLikedTrackChange(LikedPlayback queue, String liveUri, String repeat) {
        if (queue == null || likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;
        int nextIndex = queue.index() + 1;
        if (nextIndex < queue.items().size()) {
            String nextUri = queue.items().get(nextIndex).uri();
            if (nextUri != null && nextUri.equals(liveUri)) {
                // Spotify happened to choose exactly the next favorite. Adopt that
                // position instead of sending a redundant play command.
                synchronized (likedAdvanceLock) {
                    if (likedPlayback == queue && queue.sessionId() == likedSessionSequence.get()) {
                        likedPlayback = new LikedPlayback(queue.items(), nextIndex, queue.sessionId());
                        cancelLikedAdvanceTaskLocked();
                    }
                }
            } else {
                // Spotify continued to another album track; correct it to the next
                // favorite, but only because the previous favorite naturally ended.
                playLikedItem(queue, nextIndex, ignored -> {});
            }
        } else if ("context".equals(repeat)) {
            playLikedItem(queue, 0, ignored -> {});
        } else {
            pauseLikedQueue(queue, ignored -> {});
        }
    }

    /** Manual Spotify track changes end the temporary queue; natural endings do not. */
    private void releaseLikedQueueOnExternalTrackChange(Snapshot previous, Snapshot current) {
        LikedPlayback queue = likedPlayback;
        if (queue == null || queue.sessionId() != likedSessionSequence.get()
                || previous == null || current == null || previous.track() == null || current.track() == null
                || queue.index() < 0 || queue.index() >= queue.items().size()) return;

        String expectedUri = queue.items().get(queue.index()).uri();
        if (expectedUri.equals(current.track().uri())) return; // the panel's requested next favorite started
        if (System.currentTimeMillis() < optimisticTrackUntilMs
                && expectedUri.equals(optimisticTrackUri)) return; // our play command is still pending
        if (wasAtNaturalTrackEnd(previous, expectedUri)) {
            handleNaturalLikedTrackChange(queue, current.track().uri(), current.repeat());
            return;
        }
        endLikedSession(queue); // manual/external Spotify selection: relinquish control
    }

    private void pauseLikedQueue(LikedPlayback queue, Consumer<String> err) {
        long intentId;
        synchronized (likedAdvanceLock) {
            if (queue == null || likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;
            intentId = beginPlaybackIntent();
            cancelLikedAdvanceTaskLocked();
        }
        schedulePlaybackControl(intentId, "PUT", "/me/player/pause", null, err);
    }

    private void advanceLikedQueue(LikedPlayback queue, String repeat) {
        if (queue == null || likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()
                || queue.items().isEmpty()) return;
        if ("track".equals(repeat)) return;
        int nextIndex = queue.index() + 1;
        if (nextIndex < queue.items().size()) {
            playLikedItem(queue, nextIndex, ignored -> {});
        } else if ("context".equals(repeat)) {
            playLikedItem(queue, 0, ignored -> {});
        } else {
            // Do not let Spotify continue into the remainder of the current album
            // after the final saved track. Guard the pause like a track selection so
            // a newer user choice cannot be paused by a stale end-of-queue callback.
            pauseLikedQueue(queue, ignored -> {});
        }
    }



    private void poll() {
        synchronized (pollLock) {
            pollInner();
        }
    }

    private void pollInner() {
        // A poll started before/during a track-selection burst must not overwrite newer state.
        long playbackIntentAtStart = playbackIntentSequence.get();
        try {
            if (auth.clientId().isEmpty()) {
                snapshot = Snapshot.of(Status.NO_CLIENT_ID);
                lyricsManager.clearCurrentLyrics();
                return;
            }
            if (!auth.isLoggedIn()) {
                snapshot = Snapshot.of(Status.LOGGED_OUT);
                lyricsManager.clearCurrentLyrics();
                return;
            }

            long now = System.currentTimeMillis();
            long cooldownRemaining = spotifyApi.cooldownRemainingMs(now);
            if (cooldownRemaining > 0) {
                // Keep the last known playback card visible while every Spotify API request is paused.
                String cooldownMessage = spotifyApi.cooldownMessage(now);
                Snapshot current = snapshot;
                if (current.status() == Status.ACTIVE) {
                    snapshot = new Snapshot(current.status(), current.playing(), current.track(),
                            current.progressMs(), current.fetchedAtMs(), current.device(), current.volume(),
                            current.shuffle(), current.repeat(), cooldownMessage);
                } else {
                    snapshot = Snapshot.error(cooldownMessage);
                }
                return;
            }
            libraryManager.refreshIfDue(now);

            long started = System.currentTimeMillis();
            HttpResponse<String> r = spotifyApi.send("GET", "/me/player", null);
            int sc = r.statusCode();
            boolean awaitingSelectedTrack = isAwaitingOptimisticTrack();
            if ((sc == 200 || sc == 204)
                    && (started < lastLocalAt
                    || (!awaitingSelectedTrack && System.currentTimeMillis() < ignorePollUntil))) {
                return; // ответ начался до локального действия или относится к его старому состоянию
            }
            if (sc == 204) {
                // Spotify can briefly report no active item while switching context.
                // Do not replace the selected track card until Spotify confirms a URI.
                if (awaitingSelectedTrack) return;
                synchronized (playbackStateLock) {
                    if (playbackIntentAtStart != playbackIntentSequence.get()) return;
                    snapshot = Snapshot.of(Status.IDLE);
                }
                lyricsManager.clearCurrentLyrics();
                endLikedSession();
            } else if (sc == 401) {
                synchronized (playbackStateLock) {
                    if (playbackIntentAtStart != playbackIntentSequence.get()) return;
                    auth.invalidate();
                    snapshot = Snapshot.of(Status.LOGGED_OUT);
                }
                lyricsManager.clearCurrentLyrics();
            } else if (sc == 429) {
                if (playbackIntentAtStart != playbackIntentSequence.get()) return;
                String message = spotifyApi.messageFor429(r.body());
                synchronized (playbackStateLock) {
                    Snapshot current = snapshot;
                    if (current.status() == Status.ACTIVE) {
                        snapshot = new Snapshot(current.status(), current.playing(), current.track(),
                                current.progressMs(), current.fetchedAtMs(), current.device(), current.volume(),
                                current.shuffle(), current.repeat(), message);
                    } else {
                        snapshot = Snapshot.error(message);
                    }
                }
            } else if (sc != 200) {
                synchronized (playbackStateLock) {
                    if (playbackIntentAtStart != playbackIntentSequence.get()) return;
                    snapshot = Snapshot.error("HTTP " + sc);
                }
            } else {
                parse(r.body(), playbackIntentAtStart);
            }
        } catch (Exception e) {
            synchronized (playbackStateLock) {
                // A failed old poll must not replace the state produced by a newer click.
                if (playbackIntentAtStart != playbackIntentSequence.get()) return;
                if (!auth.isLoggedIn()) {
                    snapshot = Snapshot.of(Status.LOGGED_OUT);
                } else if (spotifyApi.cooldownRemainingMs(System.currentTimeMillis()) > 0) {
                    Snapshot current = snapshot;
                    String message = spotifyApi.cooldownMessage(System.currentTimeMillis());
                    if (current.status() == Status.ACTIVE) {
                        snapshot = new Snapshot(current.status(), current.playing(), current.track(),
                                current.progressMs(), current.fetchedAtMs(), current.device(), current.volume(),
                                current.shuffle(), current.repeat(), message);
                    } else {
                        snapshot = Snapshot.error(message);
                    }
                } else {
                    snapshot = Snapshot.error(SpotifyData.errText(e));
                }
            }
            if (!auth.isLoggedIn()) lyricsManager.clearCurrentLyrics();
        }
    }

    private void parse(String body, long expectedPlaybackIntent) {
        JsonObject o = JsonParser.parseString(body).getAsJsonObject();
        JsonElement itemEl = o.get("item");
        if (itemEl == null || itemEl.isJsonNull()) {
            synchronized (playbackStateLock) {
                if (expectedPlaybackIntent != playbackIntentSequence.get()) return;
                snapshot = Snapshot.of(Status.IDLE);
            }
            lyricsManager.clearCurrentLyrics();
            endLikedSession();
            return;
        }
        JsonObject item = itemEl.getAsJsonObject();

        String title = str(item, "name");
        long duration = lng(item, "duration_ms");
        String uri = str(item, "uri");
        String artists = artistsOf(item);
        String albumName = item.has("album") && item.get("album").isJsonObject()
                ? str(item.getAsJsonObject("album"), "name") : "";

        String cover = "";
        JsonObject imgHolder = item.has("album") && item.get("album").isJsonObject() ? item.getAsJsonObject("album")
                : item.has("images") ? item : null;
        if (imgHolder != null) cover = bestImage(imgHolder);

        String device = "";
        int volume = 0;
        if (o.has("device") && o.get("device").isJsonObject()) {
            JsonObject d = o.getAsJsonObject("device");
            device = str(d, "name");
            volume = (int) lng(d, "volume_percent");
        }

        boolean playing = bool(o, "is_playing");
        boolean shuffle = bool(o, "shuffle_state");
        String repeat = str(o, "repeat_state");
        if (repeat.isEmpty()) repeat = "off";

        Track currentTrack = new Track(title, artists, cover, duration, uri, albumName, isrcOf(item));
        Snapshot current;
        Snapshot prev;
        synchronized (playbackStateLock) {
            // A newer click may arrive while this JSON is being decoded. Never let this
            // older response commit after that newer playback intent.
            if (expectedPlaybackIntent != playbackIntentSequence.get()) return;
            // No fixed transition delay: accept the new track immediately when its URI
            // matches the latest selection, but reject stale Spotify snapshots until then.
            String expectedUri = optimisticTrackUri;
            if (System.currentTimeMillis() < optimisticTrackUntilMs
                    && !expectedUri.isEmpty() && !expectedUri.equals(uri)) {
                return;
            }
            // Smooth the playhead only when the confirmed URI is unchanged.
            long prog = lng(o, "progress_ms");
            prev = snapshot;
            if (prev.status() == Status.ACTIVE && prev.playing() && playing && prev.track() != null
                    && !uri.isEmpty() && uri.equals(prev.track().uri())) {
                long predicted = prev.currentProgress();
                long diff = prog - predicted;
                if (Math.abs(diff) < 2500) prog = predicted + diff / 3;
            }
            current = new Snapshot(Status.ACTIVE, playing, currentTrack,
                    prog, System.currentTimeMillis(), device, volume, shuffle, repeat, "");
            snapshot = current;
            String previousUri = prev.track() == null ? "" : prev.track().uri();
            if (!uri.equals(previousUri)) {
                lyricsManager.requestForTrack(currentTrack);
            } else if (!prev.playing() && playing && uri.equals(lyricsManager.requestedUri())
                    && (lyricsManager.lyrics().status() == LyricsStatus.ERROR || lyricsManager.lyrics().status() == LyricsStatus.NOT_FOUND)) {
                // If the user resumes the same track after a final failed lookup, retry
                // once more instead of requiring a track switch to trigger another search.
                lyricsManager.retryOnResume(currentTrack);
            }
        }
        releaseLikedQueueOnExternalTrackChange(prev, current);
        scheduleLikedAdvance(current);
        String optimisticUri = optimisticTrackUri;
        if (!optimisticUri.isEmpty()) {
            if (optimisticUri.equals(uri)
                    || System.currentTimeMillis() - optimisticTrackSetAtMs >= 5_000L) {
                clearOptimisticTrack();
            }
        }
    }



    void refreshActiveLikedQueue(List<Item> refreshedItems) {
        LikedPlayback previous = likedPlayback;
        if (previous == null || previous.sessionId() != likedSessionSequence.get()
                || previous.index() < 0 || previous.index() >= previous.items().size()) return;
        Item active = previous.items().get(previous.index());
        String activeUri = active == null ? "" : active.uri();
        if (activeUri.isEmpty()) return;

        int newIndex = -1;
        for (int i = 0; i < refreshedItems.size(); i++) {
            if (activeUri.equals(refreshedItems.get(i).uri())) { newIndex = i; break; }
        }
        List<Item> queueItems = new ArrayList<>(refreshedItems);
        if (newIndex < 0) {
            // Keep a song that is already playing until it ends even if it was just unliked.
            newIndex = Math.max(0, Math.min(previous.index(), queueItems.size()));
            queueItems.add(newIndex, active);
        }
        LikedPlayback replacement = new LikedPlayback(List.copyOf(queueItems), newIndex, previous.sessionId());
        synchronized (likedAdvanceLock) {
            if (likedPlayback == previous && previous.sessionId() == likedSessionSequence.get()) {
                likedPlayback = replacement;
                cancelLikedAdvanceTaskLocked(); // the next poll reschedules against the new list
            }
        }
    }

    public void playLibraryEntry(LibraryEntry entry, Consumer<String> err) {
        if (entry == null) return;
        // End the old queue before allocating a new playback intent, so an auto-advance
        // callback cannot win a race and invalidate this user's library selection.
        endLikedSession();
        long intentId = beginPlaybackIntent();

        if ("artist".equals(entry.kind())) {
            libraryManager.requestItems(entry, false); // список альбомов нужен для отображения раздела
            if (entry.uri() != null && !entry.uri().isEmpty()) {
                schedulePlaybackControl(intentId, "PUT", "/me/player/play",
                        contextBody(entry.uri(), ""), err);
            } else if (isPlaybackIntentCurrent(intentId)) {
                err.accept("Не удалось определить исполнителя для воспроизведения.");
            }
            return;
        }

        switch (entry.kind()) {
            case "playlist", "album" -> libraryManager.requestItemsAndThen(entry, false, loaded -> {
                if (!isPlaybackIntentCurrent(intentId)) return;
                if (loaded != null && !loaded.isEmpty()) {
                    playLibraryItem(entry, loaded.get(0), err, intentId);
                } else if (entry.uri() != null && !entry.uri().isEmpty()) {
                    // The collection context can still play if reading its visible list failed.
                    schedulePlaybackControl(intentId, "PUT", "/me/player/play",
                            contextBody(entry.uri(), ""), err);
                } else {
                    err.accept("Не удалось загрузить содержимое этого раздела Spotify.");
                }
            });
            case "saved_tracks", "saved_episodes", "show", "audiobook" ->
                    libraryManager.requestItemsAndThen(entry, false, loaded -> {
                        if (!isPlaybackIntentCurrent(intentId)) return;
                        if (loaded == null) {
                            String detail = libraryManager.itemError(entry);
                            err.accept(detail.isEmpty()
                                    ? "Не удалось загрузить содержимое этого раздела Spotify." : detail);
                        } else if (loaded.isEmpty()) {
                            err.accept("В этом разделе пока нет доступных для воспроизведения элементов.");
                        } else {
                            playLibraryItem(entry, loaded.get(0), err, intentId);
                        }
                    });
            default -> {
                if (entry.uri() != null && !entry.uri().isEmpty()) {
                    schedulePlaybackControl(intentId, "PUT", "/me/player/play",
                            contextBody(entry.uri(), ""), err);
                } else if (isPlaybackIntentCurrent(intentId)) {
                    err.accept("У этого раздела нет адреса воспроизведения Spotify.");
                }
            }
        }
    }

    public void playLibraryItem(LibraryEntry entry, Item item, Consumer<String> err) {
        if (entry == null || item == null || item.uri().isEmpty()) return;
        endLikedSession();
        playLibraryItem(entry, item, err, beginPlaybackIntent());
    }

    /** Запускает трек, найденный поиском, через контекст его альбома, когда URI альбома доступен. */
    public void playSearchResult(Item item, Consumer<String> err) {
        if (item == null || item.uri() == null || item.uri().isEmpty()) return;
        endLikedSession();
        long intentId = beginPlaybackIntent();
        setOptimisticTrack(item);
        playTrackFromAlbum(item, err, intentId);
    }

    private void playLibraryItem(LibraryEntry entry, Item item, Consumer<String> err, long intentId) {
        if (!isPlaybackIntentCurrent(intentId) || entry == null || item == null || item.uri().isEmpty()) return;
        setOptimisticTrack(item);

        if ("saved_tracks".equals(entry.kind())) {
            List<Item> saved = libraryManager.items(entry);
            int selectedIndex = -1;
            if (saved != null) {
                for (int i = 0; i < saved.size(); i++) {
                    if (item.uri().equals(saved.get(i).uri())) {
                        selectedIndex = i;
                        break;
                    }
                }
            }
            long sessionId = likedSessionSequence.get();
            if (!setLikedPlayback(saved != null && selectedIndex >= 0
                    ? new LikedPlayback(List.copyOf(saved), selectedIndex, sessionId) : null, sessionId, intentId)) return;
            playTrackFromAlbum(item, err, intentId);
            return;
        }

        if (!endLikedSession(intentId)) return;
        switch (entry.kind()) {
            case "playlist", "album" -> playContextInternal(entry.uri(), item.uri(), err, intentId);
            case "artist" -> schedulePlaybackControl(intentId, "PUT", "/me/player/play",
                    contextBody(item.uri(), ""), err); // artist row is one of that artist's albums
            default -> playUris(List.of(item.uri()), err, intentId);
        }
    }

    private void playLikedItem(LikedPlayback queue, int index, Consumer<String> err) {
        if (queue == null || queue.items() == null || index < 0 || index >= queue.items().size()) return;
        Item item = queue.items().get(index);
        long intentId;
        synchronized (likedAdvanceLock) {
            // Claim this transition only while the same Liked Songs session is still active.
            // A newer library/search selection ends the session first, so a stale timer cannot
            // allocate a newer playback intent and override that user's selection.
            if (likedPlayback != queue || queue.sessionId() != likedSessionSequence.get()) return;
            intentId = beginPlaybackIntent();
            likedPlayback = new LikedPlayback(queue.items(), index, queue.sessionId());
            cancelLikedAdvanceTaskLocked();
        }
        setOptimisticTrack(item);
        playTrackFromAlbum(item, err, intentId);
    }

    private void playTrackFromAlbum(Item item, Consumer<String> err, long intentId) {
        if (!isPlaybackIntentCurrent(intentId) || item == null || item.uri().isEmpty()) return;
        if (item.albumUri() != null && !item.albumUri().isEmpty()) {
            playContextInternal(item.albumUri(), item.uri(), err, intentId);
        } else {
            // Fallback for an incomplete API response. Most track objects include album.uri.
            playUris(List.of(item.uri()), err, intentId);
        }
    }



    private void local(UnaryOperator<Snapshot> f, long ignoreMs) {
        Snapshot s = snapshot;
        if (s.status() != Status.ACTIVE) return;
        long now = System.currentTimeMillis();
        snapshot = f.apply(s);
        lastLocalAt = now;
        ignorePollUntil = now + ignoreMs;
    }

    public void togglePlay(Consumer<String> err) {
        boolean was = snapshot.playing();
        local(s -> s.withPlaying(!was), 1500);
        if (was) pause(err); else play(err);
    }

    public void play(Consumer<String> err) { control("PUT", "/me/player/play", null, err); }

    public void pause(Consumer<String> err) { control("PUT", "/me/player/pause", null, err); }

    public void next(Consumer<String> err) {
        LikedPlayback queue = likedPlayback;
        if (queue == null || queue.items().isEmpty()) {
            control("POST", "/me/player/next", null, err);
            return;
        }
        if ("track".equals(snapshot.repeat())) {
            playLikedItem(queue, queue.index(), err);
        } else if (queue.index() + 1 < queue.items().size()) {
            playLikedItem(queue, queue.index() + 1, err);
        } else if ("context".equals(snapshot.repeat())) {
            playLikedItem(queue, 0, err);
        } else {
            // Keep the Liked Songs session active, so repeated presses cannot fall
            // through to the current album and unexpectedly leave the collection.
            pauseLikedQueue(queue, err);
            err.accept("Это последний трек в «Любимых треках».");
        }
    }

    public void previous(Consumer<String> err) {
        LikedPlayback queue = likedPlayback;
        if (queue == null || queue.items().isEmpty()) {
            control("POST", "/me/player/previous", null, err);
            return;
        }
        if ("track".equals(snapshot.repeat()) || snapshot.currentProgress() > 3_000) {
            playLikedItem(queue, queue.index(), err);
        } else if (queue.index() > 0) {
            playLikedItem(queue, queue.index() - 1, err);
        } else if ("context".equals(snapshot.repeat())) {
            playLikedItem(queue, queue.items().size() - 1, err);
        } else {
            playLikedItem(queue, 0, err);
        }
    }

    /** Update the slider immediately and send only the latest requested volume to Spotify. */
    public void volume(int percent, Consumer<String> err) {
        int v = Math.max(0, Math.min(100, percent));
        local(s -> s.withVolume(v), 650);
        pendingVolume.set(v);
        scheduleVolumeFlush(err);
    }

    private void scheduleVolumeFlush(Consumer<String> err) {
        if (!volumeFlushScheduled.compareAndSet(false, true)) return;
        long elapsed = System.currentTimeMillis() - lastVolumeRequestAtMs;
        long delay = Math.max(0, MIN_VOLUME_REQUEST_INTERVAL_MS - elapsed);
        exec.schedule(() -> ctl.submit(() -> flushPendingVolume(err)), delay, TimeUnit.MILLISECONDS);
    }

    private void flushPendingVolume(Consumer<String> err) {
        try {
            int requested = pendingVolume.getAndSet(-1);
            if (requested >= 0) {
                lastVolumeRequestAtMs = System.currentTimeMillis();
                // Direct target volume: no artificial multi-request fade/ramp.
                doControl("PUT", "/me/player/volume?volume_percent=" + requested, null, err);
            }
        } finally {
            volumeFlushScheduled.set(false);
            if (pendingVolume.get() >= 0) scheduleVolumeFlush(err);
        }
    }

    public void seek(long ms, Consumer<String> err) {
        Snapshot current = snapshot;
        long max = current.track() == null ? Long.MAX_VALUE : Math.max(0L, current.track().durationMs());
        long v = Math.max(0L, Math.min(max, ms));
        local(s -> s.withProgress(v), 1800);
        control("PUT", "/me/player/seek?position_ms=" + v, null, err);
    }

    public void shuffle(boolean on, Consumer<String> err) {
        local(s -> s.withShuffle(on), 1500);
        control("PUT", "/me/player/shuffle?state=" + on, null, err);
    }

    public void repeat(String mode, Consumer<String> err) {
        local(s -> s.withRepeat(mode), 1500);
        control("PUT", "/me/player/repeat?state=" + mode, null, err);
    }

    /** Играть плейлист/альбом/исполнителя; внешний запуск завершает навигацию по избранному. */
    public void playContext(String contextUri, String trackUri, Consumer<String> err) {
        endLikedSession();
        long intentId = beginPlaybackIntent();
        playContextInternal(contextUri, trackUri, err, intentId);
    }

    /** Внутренний запрос контекста, который не сбрасывает навигацию по «Любимым трекам». */
    private void playContextInternal(String contextUri, String trackUri, Consumer<String> err, long intentId) {
        schedulePlaybackControl(intentId, "PUT", "/me/player/play", contextBody(contextUri, trackUri), err);
    }

    private String contextBody(String contextUri, String trackUri) {
        JsonObject body = new JsonObject();
        body.addProperty("context_uri", contextUri);
        if (trackUri != null && !trackUri.isEmpty()) {
            JsonObject off = new JsonObject();
            off.addProperty("uri", trackUri);
            body.add("offset", off);
        }
        return body.toString();
    }

    /** Запускает отдельные сохранённые треки/эпизоды через список URI (Spotify принимает до 100 URI). */
    public void playUris(List<String> uris, Consumer<String> err) {
        playUris(uris, err, beginPlaybackIntent());
    }

    private void playUris(List<String> uris, Consumer<String> err, long intentId) {
        JsonArray array = new JsonArray();
        if (uris != null) for (String uri : uris) if (uri != null && !uri.isEmpty() && array.size() < 100) array.add(uri);
        if (array.isEmpty()) {
            if (isPlaybackIntentCurrent(intentId)) err.accept("Нет доступных элементов для запуска.");
            return;
        }
        JsonObject body = new JsonObject();
        body.add("uris", array);
        schedulePlaybackControl(intentId, "PUT", "/me/player/play", body.toString(), err);
    }

    private boolean isPlaybackIntentCurrent(long intentId) {
        return playbackIntentSequence.get() == intentId;
    }

    /** Begin a new user playback choice and cancel any not-yet-sent older choice. */
    private long beginPlaybackIntent() {
        synchronized (playbackStateLock) {
            long intentId = playbackIntentSequence.incrementAndGet();
            synchronized (playbackScheduleLock) {
                if (pendingPlaybackCommand != null) {
                    pendingPlaybackCommand.cancel(false);
                    pendingPlaybackCommand = null;
                }
            }
            lastLocalAt = System.currentTimeMillis();
            // Track switching has no fixed cooldown. Poll responses are reconciled against
            // the selected URI, so an old track cannot overwrite the new selection.
            return intentId;
        }
    }

    private void invalidatePendingPlayback() {
        synchronized (playbackStateLock) {
            playbackIntentSequence.incrementAndGet();
            synchronized (playbackScheduleLock) {
                if (pendingPlaybackCommand != null) {
                    pendingPlaybackCommand.cancel(false);
                    pendingPlaybackCommand = null;
                }
            }
        }
    }

    /** Trailing-edge debounce: only the last rapid track click is sent to Spotify. */
    private void schedulePlaybackControl(long intentId, String method, String path, String body,
                                         Consumer<String> err) {
        synchronized (playbackScheduleLock) {
            if (!isPlaybackIntentCurrent(intentId)) return;
            if (pendingPlaybackCommand != null) pendingPlaybackCommand.cancel(false);
            pendingPlaybackCommand = exec.schedule(() -> {
                synchronized (playbackScheduleLock) {
                    if (!isPlaybackIntentCurrent(intentId)) return;
                    pendingPlaybackCommand = null;
                }
                ctl.submit(() -> {
                    if (isPlaybackIntentCurrent(intentId)) {
                        doControl(method, path, body, err, intentId);
                    }
                });
            }, PLAYBACK_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void control(String method, String path, String body, Consumer<String> err) {
        // An explicit transport/control action supersedes a pending not-yet-sent track click.
        invalidatePendingPlayback();
        ctl.submit(() -> { doControl(method, path, body, err); });
    }

    private void pollOnce(long delayMs) {
        if (pollPending.compareAndSet(false, true)) {
            exec.schedule(() -> {
                pollPending.set(false);
                poll();
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void revert() {
        ignorePollUntil = 0;
        lastLocalAt = 0;
        clearOptimisticTrack();
        exec.submit(this::poll);
    }

    private boolean doControl(String method, String path, String body, Consumer<String> err) {
        return doControl(method, path, body, err, -1L);
    }

    private boolean doControl(String method, String path, String body, Consumer<String> err, long guardedIntentId) {
        boolean guarded = guardedIntentId >= 0;
        try {
            if (guarded && !isPlaybackIntentCurrent(guardedIntentId)) return false;
            if (!auth.isLoggedIn()) {
                if (!guarded || isPlaybackIntentCurrent(guardedIntentId)) {
                    err.accept("Сначала войди: /spotify login");
                    revert();
                }
                return false;
            }
            if (guarded) {
                synchronized (playbackStateLock) {
                    if (!isPlaybackIntentCurrent(guardedIntentId)) return false;
                    lastLocalAt = System.currentTimeMillis();
                }
            }
            HttpResponse<String> r = spotifyApi.send(method, path, body);
            // If another track was clicked while this HTTP request was in flight, its response
            // must not show an obsolete error or schedule polls for the previous choice.
            if (guarded && !isPlaybackIntentCurrent(guardedIntentId)) return false;
            int sc = r.statusCode();
            if (sc >= 300 && guarded && isPlaybackIntentCurrent(guardedIntentId)) {
                clearOptimisticTrack();
            }
            if (sc == 404) {
                err.accept("Нет активного устройства: открой Spotify и запусти любой трек.");
                revert();
                return false;
            } else if (sc == 403) {
                err.accept("Spotify отказал (нужен Premium или действие недоступно).");
                revert();
                return false;
            } else if (sc == 429) {
                err.accept(spotifyApi.messageFor429(r.body()));
                revert();
                return false;
            } else if (sc >= 300) {
                err.accept("Spotify: HTTP " + sc);
                revert();
                return false;
            } else {
                if (guarded) {
                    exec.schedule(() -> {
                        if (isPlaybackIntentCurrent(guardedIntentId)) poll();
                    }, 140, TimeUnit.MILLISECONDS);
                    exec.schedule(() -> {
                        if (isPlaybackIntentCurrent(guardedIntentId)) poll();
                    }, 420, TimeUnit.MILLISECONDS);
                    exec.schedule(() -> {
                        if (isPlaybackIntentCurrent(guardedIntentId)) poll();
                    }, 850, TimeUnit.MILLISECONDS);
                } else {
                    // Pull player state promptly after transport/playback commands.
                    exec.schedule(this::poll, 140, TimeUnit.MILLISECONDS);
                    exec.schedule(this::poll, 420, TimeUnit.MILLISECONDS);
                    exec.schedule(this::poll, 850, TimeUnit.MILLISECONDS);
                }
                return true;
            }
        } catch (Exception e) {
            if (!guarded || isPlaybackIntentCurrent(guardedIntentId)) {
                err.accept("Ошибка: " + SpotifyData.errText(e));
                revert();
            }
            return false;
        }
    }


}
