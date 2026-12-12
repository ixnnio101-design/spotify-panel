package me.spotifypanel;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Regression test for search-mode world-space overlay geometry. */
public class WorldPanelSearchLayerTest {
    @Test
    public void searchModeExpandsTheExistingContentPlaneWithoutOverlappingOldHeaderPlanes()
            throws Exception {
        Class<?> panel = Class.forName("me.spotifypanel.WorldPanel");
        Field searchTextField = panel.getDeclaredField("searchText");
        searchTextField.setAccessible(true);
        String previousSearchText = (String) searchTextField.get(null);

        try {
            searchTextField.set(null, "test query");
            Method activeSurfacesMethod = panel.getDeclaredMethod("activeOverlaySurfaces");
            activeSurfacesMethod.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> surfaces = (List<Object>) activeSurfacesMethod.invoke(null);

            Method contentRectMethod = panel.getDeclaredMethod("contentRect");
            contentRectMethod.setAccessible(true);
            Object contentRect = contentRectMethod.invoke(null);
            Field contentLayerField = panel.getDeclaredField("CONTENT_LAYER_X");
            contentLayerField.setAccessible(true);
            double contentLayerX = contentLayerField.getDouble(null);

            Object contentSurface = null;
            int overlappingSurfaces = 0;
            for (Object surface : surfaces) {
                Object region = invoke(surface, "region");
                if (overlaps(region, contentRect)) {
                    overlappingSurfaces++;
                    contentSurface = surface;
                }
            }

            assertEquals("Search must replace the old header/table planes, not draw over them",
                    1, overlappingSurfaces);
            assertTrue("The expanded search surface must use the existing content layer",
                    contentSurface != null);
            assertEquals(contentRect, invoke(contentSurface, "region"));
            assertEquals(contentLayerX, ((Number) invoke(contentSurface, "modelX")).doubleValue(),
                    0.000001);
        } finally {
            searchTextField.set(null, previousSearchText);
        }
    }

    private static Object invoke(Object target, String methodName) throws Exception {
        Method method = target.getClass().getDeclaredMethod(methodName);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static boolean overlaps(Object first, Object second) throws Exception {
        int firstX = intValue(first, "x");
        int firstY = intValue(first, "y");
        int firstRight = firstX + intValue(first, "width");
        int firstBottom = firstY + intValue(first, "height");

        int secondX = intValue(second, "x");
        int secondY = intValue(second, "y");
        int secondRight = secondX + intValue(second, "width");
        int secondBottom = secondY + intValue(second, "height");

        return firstX < secondRight && firstRight > secondX
                && firstY < secondBottom && firstBottom > secondY;
    }

    private static int intValue(Object target, String fieldName) throws Exception {
        Method accessor = target.getClass().getDeclaredMethod(fieldName);
        accessor.setAccessible(true);
        return ((Number) accessor.invoke(target)).intValue();
    }
}
