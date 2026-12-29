# Locator Triangulator

A Meteor Client addon for Minecraft 26.3 and 26.4.1 (same jar) that locates players from the
locator bar and draws tracers and nametags for them.

## Usage

Enable **Locator Triangulator** from Meteor's Render category, or run:

```
.toggle locator-triangulator
```

## Behaviour

- **Azimuth waypoints** (targets beyond 332 blocks) are accumulated as bearing lines as you
  move. The position is solved with age-weighted linear least squares (`A = I - d d^T`); it
  updates as soon as two non-parallel bearings exist, with no minimum-distance or
  uncertainty cutoff. Bearings older than `sample-lifetime` (default `60` s) are discarded,
  and stale bearings from before a target moved are dropped when they disagree with the
  newest bearings.
- **Silence from the server is useful evidence:** after an azimuth packet, the next update is
  only sent if the bearing changes by more than `0.5°`. Once enough time (ping plus margin)
  has passed to confirm that an observer position did not trigger an update, that position is
  recorded as a “quiet” observation. Moving `B` blocks sideways without an update rules out
  targets closer than roughly `B / tan(0.5°)` along the newest bearing; diagonal moves are
  handled with the full geometry. This gives a minimum-range bound that pushes the 1000 m
  fallback (and any projected/closer estimate) outward. A conservative allowance based on
  `drift-speed` is subtracted over time to account for the target itself moving, and the
  bound is cleared whenever a new angle packet arrives.
- **Before any range information exists** (for example right after joining, before moving),
  azimuth-only targets are assumed to be `fallback-distance` (default `1000` m) away along
  their bearing. The 1000 m guess is only used until two usable bearings, a position
  sighting, or a confirmed silent-movement lower bound exists.
- **Chunk waypoints** (within 332 blocks but outside render distance) place the target inside
  that chunk; **entity/block waypoints** (in render distance) provide an exact position.
- **Height** is taken from exact sightings. If no height has ever been seen, `fallback-y`
  (default `64`) is used. A remembered height fades toward the fallback over time.
- **Learned names** are resolved from the waypoint UUID through the client player list (or a
  seen entity) and kept for the session after a player leaves render distance, replacing the
  color-based placeholder (for example `Red`, `Aqua`, or `Dark Aqua #12C0D4`).
- **Outside render distance** a target gets a tracer, a name/placeholder nametag, and a second
  nametag above it with the distance in meters. Inside render distance the tracer and distance
  tag are hidden and the normal nametag is used (our own duplicate nametag is skipped with
  `only-outside-render-distance`).
- **Last known positions** from entities, block waypoints, and chunks are soft priors, not
  hard truth: their weight decays with `history-half-life` and their possible drift grows with
  `drift-speed`.
- **Teleports, respawns, and dimension changes:** every new waypoint is checked against the
  current estimate using the estimated covariance and `max-target-speed` (default `100`
  blocks/s). If an azimuth line, chunk, or block position jumps farther than the target could
  plausibly have travelled since the last observation, all old location data (bearings, last
  known position/chunk, remembered height) is discarded; only the learned name and colour are
  kept. Untracked targets (death, logging out, Nether travel) are removed entirely and start
  fresh when they reappear, while remembered names survive the session.

## Locator bar packets and accuracy limits

These are the facts from the Minecraft 26.3 server (`ServerWaypointManager`,
`WaypointTransmitter`, `ServerGamePacketListenerImpl`) and the equivalent 26.4 classes:

- **Azimuth waypoint:** only sent while the source player is more than `332` blocks
  (3D Euclidean distance) from the receiving `ServerPlayer`. It contains **only** a float
  bearing angle in radians (from the receiver's server-side position to the target). The
  server only re-sends it when the angle changes by more than `0.5°`
  (`0.008726646` rad). There are no coordinates in this packet.
- **Chunk waypoint:** when the target is within `332` blocks but its chunk is outside the
  receiver's `ChunkTrackingView`, the server sends the target's chunk X/Z (16x16 column, no Y).
- **Block waypoint:** when the target is within `332` blocks **and** its chunk is inside the
  receiver's chunk-tracking view, the server sends the target's exact integer block position
  (`x, y, z` from `source.blockPosition()`). The tracker uses that directly; when the actual
  player entity is loaded, the client uses its live float position instead. The tracking-view
  radius is `clamp(client requested view distance, 2, server view-distance)` chunks; the
  server caps `view-distance` at 32, so on typical servers exact block waypoints start at
  roughly `view-distance * 16` blocks and never beyond `332`.
- **Why Freecam changes the HUD but not the data:** Meteor's Freecam only moves the client
  camera (`CameraMixin`/`Freecam.pos`); it sends no position packets. The vanilla locator bar
  draws dots relative to that camera (relative yaw for azimuth dots, and camera position for
  chunk/block dots, hence parallax). The server continues computing every packet from your
  real `ServerPlayer` position. This addon records bearing origins from `mc.player`, so Freecam
  movement does not create fake observations.

### Can a client make the server report other positions?

Only by changing its actual server-side `ServerPlayer` position with accepted movement
packets. The vanilla 26.3 limits are:

- One position packet per tick unless each is separated by `ServerboundClientTickEndPacket`
  (otherwise the server disconnects for invalid movement).
- `movedDist - expectedDist` is compared against `metersPerTick * deltaPackets` using **squared**
  block distance. Normal movement allows about `10` blocks/tick for one packet/tick, or
  `sqrt(500) ≈ 22.36` blocks/tick if five movement packets are batched per server tick
  (`elytra_movement_check`: `sqrt(1500) ≈ 38.7` blocks/tick). `player_movement_check=false`,
  the singleplayer owner, or a dimension change disables this check.
- "Moved wrongly" rejects survival movements that collide within `0.0625` squared blocks
  (`0.25` blocks) of the requested position unless creative/spectator/noPhysics; being
  airborne with no blocks nearby for more than 80 ticks (about 4 s) kicks for floating unless
  flying/spectator/levitation/elytra is allowed.
- On Paper, `anticheat.movedTooQuicklyMultiplier` defaults to `10` and the threshold is
  `max(100, (multiplier * deltaPackets * speed)^2)`. With five batched packets per tick that
  is up to `50` blocks/tick, but Paper's default incoming-packet limiter (`500` packets per
  `7` s) and `PlayerFailMoveEvent` plugins can reject or kick the burst; `allowedPlayerTicks`
  also permits larger bursts after idle. `chunks.prevent-moving-into-unloaded-chunks` defaults
  to `false` on current Paper.

So the server **can** be made to send a target's exact block position by moving your
server-side player into its chunk view, or to produce extra azimuths by moving along a path
in accepted steps. It is not an instant "ask for angles from every corner" oracle: covering
10 km at the vanilla per-tick limit takes tens of seconds each way, moves your real
server-side player around, loads chunks along the path, desyncs your client, and can be
rejected or punished by movement checks, Paper events, plugins, and anti-cheats. This addon
therefore uses the unmodified receiver position and extracts the maximum legitimate accuracy
from the waypoint types above (exact block positions immediately, with active waypoint
positions kept current; linear least-squares triangulation for azimuth-only targets).

## Build

```
./gradlew build
```

The jar is written to `build/libs/locator-triangulator-1.0.0.jar` and installed in
`~/.local/share/PrismLauncher/instances/mainv5/minecraft/mods/`.
