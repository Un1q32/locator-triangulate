package dev.uniq.locator.modules;

import dev.uniq.locator.estimate.EstimateParams;
import dev.uniq.locator.estimate.TargetState;
import dev.uniq.locator.estimate.WaypointKind;
import dev.uniq.locator.util.ColorNames;
import dev.uniq.locator.waypoint.RawWaypoint;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render2DEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.Renderer2D;
import meteordevelopment.meteorclient.renderer.text.TextRenderer;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.entity.EntityUtils;
import meteordevelopment.meteorclient.utils.render.NametagUtils;
import meteordevelopment.meteorclient.utils.render.RenderUtils;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Triangulates locator-bar player waypoints over time and renders a tracer + nametag for
 * each tracked player. Azimuth waypoints are accumulated as bearings while the observer
 * moves; chunk and direct entity sightings are used as soft, age-decaying anchors.
 */
public class LocatorTriangulator extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgRender = settings.createGroup("Render");
    private final SettingGroup sgColors = settings.createGroup("Colors");

    // ---------------------------------------------------------------------
    // General
    // ---------------------------------------------------------------------

    private final Setting<Double> fallbackDistance = sgGeneral.add(new DoubleSetting.Builder()
            .name("fallback-distance")
            .description("Distance to guess along the newest bearing while no usable pair of bearings or position sighting exists.")
            .defaultValue(1000)
            .min(1)
            .sliderRange(100, 5000)
            .build());

    private final Setting<Integer> fallbackY = sgGeneral.add(new IntSetting.Builder()
            .name("fallback-y")
            .description("Y coordinate to guess for a target when its height has never been seen.")
            .defaultValue(64)
            .min(-64)
            .max(320)
            .sliderRange(-64, 320)
            .build());

    private final Setting<Double> historyHalfLife = sgGeneral.add(new DoubleSetting.Builder()
            .name("history-half-life")
            .description("Seconds after which old bearings, sightings, and heights keep only half of their trust.")
            .defaultValue(30)
            .min(1)
            .sliderRange(5, 600)
            .build());

    private final Setting<Double> sampleLifetime = sgGeneral.add(new DoubleSetting.Builder()
            .name("sample-lifetime")
            .description("Seconds after which an old azimuth bearing sample is discarded.")
            .defaultValue(60)
            .min(5)
            .sliderRange(10, 300)
            .build());

    private final Setting<Double> driftSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("drift-speed")
            .description("How many blocks per second a remembered last-known position is assumed to be able to drift.")
            .defaultValue(4.0)
            .min(0)
            .sliderRange(0, 20)
            .build());

    private final Setting<Double> maxTargetSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("max-target-speed")
            .description("Fastest a target is assumed to move legitimately (blocks/second). Bigger locator-bar jumps discard all old data as a teleport.")
            .defaultValue(100)
            .min(1)
            .sliderRange(10, 500)
            .build());

    // ---------------------------------------------------------------------
    // Render
    // ---------------------------------------------------------------------

    private final Setting<Boolean> tracers = sgRender.add(new BoolSetting.Builder()
            .name("tracers")
            .description("Draw a tracer line to every located player.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> nametags = sgRender.add(new BoolSetting.Builder()
            .name("nametags")
            .description("Draw a nametag at every located player.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> onlyOutsideRenderDistance = sgRender.add(new BoolSetting.Builder()
            .name("only-outside-render-distance")
            .description("Skip the module's own nametag while the player is in render distance, where the normal nametag is already visible.")
            .defaultValue(true)
            .visible(() -> nametags.get())
            .build());

    private final Setting<Boolean> distanceNametag = sgRender.add(new BoolSetting.Builder()
            .name("distance-nametag")
            .description("Draw a second nametag above the name showing the distance in meters while the player is outside render distance.")
            .defaultValue(true)
            .visible(() -> nametags.get())
            .build());

    private final Setting<Double> scale = sgRender.add(new DoubleSetting.Builder()
            .name("scale")
            .description("Scale of the nametags.")
            .defaultValue(1.0)
            .min(0.1)
            .sliderRange(0.25, 3)
            .visible(() -> nametags.get())
            .build());

    private final Setting<Boolean> textShadow = sgRender.add(new BoolSetting.Builder()
            .name("text-shadow")
            .description("Draw text with a shadow.")
            .defaultValue(true)
            .visible(() -> nametags.get())
            .build());

    private final Setting<Integer> tracerAlpha = sgRender.add(new IntSetting.Builder()
            .name("tracer-alpha")
            .description("Opacity of tracer lines.")
            .defaultValue(200)
            .min(0)
            .max(255)
            .sliderRange(0, 255)
            .visible(() -> tracers.get())
            .build());

    private final Setting<SettingColor> backgroundColor = sgColors.add(new ColorSetting.Builder()
            .name("background-color")
            .description("Background color of the nametags.")
            .defaultValue(new SettingColor(0, 0, 0, 150))
            .visible(() -> nametags.get())
            .build());

    private final Setting<SettingColor> distanceColor = sgColors.add(new ColorSetting.Builder()
            .name("distance-color")
            .description("Text color of the distance nametag.")
            .defaultValue(new SettingColor(235, 235, 235, 255))
            .visible(() -> nametags.get() && distanceNametag.get())
            .build());

    // ---------------------------------------------------------------------

    private static final double OBSERVER_HISTORY_SECONDS = 5.0;

    private final Map<UUID, TargetState> targets = new LinkedHashMap<>();
    private final Map<UUID, String> knownNames = new LinkedHashMap<>();
    private final Queue<RawWaypoint> incomingPackets = new ConcurrentLinkedQueue<>();
    private final List<ObserverSample> observerHistory = new ArrayList<>();
    private final Vector3d nametagPos = new Vector3d();

    private boolean needsBootstrap = true;
    private Object lastDimension;

    public LocatorTriangulator() {
        super(Categories.Render, "locator-triangulator",
                "Triangulates player locations from the locator bar and shows them with tracers and nametags.");
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    @Override
    public void onActivate() {
        resetState(true);
    }

    @Override
    public void onDeactivate() {
        resetState(false);
    }

    @EventHandler
    private void onGameJoined(GameJoinedEvent event) {
        resetState(true);
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        resetState(true);
    }

    private void resetState(boolean bootstrap) {
        targets.clear();
        knownNames.clear();
        incomingPackets.clear();
        observerHistory.clear();
        needsBootstrap = bootstrap;
        lastDimension = null;
    }

    // ---------------------------------------------------------------------
    // Packet intake (network thread)
    // ---------------------------------------------------------------------

    @EventHandler
    private void onPacketReceive(PacketEvent.Receive event) {
        if (!(event.packet instanceof ClientboundTrackedWaypointPacket packet)) {
            return;
        }
        RawWaypoint raw = RawWaypoint.fromPacket(packet);
        if (raw != null) {
            incomingPackets.add(raw);
        }
    }

    // ---------------------------------------------------------------------
    // Main-thread state updates
    // ---------------------------------------------------------------------

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.level == null) {
            return;
        }

        Object dimension = mc.level.dimension();
        if (lastDimension == null) {
            lastDimension = dimension;
        } else if (!lastDimension.equals(dimension)) {
            targets.clear();
            incomingPackets.clear();
            observerHistory.clear();
            lastDimension = dimension;
            needsBootstrap = true;
        }

        double now = nowSec();
        recordObserverPosition(now);
        processIncoming(now);

        if (needsBootstrap) {
            needsBootstrap = false;
            if (targets.isEmpty()) {
                bootstrapFromWaypointManager();
                processIncoming(now);
            }
        }

        collectQuietObservations(now);
        updateTargets(now);
    }

    private void recordObserverPosition(double now) {
        if (mc.player == null) {
            return;
        }
        double x = mc.player.getX();
        double z = mc.player.getZ();
        if (!observerHistory.isEmpty()) {
            ObserverSample last = observerHistory.get(observerHistory.size() - 1);
            // Do not interpolate across a teleport/discontinuity in our own position.
            if (Math.hypot(x - last.x, z - last.z) > 8.0) {
                observerHistory.clear();
            }
        }
        observerHistory.add(new ObserverSample(now, x, z));
        double cutoff = now - OBSERVER_HISTORY_SECONDS;
        while (!observerHistory.isEmpty() && observerHistory.get(0).timeSec < cutoff) {
            observerHistory.remove(0);
        }
    }

    private ObserverPos observerPositionAt(double timeSec) {
        if (observerHistory.isEmpty()) {
            return null;
        }
        ObserverSample first = observerHistory.get(0);
        if (timeSec < first.timeSec) {
            return null;
        }
        ObserverSample last = observerHistory.get(observerHistory.size() - 1);
        if (timeSec >= last.timeSec) {
            return new ObserverPos(last.x, last.z);
        }
        for (int i = observerHistory.size() - 2; i >= 0; i--) {
            ObserverSample a = observerHistory.get(i);
            ObserverSample b = observerHistory.get(i + 1);
            if (timeSec >= a.timeSec && timeSec <= b.timeSec) {
                double span = b.timeSec - a.timeSec;
                double f = span > 1.0e-9 ? (timeSec - a.timeSec) / span : 1.0;
                return new ObserverPos(a.x + (b.x - a.x) * f, a.z + (b.z - a.z) * f);
            }
        }
        return null;
    }

    /**
     * Feeds confirmed "no update arrived" observer positions to azimuth targets. A position
     * only counts once enough time has passed for the server to have processed our movement
     * and for any resulting waypoint packet to have arrived (using ping plus a tick margin).
     */
    private void collectQuietObservations(double now) {
        if (mc.player == null) {
            return;
        }
        double pingSec = EntityUtils.getPing(mc.player) / 1000.0;
        double confirmDelay = Math.max(0.3, Math.min(2.0, pingSec * 1.5 + 0.25));
        double quietTime = now - confirmDelay;
        ObserverPos pos = observerPositionAt(quietTime);
        if (pos == null) {
            return;
        }
        for (TargetState target : targets.values()) {
            if (target.kind() != WaypointKind.AZIMUTH) {
                continue;
            }
            // Only positions after the latest azimuth packet's processing time are valid
            // silence for that packet's angle.
            if (quietTime <= target.lastWaypointTime() + 1.0e-6) {
                continue;
            }
            target.addQuietObservation(pos.x, pos.z, quietTime);
        }
    }

    private void processIncoming(double now) {
        if (mc.player == null) {
            incomingPackets.clear();
            return;
        }

        EstimateParams params = params();
        RawWaypoint raw;
        while ((raw = incomingPackets.poll()) != null) {
            if (raw.uuid().equals(mc.player.getUUID())) {
                continue;
            }

            if ("UNTRACK".equals(raw.operation())) {
                targets.remove(raw.uuid());
                continue;
            }

            TargetState target = targets.get(raw.uuid());
            if (target == null) {
                target = new TargetState(raw.uuid());
                String knownName = knownNames.get(raw.uuid());
                if (knownName != null) {
                    target.learnName(knownName);
                }
                targets.put(raw.uuid(), target);
            }

            updateLocatorColor(target, raw);

            WaypointKind kind = raw.kind();
            if (kind == null) {
                continue;
            }

            switch (kind) {
                case AZIMUTH -> target.onAzimuth(
                        mc.player.getX(), mc.player.getZ(), raw.angle(), now, "TRACK".equals(raw.operation()), params);
                case CHUNK -> target.onChunk(raw.chunkX(), raw.chunkZ(), raw.timeSec(), params);
                case POSITION -> target.onBlockPosition(raw.x(), raw.y(), raw.z(), raw.timeSec(), params);
            }
        }
    }

    private void bootstrapFromWaypointManager() {
        if (mc.player == null) {
            return;
        }
        ClientPacketListener connection = mc.getConnection();
        if (connection == null) {
            return;
        }
        connection.getWaypointManager().forEachWaypoint(mc.player, waypoint -> {
            RawWaypoint raw = RawWaypoint.fromWaypoint(waypoint, "TRACK");
            if (raw != null) {
                incomingPackets.add(raw);
            }
        });
    }

    private void updateLocatorColor(TargetState target, RawWaypoint raw) {
        if (raw.hasIconColor()) {
            target.setLocatorColor(raw.iconColor(), true);
        } else {
            target.setLocatorColor(fallbackLocatorColor(raw.uuid()), false);
        }
    }

    /**
     * Mirrors the vanilla locator bar fallback: a colour derived from the UUID hash at 90%
     * brightness. This keeps placeholder colours identical to the dots on the bar.
     */
    private static int fallbackLocatorColor(UUID uuid) {
        int argb = ARGB.color(255, uuid.hashCode());
        return ARGB.setBrightness(argb, 0.9f) & 0xFFFFFF;
    }

    private void updateTargets(double now) {
        if (mc.player == null || mc.level == null) {
            return;
        }

        long nowNanos = System.nanoTime();
        EstimateParams params = params();
        int guessY = fallbackY.get();
        double halfLife = historyHalfLife.get();

        for (TargetState target : targets.values()) {
            Player entity = mc.level.getPlayerByUUID(target.uuid);
            if (entity != null && entity != mc.player) {
                target.onEntitySeen(entity.getX(), entity.getY(), entity.getZ(), now);
            } else {
                if (target.isLive()) {
                    target.clearLive();
                }
                target.solve(now, params, guessY, halfLife, nowNanos);
            }

            String name = resolvePlayerListName(target.uuid);
            if ((name == null || name.isBlank()) && entity != null && entity != mc.player) {
                try {
                    name = entity.getGameProfile().name();
                } catch (RuntimeException ignored) {
                    // Fall through to the display name below.
                }
                if (name == null || name.isBlank()) {
                    name = entity.getName().getString();
                }
            }
            if (name != null && target.learnName(name)) {
                knownNames.put(target.uuid, name);
            }
        }
    }

    /**
     * Resolves a waypoint's UUID through the client player list. The locator-bar packet
     * only contains the UUID; the name arrives in the player-info packet and stays known
     * for players far outside render distance.
     */
    private String resolvePlayerListName(UUID uuid) {
        ClientPacketListener connection = mc.getConnection();
        if (connection == null) {
            return null;
        }
        PlayerInfo info = connection.getPlayerInfo(uuid);
        if (info == null || info.getProfile() == null) {
            return null;
        }
        return info.getProfile().name();
    }

    private EstimateParams params() {
        return new EstimateParams(
                historyHalfLife.get(),
                fallbackDistance.get(),
                driftSpeed.get(),
                sampleLifetime.get(),
                maxTargetSpeed.get()
        );
    }

    private static double nowSec() {
        return System.nanoTime() * 1.0e-9;
    }

    // ---------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (!tracers.get() || mc.player == null || mc.level == null) {
            return;
        }
        if (mc.gameRenderer.gameRenderState().guiRenderState.isHudHidden || RenderUtils.center == null) {
            return;
        }

        int alpha = tracerAlpha.get();
        if (alpha <= 0) {
            return;
        }

        double now = nowSec();
        int guessY = fallbackY.get();
        double halfLife = historyHalfLife.get();

        for (TargetState target : targets.values()) {
            if (!target.hasEstimate()) {
                continue;
            }

            Player entity = mc.level.getPlayerByUUID(target.uuid);
            if (entity != null && EntityUtils.isInRenderDistance(entity)) {
                // The player itself is visible with its normal nametag; no remote-location tracer needed.
                continue;
            }

            Vec3 targetPos = tracerTarget(target, event.tickDelta, now, guessY, halfLife);

            Color color = new Color(
                    ColorNames.red(target.colorRgb()),
                    ColorNames.green(target.colorRgb()),
                    ColorNames.blue(target.colorRgb()),
                    alpha
            );

            event.renderer.line(
                    RenderUtils.center.x, RenderUtils.center.y, RenderUtils.center.z,
                    targetPos.x, targetPos.y, targetPos.z,
                    color
            );
        }
    }

    /**
     * Endpoint used by both the 3D tracer and its on-screen 2D overlay: the nametag anchor
     * just above the target's head. Aiming at the player's body therefore still leaves a
     * visible tracer segment reaching up to the nametag.
     */
    private Vec3 tracerTarget(TargetState target, float tickDelta, double now, int guessY, double halfLife) {
        Player entity = mc.level.getPlayerByUUID(target.uuid);
        if (entity != null) {
            return new Vec3(
                    Mth.lerp(tickDelta, entity.xo, entity.getX()),
                    Mth.lerp(tickDelta, entity.yo, entity.getY()) + entity.getBbHeight() + 0.55,
                    Mth.lerp(tickDelta, entity.zo, entity.getZ())
            );
        }
        return new Vec3(
                target.estimate().x(),
                target.estimateY(now, guessY, halfLife) + 2.15,
                target.estimate().z()
        );
    }

    @EventHandler
    private void onRender2D(Render2DEvent event) {
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (mc.gameRenderer.gameRenderState().guiRenderState.isHudHidden) {
            return;
        }

        if (nametags.get()) {
            renderTargetNametags(event);
        }
        if (tracers.get() && tracerAlpha.get() > 0 && RenderUtils.center != null) {
            renderOnScreenTracers(event);
        }
    }

    private void renderTargetNametags(Render2DEvent event) {
        double now = nowSec();
        int guessY = fallbackY.get();
        double halfLife = historyHalfLife.get();
        double nametagScale = scale.get();
        boolean shadow = textShadow.get();
        boolean withDistance = distanceNametag.get();
        SettingColor background = backgroundColor.get();
        SettingColor distTextColor = distanceColor.get();
        Vec3 cameraPos = mc.gameRenderer.mainCamera().position();

        for (TargetState target : targets.values()) {
            if (!target.hasEstimate()) {
                continue;
            }

            Player entity = mc.level.getPlayerByUUID(target.uuid);
            boolean inRenderDistance = entity != null && EntityUtils.isInRenderDistance(entity);
            if (inRenderDistance && onlyOutsideRenderDistance.get()) {
                // The vanilla (or Meteor) nametag above the real player is already the
                // "normal" nametag in this case; drawing a second copy would overlap it.
                continue;
            }

            double x;
            double feetY;
            double z;
            double tagY;

            if (entity != null) {
                x = Mth.lerp(event.tickDelta, entity.xo, entity.getX());
                feetY = Mth.lerp(event.tickDelta, entity.yo, entity.getY());
                z = Mth.lerp(event.tickDelta, entity.zo, entity.getZ());
                tagY = feetY + entity.getBbHeight() + 0.55;
            } else {
                x = target.estimate().x();
                feetY = target.estimateY(now, guessY, halfLife);
                z = target.estimate().z();
                tagY = feetY + 2.15;
            }

            nametagPos.set(x, tagY, z);
            if (!NametagUtils.to2D(nametagPos, nametagScale)) {
                continue;
            }
            // Keep distant tags legible: NametagUtils shrinks them to 0.5x at long range.
            NametagUtils.scale = Math.max(NametagUtils.scale, nametagScale * 0.75);

            String name = target.displayName();
            boolean showDistance = withDistance && !inRenderDistance;
            String distanceText = null;
            if (showDistance) {
                double distance = Math.sqrt(cameraPos.distanceToSqr(x, feetY + 1.0, z));
                distanceText = Math.round(distance) + " m";
            }

            NametagUtils.begin(nametagPos, event.graphics);
            renderNametags(event, name, target.colorRgb(), distanceText, background, distTextColor, shadow);
            NametagUtils.end(event.graphics);
        }
    }

    /**
     * Draws a 2D copy of the crosshair tracer on top of nametags/HUD. It covers on-screen
     * targets (where the nametag could hide the short 3D line) and continues to the screen
     * edge for targets in front of or behind the camera, following Meteor Tracers' off-screen
     * projection approach for behind-camera points.
     */
    private void renderOnScreenTracers(Render2DEvent event) {
        Vector3d crosshair = new Vector3d(RenderUtils.center.x, RenderUtils.center.y, RenderUtils.center.z);
        if (!NametagUtils.to2D(crosshair, 1.0, false, false)) {
            return;
        }

        double now = nowSec();
        int guessY = fallbackY.get();
        double halfLife = historyHalfLife.get();
        int alpha = tracerAlpha.get();

        for (TargetState target : targets.values()) {
            if (!target.hasEstimate()) {
                continue;
            }

            Player entity = mc.level.getPlayerByUUID(target.uuid);
            if (entity != null && EntityUtils.isInRenderDistance(entity)) {
                continue;
            }

            Vec3 targetPos = tracerTarget(target, event.tickDelta, now, guessY, halfLife);
            Vector3d projected = new Vector3d(targetPos.x, targetPos.y, targetPos.z);

            double dx;
            double dy;
            if (NametagUtils.to2D(projected, 1.0, false, false)) {
                // In front of the camera, on or off screen. Off-screen projections still point
                // in the right direction, so the line clips naturally at the screen edge.
                dx = projected.x - crosshair.x;
                dy = projected.y - crosshair.y;
                double length = Math.hypot(dx, dy);
                if (!Double.isFinite(length)) {
                    continue;
                }
                // Avoid huge coordinates very close to 90 degrees off-axis; direction is enough.
                if (length > 10000.0) {
                    dx = dx / length * 10000.0;
                    dy = dy / length * 10000.0;
                }
            } else {
                // Behind the camera: mirror the projection like Meteor's Tracers off-screen
                // mode (NametagUtils.to2D(..., allowBehind = true)) and draw along that ray.
                projected.set(targetPos.x, targetPos.y, targetPos.z);
                if (!NametagUtils.to2D(projected, 1.0, false, true)) {
                    continue;
                }
                dx = projected.x - crosshair.x;
                dy = projected.y - crosshair.y;
                double length = Math.hypot(dx, dy);
                if (!Double.isFinite(length) || length < 1.0e-4) {
                    continue;
                }
                dx = dx / length * 10000.0;
                dy = dy / length * 10000.0;
            }

            Color color = new Color(
                    ColorNames.red(target.colorRgb()),
                    ColorNames.green(target.colorRgb()),
                    ColorNames.blue(target.colorRgb()),
                    alpha
            );

            NametagUtils.scale = 1.0;
            NametagUtils.begin(crosshair, event.graphics);
            Renderer2D.COLOR.begin();
            Renderer2D.COLOR.line(0.0, 0.0, dx, dy, color);
            Renderer2D.COLOR.render();
            NametagUtils.end(event.graphics);
        }
    }

    private void renderNametags(Render2DEvent event, String name, int rgb, String distanceText,
                                SettingColor background, SettingColor distanceTextColor, boolean shadow) {
        TextRenderer text = TextRenderer.get();
        int readable = ColorNames.readableRgb(rgb);
        Color nameColor = new Color(ColorNames.red(readable), ColorNames.green(readable), ColorNames.blue(readable), 255);

        double padX = 2.0;
        double padY = 1.25;
        double gap = 2.0;

        double nameWidth = text.getWidth(name, shadow);
        double nameHeight = text.getHeight(shadow);
        double nameBoxWidth = nameWidth + padX * 2.0;
        double nameBoxHeight = nameHeight + padY * 2.0;
        double nameBoxLeft = -nameBoxWidth * 0.5;
        double nameBoxTop = -nameBoxHeight;

        double distBoxLeft = 0;
        double distBoxTop = 0;
        double distBoxWidth = 0;
        double distBoxHeight = 0;
        double distWidth = 0;
        if (distanceText != null) {
            distWidth = text.getWidth(distanceText, shadow);
            double distHeight = text.getHeight(shadow);
            distBoxWidth = distWidth + padX * 2.0;
            distBoxHeight = distHeight + padY * 2.0;
            distBoxLeft = -distBoxWidth * 0.5;
            distBoxTop = nameBoxTop - gap - distBoxHeight;
        }

        Renderer2D.COLOR.begin();
        Renderer2D.COLOR.quad(nameBoxLeft, nameBoxTop, nameBoxWidth, nameBoxHeight, background);
        if (distanceText != null) {
            Renderer2D.COLOR.quad(distBoxLeft, distBoxTop, distBoxWidth, distBoxHeight, background);
        }
        Renderer2D.COLOR.render();

        text.beginBig(event.graphics);
        text.render(name, nameBoxLeft + padX, nameBoxTop + padY, nameColor, shadow);
        if (distanceText != null) {
            text.render(distanceText, distBoxLeft + padX, distBoxTop + padY, distanceTextColor, shadow);
        }
        text.end();
    }

    @Override
    public String getInfoString() {
        return Integer.toString(targets.size());
    }

    private record ObserverSample(double timeSec, double x, double z) {
    }

    private record ObserverPos(double x, double z) {
    }
}
