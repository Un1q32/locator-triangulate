package dev.uniq.locator.estimate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * All remembered evidence and the latest solution for one locator-bar target.
 */
public final class TargetState {
    private static final int MAX_BEARINGS = 64;
    private static final double SAME_ORIGIN_EPSILON = 0.35;

    // Teleport detection: a new waypoint may only disagree with the current estimate by
    // what the target could plausibly have travelled since the previous observation, plus
    // the estimate's own uncertainty.
    private static final double TELEPORT_SIGMA_MULTIPLIER = 3.0;
    private static final double TELEPORT_BASE_TOLERANCE = 25.0;
    private static final double BLOCK_POSITION_TOLERANCE = 1.5;
    private static final double CHUNK_CENTER_TOLERANCE = 16.0;

    public final UUID uuid;

    private int colorRgb = 0xFFFFFF;
    private boolean explicitColor;
    private String placeholder = "White";
    private String learnedName;

    private WaypointKind kind;
    private double lastWaypointTime = Double.NEGATIVE_INFINITY;

    private final List<Bearing> bearings = new ArrayList<>();
    private DirectSighting direct;
    private ChunkSighting chunk;

    private boolean hasLastY;
    private double lastY;
    private double lastYTime;

    private boolean live;
    private double liveX;
    private double liveY;
    private double liveZ;

    private Estimate estimate = Estimate.invalid();
    private double estY;
    private boolean hasEstimate;
    private long lastSolveNanos;

    // Best estimate that was backed by actual observations (triangulated or anchored),
    // rather than the 1000 m fallback. Used to keep a sensible radial guess once the user
    // has moved at least once and old evidence starts expiring.
    private boolean hasReliable;
    private double reliableX;
    private double reliableZ;

    public TargetState(UUID uuid) {
        this.uuid = uuid;
    }

    // ---------------------------------------------------------------------
    // Identity / appearance
    // ---------------------------------------------------------------------

    public int colorRgb() {
        return colorRgb;
    }

    public boolean hasExplicitColor() {
        return explicitColor;
    }

    public void setLocatorColor(int rgb, boolean explicit) {
        int masked = rgb & 0xFFFFFF;
        if (this.colorRgb == masked && this.explicitColor == explicit && this.placeholder != null) {
            return;
        }
        this.colorRgb = masked;
        this.explicitColor = explicit;
        this.placeholder = dev.uniq.locator.util.ColorNames.placeholderFor(masked);
    }

    public String placeholder() {
        return placeholder;
    }

    public String learnedName() {
        return learnedName;
    }

