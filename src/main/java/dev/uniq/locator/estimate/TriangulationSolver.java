package dev.uniq.locator.estimate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Age-weighted linear least-squares position estimator.
 *
 * <p>Every azimuth observation is a line {@code p + t*d}. With
 * {@code A_i = I - d_i d_i^T}, the squared perpendicular distance of a candidate point
 * {@code x} to that line is {@code |A_i (x - p_i)|^2}. Summing those terms (weighted by
 * freshness) and adding direct/chunk sightings as soft Gaussian priors gives a linear 2x2
 * normal equation:
 *
 * <pre>
 *   (sum w_i A_i + prior terms) x = sum w_i A_i p_i + prior terms
 * </pre>
 *
 * <p>This is the same closed-form projection method used by gohdeuf/locatorbar, extended
 * with time-decayed weights, fading last-known-position priors, and a recency check that
 * drops stale bearings when the target has clearly moved.
 */
public final class TriangulationSolver {
    private static final double MIN_WEIGHT = 0.001;
    private static final double MIN_DETERMINANT = 1.0e-12;

    private static final double DIRECT_WEIGHT = 4.0;
    private static final double CHUNK_WEIGHT = 6.0;
    private static final double DIRECT_SIGMA_EXACT = 1.5;
    private static final double DIRECT_SIGMA_BLOCK = 2.0;

    /** Chunk clamp only while the chunk observation still has meaningful weight. */
    private static final double CHUNK_CLAMP_WEIGHT = 0.02;

    /** If the newest bearings disagree with the global fit by more than this, drop old samples. */
    private static final double RECENCY_TOLERANCE_RAD = Math.toRadians(10.0);
    private static final int RECENCY_CHECK_COUNT = 3;

    /** Assumed angular error of one locator-bar bearing, used only for teleport-detection covariance. */
    private static final double BEARING_ANGULAR_NOISE_RAD = Math.toRadians(1.0);
    private static final double MIN_BEARING_RANGE = 2.0;

    private TriangulationSolver() {
    }

    public static Estimate solve(SolveRequest request, EstimateParams params) {
        double now = request.nowSec();
        double halfLife = params.halfLifeSeconds();

        List<WeightedBearing> active = new ArrayList<>();
        for (Bearing bearing : request.bearings()) {
            if (bearing == null || !isFinite(bearing.ox(), bearing.oz(), bearing.angleRad(), bearing.timeSec())) {
                continue;
            }
            double age = Math.max(0.0, now - bearing.timeSec());
            if (age > params.bearingTtlSeconds()) {
                continue;
            }
            double weight = decay(age, halfLife);
            if (weight >= MIN_WEIGHT) {
                active.add(new WeightedBearing(bearing, weight));
            }
        }
        active.sort(Comparator.comparingDouble(entry -> entry.bearing.timeSec()));

        DirectSighting direct = request.direct();
        double directWeight = 0.0;
        double directSigma = 0.0;
        if (direct != null && isFinite(direct.x(), direct.z(), direct.timeSec())) {
            double age = Math.max(0.0, now - direct.timeSec());
            double weight = DIRECT_WEIGHT * decay(age, halfLife);
            if (weight >= MIN_WEIGHT) {
                directWeight = weight;
                double sigma0 = direct.blockLevel() ? DIRECT_SIGMA_BLOCK : DIRECT_SIGMA_EXACT;
                directSigma = Math.sqrt(sigma0 * sigma0 + square(params.driftSpeed() * age));
            }
        }

        ChunkSighting chunk = request.chunk();
        double chunkWeight = 0.0;
        if (chunk != null && isFinite(chunk.timeSec())) {
            double age = Math.max(0.0, now - chunk.timeSec());
            double weight = CHUNK_WEIGHT * decay(age, halfLife);
            if (weight >= MIN_WEIGHT) {
                chunkWeight = weight;
            }
        }

        boolean hasDirect = directWeight > 0.0;
        boolean hasChunk = chunkWeight > 0.0;
        boolean hasPrior = hasDirect || hasChunk;

        if (active.isEmpty() && !hasPrior) {
            return Estimate.invalid();
        }

        // One bearing without any position prior cannot determine range.
        if (active.size() < 2 && !hasPrior) {
            WeightedBearing newest = active.get(0);
            return fallbackEstimate(newest.bearing, params.fallbackDistance(), 0.0);
        }

        double directCoeff = hasDirect ? directWeight / (directSigma * directSigma) : 0.0;
        double chunkCoeff = 0.0;
        if (hasChunk) {
            chunkCoeff = chunkWeight / (ChunkSighting.SIGMA * ChunkSighting.SIGMA);
        }

        // First try all bearings. If the target has moved, old bearings intersect the new
        // ones far away or behind the observers; in that case retry with progressively older
        // bearings removed until the newest bearings agree with the solution.
        int start = 0;
        while (true) {
            List<WeightedBearing> subset = active.subList(start, active.size());
            Fit fit = solveNormal(subset, hasDirect, direct, directCoeff, hasChunk, chunk, chunkCoeff, hasPrior);

            if (fit == null) {
                // Matrix is singular/ill-conditioned and there is no prior to regularize it.
                // Dropping even more bearings cannot make a parallel set well-conditioned.
                if (hasPrior) {
                    return priorFallback(hasDirect, direct, hasChunk, chunk, active, params);
                }
                return fallbackEstimate(newest(active).bearing, params.fallbackDistance(), baseline(active));
            }

            if (subset.size() <= 2 || newestBearingsFit(subset, fit.x, fit.z)) {
                return finalizeEstimate(fit, subset, hasDirect, directCoeff, hasChunk, chunk, chunkCoeff, chunkWeight);
            }

            // Drop the oldest bearing and try again. This permanently ignores stale samples
            // from before the target changed position for this solve.
            start++;
        }
    }

