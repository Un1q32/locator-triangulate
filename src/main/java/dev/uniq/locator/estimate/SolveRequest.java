package dev.uniq.locator.estimate;

import java.util.List;

/**
 * All horizontal evidence collected for one target.
 */
public record SolveRequest(
        List<Bearing> bearings,
        DirectSighting direct,
        ChunkSighting chunk,
        boolean hasPrevious,
        double previousX,
        double previousZ,
        double nowSec
) {
}
