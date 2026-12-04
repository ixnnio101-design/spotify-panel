package me.spotifypanel;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/** Parsing and metadata matching for synchronized lyric providers. */
final class SpotifyLyricsParser {
    private static final Logger LOG = LoggerFactory.getLogger("spotifypanel");

    private SpotifyLyricsParser() {}

    static List<SpotifyClient.LyricLine> parseLrc(String lrc) {
        if (lrc == null || lrc.isBlank()) return List.of();
        Pattern timestamp = Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
        List<SpotifyClient.LyricLine> timed = new ArrayList<>();
        for (String raw : lrc.replace("\r", "").split("\n")) {
            Matcher matcher = timestamp.matcher(raw);
            List<Long> times = new ArrayList<>();
            int lastEnd = -1;
            while (matcher.find()) {
                try {
                    long minutes = Long.parseLong(matcher.group(1));
                    long seconds = Long.parseLong(matcher.group(2));
                    String fraction = matcher.group(3);
                    long fractionMs = 0;
                    if (fraction != null) {
                        fractionMs = Long.parseLong(fraction);
                        if (fraction.length() == 1) fractionMs *= 100;
                        else if (fraction.length() == 2) fractionMs *= 10;
                    }
                    times.add(minutes * 60_000L + seconds * 1_000L + fractionMs);
                    lastEnd = matcher.end();
                } catch (NumberFormatException ignored) {}
            }
            String text = (lastEnd >= 0 ? raw.substring(lastEnd) : raw).strip();
            if (text.isEmpty() || text.startsWith("[ar:") || text.startsWith("[ti:")
                    || text.startsWith("[al:") || text.startsWith("[by:")
                    || text.startsWith("[offset:") || text.startsWith("[length:")) continue;
            // Untimed lines are intentionally ignored.
            for (long time : times) timed.add(new SpotifyClient.LyricLine(time, text));
        }
        timed.sort(java.util.Comparator.comparingLong(SpotifyClient.LyricLine::timeMs));
        return List.copyOf(timed);
    }

