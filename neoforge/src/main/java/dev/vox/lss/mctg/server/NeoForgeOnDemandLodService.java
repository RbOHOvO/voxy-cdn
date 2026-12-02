package dev.vox.lss.mctg.server;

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
import dev.vox.lss.compat.AntiXrayCompat;
import dev.vox.lss.networking.server.XrayMaskFilter;
import dev.vox.lss.networking.server.XrayMaskManager;
import dev.vox.lss.platform.LoaderServices;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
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
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import javax.annotation.Nullable;
import java.io.ByteArrayInputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * NeoForge server-side coordinator for the v22 on-demand LOD pipeline, delegating raw {@code .mca}
 * header probing and chunk extraction to shared {@link AnvilRegionReader}, querying O(1) RAM
 * publication masks via {@link V22RegionStore#getPublishedTile8x8Mask}, and preserving full
 * {@link CpuAffinityBinder} core pinning, Anti-Xray fail-closed masking, and {@code FULL_CHUNK}
 * offscreen terrain generation.
 */
public final class NeoForgeOnDemandLodService implements OnDemandLodScheduler.PlatformBackend, AutoCloseable {
    static final long MAX_CHUNK_COMPRESSED_BYTES = AnvilRegionReader.MAX_CHUNK_COMPRESSED_BYTES;
    static final long MAX_CHUNK_DECOMPRESSED_NBT_BYTES = 64L * 1024L * 1024L;
    private static final Set<String> SELECTIVE_KEYS_STATUS_ONLY = Set.of("Status");
    private static final Set<String> SELECTIVE_KEYS_BASE = Set.of("Status", "sections");
    private static final Set<String> SELECTIVE_KEYS_WITH_BE = Set.of("Status", "sections", "block_entities");
    private static final int MAX_CANDIDATE_TILES_PER_SCAN = 64;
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

    private static final class BlockCodecHolder {
        static final Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC = PalettedContainer.codecRW(
                Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES,
                Blocks.AIR.defaultBlockState());
    }

    // ---- Passive native worldgen tracker fed by NeoForgeWorldGenPriorityMixin ----

    private static final AtomicInteger ACTIVE_NATIVE_GEN_TASKS = new AtomicInteger(0);

    public static int globalActiveNativeGenCount() {
        return Math.max(0, ACTIVE_NATIVE_GEN_TASKS.get());
    }

    public static CompletableFuture<ChunkAccess> trackNativeGenStep(
            @Nullable ServerLevel level,
            @Nullable ChunkPos pos,
            @Nullable ChunkStatus targetStatus,
            @Nullable ChunkAccess parentChunk,
            Supplier<CompletableFuture<ChunkAccess>> action) {
        if (targetStatus == null) {
            return action.get();
        }
        boolean isEmptyStatus = (targetStatus == ChunkStatus.EMPTY);
        boolean isLodTicket = (level != null && pos != null
                && NeoForgeOffscreenTerrainGen.isLodFullChunkTicket(level, pos));
        boolean alreadyAtTarget = (parentChunk != null
                && !parentChunk.getPersistedStatus().isBefore(targetStatus));
        return trackNativeGenStepInternal(isEmptyStatus, isLodTicket, alreadyAtTarget, action);
    }

    static <T> CompletableFuture<T> trackNativeGenStepInternal(
            boolean isEmptyStatus,
            boolean isLodTicket,
            boolean alreadyAtTarget,
            Supplier<CompletableFuture<T>> action) {
        if (isEmptyStatus || isLodTicket || alreadyAtTarget) {
            return action.get();
        }
        ACTIVE_NATIVE_GEN_TASKS.incrementAndGet();
        boolean handoffToFuture = false;
        try {
            CompletableFuture<T> future = action.get();
            if (future != null && !future.isDone()) {
                AtomicBoolean released = new AtomicBoolean(false);
                future.whenComplete((ignored, err) -> {
                    if (released.compareAndSet(false, true)) {
                        decrementNativeGenSafely();
                    }
                });
                handoffToFuture = true;
            }
            return future;
        } finally {
            if (!handoffToFuture) {
                decrementNativeGenSafely();
            }
        }
    }

    private static void decrementNativeGenSafely() {
        ACTIVE_NATIVE_GEN_TASKS.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    static void resetNativeGenCounterForTest() {
        ACTIVE_NATIVE_GEN_TASKS.set(0);
    }

    static final int PLAYER_POS_REFRESH_TICKS = 20;
    static final long PLAYER_POS_STALE_NANOS = TimeUnit.SECONDS.toNanos(30L);

    record AuthoritativePlayerPos(String dimKey, int chunkX, int chunkZ, long updatedNanos) {}
    record PlayerScanTarget(UUID playerId, String dimKey, int chunkX, int chunkZ, int desiredRadiusChunks) {}

    private final MinecraftServer server;
    private final MctgServerConfig config;
    private final V22RegionStore store;
    private final SubServerTunnelService tunnel;
    private final NeoForgeYBandPublisher publisher;
    private final Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy;
    private final NeoForgeOffscreenTerrainGen offscreenTerrainGen;
    private final OnDemandLodScheduler scheduler;
    private final V22PreloadCoordinator preloadCoordinator;
    private final ExecutorService scanExecutor;
    private final AtomicBoolean periodicScanQueued = new AtomicBoolean(false);
    private final ConcurrentHashMap<UUID, AuthoritativePlayerPos> playerPositions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> playerDesiredRadius = new ConcurrentHashMap<>();
    private final AnvilRegionReader.McaRegionMetaCache mcaRegionCache =
            new AnvilRegionReader.McaRegionMetaCache(MAX_CACHED_MCA_HEADERS);
    private final LogThrottle convertErrorLog = new LogThrottle(60_000L);
    private volatile LongSupplier nanoClock = System::nanoTime;
    private long serverTickCount = 0L;
    private volatile boolean closed = false;

    public NeoForgeOnDemandLodService(
            MinecraftServer server,
            MctgServerConfig config,
            V22RegionStore store,
            SubServerTunnelService tunnel,
            NeoForgeYBandPublisher publisher,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy) {
        this.server = server;
        this.config = config;
        this.store = store;
        this.tunnel = tunnel;
        this.publisher = publisher;
        this.publishedPolicy = publishedPolicy;
        this.offscreenTerrainGen = new NeoForgeOffscreenTerrainGen(server, store, publisher);
        this.scheduler = new OnDemandLodScheduler(config.toOnDemandConfig(), this);
        this.preloadCoordinator = new V22PreloadCoordinator(
                this.scheduler,
                (dimKey, tc) -> this.store != null && this.store.getPublishedTile8x8Mask(
                        dimKey, tc.regionX(), tc.regionZ(), tc.tileX(), tc.tileZ()) == -1L,
                () -> this.publisher != null && this.publisher.isStorageWriteHalted());
        this.scanExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vss-mctg-ondemand-scan");
            t.setDaemon(true);
            return t;
        });
        if (detectAsyncChunkOverhaulMods()) {
            LSSLogger.info("[vss-mctg] Detected C2ME/Moonrise chunk overhaul mod; using non-invasive native-gen priority yield + MSPT gating");
        }
    }

    private static boolean detectAsyncChunkOverhaulMods() {
        try {
            var svc = LoaderServices.get();
            return svc != null && (svc.isModLoaded("c2me") || svc.isModLoaded("moonrise"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public OnDemandLodScheduler scheduler() {
        return scheduler;
    }

    public V22PreloadCoordinator preloadCoordinator() {
        return preloadCoordinator;
    }

    public V22PreloadCoordinator.StartResult startBackfill(@Nullable ServerLevel singleLevel, boolean allDimensions) {
        if (closed) {
            return new V22PreloadCoordinator.StartResult(false, "vss-mctg on-demand service is closed.");
        }
        List<V22PreloadCoordinator.DimensionTarget> targets = new ArrayList<>();
        if (allDimensions) {
            if (server != null) {
                for (ServerLevel lvl : server.getAllLevels()) {
                    V22PreloadCoordinator.DimensionTarget dt = toDimensionTarget(lvl);
                    if (dt != null) targets.add(dt);
                }
            }
        } else {
            ServerLevel lvl = singleLevel != null ? singleLevel : (server != null ? server.overworld() : null);
            V22PreloadCoordinator.DimensionTarget dt = toDimensionTarget(lvl);
            if (dt != null) targets.add(dt);
        }
        return preloadCoordinator.startBackfill(targets);
    }

    public V22PreloadCoordinator.StartResult startBackfillByDimName(String dimSelector, @Nullable ServerLevel fallbackLevel) {
        if (closed) {
            return new V22PreloadCoordinator.StartResult(false, "vss-mctg on-demand service is closed.");
        }
        if (dimSelector == null || dimSelector.isBlank()) {
            return startBackfill(fallbackLevel, false);
        }
        String trimmed = dimSelector.trim();
        if (trimmed.equalsIgnoreCase("all")) {
            return startBackfill(null, true);
        }
        ServerLevel matched = resolveLevelByDimKey(trimmed);
        if (matched == null && !trimmed.contains(":")) {
            matched = resolveLevelByDimKey("minecraft:" + trimmed);
        }
        if (matched == null) {
            return new V22PreloadCoordinator.StartResult(false,
                    "Unknown or unloaded dimension '" + trimmed + "' (use 'all' or e.g. 'minecraft:overworld').");
        }
        return startBackfill(matched, false);
    }

    public V22PreloadCoordinator.StartResult startPregen(
            @Nullable ServerLevel level,
            int centerChunkX,
            int centerChunkZ,
            int radiusChunks) {
        if (closed) {
            return new V22PreloadCoordinator.StartResult(false, "vss-mctg on-demand service is closed.");
        }
        ServerLevel targetLevel = level != null ? level : (server != null ? server.overworld() : null);
        V22PreloadCoordinator.DimensionTarget dt = toDimensionTarget(targetLevel);
        return preloadCoordinator.startPregen(dt, centerChunkX, centerChunkZ, radiusChunks);
    }

    public V22PreloadCoordinator.StartResult stopPreload() {
        return preloadCoordinator.stop();
    }

    public String preloadStatusDetailed() {
        return preloadCoordinator.formatStatusDetailed();
    }

    @Nullable
    private static V22PreloadCoordinator.DimensionTarget toDimensionTarget(@Nullable ServerLevel level) {
        if (level == null) return null;
        String dimKey = NeoForgeYBandPublisher.encodeDimKey(level);
        if (dimKey == null || dimKey.isBlank()) return null;
        BlockPos spawn = level.getSharedSpawnPos();
        return new V22PreloadCoordinator.DimensionTarget(
                dimKey, regionDirectory(level), spawn.getX() >> 4, spawn.getZ() >> 4);
    }

    /**
     * Snapshots {@code player}'s authoritative coordinates on the server thread and dispatches
     * outward spiral tile scanning to the dedicated off-thread {@code scanExecutor} (never doing
     * candidate scanning or {@code .mca} I/O on the server main thread).
     */
    public int scheduleAroundPlayer(@Nullable ServerPlayer player, int desiredRadiusChunks) {
        if (closed || player == null || !config.enabled || !config.onDemandLodEnabled) {
            return 0;
        }
        if (!MctgNeoPermissions.canReceiveLod(player)) {
            return 0;
        }
        AuthoritativePlayerPos pos = updatePlayerPosition(player);
        if (pos == null) return 0;
        int clamped = Math.clamp(desiredRadiusChunks, 0, config.maxClientRequestedDistanceChunks);
        playerDesiredRadius.put(player.getUUID(), clamped);
        if (clamped <= 0) return 0;

        PlayerScanTarget target = new PlayerScanTarget(
                player.getUUID(), pos.dimKey(), pos.chunkX(), pos.chunkZ(), clamped);
        submitOffThreadScan(() -> scanAndSubmitAroundTarget(target));
        return 0;
    }

    void submitOffThreadScan(Runnable task) {
        if (closed) return;
        try {
            scanExecutor.execute(() -> {
                if (!closed) {
                    try {
                        task.run();
                    } catch (Throwable t) {
                        LSSLogger.warn("[vss-mctg] Off-thread on-demand candidate scan failed: " + t.getMessage());
                    }
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    int scanAndSubmitAroundTarget(PlayerScanTarget target) {
        if (closed || target == null || !config.enabled || !config.onDemandLodEnabled) {
            return 0;
        }
        int effectiveRadius = Math.min(Math.max(0, target.desiredRadiusChunks()), scheduler.effectiveOuterMaxDistance());
        if (effectiveRadius <= 0 || target.dimKey() == null) {
            return 0;
        }
        int maxTilesBudget = Math.max(1, Math.min(
                MAX_CANDIDATE_TILES_PER_SCAN,
                Math.max(1, config.onDemandMaxTilesPerPlayerPerSec * 2)));
        String dimKey = target.dimKey();
        List<OnDemandLodScheduler.TileCoord> candidates = scheduler.collectCandidateTilesAround(
                dimKey,
                target.chunkX(),
                target.chunkZ(),
                effectiveRadius,
                maxTilesBudget,
                tc -> store.getPublishedTile8x8Mask(
                        dimKey, tc.regionX(), tc.regionZ(), tc.tileX(), tc.tileZ()) != -1L);
        if (candidates.isEmpty() || closed) {
            return 0;
        }
        return scheduler.submitPlayerTiles(
                target.playerId(), dimKey, target.chunkX(), target.chunkZ(), candidates);
    }

    @Nullable
    public AuthoritativePlayerPos updatePlayerPosition(@Nullable ServerPlayer player) {
        if (closed || player == null || player.hasDisconnected()) {
            return null;
        }
        String playerDimKey = NeoForgeYBandPublisher.encodeDimKey(player.serverLevel());
        if (playerDimKey == null || playerDimKey.isBlank()) {
            return null;
        }
        ChunkPos cp = player.chunkPosition();
        scheduler.updatePlayerPosition(player.getUUID(), playerDimKey, cp.x, cp.z);
        return updatePlayerPosition(player.getUUID(), playerDimKey, cp.x, cp.z);
    }

    @Nullable
    AuthoritativePlayerPos updatePlayerPosition(UUID playerId, String dimKey, int chunkX, int chunkZ) {
        if (closed || playerId == null || dimKey == null || dimKey.isBlank()) {
            return null;
        }
        AuthoritativePlayerPos pos = new AuthoritativePlayerPos(dimKey, chunkX, chunkZ, nanoClock.getAsLong());
        playerPositions.put(playerId, pos);
        return pos;
    }

    void setNanoClockForTest(LongSupplier clock) {
        this.nanoClock = clock != null ? clock : System::nanoTime;
    }

    public void refreshOnlinePlayerPositions(MinecraftServer srv) {
        if (closed || srv == null) return;
        List<ServerPlayer> online = srv.getPlayerList().getPlayers();
        Set<UUID> activeEligible = new HashSet<>(online.size() * 2);
        List<PlayerScanTarget> targets = new ArrayList<>(online.size());
        for (ServerPlayer sp : online) {
            if (sp == null) continue;
            UUID uuid = sp.getUUID();
            if (sp.hasDisconnected() || !MctgNeoPermissions.canReceiveLod(sp)) {
                removePlayer(uuid);
                continue;
            }
            AuthoritativePlayerPos pos = updatePlayerPosition(sp);
            if (pos != null) {
                activeEligible.add(uuid);
                Integer radius = playerDesiredRadius.get(uuid);
                if (radius != null && radius > 0) {
                    targets.add(new PlayerScanTarget(uuid, pos.dimKey(), pos.chunkX(), pos.chunkZ(), radius));
                }
            }
        }
        for (UUID trackedId : playerPositions.keySet()) {
            if (!activeEligible.contains(trackedId)) {
                removePlayer(trackedId);
            }
        }
        if (!targets.isEmpty() && periodicScanQueued.compareAndSet(false, true)) {
            submitOffThreadScan(() -> {
                try {
                    for (PlayerScanTarget t : targets) {
                        if (closed) break;
                        scanAndSubmitAroundTarget(t);
                    }
                } finally {
                    periodicScanQueued.set(false);
                }
            });
        }
    }

    public void removePlayer(UUID playerId) {
        if (playerId == null) return;
        playerPositions.remove(playerId);
        playerDesiredRadius.remove(playerId);
        scheduler.removePlayer(playerId);
    }

    public void invalidateChunk(ServerLevel level, int cx, int cz) {
        if (level == null || closed) return;
        String dimKey = NeoForgeYBandPublisher.encodeDimKey(level);
        if (dimKey != null) {
            scheduler.invalidateChunk(dimKey, cx, cz);
        }
        try {
            mcaRegionCache.clearChunkSlot(regionFilePath(level, cx >> 5, cz >> 5), cx, cz);
        } catch (Throwable ignored) {
        }
    }

    public void onServerTick(MinecraftServer srv) {
        if (closed) return;
        if (srv != null && (++serverTickCount % PLAYER_POS_REFRESH_TICKS == 0)) {
            refreshOnlinePlayerPositions(srv);
        }
        offscreenTerrainGen.onServerTick(srv);
    }

    public String formatStatus() {
        String base = formatStatusSnapshot(scheduler.config(), scheduler.status());
        V22PreloadCoordinator.StatusSnapshot ps = preloadCoordinator.status();
        return ps.state() == V22PreloadCoordinator.State.IDLE ? base : (base + ", " + ps.formatCompact());
    }

    static String formatStatusSnapshot(OnDemandLodScheduler.Config cfg, OnDemandLodScheduler.StatusSnapshot st) {
        if (cfg == null || st == null) {
            return "onDemand=inactive";
        }
        return "onDemand={enabled=" + st.enabled()
                + ", mode=" + cfg.terrainGenMode()
                + ", diskQ=" + st.pendingDiskTiles() + "/" + st.inFlightDiskTiles()
                + ", genQ=" + st.pendingTerrainGenTiles() + "/" + st.inFlightTerrainGenTiles()
                + ", converted=" + st.completedDiskTiles() + "t(" + st.completedDiskColumns() + "c)"
                + ", generated=" + st.completedGenTiles() + "t(" + st.completedGenColumns() + "c)"
                + ", yields=native:" + st.nativeYieldPauses() + "/mspt:" + st.msptYieldPauses()
                + ", cores=[diskRead=" + CpuAffinityBinder.formatBindingBrief(st.diskReadAffinity())
                + ", lodGenerate=" + CpuAffinityBinder.formatBindingBrief(st.lodEncodeAffinity())
                + ", terrainGen=" + CpuAffinityBinder.formatBindingBrief(st.terrainGenAffinity()) + "]}";
    }

    // ---- Cached .mca header & ProtoChunk nonFullMcaMask tracking ----

    @Nullable
    AnvilRegionReader.McaRegionMeta lookupOrLoadMcaRegionMeta(@Nullable Path mcaPath) {
        return mcaRegionCache.lookupOrLoad(mcaPath);
    }

    long readCachedMcaTileExistenceMask(@Nullable Path mcaPath, int tileX, int tileZ) {
        if (mcaPath == null || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) return 0L;
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        return meta == null ? 0L : meta.existenceMask((tileZ << 2) | tileX);
    }

    long nonFullMcaMaskForTile(@Nullable Path mcaPath, int tileX, int tileZ) {
        if (mcaPath == null || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) return 0L;
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        return meta == null ? 0L : meta.nonFullMask((tileZ << 2) | tileX);
    }

    long resolveConvertibleMcaMask(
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
            classifyMcaTileStatuses(regionDir, meta, tile, tileIdx, unverified);
        }
        return mcaMask & ~meta.nonFullMask(tileIdx);
    }

    TileProbeResult probeTileForRegionDir(
            String dimKey,
            Path regionDir,
            OnDemandLodScheduler.TileCoord tile,
            long inBorderMask,
            long loadedMask) {
        if (closed || publisher.isStorageWriteHalted() || dimKey == null || tile == null || inBorderMask == 0L) {
            return TileProbeResult.SKIP;
        }
        long publishedMask = store.getPublishedTile8x8Mask(
                dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ());
        long unpublishedMask = inBorderMask & ~publishedMask;
        if (unpublishedMask == 0L) {
            return TileProbeResult.ALREADY_PUBLISHED;
        }
        if ((unpublishedMask & loadedMask) != 0L) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        Path mcaPath = regionDir == null
                ? null
                : AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        if (meta == null) {
            return TileProbeResult.NEEDS_GENERATION;
        }
        int tileIdx = (tile.tileZ() << 2) | tile.tileX();
        long candidate = unpublishedMask & meta.existenceMask(tileIdx) & ~meta.nonFullMask(tileIdx);
        if (candidate == 0L) {
            return TileProbeResult.NEEDS_GENERATION;
        }
        if ((candidate & meta.convertibleMask(tileIdx)) != 0L) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        long convertibleMca = resolveConvertibleMcaMask(regionDir, mcaPath, tile, unpublishedMask);
        if ((unpublishedMask & convertibleMca) != 0L) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        return TileProbeResult.NEEDS_GENERATION;
    }

    long computeGenerateSkipMaskForRegionDir(
            String dimKey,
            Path regionDir,
            OnDemandLodScheduler.TileCoord tile,
            long inBorderMask,
            long loadedMask) {
        long publishedMask = store.getPublishedTile8x8Mask(
                dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ());
        long unpublishedInBorder = inBorderMask & ~publishedMask;
        if (unpublishedInBorder == 0L) {
            return -1L;
        }
        Path mcaPath = regionDir == null
                ? null
                : AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
        long convertibleMcaMask = resolveConvertibleMcaMask(regionDir, mcaPath, tile, unpublishedInBorder);
        return (~inBorderMask) | publishedMask | convertibleMcaMask | loadedMask;
    }

    private static void classifyMcaTileStatuses(
            Path regionDir,
            AnvilRegionReader.McaRegionMeta meta,
            OnDemandLodScheduler.TileCoord tile,
            int tileIdx,
            long checkMask) {
        List<AnvilRegionReader.RawChunkData> rawChunks = AnvilRegionReader.readTile8x8Chunks(
                regionDir, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ(), checkMask, null);
        long seenBits = 0L;
        long nonFullBits = 0L;
        long convertibleBits = 0L;
        for (AnvilRegionReader.RawChunkData raw : rawChunks) {
            int slot = ((raw.chunkZ() & 7) << 3) | (raw.chunkX() & 7);
            long bit = 1L << slot;
            seenBits |= bit;
            String status = parseChunkStatusOnly(raw);
            if (isTerrainReadyChunkStatus(status)) {
                convertibleBits |= bit;
            } else {
                nonFullBits |= bit;
            }
        }
        long missingOrCorruptBits = checkMask & ~seenBits;
        nonFullBits |= missingOrCorruptBits;
        meta.addConvertible(tileIdx, convertibleBits);
        meta.addNonFull(tileIdx, nonFullBits);
    }

    @Nullable
    static String parseChunkStatusOnly(AnvilRegionReader.RawChunkData raw) {
        try {
            CompoundTag tag = parseRawMcaChunkNbt(raw, SELECTIVE_KEYS_STATUS_ONLY, 64L * 1024L);
            return tag == null ? null : tag.getString("Status");
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isTerrainReadyChunkStatus(@Nullable String statusStr) {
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

    static boolean isEarlyProtoChunkStatus(@Nullable String statusStr) {
        if (statusStr == null || statusStr.isBlank()) return false;
        String norm = statusStr.trim().toLowerCase(Locale.ROOT);
        String bare = norm.startsWith("minecraft:") ? norm.substring("minecraft:".length()) : norm;
        if (EARLY_PROTO_STATUS_NAMES.contains(bare)) {
            return true;
        }
        if (TERRAIN_READY_STATUS_NAMES.contains(bare)) {
            return false;
        }
        try {
            ResourceLocation rl = ResourceLocation.tryParse(norm.contains(":") ? norm : "minecraft:" + norm);
            if (rl != null && BuiltInRegistries.CHUNK_STATUS.containsKey(rl)) {
                return BuiltInRegistries.CHUNK_STATUS.get(rl).isBefore(ChunkStatus.SURFACE);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ---- OnDemandLodScheduler.PlatformBackend implementation ----

    @Override
    public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
        if (closed || publisher.isStorageWriteHalted() || dimKey == null || tile == null) {
            return TileProbeResult.SKIP;
        }
        ServerLevel level = resolveLevelByDimKey(dimKey);
        if (level == null) return TileProbeResult.SKIP;
        long inBorderMask = worldBorderTileMask(level, tile);
        if (inBorderMask == 0L) return TileProbeResult.SKIP;

        long publishedMask = store.getPublishedTile8x8Mask(
                dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ());
        long unpublishedMask = inBorderMask & ~publishedMask;
        if (unpublishedMask == 0L) {
            return TileProbeResult.ALREADY_PUBLISHED;
        }
        if (hasAnyLoadedChunkInMask(level, tile, unpublishedMask)) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        Path regionDir = regionDirectory(level);
        Path mcaPath = AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        if (meta == null) {
            return TileProbeResult.NEEDS_GENERATION;
        }
        int tileIdx = (tile.tileZ() << 2) | tile.tileX();
        long candidate = unpublishedMask & meta.existenceMask(tileIdx) & ~meta.nonFullMask(tileIdx);
        if (candidate == 0L) {
            return TileProbeResult.NEEDS_GENERATION;
        }
        if ((candidate & meta.convertibleMask(tileIdx)) != 0L) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        long convertibleMca = resolveConvertibleMcaMask(regionDir, mcaPath, tile, unpublishedMask);
        if ((unpublishedMask & convertibleMca) != 0L) {
            return TileProbeResult.EXISTS_ON_DISK;
        }
        return TileProbeResult.NEEDS_GENERATION;
    }

    @Override
    public int convertTileFromDisk(
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            Executor lodEncodeExecutor,
            BooleanSupplier cancelled) {
        if (closed || publisher.isStorageWriteHalted() || (cancelled != null && cancelled.getAsBoolean())) {
            return 0;
        }
        ServerLevel level = resolveLevelByDimKey(dimKey);
        if (level == null) return 0;
        PolicyAndMask pm = captureTerminalPolicy(level);
        if (pm == null) return 0;

        long inBorderMask = worldBorderTileMask(level, tile);
        if (inBorderMask == 0L) return 0;
        long publishedMask = store.getPublishedTile8x8Mask(
                dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ());
        Path regionDir = regionDirectory(level);
        Path mcaPath = AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
        AnvilRegionReader.McaRegionMeta meta = lookupOrLoadMcaRegionMeta(mcaPath);
        int tileIdx = (tile.tileZ() << 2) | tile.tileX();
        long nonFullMask = meta == null ? 0L : meta.nonFullMask(tileIdx);
        long skipMask = (~inBorderMask) | publishedMask | nonFullMask;

        int delegatedLoaded = 0;
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                long bit = 1L << ((dz << 3) | dx);
                if ((skipMask & bit) != 0L) continue;
                int cx = minCx + dx;
                int cz = minCz + dz;
                if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(cx, cz))) {
                    skipMask |= bit;
                    publisher.markDirty(level, cx, cz);
                    delegatedLoaded++;
                }
            }
        }
        long filterMask = ~skipMask;
        if (filterMask == 0L) {
            return delegatedLoaded;
        }

        List<AnvilRegionReader.RawChunkData> rawChunks = AnvilRegionReader.readTile8x8Chunks(
                regionDir, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ(), filterMask, cancelled);
        if (rawChunks.isEmpty()) {
            return delegatedLoaded;
        }

        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        Holder<Biome> defaultBiome = resolveDefaultBiome(biomeRegistry);
        HolderGetter<Block> blockLookup = level.holderLookup(Registries.BLOCK);
        Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec = makeBiomeCodec(biomeRegistry, defaultBiome);
        int minSy = clampSectionY(level.getMinSection());
        int maxSy = clampSectionY(level.getMaxSection() - 1);
        if (maxSy < minSy) return delegatedLoaded;
        boolean hasSky = level.dimensionType().hasSkyLight();
        boolean copycatsEnabled = config.enableCreateCopycatProjection;

        List<CompletableFuture<V22Codec.ColumnPayload>> futures = new ArrayList<>(rawChunks.size());
        for (AnvilRegionReader.RawChunkData raw : rawChunks) {
            if (closed || publisher.isStorageWriteHalted() || (cancelled != null && cancelled.getAsBoolean())) {
                break;
            }
            futures.add(CompletableFuture.supplyAsync(() -> {
                if (closed || publisher.isStorageWriteHalted() || (cancelled != null && cancelled.getAsBoolean())) {
                    return null;
                }
                if (pm.snapshot().catalogEpoch() != store.currentEpoch()) {
                    return null;
                }
                return decodeRawMcaColumnPayload(
                        level, raw, dimKey, pm.mask(),
                        minSy, maxSy, hasSky, copycatsEnabled,
                        biomeRegistry, defaultBiome, blockLookup, biomeCodec, meta, tileIdx);
            }, lodEncodeExecutor));
        }

        List<V22Codec.ColumnPayload> batchColumns = new ArrayList<>(futures.size());
        for (CompletableFuture<V22Codec.ColumnPayload> f : futures) {
            try {
                V22Codec.ColumnPayload col = f.join();
                if (col == null) continue;
                if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(col.chunkX(), col.chunkZ()))) {
                    publisher.markDirty(level, col.chunkX(), col.chunkZ());
                    delegatedLoaded++;
                    continue;
                }
                batchColumns.add(col);
            } catch (Throwable ignored) {
            }
        }
        int committed = delegatedLoaded;
        if (!batchColumns.isEmpty()
                && !closed
                && !publisher.isStorageWriteHalted()
                && (cancelled == null || !cancelled.getAsBoolean())
                && pm.snapshot().catalogEpoch() == store.currentEpoch()) {
            int rx16 = CdnUrlSchema.chunkToBaseCoord(tile.minChunkX());
            int rz16 = CdnUrlSchema.chunkToBaseCoord(tile.minChunkZ());
            if (publisher.commitColdBaseBatch(pm.snapshot().catalogEpoch(), dimKey, rx16, rz16, batchColumns)) {
                committed += batchColumns.size();
            }
        }
        return committed;
    }

    @Override
    public int generateTileTerrain(
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            OnDemandLodScheduler.TerrainGenMode mode,
            Executor lodEncodeExecutor,
            BooleanSupplier shouldYield,
            BooleanSupplier cancelled) {
        if (closed || publisher.isStorageWriteHalted() || (cancelled != null && cancelled.getAsBoolean())) {
            return 0;
        }
        ServerLevel level = resolveLevelByDimKey(dimKey);
        if (level == null) return 0;
        PolicyAndMask pm = captureTerminalPolicy(level);
        if (pm == null) return 0;

        long inBorderMask = worldBorderTileMask(level, tile);
        if (inBorderMask == 0L) return 0;
        long publishedMask = store.getPublishedTile8x8Mask(
                dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ());
        long unpublishedInBorder = inBorderMask & ~publishedMask;
        if (unpublishedInBorder == 0L) return 0;

        Path regionDir = regionDirectory(level);
        Path mcaPath = AnvilRegionReader.regionFilePath(regionDir, tile.regionX(), tile.regionZ());
        long convertibleMcaMask = resolveConvertibleMcaMask(regionDir, mcaPath, tile, unpublishedInBorder);
        long skipMask = (~inBorderMask) | publishedMask | convertibleMcaMask;

        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                long bit = 1L << ((dz << 3) | dx);
                if ((skipMask & bit) != 0L) continue;
                int cx = minCx + dx;
                int cz = minCz + dz;
                if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(cx, cz))) {
                    skipMask |= bit;
                    publisher.markDirty(level, cx, cz);
                }
            }
        }
        if (skipMask == -1L) return 0;

        return offscreenTerrainGen.generateTile(
                level, dimKey, tile, mode, pm.snapshot(), pm.mask(), skipMask,
                lodEncodeExecutor, shouldYield, scheduler::pauseWhileYielding, cancelled);
    }

    @Override
    public int activeNativeGenerationCount() {
        return globalActiveNativeGenCount();
    }

    @Override
    public double currentServerMspt() {
        return server == null ? 0.0 : (server.getAverageTickTimeNanos() / 1_000_000.0);
    }

    @Override
    public boolean isPlayerNearTile(
            UUID playerId,
            String dimKey,
            int tileCenterChunkX,
            int tileCenterChunkZ,
            int maxDistanceChunks) {
        if (closed || playerId == null || dimKey == null || maxDistanceChunks <= 0) {
            return false;
        }
        AuthoritativePlayerPos pos = playerPositions.get(playerId);
        if (pos == null || !dimKey.equals(pos.dimKey())) {
            return false;
        }
        if ((nanoClock.getAsLong() - pos.updatedNanos()) > PLAYER_POS_STALE_NANOS) {
            playerPositions.remove(playerId, pos);
            return false;
        }
        long dx = Math.abs((long) pos.chunkX() - tileCenterChunkX);
        long dz = Math.abs((long) pos.chunkZ() - tileCenterChunkZ);
        return Math.max(dx, dz) <= maxDistanceChunks;
    }

    @Override
    public void close() {
        closed = true;
        preloadCoordinator.close();
        scanExecutor.shutdown();
        try {
            if (!scanExecutor.awaitTermination(1, TimeUnit.SECONDS)) {
                scanExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            scanExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        playerPositions.clear();
        playerDesiredRadius.clear();
        mcaRegionCache.clear();
        offscreenTerrainGen.close();
        scheduler.close();
    }

    // ---- Disk .mca helpers (delegated to shared AnvilRegionReader) ----

    public static Path regionDirectory(ServerLevel level) {
        Path worldRoot = level.getServer().getWorldPath(LevelResource.ROOT);
        return DimensionType.getStorageFolder(level.dimension(), worldRoot).resolve("region");
    }

    public static Path regionFilePath(ServerLevel level, int regionX, int regionZ) {
        return AnvilRegionReader.regionFilePath(regionDirectory(level), regionX, regionZ);
    }

    static CompoundTag parseRawMcaChunkNbt(AnvilRegionReader.RawChunkData raw, boolean includeBlockEntities) throws IOException {
        return parseRawMcaChunkNbt(raw, includeBlockEntities, MAX_CHUNK_DECOMPRESSED_NBT_BYTES);
    }

    static int clampSectionY(int sy) {
        return V22Codec.clampSectionY(sy);
    }

    static CompoundTag parseRawMcaChunkNbt(
            AnvilRegionReader.RawChunkData raw,
            boolean includeBlockEntities,
            long maxDecompressedBytes) throws IOException {
        Set<String> whitelist = includeBlockEntities ? SELECTIVE_KEYS_WITH_BE : SELECTIVE_KEYS_BASE;
        return parseRawMcaChunkNbt(raw, whitelist, maxDecompressedBytes);
    }

    static CompoundTag parseRawMcaChunkNbt(
            AnvilRegionReader.RawChunkData raw,
            Set<String> whitelist,
            long maxDecompressedBytes) throws IOException {
        if (raw == null || raw.compressedBytes() == null || raw.compressedBytes().length == 0
                || raw.compressedBytes().length > MAX_CHUNK_COMPRESSED_BYTES) {
            return null;
        }
        long budget = Math.max(1L, maxDecompressedBytes);
        try (InputStream dec = openDecompressedStream(raw);
             DataInputStream in = dec == null ? null : new DataInputStream(dec)) {
            if (in == null) return null;
            return readSelectiveRootCompound(in, whitelist, budget);
        } catch (NbtAccounterException accErr) {
            throw accErr;
        } catch (Exception fallback) {
            try (InputStream dec = openDecompressedStream(raw);
                 DataInputStream in = dec == null ? null : new DataInputStream(dec)) {
                return in == null ? null : NbtIo.read(in, NbtAccounter.create(budget));
            }
        }
    }

    @Nullable
    private static InputStream openDecompressedStream(AnvilRegionReader.RawChunkData raw) throws IOException {
        InputStream standard = AnvilRegionReader.openStandardDecompressedStream(raw);
        if (standard != null) {
            return standard;
        }
        RegionFileVersion version = RegionFileVersion.fromId(raw.compressionVersionId());
        if (version == null || version == RegionFileVersion.VERSION_CUSTOM) {
            return null;
        }
        return version.wrap(new ByteArrayInputStream(raw.compressedBytes()));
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
                    if ("block_entities".equals(key) && tagType == Tag.TAG_LIST) {
                        result.put(key, readSelectiveBlockEntitiesList(input, accounter, skipAccounter));
                    } else {
                        result.put(key, type.load(input, accounter));
                    }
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

    /**
     * Streams the {@code "block_entities"} list element-by-element so massive container inventories
     * (Create Item Vaults, storage drawers, AE2/RS drives > 64 MiB) are skipped in-place via
     * {@code TagType.skip} with zero heap retention, keeping ONLY Copycat visual material tags.
     */
    private static ListTag readSelectiveBlockEntitiesList(
            DataInput input,
            NbtAccounter retainedAccounter,
            NbtAccounter skipAccounter) throws IOException {
        byte elemType = input.readByte();
        int count = input.readInt();
        ListTag retained = new ListTag();
        if (count <= 0) {
            return retained;
        }
        if (elemType != Tag.TAG_COMPOUND) {
            TagTypes.getType(elemType).skip(input, count, skipAccounter);
            return retained;
        }
        skipAccounter.pushDepth();
        try {
            for (int i = 0; i < count; i++) {
                CompoundTag copycatBe = readSelectiveCopycatBlockEntity(input, retainedAccounter, skipAccounter);
                if (copycatBe != null) {
                    retained.add(copycatBe);
                }
            }
        } finally {
            skipAccounter.popDepth();
        }
        return retained;
    }

    @Nullable
    private static CompoundTag readSelectiveCopycatBlockEntity(
            DataInput input,
            NbtAccounter retainedAccounter,
            NbtAccounter skipAccounter) throws IOException {
        String id = null;
        Integer x = null;
        Integer y = null;
        Integer z = null;
        CompoundTag matUpper = null;
        CompoundTag matLower = null;
        CompoundTag matData = null;
        boolean rejected = false;

        skipAccounter.pushDepth();
        try {
            byte fType;
            while ((fType = input.readByte()) != 0) {
                String fKey = input.readUTF();
                var type = TagTypes.getType(fType);
                if (rejected) {
                    type.skip(input, skipAccounter);
                    continue;
                }
                if ("id".equals(fKey) && fType == Tag.TAG_STRING) {
                    id = input.readUTF();
                    if (id.isEmpty() || !id.toLowerCase(Locale.ROOT).contains("copycat")) {
                        rejected = true;
                        matUpper = null;
                        matLower = null;
                        matData = null;
                    }
                } else if ("x".equals(fKey) && fType == Tag.TAG_INT) {
                    x = input.readInt();
                } else if ("y".equals(fKey) && fType == Tag.TAG_INT) {
                    y = input.readInt();
                } else if ("z".equals(fKey) && fType == Tag.TAG_INT) {
                    z = input.readInt();
                } else if ("Material".equals(fKey) && fType == Tag.TAG_COMPOUND) {
                    matUpper = (CompoundTag) type.load(input, retainedAccounter);
                } else if ("material".equals(fKey) && fType == Tag.TAG_COMPOUND) {
                    matLower = (CompoundTag) type.load(input, retainedAccounter);
                } else if ("material_data".equals(fKey) && fType == Tag.TAG_COMPOUND) {
                    matData = (CompoundTag) type.load(input, retainedAccounter);
                } else {
                    type.skip(input, skipAccounter);
                }
            }
        } finally {
            skipAccounter.popDepth();
        }

        if (rejected || id == null || x == null || y == null || z == null) {
            return null;
        }
        CompoundTag out = new CompoundTag();
        out.putString("id", id);
        out.putInt("x", x);
        out.putInt("y", y);
        out.putInt("z", z);
        if (matUpper != null) out.put("Material", matUpper);
        if (matLower != null) out.put("material", matLower);
        if (matData != null) out.put("material_data", matData);
        return out;
    }

    @Nullable
    V22Codec.ColumnPayload decodeRawMcaColumnPayload(
            ServerLevel level,
            AnvilRegionReader.RawChunkData raw,
            String dimKey,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            int minSy,
            int maxSy,
            boolean hasSky,
            boolean copycatsEnabled,
            Registry<Biome> biomeRegistry,
            @Nullable Holder<Biome> defaultBiome,
            HolderGetter<Block> blockLookup,
            @Nullable Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec,
            @Nullable AnvilRegionReader.McaRegionMeta mcaMeta,
            int tileIdx) {
        int slot = ((raw.chunkZ() & 7) << 3) | (raw.chunkX() & 7);
        long slotBit = 1L << slot;
        try {
            if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(raw.chunkX(), raw.chunkZ()))) {
                publisher.markDirty(level, raw.chunkX(), raw.chunkZ());
                return null;
            }
            if (publisher.pipeline().hasLiveColumnActivity(dimKey, raw.chunkX(), raw.chunkZ())) {
                return null;
            }
            CompoundTag chunkNbt = parseRawMcaChunkNbt(raw, copycatsEnabled);
            if (chunkNbt == null) {
                if (mcaMeta != null) mcaMeta.addNonFull(tileIdx, slotBit);
                return null;
            }
            String statusStr = chunkNbt.getString("Status");
            if (!isTerrainReadyChunkStatus(statusStr)) {
                if (mcaMeta != null) mcaMeta.addNonFull(tileIdx, slotBit);
                return null;
            }
            if (mcaMeta != null) {
                mcaMeta.addConvertible(tileIdx, slotBit);
            }
            ListTag sectionsList = chunkNbt.getList("sections", Tag.TAG_COMPOUND);
            if (sectionsList.isEmpty()) return null;

            int clampedMinSy = clampSectionY(minSy);
            int clampedMaxSy = clampSectionY(maxSy);
            if (clampedMaxSy < clampedMinSy) return null;

            Map<BlockPos, BlockState> copycats = copycatsEnabled
                    ? CreateCopycatResolver.extractCopycatOverridesFromNbt(
                            chunkNbt, blockLookup, raw.chunkX(), raw.chunkZ())
                    : Map.of();
            Map<Integer, Map<BlockPos, BlockState>> copycatsBySy = NeoForgeYBandPublisher.groupBySectionY(copycats);

            List<NeoForgeYBandPublisher.DetachedSection> extracted = AntiXrayCompat.callSerializing(() ->
                    extractSectionsFromChunkNbt(
                            sectionsList, clampedMinSy, clampedMaxSy, hasSky, copycatsBySy, xrayMask,
                            biomeRegistry, biomeCodec, defaultBiome));
            if (extracted == null) return null;

            if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(raw.chunkX(), raw.chunkZ()))) {
                publisher.markDirty(level, raw.chunkX(), raw.chunkZ());
                return null;
            }
            return NeoForgeYBandPublisher.buildColumnPayload(
                    raw.chunkX(), raw.chunkZ(), clampedMinSy, clampedMaxSy, hasSky, extracted);
        } catch (Throwable err) {
            long suppressed = convertErrorLog.recordAndTryAcquire(System.nanoTime() / 1_000_000L);
            if (suppressed > 0) {
                LSSLogger.warn("[vss-mctg] Offline .mca column decode failed at ("
                        + raw.chunkX() + "," + raw.chunkZ() + ") in " + dimKey
                        + " (count=" + suppressed + "): " + err);
            }
            return null;
        }
    }

    private record ParsedRawSection(
            int sy,
            @Nullable BlockState[] states,
            @Nullable PalettedContainerRO<Holder<Biome>> biomeContainer,
            @Nullable byte[] blockLight,
            @Nullable byte[] skyLight) {}

    @Nullable
    static List<NeoForgeYBandPublisher.DetachedSection> extractSectionsFromChunkNbt(
            ListTag sectionsList,
            int minSy,
            int maxSy,
            boolean hasSky,
            Map<Integer, Map<BlockPos, BlockState>> copycatsBySy,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            Registry<Biome> biomeRegistry,
            @Nullable Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec,
            @Nullable Holder<Biome> plainsFallback) {
        int clampedMinSy = clampSectionY(minSy);
        int clampedMaxSy = clampSectionY(maxSy);
        if (clampedMaxSy < clampedMinSy) {
            return List.of();
        }
        int totalSpan = clampedMaxSy - clampedMinSy + 1;
        ParsedRawSection[] byIdx = new ParsedRawSection[totalSpan];
        NeoForgeYBandPublisher.BiomeIdentityCursor biomeCursor = new NeoForgeYBandPublisher.BiomeIdentityCursor();
        int minContentSy = Integer.MAX_VALUE;
        int maxContentSy = Integer.MIN_VALUE;
        boolean hasAnyStoredSkyLight = false;

        for (int i = 0; i < sectionsList.size(); i++) {
            CompoundTag secTag = sectionsList.getCompound(i);
            if (!secTag.contains("Y", Tag.TAG_ANY_NUMERIC)) continue;
            int sy = secTag.getInt("Y");
            if (sy < clampedMinSy || sy > clampedMaxSy) continue;

            byte[] blockLight = V22Codec.normalizeLightBytes(secTag.getByteArray("BlockLight"));
            byte[] skyLight = hasSky ? V22Codec.normalizeLightBytes(secTag.getByteArray("SkyLight")) : null;
            if (skyLight != null) {
                hasAnyStoredSkyLight = true;
            }

            PalettedContainer<BlockState> stateContainer;
            if (secTag.contains("block_states", Tag.TAG_COMPOUND)) {
                var res = BlockCodecHolder.BLOCK_STATE_CODEC.parse(NbtOps.INSTANCE, secTag.getCompound("block_states"));
                stateContainer = res.resultOrPartial(ignored -> {}).orElse(null);
                if (stateContainer == null) {
                    return null;
                }
            } else {
                stateContainer = new PalettedContainer<>(
                        Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                        PalettedContainer.Strategy.SECTION_STATES);
            }

            Map<BlockPos, BlockState> secCopycats = copycatsBySy.get(sy);
            if (secCopycats != null && !secCopycats.isEmpty()) {
                for (Map.Entry<BlockPos, BlockState> e : secCopycats.entrySet()) {
                    BlockPos bp = e.getKey();
                    stateContainer.set(bp.getX() & 15, bp.getY() & 15, bp.getZ() & 15, e.getValue());
                }
            }

            PalettedContainerRO<Holder<Biome>> biomeContainer;
            if (biomeCodec != null && secTag.contains("biomes", Tag.TAG_COMPOUND)) {
                var bRes = biomeCodec.parse(NbtOps.INSTANCE, secTag.getCompound("biomes"));
                biomeContainer = bRes.resultOrPartial(ignored -> {}).orElse(null);
                if (biomeContainer == null && plainsFallback != null) {
                    biomeContainer = new PalettedContainer<>(
                            biomeRegistry.asHolderIdMap(), plainsFallback,
                            PalettedContainer.Strategy.SECTION_BIOMES);
                }
            } else if (plainsFallback != null) {
                biomeContainer = new PalettedContainer<>(
                        biomeRegistry.asHolderIdMap(), plainsFallback,
                        PalettedContainer.Strategy.SECTION_BIOMES);
            } else {
                biomeContainer = null;
            }

            LevelChunkSection section = biomeContainer != null
                    ? dev.vox.lss.platform.SectionConstruction.fromContainers(stateContainer, biomeContainer, biomeRegistry)
                    : null;
            boolean nonAir = section != null ? !section.hasOnlyAir() : stateContainer.maybeHas(st -> !st.isAir());

            BlockState[] states = null;
            if (nonAir) {
                minContentSy = Math.min(minContentSy, sy);
                maxContentSy = Math.max(maxContentSy, sy);
                LevelChunkSection working = section;
                if (xrayMask != null) {
                    working = applyXrayMaskOrFailClosed(working, sy, xrayMask, biomeRegistry);
                    if (working == null) {
                        return null; // Fail closed: never publish unmasked blocks when Anti-Xray is active.
                    }
                }
                states = new BlockState[4096];
                DataLayer emissiveFallback = blockLight == null ? new DataLayer() : null;
                boolean anyEmissive = false;
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState st = working != null
                                    ? working.getBlockState(x, y, z)
                                    : stateContainer.get(x, y, z);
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
                if (anyEmissive) {
                    blockLight = emissiveFallback.getData();
                }
            }

            byIdx[sy - clampedMinSy] = new ParsedRawSection(sy, states, biomeContainer, blockLight, skyLight);
        }

        final boolean noContent = minContentSy == Integer.MAX_VALUE;
        byte[][] synthSkyByIdx = null;
        if (hasSky && !hasAnyStoredSkyLight && !noContent) {
            synthSkyByIdx = synthesizeMissingColumnSkyLight(byIdx, clampedMinSy, minContentSy, maxContentSy);
        }

        final int lo = minContentSy - 1;
        final int hi = maxContentSy + 1;
        List<NeoForgeYBandPublisher.DetachedSection> detached = new ArrayList<>(Math.min(totalSpan, sectionsList.size() + 2));
        PalettedContainerRO<Holder<Biome>> fallbackBiomeContainer = plainsFallback != null
                ? new PalettedContainer<>(biomeRegistry.asHolderIdMap(), plainsFallback, PalettedContainer.Strategy.SECTION_BIOMES)
                : null;

        for (int idx = 0; idx < totalSpan; idx++) {
            int sy = clampedMinSy + idx;
            ParsedRawSection parsed = byIdx[idx];
            BlockState[] states = parsed == null ? null : parsed.states();
            byte[] blockLight = parsed == null ? null : parsed.blockLight();
            byte[] skyLight = synthSkyByIdx != null ? synthSkyByIdx[idx] : (parsed == null ? null : parsed.skyLight());
            if (states == null && blockLight == null && skyLight == null) {
                continue;
            }
            if (states == null && blockLight == null && (noContent || sy < lo || sy > hi)) {
                continue;
            }
            PalettedContainerRO<Holder<Biome>> bc = parsed != null && parsed.biomeContainer() != null
                    ? parsed.biomeContainer()
                    : fallbackBiomeContainer;
            String[] biomes = biomeCursor.extractSectionBiomes(bc);
            detached.add(new NeoForgeYBandPublisher.DetachedSection(sy, states, biomes, blockLight, skyLight));
        }
        return detached;
    }

    @FunctionalInterface
    interface SkyVoxelNextLight {
        int nextLight(int sectionIdx, int voxelIndex, int currentSky);
    }

    private static byte[][] synthesizeMissingColumnSkyLight(
            ParsedRawSection[] byIdx,
            int minSy,
            int minContentSy,
            int maxContentSy) {
        return synthesizeSkyLightGrid(
                minSy,
                byIdx.length,
                minContentSy,
                maxContentSy,
                idx -> byIdx[idx] != null && byIdx[idx].states() != null,
                (idx, voxelIndex, cur) -> {
                    BlockState st = byIdx[idx].states()[voxelIndex];
                    if (st == null || st.isAir()) {
                        return cur;
                    }
                    if (st.canOcclude()) {
                        return 0;
                    }
                    int lb = st.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                    return NeoForgeOffscreenTerrainGen.nextSkyLightAfterBlock(
                            cur, false, false, lb, st.useShapeForLightOcclusion());
                });
    }

    static byte[][] synthesizeSkyLightGrid(
            int minSy,
            int count,
            int minContentSy,
            int maxContentSy,
            java.util.function.IntPredicate hasNonAirSectionAtIdx,
            SkyVoxelNextLight voxelStep) {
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
            if (!hasNonAirSectionAtIdx.test(idx)) {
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
                        int next = voxelStep.nextLight(idx, yOff | row | x, cur);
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

    @Nullable
    static LevelChunkSection applyXrayMaskOrFailClosed(
            @Nullable LevelChunkSection working,
            int sectionY,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            @Nullable Registry<Biome> biomeRegistry) {
        if (xrayMask == null) return working;
        if (working == null || biomeRegistry == null) return null;
        return XrayMaskFilter.mask(working, sectionY, xrayMask.mask(), xrayMask.kind(), biomeRegistry);
    }

    @Nullable
    private static Holder<Biome> resolveDefaultBiome(@Nullable Registry<Biome> biomeRegistry) {
        if (biomeRegistry == null) return null;
        Optional<Holder.Reference<Biome>> plains = biomeRegistry.getHolder(Biomes.PLAINS);
        if (plains.isPresent()) return plains.get();
        return biomeRegistry.holders().findFirst().map(h -> (Holder<Biome>) h).orElse(null);
    }

    @Nullable
    private static Codec<PalettedContainerRO<Holder<Biome>>> makeBiomeCodec(
            Registry<Biome> biomeRegistry,
            @Nullable Holder<Biome> defaultBiome) {
        if (biomeRegistry == null || defaultBiome == null) return null;
        return PalettedContainer.codecRO(
                biomeRegistry.asHolderIdMap(),
                biomeRegistry.holderByNameCodec(),
                PalettedContainer.Strategy.SECTION_BIOMES,
                defaultBiome);
    }

    // ---- Internal helpers ----

    private record PolicyAndMask(
            MctgSubServerConfig.PublishedPolicySnapshot snapshot,
            @Nullable XrayMaskManager.MaskEntry mask) {}

    @Nullable
    private PolicyAndMask captureTerminalPolicy(ServerLevel level) {
        var snap = publishedPolicy.get();
        if (snap == null) return null;
        if (tunnel != null) {
            var ns = tunnel.publicationNamespace();
            if (ns == null || snap.catalogEpoch() != ns.epoch() || !snap.identity().equals(ns.identity())) {
                return null;
            }
        } else if (snap.catalogEpoch() != store.currentEpoch()) {
            return null;
        }
        Optional<XrayMaskManager.MaskEntry> terminal = XrayMaskManager.terminalEntryForActive(level);
        if (terminal == null) return null;
        XrayMaskManager.MaskEntry mask = terminal.orElse(null);
        String dim = level.dimension().location().toString();
        if (!MctgNeoServer.maskFingerprint(mask).equals(snap.xrayFingerprintsByDimension().get(dim))) {
            return null;
        }
        return new PolicyAndMask(snap, mask);
    }

    @Nullable
    private ServerLevel resolveLevelByDimKey(String dimKey) {
        String normDim = CdnUrlSchema.tryNormalizeDimKey(dimKey);
        if (server == null || normDim == null) return null;
        for (ServerLevel level : server.getAllLevels()) {
            if (normDim.equals(NeoForgeYBandPublisher.encodeDimKey(level))) {
                return level;
            }
        }
        return null;
    }

    private static long worldBorderTileMask(ServerLevel level, OnDemandLodScheduler.TileCoord tile) {
        var border = level.getWorldBorder();
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        long mask = 0L;
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                if (border.isWithinBounds(new ChunkPos(minCx + dx, minCz + dz))) {
                    mask |= (1L << ((dz << 3) | dx));
                }
            }
        }
        return mask;
    }

    private static boolean hasAnyLoadedChunkInMask(ServerLevel level, OnDemandLodScheduler.TileCoord tile, long bitMask) {
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        var dim = level.dimension();
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                if (((bitMask >>> ((dz << 3) | dx)) & 1L) != 0L
                        && MctgNeoServer.isChunkLoaded(dim, ChunkPos.asLong(minCx + dx, minCz + dz))) {
                    return true;
                }
            }
        }
        return false;
    }
}
