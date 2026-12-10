package me.spotifypanel;

import me.spotifypanel.spotify.SpotifyClient.LyricLine;

import java.util.List;

/** Fast lookups over the time-sorted lyric lines and their wrapped visual rows. */
public final class LyricsTimelineIndex {
    private LyricsTimelineIndex() {}

    /** Returns the last line whose timestamp is not greater than progressMs. */
    public static int activeLine(List<LyricLine> lines, long progressMs) {
        if (lines == null || lines.isEmpty()) return -1;

        int low = 0;
        int high = lines.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (lines.get(middle).timeMs() <= progressMs) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low - 1;
    }

    /** Returns the first visual row for a source lyric, retaining the old fallback semantics. */
    public static int firstWrappedLine(int[] firstWrappedBySource, int sourceIndex, int wrappedLineCount) {
        if (sourceIndex < 0 || wrappedLineCount <= 0) return 0;
        if (firstWrappedBySource == null || sourceIndex >= firstWrappedBySource.length
                || firstWrappedBySource[sourceIndex] < 0) {
            return Math.max(0, wrappedLineCount - 1);
        }
        return firstWrappedBySource[sourceIndex];
    }
}
