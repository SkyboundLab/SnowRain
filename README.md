# SnowRain 1.0.0 — Paper 26.3

Replaces rain with snow, toggleable. Drop `SnowRain-1.0.0.jar` in `plugins/` and restart.

## Commands

- `/snowrain on` — turn it on (permission `snowrain.toggle`, default op)
- `/snowrain off` — turn it off, biomes restore immediately
- `/snowrain toggle` — same as `/snowrain` with no argument
- `/snowrain status` — toggle state, snow biome, chunks currently snowy
- `/snowrain reload` — reload `config.yml`
- `/snowrain debug [x z]` — biome at a position (surface, y=64, sea level, y=-60, y=200)
- Alias: `/sr`

The toggle persists in `plugins/SnowRain/config.yml` (`enabled: true/false`).

## How it works

Minecraft decides rain vs snow from the biome: a `plains` biome rains,
a `snowy_plains` biome snows. While SnowRain is on and it is raining,
loaded overworld chunks are temporarily swapped to the configured snow
biome (`SNOWY_PLAINS` by default). The client then renders the
precipitation as snow, and snow layers can form on the ground, because
that is vanilla behaviour for that biome — no fake particles.

When the rain stops, when you toggle it off, or when the plugin disables,
every swapped chunk is restored to its original biome.

## Details worth knowing

- **Only while raining (default).** `only-while-raining: true` in
  `config.yml` means biomes go back to normal as soon as the rain stops,
  even with the toggle on. Set it to `false` for a permanent winter mode.
- **Original biomes are saved per 4x4x4 cell**, not per column, so cave
  biomes underneath (dripstone, lush caves, …) survive the round trip.
  A backup file (`plugins/SnowRain/biomes-backup.yml`, run-length encoded)
  is kept so a crash mid-snow can still be restored on next start.
  It is deleted once everything is restored.
- **Fast path.** The swap goes straight to the chunk's biome palette
  via NMS reflection (MethodHandles), ~a few ms per chunk. If that path
  is unavailable on another Paper build it falls back to the Bukkit
  Block API automatically. Chunks are converted a few per tick,
  nearest players first, so rain starting does not freeze the server.
  Chunks no player can see are not re-sent (`refreshChunk` is skipped).
- **Worlds.** Every overworld (`NORMAL`) world by default; list names
  under `worlds:` in `config.yml` to limit it. Nether/End are always
  skipped — they have no rain.
- **Paper only.** Commands are registered with Paper's Brigadier
  `registerCommand` — Paper plugins do not support YAML command
  declarations in `paper-plugin.yml`, and `getCommand()` throws during
  startup for them.

## Config (`plugins/SnowRain/config.yml`)

```yaml
enabled: false
snow-biome: SNOWY_PLAINS   # any snowy biome, e.g. SNOWY_TAIGA, SNOWY_SLOPES
only-while-raining: true
worlds: []                 # empty = every overworld
chunks-per-tick: 2
```

## Build

Requires JDK 21+ and Maven, Paper API `26.3.build.244-stable`:

```bash
mvn -B package
# jar: target/snowrain-1.0.0.jar
```

## Live test (Paper 26.3-244, 2026-11-07)

Test server on port 25561, spawn in `lukewarm_ocean`, nearest plains
at (352, 69, 160) (forceloaded for the test).

- Clean enable, toggle OFF by default, NMS fast path available.
- `weather rain` + `/snowrain on`: 25 loaded chunks converted, plains
  at (352, 160) became `snowy_plains` at surface, y=64, sea level,
  y=-60 and y=200.
- `weather clear`: 25/25 restored to `plains` at all heights, backup
  file deleted.
- `/snowrain off` while still raining: same 25/25 restore.
- Toggle persists across restarts (`enabled` saved to config).
- No SnowRain errors in the log (the only ERROR lines are Paper's
  version fetcher failing against the sandbox proxy).

Bugs the test caught and fixed:
1. Paper plugins can't use `getCommand()` / YAML commands — switched
   to Brigadier `registerCommand` (first boot failed to enable).
2. `WeatherChangeEvent` fires *before* the weather changes, so
   `world.hasStorm()` still returns the old value — rain starting
   never converted until the handler used the event's target state.
3. NMS `get/setNoiseBiome` take *absolute quart* coordinates —
   passing chunk-local 0..95 shifted the swap 64 blocks up in Y.
4. `Method.invoke` per cell cost 60–210 ms/chunk — switched the
   per-cell calls to MethodHandles plus a Holder→Biome cache; now
   every chunk converts in under 50 ms with zero warnings.

Not verified with a real client: snow *rendering* is vanilla client
behaviour for a snowy biome, and snow-layer accumulation needs random
ticks, which only run near players — the test server had no players
online, so no snow layers formed there. On your server with players
around, layers will form as they do in any snowy biome.
