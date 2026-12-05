package me.spotifypanel.integrations.spotify;

/** Small state holder for the panel's append-only search field and Ctrl+A selection. */
final class SearchTextEditor {
    private static final int MAX_CODE_POINTS = 96;

    private String text;
    private boolean allSelected;

    SearchTextEditor() {
        this("");
    }

    SearchTextEditor(String initialText) {
        text = initialText == null ? "" : initialText;
    }

    String text() {
        return text;
    }

    boolean allSelected() {
        return allSelected;
    }

    void setText(String value) {
        text = value == null ? "" : value;
        allSelected = false;
    }

    void selectAll() {
        allSelected = !text.isEmpty();
    }

    void clearSelection() {
        allSelected = false;
    }

    boolean insert(String value) {
        if (value == null || value.isEmpty()) return false;
        String next = allSelected ? value : text + value;
        if (next.codePointCount(0, next.length()) > MAX_CODE_POINTS) return false;
        text = next;
        allSelected = false;
        return true;
    }

    boolean backspace() {
        if (text.isEmpty()) {
            allSelected = false;
            return false;
        }
        if (allSelected) {
            text = "";
        } else {
            int end = text.offsetByCodePoints(text.length(), -1);
            text = text.substring(0, end);
        }
        allSelected = false;
        return true;
    }

    boolean delete() {
        if (text.isEmpty()) {
            allSelected = false;
            return false;
        }
        text = "";
        allSelected = false;
        return true;
    }
}
