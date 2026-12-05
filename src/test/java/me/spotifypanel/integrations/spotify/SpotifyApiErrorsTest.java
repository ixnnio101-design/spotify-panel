package me.spotifypanel.integrations.spotify;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SpotifyApiErrorsTest {
    @Test
    void recognizesQuotaExceededAtRootLevel() {
        assertTrue(SpotifyApiErrors.isQuotaExceeded("""
                {"status":429,"reason":"QUOTA_EXCEEDED","message":"quota exceeded"}
                """));
    }

    @Test
    void recognizesNestedQuotaExceededReason() {
        assertTrue(SpotifyApiErrors.isQuotaExceeded("""
                {"error":{"status":429,"reason":"QUOTA_EXCEEDED","message":"quota exceeded"}}
                """));
    }

    @Test
    void doesNotConfuseOrdinaryRateLimitWithQuotaExhaustion() {
        assertFalse(SpotifyApiErrors.isQuotaExceeded("""
                {"status":429,"message":"Too Many Requests"}
                """));
    }

    @Test
    void extractsAnUsefulSpotifyErrorMessage() {
        assertEquals("Квота Spotify API исчерпана (QUOTA_EXCEEDED)", SpotifyApiErrors.message("""
                {"error":{"reason":"QUOTA_EXCEEDED","message":"quota exceeded"}}
                """));
    }
}
