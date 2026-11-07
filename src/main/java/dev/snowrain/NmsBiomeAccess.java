package dev.snowrain;

import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Fast biome access via NMS reflection.
 *
 * The Bukkit path (Block#getBiome / Block#setBiome per 4x4x4 cell) works but
 * is slow — measured 64–87 ms per chunk on Paper 26.3-244, because every
 * cell does a chunk lookup, a BlockPos allocation and a markUnsaved.
 * Going straight to the chunk's biome palette (ChunkAccess#getNoiseBiome /
 * setNoiseBiome) does the same work in ~1–2 ms per chunk, with one
 * markUnsaved at the end. All of this is reflective so the plugin still
 * compiles against the Paper API only; if any lookup fails (a different
 * Paper build, a renamed method) the plugin falls back to the Bukkit path
 * automatically.
 *
 * Uses Mojang mappings (Paper 26.3): net.minecraft.resources.Identifier
 * (not ResourceLocation), net.minecraft.core.registries.Registries.BIOME,
 * ChunkAccess.get/setNoiseBiome(int,int,int, Holder).
 */
public class NmsBiomeAccess {

    private final Logger log;
    private boolean available = false;
    private String unavailableReason = "not initialised";

    private Method getHandleMethod;
    private Method getChunkMethod;
    private Method registryAccessMethod;
    private Method registryLookupMethod;
    private Method registryGetMethod;
    private Method identifierParseMethod;
    private Object registriesBiomeKey;
    private Class<?> resourceKeyClass;
    private Class<?> identifierClass;

    // Per-cell methods go through MethodHandles, not Method.invoke:
    // a chunk swap does ~3,000 per-cell calls, and Method.invoke costs
    // ~20us each here (measured 60–210ms per chunk), while a handle
    // costs ~1us. The once-per-chunk methods above stay as Method.
    private MethodHandle holderNameHandle;
    private MethodHandle getNoiseBiomeHandle;
    private MethodHandle setNoiseBiomeHandle;
    private MethodHandle markUnsavedHandle;

    private final Map<String, Object> snowHolderCache = new HashMap<>();
    /** Holder -> Bukkit Biome, by identity (registry holders are singletons). */
    private final Map<Object, Biome> holderBiomeCache = new IdentityHashMap<>();

    public NmsBiomeAccess(Logger log) {
        this.log = log;
        try {
            init();
            available = true;
            log.info("SnowRain: NMS fast biome path available.");
        } catch (Exception e) {
            available = false;
            unavailableReason = e.toString();
            log.warning("SnowRain: NMS fast biome path unavailable (" + unavailableReason
                    + "), falling back to the slower Bukkit biome path.");
        }
    }

    public boolean isAvailable() {
        return available;
    }

    private void init() throws Exception {
        Class<?> identifier = Class.forName("net.minecraft.resources.Identifier");
        Class<?> resourceKey = Class.forName("net.minecraft.resources.ResourceKey");
        Class<?> registries = Class.forName("net.minecraft.core.registries.Registries");
        Class<?> holder = Class.forName("net.minecraft.core.Holder");
        Class<?> chunkAccess = Class.forName("net.minecraft.world.level.chunk.ChunkAccess");
        Class<?> level = Class.forName("net.minecraft.world.level.Level");
        Class<?> registryAccess = Class.forName("net.minecraft.core.RegistryAccess");
        Class<?> registry = Class.forName("net.minecraft.core.Registry");

        identifierClass = identifier;
        resourceKeyClass = resourceKey;
        registriesBiomeKey = registries.getField("BIOME").get(null);
        identifierParseMethod = identifier.getMethod("parse", String.class);
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        holderNameHandle = lookup.unreflect(holder.getMethod("getRegisteredName"));
        getNoiseBiomeHandle = lookup.unreflect(chunkAccess.getMethod("getNoiseBiome", int.class, int.class, int.class));
        setNoiseBiomeHandle = lookup.unreflect(chunkAccess.getMethod("setNoiseBiome", int.class, int.class, int.class, holder));
        markUnsavedHandle = lookup.unreflect(Class.forName("net.minecraft.world.level.chunk.LevelChunk").getMethod("markUnsaved"));
        registryAccessMethod = level.getMethod("registryAccess");
        registryLookupMethod = registryAccess.getMethod("lookup", resourceKey);
        registryGetMethod = registry.getMethod("get", identifier);

        // getHandle / getChunk are resolved per-world below (CraftWorld/Level),
        // so they are not part of init; failure there is handled per call.
        getHandleMethod = null;
        getChunkMethod = null;
    }

