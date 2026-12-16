package dev.uniq.locator.estimate;

/**
 * Result of the horizontal position estimator.
 *
 * <p>{@code covXX/covXZ/covZZ} form the estimated 2x2 horizontal covariance (blocks squared).
 * They are {@code NaN} when no covariance estimate is available (for example for the initial
 * 1000 m fallback guess).
 */
public record Estimate(
        boolean valid,
        double x,
        double z,
        boolean usedFallback,
        double baseline,
        double covXX,
        double covXZ,
        double covZZ
) {
    public static Estimate invalid() {
        return new Estimate(false, 0, 0, false, 0, Double.NaN, Double.NaN, Double.NaN);
    }

    public boolean hasCovariance() {
        return Double.isFinite(covXX) && Double.isFinite(covXZ) && Double.isFinite(covZZ)
                && covXX >= 0.0 && covZZ >= 0.0;
    }

    /** Standard deviation along the unit direction {@code (nx, nz)}. */
    public double sigmaAlong(double nx, double nz) {
        if (!hasCovariance()) {
            return Double.NaN;
        }
        double variance = nx * nx * covXX + 2.0 * nx * nz * covXZ + nz * nz * covZZ;
        return variance > 0.0 ? Math.sqrt(variance) : 0.0;
    }
}