    public boolean learnName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        if (name.equals(this.learnedName)) {
            return false;
        }
        this.learnedName = name;
        return true;
    }

    public String displayName() {
        return learnedName != null ? learnedName : placeholder;
    }

    // ---------------------------------------------------------------------
    // Evidence intake
    // ---------------------------------------------------------------------

    public WaypointKind kind() {
        return kind;
    }

    public double lastWaypointTime() {
        return lastWaypointTime;
    }

    /**
     * Handles an azimuth waypoint. {@code track} means the server started a fresh azimuth
     * connection (TRACK), so any previous bearing history belongs to an older connection.
     */
    public void onAzimuth(double ox, double oz, double angleRad, double timeSec, boolean track, EstimateParams params) {
        if (bearingJumpTooFast(ox, oz, angleRad, timeSec, params)) {
            // The locator-bar direction jumped faster than the target could have moved, so
            // the target teleported / respawned / changed dimension. Drop every old piece of
            // location evidence but keep identity (name and colour).
            discardLocationData();
        }

        boolean newConnection = track || kind != WaypointKind.AZIMUTH;
        if (newConnection) {
            bearings.clear();
            chunk = null;
        }
        kind = WaypointKind.AZIMUTH;
        lastWaypointTime = Math.max(lastWaypointTime, timeSec);
        addBearing(new Bearing(ox, oz, angleRad, timeSec));
    }

    private void addBearing(Bearing bearing) {
        if (!bearings.isEmpty()) {
            Bearing last = bearings.get(bearings.size() - 1);
            // Multiple bearings sent from essentially the same spot cannot add range
            // information. Keep only the newest one for that spot.
            if (Math.hypot(bearing.ox() - last.ox(), bearing.oz() - last.oz()) < SAME_ORIGIN_EPSILON) {
                bearings.set(bearings.size() - 1, bearing);
                return;
            }
        }
        bearings.add(bearing);
        if (bearings.size() > MAX_BEARINGS) {
            bearings.remove(0);
        }
    }

    public void onChunk(int chunkX, int chunkZ, double timeSec, EstimateParams params) {
        ChunkSighting nextChunk = new ChunkSighting(chunkX, chunkZ, timeSec);
        if (isJumpTooFast(nextChunk.centerX(), nextChunk.centerZ(), timeSec, params, CHUNK_CENTER_TOLERANCE)) {
            discardLocationData();
        }

        kind = WaypointKind.CHUNK;
        lastWaypointTime = Math.max(lastWaypointTime, timeSec);
        bearings.clear();
        if (direct != null && !nextChunk.contains(direct.x(), direct.z())) {
            // The target was last seen in a different chunk before fresh chunk data arrived.
            direct = null;
        }
        chunk = nextChunk;
    }

    public void onBlockPosition(int blockX, int blockY, int blockZ, double timeSec, EstimateParams params) {
        double nx = blockX + 0.5;
        double nz = blockZ + 0.5;
        if (isJumpTooFast(nx, nz, timeSec, params, BLOCK_POSITION_TOLERANCE)) {
            discardLocationData();
        }

        kind = WaypointKind.POSITION;
        lastWaypointTime = Math.max(lastWaypointTime, timeSec);
        bearings.clear();
        chunk = null;
        direct = new DirectSighting(nx, blockY, nz, timeSec, true);
        rememberY(blockY, timeSec);
    }

    /**
     * Called every tick while the actual player entity is loaded. Seeing the entity is the
     * strongest possible information, so older bearings/chunks are discarded.
     */
    public void onEntitySeen(double x, double y, double z, double timeSec) {
        lastWaypointTime = Math.max(lastWaypointTime, timeSec);
        bearings.clear();
        // Keep a fresh chunk waypoint when one arrived just before the entity unloaded or
        // loaded (packets and entity add/remove can race by a tick). Otherwise the exact
        // sighting supersedes everything.
        if (kind != WaypointKind.CHUNK || chunk == null) {
            kind = WaypointKind.POSITION;
            chunk = null;
        }
        direct = new DirectSighting(x, y, z, timeSec, false);
        rememberY(y, timeSec);
        live = true;
        liveX = x;
        liveY = y;
        liveZ = z;
        estimate = new Estimate(true, x, z, false, 0.0, 0.0, 0.0, 0.0);
        estY = y;
        hasEstimate = true;
        hasReliable = true;
        reliableX = x;
        reliableZ = z;
    }

    public void clearLive() {
        live = false;
    }

    /**
     * Drops all old location evidence after a detected teleport/respawn/dimension change.
     * Identity (learned name, placeholder, colour) is kept.
     */
    private void discardLocationData() {
        bearings.clear();
        direct = null;
        chunk = null;
        kind = null;
        live = false;
        hasEstimate = false;
        estimate = Estimate.invalid();
        estY = 0.0;
        hasLastY = false;
        lastYTime = Double.NEGATIVE_INFINITY;
        hasReliable = false;
        lastWaypointTime = Double.NEGATIVE_INFINITY;
    }

    /** Whether the current estimate is backed by real observations and has a usable covariance. */
    private boolean canJudgeJump() {
        return hasEstimate && hasReliable && estimate != null && estimate.valid()
                && !estimate.usedFallback() && estimate.hasCovariance();
    }

    /** Checks whether the new fixed position is too far from the current guess for the elapsed time. */
    private boolean isJumpTooFast(double newX, double newZ, double timeSec, EstimateParams params, double extraTolerance) {
        if (!canJudgeJump()) {
            return false;
        }
        double dt = Math.max(0.0, timeSec - lastWaypointTime);
        double reach = params.maxTargetSpeed() * dt;
        double dx = newX - estimate.x();
        double dz = newZ - estimate.z();
        double distance = Math.hypot(dx, dz);
        if (distance < 1.0e-6) {
            return false;
        }
        double sigma = estimate.sigmaAlong(dx / distance, dz / distance);
        if (!Double.isFinite(sigma)) {
            return false;
        }
        double allowed = TELEPORT_BASE_TOLERANCE + extraTolerance + reach + TELEPORT_SIGMA_MULTIPLIER * sigma;
        return distance > allowed;
    }

    /**
     * Checks whether a new azimuth line jumps much faster than the target could have moved
     * from the current estimate. Compares the predicted direction to the new bearing at the
     * estimated range and allows for plausible target travel plus 3 sigma of estimate error.
     */
    private boolean bearingJumpTooFast(double ox, double oz, double angleRad, double timeSec, EstimateParams params) {
        if (!canJudgeJump()) {
            return false;
        }
        double dt = Math.max(0.0, timeSec - lastWaypointTime);
        double reach = params.maxTargetSpeed() * dt;

        double dx = estimate.x() - ox;
        double dz = estimate.z() - oz;
        double range = Math.hypot(dx, dz);
        if (range < 1.0e-6) {
            return false;
        }

        double dirX = -Math.sin(angleRad);
        double dirZ = Math.cos(angleRad);
        double dot = (dx * dirX + dz * dirZ) / range;
        double cosine = Math.max(-1.0, Math.min(1.0, dot));
        double sinHalf = Math.sqrt(Math.max(0.0, (1.0 - cosine) * 0.5));
        // Chord between the estimate and the point on the new bearing ray at the same range.
        double mismatch = 2.0 * range * sinHalf;

        // Angular mismatch comes from target motion perpendicular to the new bearing.
        double nx = -dirZ;
        double nz = dirX;
        double sigma = estimate.sigmaAlong(nx, nz);
        if (!Double.isFinite(sigma)) {
            return false;
        }

        double allowed = TELEPORT_BASE_TOLERANCE + reach + TELEPORT_SIGMA_MULTIPLIER * sigma;
        return mismatch > allowed;
    }

    private void rememberY(double y, double timeSec) {
        if (Double.isFinite(y)) {
            hasLastY = true;
            lastY = y;
            lastYTime = timeSec;
        }
    }

    public void reset() {
        bearings.clear();
        direct = null;
        chunk = null;
        kind = null;
        live = false;
        hasEstimate = false;
        estimate = Estimate.invalid();
        hasLastY = false;
        lastYTime = Double.NEGATIVE_INFINITY;
        hasReliable = false;
    }

    // ---------------------------------------------------------------------
    // Solving / queries
    // ---------------------------------------------------------------------

    public void prune(double nowSec, double halfLifeSeconds, double bearingTtlSeconds) {
        double maxAge = 12.0 * Math.max(0.1, halfLifeSeconds);
        double bearingMaxAge = Math.max(0.1, bearingTtlSeconds);
        while (!bearings.isEmpty() && nowSec - bearings.get(0).timeSec() > bearingMaxAge) {
            bearings.remove(0);
        }
        bearings.removeIf(bearing -> nowSec - bearing.timeSec() > bearingMaxAge);
        if (bearings.size() > MAX_BEARINGS) {
            bearings.subList(0, bearings.size() - MAX_BEARINGS).clear();
        }
        if (direct != null && nowSec - direct.timeSec() > maxAge) {
            direct = null;
        }
        if (chunk != null && nowSec - chunk.timeSec() > maxAge) {
            chunk = null;
        }
        if (hasLastY && nowSec - lastYTime > maxAge) {
            hasLastY = false;
        }
    }

    public void solve(double nowSec, EstimateParams params, double fallbackY, double halfLifeSeconds, long nowNanos) {
        prune(nowSec, halfLifeSeconds, params.bearingTtlSeconds());
        lastSolveNanos = nowNanos;

        SolveRequest request = new SolveRequest(
                List.copyOf(bearings),
                direct,
                chunk,
                hasEstimate,
                estimate.x(),
                estimate.z(),
                nowSec
        );
        Estimate solved = TriangulationSolver.solve(request, params);
        if (solved.valid() && solved.usedFallback() && hasReliable) {
            // We already know roughly how far away the target is from earlier real data, so
            // do not throw that away and jump back to the initial 1000 m guess.
            Bearing newest = newestBearing();
            if (newest != null) {
                double dirX = newest.dirX();
                double dirZ = newest.dirZ();
                double along = (reliableX - newest.ox()) * dirX + (reliableZ - newest.oz()) * dirZ;
                along = Math.max(1.0, Math.min(EstimateParams.WORLD_LIMIT, along));
                double x = newest.ox() + dirX * along;
                double z = newest.oz() + dirZ * along;
                solved = new Estimate(true, x, z, false, solved.baseline(), Double.NaN, Double.NaN, Double.NaN);
            } else {
                solved = new Estimate(true, reliableX, reliableZ, false, solved.baseline(), Double.NaN, Double.NaN, Double.NaN);
            }
        }
        if (!solved.valid() && hasEstimate) {
            // Keep the previous valid estimate rather than making the marker vanish if all
            // evidence expired between updates.
            solved = new Estimate(true, estimate.x(), estimate.z(), true, 0.0, estimate.covXX(), estimate.covXZ(), estimate.covZZ());
        }
        estimate = solved;
        hasEstimate = solved.valid();
        if (solved.valid() && !solved.usedFallback()) {
            hasReliable = true;
            reliableX = solved.x();
            reliableZ = solved.z();
        }
        estY = computeY(nowSec, fallbackY, halfLifeSeconds);
    }

    private Bearing newestBearing() {
        Bearing newest = null;
        for (Bearing bearing : bearings) {
            if (newest == null || bearing.timeSec() >= newest.timeSec()) {
                newest = bearing;
            }
        }
        return newest;
    }

    private double computeY(double nowSec, double fallbackY, double halfLifeSeconds) {
        if (live) {
            return liveY;
        }
        if (!hasLastY) {
            return fallbackY;
        }
        double age = Math.max(0.0, nowSec - lastYTime);
        double weight = Math.pow(0.5, age / Math.max(0.1, halfLifeSeconds));
        return fallbackY + (lastY - fallbackY) * weight;
    }

    public double estimateY(double nowSec, double fallbackY, double halfLifeSeconds) {
        return computeY(nowSec, fallbackY, halfLifeSeconds);
    }

    public boolean hasEstimate() {
        return hasEstimate && estimate != null && estimate.valid();
    }

    public Estimate estimate() {
        return estimate;
    }

    public boolean isLive() {
        return live;
    }

    public double liveX() {
        return liveX;
    }

    public double liveY() {
        return liveY;
    }

    public double liveZ() {
        return liveZ;
    }

    public double estY() {
        return estY;
    }

    public boolean usedFallback() {
        return estimate != null && estimate.usedFallback();
    }

    public int bearingCount() {
        return bearings.size();
    }

    public boolean hasDirect() {
        return direct != null;
    }

    public boolean hasChunk() {
        return chunk != null;
    }

    public long lastSolveNanos() {
        return lastSolveNanos;
    }

    public boolean hasLastY() {
        return hasLastY;
    }
}
