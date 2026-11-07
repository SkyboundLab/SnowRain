package dev.snowrain;

import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Swaps loaded chunks to the snow biome while it rains and restores them
 * afterwards. Original biomes are saved per 4x4x4 biome cell, so cave
 * biomes underneath (dripstone, lush caves, ...) survive the round trip —
 * restoring a column to a single biome would have destroyed them.
 *
 * All Bukkit calls happen on the main thread. Conversion/restoration is
 * spread over ticks (chunks-per-tick) so rain starting does not freeze
 * the server, and chunks nearest a player are converted first so the
 * snow appears where people are looking.
 */
public class BiomeSwapper {

    public record ChunkCoord(String worldName, UUID worldId, int x, int z) {
        String key() {
            return worldName + ":" + x + "," + z;
        }
    }

    private static final class ChunkBackup {
        final ChunkCoord coord;
        final int minY;
        final int maxY;
        /**
         * Flat per-cell originals, column-major index:
         * ((qx * 4 + qz) * quarts) + qy — so a column's cells are contiguous
         * and the backup file's run-length encoding stays short (a column is
         * usually one biome all the way down).
         */
        final Biome[] originals;
        /** NMS Holders for the same cells, or null when the Bukkit path was used. */
        final Object[] holders;

        ChunkBackup(ChunkCoord coord, int minY, int maxY, Biome[] originals, Object[] holders) {
            this.coord = coord;
            this.minY = minY;
            this.maxY = maxY;
            this.originals = originals;
            this.holders = holders;
        }
    }

    private final SnowRainPlugin plugin;
    private final Logger log;
    private final File backupFile;
    private final NmsBiomeAccess nms;

    /** Backups for chunks currently swapped to snow (on disk + in memory). */
    private final Map<String, ChunkBackup> backups = new HashMap<>();
    private final Deque<ChunkCoord> convertQueue = new ArrayDeque<>();
    private final Deque<ChunkCoord> restoreQueue = new ArrayDeque<>();
    private final Set<String> queuedConvert = new HashSet<>();
    private final Set<String> queuedRestore = new HashSet<>();

    private long convertedTotal = 0;
    private long restoredTotal = 0;

    public BiomeSwapper(SnowRainPlugin plugin) {
        this.plugin = plugin;
        this.log = plugin.getLogger();
        this.backupFile = new File(plugin.getDataFolder(), "biomes-backup.yml");
        this.nms = new NmsBiomeAccess(log);
    }

    public int convertedCount() {
        return backups.size();
    }

    public int pendingConvert() {
        return convertQueue.size();
    }

    public int pendingRestore() {
        return restoreQueue.size();
    }

    public boolean isConverted(ChunkCoord coord) {
        return backups.containsKey(coord.key());
    }

    /** One processing tick: convert a few queued chunks, then restore a few. */
    public void tick() {
        int budget = Math.max(1, plugin.chunksPerTick());
        int didConvert = 0;
        while (didConvert < budget && !convertQueue.isEmpty()) {
            ChunkCoord coord = convertQueue.pollFirst();
            queuedConvert.remove(coord.key());
            if (convertChunk(coord)) didConvert++;
        }
        int didRestore = 0;
        while (didRestore < budget && !restoreQueue.isEmpty()) {
            ChunkCoord coord = restoreQueue.pollFirst();
            queuedRestore.remove(coord.key());
            if (restoreChunk(coord)) didRestore++;
        }
        if ((didConvert > 0 || didRestore > 0)
                && convertQueue.isEmpty() && restoreQueue.isEmpty()) {
            saveBackupFile();
        }
    }

