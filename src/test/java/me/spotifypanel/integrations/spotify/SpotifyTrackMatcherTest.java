package me.spotifypanel.integrations.spotify;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SpotifyTrackMatcherTest {
    @Test
    void rejectsLyricsMatchWhenOnlySecondaryCollaboratorMatches() {
        assertFalse(SpotifyTrackMatcher.samePrimaryArtist(
                "Artist Alpha, Artist Beta",
                "Artist Beta, Guest Performer"));
    }

    @Test
    void acceptsMatchingPrimaryArtistWithDifferentCollaborators() {
        assertTrue(SpotifyTrackMatcher.samePrimaryArtist(
                "Artist Alpha, Artist Beta",
                "Artist Alpha, Guest Performer"));
    }

    @Test
    void acceptsCyrillicTransliterationOfPrimaryArtist() {
        assertTrue(SpotifyTrackMatcher.samePrimaryArtist("Баста", "Basta"));
    }

    @Test
    void rejectsDifferentPrimaryArtists() {
        assertFalse(SpotifyTrackMatcher.samePrimaryArtist("Artist Alpha", "Artist Omega"));
    }

    @Test
    void titleMatchingDoesNotAcceptRemixAsOriginal() {
        assertFalse(SpotifyTrackMatcher.sameTrackTitle("Example Song", "Example Song Remix"));
    }
}
