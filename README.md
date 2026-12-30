# SnowRain

Replaces rain with snow on Paper 26.3.

While enabled, rainy Overworld chunks are temporarily changed to a snowy biome. Snow can fall and build up on the ground. Original biomes are restored when rain stops, the plugin is disabled, or SnowRain is turned off.

Original biome data is backed up to prevent data loss, including underground biomes.

## Installation

Place `SnowRain-1.0.0.jar` in `plugins/` and restart.

## Commands

Use `/snowrain` or `/sr`.

| Command | Description |
|---|---|
| `on` / `off` | Enable or disable SnowRain. |
| `toggle` | Toggle SnowRain. |
| `status` | Show current status. |
| `reload` | Reload config. |
| `debug [x z]` | Check biome information. |

**Permission:** `snowrain.toggle` (default: op).

## Configuration

File: `plugins/SnowRain/config.yml`

```yaml
enabled: false
snow-biome: SNOWY_PLAINS
only-while-raining: true
worlds: []
chunks-per-tick: 2
```

- `snow-biome`: Biome used for snow.
- `only-while-raining`: Restore biomes when rain stops.
- `worlds`: Worlds to affect. Empty means all Overworlds.
- `chunks-per-tick`: Chunks converted per tick.

Nether and End are always excluded.

## Build

Requires JDK 25+ and Maven.

```bash
mvn -B package
```