    /** Queue every loaded chunk in this world for conversion, nearest players first. */
    public void convertAllLoaded(World world) {
        List<Chunk> chunks = new ArrayList<>(List.of(world.getLoadedChunks()));
        List<Player> players = new ArrayList<>(world.getPlayers());
        chunks.sort(Comparator.comparingDouble(c -> nearestPlayerDistanceSq(c, players)));
        int queued = 0;
        for (Chunk chunk : chunks) {
            ChunkCoord coord = new ChunkCoord(world.getName(), world.getUID(), chunk.getX(), chunk.getZ());
            if (!backups.containsKey(coord.key()) && !queuedConvert.contains(coord.key())) queued++;
            queueConvert(coord);
        }
        if (queued > 0) {
            log.info("SnowRain: converting " + queued + " loaded chunks in " + world.getName() + " to snow.");
        }
    }

    /** Queue every swapped chunk that is currently loaded for restoration. */
    public void restoreAllLoaded() {
        List<ChunkBackup> copy = new ArrayList<>(backups.values());
        for (ChunkBackup backup : copy) {
            World world = plugin.getServer().getWorld(backup.coord.worldId());
            if (world == null) world = plugin.getServer().getWorld(backup.coord.worldName());
            if (world != null && world.isChunkLoaded(backup.coord.x(), backup.coord.z())) {
                queueRestore(backup.coord);
            }
        }
        if (!restoreQueue.isEmpty()) {
            log.info("SnowRain: restoring " + restoreQueue.size() + " chunks to their original biomes.");
        }
    }

    /** Restore every swapped chunk synchronously (used on disable). */
    public void restoreAllNow() {
        convertQueue.clear();
        queuedConvert.clear();
        restoreQueue.clear();
        queuedRestore.clear();
        List<ChunkBackup> copy = new ArrayList<>(backups.values());
        int restored = 0;
        for (ChunkBackup backup : copy) {
            World world = plugin.getServer().getWorld(backup.coord.worldId());
            if (world == null) world = plugin.getServer().getWorld(backup.coord.worldName());
            if (world == null) continue;
            // Load the chunk if needed so its saved biome is fixed too.
            if (!world.isChunkLoaded(backup.coord.x(), backup.coord.z())) {
                world.getChunkAt(backup.coord.x(), backup.coord.z());
            }
            if (restoreChunk(backup.coord)) restored++;
        }
        if (restored > 0) log.info("SnowRain: restored " + restored + " chunks on shutdown.");
        saveBackupFile();
    }

    public void queueConvert(ChunkCoord coord) {
        if (backups.containsKey(coord.key()) || queuedConvert.contains(coord.key())) return;
        if (queuedRestore.contains(coord.key())) {
            // Was queued to restore; it is already snowy, keep it snowy.
            restoreQueue.remove(coord);
            queuedRestore.remove(coord.key());
            return;
        }
        convertQueue.addLast(coord);
        queuedConvert.add(coord.key());
    }

    public void queueRestore(ChunkCoord coord) {
        if (!backups.containsKey(coord.key()) || queuedRestore.contains(coord.key())) return;
        if (queuedConvert.contains(coord.key())) {
            convertQueue.remove(coord);
            queuedConvert.remove(coord.key());
            return;
        }
        restoreQueue.addLast(coord);
        queuedRestore.add(coord.key());
    }

    private double nearestPlayerDistanceSq(Chunk chunk, List<Player> players) {
        if (players.isEmpty()) {
            World world = chunk.getWorld();
            int sx = world.getSpawnLocation().getBlockX() >> 4;
            int sz = world.getSpawnLocation().getBlockZ() >> 4;
            double dx = chunk.getX() - sx;
            double dz = chunk.getZ() - sz;
            return dx * dx + dz * dz;
        }
        double best = Double.MAX_VALUE;
        for (Player p : players) {
            double dx = chunk.getX() - (p.getLocation().getBlockX() >> 4);
            double dz = chunk.getZ() - (p.getLocation().getBlockZ() >> 4);
            best = Math.min(best, dx * dx + dz * dz);
        }
        return best;
    }

    private int quarts(int minY, int maxY) {
        return (maxY - minY) / 4;
    }

