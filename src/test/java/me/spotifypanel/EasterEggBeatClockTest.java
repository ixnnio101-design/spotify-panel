package me.spotifypanel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EasterEggBeatClockTest {
    private static final long CUE_START_MS = 26_420L;
    private static final int FRAME_COUNT = 197;
    private static final long BPM = 140L;
    private static final int BEATS_PER_LOOP = 16;

    @Test
    void startsOnTheNextMusicalBeatAfterTheCueAppears() {
        long firstBeat = Math.round(Math.ceil(CUE_START_MS * BPM / 60_000.0)
                * 60_000.0 / BPM);
        assertEquals(0, EasterEggBeatClock.frameIndexAt(CUE_START_MS, CUE_START_MS, FRAME_COUNT));
        assertEquals(0, EasterEggBeatClock.frameIndexAt(firstBeat, CUE_START_MS, FRAME_COUNT));
    }

    @Test
    void advancesAtEachBeatAndRepeatsOnTheSixteenthBeat() {
        long beatIndex = (long) Math.ceil(CUE_START_MS * BPM / 60_000.0);
        long firstBeat = Math.round(beatIndex * 60_000.0 / BPM);
        long secondBeat = Math.round((beatIndex + 1) * 60_000.0 / BPM);
        long loopEnd = Math.round((beatIndex + BEATS_PER_LOOP) * 60_000.0 / BPM);

        int afterOneBeat = EasterEggBeatClock.frameIndexAt(secondBeat, CUE_START_MS, FRAME_COUNT);
        assertTrue(afterOneBeat >= 12 && afterOneBeat <= 13,
                "one beat should advance approximately 1/16 of the animation");

        assertEquals(0, EasterEggBeatClock.frameIndexAt(loopEnd, CUE_START_MS, FRAME_COUNT));
    }
}
