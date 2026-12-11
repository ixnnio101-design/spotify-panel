package me.spotifypanel;

/**
 * Pure angle calculations shared by the world-space panel and its regression tests.
 * Yaw values may be unwrapped (e.g. 720 degrees); only differences are normalized.
 */
final class PanelRotationMath {
    private PanelRotationMath() {
    }

    static double shortestAngleDeltaDegrees(double target, double current) {
        double delta = (target - current) % 360.0;
        if (delta <= -180.0) delta += 360.0;
        else if (delta > 180.0) delta -= 360.0;
        return delta;
    }

    /**
     * Converts a wrapped angle to the equivalent angle nearest an existing unwrapped
     * reference. This prevents a visually continuous rotation from jumping to +/-180.
     */
    static double unwrapNear(double reference, double wrappedAngle) {
        return reference + shortestAngleDeltaDegrees(wrappedAngle, reference);
    }

    /**
     * Adds the old, bounded crosshair-to-edge yaw correction without feeding the
     * already-corrected yaw back into the aim calculation.
     */
    static double edgeAimTargetYaw(double baseFacingYaw, double panelYaw,
                                   double panelX, double panelZ,
                                   double cameraX, double cameraZ,
                                   double modelWidth, double aimU,
                                   double maxAngle, double reaction) {
        if (!Double.isFinite(baseFacingYaw) || !Double.isFinite(panelYaw)
                || !Double.isFinite(panelX) || !Double.isFinite(panelZ)
                || !Double.isFinite(cameraX) || !Double.isFinite(cameraZ)
                || !Double.isFinite(modelWidth) || !Double.isFinite(aimU)
                || !Double.isFinite(maxAngle) || !Double.isFinite(reaction)) {
            return baseFacingYaw;
        }

        double clampedU = Math.max(0.0, Math.min(1.0, aimU));
        double yawRad = Math.toRadians(panelYaw);
        double panelRightX = -Math.cos(yawRad);
        double panelRightZ = -Math.sin(yawRad);
        double aimedLocalX = (clampedU - 0.5) * modelWidth;

        double edgeToCameraX = cameraX - (panelX + panelRightX * aimedLocalX);
        double edgeToCameraZ = cameraZ - (panelZ + panelRightZ * aimedLocalX);
        double edgeFacingWrapped = Math.toDegrees(Math.atan2(edgeToCameraX, -edgeToCameraZ));
        double edgeFacingYaw = unwrapNear(baseFacingYaw, edgeFacingWrapped);
        double edgeYawError = shortestAngleDeltaDegrees(edgeFacingYaw, baseFacingYaw);

        double max = Math.max(0.0, Math.abs(maxAngle));
        double strength = Math.max(0.0, Math.min(1.0, reaction));
        double correction = Math.max(-max, Math.min(max, edgeYawError * strength));
        return baseFacingYaw + correction;
    }
}
