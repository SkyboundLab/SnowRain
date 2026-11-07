package dev.snowrain;

import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.weather.ThunderChangeEvent;
import org.bukkit.event.weather.WeatherChangeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.List;
import java.util.Locale;

/**
 * SnowRain — replaces rain with snow, toggleable with /snowrain.
 *
 * Rain vs snow is decided by the biome, so while the toggle is on and it
 * rains, loaded overworld chunks are temporarily swapped to a snowy biome
 * (see BiomeSwapper). When the rain stops, the toggle goes off, or the
 * plugin disables, the original biomes are restored.
 */
public class SnowRainPlugin extends JavaPlugin implements Listener {

    private boolean enabled;
    private Biome snowBiome = Biome.SNOWY_PLAINS;
    private boolean onlyWhileRaining = true;
    private List<String> worldNames = List.of();
    private int chunksPerTick = 2;

    private BiomeSwapper swapper;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadConfig();
        swapper = new BiomeSwapper(this);
        getServer().getPluginManager().registerEvents(this, this);
        // Paper plugins must register commands via registerCommand, not
        // getCommand()/plugin.yml — getCommand throws during startup.
        registerCommand("snowrain", "Toggle rain-to-snow on or off",
                List.of("sr"), new SnowRainCommand(this));

        int leftover = swapper.loadBackupFile();
        if (leftover > 0 && !isSnowActiveAnywhere()) {
            // Previous run crashed mid-snow and it is not raining now:
            // restore the stranded chunks once worlds are ready.
            getServer().getScheduler().runTaskLater(this, () -> swapper.restoreAllLoaded(), 40L);
        }

        new BukkitRunnable() {
            @Override
            public void run() {
                swapper.tick();
            }
        }.runTaskTimer(this, 2L, 2L);

        // If we start up already enabled and already raining, convert now.
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!enabled) return;
            for (World world : getServer().getWorlds()) {
                if (isTargetWorld(world) && isSnowActive(world)) {
                    swapper.convertAllLoaded(world);
                }
            }
        }, 40L);

        getLogger().info("SnowRain enabled. Toggle is " + (enabled ? "ON" : "OFF")
                + ", snow biome " + snowBiome.getKey() + ", only-while-raining=" + onlyWhileRaining + ".");
    }

    @Override
    public void onDisable() {
        if (swapper != null) {
            swapper.restoreAllNow();
        }
        getLogger().info("SnowRain disabled, original biomes restored.");
    }

    private void loadConfig() {
        reloadConfig();
        enabled = getConfig().getBoolean("enabled", false);
        onlyWhileRaining = getConfig().getBoolean("only-while-raining", true);
        worldNames = getConfig().getStringList("worlds");
        chunksPerTick = Math.max(1, getConfig().getInt("chunks-per-tick", 2));
        String name = getConfig().getString("snow-biome", "SNOWY_PLAINS");
        Biome parsed = parseBiome(name);
        if (parsed == null) {
            getLogger().warning("SnowRain: unknown snow-biome '" + name + "', falling back to SNOWY_PLAINS.");
            parsed = Biome.SNOWY_PLAINS;
        }
        snowBiome = parsed;
    }

    public void reloadSnowRainConfig() {
        loadConfig();
        // Re-evaluate the world state against the new settings.
        for (World world : getServer().getWorlds()) {
            if (!isTargetWorld(world)) continue;
            if (isSnowActive(world)) {
                swapper.convertAllLoaded(world);
            } else {
                swapper.restoreAllLoaded();
            }
        }
    }

    private static Biome parseBiome(String name) {
        if (name == null) return null;
        String key = name.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        if (!key.contains(":")) key = "minecraft:" + key;
        return Registry.BIOME.get(NamespacedKey.fromString(key));
    }

    public boolean isEnabledToggle() {
        return enabled;
    }

    public Biome snowBiome() {
        return snowBiome;
    }

    public boolean onlyWhileRaining() {
        return onlyWhileRaining;
    }

    public int chunksPerTick() {
        return chunksPerTick;
    }

    public BiomeSwapper swapper() {
        return swapper;
    }

    public boolean isTargetWorld(World world) {
        if (world.getEnvironment() != World.Environment.NORMAL) return false;
        return worldNames.isEmpty() || worldNames.contains(world.getName());
    }

    /** Should this world be snowy right now? */
    public boolean isSnowActive(World world) {
        if (!enabled) return false;
        if (!isTargetWorld(world)) return false;
        return !onlyWhileRaining || world.hasStorm();
    }

    private boolean isSnowActiveAnywhere() {
        for (World world : getServer().getWorlds()) {
            if (isSnowActive(world)) return true;
        }
        return false;
    }

    public void setSnowEnabled(boolean on) {
        if (enabled == on) return;
        enabled = on;
        getConfig().set("enabled", on);
        saveConfig();
        if (on) {
            getLogger().info("SnowRain toggled ON.");
            for (World world : getServer().getWorlds()) {
                if (isSnowActive(world)) swapper.convertAllLoaded(world);
            }
        } else {
            getLogger().info("SnowRain toggled OFF, restoring biomes.");
            swapper.restoreAllLoaded();
        }
    }

    // ---- Events ----

    @EventHandler
    public void onWeatherChange(WeatherChangeEvent event) {
        World world = event.getWorld();
        if (!enabled || !isTargetWorld(world)) return;
        // NOTE: this event fires BEFORE the weather actually changes, so
        // world.hasStorm() still returns the OLD value here — do not use
        // isSnowActive() (which reads hasStorm). Use the event's target
        // state instead. That was a real bug: rain starting never converted
        // anything until something else re-triggered it.
        if (event.toWeatherState()) {
            // Rain starting.
            getLogger().info("SnowRain: rain started in " + world.getName() + ", swapping biomes to snow.");
            swapper.convertAllLoaded(world);
        } else if (onlyWhileRaining) {
            // Rain stopping. Thunder needs rain, so it stops with it.
            getLogger().info("SnowRain: rain stopped in " + world.getName() + ", restoring biomes.");
            swapper.restoreAllLoaded();
        }
    }

    @EventHandler
    public void onThunderChange(ThunderChangeEvent event) {
        World world = event.getWorld();
        if (!enabled || !isTargetWorld(world)) return;
        // Same pre-change caveat as above: use the event's target state.
        if (event.toThunderState()) {
            swapper.convertAllLoaded(world);
        } else if (onlyWhileRaining && !world.hasStorm()) {
            swapper.restoreAllLoaded();
        }
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        World world = event.getWorld();
        if (!isTargetWorld(world)) return;
        BiomeSwapper.ChunkCoord coord = new BiomeSwapper.ChunkCoord(
                world.getName(), world.getUID(), event.getChunk().getX(), event.getChunk().getZ());
        if (swapper.isConverted(coord)) {
            // Already snowy on disk; keep it snowy if still active, else restore.
            if (!isSnowActive(world)) swapper.queueRestore(coord);
        } else if (isSnowActive(world)) {
            swapper.queueConvert(coord);
        }
    }
}
