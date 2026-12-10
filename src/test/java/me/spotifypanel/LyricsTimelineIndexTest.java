package me.spotifypanel;

import me.spotifypanel.spotify.SpotifyClient.LyricLine;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class LyricsTimelineIndexTest {
    @Test
    public void binarySearchReturnsLastLineAtOrBeforeProgressIncludingDuplicateTimes() {
        List<LyricLine> lines = List.of(
                new LyricLine(100L, "one"),
                new LyricLine(200L, "two-a"),
                new LyricLine(200L, "two-b"),
                new LyricLine(450L, "three"));

        assertEquals(-1, LyricsTimelineIndex.activeLine(lines, 99L));
        assertEquals(0, LyricsTimelineIndex.activeLine(lines, 100L));
        assertEquals(2, LyricsTimelineIndex.activeLine(lines, 200L));
        assertEquals(2, LyricsTimelineIndex.activeLine(lines, 449L));
        assertEquals(3, LyricsTimelineIndex.activeLine(lines, 450L));
    }

    @Test
    public void emptyTimelineHasNoActiveLine() {
        assertEquals(-1, LyricsTimelineIndex.activeLine(List.of(), 10_000L));
        assertEquals(-1, LyricsTimelineIndex.activeLine(null, 10_000L));
    }

    @Test
    public void wrappedLookupUsesCachedIndexAndOldFallback() {
        int[] firstWrapped = {0, 1, -1, 4};
        assertEquals(0, LyricsTimelineIndex.firstWrappedLine(firstWrapped, 0, 5));
        assertEquals(1, LyricsTimelineIndex.firstWrappedLine(firstWrapped, 1, 5));
        assertEquals(4, LyricsTimelineIndex.firstWrappedLine(firstWrapped, 2, 5));
        assertEquals(4, LyricsTimelineIndex.firstWrappedLine(firstWrapped, 99, 5));
        assertEquals(0, LyricsTimelineIndex.firstWrappedLine(firstWrapped, 2, 0));
        assertEquals(0, LyricsTimelineIndex.firstWrappedLine(firstWrapped, -1, 5));
    }
}
