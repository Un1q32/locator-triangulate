# Locator Triangulator

A Meteor Client addon for Minecraft 26.3 that locates players from the locator bar and draws
tracers and nametags for them.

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
- **Before any range information exists** (for example right after joining, before moving),
  azimuth-only targets are assumed to be `fallback-distance` (default `1000` m) away along
  their bearing. The 1000 m guess is only used until two usable bearings or a position
  sighting exist.
- **Chunk waypoints** (within 332 blocks but outside render distance) place the target inside
  that chunk; **entity/block waypoints** (in render distance) provide an exact position.
- **Height** is taken from exact sightings. If no height has ever been seen, `fallback-y`
  (default `64`) is used. A remembered height fades toward the fallback over time.
- **Learned names** are kept for the session after a player leaves render distance, replacing
  the color-based placeholder (for example `Red`, `Aqua`, or `Dark Aqua #12C0D4`).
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

## Build

```
./gradlew build
```

The jar is written to `build/libs/locator-triangulator-1.0.0.jar` and installed in
`~/.local/share/PrismLauncher/instances/mainv5/minecraft/mods/`.
