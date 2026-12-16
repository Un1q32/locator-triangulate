package dev.uniq.locator.estimate;

/**
 * A chunk waypoint observation. The target is somewhere in the 16x16 column of this chunk.
 */
public record ChunkSighting(int chunkX, int chunkZ, double timeSec) {
    public static final double HALF_SIZE = 8.0;
    public static final double SIGMA = 16.0 / Math.sqrt(12.0);

    public double centerX() {
        return chunkX * 16.0 + HALF_SIZE;
    }

    public double centerZ() {
        return chunkZ * 16.0 + HALF_SIZE;
    }

    public double minX() {
        return chunkX * 16.0;
    }

    public double maxX() {
        return minX() + 16.0;
    }

    public double minZ() {
        return chunkZ * 16.0;
    }

    public double maxZ() {
        return minZ() + 16.0;
    }

    public boolean contains(double x, double z) {
        return x >= minX() && x < maxX() && z >= minZ() && z < maxZ();
    }
}