    /** LevelChunk for a loaded chunk, or null if it cannot be obtained. */
    public Object getChunk(World world, int chunkX, int chunkZ) {
        try {
            if (getHandleMethod == null) {
                getHandleMethod = findGetHandle(world);
                getChunkMethod = findGetChunk(world);
            }
            Object serverLevel = getHandleMethod.invoke(world);
            return getChunkMethod.invoke(serverLevel, chunkX, chunkZ);
        } catch (Exception e) {
            log.warning("SnowRain: NMS getChunk failed: " + e);
            return null;
        }
    }

    private Method findGetHandle(World world) throws Exception {
        for (Method m : world.getClass().getMethods()) {
            if (m.getName().equals("getHandle") && m.getParameterCount() == 0
                    && m.getReturnType().getName().equals("net.minecraft.server.level.ServerLevel")) {
                return m;
            }
        }
        throw new NoSuchMethodException("CraftWorld.getHandle() returning ServerLevel");
    }

    private Method findGetChunk(World world) throws Exception {
        Object serverLevel = findGetHandle(world).invoke(world);
        return serverLevel.getClass().getMethod("getChunk", int.class, int.class);
    }

    public Object getNoiseBiome(Object chunk, int qx, int qy, int qz) throws Throwable {
        return getNoiseBiomeHandle.invoke(chunk, qx, qy, qz);
    }

    public void setNoiseBiome(Object chunk, int qx, int qy, int qz, Object holder) throws Throwable {
        setNoiseBiomeHandle.invoke(chunk, qx, qy, qz, holder);
    }

    public void markUnsaved(Object chunk) throws Throwable {
        markUnsavedHandle.invoke(chunk);
    }

    public String holderName(Object holder) throws Throwable {
        return (String) holderNameHandle.invoke(holder);
    }

    public Biome holderToBiome(Object holder) throws Throwable {
        Biome cached = holderBiomeCache.get(holder);
        if (cached != null) return cached;
        String name = holderName(holder);
        Biome biome = Registry.BIOME.get(NamespacedKey.fromString(name));
        if (biome == null) biome = Biome.PLAINS;
        holderBiomeCache.put(holder, biome);
        return biome;
    }

    /** Holder for a biome key like "minecraft:snowy_plains", cached. */
    public Object getSnowHolder(World world, String biomeKey) {
        try {
            Object cached = snowHolderCache.get(biomeKey);
            if (cached != null) return cached;
            Object serverLevel = getHandleMethod.invoke(world);
            Object registryAccess = registryAccessMethod.invoke(serverLevel);
            @SuppressWarnings("unchecked")
            Optional<Object> registryOpt = (Optional<Object>) registryLookupMethod.invoke(registryAccess, registriesBiomeKey);
            if (registryOpt.isEmpty()) return null;
            Object registry = registryOpt.get();
            Object identifier = identifierParseMethod.invoke(null, biomeKey);
            @SuppressWarnings("unchecked")
            Optional<Object> holderOpt = (Optional<Object>) registryGetMethod.invoke(registry, identifier);
            if (holderOpt.isEmpty()) return null;
            Object holder = holderOpt.get();
            snowHolderCache.put(biomeKey, holder);
            return holder;
        } catch (Exception e) {
            log.warning("SnowRain: NMS snow-holder lookup failed for " + biomeKey + ": " + e);
            return null;
        }
    }

    public void clearSnowHolderCache() {
        snowHolderCache.clear();
    }
}
