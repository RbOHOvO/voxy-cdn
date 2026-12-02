package dev.vox.lss.mctg.server;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.LogThrottle;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.compat.AntiXrayCompat;
import dev.vox.lss.networking.server.XrayMaskFilter;
import dev.vox.lss.networking.server.XrayMaskManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Mth;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Distant-Horizons-style offscreen LOD terrain generator for MC 1.21.1 NeoForge supporting
 * {@code SURFACE}, {@code FEATURES} (default), and {@code FULL_CHUNK} modes with full
 * Tectonic / Terralith / modded-world-height &amp; world-border safety.
 *
 * <p>Key safety invariants:
 * <ul>
 *   <li>Always constructs transient {@link ProtoChunk}s with {@code level} as the actual
 *       {@link net.minecraft.world.level.LevelHeightAccessor} (NEVER hardcoding {@code [-64, 320]});</li>
 *   <li>Checks {@code level.getWorldBorder().isWithinBounds(pos)} before generating any column;</li>
 *   <li>Uses an isolated {@link OffscreenWorldGenRegion} that NEVER invokes
 *       {@code ServerLevel.onBlockStateChange} (zero POI pollution), NEVER spawns entities onto
 *       the live level, NEVER creates {@code ChunkMap} tickets, and NEVER writes {@code .mca} files
 *       in {@code SURFACE} / {@code FEATURES} modes;</li>
 *   <li>Runs {@link NoiseBasedChunkGenerator}'s biome &amp; noise math directly on the calling
 *       CPU-pinned {@code terrainGenExecutor} thread (falling back safely to the public
 *       {@link ChunkGenerator} methods for custom/subclassed generators);</li>
 *   <li>Wraps {@code applyCarvers} and {@code applyBiomeDecoration} in per-chunk {@code try/catch}
 *       so exotic modded features degrade gracefully to {@code SURFACE + CARVERS} without crashing.</li>
 * </ul>
 */
public final class NeoForgeOffscreenTerrainGen implements AutoCloseable {
    public static final TicketType<ChunkPos> MCTG_LOD_GEN_TICKET =
            TicketType.create("mctg_lod_gen", Comparator.comparingLong(ChunkPos::toLong));

    private static final int SUB_BATCH_SIZE = 4; // 4x4 inner + 1-chunk halo = 6x6 transient ProtoChunk grid
    private static final int MAX_FULL_CHUNK_CONCURRENT = 8;
    private static final int FULL_CHUNK_TIMEOUT_TICKS = 300; // 15s at 20 TPS
    static final int MAX_DEFERRED_RELEASES_PER_TICK = 32;
    private static final LogThrottle FEATURE_WARN_THROTTLE = new LogThrottle(60_000L);
    private static final byte[] FULL_SKY_SECTION_BYTES = filledArray(2048, (byte) 0xFF);
    private static final EnumSet<Heightmap.Types> FEATURE_HEIGHTMAPS = EnumSet.of(
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.WORLD_SURFACE);

    private record DimChunkKey(ResourceKey<Level> dimension, long chunkLong) {}

    private static final ConcurrentHashMap<DimChunkKey, AtomicInteger> ACTIVE_LOD_FULL_CHUNK_TICKETS =
            new ConcurrentHashMap<>();

    static void retainLodFullChunkTicket(ResourceKey<Level> dimension, long chunkLong) {
        if (dimension == null) {
            return;
        }
        DimChunkKey key = new DimChunkKey(dimension, chunkLong);
        ACTIVE_LOD_FULL_CHUNK_TICKETS.compute(key, (k, count) -> {
            if (count == null) {
                return new AtomicInteger(1);
            }
            count.incrementAndGet();
            return count;
        });
    }

    static void releaseLodFullChunkTicket(ResourceKey<Level> dimension, long chunkLong) {
        if (dimension == null) {
            return;
        }
        DimChunkKey key = new DimChunkKey(dimension, chunkLong);
        ACTIVE_LOD_FULL_CHUNK_TICKETS.computeIfPresent(key, (k, count) ->
                count.decrementAndGet() <= 0 ? null : count);
    }

    static boolean isLodFullChunkTicket(ResourceKey<Level> dimension, long chunkLong) {
        if (dimension == null || ACTIVE_LOD_FULL_CHUNK_TICKETS.isEmpty()) {
            return false;
        }
        AtomicInteger count = ACTIVE_LOD_FULL_CHUNK_TICKETS.get(new DimChunkKey(dimension, chunkLong));
        return count != null && count.get() > 0;
    }

    static void resetLodFullChunkTicketsForTest() {
        ACTIVE_LOD_FULL_CHUNK_TICKETS.clear();
    }

