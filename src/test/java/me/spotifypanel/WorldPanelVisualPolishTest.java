package me.spotifypanel;

import org.junit.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Regression coverage for missing icon glyphs, inconsistent partial gradients and search contrast. */
public class WorldPanelVisualPolishTest {
    @Test
    public void playlistBadgeUsesVectorLinesInsteadOfAFontGlyph() throws Exception {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        try {
            invoke("drawLibraryKindIcon",
                    new Class<?>[]{Graphics2D.class, String.class, int.class, int.class, int.class, Color.class},
                    graphics, "playlist", 4, 4, 16, Color.WHITE);
        } finally {
            graphics.dispose();
        }

        // Playlist badge is defined as three horizontal strokes; test their center pixels.
        assertTrue("The first playlist stroke must be drawn as geometry", image.getRGB(12, 9) != 0);
        assertTrue("The middle playlist stroke must be drawn as geometry", image.getRGB(12, 12) != 0);
        assertTrue("The final playlist stroke must be drawn as geometry", image.getRGB(12, 15) != 0);
    }

    @Test
    public void supportedLibraryKindsProduceVisibleAndDistinctVectorMarks() throws Exception {
        List<String> kinds = List.of(
                "playlist", "album", "artist", "saved_tracks",
                "show", "saved_episodes", "audiobook");
        List<Integer> signatures = new ArrayList<>();

        for (String kind : kinds) {
            BufferedImage image = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
            Graphics2D graphics = image.createGraphics();
            try {
                invoke("drawLibraryKindIcon",
                        new Class<?>[]{Graphics2D.class, String.class, int.class, int.class, int.class, Color.class},
                        graphics, kind, 3, 3, 18, Color.WHITE);
            } finally {
                graphics.dispose();
            }

            int count = 0;
            int signature = 1;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    if ((image.getRGB(x, y) >>> 24) != 0) {
                        count++;
                        signature = 31 * signature + y * image.getWidth() + x;
                    }
                }
            }
            assertTrue(kind + " must have a visible vector mark", count > 2);
            if (!"saved_episodes".equals(kind)) signatures.add(signature);
        }

        for (int i = 1; i < signatures.size(); i++) {
            assertNotEquals("Each library category should have its own icon geometry",
                    signatures.get(i - 1), signatures.get(i));
        }
    }

    @Test
    public void searchResultsSurfaceHasAnOutlineAndAVisibleVerticalGradient() throws Exception {
        BufferedImage image = new BufferedImage(120, 100, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            invoke("paintSearchResultsSurface",
                    new Class<?>[]{Graphics2D.class, int.class, int.class, int.class, int.class},
                    graphics, 8, 8, 104, 84);
        } finally {
            graphics.dispose();
        }

        int borderPixel = image.getRGB(60, 9);
        int upperFill = image.getRGB(60, 20);
        int lowerFill = image.getRGB(60, 84);
        assertTrue("Search results must have a visible border", borderPixel != upperFill);
        assertNotEquals("Search results background must use a soft vertical gradient",
                upperFill, lowerFill);
    }

    @Test
    public void partialSurfaceRepaintMatchesTheSameRowsOfTheFullGradient() throws Exception {
        Color top = new Color(13, 20, 15, 250);
        Color bottom = new Color(4, 7, 5, 250);
        BufferedImage full = new BufferedImage(40, 100, BufferedImage.TYPE_INT_ARGB);
        BufferedImage partial = new BufferedImage(40, 100, BufferedImage.TYPE_INT_ARGB);

        Graphics2D fullGraphics = full.createGraphics();
        try {
            invoke("fillVerticalSurfaceGradient",
                    new Class<?>[]{Graphics2D.class, int.class, int.class, int.class, int.class, Color.class, Color.class},
                    fullGraphics, 0, 10, 40, 70, top, bottom);
        } finally {
            fullGraphics.dispose();
        }

        Graphics2D partialGraphics = partial.createGraphics();
        try {
            invoke("fillVerticalGradientSegment",
                    new Class<?>[]{Graphics2D.class, int.class, int.class, int.class, int.class,
                            int.class, int.class, Color.class, Color.class},
                    partialGraphics, 0, 35, 40, 25, 10, 80, top, bottom);
        } finally {
            partialGraphics.dispose();
        }

        for (int y = 35; y < 60; y++) {
            for (int x = 0; x < 40; x++) {
                assertTrue("A partial redraw must preserve the original gradient at " + x + "," + y,
                        full.getRGB(x, y) == partial.getRGB(x, y));
            }
        }
    }

    private static Object invoke(String name, Class<?>[] parameterTypes, Object... args) throws Exception {
        try {
            Class<?> type = Class.forName("me.spotifypanel.WorldPanel");
            Method method = type.getDeclaredMethod(name, parameterTypes);
            method.setAccessible(true);
            return method.invoke(null, args);
        } catch (ReflectiveOperationException failure) {
            fail("WorldPanel." + name + " must implement the visual-rendering behavior: " + failure);
            return null;
        }
    }
}
