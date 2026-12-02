package dev.vox.lss.paper.mctg;

import com.mojang.serialization.Codec;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.LogThrottle;
import dev.vox.lss.common.cdn.AnvilRegionReader;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.CpuAffinityBinder;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PreloadCoordinator;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.paper.FoliaSupport;
import dev.vox.lss.paper.PaperXrayMaskManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtAccounterException;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagTypes;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Paper / Folia 1.21.1 v22 backend for {@link OnDemandLodScheduler}.
 *
 * <p>Architecture highlights:
 * <ul>
 *   <li><b>Shared pure-Java {@link AnvilRegionReader}</b>: O(1) 4 KiB Anvil location-table probes
 *       and single-open {@code .mca}/{@code .mcc} chunk reads with zero duplicated I/O;</li>
 *   <li><b>O(1) RAM published-mask lookup</b> via {@link V22RegionStore#getPublishedTile8x8Mask};</li>
 *   <li><b>3-pool CPU-pinned isolation</b> ({@link CpuAffinityBinder}): disk reads, Anti-Xray/v22
 *       encoding, and offscreen terrain gen ({@code SURFACE} / {@code FEATURES} / {@code FULL_CHUNK});</li>
 *   <li><b>Server-driven scheduling</b>: triggered directly by {@code ClientViewSync} and player
 *       movement while enforcing authoritative proximity, Folia thread ownership, and native-gen/MSPT yielding.</li>
 * </ul>
 */
public final class PaperOnDemandLodService
        implements OnDemandLodScheduler.PlatformBackend, PaperOffscreenTerrainGen.FullChunkLoadTracker, AutoCloseable {

    static final int MAX_CHUNK_COMPRESSED_BYTES = AnvilRegionReader.MAX_CHUNK_COMPRESSED_BYTES;
    static final long MAX_CHUNK_NBT_BYTES = 64L * 1024L * 1024L;
    private static final Set<String> SELECTIVE_STATUS_ONLY_KEYS = Set.of("Status");
    private static final Set<String> SELECTIVE_CHUNK_NBT_KEYS = Set.of("Status", "sections");
    private static final long NATIVE_GEN_ACTIVE_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(500L);
    private static final int MAX_TILES_PER_VIEW_SYNC = 64;
    private static final int MAX_CACHED_MCA_HEADERS = 4096;
    private static final byte[] FULL_SKY_SECTION_BYTES = new byte[2048];
    private static final Set<String> TERRAIN_READY_STATUS_NAMES = Set.of(
            "surface", "carvers", "liquid_carvers", "features",
            "initialize_light", "light", "spawn", "full", "heightmaps", "postprocessed");
    private static final Set<String> EARLY_PROTO_STATUS_NAMES = Set.of(
            "empty", "structure_starts", "structure_references", "biomes", "noise");

    static {
        Arrays.fill(FULL_SKY_SECTION_BYTES, (byte) 0xFF);
    }

    private static final Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC =
            PalettedContainer.codecRW(
                    Block.BLOCK_STATE_REGISTRY,
                    BlockState.CODEC,
                    PalettedContainer.Strategy.SECTION_STATES,
                    Blocks.AIR.defaultBlockState());

    private static final Map<Registry<Biome>, Codec<PalettedContainerRO<Holder<Biome>>>> BIOME_CODEC_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());

    record AuthoritativePlayerPos(String dimKey, int chunkX, int chunkZ, long updatedNanos) {}

    record OwnFullChunkKey(String dimKey, int cx, int cz) {}

    record ScheduleStepResult(int candidateCount, int acceptedCount, boolean hasUnpublishedCoolingDown) {}

    private record ParsedNbtSection(
            int sectionY,
            PalettedContainer<BlockState> blockStates,
            PalettedContainerRO<Holder<Biome>> biomes,
            boolean nonAir,
            byte[] blockLight,
            byte[] skyLight
    ) {}

    private final Plugin plugin;
    private final PaperMctgConfig config;
    private final V22RegionStore store;
    private final SubServerTunnelService tunnel;
    private final PaperYBandPublisher publisher;
    private final Supplier<MinecraftServer> serverSupplier;
    private final Supplier<MctgSubServerConfig.PublishedPolicySnapshot> policySupplier;
    private final Runnable verifyPolicy;
    private final OnDemandLodScheduler scheduler;
    private final V22PreloadCoordinator preloadCoordinator;
    private final PaperOffscreenTerrainGen offscreenGen;

    private final ConcurrentHashMap<UUID, AuthoritativePlayerPos> playerPositions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Long>> loadedChunksByDim = new ConcurrentHashMap<>();
    private final AnvilRegionReader.McaRegionMetaCache mcaRegionCache =
            new AnvilRegionReader.McaRegionMetaCache(MAX_CACHED_MCA_HEADERS);
    private final ConcurrentHashMap<OwnFullChunkKey, AtomicInteger> ownFullChunkRequests = new ConcurrentHashMap<>();
    private final AtomicInteger ownFullChunkInFlightTotal = new AtomicInteger(0);
    private final AtomicLong lastNativeGenNanos = new AtomicLong(0L);
    private final LogThrottle diskReadErrorLog = new LogThrottle(60_000L);
    private volatile boolean closed;

    public PaperOnDemandLodService(
            Plugin plugin,
            PaperMctgConfig config,
            V22RegionStore store,
            SubServerTunnelService tunnel,
            PaperYBandPublisher publisher,
            Supplier<MinecraftServer> serverSupplier,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> policySupplier,
            Runnable verifyPolicy) {
        this(plugin, config, store, tunnel, publisher, serverSupplier, policySupplier, verifyPolicy, null, null);
    }

    PaperOnDemandLodService(
            Plugin plugin,
            PaperMctgConfig config,
            V22RegionStore store,
            SubServerTunnelService tunnel,
            PaperYBandPublisher publisher,
            Supplier<MinecraftServer> serverSupplier,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> policySupplier,
            Runnable verifyPolicy,
            OnDemandLodScheduler.PlatformBackend backendOverride) {
        this(plugin, config, store, tunnel, publisher, serverSupplier, policySupplier,
                verifyPolicy, backendOverride, null);
    }

    PaperOnDemandLodService(
            Plugin plugin,
            PaperMctgConfig config,
            V22RegionStore store,
            SubServerTunnelService tunnel,
            PaperYBandPublisher publisher,
            Supplier<MinecraftServer> serverSupplier,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> policySupplier,
            Runnable verifyPolicy,
            OnDemandLodScheduler.PlatformBackend backendOverride,
            PaperOffscreenTerrainGen offscreenGenOverride) {
        this(plugin, config, store, tunnel, publisher, serverSupplier, policySupplier,
                verifyPolicy, backendOverride, offscreenGenOverride, null);
    }

    PaperOnDemandLodService(
            Plugin plugin,
            PaperMctgConfig config,
            V22RegionStore store,
            SubServerTunnelService tunnel,
            PaperYBandPublisher publisher,
            Supplier<MinecraftServer> serverSupplier,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> policySupplier,
            Runnable verifyPolicy,
            OnDemandLodScheduler.PlatformBackend backendOverride,
            PaperOffscreenTerrainGen offscreenGenOverride,
            OnDemandLodScheduler schedulerOverride) {
        this.plugin = plugin;
        this.config = config;
        this.store = store;
        this.tunnel = tunnel;
        this.publisher = publisher;
        this.serverSupplier = serverSupplier;
        this.policySupplier = policySupplier;
        this.verifyPolicy = verifyPolicy == null ? () -> {} : verifyPolicy;
        this.offscreenGen = offscreenGenOverride != null
                ? offscreenGenOverride
                : new PaperOffscreenTerrainGen(plugin, publisher, this);
        this.scheduler = schedulerOverride != null
                ? schedulerOverride
                : new OnDemandLodScheduler(
                        config.toOnDemandConfig(),
                        backendOverride != null ? backendOverride : this);
        this.preloadCoordinator = new V22PreloadCoordinator(
                this.scheduler,
                (dimKey, tc) -> this.store != null && computePublishedTileMask(this.store, dimKey, tc) == -1L,
                () -> this.publisher != null && this.publisher.isStorageWriteHalted());
    }

    public OnDemandLodScheduler scheduler() {
        return scheduler;
    }

    public V22PreloadCoordinator preloadCoordinator() {
        return preloadCoordinator;
    }

    public V22PreloadCoordinator.StartResult startBackfill(String dimSelector, World fallbackWorld) {
        if (closed) {
            return new V22PreloadCoordinator.StartResult(false, "vss-mctg Paper on-demand service is closed.");
        }
        MinecraftServer nms = serverSupplier == null ? null : serverSupplier.get();
        List<V22PreloadCoordinator.DimensionTarget> targets = new ArrayList<>();
        String trimmed = dimSelector == null ? "" : dimSelector.trim();
        if (trimmed.equalsIgnoreCase("all")) {
            if (nms != null) {
                for (ServerLevel lvl : nms.getAllLevels()) {
                    V22PreloadCoordinator.DimensionTarget dt = toDimensionTarget(lvl);
                    if (dt != null) targets.add(dt);
                }
            }
        } else if (!trimmed.isEmpty()) {
            ServerLevel matched = resolveLevel(trimmed);
            if (matched == null && !trimmed.contains(":")) {
                matched = resolveLevel("minecraft:" + trimmed);
            }
            if (matched == null && nms != null) {
                for (ServerLevel lvl : nms.getAllLevels()) {
                    if (lvl.getWorld() != null && trimmed.equalsIgnoreCase(lvl.getWorld().getName())) {
                        matched = lvl;
                        break;
                    }
                }
            }
            if (matched == null) {
                return new V22PreloadCoordinator.StartResult(false,
                        "Unknown or unloaded dimension/world '" + trimmed + "' (use 'all' or e.g. 'minecraft:overworld').");
            }
            V22PreloadCoordinator.DimensionTarget dt = toDimensionTarget(matched);
            if (dt != null) targets.add(dt);
        } else {
            ServerLevel lvl = null;
            if (fallbackWorld instanceof CraftWorld cw) {
                lvl = cw.getHandle();
            } else if (nms != null) {
                lvl = nms.overworld();
            }
            V22PreloadCoordinator.DimensionTarget dt = toDimensionTarget(lvl);
            if (dt != null) targets.add(dt);
        }
        return preloadCoordinator.startBackfill(targets);
    }

    public V22PreloadCoordinator.StartResult startPregen(
            World world, int centerChunkX, int centerChunkZ, int radiusChunks) {
        if (closed) {
            return new V22PreloadCoordinator.StartResult(false, "vss-mctg Paper on-demand service is closed.");
        }
        ServerLevel lvl = null;
        if (world instanceof CraftWorld cw) {
            lvl = cw.getHandle();
        } else {
            MinecraftServer nms = serverSupplier == null ? null : serverSupplier.get();
            if (nms != null) lvl = nms.overworld();
        }
        return preloadCoordinator.startPregen(toDimensionTarget(lvl), centerChunkX, centerChunkZ, radiusChunks);
    }

    public V22PreloadCoordinator.StartResult stopPreload() {
        return preloadCoordinator.stop();
    }

    public String preloadStatusDetailed() {
        return preloadCoordinator.formatStatusDetailed();
    }

    private static V22PreloadCoordinator.DimensionTarget toDimensionTarget(ServerLevel level) {
        if (level == null) return null;
        String dimKey = normalizeDimKey(level.dimension().location().toString());
        if (dimKey == null || dimKey.isBlank()) return null;
        BlockPos spawn = level.getSharedSpawnPos();
        return new V22PreloadCoordinator.DimensionTarget(
                dimKey, resolveRegionDir(level), spawn.getX() >> 4, spawn.getZ() >> 4);
    }

    public OnDemandLodScheduler.StatusSnapshot status() {
        return scheduler.status();
    }

    /**
     * Server-driven on-demand scheduling triggered by {@code ClientViewSync}, region movement,
     * or periodic 20-tick progression for stationary players: collects nearest unpublished
     * {@code 8×8} tiles within {@code desiredRadiusChunks} and submits them to {@link OnDemandLodScheduler}.
     */
    public int scheduleAroundPlayer(
            UUID playerId,
            String dimKey,
            int centerCx,
            int centerCz,
            int desiredRadiusChunks) {
        return scheduleAroundPlayerStep(playerId, dimKey, centerCx, centerCz, desiredRadiusChunks).acceptedCount();
    }

    /**
     * Advances server-driven on-demand scheduling by one budget wave and distinguishes between:
     * <ul>
     *   <li>Active candidates remaining ({@code candidateCount > 0});</li>
     *   <li>Zero eligible candidates right now, but unpublished in-border tiles still exist in cooldown
     *       ({@code candidateCount == 0 && hasUnpublishedCoolingDown == true});</li>
     *   <li>All in-border tiles within effective radius truly published
     *       ({@code candidateCount == 0 && !hasUnpublishedCoolingDown}).</li>
     * </ul>
     */
    ScheduleStepResult scheduleAroundPlayerStep(
            UUID playerId,
            String dimKey,
            int centerCx,
            int centerCz,
            int desiredRadiusChunks) {
        if (closed || !config.enabled || !config.onDemandLodEnabled
                || playerId == null || dimKey == null || dimKey.isBlank() || desiredRadiusChunks <= 0) {
            return new ScheduleStepResult(0, 0, false);
        }
        int effectiveRadius = Math.min(desiredRadiusChunks, scheduler.effectiveOuterMaxDistance());
        if (effectiveRadius <= 0) {
            return new ScheduleStepResult(0, 0, false);
        }
        String normDim = normalizeDimKey(dimKey);
        updatePlayerPosition(playerId, normDim, centerCx, centerCz);
        int maxTiles = Math.max(1, Math.min(MAX_TILES_PER_VIEW_SYNC, config.onDemandMaxTilesPerPlayerPerSec * 2));
        List<OnDemandLodScheduler.TileCoord> candidates = scheduler.collectCandidateTilesAround(
                normDim,
                centerCx,
                centerCz,
                desiredRadiusChunks,
                maxTiles,
                tile -> store == null || computePublishedTileMask(store, normDim, tile) != -1L);
        if (candidates.isEmpty()) {
            boolean coolingDown = hasAnyUnpublishedTileInRadius(normDim, centerCx, centerCz, effectiveRadius);
            return new ScheduleStepResult(0, 0, coolingDown);
        }
        int accepted = scheduler.submitPlayerTiles(playerId, normDim, centerCx, centerCz, candidates);
        return new ScheduleStepResult(candidates.size(), accepted, false);
    }

    private boolean hasAnyUnpublishedTileInRadius(String normDim, int centerCx, int centerCz, int radius) {
        if (store == null || radius <= 0) {
            return false;
        }
        ServerLevel level = resolveLevel(normDim);
        int minTileGlobalX = (centerCx - radius) >> 3;
        int maxTileGlobalX = (centerCx + radius) >> 3;
        int minTileGlobalZ = (centerCz - radius) >> 3;
        int maxTileGlobalZ = (centerCz + radius) >> 3;
        for (int gtz = minTileGlobalZ; gtz <= maxTileGlobalZ; gtz++) {
            int mcaRz = gtz >> 2;
            int tz = gtz & 3;
            for (int gtx = minTileGlobalX; gtx <= maxTileGlobalX; gtx++) {
                int mcaRx = gtx >> 2;
                int tx = gtx & 3;
                if (!OnDemandLodScheduler.TileCoord.isValid(mcaRx, mcaRz, tx, tz)) {
                    continue;
                }
                OnDemandLodScheduler.TileCoord tc = new OnDemandLodScheduler.TileCoord(mcaRx, mcaRz, tx, tz);
                if (Math.max(Math.abs(tc.centerChunkX() - centerCx), Math.abs(tc.centerChunkZ() - centerCz)) > radius) {
                    continue;
                }
                long borderMask = level == null ? ~0L : computeWorldBorderTileMask(level, tc);
                if (borderMask == 0L) {
                    continue;
                }
                if ((borderMask & ~computePublishedTileMask(store, normDim, tc)) != 0L) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Updates cached authoritative position from {@code player} on its owning thread (Paper main / Folia region). */
    public AuthoritativePlayerPos updatePlayerPosition(Player player) {
        if (closed || player == null || !player.isOnline()) {
            return null;
        }
        World world = player.getWorld();
        if (world == null) {
            return null;
        }
        String dimKey = encodeWorldDimensionKey(world);
        if (dimKey == null || dimKey.isBlank()) {
            return null;
        }
        Location loc = player.getLocation();
        int cx = loc.getBlockX() >> 4;
        int cz = loc.getBlockZ() >> 4;
        return updatePlayerPosition(player.getUniqueId(), dimKey, cx, cz);
    }

    AuthoritativePlayerPos updatePlayerPosition(UUID playerId, String dimKey, int chunkX, int chunkZ) {
        if (closed || playerId == null || dimKey == null || dimKey.isBlank()) {
            return null;
        }
        String normDim = normalizeDimKey(dimKey);
        AuthoritativePlayerPos pos = new AuthoritativePlayerPos(normDim, chunkX, chunkZ, System.nanoTime());
        playerPositions.put(playerId, pos);
        scheduler.updatePlayerPosition(playerId, normDim, chunkX, chunkZ);
        return pos;
    }

    public void refreshOnlinePlayerPositions() {
        refreshOnlinePlayerPositions(player -> true);
    }

    public void refreshOnlinePlayerPositions(Predicate<Player> eligibilityPredicate) {
        if (closed || Bukkit.getServer() == null) {
            return;
        }
        Predicate<Player> check = eligibilityPredicate == null ? player -> true : eligibilityPredicate;
        for (Player player : Bukkit.getOnlinePlayers()) {
            Runnable refresh = () -> {
                if (closed || !player.isOnline()) return;
                if (check.test(player)) {
                    updatePlayerPosition(player);
                } else {
                    removePlayer(player.getUniqueId());
                }
            };
            if (FoliaSupport.IS_FOLIA) {
                if (plugin != null && plugin.isEnabled()) {
                    try {
                        player.getScheduler().run(plugin, task -> refresh.run(), null);
                    } catch (RuntimeException ignored) {
                    }
                }
            } else {
                refresh.run();
            }
        }
    }

    public void removePlayer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        playerPositions.remove(playerId);
        scheduler.removePlayer(playerId);
    }

    public void invalidateChunk(String dimKey, int chunkX, int chunkZ) {
        String norm = normalizeDimKey(dimKey);
        if (norm != null) {
            scheduler.invalidateChunk(norm, chunkX, chunkZ);
            ServerLevel level = resolveLevel(norm);
            if (level != null) {
                Path regionDir = resolveRegionDir(level);
                if (regionDir != null) {
                    mcaRegionCache.clearChunkSlot(
                            AnvilRegionReader.regionFilePath(regionDir, chunkX >> 5, chunkZ >> 5), chunkX, chunkZ);
                }
            }
        }
    }

    public void recordChunkLoaded(String dimKey, int cx, int cz) {
        String key = normalizeDimKey(dimKey);
        if (closed || key == null) {
            return;
        }
        loadedChunksByDim.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(ChunkPos.asLong(cx, cz));
    }

    public void recordChunkUnloaded(String dimKey, int cx, int cz) {
        String key = normalizeDimKey(dimKey);
        if (key == null) {
            return;
        }
        Set<Long> set = loadedChunksByDim.get(key);
        if (set != null) {
            set.remove(ChunkPos.asLong(cx, cz));
        }
    }

    public void seedWorldLoadedChunks(World world) {
        if (closed || world == null) {
            return;
        }
        String key = normalizeDimKey(encodeWorldDimensionKey(world));
        if (key == null) {
            return;
        }
        Chunk[] chunks = world.getLoadedChunks();
        if (chunks == null || chunks.length == 0) {
            return;
        }
        Set<Long> set = loadedChunksByDim.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
        for (Chunk chunk : chunks) {
            if (chunk != null) {
                set.add(ChunkPos.asLong(chunk.getX(), chunk.getZ()));
            }
        }
    }

    public void clearWorldLoadedChunks(String dimKey) {
        String key = normalizeDimKey(dimKey);
        if (key != null) {
            loadedChunksByDim.remove(key);
        }
    }

    public boolean isChunkLoaded(String dimKey, int cx, int cz) {
        String key = normalizeDimKey(dimKey);
        if (closed || key == null) {
            return false;
        }
        Set<Long> set = loadedChunksByDim.get(key);
        return set != null && set.contains(ChunkPos.asLong(cx, cz));
    }

    public void recordChunkLoadEvent(String dimKey, int cx, int cz, boolean isNewChunk) {
        String key = normalizeDimKey(dimKey);
        if (closed || key == null) {
            return;
        }
        recordChunkLoaded(key, cx, cz);
        if (!isNewChunk) {
            return;
        }
        if (ownFullChunkRequests.containsKey(new OwnFullChunkKey(key, cx, cz))) {
            return;
        }
        lastNativeGenNanos.set(System.nanoTime());
    }

    @Override
    public void onOwnFullChunkStart(String dimKey, int cx, int cz) {
        String key = normalizeDimKey(dimKey);
        if (key == null) {
            return;
        }
        ownFullChunkRequests.compute(new OwnFullChunkKey(key, cx, cz), (k, v) -> {
            if (v == null) return new AtomicInteger(1);
            v.incrementAndGet();
            return v;
        });
        ownFullChunkInFlightTotal.incrementAndGet();
    }

    @Override
    public void onOwnFullChunkEnd(String dimKey, int cx, int cz) {
        String key = normalizeDimKey(dimKey);
        if (key == null) {
            return;
        }
        ownFullChunkInFlightTotal.updateAndGet(v -> Math.max(0, v - 1));
        ownFullChunkRequests.computeIfPresent(new OwnFullChunkKey(key, cx, cz), (k, v) ->
                v.decrementAndGet() <= 0 ? null : v);
    }

    // ---- Cached .mca header & ProtoChunk nonFullMcaMask helpers ----

    AnvilRegionReader.McaRegionMeta lookupOrLoadMcaRegionMeta(Path mcaPath) {
        return mcaRegionCache.lookupOrLoad(mcaPath);
    }

    long nonFullMcaMaskForTile(Path mcaPath, int tileX, int tileZ) {
        if (mcaPath == null || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) return 0L;
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        return meta == null ? 0L : meta.nonFullMask((tileZ << 2) | tileX);
    }

    private long resolveConvertibleMcaMask(
            Path regionDir,
            Path mcaPath,
            OnDemandLodScheduler.TileCoord tile,
            long interestMask) {
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        if (meta == null) return 0L;
        int tileIdx = (tile.tileZ() << 2) | tile.tileX();
        long mcaMask = meta.existenceMask(tileIdx);
        long candidate = mcaMask & interestMask & ~meta.nonFullMask(tileIdx);
        if (candidate == 0L) {
            return 0L;
        }
        long unverified = candidate & ~meta.convertibleMask(tileIdx);
        if (unverified != 0L && regionDir != null) {
            List<AnvilRegionReader.RawChunkData> rawChunks = AnvilRegionReader.readTile8x8Chunks(
                    regionDir, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ(), unverified, null);
            long seen = 0L;
            long nonFull = 0L;
            long convertible = 0L;
            for (AnvilRegionReader.RawChunkData raw : rawChunks) {
                int slot = ((raw.chunkZ() & 7) << 3) | (raw.chunkX() & 7);
                long bit = 1L << slot;
                seen |= bit;
                CompoundTag stTag = decodeRawMcaChunk(raw, SELECTIVE_STATUS_ONLY_KEYS, 64L * 1024L);
                String status = stTag == null ? null : stTag.getString("Status");
                if (isTerrainReadyChunkStatus(status)) {
                    convertible |= bit;
                } else {
                    nonFull |= bit;
                }
            }
            nonFull |= (unverified & ~seen);
            meta.addConvertible(tileIdx, convertible);
            meta.addNonFull(tileIdx, nonFull);
        }
        return mcaMask & ~meta.nonFullMask(tileIdx);
    }

    static boolean isTerrainReadyChunkStatus(String statusStr) {
        if (statusStr == null || statusStr.isBlank()) return false;
        String norm = statusStr.trim().toLowerCase(Locale.ROOT);
        String bare = norm.startsWith("minecraft:") ? norm.substring("minecraft:".length()) : norm;
        if (TERRAIN_READY_STATUS_NAMES.contains(bare)) {
            return true;
        }
        if (EARLY_PROTO_STATUS_NAMES.contains(bare)) {
            return false;
        }
        try {
            ResourceLocation rl = ResourceLocation.tryParse(norm.contains(":") ? norm : "minecraft:" + norm);
            if (rl != null && BuiltInRegistries.CHUNK_STATUS.containsKey(rl)) {
                return BuiltInRegistries.CHUNK_STATUS.get(rl).isOrAfter(ChunkStatus.SURFACE);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static int clampSectionY(int sy) {
        return V22Codec.clampSectionY(sy);
    }

    // ---- OnDemandLodScheduler.PlatformBackend ----

    @Override
    public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
        if (closed || dimKey == null || tile == null || store == null) {
            return TileProbeResult.SKIP;
        }
        ServerLevel level = resolveLevel(dimKey);
        if (level == null) {
            return TileProbeResult.SKIP;
        }
        long borderMask = computeWorldBorderTileMask(level, tile);
        if (borderMask == 0L) {
            return TileProbeResult.SKIP;
        }
        long publishedMask = computePublishedTileMask(store, dimKey, tile);
        long unpublished = borderMask & ~publishedMask;
        if (unpublished == 0L) {
            return TileProbeResult.ALREADY_PUBLISHED;
        }
        long loadedMask = computeLoadedTileMask(dimKey, tile, unpublished);
        if ((unpublished & loadedMask) != 0L) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        Path regionDir = resolveRegionDir(level);
        long mcaMask = 0L;
        long nonFullMcaMask = 0L;
        if (regionDir != null) {
            Path mcaPath = AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
            AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
            if (meta != null) {
                int tileIdx = (tile.tileZ() << 2) | tile.tileX();
                mcaMask = meta.existenceMask(tileIdx);
                long candidate = unpublished & mcaMask & ~meta.nonFullMask(tileIdx);
                if (candidate != 0L && (candidate & meta.convertibleMask(tileIdx)) == 0L) {
                    resolveConvertibleMcaMask(regionDir, mcaPath, tile, unpublished);
                }
                nonFullMcaMask = meta.nonFullMask(tileIdx);
            }
        }
        return evaluateTileProbe(publishedMask, borderMask, loadedMask, mcaMask, nonFullMcaMask);
    }

    @Override
    public int convertTileFromDisk(
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            Executor lodEncodeExecutor,
            BooleanSupplier cancelled) {
        if (closed || isCancelled(cancelled) || dimKey == null || tile == null
                || store == null || publisher == null || publisher.isStorageWriteHalted()) {
            return 0;
        }
        ServerLevel level = resolveLevel(dimKey);
        if (level == null) {
            return 0;
        }
        PaperYBandPublisher.VerifiedPolicy verified = verifyActivePolicyForLevel(level);
        if (verified == null) {
            return 0;
        }

        long borderMask = computeWorldBorderTileMask(level, tile);
        if (borderMask == 0L) {
            return 0;
        }
        long publishedMask = computePublishedTileMask(store, dimKey, tile);
        long neededMask = borderMask & ~publishedMask;
        if (neededMask == 0L) {
            return 0;
        }

        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        int delegatedLoaded = 0;

        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                int slot = (dz << 3) | dx;
                long bit = 1L << slot;
                if ((neededMask & bit) == 0L) {
                    continue;
                }
                int cx = minCx + dx;
                int cz = minCz + dz;
                if (isChunkLoaded(dimKey, cx, cz)) {
                    publisher.markDirty(level, cx, cz);
                    neededMask &= ~bit;
                    delegatedLoaded++;
                }
            }
        }

        if (neededMask == 0L || isCancelled(cancelled)) {
            return delegatedLoaded;
        }

        Path regionDir = resolveRegionDir(level);
        if (regionDir == null) {
            return delegatedLoaded;
        }
        Path mcaPath = AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
        AnvilRegionReader.McaRegionMeta mcaMeta = lookupOrLoadMcaRegionMeta(mcaPath);
        int tileIdx = (tile.tileZ() << 2) | tile.tileX();
        if (mcaMeta != null) {
            neededMask &= ~mcaMeta.nonFullMask(tileIdx);
            if (neededMask == 0L) {
                return delegatedLoaded;
            }
        }

        List<AnvilRegionReader.RawChunkData> rawChunks = AnvilRegionReader.readTile8x8Chunks(
                regionDir, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ(), neededMask, cancelled);
        if (rawChunks.isEmpty()) {
            return delegatedLoaded;
        }

        int minSy = clampSectionY(level.getMinSection());
        int maxSy = clampSectionY(level.getMaxSection() - 1);
        if (maxSy < minSy) {
            return delegatedLoaded;
        }
        boolean hasSky = level.dimensionType().hasSkyLight();
        Set<Block> extraHidden = publisher.hiddenXrayBlocks();
        List<CompletableFuture<V22Codec.ColumnPayload>> encodeFutures = new ArrayList<>(rawChunks.size());

        for (AnvilRegionReader.RawChunkData raw : rawChunks) {
            if (isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                break;
            }
            final long observedLiveSeq = publisher.pipeline().currentLiveColumnSeq(dimKey, raw.chunkX(), raw.chunkZ());
            try {
                CompletableFuture<V22Codec.ColumnPayload> fut = CompletableFuture.supplyAsync(() -> {
                    if (isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                        return null;
                    }
                    if (isChunkLoaded(dimKey, raw.chunkX(), raw.chunkZ())) {
                        publisher.markDirty(level, raw.chunkX(), raw.chunkZ());
                        return null;
                    }
                    if (publisher.pipeline().currentLiveColumnSeq(dimKey, raw.chunkX(), raw.chunkZ()) != observedLiveSeq) {
                        return null;
                    }
                    return decodeMcaChunkToPayload(
                            level, raw, verified.mask(), extraHidden,
                            dimKey, minSy, maxSy, hasSky, observedLiveSeq, mcaMeta, tileIdx);
                }, lodEncodeExecutor);
                encodeFutures.add(fut);
            } catch (Throwable rejected) {
                long released = diskReadErrorLog.recordAndTryAcquire(System.nanoTime() / 1_000_000L);
                if (released > 0) {
                    LSSLogger.warn("[vss-mctg] On-demand encode executor rejected chunk "
                            + raw.chunkX() + "," + raw.chunkZ() + ": " + rejected.getMessage());
                }
                break;
            }
        }

        List<V22Codec.ColumnPayload> batchColumns = new ArrayList<>(encodeFutures.size());
        for (CompletableFuture<V22Codec.ColumnPayload> fut : encodeFutures) {
            try {
                V22Codec.ColumnPayload payload = fut.join();
                if (payload != null) {
                    batchColumns.add(payload);
                }
            } catch (Throwable ignored) {
            }
        }
        int published = delegatedLoaded;
        if (!batchColumns.isEmpty() && !isCancelled(cancelled) && !publisher.isStorageWriteHalted()) {
            boolean committed = publisher.encodeAndCommitColdBaseBatch(
                    verified.policy(), dimKey, tile.baseRegionX16(), tile.baseRegionZ16(), batchColumns);
            if (committed) {
                published += batchColumns.size();
            }
        }
        return published;
    }

    @Override
    public int generateTileTerrain(
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            OnDemandLodScheduler.TerrainGenMode mode,
            Executor lodEncodeExecutor,
            BooleanSupplier shouldYield,
            BooleanSupplier cancelled) {
        if (closed || isCancelled(cancelled) || dimKey == null || tile == null
                || store == null || publisher == null || publisher.isStorageWriteHalted()) {
            return 0;
        }
        ServerLevel level = resolveLevel(dimKey);
        if (level == null) {
            return 0;
        }
        PaperYBandPublisher.VerifiedPolicy verified = verifyActivePolicyForLevel(level);
        if (verified == null) {
            return 0;
        }
        long borderMask = computeWorldBorderTileMask(level, tile);
        if (borderMask == 0L) {
            return 0;
        }
        long publishedMask = computePublishedTileMask(store, dimKey, tile);
        long unpublishedInBorder = borderMask & ~publishedMask;
        if (unpublishedInBorder == 0L) {
            return 0;
        }
        Path regionDir = resolveRegionDir(level);
        long convertibleMcaMask = 0L;
        if (regionDir != null) {
            Path mcaPath = AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
            convertibleMcaMask = resolveConvertibleMcaMask(regionDir, mcaPath, tile, unpublishedInBorder);
        }
        long loadedMask = 0L;
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                long bit = 1L << ((dz << 3) | dx);
                if ((unpublishedInBorder & bit) == 0L) {
                    continue;
                }
                int cx = minCx + dx;
                int cz = minCz + dz;
                if (isChunkLoaded(dimKey, cx, cz)) {
                    loadedMask |= bit;
                    publisher.markDirty(level, cx, cz);
                }
            }
        }
        long skipMask = (~borderMask) | publishedMask | convertibleMcaMask | loadedMask;
        if (skipMask == -1L) {
            return 0;
        }
        BooleanSupplier proceedAfterYield = () -> scheduler.pauseWhileYielding(cancelled);
        return offscreenGen.generateTile(
                level, dimKey, tile, mode, verified.policy(), verified.mask(),
                skipMask, (cx, cz) -> isChunkLoaded(dimKey, cx, cz),
                lodEncodeExecutor, proceedAfterYield, cancelled);
    }

    @Override
    public int activeNativeGenerationCount() {
        int nativeCount = 0;
        long lastNative = lastNativeGenNanos.get();
        if (lastNative != 0L && (System.nanoTime() - lastNative) < NATIVE_GEN_ACTIVE_WINDOW_NANOS) {
            nativeCount++;
        }
        MinecraftServer nms = serverSupplier == null ? null : serverSupplier.get();
        if (nms != null) {
            long moonrisePending = 0L;
            try {
                for (ServerLevel lvl : nms.getAllLevels()) {
                    var sched = lvl.moonrise$getChunkTaskScheduler();
                    if (sched != null && sched.parallelGenExecutor != null) {
                        long pending = sched.parallelGenExecutor.getTotalTasksScheduled()
                                - sched.parallelGenExecutor.getTotalTasksExecuted();
                        if (pending > 0L) {
                            moonrisePending += pending;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            long adjusted = Math.max(0L, moonrisePending - ownFullChunkInFlightTotal.get());
            if (adjusted > 0L) {
                nativeCount += (int) Math.min(Integer.MAX_VALUE - nativeCount, adjusted);
            }
        }
        return nativeCount;
    }

    @Override
    public double currentServerMspt() {
        if (!FoliaSupport.IS_FOLIA && Bukkit.getServer() != null) {
            try {
                double avg = Bukkit.getAverageTickTime();
                if (Double.isFinite(avg) && avg >= 0.0) {
                    return avg;
                }
            } catch (Throwable ignored) {
            }
        }
        MinecraftServer nms = serverSupplier == null ? null : serverSupplier.get();
        if (nms != null) {
            try {
                double avg = nms.getAverageTickTimeNanos() / 1_000_000.0;
                if (Double.isFinite(avg) && avg >= 0.0) {
                    return avg;
                }
            } catch (Throwable ignored) {
            }
        }
        return 0.0;
    }

    @Override
    public boolean isPlayerNearTile(
            UUID playerId,
            String dimKey,
            int tileCenterChunkX,
            int tileCenterChunkZ,
            int maxDistanceChunks) {
        if (closed || playerId == null || dimKey == null || maxDistanceChunks < 0) {
            return false;
        }
        AuthoritativePlayerPos pos = playerPositions.get(playerId);
        if (pos == null || !dimKey.equals(pos.dimKey())) {
            return false;
        }
        long dx = Math.abs((long) tileCenterChunkX - pos.chunkX());
        long dz = Math.abs((long) tileCenterChunkZ - pos.chunkZ());
        return Math.max(dx, dz) <= maxDistanceChunks;
    }

    public String formatCompactStatus() {
        OnDemandLodScheduler.StatusSnapshot s = scheduler.status();
        return "onDemand=[enabled=" + s.enabled()
                + ", mode=" + config.terrainGenMode
                + ", pendingDisk=" + s.pendingDiskTiles()
                + ", inFlightDisk=" + s.inFlightDiskTiles()
                + ", pendingGen=" + s.pendingTerrainGenTiles()
                + ", inFlightGen=" + s.inFlightTerrainGenTiles()
                + ", convertedDisk=" + s.completedDiskTiles() + "t/" + s.completedDiskColumns() + "c"
                + ", generated=" + s.completedGenTiles() + "t/" + s.completedGenColumns() + "c"
                + ", yields=native:" + s.nativeYieldPauses() + "/mspt:" + s.msptYieldPauses()
                + ", cores=disk:" + formatAffinityToken(s.diskReadAffinity())
                + "/encode:" + formatAffinityToken(s.lodEncodeAffinity())
                + "/gen:" + formatAffinityToken(s.terrainGenAffinity()) + "]"
                + (preloadCoordinator.status().state() == V22PreloadCoordinator.State.IDLE
                        ? "" : ", " + preloadCoordinator.formatStatusCompact());
    }

    public String formatDiagLine() {
        OnDemandLodScheduler.StatusSnapshot s = scheduler.status();
        return "OnDemandLOD: enabled=" + s.enabled()
                + ", mode=" + config.terrainGenMode
                + ", queues=disk(" + s.pendingDiskTiles() + "p/" + s.inFlightDiskTiles() + "f)"
                + " gen(" + s.pendingTerrainGenTiles() + "p/" + s.inFlightTerrainGenTiles() + "f)"
                + ", converted=" + s.completedDiskTiles() + " tiles (" + s.completedDiskColumns() + " cols)"
                + ", generated=" + s.completedGenTiles() + " tiles (" + s.completedGenColumns() + " cols)"
                + ", yields=native:" + s.nativeYieldPauses() + " mspt:" + s.msptYieldPauses()
                + ", affinity=disk:" + formatAffinityToken(s.diskReadAffinity())
                + " encode:" + formatAffinityToken(s.lodEncodeAffinity())
                + " gen:" + formatAffinityToken(s.terrainGenAffinity());
    }

    static String formatAffinityToken(CpuAffinityBinder.BindingResult res) {
        return CpuAffinityBinder.formatBindingBrief(res);
    }

    @Override
    public void close() {
        closed = true;
        preloadCoordinator.close();
        playerPositions.clear();
        loadedChunksByDim.clear();
        mcaRegionCache.clear();
        ownFullChunkRequests.clear();
        ownFullChunkInFlightTotal.set(0);
        scheduler.close();
    }

    // ---- Shared AnvilRegionReader & V22RegionStore helpers ----

    static long readMcaTileExistenceMask(Path mcaPath, int tileX, int tileZ) {
        return AnvilRegionReader.readTile8x8ExistenceMask(mcaPath, tileX, tileZ);
    }

    static TileProbeResult evaluateTileProbe(
            long publishedMask, long borderMask, long loadedMask, long mcaMask) {
        return evaluateTileProbe(publishedMask, borderMask, loadedMask, mcaMask, 0L);
    }

    static TileProbeResult evaluateTileProbe(
            long publishedMask, long borderMask, long loadedMask, long mcaMask, long nonFullMcaMask) {
        return OnDemandLodScheduler.evaluateTileProbe(
                publishedMask, borderMask, loadedMask, mcaMask, nonFullMcaMask);
    }

    static long computePublishedTileMask(
            V22RegionStore store, String dimKey, OnDemandLodScheduler.TileCoord tile) {
        if (store == null || dimKey == null || tile == null) {
            return 0L;
        }
        return store.getPublishedTile8x8Mask(
                dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ());
    }

    static CompoundTag decodeRawMcaChunk(AnvilRegionReader.RawChunkData raw) {
        return decodeRawMcaChunk(raw, MAX_CHUNK_NBT_BYTES);
    }

    static CompoundTag decodeRawMcaChunk(AnvilRegionReader.RawChunkData raw, long maxNbtBytes) {
        return decodeRawMcaChunk(raw, SELECTIVE_CHUNK_NBT_KEYS, maxNbtBytes);
    }

    static CompoundTag decodeRawMcaChunk(
            AnvilRegionReader.RawChunkData raw, Set<String> whitelist, long maxNbtBytes) {
        if (raw == null || raw.compressedBytes() == null || raw.compressedBytes().length == 0
                || raw.compressedBytes().length > MAX_CHUNK_COMPRESSED_BYTES) {
            return null;
        }
        long budget = Math.max(1L, maxNbtBytes);
        try (InputStream wrapped = openDecompressedStream(raw);
             DataInputStream dis = wrapped == null ? null : new DataInputStream(new BufferedInputStream(wrapped))) {
            if (dis == null) return null;
            return readSelectiveRootCompound(dis, whitelist, budget);
        } catch (NbtAccounterException accErr) {
            return null;
        } catch (Exception fallback) {
            try (InputStream wrapped = openDecompressedStream(raw);
                 DataInputStream dis = wrapped == null ? null : new DataInputStream(new BufferedInputStream(wrapped))) {
                if (dis == null) return null;
                return NbtIo.read(dis, NbtAccounter.create(budget));
            } catch (Throwable ignored) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static InputStream openDecompressedStream(AnvilRegionReader.RawChunkData raw) throws IOException {
        InputStream standard = AnvilRegionReader.openStandardDecompressedStream(raw);
        if (standard != null) {
            return standard;
        }
        RegionFileVersion ver = RegionFileVersion.fromId(raw.compressionVersionId());
        if (ver == null || ver == RegionFileVersion.VERSION_CUSTOM) {
            return null;
        }
        return ver.wrap(new ByteArrayInputStream(raw.compressedBytes()));
    }

    private static CompoundTag readSelectiveRootCompound(
            DataInput input,
            Set<String> whitelist,
            long maxDecompressedBytes) throws IOException {
        NbtAccounter accounter = NbtAccounter.create(maxDecompressedBytes);
        NbtAccounter skipAccounter = NbtAccounter.unlimitedHeap();
        byte rootType = input.readByte();
        if (rootType != Tag.TAG_COMPOUND) {
            throw new IOException("Root tag must be compound");
        }
        StringTag.skipString(input);
        accounter.pushDepth();
        skipAccounter.pushDepth();
        try {
            CompoundTag result = new CompoundTag();
            byte tagType;
            while ((tagType = input.readByte()) != 0) {
                String key = input.readUTF();
                var type = TagTypes.getType(tagType);
                if (whitelist.contains(key)) {
                    result.put(key, type.load(input, accounter));
                } else {
                    type.skip(input, skipAccounter);
                }
            }
            if (input instanceof InputStream stream && stream.read() != -1) {
                throw new IOException("Trailing bytes after root compound");
            }
            return result;
        } finally {
            skipAccounter.popDepth();
            accounter.popDepth();
        }
    }

    // ---- Internal helpers ----

    private PaperYBandPublisher.VerifiedPolicy verifyActivePolicyForLevel(ServerLevel level) {
        if (publisher != null) {
            return publisher.verifyActivePolicyForLevel(level);
        }
        var snap = policySupplier == null ? null : policySupplier.get();
        var namespace = tunnel == null ? null : tunnel.publicationNamespace();
        String dimension = level.dimension().location().toString();
        var mask = PaperXrayMaskManager.verifiedEntryForActive(level);
        if (snap == null || namespace == null
                || (store != null && snap.catalogEpoch() != store.currentEpoch())
                || snap.catalogEpoch() != namespace.epoch()
                || !snap.identity().equals(namespace.identity())
                || !PaperXrayMaskManager.fingerprint(mask).equals(snap.xrayFingerprintsByDimension().get(dimension))) {
            verifyPolicy.run();
            return null;
        }
        return new PaperYBandPublisher.VerifiedPolicy(snap, mask);
    }

    private V22Codec.ColumnPayload decodeMcaChunkToPayload(
            ServerLevel level,
            AnvilRegionReader.RawChunkData raw,
            PaperXrayMaskManager.MaskEntry mask,
            Set<Block> extraHidden,
            String dimKey,
            int minSy,
            int maxSy,
            boolean hasSky,
            long observedLiveSeq,
            AnvilRegionReader.McaRegionMeta mcaMeta,
            int tileIdx) {
        int slot = ((raw.chunkZ() & 7) << 3) | (raw.chunkX() & 7);
        long slotBit = 1L << slot;
        try {
            CompoundTag nbt = decodeRawMcaChunk(raw);
            if (nbt == null) {
                if (mcaMeta != null) mcaMeta.addNonFull(tileIdx, slotBit);
                return null;
            }
            String statusStr = nbt.getString("Status");
            if (!isTerrainReadyChunkStatus(statusStr)) {
                if (mcaMeta != null) mcaMeta.addNonFull(tileIdx, slotBit);
                return null;
            }
            if (mcaMeta != null) {
                mcaMeta.addConvertible(tileIdx, slotBit);
            }
            int clampedMinSy = clampSectionY(minSy);
            int clampedMaxSy = clampSectionY(maxSy);
            if (clampedMaxSy < clampedMinSy) {
                return null;
            }
            PaperOffscreenTerrainGen.ExtractedProtoColumn extracted =
                    extractDetachedFromChunkNbt(level, nbt, mask, extraHidden, clampedMinSy, clampedMaxSy, hasSky);
            if (extracted == null) {
                return null;
            }
            if (isChunkLoaded(dimKey, raw.chunkX(), raw.chunkZ())) {
                publisher.markDirty(level, raw.chunkX(), raw.chunkZ());
                return null;
            }
            if (publisher.pipeline().currentLiveColumnSeq(dimKey, raw.chunkX(), raw.chunkZ()) != observedLiveSeq) {
                return null;
            }
            return PaperYBandPublisher.buildColumnPayload(
                    raw.chunkX(), raw.chunkZ(), clampedMinSy, clampedMaxSy, hasSky, extracted.sections());
        } catch (Throwable err) {
            long released = diskReadErrorLog.recordAndTryAcquire(System.nanoTime() / 1_000_000L);
            if (released > 0) {
                LSSLogger.warn("[vss-mctg] Offline .mca column decode failed at ("
                        + raw.chunkX() + "," + raw.chunkZ() + ") in " + dimKey
                        + " (count=" + released + "): " + err);
            }
            return null;
        }
    }

    private record ExpandedPaperSection(
            int sy,
            BlockState[] states,
            PalettedContainerRO<Holder<Biome>> biomes,
            byte[] blockLight,
            byte[] skyLight) {}

    static PaperOffscreenTerrainGen.ExtractedProtoColumn extractDetachedFromChunkNbt(
            ServerLevel level,
            CompoundTag chunkNbt,
            PaperXrayMaskManager.MaskEntry mask,
            Set<Block> extraHidden,
            int minSy,
            int maxSy,
            boolean hasSky) {
        String statusStr = chunkNbt.getString("Status");
        if (!isTerrainReadyChunkStatus(statusStr)) {
            return null;
        }
        ListTag sectionsList = chunkNbt.getList("sections", Tag.TAG_COMPOUND);
        if (sectionsList.isEmpty()) {
            return null;
        }

        int clampedMinSy = clampSectionY(minSy);
        int clampedMaxSy = clampSectionY(maxSy);
        if (clampedMaxSy < clampedMinSy) {
            return null;
        }

        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec = biomeCodecFor(biomeRegistry);
        Holder<Biome> defaultBiome = biomeRegistry.getHolderOrThrow(Biomes.PLAINS);

        int totalSpan = clampedMaxSy - clampedMinSy + 1;
        ParsedNbtSection[] parsedByIdx = new ParsedNbtSection[totalSpan];
        int minContentSy = Integer.MAX_VALUE;
        int maxContentSy = Integer.MIN_VALUE;
        boolean hasAnyStoredSkyLight = false;

        for (Tag el : sectionsList) {
            if (!(el instanceof CompoundTag sectionTag)) continue;
            int sy = sectionTag.contains("Y", Tag.TAG_ANY_NUMERIC) ? sectionTag.getInt("Y") : Integer.MIN_VALUE;
            if (sy < clampedMinSy || sy > clampedMaxSy) continue;

            byte[] bl = V22Codec.normalizeLightBytes(sectionTag.getByteArray("BlockLight"));
            byte[] sl = hasSky ? V22Codec.normalizeLightBytes(sectionTag.getByteArray("SkyLight")) : null;
            if (sl != null) {
                hasAnyStoredSkyLight = true;
            }

            PalettedContainer<BlockState> blockStates = null;
            boolean nonAir = false;
            if (sectionTag.contains("block_states", Tag.TAG_COMPOUND)) {
                var result = BLOCK_STATE_CODEC.parse(NbtOps.INSTANCE, sectionTag.getCompound("block_states"));
                blockStates = result.resultOrPartial(ignored -> {}).orElse(null);
                if (blockStates == null) {
                    return null;
                }
                nonAir = blockStates.maybeHas(st -> !st.isAir());
            }

            PalettedContainerRO<Holder<Biome>> biomes = null;
            if (sectionTag.contains("biomes", Tag.TAG_COMPOUND)) {
                biomes = biomeCodec.parse(NbtOps.INSTANCE, sectionTag.getCompound("biomes"))
                        .result().orElse(null);
            }
            if (biomes == null) {
                biomes = new PalettedContainer<>(
                        biomeRegistry.asHolderIdMap(), defaultBiome, PalettedContainer.Strategy.SECTION_BIOMES);
            }

            if (nonAir) {
                if (sy < minContentSy) minContentSy = sy;
                if (sy > maxContentSy) maxContentSy = sy;
            }
            parsedByIdx[sy - clampedMinSy] = new ParsedNbtSection(sy, blockStates, biomes, nonAir, bl, sl);
        }

        boolean noContent = minContentSy == Integer.MAX_VALUE;
        int topOpaqueSy = clampedMinSy - 1;
        boolean hasExtra = extraHidden != null && !extraHidden.isEmpty();
        ExpandedPaperSection[] expandedByIdx = new ExpandedPaperSection[totalSpan];

        for (int idx = 0; idx < totalSpan; idx++) {
            ParsedNbtSection p = parsedByIdx[idx];
            if (p == null) continue;
            BlockState[] states = null;
            byte[] blockLight = p.blockLight();
            if (p.nonAir() && p.blockStates() != null) {
                states = new BlockState[4096];
                boolean hasOpaque = false;
                DataLayer emissiveFallback = blockLight == null ? new DataLayer() : null;
                boolean anyEmissive = false;
                BlockState replacement = p.sectionY() < 0
                        ? Blocks.DEEPSLATE.defaultBlockState()
                        : Blocks.STONE.defaultBlockState();
                if (mask != null) {
                    LevelChunkSection maskedSec = PaperXrayMaskManager.createAndMaskSection(
                            level, p.blockStates(), p.biomes(), p.sectionY(), mask);
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                BlockState st = maskedSec.getBlockState(x, y, z);
                                if (hasExtra && extraHidden.contains(st.getBlock())) {
                                    st = replacement;
                                }
                                if (!hasOpaque && st.canOcclude()) hasOpaque = true;
                                states[(y << 8) | (z << 4) | x] = st;
                                if (emissiveFallback != null) {
                                    int emit = st.getLightEmission();
                                    if (emit > 0) {
                                        emissiveFallback.set(x, y, z, Math.min(15, emit));
                                        anyEmissive = true;
                                    }
                                }
                            }
                        }
                    }
                } else {
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                BlockState st = p.blockStates().get(x, y, z);
                                if (hasExtra && extraHidden.contains(st.getBlock())) {
                                    st = replacement;
                                }
                                if (!hasOpaque && st.canOcclude()) hasOpaque = true;
                                states[(y << 8) | (z << 4) | x] = st;
                                if (emissiveFallback != null) {
                                    int emit = st.getLightEmission();
                                    if (emit > 0) {
                                        emissiveFallback.set(x, y, z, Math.min(15, emit));
                                        anyEmissive = true;
                                    }
                                }
                            }
                        }
                    }
                }
                if (anyEmissive) {
                    blockLight = emissiveFallback.getData();
                }
                if (hasOpaque) {
                    topOpaqueSy = Math.max(topOpaqueSy, p.sectionY());
                }
            }
            expandedByIdx[idx] = new ExpandedPaperSection(p.sectionY(), states, p.biomes(), blockLight, p.skyLight());
        }

        byte[][] synthSkyByIdx = null;
        if (hasSky && !hasAnyStoredSkyLight && !noContent) {
            synthSkyByIdx = synthesizeMissingPaperSkyLight(expandedByIdx, clampedMinSy, minContentSy, maxContentSy);
        }

        int lo = minContentSy - 1;
        int hi = maxContentSy + 1;
        List<PaperYBandPublisher.DetachedSection> detached = new ArrayList<>(Math.min(totalSpan, sectionsList.size() + 2));
        PalettedContainerRO<Holder<Biome>> fallbackBiomes = new PalettedContainer<>(
                biomeRegistry.asHolderIdMap(), defaultBiome, PalettedContainer.Strategy.SECTION_BIOMES);

        for (int idx = 0; idx < totalSpan; idx++) {
            int sy = clampedMinSy + idx;
            ExpandedPaperSection exp = expandedByIdx[idx];
            BlockState[] states = exp == null ? null : exp.states();
            byte[] blockLight = exp == null ? null : exp.blockLight();
            byte[] skyLight = synthSkyByIdx != null ? synthSkyByIdx[idx] : (exp == null ? null : exp.skyLight());
            if (states == null && blockLight == null && skyLight == null) {
                continue;
            }
            if (states == null && blockLight == null && (noContent || sy < lo || sy > hi)) {
                continue;
            }
            PalettedContainerRO<Holder<Biome>> b = (exp != null && exp.biomes() != null) ? exp.biomes() : fallbackBiomes;
            String[] biomeNames = PaperYBandPublisher.extractSectionBiomes(b);
            detached.add(new PaperYBandPublisher.DetachedSection(sy, states, biomeNames, blockLight, skyLight));
        }

        return new PaperOffscreenTerrainGen.ExtractedProtoColumn(topOpaqueSy, detached);
    }

    private static byte[][] synthesizeMissingPaperSkyLight(
            ExpandedPaperSection[] byIdx,
            int minSy,
            int minContentSy,
            int maxContentSy) {
        int count = byIdx.length;
        byte[][] out = new byte[count][];
        int topIdx = maxContentSy - minSy;
        int bottomIdx = Math.max(0, (minContentSy - 1) - minSy);
        if (topIdx + 1 < count) {
            out[topIdx + 1] = FULL_SKY_SECTION_BYTES.clone();
        }
        int[] colSky = new int[256];
        Arrays.fill(colSky, 15);
        int litCols = 256;

        for (int idx = topIdx; idx >= bottomIdx && litCols > 0; idx--) {
            ExpandedPaperSection sec = byIdx[idx];
            BlockState[] states = sec == null ? null : sec.states();
            if (states == null) {
                if (litCols == 256 && isAllFifteen(colSky)) {
                    out[idx] = FULL_SKY_SECTION_BYTES.clone();
                } else {
                    DataLayer layer = new DataLayer();
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            int v = colSky[(z << 4) | x];
                            if (v <= 0) continue;
                            for (int y = 0; y < 16; y++) {
                                layer.set(x, y, z, v);
                            }
                        }
                    }
                    out[idx] = layer.getData();
                }
                continue;
            }
            DataLayer layer = new DataLayer();
            boolean anyLit = false;
            for (int y = 15; y >= 0; y--) {
                int yOff = y << 8;
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int colIdx = row | x;
                        int cur = colSky[colIdx];
                        if (cur <= 0) continue;
                        BlockState st = states[yOff | row | x];
                        int next;
                        if (st == null || st.isAir()) {
                            next = cur;
                        } else if (st.canOcclude()) {
                            next = 0;
                        } else {
                            int lb = st.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                            next = (lb <= 0 && !st.useShapeForLightOcclusion())
                                    ? cur
                                    : Math.max(0, cur - Math.max(1, lb));
                        }
                        colSky[colIdx] = next;
                        if (next > 0) {
                            layer.set(x, y, z, next);
                            anyLit = true;
                        } else {
                            litCols--;
                        }
                    }
                }
            }
            if (anyLit) {
                out[idx] = layer.getData();
            }
        }
        return out;
    }

    private static boolean isAllFifteen(int[] arr) {
        for (int v : arr) {
            if (v != 15) return false;
        }
        return true;
    }

    private static Codec<PalettedContainerRO<Holder<Biome>>> biomeCodecFor(Registry<Biome> biomeRegistry) {
        return BIOME_CODEC_CACHE.computeIfAbsent(biomeRegistry, reg ->
                PalettedContainer.codecRO(
                        reg.asHolderIdMap(),
                        reg.holderByNameCodec(),
                        PalettedContainer.Strategy.SECTION_BIOMES,
                        reg.getHolderOrThrow(Biomes.PLAINS)));
    }

    private ServerLevel resolveLevel(String dimKey) {
        MinecraftServer nms = serverSupplier == null ? null : serverSupplier.get();
        if (nms == null || dimKey == null) {
            return null;
        }
        for (ServerLevel level : nms.getAllLevels()) {
            String raw = level.dimension().location().toString();
            if (dimKey.equals(raw) || dimKey.equals(CdnUrlSchema.encodeDimensionKey(raw))) {
                return level;
            }
        }
        return null;
    }

    static Path resolveRegionDir(ServerLevel level) {
        if (level == null) {
            return null;
        }
        try {
            if (level.convertable != null) {
                return level.convertable.getDimensionPath(level.dimension()).resolve("region");
            }
        } catch (Throwable ignored) {
        }
        try {
            MinecraftServer srv = level.getServer();
            if (srv != null && srv.storageSource != null) {
                return srv.storageSource.getDimensionPath(level.dimension()).resolve("region");
            }
        } catch (Throwable ignored) {
        }
        try {
            World w = level.getWorld();
            if (w != null && w.getWorldFolder() != null) {
                return w.getWorldFolder().toPath().resolve("region");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static long computeWorldBorderTileMask(ServerLevel level, OnDemandLodScheduler.TileCoord tile) {
        var border = level.getWorldBorder();
        if (border == null) {
            return ~0L;
        }
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        long mask = 0L;
        for (int dz = 0; dz < 8; dz++) {
            int cz = minCz + dz;
            for (int dx = 0; dx < 8; dx++) {
                int cx = minCx + dx;
                if (border.isWithinBounds(new ChunkPos(cx, cz))) {
                    mask |= (1L << ((dz << 3) | dx));
                }
            }
        }
        return mask;
    }

    private long computeLoadedTileMask(String dimKey, OnDemandLodScheduler.TileCoord tile, long candidateMask) {
        if (dimKey == null || tile == null || candidateMask == 0L) {
            return 0L;
        }
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        long loaded = 0L;
        for (int dz = 0; dz < 8; dz++) {
            int cz = minCz + dz;
            for (int dx = 0; dx < 8; dx++) {
                int slot = (dz << 3) | dx;
                if ((candidateMask & (1L << slot)) == 0L) {
                    continue;
                }
                if (isChunkLoaded(dimKey, minCx + dx, cz)) {
                    loaded |= (1L << slot);
                }
            }
        }
        return loaded;
    }

    private static String normalizeDimKey(String dimKey) {
        return CdnUrlSchema.tryNormalizeDimKey(dimKey);
    }

    static String encodeWorldDimensionKey(World world) {
        if (world == null) return null;
        if (world instanceof CraftWorld cw) {
            ServerLevel handle = cw.getHandle();
            if (handle != null && handle.dimension() != null) {
                return CdnUrlSchema.encodeDimensionKey(handle.dimension().location().toString());
            }
        }
        var key = world.getKey();
        return key == null ? null : CdnUrlSchema.encodeDimensionKey(key.toString());
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean());
    }
}
