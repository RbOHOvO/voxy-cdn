package dev.vox.lss.paper.mctg;

import com.google.common.collect.ImmutableList;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.LogThrottle;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.paper.FoliaSupport;
import dev.vox.lss.paper.PaperXrayMaskManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftChunk;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Paper / Folia 1.21.1 DH-style offscreen terrain generator for on-demand {@code 8×8}-chunk v22 LOD tiles.
 *
 * <p>Supports all 3 generation modes safely across custom-height datapacks (e.g. Tectonic) and commits
 * generated cold columns directly as 16×16 {@code .v22r} Base batches via
 * {@link PaperYBandPublisher#encodeAndCommitColdBaseBatch}:
 * <ul>
 *   <li>{@link OnDemandLodScheduler.TerrainGenMode#SURFACE}: transient in-memory {@link ProtoChunk}s running
 *       {@code BIOMES -> NOISE -> SURFACE} directly on {@code terrainGenExecutor} (zero {@code .mca} writes);</li>
 *   <li>{@link OnDemandLodScheduler.TerrainGenMode#FEATURES}: {@code 4×4} sub-batches with 1-chunk halo
 *       ({@code 6×6} transient {@link ProtoChunk} grid), running {@code BIOMES -> NOISE -> SURFACE -> CARVERS}
 *       and offscreen {@link OffscreenWorldGenRegion} {@code applyBiomeDecoration} per inner chunk;</li>
 *   <li>{@link OnDemandLodScheduler.TerrainGenMode#FULL_CHUNK}: Paper's native async chunk API
 *       {@link World#getChunkAtAsync(int, int, boolean)} under strict bounded concurrency and
 *       native-gen/MSPT yielding, with Folia-legal region-thread snapshot capture.</li>
 * </ul>
 */
final class PaperOffscreenTerrainGen {
    private static final int MAX_FULL_CHUNK_IN_FLIGHT = 4;
    private static final long FULL_CHUNK_TIMEOUT_SECONDS = 30L;

    private static ChunkStep noopStep(ChunkStatus status, int radius, ChunkStatus... deps) {
        ChunkDependencies cd = new ChunkDependencies(ImmutableList.copyOf(deps));
        return new ChunkStep(status, cd, cd, radius,
                (ctx, step, cache, chunk) -> CompletableFuture.completedFuture(chunk));
    }

    private static final ChunkStep OFFSCREEN_SURFACE_STEP = noopStep(ChunkStatus.SURFACE, 0, ChunkStatus.SURFACE);
    private static final ChunkStep OFFSCREEN_CARVERS_STEP = noopStep(ChunkStatus.CARVERS, 0, ChunkStatus.CARVERS);
    private static final ChunkStep OFFSCREEN_FEATURES_STEP =
            noopStep(ChunkStatus.FEATURES, 1, ChunkStatus.FEATURES, ChunkStatus.CARVERS);

    private static final EnumSet<Heightmap.Types> FEATURE_HEIGHTMAPS = EnumSet.of(
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.WORLD_SURFACE);

    private static final LogThrottle FEATURE_FAIL_THROTTLE = new LogThrottle(60_000L);
    private static final LogThrottle CARVER_FAIL_THROTTLE = new LogThrottle(60_000L);

    interface FullChunkLoadTracker {
        void onOwnFullChunkStart(String dimKey, int cx, int cz);
        void onOwnFullChunkEnd(String dimKey, int cx, int cz);
    }

    @FunctionalInterface
    interface ChunkLoadedPredicate {
        boolean isLoaded(int cx, int cz);
    }

    private static final class TransientChunkHolder extends GenerationChunkHolder {
        private final ProtoChunk chunk;

        TransientChunkHolder(ProtoChunk chunk) {
            super(chunk.getPos());
            this.chunk = chunk;
        }

        @Override public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) { return chunk; }
        @Override public ChunkAccess getChunkIfPresent(ChunkStatus status) { return chunk; }
        @Override public ChunkAccess getLatestChunk() { return chunk; }
        @Override public ChunkStatus getPersistedStatus() { return chunk.getPersistedStatus(); }
        @Override public ChunkStatus getLatestStatus() { return chunk.getPersistedStatus(); }
        @Override public int getTicketLevel() { return 0; }
        @Override public int getQueueLevel() { return 0; }
    }

    static final class OffscreenWorldGenRegion extends WorldGenRegion {
        private final ServerLevel backingLevel;
        private final Map<Long, ChunkAccess> gridChunks;
        private final Map<Long, ChunkAccess> fallbackChunks = new HashMap<>(16);
        private final LevelHeightAccessor heightAccessor;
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
                LevelHeightAccessor heightAccessor,
                Registry<Biome> biomeRegistry,
                int writeRadius) {
            this(level, cache, step, center, gridChunks, heightAccessor, biomeRegistry, writeRadius,
                    snapshotSeed(level), snapshotDifficulty(level));
        }

        OffscreenWorldGenRegion(
                ServerLevel level,
                StaticCache2D<GenerationChunkHolder> cache,
                ChunkStep step,
                ChunkAccess center,
                Map<Long, ChunkAccess> gridChunks,
                LevelHeightAccessor heightAccessor,
                Registry<Biome> biomeRegistry,
                int writeRadius,
                long cachedSeed,
                DifficultyInstance cachedDifficulty) {
            super(level, cache, step, center);
            this.backingLevel = level;
            this.gridChunks = gridChunks;
            this.heightAccessor = heightAccessor;
            this.biomeRegistry = biomeRegistry;
            this.writeRadius = writeRadius;
            this.cachedSeed = cachedSeed;
            this.cachedDifficulty = cachedDifficulty;
        }

        @Override public long getSeed() { return cachedSeed; }
        @Override public int getMinBuildHeight() { return heightAccessor.getMinBuildHeight(); }
        @Override public int getHeight() { return heightAccessor.getHeight(); }
        @Override public boolean isOldChunkAround(ChunkPos pos, int radius) { return false; }
        @Override public boolean hasChunk(int chunkX, int chunkZ) {
            return gridChunks.containsKey(ChunkPos.asLong(chunkX, chunkZ));
        }

        @Override
        public ChunkAccess getChunk(int chunkX, int chunkZ, ChunkStatus requiredStatus, boolean nonnull) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            ChunkAccess found = gridChunks.get(key);
            if (found != null) return found;
            if (!nonnull) return null;
            return fallbackChunks.computeIfAbsent(key, ignored -> new ProtoChunk(
                    new ChunkPos(chunkX, chunkZ), UpgradeData.EMPTY, heightAccessor, biomeRegistry, null));
        }

        @Override
        public ChunkAccess getChunkIfLoadedImmediately(int chunkX, int chunkZ) {
            return gridChunks.get(ChunkPos.asLong(chunkX, chunkZ));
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
            if (!ensureCanWrite(pos)) return false;
            ChunkAccess chunk = gridChunks.get(ChunkPos.asLong(
                    SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ())));
            if (chunk == null) return false;
            chunk.setBlockState(pos, state, false);
            return true;
        }

        @Override public boolean addFreshEntity(Entity entity) { return false; }
        @Override public boolean addFreshEntity(Entity entity, CreatureSpawnEvent.SpawnReason reason) { return false; }

        @Override
        public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
            return cachedDifficulty;
        }
    }

    private static long snapshotSeed(ServerLevel level) {
        try {
            return level == null ? 0L : level.getSeed();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static DifficultyInstance snapshotDifficulty(ServerLevel level) {
        try {
            return new DifficultyInstance(
                    level.getDifficulty(),
                    level.getDayTime(),
                    0L,
                    level.getMoonBrightness());
        } catch (Throwable ignored) {
            return new DifficultyInstance(net.minecraft.world.Difficulty.NORMAL, 0L, 0L, 0.0f);
        }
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
                    || msg.contains("Asynchronous")
                    || msg.contains("TickThread"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private final Plugin plugin;
    private final PaperYBandPublisher publisher;
    private final FullChunkLoadTracker fullChunkTracker;
    private final AtomicBoolean biomesSafeFallbackTripped = new AtomicBoolean(false);

    PaperOffscreenTerrainGen(Plugin plugin, PaperYBandPublisher publisher, FullChunkLoadTracker fullChunkTracker) {
        this.plugin = plugin;
        this.publisher = publisher;
        this.fullChunkTracker = fullChunkTracker;
    }

    boolean isBiomesSafeFallbackTripped() {
        return biomesSafeFallbackTripped.get();
    }

    boolean tripBiomesSafeFallbackIfHazard(String stage, String dimKey, int cx, int cz, Throwable t) {
        if (!isConcurrencyHazard(t)) {
            return false;
        }
        if (biomesSafeFallbackTripped.compareAndSet(false, true)) {
            LSSLogger.warn("[vss-mctg] Offscreen " + stage + " hit thread-safety hazard at "
                    + dimKey + " (" + cx + "," + cz + ") (" + t.getClass().getSimpleName()
                    + ": " + t.getMessage() + "); tripping circuit-breaker to safe BIOMES+NOISE mode.");
        }
        return true;
    }

    int generateTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            OnDemandLodScheduler.TerrainGenMode mode,
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            PaperXrayMaskManager.MaskEntry mask,
            long skipMask,
            ChunkLoadedPredicate chunkLoaded,
            Executor lodEncodeExecutor,
            BooleanSupplier proceedAfterYield,
            BooleanSupplier cancelled) {
        if (level == null || tile == null || policy == null || publisher == null
                || skipMask == -1L || publisher.isStorageWriteHalted() || isCancelled(cancelled)) {
            return 0;
        }
        OnDemandLodScheduler.TerrainGenMode effectiveMode =
                mode == null ? OnDemandLodScheduler.TerrainGenMode.FEATURES : mode;
        if (effectiveMode != OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK && biomesSafeFallbackTripped.get()) {
            return generateSurfaceOrBiomesTile(
                    level, dimKey, tile, policy, mask, skipMask, chunkLoaded,
                    lodEncodeExecutor, proceedAfterYield, cancelled, true);
        }
        return switch (effectiveMode) {
            case SURFACE -> generateSurfaceOrBiomesTile(
                    level, dimKey, tile, policy, mask, skipMask, chunkLoaded,
                    lodEncodeExecutor, proceedAfterYield, cancelled, false);
            case FEATURES -> generateFeaturesTile(
                    level, dimKey, tile, policy, mask, skipMask, chunkLoaded,
                    lodEncodeExecutor, proceedAfterYield, cancelled);
            case FULL_CHUNK -> generateFullChunkTile(
                    level, dimKey, tile, policy, skipMask, chunkLoaded,
                    lodEncodeExecutor, proceedAfterYield, cancelled);
        };
    }

    private record TileGenCtx(
            int rawMinSy,
            int minSy,
            int maxSy,
            boolean hasSky,
            LevelHeightAccessor heightAccessor,
            Registry<Biome> biomeRegistry,
            ChunkGenerator generator,
            RandomState randomState,
            long seed,
            DifficultyInstance diffSnap,
            WorldOptions noStructures,
            Set<Block> extraHidden,
            net.minecraft.world.level.border.WorldBorder worldBorder) {
        static TileGenCtx create(ServerLevel level, PaperYBandPublisher publisher) {
            int rawMinSy = level.getMinSection();
            int minSy = PaperOnDemandLodService.clampSectionY(rawMinSy);
            int maxSy = PaperOnDemandLodService.clampSectionY(level.getMaxSection() - 1);
            if (maxSy < minSy) return null;
            long seed = snapshotSeed(level);
            return new TileGenCtx(
                    rawMinSy,
                    minSy,
                    maxSy,
                    level.dimensionType().hasSkyLight(),
                    LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight()),
                    level.registryAccess().registryOrThrow(Registries.BIOME),
                    level.getChunkSource().getGenerator(),
                    level.getChunkSource().randomState(),
                    seed,
                    snapshotDifficulty(level),
                    new WorldOptions(seed, false, false),
                    publisher.hiddenXrayBlocks(),
                    level.getWorldBorder());
        }
    }

    private boolean isAborted(BooleanSupplier cancelled) {
        return isCancelled(cancelled) || publisher.isStorageWriteHalted();
    }

    private boolean shouldStop(BooleanSupplier proceedAfterYield, BooleanSupplier cancelled) {
        return isAborted(cancelled) || (proceedAfterYield != null && !proceedAfterYield.getAsBoolean());
    }

    private boolean isColumnReadyForColdGen(
            ServerLevel level,
            net.minecraft.world.level.border.WorldBorder worldBorder,
            ChunkLoadedPredicate chunkLoaded,
            int cx,
            int cz) {
        if (!worldBorder.isWithinBounds(new ChunkPos(cx, cz))) return false;
        if (isLoaded(chunkLoaded, cx, cz)) {
            publisher.markDirty(level, cx, cz);
            return false;
        }
        return true;
    }

    private int commitTileBatch(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            List<V22Codec.ColumnPayload> tileBatch) {
        if (tileBatch.isEmpty() || publisher.isStorageWriteHalted()) return 0;
        return publisher.encodeAndCommitColdBaseBatch(
                policy, dimKey, tile.baseRegionX16(), tile.baseRegionZ16(), tileBatch)
                ? tileBatch.size() : 0;
    }

    private static void warnThrottled(LogThrottle throttle, String message) {
        long released = throttle.recordAndTryAcquire(System.nanoTime() / 1_000_000L);
        if (released > 0) {
            String suffix = released > 1 ? " (+" + (released - 1) + " more suppressed)" : "";
            LSSLogger.warn(message + suffix);
        }
    }

    private int generateSurfaceOrBiomesTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            PaperXrayMaskManager.MaskEntry mask,
            long skipMask,
            ChunkLoadedPredicate chunkLoaded,
            Executor lodEncodeExecutor,
            BooleanSupplier proceedAfterYield,
            BooleanSupplier cancelled,
            boolean biomesOnly) {
        TileGenCtx ctx = TileGenCtx.create(level, publisher);
        if (ctx == null) return 0;
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();

        List<V22Codec.ColumnPayload> tileBatch = new ArrayList<>(64);
        List<CompletableFuture<V22Codec.ColumnPayload>> rowEncodes = new ArrayList<>(8);

        outer:
        for (int dz = 0; dz < 8; dz++) {
            int cz = minCz + dz;
            rowEncodes.clear();
            for (int dx = 0; dx < 8; dx++) {
                if (shouldStop(proceedAfterYield, cancelled)) {
                    collectPayloads(rowEncodes, tileBatch);
                    break outer;
                }
                if ((skipMask & (1L << ((dz << 3) | dx))) != 0L) continue;
                int cx = minCx + dx;
                if (!isColumnReadyForColdGen(level, ctx.worldBorder(), chunkLoaded, cx, cz)) continue;

                ProtoChunk proto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, ctx.heightAccessor(), ctx.biomeRegistry(), null);
                try {
                    runBiomesNoiseSurface(
                            level, ctx, proto, false, biomesOnly || biomesSafeFallbackTripped.get(), dimKey);
                } catch (Throwable t) {
                    if (!tripBiomesSafeFallbackIfHazard("SURFACE", dimKey, cx, cz, t)) {
                        LSSLogger.warn("[vss-mctg] Offscreen SURFACE generation failed at " + dimKey
                                + " (" + cx + "," + cz + "): " + t.getMessage());
                    }
                    continue;
                }

                rowEncodes.add(submitProtoPack(
                        lodEncodeExecutor, level, proto, mask, ctx.extraHidden(),
                        dimKey, cx, cz, ctx.rawMinSy(), ctx.minSy(), ctx.maxSy(), ctx.hasSky(), chunkLoaded, cancelled));
            }
            collectPayloads(rowEncodes, tileBatch);
        }

        return commitTileBatch(policy, dimKey, tile, tileBatch);
    }

    private int generateFeaturesTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            PaperXrayMaskManager.MaskEntry mask,
            long skipMask,
            ChunkLoadedPredicate chunkLoaded,
            Executor lodEncodeExecutor,
            BooleanSupplier proceedAfterYield,
            BooleanSupplier cancelled) {
        TileGenCtx ctx = TileGenCtx.create(level, publisher);
        if (ctx == null) return 0;
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();

        List<V22Codec.ColumnPayload> tileBatch = new ArrayList<>(64);

        outer:
        for (int subZ = 0; subZ < 8; subZ += 4) {
            for (int subX = 0; subX < 8; subX += 4) {
                if (shouldStop(proceedAfterYield, cancelled)) break outer;

                int baseX = minCx + subX;
                int baseZ = minCz + subZ;

                int innerNeedMask = 0;
                for (int iz = 0; iz < 4; iz++) {
                    for (int ix = 0; ix < 4; ix++) {
                        int tileSlot = ((subZ + iz) << 3) | (subX + ix);
                        if ((skipMask & (1L << tileSlot)) != 0L) continue;
                        if (isColumnReadyForColdGen(level, ctx.worldBorder(), chunkLoaded, baseX + ix, baseZ + iz)) {
                            innerNeedMask |= (1 << ((iz << 2) | ix));
                        }
                    }
                }
                if (innerNeedMask == 0) continue;

                int gridMinX = baseX - 1;
                int gridMinZ = baseZ - 1;
                ProtoChunk[][] grid = new ProtoChunk[6][6];
                TransientChunkHolder[][] holders = new TransientChunkHolder[6][6];
                Map<Long, ChunkAccess> gridMap = new HashMap<>(64);

                for (int gz = 0; gz < 6; gz++) {
                    for (int gx = 0; gx < 6; gx++) {
                        if (shouldStop(proceedAfterYield, cancelled)) break outer;
                        int cx = gridMinX + gx;
                        int cz = gridMinZ + gz;
                        ProtoChunk proto = new ProtoChunk(
                                new ChunkPos(cx, cz), UpgradeData.EMPTY, ctx.heightAccessor(), ctx.biomeRegistry(), null);
                        try {
                            runBiomesNoiseSurface(level, ctx, proto, true, biomesSafeFallbackTripped.get(), dimKey);
                        } catch (Throwable t) {
                            if (!tripBiomesSafeFallbackIfHazard("SURFACE", dimKey, cx, cz, t)) {
                                LSSLogger.warn("[vss-mctg] Offscreen SURFACE/CARVERS failed at " + dimKey
                                        + " (" + cx + "," + cz + "): " + t.getMessage());
                            }
                        }
                        grid[gx][gz] = proto;
                        holders[gx][gz] = new TransientChunkHolder(proto);
                        gridMap.put(ChunkPos.asLong(cx, cz), proto);
                    }
                }

                if (!biomesSafeFallbackTripped.get()) {
                    for (int iz = 0; iz < 4; iz++) {
                        for (int ix = 0; ix < 4; ix++) {
                            if (isAborted(cancelled) || biomesSafeFallbackTripped.get()) break;
                            if (proceedAfterYield != null && !proceedAfterYield.getAsBoolean()) break outer;
                            int cx = baseX + ix;
                            int cz = baseZ + iz;
                            ProtoChunk center = grid[ix + 1][iz + 1];
                            if (center == null) continue;
                            try {
                                Heightmap.primeHeightmaps(center, FEATURE_HEIGHTMAPS);
                                StaticCache2D<GenerationChunkHolder> featureCache = StaticCache2D.create(
                                        cx, cz, 1, (x, z) -> holders[x - gridMinX][z - gridMinZ]);
                                OffscreenWorldGenRegion region = new OffscreenWorldGenRegion(
                                        level, featureCache, OFFSCREEN_FEATURES_STEP, center,
                                        gridMap, ctx.heightAccessor(), ctx.biomeRegistry(), 1, ctx.seed(), ctx.diffSnap());
                                StructureManager sm = new StructureManager(region, ctx.noStructures(), null);
                                ctx.generator().applyBiomeDecoration(region, center, sm);
                                center.setPersistedStatus(ChunkStatus.FEATURES);
                            } catch (Throwable t) {
                                if (!tripBiomesSafeFallbackIfHazard("FEATURES", dimKey, cx, cz, t)) {
                                    warnThrottled(FEATURE_FAIL_THROTTLE,
                                            "[vss-mctg] Offscreen FEATURES decoration fell back to SURFACE+CARVERS at "
                                                    + dimKey + " (" + cx + "," + cz + "): " + t.getMessage());
                                }
                            }
                        }
                    }
                }

                gridMap.clear();
                for (int g = 0; g < 6; g++) {
                    grid[0][g] = null;
                    grid[5][g] = null;
                    grid[g][0] = null;
                    grid[g][5] = null;
                    Arrays.fill(holders[g], null);
                }

                List<CompletableFuture<V22Codec.ColumnPayload>> batchEncodes = new ArrayList<>(16);
                for (int iz = 0; iz < 4; iz++) {
                    for (int ix = 0; ix < 4; ix++) {
                        if ((innerNeedMask & (1 << ((iz << 2) | ix))) == 0) {
                            grid[ix + 1][iz + 1] = null;
                            continue;
                        }
                        if (isAborted(cancelled)) break;
                        int cx = baseX + ix;
                        int cz = baseZ + iz;
                        ProtoChunk inner = grid[ix + 1][iz + 1];
                        grid[ix + 1][iz + 1] = null;
                        if (inner == null) continue;
                        if (isLoaded(chunkLoaded, cx, cz)) {
                            publisher.markDirty(level, cx, cz);
                            continue;
                        }
                        batchEncodes.add(submitProtoPack(
                                lodEncodeExecutor, level, inner, mask, ctx.extraHidden(),
                                dimKey, cx, cz, ctx.rawMinSy(), ctx.minSy(), ctx.maxSy(), ctx.hasSky(), chunkLoaded, cancelled));
                    }
                }
                collectPayloads(batchEncodes, tileBatch);
            }
        }

        return commitTileBatch(policy, dimKey, tile, tileBatch);
    }

    private int generateFullChunkTile(
            ServerLevel level,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            long skipMask,
            ChunkLoadedPredicate chunkLoaded,
            Executor lodEncodeExecutor,
            BooleanSupplier proceedAfterYield,
            BooleanSupplier cancelled) {
        World world = level.getWorld();
        if (world == null) return 0;
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        var worldBorder = level.getWorldBorder();

        List<CompletableFuture<V22Codec.ColumnPayload>> inFlight = new ArrayList<>(MAX_FULL_CHUNK_IN_FLIGHT);
        List<V22Codec.ColumnPayload> tileBatch = new ArrayList<>(64);

        outer:
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                if (isAborted(cancelled)) {
                    drainFullChunkFutures(inFlight, tileBatch, cancelled);
                    break outer;
                }
                if ((skipMask & (1L << ((dz << 3) | dx))) != 0L) continue;
                int cx = minCx + dx;
                int cz = minCz + dz;
                if (!isColumnReadyForColdGen(level, worldBorder, chunkLoaded, cx, cz)) continue;

                while (inFlight.size() >= MAX_FULL_CHUNK_IN_FLIGHT) {
                    collectCompletedFutures(inFlight, tileBatch);
                    if (inFlight.size() < MAX_FULL_CHUNK_IN_FLIGHT) break;
                    if (isAborted(cancelled)) {
                        drainFullChunkFutures(inFlight, tileBatch, cancelled);
                        break outer;
                    }
                    try {
                        inFlight.getFirst().get(25L, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException ignored) {
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        drainFullChunkFutures(inFlight, tileBatch, cancelled);
                        break outer;
                    } catch (Throwable ignored) {
                    }
                }

                if (shouldStop(proceedAfterYield, cancelled)) {
                    drainFullChunkFutures(inFlight, tileBatch, cancelled);
                    break outer;
                }

                inFlight.add(submitFullChunkAsync(level, world, dimKey, cx, cz, lodEncodeExecutor, cancelled));
            }
        }
        drainFullChunkFutures(inFlight, tileBatch, cancelled);

        return commitTileBatch(policy, dimKey, tile, tileBatch);
    }

    private CompletableFuture<V22Codec.ColumnPayload> submitFullChunkAsync(
            ServerLevel level,
            World world,
            String dimKey,
            int cx,
            int cz,
            Executor lodEncodeExecutor,
            BooleanSupplier cancelled) {
        CompletableFuture<V22Codec.ColumnPayload> result = new CompletableFuture<>();
        if (fullChunkTracker != null) {
            fullChunkTracker.onOwnFullChunkStart(dimKey, cx, cz);
        }
        CompletableFuture<Chunk> loadFuture;
        try {
            loadFuture = world.getChunkAtAsync(cx, cz, true);
        } catch (Throwable t) {
            if (fullChunkTracker != null) {
                fullChunkTracker.onOwnFullChunkEnd(dimKey, cx, cz);
            }
            result.complete(null);
            return result;
        }
        loadFuture.whenComplete((bukkitChunk, err) -> {
            if (fullChunkTracker != null) {
                fullChunkTracker.onOwnFullChunkEnd(dimKey, cx, cz);
            }
            if (err != null || bukkitChunk == null || isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                result.complete(null);
                return;
            }
            Runnable captureAndPack = () -> {
                if (isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                    result.complete(null);
                    return;
                }
                LevelChunk lc = null;
                if (bukkitChunk instanceof CraftChunk cc) {
                    ChunkAccess access = cc.getHandle(ChunkStatus.FULL);
                    if (access instanceof LevelChunk fullChunk) {
                        lc = fullChunk;
                    }
                }
                if (lc == null) {
                    lc = level.getChunkSource().getChunkNow(cx, cz);
                }
                if (lc == null) {
                    result.complete(null);
                    return;
                }
                PaperYBandPublisher.CapturedColumn captured = publisher.captureDetachedSnapshot(level, lc);
                if (captured == null) {
                    result.complete(null);
                    return;
                }
                try {
                    lodEncodeExecutor.execute(() -> {
                        try {
                            if (isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                                result.complete(null);
                                return;
                            }
                            result.complete(PaperYBandPublisher.buildColumnPayload(captured));
                        } catch (Throwable encodeErr) {
                            result.complete(null);
                        }
                    });
                } catch (Throwable rejected) {
                    result.complete(null);
                }
            };

            try {
                if (FoliaSupport.IS_FOLIA) {
                    if (Bukkit.isOwnedByCurrentRegion(world, cx, cz)) {
                        captureAndPack.run();
                    } else if (plugin != null && plugin.isEnabled()) {
                        plugin.getServer().getRegionScheduler().execute(plugin, world, cx, cz, captureAndPack);
                    } else {
                        result.complete(null);
                    }
                } else {
                    if (Bukkit.isPrimaryThread()) {
                        captureAndPack.run();
                    } else if (plugin != null && plugin.isEnabled()) {
                        plugin.getServer().getGlobalRegionScheduler().execute(plugin, captureAndPack);
                    } else {
                        result.complete(null);
                    }
                }
            } catch (Throwable scheduleErr) {
                result.complete(null);
            }
        });
        return result;
    }

    private void runBiomesNoiseSurface(
            ServerLevel level,
            TileGenCtx ctx,
            ProtoChunk proto,
            boolean runCarvers,
            boolean biomesOnly,
            String dimKey) {
        ChunkPos pos = proto.getPos();
        TransientChunkHolder holder = new TransientChunkHolder(proto);
        StaticCache2D<GenerationChunkHolder> singleCache = StaticCache2D.create(pos.x, pos.z, 0, (x, z) -> holder);
        Map<Long, ChunkAccess> singleMap = Map.of(ChunkPos.asLong(pos.x, pos.z), proto);
        OffscreenWorldGenRegion surfaceRegion = new OffscreenWorldGenRegion(
                level, singleCache, OFFSCREEN_SURFACE_STEP, proto,
                singleMap, ctx.heightAccessor(), ctx.biomeRegistry(), 0, ctx.seed(), ctx.diffSnap());
        StructureManager sm = new StructureManager(surfaceRegion, ctx.noStructures(), null);

        ctx.generator().createBiomes(ctx.randomState(), Blender.empty(), sm, proto).join();
        proto.setPersistedStatus(ChunkStatus.BIOMES);

        ctx.generator().fillFromNoise(Blender.empty(), ctx.randomState(), sm, proto).join();
        proto.setPersistedStatus(ChunkStatus.NOISE);

        if (biomesOnly || biomesSafeFallbackTripped.get()) {
            return;
        }

        try {
            ctx.generator().buildSurface(surfaceRegion, sm, ctx.randomState(), proto);
            proto.setPersistedStatus(ChunkStatus.SURFACE);
        } catch (Throwable t) {
            if (!tripBiomesSafeFallbackIfHazard("SURFACE", dimKey, pos.x, pos.z, t)) {
                throw t;
            }
            return;
        }

        if (runCarvers && !biomesSafeFallbackTripped.get()) {
            try {
                OffscreenWorldGenRegion carverRegion = new OffscreenWorldGenRegion(
                        level, singleCache, OFFSCREEN_CARVERS_STEP, proto,
                        singleMap, ctx.heightAccessor(), ctx.biomeRegistry(), 0, ctx.seed(), ctx.diffSnap());
                StructureManager carverSm = new StructureManager(carverRegion, ctx.noStructures(), null);
                ctx.generator().applyCarvers(
                        carverRegion,
                        ctx.seed(),
                        ctx.randomState(),
                        carverRegion.getBiomeManager(),
                        carverSm,
                        proto,
                        GenerationStep.Carving.AIR);
                proto.setPersistedStatus(ChunkStatus.CARVERS);
            } catch (Throwable t) {
                if (!tripBiomesSafeFallbackIfHazard("CARVERS", dimKey, pos.x, pos.z, t)) {
                    warnThrottled(CARVER_FAIL_THROTTLE,
                            "[vss-mctg] Offscreen CARVERS skipped at (" + pos.x + "," + pos.z + "): " + t.getMessage());
                }
            }
        }
    }

    private CompletableFuture<V22Codec.ColumnPayload> submitProtoPack(
            Executor lodEncodeExecutor,
            ServerLevel level,
            ProtoChunk proto,
            PaperXrayMaskManager.MaskEntry mask,
            Set<Block> extraHidden,
            String dimKey,
            int cx,
            int cz,
            int rawMinSy,
            int clampedMinSy,
            int clampedMaxSy,
            boolean hasSky,
            ChunkLoadedPredicate chunkLoaded,
            BooleanSupplier cancelled) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                if (isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                    return null;
                }
                if (isLoaded(chunkLoaded, cx, cz)) {
                    publisher.markDirty(level, cx, cz);
                    return null;
                }
                ExtractedProtoColumn extracted = extractProtoColumn(
                        level, proto, mask, extraHidden, rawMinSy, clampedMinSy, clampedMaxSy, hasSky);
                if (isCancelled(cancelled) || publisher.isStorageWriteHalted()) {
                    return null;
                }
                if (isLoaded(chunkLoaded, cx, cz)) {
                    publisher.markDirty(level, cx, cz);
                    return null;
                }
                return PaperYBandPublisher.buildColumnPayload(
                        cx, cz, clampedMinSy, clampedMaxSy, hasSky, extracted.sections());
            }, lodEncodeExecutor);
        } catch (Throwable rejected) {
            return CompletableFuture.completedFuture(null);
        }
    }

    record ExtractedProtoColumn(int topOpaqueSy, List<PaperYBandPublisher.DetachedSection> sections) {}

    static ExtractedProtoColumn extractProtoColumn(
            ServerLevel level,
            ProtoChunk proto,
            PaperXrayMaskManager.MaskEntry mask,
            Set<Block> extraHidden,
            int minSy,
            boolean hasSky) {
        int count = proto.getSections().length;
        int clampedMin = PaperOnDemandLodService.clampSectionY(minSy);
        int clampedMax = PaperOnDemandLodService.clampSectionY(minSy + Math.max(0, count - 1));
        return extractProtoColumn(level, proto, mask, extraHidden, minSy, clampedMin, clampedMax, hasSky);
    }

    /**
     * Extracts detached sections from an offscreen {@link ProtoChunk}, applying live
     * {@link PaperXrayMaskManager} + {@code extraHidden} masking FIRST so hidden glowing ores
     * never leak positions via {@code blockLight}, computing fast top-down sky-occlusion skylight
     * and masked emissive block light, and preserving the sky-lit cap section above terrain.
     */
    static ExtractedProtoColumn extractProtoColumn(
            ServerLevel level,
            ProtoChunk proto,
            PaperXrayMaskManager.MaskEntry mask,
            Set<Block> extraHidden,
            int rawMinSy,
            int clampedMinSy,
            int clampedMaxSy,
            boolean hasSky) {
        LevelChunkSection[] sections = proto.getSections();
        int count = sections.length;
        BlockState[][] statesBySec = new BlockState[count][];
        byte[][] skyLightBySec = hasSky ? new byte[count][] : null;
        byte[][] blockLightBySec = new byte[count][];
        boolean[] nonAirBySec = new boolean[count];

        int maxContentIdx = -1;
        int minContentIdx = count;
        int topOpaqueSy = clampedMinSy - 1;
        boolean hasExtra = extraHidden != null && !extraHidden.isEmpty();

        for (int i = 0; i < count; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            int sy = rawMinSy + i;
            if (sy < clampedMinSy || sy > clampedMaxSy) {
                continue;
            }
            nonAirBySec[i] = true;
            if (i < minContentIdx) minContentIdx = i;
            maxContentIdx = i;
            LevelChunkSection effectiveSec = PaperXrayMaskManager.maskSection(level, sec, sy, mask);
            BlockState[] states = new BlockState[4096];
            BlockState replacement = sy < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
            boolean hasOpaque = false;
            byte[] blockNibbles = null;
            boolean anyBlockLight = false;

            for (int y = 0; y < 16; y++) {
                int yBase = y << 8;
                for (int z = 0; z < 16; z++) {
                    int zBase = yBase | (z << 4);
                    for (int x = 0; x < 16; x++) {
                        BlockState st = effectiveSec.getBlockState(x, y, z);
                        if (hasExtra && !st.isAir() && extraHidden.contains(st.getBlock())) {
                            st = replacement;
                        }
                        if (!hasOpaque && st.canOcclude()) {
                            hasOpaque = true;
                        }
                        int emit = st.getLightEmission();
                        if (emit > 0) {
                            if (blockNibbles == null) {
                                blockNibbles = new byte[2048];
                            }
                            setNibble(blockNibbles, x, y, z, Math.min(15, emit));
                            anyBlockLight = true;
                        }
                        states[zBase | x] = st;
                    }
                }
            }
            statesBySec[i] = states;
            if (anyBlockLight) {
                blockLightBySec[i] = blockNibbles;
            }
            if (hasOpaque) {
                topOpaqueSy = Math.max(topOpaqueSy, sy);
            }
        }

        if (hasSky && maxContentIdx >= 0) {
            int topLightIdx = Math.min(count - 1, maxContentIdx + 1);
            int[] columnSky = new int[256];
            Arrays.fill(columnSky, 15);
            for (int i = topLightIdx; i >= 0; i--) {
                if (sections[i] == null) continue;
                BlockState[] states = statesBySec[i];
                byte[] skyNibbles = new byte[2048];
                boolean anySky = false;

                for (int y = 15; y >= 0; y--) {
                    int yBase = y << 8;
                    for (int z = 0; z < 16; z++) {
                        int colRow = z << 4;
                        for (int x = 0; x < 16; x++) {
                            int colIdx = colRow | x;
                            int sky = columnSky[colIdx];
                            if (sky <= 0) {
                                continue;
                            }
                            if (states != null) {
                                BlockState st = states[yBase | colIdx];
                                if (!st.isAir()) {
                                    int opacity = st.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                                    if (opacity >= 15 || (st.canOcclude()
                                            && !st.propagatesSkylightDown(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))) {
                                        sky = 0;
                                    } else if (opacity > 0) {
                                        sky = Math.max(0, sky - opacity);
                                    }
                                    columnSky[colIdx] = sky;
                                }
                            }
                            if (sky > 0) {
                                setNibble(skyNibbles, x, y, z, sky);
                                anySky = true;
                            }
                        }
                    }
                }
                if (anySky) {
                    skyLightBySec[i] = skyNibbles;
                }
            }
        }

        List<PaperYBandPublisher.DetachedSection> detached = new ArrayList<>(Math.max(4, count));
        int minKeepIdx = maxContentIdx >= 0 ? Math.max(0, minContentIdx - 1) : count;
        int maxKeepIdx = maxContentIdx >= 0 ? Math.min(count - 1, maxContentIdx + 1) : -1;

        for (int i = 0; i < count; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null) continue;
            int sy = rawMinSy + i;
            if (sy < clampedMinSy || sy > clampedMaxSy) continue;
            boolean nonAir = nonAirBySec[i];
            byte[] bl = blockLightBySec[i];
            byte[] sl = skyLightBySec == null ? null : skyLightBySec[i];
            if (!nonAir && bl == null && (sl == null || i < minKeepIdx || i > maxKeepIdx)) {
                continue;
            }

            String[] biomes = PaperYBandPublisher.extractSectionBiomes(sec);
            detached.add(new PaperYBandPublisher.DetachedSection(sy, statesBySec[i], biomes, bl, sl));
        }

        return new ExtractedProtoColumn(topOpaqueSy, detached);
    }

    private static boolean isLoaded(ChunkLoadedPredicate chunkLoaded, int cx, int cz) {
        return chunkLoaded != null && chunkLoaded.isLoaded(cx, cz);
    }

    static void setNibble(byte[] data, int x, int y, int z, int value) {
        int idx = (y << 8) | (z << 4) | x;
        int byteIdx = idx >>> 1;
        int v = value & 0x0F;
        if ((idx & 1) == 0) {
            data[byteIdx] = (byte) ((data[byteIdx] & 0xF0) | v);
        } else {
            data[byteIdx] = (byte) ((data[byteIdx] & 0x0F) | (v << 4));
        }
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean());
    }

    private static void collectPayloads(
            List<CompletableFuture<V22Codec.ColumnPayload>> futures,
            List<V22Codec.ColumnPayload> sink) {
        for (CompletableFuture<V22Codec.ColumnPayload> f : futures) {
            try {
                V22Codec.ColumnPayload payload = f.join();
                if (payload != null) {
                    sink.add(payload);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void collectCompletedFutures(
            List<CompletableFuture<V22Codec.ColumnPayload>> inFlight,
            List<V22Codec.ColumnPayload> sink) {
        Iterator<CompletableFuture<V22Codec.ColumnPayload>> it = inFlight.iterator();
        while (it.hasNext()) {
            CompletableFuture<V22Codec.ColumnPayload> f = it.next();
            if (f.isDone()) {
                it.remove();
                try {
                    V22Codec.ColumnPayload payload = f.getNow(null);
                    if (payload != null) {
                        sink.add(payload);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void drainFullChunkFutures(
            List<CompletableFuture<V22Codec.ColumnPayload>> inFlight,
            List<V22Codec.ColumnPayload> sink,
            BooleanSupplier cancelled) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(FULL_CHUNK_TIMEOUT_SECONDS);
        for (CompletableFuture<V22Codec.ColumnPayload> f : inFlight) {
            if (isCancelled(cancelled)) {
                if (f.isDone()) {
                    try {
                        V22Codec.ColumnPayload p = f.getNow(null);
                        if (p != null) sink.add(p);
                    } catch (Throwable ignored) {
                    }
                }
                continue;
            }
            long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remMs <= 0L) {
                break;
            }
            try {
                V22Codec.ColumnPayload p = f.get(remMs, TimeUnit.MILLISECONDS);
                if (p != null) sink.add(p);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable ignored) {
            }
        }
        inFlight.clear();
    }
}
