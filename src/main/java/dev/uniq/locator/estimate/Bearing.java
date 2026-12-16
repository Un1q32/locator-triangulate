package dev.uniq.locator.estimate;

/**
 * One azimuth observation from the locator bar.
 *
 * @param ox       observer X at the time of the observation
 * @param oz       observer Z at the time of the observation
 * @param angleRad Minecraft yaw (radians) pointing from the observer towards the target
 * @param timeSec  observation time on a monotonic clock, in seconds
 */
public record Bearing(double ox, double oz, double angleRad, double timeSec) {
    public double dirX() {
        return -Math.sin(angleRad);
    }

    public double dirZ() {
        return Math.cos(angleRad);
    }
}
