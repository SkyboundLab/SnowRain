# SnowRain

Replaces rain with snow, toggleable. Paper 26.3.

Minecraft decides rain vs snow from the biome, so while SnowRain is on and it is raining, loaded overworld chunks are swapped to a snowy biome (`SNOWY_PLAINS` by default). The client then renders snow, and snow layers can form on the ground. When the rain stops, the toggle goes off, or the plugin disables, every swapped chunk is restored to its original biome.

Originals are saved per 4x4x4 biome cell, so cave biomes underneath survive the round trip, and a backup file (`biomes-backup.yml`) covers a crash mid-snow. Conversion is spread over ticks, nearest players first, so rain starting does not freeze the server.

## Install

Drop `SnowRain-1.0.0.jar` in `plugins/` and restart.

## Commands

- `/snowrain on` / `off` / `toggle` (permission `snowrain.toggle`, default op)
- `/snowrain status`: toggle state, snow biome, snowy chunk counts
- `/snowrain reload`: reload config.yml
- `/snowrain debug [x z]`: biome at a position
- Alias: `/sr`

The toggle persists in `plugins/SnowRain/config.yml`.

## Config

```yaml
enabled: false
snow-biome: SNOWY_PLAINS   # any snowy biome, e.g. SNOWY_TAIGA, SNOWY_SLOPES
only-while-raining: true   # false = permanent winter while toggled on
worlds: []                 # empty = every overworld (Nether/End are always skipped)
chunks-per-tick: 2
```

Paper only: commands are registered with Brigadier in code, not in paper-plugin.yml.

## Build

`mvn -B package` (JDK 25+, Maven, Paper API `26.3.build.244-stable`).
