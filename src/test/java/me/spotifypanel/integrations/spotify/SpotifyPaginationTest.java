package me.spotifypanel.integrations.spotify;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

final class SpotifyPaginationTest {
    @Test
    void followsNextPagePastOneThousandItems() throws Exception {
        JsonObject page = JsonParser.parseString("""
                {"next":"https://api.spotify.com/v1/me/tracks?limit=50&offset=1000"}
                """).getAsJsonObject();

        assertEquals(1_000L, SpotifyPagination.nextOffset(page, 950L, 50));
    }

    @Test
    void stopsWhenSpotifyHasNoNextPage() throws Exception {
        JsonObject page = JsonParser.parseString("""
                {"next":null}
                """).getAsJsonObject();

        assertEquals(-1L, SpotifyPagination.nextOffset(page, 50L, 0));
        assertEquals(-1L, SpotifyPagination.nextOffset(page, 50L, 50));
    }

    @Test
    void rejectsNonAdvancingNextOffsetsInsteadOfLoopingForever() {
        JsonObject page = JsonParser.parseString("""
                {"next":"https://api.spotify.com/v1/me/tracks?offset=50"}
                """).getAsJsonObject();

        assertThrows(IOException.class, () -> SpotifyPagination.nextOffset(page, 50L, 50));
    }
}