    /**
     * Returns {@code true} if {@code (level, pos)} is currently held by a {@code FULL_CHUNK}
     * LOD generation ticket so {@code NeoForgeWorldGenPriorityMixin} does not mistake LOD work
     * for native player worldgen.
     */
    public static boolean isLodFullChunkTicket(ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null || ACTIVE_LOD_FULL_CHUNK_TICKETS.isEmpty()) {
            return false;
        }
        return isLodFullChunkTicket(level.dimension(), pos.toLong());
    }

    private static final class PendingFullChunk {
        final DimChunkKey key;
        final ServerLevel level;
        final ChunkPos pos;
        final CompletableFuture<NeoForgeYBandPublisher.RawColumnCapture> done = new CompletableFuture<>();
        final AtomicBoolean permitReleased = new AtomicBoolean(false);
        final AtomicBoolean ticketRefReleased = new AtomicBoolean(false);
        int ticksWaiting = 0;

        PendingFullChunk(DimChunkKey key, ServerLevel level, ChunkPos pos) {
            this.key = key;
            this.level = level;
            this.pos = pos;
        }
    }

    private final MinecraftServer server;
    private final V22RegionStore store;
    private final NeoForgeYBandPublisher publisher;
    private final Semaphore fullChunkPermits = new Semaphore(MAX_FULL_CHUNK_CONCURRENT);
    private final Map<DimChunkKey, PendingFullChunk> activeFullChunks = new LinkedHashMap<>();
    private final Map<DimChunkKey, Runnable> deferredTicketReleases = new LinkedHashMap<>();
    private final Object fullChunkLock = new Object();
    private final AtomicBoolean biomesSafeFallbackTripped = new AtomicBoolean(false);
    private volatile boolean closed = false;

    public NeoForgeOffscreenTerrainGen(
            MinecraftServer server,
            V22RegionStore store,
            NeoForgeYBandPublisher publisher) {
        this.server = server;
        this.store = store;
        this.publisher = publisher;
    }

    /**
     * Generates unpublished, absent-from-disk columns inside {@code tile} using {@code mode},
     * dispatches encoding onto {@code lodEncodeExecutor}, and returns the number of published columns.
     */
    boolean isBiomesSafeFallbackTripped() {
        return biomesSafeFallbackTripped.get();
    }

    static boolean isConcurrencyHazard(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof java.util.ConcurrentModificationException
                    || cur instanceof ArrayIndexOutOfBoundsException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("LegacyRandomSource")
                    || msg.contains("ThreadingDetector")
                    || msg.contains("multiple threads")
                    || msg.contains("off-main")
                    || msg.contains("Asynchronous"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    boolean tripBiomesSafeFallbackIfHazard(String stage, String dimKey, int cx, int cz, Throwable t) {
        if (!isConcurrencyHazard(t)) {
            return false;
        }
        if (biomesSafeFallbackTripped.compareAndSet(false, true)) {
            LSSLogger.warn("[vss-mctg] Offscreen " + stage + " hit modded thread-safety hazard at "
                    + dimKey + " (" + cx + "," + cz + ") (" + t.getClass().getSimpleName()
                    + ": " + t.getMessage() + "); tripping circuit-breaker to safe BIOMES+NOISE mode.");
        }
        return true;
    }

    public int generateTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            OnDemandLodScheduler.TerrainGenMode mode,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            long skipMask,
            Executor lodEncodeExecutor,
            BooleanSupplier shouldYield,
            Predicate<BooleanSupplier> pauseWhileYielding,
            BooleanSupplier cancelled) {
        if (closed || level == null || snap == null || publisher.isStorageWriteHalted()
                || (cancelled != null && cancelled.getAsBoolean())) {
            return 0;
        }
        OnDemandLodScheduler.TerrainGenMode effectiveMode = mode == null ? OnDemandLodScheduler.TerrainGenMode.FEATURES : mode;
        if (effectiveMode != OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK && biomesSafeFallbackTripped.get()) {
            return generateSurfaceOrBiomesTile(
                    level, dimKey, tile, snap, xrayMask, skipMask,
                    lodEncodeExecutor, shouldYield, pauseWhileYielding, cancelled, true);
        }
        return switch (effectiveMode) {
            case SURFACE -> generateSurfaceOrBiomesTile(
                    level, dimKey, tile, snap, xrayMask, skipMask,
                    lodEncodeExecutor, shouldYield, pauseWhileYielding, cancelled, false);
            case FEATURES -> generateFeaturesTile(
                    level, dimKey, tile, snap, xrayMask, skipMask,
                    lodEncodeExecutor, shouldYield, pauseWhileYielding, cancelled);
            case FULL_CHUNK -> generateFullChunkTile(
                    level, dimKey, tile, snap, xrayMask, skipMask,
                    lodEncodeExecutor, shouldYield, pauseWhileYielding, cancelled);
        };
    }

    private record SurfaceGenCtx(
            ChunkGenerator generator,
            RandomState randomState,
            Registry<Biome> biomeRegistry,
            long seed,
            DifficultyInstance difficultySnap,
            WorldOptions noStructures,
            ChunkStep surfaceStep,
            net.minecraft.world.level.border.WorldBorder worldBorder,
            boolean hasSky,
            int rawMinSy,
            int minSy,
            int maxSy) {
        static @Nullable SurfaceGenCtx create(ServerLevel level) {
            int rawMinSy = level.getMinSection();
            int minSy = NeoForgeOnDemandLodService.clampSectionY(rawMinSy);
            int maxSy = NeoForgeOnDemandLodService.clampSectionY(level.getMaxSection() - 1);
            if (maxSy < minSy) return null;
            long seed = level.getSeed();
            return new SurfaceGenCtx(
                    level.getChunkSource().getGenerator(),
                    level.getChunkSource().randomState(),
                    level.registryAccess().registryOrThrow(Registries.BIOME),
                    seed,
                    snapshotDifficulty(level),
                    new WorldOptions(seed, false, false),
                    ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.SURFACE),
                    level.getWorldBorder(),
                    level.dimensionType().hasSkyLight(),
                    rawMinSy,
                    minSy,
                    maxSy);
        }
    }

    private boolean isAborted(@Nullable BooleanSupplier cancelled) {
        return closed || publisher.isStorageWriteHalted() || (cancelled != null && cancelled.getAsBoolean());
    }

    private static boolean shouldStopAfterYield(
            @Nullable BooleanSupplier shouldYield,
            @Nullable Predicate<BooleanSupplier> pauseWhileYielding,
            @Nullable BooleanSupplier cancelled) {
        return shouldYield != null && shouldYield.getAsBoolean()
                && (pauseWhileYielding == null || !pauseWhileYielding.test(cancelled));
    }

    private boolean shouldSkipColdColumn(
            ServerLevel level,
            String dimKey,
            net.minecraft.world.level.border.WorldBorder worldBorder,
            ChunkPos pos) {
        if (!worldBorder.isWithinBounds(pos)) return true;
        if (MctgNeoServer.isChunkLoaded(level.dimension(), pos.toLong())) {
            publisher.markDirty(level, pos.x, pos.z);
            return true;
        }
        return publisher.pipeline().hasLiveColumnActivity(dimKey, pos.x, pos.z);
    }

    private boolean runBiomesNoiseSurface(
            ServerLevel level,
            SurfaceGenCtx ctx,
            String dimKey,
            ProtoChunk proto,
            StaticCache2D<GenerationChunkHolder> singleCache,
            Map<Long, ChunkAccess> gridChunks,
            @Nullable ChunkStep carversStep,
            boolean biomesOnly) {
        OffscreenWorldGenRegion surfaceRegion = new OffscreenWorldGenRegion(
                level, singleCache, ctx.surfaceStep(), proto, gridChunks,
                ctx.biomeRegistry(), 0, ctx.seed(), ctx.difficultySnap());
        StructureManager noStructMgr = new StructureManager(surfaceRegion, ctx.noStructures(), null);
        ChunkPos pos = proto.getPos();
        if (biomesOnly) {
            try {
                runBiomesAndNoiseOnCurrentThread(ctx.generator(), ctx.randomState(), noStructMgr, proto);
                return true;
            } catch (Throwable t) {
                warnFeatureFailure("BIOMES", dimKey, pos.x, pos.z, t);
                return false;
            }
        }
        boolean hasNoiseTerrain = false;
        try {
            runBiomesAndNoiseOnCurrentThread(ctx.generator(), ctx.randomState(), noStructMgr, proto);
            hasNoiseTerrain = true;
            if (!biomesSafeFallbackTripped.get()) {
                ctx.generator().buildSurface(surfaceRegion, noStructMgr, ctx.randomState(), proto);
                proto.setPersistedStatus(ChunkStatus.SURFACE);
            }
        } catch (Throwable t) {
            if (!tripBiomesSafeFallbackIfHazard("SURFACE", dimKey, pos.x, pos.z, t)) {
                warnFeatureFailure("SURFACE", dimKey, pos.x, pos.z, t);
            }
            return carversStep == null && hasNoiseTerrain;
        }
        if (carversStep != null && !biomesSafeFallbackTripped.get()) {
            // Per-chunk isolated CARVERS (degrades cleanly to SURFACE on any exotic carver error).
            try {
                OffscreenWorldGenRegion carverRegion = new OffscreenWorldGenRegion(
                        level, singleCache, carversStep, proto, gridChunks,
                        ctx.biomeRegistry(), 0, ctx.seed(), ctx.difficultySnap());
                StructureManager carverStructMgr = new StructureManager(carverRegion, ctx.noStructures(), null);
                ctx.generator().applyCarvers(
                        carverRegion,
                        ctx.seed(),
                        ctx.randomState(),
                        carverRegion.getBiomeManager(),
                        carverStructMgr,
                        proto,
                        GenerationStep.Carving.AIR);
                proto.setPersistedStatus(ChunkStatus.CARVERS);
            } catch (Throwable t) {
                if (!tripBiomesSafeFallbackIfHazard("CARVERS", dimKey, pos.x, pos.z, t)) {
                    warnFeatureFailure("CARVERS", dimKey, pos.x, pos.z, t);
                }
            }
        }
        return true;
    }

    private boolean runBiomesAndNoiseStage(
            ServerLevel level,
            SurfaceGenCtx ctx,
            String dimKey,
            ProtoChunk proto,
            StaticCache2D<GenerationChunkHolder> singleCache,
            Map<Long, ChunkAccess> gridChunks) {
        OffscreenWorldGenRegion noiseRegion = new OffscreenWorldGenRegion(
                level, singleCache, ctx.surfaceStep(), proto, gridChunks,
                ctx.biomeRegistry(), 0, ctx.seed(), ctx.difficultySnap());
        StructureManager noStructMgr = new StructureManager(noiseRegion, ctx.noStructures(), null);
        ChunkPos pos = proto.getPos();
        try {
            runBiomesAndNoiseOnCurrentThread(ctx.generator(), ctx.randomState(), noStructMgr, proto);
            return true;
        } catch (Throwable t) {
            if (!tripBiomesSafeFallbackIfHazard("NOISE", dimKey, pos.x, pos.z, t)) {
                warnFeatureFailure("NOISE", dimKey, pos.x, pos.z, t);
            }
            return false;
        }
    }

    private boolean runSurfaceAndCarversStage(
            ServerLevel level,
            SurfaceGenCtx ctx,
            String dimKey,
            ProtoChunk proto,
            StaticCache2D<GenerationChunkHolder> singleCache,
            Map<Long, ChunkAccess> gridChunks,
            @Nullable ChunkStep carversStep) {
        if (biomesSafeFallbackTripped.get()) {
            return true;
        }
        OffscreenWorldGenRegion surfaceRegion = new OffscreenWorldGenRegion(
                level, singleCache, ctx.surfaceStep(), proto, gridChunks,
                ctx.biomeRegistry(), 0, ctx.seed(), ctx.difficultySnap());
        StructureManager noStructMgr = new StructureManager(surfaceRegion, ctx.noStructures(), null);
        ChunkPos pos = proto.getPos();
        try {
            ctx.generator().buildSurface(surfaceRegion, noStructMgr, ctx.randomState(), proto);
            proto.setPersistedStatus(ChunkStatus.SURFACE);
        } catch (Throwable t) {
            if (!tripBiomesSafeFallbackIfHazard("SURFACE", dimKey, pos.x, pos.z, t)) {
                warnFeatureFailure("SURFACE", dimKey, pos.x, pos.z, t);
            }
            return carversStep == null;
        }
        if (carversStep != null && !biomesSafeFallbackTripped.get()) {
            // Per-chunk isolated CARVERS (degrades cleanly to SURFACE on any exotic carver error).
            try {
                OffscreenWorldGenRegion carverRegion = new OffscreenWorldGenRegion(
                        level, singleCache, carversStep, proto, gridChunks,
                        ctx.biomeRegistry(), 0, ctx.seed(), ctx.difficultySnap());
                StructureManager carverStructMgr = new StructureManager(carverRegion, ctx.noStructures(), null);
                ctx.generator().applyCarvers(
                        carverRegion,
                        ctx.seed(),
                        ctx.randomState(),
                        carverRegion.getBiomeManager(),
                        carverStructMgr,
                        proto,
                        GenerationStep.Carving.AIR);
                proto.setPersistedStatus(ChunkStatus.CARVERS);
            } catch (Throwable t) {
                if (!tripBiomesSafeFallbackIfHazard("CARVERS", dimKey, pos.x, pos.z, t)) {
                    warnFeatureFailure("CARVERS", dimKey, pos.x, pos.z, t);
                }
            }
        }
        return true;
    }

    private static DifficultyInstance snapshotDifficulty(ServerLevel level) {
        try {
            return new DifficultyInstance(level.getDifficulty(), level.getDayTime(), 0L, level.getMoonBrightness());
        } catch (Throwable ignored) {
            return new DifficultyInstance(net.minecraft.world.Difficulty.NORMAL, 0L, 0L, 0.0f);
        }
    }

    private int generateSurfaceOrBiomesTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            long skipMask,
            Executor lodEncodeExecutor,
            BooleanSupplier shouldYield,
            Predicate<BooleanSupplier> pauseWhileYielding,
            BooleanSupplier cancelled,
            boolean biomesOnly) {
        SurfaceGenCtx ctx = SurfaceGenCtx.create(level);
        if (ctx == null) return 0;

        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        List<CompletableFuture<V22Codec.ColumnPayload>> encodeFutures = new ArrayList<>(64);

        outer:
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                if (isAborted(cancelled)) break outer;
                if (((skipMask >>> ((dz << 3) | dx)) & 1L) != 0L) continue;
                if (shouldStopAfterYield(shouldYield, pauseWhileYielding, cancelled)) break outer;

                int cx = minCx + dx;
                int cz = minCz + dz;
                ChunkPos pos = new ChunkPos(cx, cz);
                if (shouldSkipColdColumn(level, dimKey, ctx.worldBorder(), pos)) continue;

                ProtoChunk proto = new ProtoChunk(pos, UpgradeData.EMPTY, level, ctx.biomeRegistry(), null);
                Map<Long, ChunkAccess> singleMap = Map.of(pos.toLong(), proto);
                StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create(
                        cx, cz, 0, (x, z) -> new OffscreenChunkHolder(pos, proto));
                if (!runBiomesNoiseSurface(level, ctx, dimKey, proto, cache, singleMap, null, biomesOnly)) {
                    continue;
                }
                List<NeoForgeYBandPublisher.DetachedSection> detached = extractDetachedColumn(
                        proto, ctx.hasSky(), ctx.rawMinSy(), ctx.minSy(), ctx.maxSy(), xrayMask, ctx.biomeRegistry());
                if (detached == null) continue;
                // Discard proto immediately; pack ColumnPayload on lodEncodeExecutor and batch into .v22r Base.
                encodeFutures.add(submitBuildPayload(
                        level, lodEncodeExecutor, snap, dimKey, cx, cz,
                        ctx.minSy(), ctx.maxSy(), ctx.hasSky(), detached, cancelled));
            }
        }
        return commitTileBatchPayloads(level, snap, dimKey, tile, collectReadyPayloads(level, encodeFutures), cancelled);
    }

    private int generateFeaturesTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            long skipMask,
            Executor lodEncodeExecutor,
            BooleanSupplier shouldYield,
            Predicate<BooleanSupplier> pauseWhileYielding,
            BooleanSupplier cancelled) {
        SurfaceGenCtx ctx = SurfaceGenCtx.create(level);
        if (ctx == null) return 0;
        ChunkStep carversStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.CARVERS);
        ChunkStep featuresStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);

        int tileMinCx = tile.minChunkX();
        int tileMinCz = tile.minChunkZ();
        List<V22Codec.ColumnPayload> tilePayloads = new ArrayList<>(64);

        // Process the 8x8 tile in four 4x4 sub-batches (each with a 1-chunk halo => 6x6 transient ProtoChunks),
        // checking yield & cancellation cleanly between every sub-batch so native worldgen always preempts!
        outerFeatures:
        for (int subZ = 0; subZ < 8; subZ += SUB_BATCH_SIZE) {
            for (int subX = 0; subX < 8; subX += SUB_BATCH_SIZE) {
                if (isAborted(cancelled) || shouldStopAfterYield(shouldYield, pauseWhileYielding, cancelled)) {
                    break outerFeatures;
                }

                List<ChunkPos> neededInner = new ArrayList<>(SUB_BATCH_SIZE * SUB_BATCH_SIZE);
                for (int lz = 0; lz < SUB_BATCH_SIZE; lz++) {
                    for (int lx = 0; lx < SUB_BATCH_SIZE; lx++) {
                        int dx = subX + lx;
                        int dz = subZ + lz;
                        if (((skipMask >>> ((dz << 3) | dx)) & 1L) != 0L) continue;
                        ChunkPos pos = new ChunkPos(tileMinCx + dx, tileMinCz + dz);
                        if (!shouldSkipColdColumn(level, dimKey, ctx.worldBorder(), pos)) {
                            neededInner.add(pos);
                        }
                    }
                }
                if (neededInner.isEmpty()) continue;

                int innerMinX = tileMinCx + subX;
                int innerMinZ = tileMinCz + subZ;
                Map<Long, ChunkAccess> gridChunks = new HashMap<>(48);
                Map<Long, GenerationChunkHolder> gridHolders = new HashMap<>(48);
                List<ProtoChunk> gridList = new ArrayList<>(36);

                for (int cz = innerMinZ - 1; cz <= innerMinZ + SUB_BATCH_SIZE; cz++) {
                    for (int cx = innerMinX - 1; cx <= innerMinX + SUB_BATCH_SIZE; cx++) {
                        ChunkPos pos = new ChunkPos(cx, cz);
                        ProtoChunk proto = new ProtoChunk(pos, UpgradeData.EMPTY, level, ctx.biomeRegistry(), null);
                        long key = pos.toLong();
                        gridChunks.put(key, proto);
                        gridHolders.put(key, new OffscreenChunkHolder(pos, proto));
                        gridList.add(proto);
                    }
                }

                // Stage 1a: Populate BIOMES + NOISE across all 6x6 chunks first so cross-border Voronoi
                // biome lookups during SURFACE/CARVERS always observe populated neighbor biomes.
                boolean[] noiseReady = new boolean[gridList.size()];
                for (int i = 0; i < gridList.size(); i++) {
                    if (closed || (cancelled != null && cancelled.getAsBoolean())
                            || shouldStopAfterYield(shouldYield, pauseWhileYielding, cancelled)) {
                        break outerFeatures;
                    }
                    ProtoChunk proto = gridList.get(i);
                    ChunkPos pos = proto.getPos();
                    StaticCache2D<GenerationChunkHolder> singleCache = StaticCache2D.create(
                            pos.x, pos.z, 0, (x, z) -> gridHolders.get(ChunkPos.asLong(x, z)));
                    noiseReady[i] = runBiomesAndNoiseStage(level, ctx, dimKey, proto, singleCache, gridChunks);
                }

                // Stage 1b: SURFACE -> CARVERS -> Heightmaps now that all 6x6 neighbors have BIOMES + NOISE.
                for (int i = 0; i < gridList.size(); i++) {
                    if (!noiseReady[i]) continue;
                    if (closed || (cancelled != null && cancelled.getAsBoolean())
                            || shouldStopAfterYield(shouldYield, pauseWhileYielding, cancelled)) {
                        break outerFeatures;
                    }
                    ProtoChunk proto = gridList.get(i);
                    ChunkPos pos = proto.getPos();
                    StaticCache2D<GenerationChunkHolder> singleCache = StaticCache2D.create(
                            pos.x, pos.z, 0, (x, z) -> gridHolders.get(ChunkPos.asLong(x, z)));
                    if (!runSurfaceAndCarversStage(level, ctx, dimKey, proto, singleCache, gridChunks, carversStep)) {
                        continue;
                    }
                    Heightmap.primeHeightmaps(proto, FEATURE_HEIGHTMAPS);
                }

                // Stage 2: FEATURES (applyBiomeDecoration) for each needed inner 4x4 chunk with 1-chunk halo.
                // Run decoration for ALL inner chunks BEFORE extracting so cross-border tree leaves are captured!
                if (!biomesSafeFallbackTripped.get()) {
                    for (ChunkPos pos : neededInner) {
                        if (isAborted(cancelled) || biomesSafeFallbackTripped.get()) break;
                        if (shouldStopAfterYield(shouldYield, pauseWhileYielding, cancelled)) break outerFeatures;
                        ProtoChunk proto = (ProtoChunk) gridChunks.get(pos.toLong());
                        if (proto == null) continue;
                        try {
                            StaticCache2D<GenerationChunkHolder> haloCache = StaticCache2D.create(
                                    pos.x, pos.z, 1, (x, z) -> {
                                        GenerationChunkHolder h = gridHolders.get(ChunkPos.asLong(x, z));
                                        if (h != null) return h;
                                        ChunkPos p = new ChunkPos(x, z);
                                        return new OffscreenChunkHolder(p,
                                                new ProtoChunk(p, UpgradeData.EMPTY, level, ctx.biomeRegistry(), null));
                                    });
                            OffscreenWorldGenRegion featureRegion = new OffscreenWorldGenRegion(
                                    level, haloCache, featuresStep, proto, gridChunks,
                                    ctx.biomeRegistry(), 1, ctx.seed(), ctx.difficultySnap());
                            StructureManager featureStructMgr = new StructureManager(featureRegion, ctx.noStructures(), null);
                            ctx.generator().applyBiomeDecoration(featureRegion, proto, featureStructMgr);
                            proto.setPersistedStatus(ChunkStatus.FEATURES);
                        } catch (Throwable t) {
                            // Graceful degradation: keep already-computed SURFACE + CARVERS terrain!
                            if (!tripBiomesSafeFallbackIfHazard("FEATURES", dimKey, pos.x, pos.z, t)) {
                                warnFeatureFailure("FEATURES", dimKey, pos.x, pos.z, t);
                            }
                        }
                    }
                }

                // Stage 3: Extract inner 4x4 sections with fast synthetic skylight & pack payloads on lodEncodeExecutor.
                List<CompletableFuture<V22Codec.ColumnPayload>> batchFutures = new ArrayList<>(neededInner.size());
                for (ChunkPos pos : neededInner) {
                    if (isAborted(cancelled)) break;
                    ProtoChunk proto = (ProtoChunk) gridChunks.get(pos.toLong());
                    if (proto == null) continue;
                    List<NeoForgeYBandPublisher.DetachedSection> detached = extractDetachedColumn(
                            proto, ctx.hasSky(), ctx.rawMinSy(), ctx.minSy(), ctx.maxSy(), xrayMask, ctx.biomeRegistry());
                    if (detached == null) continue;
                    batchFutures.add(submitBuildPayload(
                            level, lodEncodeExecutor, snap, dimKey, pos.x, pos.z,
                            ctx.minSy(), ctx.maxSy(), ctx.hasSky(), detached, cancelled));
                }

                // Drop transient grid references before awaiting pack futures so GC can reclaim ProtoChunks immediately.
                gridList.clear();
                gridChunks.clear();
                gridHolders.clear();

                tilePayloads.addAll(collectReadyPayloads(level, batchFutures));
            }
        }
        return commitTileBatchPayloads(level, snap, dimKey, tile, tilePayloads, cancelled);
    }

    private int generateFullChunkTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            long skipMask,
            Executor lodEncodeExecutor,
            BooleanSupplier shouldYield,
            Predicate<BooleanSupplier> pauseWhileYielding,
            BooleanSupplier cancelled) {
        if (server == null || closed || snap == null) return 0;
        var worldBorder = level.getWorldBorder();
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        List<PendingFullChunk> submitted = new ArrayList<>(64);

        boolean aborted = false;
        try {
            outer:
            for (int dz = 0; dz < 8; dz++) {
                for (int dx = 0; dx < 8; dx++) {
                    if (closed || publisher.isStorageWriteHalted() || (cancelled != null && cancelled.getAsBoolean())) {
                        aborted = true;
                        break outer;
                    }
                    if (((skipMask >>> ((dz << 3) | dx)) & 1L) != 0L) {
                        continue;
                    }
                    if (shouldYield != null && shouldYield.getAsBoolean()) {
                        if (!pauseWhileYielding.test(cancelled)) {
                            aborted = true;
                            break outer;
                        }
                    }
                    int cx = minCx + dx;
                    int cz = minCz + dz;
                    ChunkPos pos = new ChunkPos(cx, cz);
                    if (!worldBorder.isWithinBounds(pos)) {
                        continue;
                    }

                    // Bounded global concurrency for FULL_CHUNK tickets.
                    while (!fullChunkPermits.tryAcquire(50L, TimeUnit.MILLISECONDS)) {
                        if (closed || (cancelled != null && cancelled.getAsBoolean())) {
                            aborted = true;
                            break outer;
                        }
                        if (shouldYield != null && shouldYield.getAsBoolean()) {
                            if (!pauseWhileYielding.test(cancelled)) {
                                aborted = true;
                                break outer;
                            }
                        }
                    }
                    if (closed || (cancelled != null && cancelled.getAsBoolean())) {
                        fullChunkPermits.release();
                        aborted = true;
                        break outer;
                    }

                    DimChunkKey key = new DimChunkKey(level.dimension(), pos.toLong());
                    PendingFullChunk pending = new PendingFullChunk(key, level, pos);
                    submitted.add(pending);
                    retainLodFullChunkTicket(key.dimension(), key.chunkLong());

                    server.execute(() -> {
                        if (closed || pending.done.isDone()) {
                            releaseTicketRefOnce(pending);
                            releasePermitOnce(pending);
                            pending.done.complete(null);
                            return;
                        }
                        synchronized (fullChunkLock) {
                            if (activeFullChunks.containsKey(key)) {
                                // Already tracked by another worker: piggyback on existing completion.
                                PendingFullChunk existing = activeFullChunks.get(key);
                                releaseTicketRefOnce(pending);
                                releasePermitOnce(pending);
                                existing.done.whenComplete((raw, err) -> pending.done.complete(raw));
                                return;
                            }
                            Runnable cancelledDeferred = deferredTicketReleases.remove(key);
                            if (cancelledDeferred != null) {
                                // Deferred release held 1 ref for the existing live ticket; release its ref now that
                                // `pending` takes ownership (keeps net refcount == 1).
                                releaseLodFullChunkTicket(key.dimension(), key.chunkLong());
                            } else {
                                level.getChunkSource().addRegionTicket(MCTG_LOD_GEN_TICKET, pos, 0, pos);
                            }
                            activeFullChunks.put(key, pending);
                        }
                    });
                }
            }

            if (aborted) {
                return cancelAllAndZero(submitted);
            }

            // Await submitted FULL_CHUNK completions and pack into a single 8x8 tile Base batch
            // (eliminates 64-256x .v22c Delta write amplification & V22BaseCompactor churn!).
            List<CompletableFuture<V22Codec.ColumnPayload>> encodeFutures = new ArrayList<>(submitted.size());
            for (PendingFullChunk pending : submitted) {
                while (!pending.done.isDone()) {
                    if (closed || (cancelled != null && cancelled.getAsBoolean())) {
                        cancelFullChunkPending(pending);
                        break;
                    }
                    try {
                        pending.done.get(100L, TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.TimeoutException ignored) {
                    }
                }
                NeoForgeYBandPublisher.RawColumnCapture raw = pending.done.getNow(null);
                if (raw == null) continue;
                encodeFutures.add(CompletableFuture.supplyAsync(() -> {
                    if (isAborted(cancelled) || snap.catalogEpoch() != store.currentEpoch()) {
                        return null;
                    }
                    List<NeoForgeYBandPublisher.DetachedSection> detached =
                            NeoForgeYBandPublisher.expandRawSectionsOffThread(raw, xrayMask);
                    return NeoForgeYBandPublisher.buildColumnPayload(
                            raw.cx(), raw.cz(), raw.minSy(), raw.maxSy(), raw.hasSky(), detached);
                }, lodEncodeExecutor));
            }
            List<V22Codec.ColumnPayload> batchPayloads = new ArrayList<>(encodeFutures.size());
            for (CompletableFuture<V22Codec.ColumnPayload> fut : encodeFutures) {
                try {
                    V22Codec.ColumnPayload payload = fut.join();
                    if (payload != null && !publisher.pipeline().hasLiveColumnActivity(
                            dimKey, payload.chunkX(), payload.chunkZ())) {
                        batchPayloads.add(payload);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (batchPayloads.isEmpty() || isAborted(cancelled) || snap.catalogEpoch() != store.currentEpoch()) {
                return 0;
            }
            int rx16 = CdnUrlSchema.chunkToBaseCoord(tile.minChunkX());
            int rz16 = CdnUrlSchema.chunkToBaseCoord(tile.minChunkZ());
            return publisher.commitColdBaseBatch(snap.catalogEpoch(), dimKey, rx16, rz16, batchPayloads)
                    ? batchPayloads.size()
                    : 0;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return cancelAllAndZero(submitted);
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] FULL_CHUNK generation error for tile " + tile + ": " + t.getMessage());
            return cancelAllAndZero(submitted);
        }
    }

    private int cancelAllAndZero(List<PendingFullChunk> submitted) {
        for (PendingFullChunk p : submitted) {
            cancelFullChunkPending(p);
        }
        return 0;
    }

    /** Main-thread tick hook polling completed {@code FULL_CHUNK} tickets and draining deferred releases. */
    public void onServerTick(MinecraftServer srv) {
        synchronized (fullChunkLock) {
            if (!deferredTicketReleases.isEmpty()) {
                int drained = 0;
                Iterator<Map.Entry<DimChunkKey, Runnable>> it = deferredTicketReleases.entrySet().iterator();
                while (it.hasNext() && drained < MAX_DEFERRED_RELEASES_PER_TICK) {
                    Map.Entry<DimChunkKey, Runnable> entry = it.next();
                    it.remove();
                    try {
                        entry.getValue().run();
                    } catch (Throwable ignored) {
                    }
                    releaseLodFullChunkTicket(entry.getKey().dimension(), entry.getKey().chunkLong());
                    drained++;
                }
            }
            if (activeFullChunks.isEmpty()) {
                return;
            }
            MctgServerConfig mctgCfg = MctgNeoServer.config();
            boolean copycatsEnabled = mctgCfg == null || mctgCfg.enableCreateCopycatProjection;
            Iterator<Map.Entry<DimChunkKey, PendingFullChunk>> it = activeFullChunks.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<DimChunkKey, PendingFullChunk> entry = it.next();
                PendingFullChunk pending = entry.getValue();
                pending.ticksWaiting++;

                LevelChunk loaded = pending.level.getChunkSource().getChunkNow(pending.pos.x, pending.pos.z);
                if (loaded != null || pending.ticksWaiting > FULL_CHUNK_TIMEOUT_TICKS || pending.done.isDone()) {
                    NeoForgeYBandPublisher.RawColumnCapture raw = null;
                    if (loaded != null) {
                        try {
                            raw = NeoForgeYBandPublisher.captureRawColumnSnapshot(
                                    pending.level, loaded, copycatsEnabled);
                        } catch (Throwable t) {
                            LSSLogger.warn("[vss-mctg] Failed capturing FULL_CHUNK snapshot at ("
                                    + pending.pos.x + "," + pending.pos.z + "): " + t.getMessage());
                        }
                    }
                    it.remove();
                    deferTicketReleaseLocked(pending);
                    releasePermitOnce(pending);
                    pending.done.complete(raw);
                }
            }
        }
    }

    private void cancelFullChunkPending(PendingFullChunk pending) {
        if (pending.done.complete(null)) {
            if (server != null && server.isRunning()) {
                server.execute(() -> {
                    synchronized (fullChunkLock) {
                        if (activeFullChunks.remove(pending.key, pending)) {
                            deferTicketReleaseLocked(pending);
                        } else {
                            releaseTicketRefOnce(pending);
                        }
                    }
                    releasePermitOnce(pending);
                });
            } else {
                releaseTicketRefOnce(pending);
                releasePermitOnce(pending);
            }
        }
    }

    private void deferTicketReleaseLocked(PendingFullChunk pending) {
        ServerLevel lvl = pending.level;
        ChunkPos pos = pending.pos;
        Runnable prev = deferredTicketReleases.put(pending.key,
                () -> lvl.getChunkSource().removeRegionTicket(MCTG_LOD_GEN_TICKET, pos, 0, pos));
        if (prev == null) {
            // Transfer ticket refcount ownership from pending to deferredTicketReleases slot.
            retainLodFullChunkTicket(pending.key.dimension(), pending.key.chunkLong());
        }
        releaseTicketRefOnce(pending);
    }

    private void releasePermitOnce(PendingFullChunk pending) {
        if (pending.permitReleased.compareAndSet(false, true)) {
            fullChunkPermits.release();
        }
    }

    private static void releaseTicketRefOnce(PendingFullChunk pending) {
        if (pending.ticketRefReleased.compareAndSet(false, true)) {
            releaseLodFullChunkTicket(pending.key.dimension(), pending.key.chunkLong());
        }
    }

    @Override
    public void close() {
        closed = true;
        List<Runnable> mainThreadTicketRemovals = new ArrayList<>();
        synchronized (fullChunkLock) {
            for (PendingFullChunk p : activeFullChunks.values()) {
                ServerLevel lvl = p.level;
                ChunkPos pos = p.pos;
                if (lvl != null && pos != null) {
                    mainThreadTicketRemovals.add(
                            () -> lvl.getChunkSource().removeRegionTicket(MCTG_LOD_GEN_TICKET, pos, 0, pos));
                }
                releaseTicketRefOnce(p);
                releasePermitOnce(p);
                p.done.complete(null);
            }
            activeFullChunks.clear();
            for (Map.Entry<DimChunkKey, Runnable> e : deferredTicketReleases.entrySet()) {
                if (e.getValue() != null) {
                    mainThreadTicketRemovals.add(e.getValue());
                }
                releaseLodFullChunkTicket(e.getKey().dimension(), e.getKey().chunkLong());
            }
            deferredTicketReleases.clear();
        }
        if (mainThreadTicketRemovals.isEmpty() || server == null) {
            return;
        }
        Runnable runRemovals = () -> {
            for (Runnable r : mainThreadTicketRemovals) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            }
        };
        if (server.isSameThread()) {
            runRemovals.run();
        } else if (server.isRunning()) {
            try {
                server.execute(runRemovals);
            } catch (Throwable ignored) {
            }
        }
    }

    // ---- Pinned-thread NoiseBasedChunkGenerator direct execution (with safe public fallback) ----

    private static final class DirectNoiseHandles {
        static final MethodHandle DO_CREATE_BIOMES;
        static final MethodHandle DO_FILL;

        static {
            MethodHandle biomesMh = null;
            MethodHandle fillMh = null;
            try {
                MethodHandles.Lookup lk = MethodHandles.lookup();
                Method mBiomes = NoiseBasedChunkGenerator.class.getDeclaredMethod(
                        "doCreateBiomes", Blender.class, RandomState.class, StructureManager.class, ChunkAccess.class);
                mBiomes.setAccessible(true);
                biomesMh = lk.unreflect(mBiomes);

                Method mFill = NoiseBasedChunkGenerator.class.getDeclaredMethod(
                        "doFill", Blender.class, StructureManager.class, RandomState.class,
                        ChunkAccess.class, int.class, int.class);
                mFill.setAccessible(true);
                fillMh = lk.unreflect(mFill);
            } catch (Throwable ignored) {
                biomesMh = null;
                fillMh = null;
            }
            DO_CREATE_BIOMES = biomesMh;
            DO_FILL = fillMh;
        }
    }

    private static void runBiomesAndNoiseOnCurrentThread(
            ChunkGenerator generator,
            RandomState randomState,
            StructureManager structureManager,
            ProtoChunk proto) {
        if (generator.getClass() == NoiseBasedChunkGenerator.class
                && DirectNoiseHandles.DO_CREATE_BIOMES != null
                && DirectNoiseHandles.DO_FILL != null) {
            NoiseBasedChunkGenerator nbcg = (NoiseBasedChunkGenerator) generator;
            try {
                DirectNoiseHandles.DO_CREATE_BIOMES.invoke(nbcg, Blender.empty(), randomState, structureManager, proto);
                proto.setPersistedStatus(ChunkStatus.BIOMES);

                NoiseSettings ns = nbcg.generatorSettings().value().noiseSettings()
                        .clampToHeightAccessor(proto.getHeightAccessorForGeneration());
                int minY = ns.minY();
                int cellMinY = Mth.floorDiv(minY, ns.getCellHeight());
                int cellCountY = Mth.floorDiv(ns.height(), ns.getCellHeight());
                if (cellCountY > 0) {
                    int topIdx = proto.getSectionIndex(cellCountY * ns.getCellHeight() - 1 + minY);
                    int botIdx = proto.getSectionIndex(minY);
                    Set<LevelChunkSection> acquired = new HashSet<>(Math.max(4, topIdx - botIdx + 1));
                    for (int idx = topIdx; idx >= botIdx; idx--) {
                        LevelChunkSection sec = proto.getSection(idx);
                        sec.acquire();
                        acquired.add(sec);
                    }
                    try {
                        DirectNoiseHandles.DO_FILL.invoke(
                                nbcg, Blender.empty(), structureManager, randomState, proto, cellMinY, cellCountY);
                    } finally {
                        for (LevelChunkSection sec : acquired) {
                            sec.release();
                        }
                    }
                }
                proto.setPersistedStatus(ChunkStatus.NOISE);
                return;
            } catch (Throwable fallback) {
                // Fall through cleanly to public ChunkGenerator methods if a mod/fork altered internals.
            }
        }
        generator.createBiomes(randomState, Blender.empty(), structureManager, proto).join();
        proto.setPersistedStatus(ChunkStatus.BIOMES);
        generator.fillFromNoise(Blender.empty(), randomState, structureManager, proto).join();
        proto.setPersistedStatus(ChunkStatus.NOISE);
    }

    // ---- Fast Synthetic Skylight + DetachedSection extraction ----

    private static @Nullable List<NeoForgeYBandPublisher.DetachedSection> extractDetachedColumn(
            ProtoChunk proto,
            boolean hasSky,
            int rawMinSy,
            int clampedMinSy,
            int clampedMaxSy,
            @Nullable XrayMaskManager.MaskEntry xrayMask,
            Registry<Biome> biomeRegistry) {
        LevelChunkSection[] sections = proto.getSections();
        int count = sections.length;

        // First find highest non-air section so we only emit skylight up to topNonAir + 1 (vanilla parity).
        int topNonAirIdx = -1;
        for (int i = count - 1; i >= 0; i--) {
            LevelChunkSection sec = sections[i];
            if (sec != null && !sec.hasOnlyAir()) {
                topNonAirIdx = i;
                break;
            }
        }

        // Fast top-down sky-occlusion lighting pass (O(1) per block, zero LightEngine locking).
        byte[][] skyLightByIdx = hasSky && topNonAirIdx >= 0
                ? computeSyntheticSkyLight(proto, sections, topNonAirIdx)
                : null;

        List<NeoForgeYBandPublisher.DetachedSection> detached = new ArrayList<>(Math.max(4, topNonAirIdx + 2));
        NeoForgeYBandPublisher.BiomeIdentityCursor biomeCursor = new NeoForgeYBandPublisher.BiomeIdentityCursor();
        int limitIdx = topNonAirIdx >= 0 ? Math.min(count - 1, topNonAirIdx + 1) : -1;

        for (int i = 0; i <= limitIdx; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null) continue;
            int sy = rawMinSy + i;
            if (sy < clampedMinSy || sy > clampedMaxSy) continue;
            boolean nonAir = !sec.hasOnlyAir();
            byte[] skyBytes = skyLightByIdx != null ? skyLightByIdx[i] : null;
            byte[] blockLightBytes = null;

            BlockState[] states = null;
            if (nonAir) {
                LevelChunkSection workingSec = xrayMask != null
                        ? AntiXrayCompat.callSerializing(() ->
                                XrayMaskFilter.mask(sec, sy, xrayMask.mask(), xrayMask.kind(), biomeRegistry))
                        : sec;
                if (workingSec == null) {
                    return null; // Fail closed: never publish unmasked blocks when Anti-Xray is active.
                }
                states = new BlockState[4096];
                DataLayer emissiveLayer = null;
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState st = workingSec.getBlockState(x, y, z);
                            int emit = st.getLightEmission();
                            if (emit > 0) {
                                if (emissiveLayer == null) emissiveLayer = new DataLayer();
                                emissiveLayer.set(x, y, z, Math.min(15, emit));
                            }
                            states[(y << 8) | (z << 4) | x] = st;
                        }
                    }
                }
                if (emissiveLayer != null && !emissiveLayer.isEmpty()) {
                    blockLightBytes = emissiveLayer.getData();
                }
            }
            if (!nonAir && blockLightBytes == null && skyBytes == null) {
                continue;
            }

            String[] biomes = biomeCursor.extractSectionBiomes(sec.getBiomes());
            detached.add(new NeoForgeYBandPublisher.DetachedSection(sy, states, biomes, blockLightBytes, skyBytes));
        }

        return detached;
    }

    private static byte[][] computeSyntheticSkyLight(ProtoChunk proto, LevelChunkSection[] sections, int topNonAirIdx) {
        int count = sections.length;
        byte[][] out = new byte[count][];
        // Boundary air section immediately above terrain gets full skylight (0xFF) so surface faces render lit.
        if (topNonAirIdx + 1 < count) {
            out[topNonAirIdx + 1] = FULL_SKY_SECTION_BYTES.clone();
        }
        int[] colSky = new int[256];
        Arrays.fill(colSky, 15);
        int litCols = 256;
        int minSy = proto.getMinSection();
        int baseX = proto.getPos().getMinBlockX();
        int baseZ = proto.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        for (int i = topNonAirIdx; i >= 0 && litCols > 0; i--) {
            LevelChunkSection sec = sections[i];
            if (sec == null || sec.hasOnlyAir()) {
                if (litCols == 256 && isUniform(colSky, 15)) {
                    out[i] = FULL_SKY_SECTION_BYTES.clone();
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
                    out[i] = layer.getData();
                }
                continue;
            }
            DataLayer layer = new DataLayer();
            boolean anyLit = false;
            int secBaseY = (minSy + i) << 4;
            for (int y = 15; y >= 0; y--) {
                int wy = secBaseY + y;
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    int wz = baseZ + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = row | x;
                        int cur = colSky[idx];
                        if (cur <= 0) continue;
                        BlockState st = sec.getBlockState(x, y, z);
                        int next;
                        if (st.isAir()) {
                            next = cur;
                        } else if (st.canOcclude()) {
                            next = 0;
                        } else {
                            mpos.set(baseX + x, wy, wz);
                            next = nextSkyLightAfterBlock(cur, false, false,
                                    st.getLightBlock(proto, mpos), st.useShapeForLightOcclusion());
                        }
                        colSky[idx] = next;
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
                out[i] = layer.getData();
            }
        }
        return out;
    }

    /**
     * Propagates downward skylight through a single block:
     * fully light-transparent non-air blocks ({@code lightBlock == 0 && !useShapeForLightOcclusion},
     * e.g. glass, grass, flowers) preserve {@code curSky} unattenuated, matching vanilla/Paper light rules.
     */
    static int nextSkyLightAfterBlock(
            int curSky,
            boolean isAir,
            boolean canOcclude,
            int lightBlock,
            boolean useShapeForLightOcclusion) {
        if (curSky <= 0) {
            return 0;
        }
        if (isAir) {
            return curSky;
        }
        if (canOcclude) {
            return 0;
        }
        if (lightBlock <= 0 && !useShapeForLightOcclusion) {
            return curSky;
        }
        return Math.max(0, curSky - Math.max(1, lightBlock));
    }

    private static boolean isUniform(int[] arr, int expected) {
        for (int v : arr) {
            if (v != expected) return false;
        }
        return true;
    }

    private static byte[] filledArray(int len, byte value) {
        byte[] b = new byte[len];
        Arrays.fill(b, value);
        return b;
    }

    private CompletableFuture<V22Codec.ColumnPayload> submitBuildPayload(
            ServerLevel level,
            Executor lodEncodeExecutor,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<NeoForgeYBandPublisher.DetachedSection> detached,
            BooleanSupplier cancelled) {
        return CompletableFuture.supplyAsync(() -> {
            if (isAborted(cancelled) || snap.catalogEpoch() != store.currentEpoch()) {
                return null;
            }
            // Re-check before packing: if chunk loaded live in the meantime, delegate to live publisher!
            if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(cx, cz))) {
                publisher.markDirty(level, cx, cz);
                return null;
            }
            if (publisher.pipeline().hasLiveColumnActivity(dimKey, cx, cz)) {
                return null;
            }
            return NeoForgeYBandPublisher.buildColumnPayload(
                    cx, cz, minSy, maxSy, hasSky, detached);
        }, lodEncodeExecutor);
    }

    private List<V22Codec.ColumnPayload> collectReadyPayloads(
            ServerLevel level,
            List<CompletableFuture<V22Codec.ColumnPayload>> futures) {
        List<V22Codec.ColumnPayload> ready = new ArrayList<>(futures.size());
        for (CompletableFuture<V22Codec.ColumnPayload> f : futures) {
            try {
                V22Codec.ColumnPayload col = f.join();
                if (col == null) continue;
                if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(col.chunkX(), col.chunkZ()))) {
                    publisher.markDirty(level, col.chunkX(), col.chunkZ());
                    continue;
                }
                ready.add(col);
            } catch (Throwable ignored) {
            }
        }
        return ready;
    }

    private int commitTileBatchPayloads(
            ServerLevel level,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            List<V22Codec.ColumnPayload> payloads,
            BooleanSupplier cancelled) {
        if (payloads == null || payloads.isEmpty()) {
            return 0;
        }
        if (closed || publisher.isStorageWriteHalted()
                || (cancelled != null && cancelled.getAsBoolean())
                || snap.catalogEpoch() != store.currentEpoch()) {
            return 0;
        }
        List<V22Codec.ColumnPayload> filtered = new ArrayList<>(payloads.size());
        int delegated = 0;
        for (V22Codec.ColumnPayload col : payloads) {
            if (MctgNeoServer.isChunkLoaded(level.dimension(), ChunkPos.asLong(col.chunkX(), col.chunkZ()))) {
                publisher.markDirty(level, col.chunkX(), col.chunkZ());
                delegated++;
                continue;
            }
            if (publisher.pipeline().hasLiveColumnActivity(dimKey, col.chunkX(), col.chunkZ())) {
                continue;
            }
            filtered.add(col);
        }
        if (filtered.isEmpty()) {
            return delegated;
        }
        int rx16 = CdnUrlSchema.chunkToBaseCoord(tile.minChunkX());
        int rz16 = CdnUrlSchema.chunkToBaseCoord(tile.minChunkZ());
        if (publisher.commitColdBaseBatch(snap.catalogEpoch(), dimKey, rx16, rz16, filtered)) {
            return delegated + filtered.size();
        }
        return delegated;
    }

    private static void warnFeatureFailure(String stage, String dimKey, int cx, int cz, Throwable t) {
        long n = FEATURE_WARN_THROTTLE.recordAndTryAcquire(System.nanoTime() / 1_000_000L);
        if (n > 0) {
            LSSLogger.warn("[vss-mctg] Offscreen " + stage + " degraded cleanly at " + dimKey
                    + " (" + cx + "," + cz + "): " + t.getClass().getSimpleName() + ": " + t.getMessage()
                    + (n > 1 ? " (+" + (n - 1) + " more)" : ""));
        }
    }

    static boolean isOffscreenChunkReadableForStatus(
            boolean chunkPresent, boolean chunkAtOrAfterBiomes, boolean requiresBiomes) {
        // Never hand an EMPTY ProtoChunk to BIOMES queries (e.g. Voronoi biome jitter crossing
        // a chunk edge), otherwise ProtoChunk.getNoiseBiome throws "Asking for biomes before we have biomes".
        return chunkPresent && (!requiresBiomes || chunkAtOrAfterBiomes);
    }

    // ---- Isolated transient GenerationChunkHolder & WorldGenRegion ----

    private static final class OffscreenChunkHolder extends GenerationChunkHolder {
        private final ChunkAccess chunk;

        OffscreenChunkHolder(ChunkPos pos, ChunkAccess chunk) {
            super(pos);
            this.chunk = chunk;
        }

        @Override
        public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
            return chunk;
        }

        @Override
        public ChunkAccess getChunkIfPresent(ChunkStatus status) {
            return chunk;
        }

        @Override
        public ChunkAccess getLatestChunk() {
            return chunk;
        }

        @Override
        public ChunkStatus getPersistedStatus() {
            return chunk.getPersistedStatus();
        }

        @Override
        public int getTicketLevel() {
            return 0;
        }

        @Override
        public int getQueueLevel() {
            return 0;
        }
    }

    /**
     * Strictly isolated offscreen {@link WorldGenRegion} backed ONLY by transient {@link ProtoChunk}s:
     * never touches live {@code ChunkMap}, never invokes {@code ServerLevel.onBlockStateChange} (zero
     * POI pollution), never spawns entities, and handles out-of-bounds carver/modded queries safely.
     */
    private static final class OffscreenWorldGenRegion extends WorldGenRegion {
        private final ServerLevel backingLevel;
        private final Map<Long, ChunkAccess> gridChunks;
        private final Map<Long, ChunkAccess> fallbackChunks = new HashMap<>(16);
        private final Registry<Biome> biomeRegistry;
        private final int writeRadius;
        private final long cachedSeed;
        private final DifficultyInstance cachedDifficulty;

        OffscreenWorldGenRegion(
                ServerLevel level,
                StaticCache2D<GenerationChunkHolder> cache,
                ChunkStep step,
                ChunkAccess center,
                Map<Long, ChunkAccess> gridChunks,
                Registry<Biome> biomeRegistry,
                int writeRadius,
                long cachedSeed,
                DifficultyInstance cachedDifficulty) {
            super(level, cache, step, center);
            this.backingLevel = level;
            this.gridChunks = gridChunks;
            this.biomeRegistry = biomeRegistry;
            this.writeRadius = writeRadius;
            this.cachedSeed = cachedSeed;
            this.cachedDifficulty = cachedDifficulty;
        }

        @Override
        public long getSeed() {
            return cachedSeed;
        }

        @Override
        public boolean isOldChunkAround(ChunkPos pos, int radius) {
            return false;
        }

        @Override
        public boolean hasChunk(int chunkX, int chunkZ) {
            return gridChunks.containsKey(ChunkPos.asLong(chunkX, chunkZ));
        }

        static boolean isChunkReadableForStatus(@Nullable ChunkAccess chunk, @Nullable ChunkStatus requiredStatus) {
            return chunk != null && isOffscreenChunkReadableForStatus(
                    true,
                    chunk.getPersistedStatus().isOrAfter(ChunkStatus.BIOMES),
                    requiredStatus == ChunkStatus.BIOMES);
        }

        @Override
        public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
            ChunkAccess chunk = gridChunks.get(ChunkPos.asLong(QuartPos.toSection(qx), QuartPos.toSection(qz)));
            if (isChunkReadableForStatus(chunk, ChunkStatus.BIOMES)) {
                return chunk.getNoiseBiome(qx, qy, qz);
            }
            return getUncachedNoiseBiome(qx, qy, qz);
        }

        @Nullable
        @Override
        public ChunkAccess getChunk(int chunkX, int chunkZ, ChunkStatus requiredStatus, boolean nonnull) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            ChunkAccess found = gridChunks.get(key);
            if (found != null) {
                if (!nonnull && !isChunkReadableForStatus(found, requiredStatus)) {
                    return null;
                }
                return found;
            }
            if (!nonnull) {
                return null;
            }
            return fallbackChunks.computeIfAbsent(key, ignored -> new ProtoChunk(
                    new ChunkPos(chunkX, chunkZ), UpgradeData.EMPTY, backingLevel, biomeRegistry, null));
        }

        @Override
        public boolean ensureCanWrite(BlockPos pos) {
            int cx = SectionPos.blockToSectionCoord(pos.getX());
            int cz = SectionPos.blockToSectionCoord(pos.getZ());
            ChunkPos center = getCenter();
            int y = pos.getY();
            return Math.abs(center.x - cx) <= writeRadius
                    && Math.abs(center.z - cz) <= writeRadius
                    && y >= getMinBuildHeight()
                    && y < getMaxBuildHeight()
                    && gridChunks.containsKey(ChunkPos.asLong(cx, cz));
        }

        @Override
        public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
            if (!ensureCanWrite(pos)) {
                return false;
            }
            ChunkAccess chunk = gridChunks.get(ChunkPos.asLong(
                    SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ())));
            if (chunk == null) {
                return false;
            }
            chunk.setBlockState(pos, state, false);
            return true;
        }

        @Override
        public boolean addFreshEntity(Entity entity) {
            return false;
        }

        @Override
        public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
            return cachedDifficulty;
        }
    }
}