    static List<SpotifyClient.LyricLine> parseTtmlTimedLines(String ttml) {
        if (ttml == null || ttml.isBlank()) return List.of();

        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            var builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            var document = builder.parse(new InputSource(new StringReader(ttml)));
            NodeList paragraphs = document.getElementsByTagNameNS("*", "p");
            if (paragraphs.getLength() == 0) paragraphs = document.getElementsByTagName("p");

            List<SpotifyClient.LyricLine> timed = new ArrayList<>();
            for (int i = 0; i < paragraphs.getLength(); i++) {
                if (!(paragraphs.item(i) instanceof Element paragraph)) continue;
                String lineText = paragraph.getTextContent().replaceAll("\\s+", " ").trim();
                if (lineText.isEmpty()) continue;

                long startMs = parseTtmlTimestamp(paragraph.getAttribute("begin"));
                if (startMs < 0L) {
                    NodeList spans = paragraph.getElementsByTagNameNS("*", "span");
                    for (int j = 0; j < spans.getLength(); j++) {
                        if (spans.item(j) instanceof Element span) {
                            startMs = parseTtmlTimestamp(span.getAttribute("begin"));
                            if (startMs >= 0L) break;
                        }
                    }
                }
                if (startMs >= 0L) timed.add(new SpotifyClient.LyricLine(startMs, lineText));
            }

            if (timed.isEmpty() && paragraphs.getLength() == 0) {
                NodeList spans = document.getElementsByTagNameNS("*", "span");
                if (spans.getLength() == 0) spans = document.getElementsByTagName("span");
                for (int i = 0; i < spans.getLength(); i++) {
                    if (!(spans.item(i) instanceof Element span)) continue;
                    String lineText = span.getTextContent().replaceAll("\\s+", " ").trim();
                    long startMs = parseTtmlTimestamp(span.getAttribute("begin"));
                    if (!lineText.isEmpty() && startMs >= 0L) {
                        timed.add(new SpotifyClient.LyricLine(startMs, lineText));
                    }
                }
            }

            timed.sort(java.util.Comparator.comparingLong(SpotifyClient.LyricLine::timeMs));
            return timed;
        } catch (Exception malformedTtml) {
            LOG.debug("Could not parse Better Lyrics TTML response", malformedTtml);
            return List.of();
        }
    }

    static long parseTtmlTimestamp(String value) {
        if (value == null || value.isBlank()) return -1L;
        String timestamp = value.trim();

        Matcher clock = Pattern.compile("^(?:(\\d+):)?(\\d{2}):(\\d{2})(?:\\.(\\d+))?$")
                .matcher(timestamp);
        try {
            if (clock.matches()) {
                long hours = clock.group(1) == null ? 0L : Long.parseLong(clock.group(1));
                long minutes = Long.parseLong(clock.group(2));
                long seconds = Long.parseLong(clock.group(3));
                String fraction = clock.group(4);
                long fractionMs = 0L;
                if (fraction != null) {
                    fractionMs = Long.parseLong((fraction + "000").substring(0, 3));
                }
                return ((hours * 60L + minutes) * 60L + seconds) * 1_000L + fractionMs;
            }

            Matcher offset = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)(ms|s|m|h)$",
                    Pattern.CASE_INSENSITIVE).matcher(timestamp);
            if (offset.matches()) {
                double amount = Double.parseDouble(offset.group(1));
                double multiplier = switch (offset.group(2).toLowerCase(java.util.Locale.ROOT)) {
                    case "ms" -> 1.0d;
                    case "s" -> 1_000.0d;
                    case "m" -> 60_000.0d;
                    case "h" -> 3_600_000.0d;
                    default -> 1.0d;
                };
                double result = amount * multiplier;
                return Double.isFinite(result) && result >= 0.0d ? Math.round(result) : -1L;
            }
        } catch (NumberFormatException ignored) {
            return -1L;
        }
        return -1L;
    }

    static List<SpotifyClient.LyricLine> parseLyricaTimedLines(JsonObject data) {
        List<SpotifyClient.LyricLine> lines = new ArrayList<>();
        JsonElement array = data.get("timed_lyrics");
        if (array == null || !array.isJsonArray()) return lines;
        for (JsonElement element : array.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject line = element.getAsJsonObject();
            String text = str(line, "text").strip();
            if (text.isEmpty()) continue;
            long start = firstLong(line, "start_time", "startTimeMs", "start");
            if (start < 0) continue;
            lines.add(new SpotifyClient.LyricLine(start, text));
        }
        lines.sort(java.util.Comparator.comparingLong(SpotifyClient.LyricLine::timeMs));
        return lines;
    }

    static long firstLong(JsonObject object, String... keys) {
        for (String key : keys) {
            JsonElement value = object.get(key);
            if (value == null || value.isJsonNull()) continue;
            try { return Math.max(0L, Math.round(value.getAsDouble())); }
            catch (RuntimeException ignored) {}
        }
        return -1L;
    }

    /** Fetch and normalize LiriQo's multi-provider response. */
    static List<SpotifyClient.LyricLine> parseLiriQoTimedLines(JsonObject candidate) {
        List<SpotifyClient.LyricLine> lines = new ArrayList<>();
        if (candidate == null || !candidate.has("timed") || !candidate.get("timed").isJsonArray()) {
            return lines;
        }
        for (JsonElement lineElement : candidate.getAsJsonArray("timed")) {
            if (lineElement == null || !lineElement.isJsonObject()) continue;
            JsonObject line = lineElement.getAsJsonObject();
            if (bool(line, "isInstrumental")) continue;
            String text = str(line, "text").strip();
            if (text.isEmpty() || !line.has("start") || line.get("start").isJsonNull()) continue;
            try {
                // LiriQo normalized timed[].start values are absolute milliseconds.
                long startMs = Math.max(0L, Math.round(line.get("start").getAsDouble()));
                lines.add(new SpotifyClient.LyricLine(startMs, text));
            } catch (RuntimeException malformedTime) {
                // Ignore malformed individual lines without discarding valid neighbors.
            }
        }
        lines.sort(java.util.Comparator.comparingLong(SpotifyClient.LyricLine::timeMs));
        return lines;
    }


    static boolean matchesTrackMetadata(String expectedTitle, String expectedArtist,
                                                 long expectedDurationMs, JsonObject metadata) {
        if (metadata == null) return false;
        return matchesTrackMetadata(expectedTitle, expectedArtist, expectedDurationMs,
                metadataText(metadata, "title", "song", "track"),
                metadataText(metadata, "artist", "artists", "artist_name"),
                metadataDurationMs(metadata));
    }

    static boolean matchesTrackMetadata(String expectedTitle, String expectedArtist,
                                                 long expectedDurationMs, String returnedTitle,
                                                 String returnedArtist, long returnedDurationMs) {
        if (expectedTitle == null || expectedTitle.isBlank()
                || expectedArtist == null || expectedArtist.isBlank()
                || returnedTitle == null || returnedTitle.isBlank()
                || returnedArtist == null || returnedArtist.isBlank()) {
            return false;
        }
        if (!sameTrackTitle(expectedTitle, returnedTitle)
                || !sameTrackArtist(expectedArtist, returnedArtist)) {
            return false;
        }
        if (expectedDurationMs > 0L && returnedDurationMs > 0L) {
            long toleranceMs = Math.max(5_000L, Math.round(expectedDurationMs * 0.04d));
            if (Math.abs(expectedDurationMs - returnedDurationMs) > toleranceMs) return false;
        }
        return true;
    }

    static String metadataText(JsonObject object, String... keys) {
        if (object == null) return "";
        for (String key : keys) {
            JsonElement value = object.get(key);
            if (value == null || value.isJsonNull()) continue;
            if (value.isJsonPrimitive()) {
                String text = value.getAsString().trim();
                if (!text.isEmpty()) return text;
            } else if (value.isJsonArray()) {
                List<String> names = new ArrayList<>();
                for (JsonElement element : value.getAsJsonArray()) {
                    if (element == null || element.isJsonNull()) continue;
                    String name = "";
                    if (element.isJsonPrimitive()) name = element.getAsString().trim();
                    else if (element.isJsonObject()) {
                        name = metadataText(element.getAsJsonObject(), "name", "artist", "title");
                    }
                    if (!name.isBlank()) names.add(name);
                }
                if (!names.isEmpty()) return String.join(", ", names);
            } else if (value.isJsonObject()) {
                String nested = metadataText(value.getAsJsonObject(), "name", "artist", "title");
                if (!nested.isBlank()) return nested;
            }
        }
        return "";
    }

    static long metadataDurationMs(JsonObject object) {
        if (object == null) return 0L;
        for (String key : new String[]{"duration_ms", "durationMs", "duration"}) {
            JsonElement value = object.get(key);
            if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) continue;
            try {
                String raw = value.getAsString().trim();
                if (raw.isEmpty()) continue;
                if (raw.contains(":")) {
                    String[] parts = raw.split(":");
                    long seconds = 0L;
                    for (String part : parts) seconds = seconds * 60L + Long.parseLong(part);
                    return seconds * 1000L;
                }
                double number = Double.parseDouble(raw);
                if (!Double.isFinite(number) || number <= 0d) continue;
                boolean explicitlyMs = key.endsWith("_ms") || key.endsWith("Ms");
                return Math.round(explicitlyMs || number > 10_000d ? number : number * 1000d);
            } catch (RuntimeException ignored) {
                // Try another documented duration field.
            }
        }
        return 0L;
    }

    static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }

    static String extractLrcTag(String lrc, String tag) {
        if (lrc == null || lrc.isBlank()) return "";
        Matcher matcher = Pattern.compile("(?i)\\[" + Pattern.quote(tag) + ":([^\\]]*)\\]").matcher(lrc);
        return matcher.find() ? matcher.group(1).trim() : "";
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

    static boolean sameTrackArtist(String expected, String actual) {
        String[] expectedParts = expected.split("[,&;/]+");
        String[] actualParts = actual.split("[,&;/]+");
        for (String expectedPart : expectedParts) {
            Set<String> expectedForms = comparisonForms(expectedPart);
            for (String actualPart : actualParts) {
                Set<String> actualForms = comparisonForms(actualPart);
                for (String left : expectedForms) {
                    for (String right : actualForms) {
                        if (left.equals(right)) return true;
                        if (editSimilarity(left, right) >= 0.88d) return true;
                    }
                }
            }
        }
        return false;
    }

    static Set<String> comparisonForms(String value) {
        Set<String> forms = new HashSet<>();
        if (value == null || value.isBlank()) return forms;
        String normalized = Normalizer.normalize(value.toLowerCase(java.util.Locale.ROOT),
                Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
        normalized = normalized.replaceAll("\\b(?:feat(?:uring)?|ft)\\.?\\s+.*$", " ");
        normalized = normalized.replaceAll("[^\\p{L}\\p{N}]+", " ")
                .trim().replaceAll("\\s+", " ");
        if (!normalized.isEmpty()) {
            forms.add(normalized);
            String transliterated = transliterateCyrillic(normalized);
            if (!transliterated.equals(normalized)) forms.add(transliterated);
        }
        return forms;
    }

    static String transliterateCyrillic(String value) {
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

    static double tokenDiceSimilarity(String first, String second) {
        Set<String> a = new HashSet<>(List.of(first.split(" ")));
        Set<String> b = new HashSet<>(List.of(second.split(" ")));
        if (a.isEmpty() || b.isEmpty()) return 0d;
        int common = 0;
        for (String token : a) if (b.contains(token)) common++;
        return (2d * common) / (a.size() + b.size());
    }

    static double editSimilarity(String first, String second) {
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


    private static String str(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) return "";
        try {
            return object.get(key).getAsString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static boolean bool(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) return false;
        try {
            return object.get(key).getAsBoolean();
        } catch (RuntimeException ignored) {
            return false;
        }
    }
}