    private int cellIndex(int qx, int qy, int qz, int quarts) {
        return ((qx * 4 + qz) * quarts) + qy;
    }

    /** Convert one chunk to snow. Returns true if it did work. */
    private boolean convertChunk(ChunkCoord coord) {
        if (backups.containsKey(coord.key())) return false;
        World world = plugin.getServer().getWorld(coord.worldId());
        if (world == null) world = plugin.getServer().getWorld(coord.worldName());
        if (world == null) return false;
        if (!world.isChunkLoaded(coord.x(), coord.z())) return false;
        long start = System.nanoTime();
        boolean ok = nms.isAvailable() ? convertChunkNms(coord, world) : convertChunkBukkit(coord, world);
        if (ok) {
            convertedTotal++;
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (ms > 50) log.warning("SnowRain: converting chunk " + coord.x() + "," + coord.z() + " took " + ms + "ms.");
        }
        return ok;
    }

    /**
     * Resend a chunk to players only if someone can actually see it.
     * refreshChunk() re-serialises the whole chunk and is the slowest part
     * of a swap; with no players seeing it the saved biome is enough —
     * the client gets the right biome when it next loads the chunk.
     */
    private void refreshIfSeen(World world, int chunkX, int chunkZ) {
        if (!world.getPlayersSeeingChunk(chunkX, chunkZ).isEmpty()) {
            world.refreshChunk(chunkX, chunkZ);
        }
    }