    private static Fit solveNormal(List<WeightedBearing> bearings,
                                   boolean hasDirect, DirectSighting direct, double directCoeff,
                                   boolean hasChunk, ChunkSighting chunk, double chunkCoeff,
                                   boolean hasPrior) {
        double axx = 0.0;
        double axz = 0.0;
        double azz = 0.0;
        double bx = 0.0;
        double bz = 0.0;

        for (WeightedBearing entry : bearings) {
            Bearing bearing = entry.bearing;
            double dx = bearing.dirX();
            double dz = bearing.dirZ();

            // Projection matrix A = I - d d^T onto the direction perpendicular to the bearing.
            double pxx = 1.0 - dx * dx;
            double pxz = -dx * dz;
            double pzz = 1.0 - dz * dz;

            axx += entry.weight * pxx;
            axz += entry.weight * pxz;
            azz += entry.weight * pzz;
            bx += entry.weight * (pxx * bearing.ox() + pxz * bearing.oz());
            bz += entry.weight * (pxz * bearing.ox() + pzz * bearing.oz());
        }

        if (hasDirect) {
            // (x - q)^2 / sigma^2 expands to a diagonal normal-equation contribution.
            axx += directCoeff;
            azz += directCoeff;
            bx += directCoeff * direct.x();
            bz += directCoeff * direct.z();
        }

        if (hasChunk) {
            axx += chunkCoeff;
            azz += chunkCoeff;
            bx += chunkCoeff * chunk.centerX();
            bz += chunkCoeff * chunk.centerZ();
        }

        double det = axx * azz - axz * axz;
        double trace = axx + azz;

        if (hasPrior) {
            if (!(det > MIN_DETERMINANT) || !Double.isFinite(det)) {
                return null;
            }
        } else {
            // Near-parallel bearings give an ill-conditioned line intersection that can jump
            // many kilometres away. This is the relative condition check from the reference mod.
            boolean illConditioned = trace < 1.0e-9
                    || det < 1.0e-6 * (trace * trace * 0.25 + 1.0e-12) * bearings.size();
            if (det <= MIN_DETERMINANT || !Double.isFinite(det) || illConditioned) {
                return null;
            }
        }

        double x = (bx * azz - axz * bz) / det;
        double z = (axx * bz - axz * bx) / det;
        if (!isFinite(x, z) || Math.abs(x) > EstimateParams.WORLD_LIMIT * 2.0 || Math.abs(z) > EstimateParams.WORLD_LIMIT * 2.0) {
            return null;
        }
        return new Fit(x, z);
    }

