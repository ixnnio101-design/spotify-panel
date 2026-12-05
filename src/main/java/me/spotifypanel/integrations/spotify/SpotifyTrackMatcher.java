package me.spotifypanel.integrations.spotify;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Normalization helpers used to reject lyric results belonging to a different track. */
final class SpotifyTrackMatcher {
    private SpotifyTrackMatcher() {
    }

    static boolean sameTrackTitle(String expected, String actual) {
        Set<String> expectedForms = comparisonForms(expected);
        Set<String> actualForms = comparisonForms(actual);
        for (String left : expectedForms) {
            for (String right : actualForms) {
                if (left.equals(right)) return true;
                // Do not accept extra title tokens such as "remix", "live" or "slowed".
                if (left.indexOf(' ') >= 0 && right.indexOf(' ') >= 0
                        && tokenDiceSimilarity(left, right) >= 0.82d) return true;
            }
        }
        return false;
    }

    /**
     * Match only the primary artist. Previously any artist in either list could match,
     * so a shared secondary collaborator could make an unrelated lyric result look valid.
     */
    static boolean samePrimaryArtist(String expectedArtists, String actualArtists) {
        String expected = primaryArtist(expectedArtists);
        String actual = primaryArtist(actualArtists);
        Set<String> expectedForms = comparisonForms(expected);
        Set<String> actualForms = comparisonForms(actual);
        for (String left : expectedForms) {
            for (String right : actualForms) {
                if (left.equals(right)) return true;
                if (editSimilarity(left, right) >= 0.92d) return true;
            }
        }
        return false;
    }

    private static String primaryArtist(String value) {
        if (value == null || value.isBlank()) return "";
        String artist = value.strip();
        int featureStart = featureStart(artist);
        if (featureStart >= 0) artist = artist.substring(0, featureStart).strip();

        int delimiter = artist.length();
        for (char separator : new char[]{',', ';', '|'}) {
            int index = artist.indexOf(separator);
            if (index >= 0) delimiter = Math.min(delimiter, index);
        }
        return artist.substring(0, delimiter).strip();
    }

    private static int featureStart(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        for (String marker : new String[]{" feat. ", " feat ", " featuring ", " ft. ", " ft "}) {
            int index = lower.indexOf(marker);
            if (index >= 0) return index;
        }
        return -1;
    }

    private static Set<String> comparisonForms(String value) {
        Set<String> forms = new HashSet<>();
        if (value == null || value.isBlank()) return forms;
        String normalized = Normalizer.normalize(value.toLowerCase(Locale.ROOT),
                Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
        normalized = normalized.replaceAll("[^\\p{L}\\p{N}]+", " ")
                .trim().replaceAll("\\s+", " ");
        if (!normalized.isEmpty()) {
            forms.add(normalized);
            String transliterated = transliterateCyrillic(normalized);
            if (!transliterated.equals(normalized)) forms.add(transliterated);
        }
        return forms;
    }

    private static String transliterateCyrillic(String value) {
        StringBuilder result = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            result.append(switch (c) {
                case 'а' -> "a"; case 'б' -> "b"; case 'в' -> "v"; case 'г' -> "g";
                case 'д' -> "d"; case 'е', 'э' -> "e"; case 'ё' -> "yo"; case 'ж' -> "zh";
                case 'з' -> "z"; case 'и', 'й' -> "i"; case 'к' -> "k"; case 'л' -> "l";
                case 'м' -> "m"; case 'н' -> "n"; case 'о' -> "o"; case 'п' -> "p";
                case 'р' -> "r"; case 'с' -> "s"; case 'т' -> "t"; case 'у' -> "u";
                case 'ф' -> "f"; case 'х' -> "kh"; case 'ц' -> "ts"; case 'ч' -> "ch";
                case 'ш' -> "sh"; case 'щ' -> "shch"; case 'ъ', 'ь' -> "";
                case 'ы' -> "y"; case 'ю' -> "yu"; case 'я' -> "ya";
                case 'і' -> "i"; case 'ї' -> "yi"; case 'є' -> "ye"; case 'ґ' -> "g";
                default -> String.valueOf(c);
            });
        }
        return result.toString();
    }

    private static double tokenDiceSimilarity(String first, String second) {
        Set<String> a = new HashSet<>(java.util.List.of(first.split(" ")));
        Set<String> b = new HashSet<>(java.util.List.of(second.split(" ")));
        if (a.isEmpty() || b.isEmpty()) return 0d;
        int common = 0;
        for (String token : a) if (b.contains(token)) common++;
        return (2d * common) / (a.size() + b.size());
    }

    private static double editSimilarity(String first, String second) {
        if (first.equals(second)) return 1d;
        int max = Math.max(first.length(), second.length());
        if (max == 0) return 1d;
        int[] previous = new int[second.length() + 1];
        int[] current = new int[second.length() + 1];
        for (int j = 0; j <= second.length(); j++) previous[j] = j;
        for (int i = 1; i <= first.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= second.length(); j++) {
                int cost = first.charAt(i - 1) == second.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return 1d - ((double) previous[second.length()] / max);
    }
}