    /** Fast path: straight to the chunk's biome palette, one markUnsaved. */
    private boolean convertChunkNms(ChunkCoord coord, World world) {
        try {
            Biome snow = plugin.snowBiome();
            Object chunk = nms.getChunk(world, coord.x(), coord.z());
            if (chunk == null) return convertChunkBukkit(coord, world);
            Object snowHolder = nms.getSnowHolder(world, snow.getKey().toString());
            if (snowHolder == null) return convertChunkBukkit(coord, world);
            int minY = world.getMinHeight();
            int maxY = world.getMaxHeight();
            int q = quarts(minY, maxY);
            // NMS get/setNoiseBiome take ABSOLUTE quart coordinates, not
            // chunk-local ones: quart Y for block -64 is -16, not 0.
            // Passing 0..95 shifted every swap 64 blocks up in Y.
            int minQuartY = Math.floorDiv(minY, 4);
            int baseQuartX = coord.x() * 4;
            int baseQuartZ = coord.z() * 4;
            Biome[] originals = new Biome[q * 16];
            Object[] holders = new Object[q * 16];
            long loopStart = System.nanoTime();
            for (int qx = 0; qx < 4; qx++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qy = 0; qy < q; qy++) {
                        int idx = cellIndex(qx, qy, qz, q);
                        Object holder = nms.getNoiseBiome(chunk, baseQuartX + qx, minQuartY + qy, baseQuartZ + qz);
                        holders[idx] = holder;
                        Biome original = nms.holderToBiome(holder);
                        originals[idx] = original;
                        if (original != snow) {
                            nms.setNoiseBiome(chunk, baseQuartX + qx, minQuartY + qy, baseQuartZ + qz, snowHolder);
                        }
                    }
                }
            }
            long loopMs = (System.nanoTime() - loopStart) / 1_000_000;
            nms.markUnsaved(chunk);
            long refreshStart = System.nanoTime();
            refreshIfSeen(world, coord.x(), coord.z());
            long refreshMs = (System.nanoTime() - refreshStart) / 1_000_000;
            if (loopMs + refreshMs > 50) {
                log.warning("SnowRain: converting chunk " + coord.x() + "," + coord.z()
                        + " took " + (loopMs + refreshMs) + "ms (palette " + loopMs + "ms, refresh " + refreshMs + "ms).");
            }
            backups.put(coord.key(), new ChunkBackup(coord, minY, maxY, originals, holders));
            return true;
        } catch (Throwable e) {
            log.warning("SnowRain: NMS convert failed for chunk " + coord.x() + "," + coord.z()
                    + " (" + e + "), falling back to Bukkit path.");
            return convertChunkBukkit(coord, world);
        }
    }

    /** Slow fallback path: Bukkit Block API per cell. */
    private boolean convertChunkBukkit(ChunkCoord coord, World world) {
        Biome snow = plugin.snowBiome();
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        int q = quarts(minY, maxY);
        Biome[] originals = new Biome[q * 16];
        for (int qx = 0; qx < 4; qx++) {
            for (int qz = 0; qz < 4; qz++) {
                int bx = coord.x() * 16 + qx * 4;
                int bz = coord.z() * 16 + qz * 4;
                for (int qy = 0; qy < q; qy++) {
                    int by = minY + qy * 4;
                    Biome original = world.getBlockAt(bx, by, bz).getBiome();
                    originals[cellIndex(qx, qy, qz, q)] = original;
                    if (original != snow) {
                        world.getBlockAt(bx, by, bz).setBiome(snow);
                    }
                }
            }
        }
        refreshIfSeen(world, coord.x(), coord.z());
        backups.put(coord.key(), new ChunkBackup(coord, minY, maxY, originals, null));
        return true;
    }

    /** Restore one chunk to its saved original biomes. Returns true if it did work. */
    private boolean restoreChunk(ChunkCoord coord) {
        ChunkBackup backup = backups.get(coord.key());
        if (backup == null) return false;
        World world = plugin.getServer().getWorld(coord.worldId());
        if (world == null) world = plugin.getServer().getWorld(coord.worldName());
        if (world == null) return false;
        if (!world.isChunkLoaded(coord.x(), coord.z())) {
            // Chunk unloaded since it was queued; keep the backup for later.
            return false;
        }
        boolean ok;
        if (nms.isAvailable() && backup.holders != null) {
            ok = restoreChunkNms(coord, world, backup);
        } else {
            ok = restoreChunkBukkit(coord, world, backup);
        }
        if (ok) {
            backups.remove(coord.key());
            restoredTotal++;
        }
        return ok;
    }

    private boolean restoreChunkNms(ChunkCoord coord, World world, ChunkBackup backup) {
        try {
            Object chunk = nms.getChunk(world, coord.x(), coord.z());
            if (chunk == null) return restoreChunkBukkit(coord, world, backup);
            int q = quarts(backup.minY, backup.maxY);
            int minQuartY = Math.floorDiv(backup.minY, 4);
            int baseQuartX = coord.x() * 4;
            int baseQuartZ = coord.z() * 4;
            for (int qx = 0; qx < 4; qx++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qy = 0; qy < q; qy++) {
                        nms.setNoiseBiome(chunk, baseQuartX + qx, minQuartY + qy, baseQuartZ + qz,
                                backup.holders[cellIndex(qx, qy, qz, q)]);
                    }
                }
            }
            nms.markUnsaved(chunk);
            refreshIfSeen(world, coord.x(), coord.z());
            return true;
        } catch (Throwable e) {
            log.warning("SnowRain: NMS restore failed for chunk " + coord.x() + "," + coord.z()
                    + " (" + e + "), falling back to Bukkit path.");
            return restoreChunkBukkit(coord, world, backup);
        }
    }

    private boolean restoreChunkBukkit(ChunkCoord coord, World world, ChunkBackup backup) {
        int q = quarts(backup.minY, backup.maxY);
        for (int qx = 0; qx < 4; qx++) {
            for (int qz = 0; qz < 4; qz++) {
                int bx = coord.x() * 16 + qx * 4;
                int bz = coord.z() * 16 + qz * 4;
                for (int qy = 0; qy < q; qy++) {
                    Biome original = backup.originals[cellIndex(qx, qy, qz, q)];
                    int by = backup.minY + qy * 4;
                    if (world.getBlockAt(bx, by, bz).getBiome() != original) {
                        world.getBlockAt(bx, by, bz).setBiome(original);
                    }
                }
            }
        }
        refreshIfSeen(world, coord.x(), coord.z());
        return true;
    }

    // ---- Backup file (crash safety) ----

    /** Run-length encode a flat biome array: "minecraft:plains*1200,minecraft:dripstone_caves*336". */
    private static String encode(Biome[] originals) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < originals.length) {
            Biome b = originals[i];
            int j = i + 1;
            while (j < originals.length && originals[j] == b) j++;
            if (sb.length() > 0) sb.append(',');
            sb.append(b.getKey().toString()).append('*').append(j - i);
            i = j;
        }
        return sb.toString();
    }

    private static Biome[] decode(String encoded, int expected) {
        Biome[] out = new Biome[expected];
        int pos = 0;
        for (String part : encoded.split(",")) {
            int star = part.lastIndexOf('*');
            String key = part.substring(0, star);
            int count = Integer.parseInt(part.substring(star + 1));
            Biome biome = org.bukkit.Registry.BIOME.get(org.bukkit.NamespacedKey.fromString(key));
            if (biome == null) biome = Biome.PLAINS;
            for (int k = 0; k < count && pos < expected; k++) out[pos++] = biome;
        }
        while (pos < expected) out[pos++] = Biome.PLAINS;
        return out;
    }

    public void saveBackupFile() {
        try {
            if (backups.isEmpty()) {
                if (backupFile.exists()) backupFile.delete();
                return;
            }
            YamlConfiguration yaml = new YamlConfiguration();
            for (ChunkBackup backup : backups.values()) {
                String base = "chunks." + backup.coord.key();
                yaml.set(base + ".world", backup.coord.worldName());
                yaml.set(base + ".world-id", backup.coord.worldId().toString());
                yaml.set(base + ".x", backup.coord.x());
                yaml.set(base + ".z", backup.coord.z());
                yaml.set(base + ".min-y", backup.minY);
                yaml.set(base + ".max-y", backup.maxY);
                yaml.set(base + ".originals", encode(backup.originals));
            }
            yaml.save(backupFile);
        } catch (IOException e) {
            log.warning("SnowRain: could not save biome backup file: " + e.getMessage());
        }
    }

    /** Load backups left by a previous run (e.g. a crash mid-snow). Returns how many were loaded. */
    public int loadBackupFile() {
        if (!backupFile.exists()) return 0;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(backupFile);
        if (!yaml.isConfigurationSection("chunks")) return 0;
        int loaded = 0;
        for (String key : yaml.getConfigurationSection("chunks").getKeys(false)) {
            String base = "chunks." + key;
            try {
                String worldName = yaml.getString(base + ".world");
                UUID worldId = UUID.fromString(yaml.getString(base + ".world-id"));
                int x = yaml.getInt(base + ".x");
                int z = yaml.getInt(base + ".z");
                int minY = yaml.getInt(base + ".min-y");
                int maxY = yaml.getInt(base + ".max-y");
                String encoded = yaml.getString(base + ".originals");
                if (worldName == null || encoded == null) continue;
                int expected = quarts(minY, maxY) * 16;
                ChunkCoord coord = new ChunkCoord(worldName, worldId, x, z);
                backups.put(coord.key(), new ChunkBackup(coord, minY, maxY, decode(encoded, expected), null));
                loaded++;
            } catch (Exception e) {
                log.warning("SnowRain: skipping corrupt backup entry " + key + ": " + e.getMessage());
            }
        }
        if (loaded > 0) log.info("SnowRain: loaded " + loaded + " biome backups from a previous run; they will be restored.");
        return loaded;
    }

    public long convertedTotal() {
        return convertedTotal;
    }

    public long restoredTotal() {
        return restoredTotal;
    }
}
