package me.spotifypanel.integrations.spotify;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SearchTextEditorTest {
    @Test
    void appendsTextWhenThereIsNoSelection() {
        SearchTextEditor editor = new SearchTextEditor("Spotify");
        editor.insert(" Panel");
        assertEquals("Spotify Panel", editor.text());
    }

    @Test
    void ctrlASelectsAllTextAndNextTypedCharacterReplacesIt() {
        SearchTextEditor editor = new SearchTextEditor("old query");
        editor.selectAll();
        assertTrue(editor.allSelected());
        editor.insert("n");
        assertEquals("n", editor.text());
        assertFalse(editor.allSelected());
    }

    @Test
    void backspaceClearsSelectedText() {
        SearchTextEditor editor = new SearchTextEditor("old query");
        editor.selectAll();
        editor.backspace();
        assertEquals("", editor.text());
    }

    @Test
    void backspaceRemovesOneCodePointWhenNoSelectionExists() {
        SearchTextEditor editor = new SearchTextEditor("Привет");
        editor.backspace();
        assertEquals("Приве", editor.text());
    }
}
