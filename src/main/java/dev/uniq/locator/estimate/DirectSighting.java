package dev.uniq.locator.estimate;

/**
 * A known or nearly known position for a target. This can be an actual rendered entity
 * (exact) or a block-position waypoint (block precision).
 */
public record DirectSighting(double x, double y, double z, double timeSec, boolean blockLevel) {
}
