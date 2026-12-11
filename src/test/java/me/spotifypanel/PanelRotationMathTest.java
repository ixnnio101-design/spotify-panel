package me.spotifypanel;

import org.junit.Test;

import java.lang.reflect.Method;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Regression coverage for panel yaw. The helper is deliberately loaded reflectively so
 * this test compiles before the production helper is introduced and fails as an assertion,
 * rather than as a test-compilation error.
 */
public class PanelRotationMathTest {
    private static double call(String methodName, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Class<?> type = Class.forName("me.spotifypanel.PanelRotationMath");
            Method method = type.getDeclaredMethod(methodName, parameterTypes);
            method.setAccessible(true);
            return ((Number) method.invoke(null, arguments)).doubleValue();
        } catch (ReflectiveOperationException | ClassCastException e) {
            fail("PanelRotationMath." + methodName + " must provide stable panel-rotation math: " + e);
            return Double.NaN;
        }
    }

    @Test
    public void lockingKeepsEquivalentYawNearTheCurrentlyRenderedAngle() {
        double target = call("unwrapNear",
                new Class<?>[]{double.class, double.class}, 720.0, 0.0);

        assertEquals("A wrapped 0-degree target must not make a panel at 720 degrees spin twice",
                720.0, target, 1.0e-9);
    }

    @Test
    public void crossingTheMinus180BoundaryUsesTheShortRotation() {
        double positiveCrossing = call("unwrapNear",
                new Class<?>[]{double.class, double.class}, 179.0, -179.0);
        double negativeCrossing = call("unwrapNear",
                new Class<?>[]{double.class, double.class}, -179.0, 179.0);

        assertEquals(181.0, positiveCrossing, 1.0e-9);
        assertEquals(-181.0, negativeCrossing, 1.0e-9);
    }

    @Test
    public void lookingTowardTheRightPanelEdgeStillAddsABoundedYawNudge() {
        double target = call("edgeAimTargetYaw",
                new Class<?>[]{
                        double.class, double.class, double.class, double.class,
                        double.class, double.class, double.class, double.class,
                        double.class, double.class
                },
                720.0, 720.0, 0.0, 0.0, 1.0, -2.0, 2.0, 0.9, 15.0, 1.0);

        assertEquals("Edge aiming should add the 15-degree cap without losing the 720-degree turn count",
                735.0, target, 1.0e-6);
    }

    @Test
    public void lookingAtThePanelCenterDoesNotAddAnEdgeNudge() {
        double target = call("edgeAimTargetYaw",
                new Class<?>[]{
                        double.class, double.class, double.class, double.class,
                        double.class, double.class, double.class, double.class,
                        double.class, double.class
                },
                720.0, 720.0, 0.0, 0.0, 0.0, -2.0, 2.0, 0.5, 15.0, 1.0);

        assertEquals(720.0, target, 1.0e-6);
    }
    @Test
    public void volumeDragKeepsTheLastValidCrosshairAimInsteadOfCenteringThePanel() {
        double retainedAim = call("nextCrosshairAimU",
                new Class<?>[]{
                        boolean.class, boolean.class, boolean.class,
                        double.class, double.class
                },
                true, false, true, 0.88, 0.50);

        assertEquals("Starting a volume drag must not clear the corner-aim value",
                0.88, retainedAim, 1.0e-9);
    }

}
