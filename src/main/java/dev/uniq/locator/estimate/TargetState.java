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

    /** Server re-sends an azimuth update only when the bearing changes by more than 0.5 degrees. */
    private static final double NO_UPDATE_ANGLE_RAD = 0.008726646;
    private static final double NO_UPDATE_TAN = Math.tan(NO_UPDATE_ANGLE_RAD);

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

    // Strongest "quiet" observation since the last azimuth packet: an observer position at
    // which the server was confirmed not to have sent a new bearing. quietRaw is the range
    // lower bound before allowing for target movement.
    private boolean hasQuietObservation;
    private double quietPar;
    private double quietPerp;
    private double quietRaw;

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
        hasQuietObservation = false;
        addBearing(new Bearing(ox, oz, angleRad, timeSec));
    }

    /**
     * Records an observer position where the server was confirmed not to have sent a new
     * azimuth bearing since the latest packet. Only the strongest such observation is kept.
     */
    public void addQuietObservation(double ox, double oz, double timeSec) {
        if (kind != WaypointKind.AZIMUTH) {
            return;
        }
        Bearing base = newestBearing();
        if (base == null || timeSec <= base.timeSec()) {
            return;
        }
        double qx = ox - base.ox();
        double qz = oz - base.oz();
        double dirX = base.dirX();
        double dirZ = base.dirZ();
        double par = qx * dirX + qz * dirZ;
        double perp = Math.abs(-qx * dirZ + qz * dirX);
        double raw = par + perp / NO_UPDATE_TAN;
        if (!hasQuietObservation || raw > quietRaw) {
            hasQuietObservation = true;
            quietPar = par;
            quietPerp = perp;
            quietRaw = raw;
        }
    }

    /**
     * Lower bound on the target's distance along the newest bearing ray implied by the
     * server staying silent while the observer moved. If the observer moved perpendicular
     * by B, the server would have sent an update for any range below roughly B/tan(0.5°).
     * A conservative allowance is made for the target moving since the last packet.
     */
    private double computeNoUpdateMinRange(double nowSec, EstimateParams params) {
        if (kind != WaypointKind.AZIMUTH || !hasQuietObservation) {
            return 0.0;
        }
        Bearing base = newestBearing();
        if (base == null) {
            return 0.0;
        }
        double age = Math.max(0.0, nowSec - base.timeSec());
        double targetTravel = params.driftSpeed() * age;
        double minRange;
        if (quietPerp <= targetTravel) {
            minRange = quietPar - targetTravel;
        } else {
            minRange = quietPar - targetTravel + (quietPerp - targetTravel) / NO_UPDATE_TAN;
        }
        return Math.max(0.0, minRange);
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
        hasQuietObservation = false;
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
        hasQuietObservation = false;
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
        hasQuietObservation = false;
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
        hasQuietObservation = false;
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
        hasQuietObservation = false;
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
        if (bearings.isEmpty()) {
            hasQuietObservation = false;
        }
        // Active POSITION and CHUNK waypoint connections are kept current by the server
        // (it sends an update whenever the target changes block/chunk), so they do not age
        // out while they are still the live observation for this target.
        if (direct != null && kind != WaypointKind.POSITION && nowSec - direct.timeSec() > maxAge) {
            direct = null;
        }
        if (chunk != null && kind != WaypointKind.CHUNK && nowSec - chunk.timeSec() > maxAge) {
            chunk = null;
        }
        if (hasLastY && kind != WaypointKind.POSITION && nowSec - lastYTime > maxAge) {
            hasLastY = false;
        }
    }

    public void solve(double nowSec, EstimateParams params, double fallbackY, double halfLifeSeconds, long nowNanos) {
        prune(nowSec, halfLifeSeconds, params.bearingTtlSeconds());
        lastSolveNanos = nowNanos;

        // A live POSITION waypoint carries the target's current block position, and a live
        // CHUNK waypoint carries its current chunk; the server notifies us when either
        // changes. Refresh their evidence time so the solver treats the current waypoint as
        // current position instead of slowly discarding it as stale memory.
        DirectSighting requestDirect = direct;
        if (kind == WaypointKind.POSITION && direct != null) {
            requestDirect = new DirectSighting(direct.x(), direct.y(), direct.z(), nowSec, direct.blockLevel());
        }
        ChunkSighting requestChunk = chunk;
        if (kind == WaypointKind.CHUNK && chunk != null) {
            requestChunk = new ChunkSighting(chunk.chunkX(), chunk.chunkZ(), nowSec);
        }

        SolveRequest request = new SolveRequest(
                List.copyOf(bearings),
                requestDirect,
                requestChunk,
                hasEstimate,
                estimate.x(),
                estimate.z(),
                nowSec
        );
        Estimate solved = TriangulationSolver.solve(request, params);
        Bearing newest = newestBearing();
        if (solved.valid() && solved.usedFallback() && hasReliable) {
            // We already know roughly how far away the target is from earlier real data, so
            // do not throw that away and jump back to the initial 1000 m guess.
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

        // Absence of angle updates while we moved is also evidence: it rules out target
        // positions closer than the implied minimum range along the newest bearing ray.
        double minRange = computeNoUpdateMinRange(nowSec, params);
        if (solved.valid() && newest != null && minRange > 0.0) {
            double dirX = newest.dirX();
            double dirZ = newest.dirZ();
            double along = (solved.x() - newest.ox()) * dirX + (solved.z() - newest.oz()) * dirZ;
            double required = solved.usedFallback() ? Math.max(minRange, params.fallbackDistance()) : minRange;
            if (along < required) {
                double pushed = Math.min(required, EstimateParams.WORLD_LIMIT);
                double x = clampWorld(newest.ox() + dirX * pushed);
                double z = clampWorld(newest.oz() + dirZ * pushed);
                solved = new Estimate(true, x, z, solved.usedFallback(), solved.baseline(),
                        Double.NaN, Double.NaN, Double.NaN);
            }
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

    private static double clampWorld(double value) {
        return Math.max(-EstimateParams.WORLD_LIMIT, Math.min(EstimateParams.WORLD_LIMIT, value));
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
        if (kind == WaypointKind.POSITION) {
            // Current block waypoint / live entity: the height is still the exact known one.
            return lastY;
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