    private static Estimate finalizeEstimate(Fit fit, List<WeightedBearing> usedBearings,
                                             boolean hasDirect, double directCoeff,
                                             boolean hasChunk, ChunkSighting chunk, double chunkCoeff, double chunkWeight) {
        double x = fit.x;
        double z = fit.z;
        if (hasChunk && chunkWeight >= CHUNK_CLAMP_WEIGHT) {
            x = clamp(x, chunk.minX() + 0.05, chunk.maxX() - 0.05);
            z = clamp(z, chunk.minZ() + 0.05, chunk.maxZ() - 0.05);
        }
        x = clampWorld(x);
        z = clampWorld(z);

        // Estimate the horizontal covariance around the solution for later teleport checks.
        // Bearing angular noise is converted to a perpendicular distance at the estimated range;
        // the prior terms already carry precision units (weight / sigma^2).
        double hxx = 0.0;
        double hxz = 0.0;
        double hzz = 0.0;
        for (WeightedBearing entry : usedBearings) {
            Bearing bearing = entry.bearing;
            double range = Math.hypot(fit.x - bearing.ox(), fit.z - bearing.oz());
            double sigmaPerp = Math.max(MIN_BEARING_RANGE, range * BEARING_ANGULAR_NOISE_RAD);
            double precision = entry.weight / (sigmaPerp * sigmaPerp);
            double nx = -bearing.dirZ();
            double nz = bearing.dirX();
            hxx += precision * nx * nx;
            hxz += precision * nx * nz;
            hzz += precision * nz * nz;
        }
        if (hasDirect) {
            hxx += directCoeff;
            hzz += directCoeff;
        }
        if (hasChunk) {
            hxx += chunkCoeff;
            hzz += chunkCoeff;
        }

        double covXX = Double.NaN;
        double covXZ = Double.NaN;
        double covZZ = Double.NaN;
        double det = hxx * hzz - hxz * hxz;
        if (det > 1.0e-18 && Double.isFinite(det)) {
            covXX = hzz / det;
            covXZ = -hxz / det;
            covZZ = hxx / det;
        }

        return new Estimate(true, x, z, false, baseline(usedBearings), covXX, covXZ, covZZ);
    }

    /**
     * Checks the most recent bearings against a candidate point. A solution behind an
     * observer or far off the newest rays indicates that older samples belong to a previous
     * target position.
     */
    private static boolean newestBearingsFit(List<WeightedBearing> bearings, double x, double z) {
        int from = Math.max(0, bearings.size() - RECENCY_CHECK_COUNT);
        for (int i = from; i < bearings.size(); i++) {
            Bearing bearing = bearings.get(i).bearing;
            double vx = x - bearing.ox();
            double vz = z - bearing.oz();
            double dx = bearing.dirX();
            double dz = bearing.dirZ();
            double cross = dx * vz - dz * vx;
            double dot = dx * vx + dz * vz;
            double angleError = Math.atan2(cross, dot);
            if (Math.abs(angleError) > RECENCY_TOLERANCE_RAD) {
                return false;
            }
        }
        return true;
    }

    private static Estimate priorFallback(boolean hasDirect, DirectSighting direct,
                                          boolean hasChunk, ChunkSighting chunk,
                                          List<WeightedBearing> active, EstimateParams params) {
        if (hasDirect) {
            return new Estimate(true, clampWorld(direct.x()), clampWorld(direct.z()), false, baseline(active), Double.NaN, Double.NaN, Double.NaN);
        }
        if (hasChunk) {
            return new Estimate(true, chunk.centerX(), chunk.centerZ(), false, baseline(active), Double.NaN, Double.NaN, Double.NaN);
        }
        if (!active.isEmpty()) {
            return fallbackEstimate(newest(active).bearing, params.fallbackDistance(), baseline(active));
        }
        return Estimate.invalid();
    }

    private static Estimate fallbackEstimate(Bearing bearing, double fallbackDistance, double baseline) {
        double d = Math.max(1.0, fallbackDistance);
        double x = bearing.ox() + bearing.dirX() * d;
        double z = bearing.oz() + bearing.dirZ() * d;
        return new Estimate(true, clampWorld(x), clampWorld(z), true, baseline, Double.NaN, Double.NaN, Double.NaN);
    }

    /** Largest separation between active bearing origins, for diagnostics/UI. */
    private static double baseline(List<WeightedBearing> active) {
        double max = 0.0;
        for (int i = 0; i < active.size(); i++) {
            Bearing a = active.get(i).bearing;
            for (int j = 0; j < i; j++) {
                Bearing b = active.get(j).bearing;
                double dx = a.ox() - b.ox();
                double dz = a.oz() - b.oz();
                max = Math.max(max, Math.hypot(dx, dz));
            }
        }
        return max;
    }

    private static WeightedBearing newest(List<WeightedBearing> active) {
        return active.get(active.size() - 1);
    }

    private static double decay(double ageSeconds, double halfLifeSeconds) {
        return Math.pow(0.5, Math.max(0.0, ageSeconds) / halfLifeSeconds);
    }

    private static double clampWorld(double value) {
        return clamp(value, -EstimateParams.WORLD_LIMIT, EstimateParams.WORLD_LIMIT);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double square(double value) {
        return value * value;
    }

    private static boolean isFinite(double... values) {
        for (double value : values) {
            if (!Double.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    private record WeightedBearing(Bearing bearing, double weight) {
    }

    private record Fit(double x, double z) {
    }
}
