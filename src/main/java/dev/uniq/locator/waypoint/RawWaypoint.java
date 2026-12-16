package dev.uniq.locator.waypoint;

import com.mojang.datafixers.util.Either;
import dev.uniq.locator.estimate.WaypointKind;
import net.minecraft.core.Vec3i;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.waypoints.TrackedWaypoint;
import net.minecraft.world.waypoints.Waypoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable snapshot of a locator-bar waypoint packet. Packets arrive on the network thread,
 * so everything we need is copied out immediately and handed to the client thread through a
 * queue.
 */
public record RawWaypoint(
        String operation,
        UUID uuid,
        boolean hasIconColor,
        int iconColor,
        WaypointKind kind,
        float angle,
        int x,
        int y,
        int z,
        int chunkX,
        int chunkZ,
        double timeSec
) {
    private static final Logger LOG = LoggerFactory.getLogger("LocatorTriangulator");

    private static final Field AZIMUTH_ANGLE = findField("net.minecraft.world.waypoints.TrackedWaypoint$AzimuthWaypoint", "angle");
    private static final Field CHUNK_POS = findField("net.minecraft.world.waypoints.TrackedWaypoint$ChunkWaypoint", "chunkPos");
    private static final Field VECTOR = findField("net.minecraft.world.waypoints.TrackedWaypoint$Vec3iWaypoint", "vector");

    public static RawWaypoint fromPacket(ClientboundTrackedWaypointPacket packet) {
        Object operation = packet.operation();
        String opName = operation == null ? "UPDATE" : operation.toString();
        return fromWaypoint(packet.waypoint(), opName);
    }

    public static RawWaypoint fromWaypoint(TrackedWaypoint waypoint, String operation) {
        if (waypoint == null) {
            return null;
        }
        Either<UUID, String> identifier = waypoint.id();
        Optional<UUID> left = identifier == null ? Optional.empty() : identifier.left();
        if (left.isEmpty()) {
            // Named/string waypoints are not players.
            return null;
        }
        UUID uuid = left.get();
        double now = System.nanoTime() * 1.0e-9;

        if ("UNTRACK".equals(operation)) {
            return new RawWaypoint(operation, uuid, false, 0, null, 0, 0, 0, 0, 0, 0, now);
        }

        Waypoint.Icon icon = waypoint.icon();
        boolean hasColor = icon != null && icon.color != null && icon.color.isPresent();
        int iconColor = hasColor ? icon.color.get() & 0xFFFFFF : 0;

        String className = waypoint.getClass().getName();
        try {
            if (className.endsWith("$AzimuthWaypoint")) {
                if (AZIMUTH_ANGLE == null) {
                    return null;
                }
                float angle = AZIMUTH_ANGLE.getFloat(waypoint);
                return new RawWaypoint(operation, uuid, hasColor, iconColor, WaypointKind.AZIMUTH,
                        angle, 0, 0, 0, 0, 0, now);
            }
            if (className.endsWith("$ChunkWaypoint")) {
                if (CHUNK_POS == null) {
                    return null;
                }
                ChunkPos pos = (ChunkPos) CHUNK_POS.get(waypoint);
                return new RawWaypoint(operation, uuid, hasColor, iconColor, WaypointKind.CHUNK,
                        0, 0, 0, 0, pos.x(), pos.z(), now);
            }
            if (className.endsWith("$Vec3iWaypoint")) {
                if (VECTOR == null) {
                    return null;
                }
                Vec3i vector = (Vec3i) VECTOR.get(waypoint);
                return new RawWaypoint(operation, uuid, hasColor, iconColor, WaypointKind.POSITION,
                        0, vector.getX(), vector.getY(), vector.getZ(), 0, 0, now);
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            LOG.warn("Failed to read locator waypoint data for {}", uuid, exception);
        }
        return null;
    }

    private static Field findField(String className, String fieldName) {
        try {
            Class<?> type = Class.forName(className);
            Field field = type.getDeclaredField(fieldName);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            LOG.warn("Could not access locator waypoint field {}.{}", className, fieldName, exception);
            return null;
        }
    }
}
