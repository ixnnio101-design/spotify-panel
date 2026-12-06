package me.spotifypanel;

/**
 * Maps the embedded E.T. animation to the song's beat grid.
 * E.T. by Toy-Box is 140 BPM; one complete 197-frame GIF cycle spans 16 beats.
 */
final class EasterEggBeatClock {
    private static final long BPM = 140L;
    private static final long BEATS_PER_LOOP = 16L;

    private EasterEggBeatClock() {}

    static int frameIndexAt(long progressMs, long cueStartMs, int frameCount) {
        if (frameCount <= 0) {
            throw new IllegalArgumentException("frameCount must be positive");
        }

        // Start on the first beat at or after the cue time. Rounding each beat
        // boundary to milliseconds avoids long-term fractional-millisecond drift.
        long firstBeatIndex = (long) Math.ceil(cueStartMs * BPM / 60_000.0);
        long loopStartMs = Math.round(firstBeatIndex * 60_000.0 / BPM);
        if (progressMs <= loopStartMs) {
            return 0;
        }

        long loopEndMs = Math.round((firstBeatIndex + BEATS_PER_LOOP) * 60_000.0 / BPM);
        long loopDurationMs = Math.max(1L, loopEndMs - loopStartMs);
        long loopPositionMs = Math.floorMod(progressMs - loopStartMs, loopDurationMs);
        return (int) (loopPositionMs * frameCount / loopDurationMs);
    }
}
