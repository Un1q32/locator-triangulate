package dev.uniq.locator.estimate;

/**
 * Tunable parameters for the horizontal position estimator.
 *
 * @param halfLifeSeconds  age at which any piece of evidence keeps half of its original trust
 * @param fallbackDistance default distance along the newest bearing when no range is known
 * @param driftSpeed       assumed speed (blocks/second) at which a stale last-known position can drift
 * @param bearingTtlSeconds maximum age of an azimuth bearing sample before it is discarded
 * @param maxTargetSpeed   fastest a target is assumed to move legitimately (blocks/second) before a sudden waypoint change is treated as a teleport
 */
public record EstimateParams(
        double halfLifeSeconds,
        double fallbackDistance,
        double driftSpeed,
        double bearingTtlSeconds,
        double maxTargetSpeed
) {
    public static final double WORLD_LIMIT = 30_000_000.0;

    public EstimateParams {
        halfLifeSeconds = Math.max(0.1, halfLifeSeconds);
        fallbackDistance = Math.max(1.0, fallbackDistance);
        driftSpeed = Math.max(0.0, driftSpeed);
        bearingTtlSeconds = Math.max(1.0, bearingTtlSeconds);
        maxTargetSpeed = Math.max(0.0, maxTargetSpeed);
    }
}
