package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Pure-Java, platform-agnostic coordinator for on-demand LOD conversion (existing {@code .mca}
 * disk chunks) and background terrain generation ({@code SURFACE}, {@code FEATURES}, {@code FULL_CHUNK}),
 * shared by NeoForge and Paper/Folia sub-servers.
 *
 * <p>Preserves full {@link CpuAffinityBinder} per-pool OS thread core pinning and native-worldgen /
 * MSPT yielding while decoupling completely from v21 {@code TilePackWire} and {@code LodDemandWire}.
 */
public final class OnDemandLodScheduler implements AutoCloseable {
    public static final int TILES_PER_MCA_REGION_AXIS = 4;
    public static final int TILE_CHUNKS = 8;
    public static final long DEFAULT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30L);
    public static final long DEFAULT_YIELD_POLL_MILLIS = 50L;
    private static final int MAX_YIELD_ITERATIONS = 600; // 600 * 50ms = 30s bounded wait per attempt

    public enum TerrainGenMode {
        SURFACE(0),
        FEATURES(1),
        FULL_CHUNK(2);

        public final byte wireCode;

        TerrainGenMode(int wireCode) {
            this.wireCode = (byte) wireCode;
        }

        public static TerrainGenMode parse(String raw, TerrainGenMode defaultMode) {
            TerrainGenMode fallback = defaultMode == null ? FEATURES : defaultMode;
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT);
            for (TerrainGenMode mode : values()) {
                if (mode.name().equals(norm)) {
                    return mode;
                }
            }
            return fallback;
        }
    }

    /** Identifies an {@code 8×8}-chunk tile inside a {@code 32×32}-chunk Anvil {@code .mca} region. */
    public record TileCoord(int regionX, int regionZ, int tileX, int tileZ) {
        public TileCoord {
            if (!isValid(regionX, regionZ, tileX, tileZ)) {
                throw new IllegalArgumentException(
                        "Invalid TileCoord: region=(" + regionX + "," + regionZ
                                + "), tile=(" + tileX + "," + tileZ + ")");
            }
        }

        public static boolean isValid(int regionX, int regionZ, int tileX, int tileZ) {
            return Math.abs((long) regionX) <= CdnUrlSchema.MAX_ABS_MCA_REGION
                    && Math.abs((long) regionZ) <= CdnUrlSchema.MAX_ABS_MCA_REGION
                    && tileX >= 0 && tileX < TILES_PER_MCA_REGION_AXIS
                    && tileZ >= 0 && tileZ < TILES_PER_MCA_REGION_AXIS;
        }

        public static TileCoord fromChunk(int chunkX, int chunkZ) {
            int rx = chunkX >> 5;
            int rz = chunkZ >> 5;
            int tx = (chunkX & 31) >>> 3;
            int tz = (chunkZ & 31) >>> 3;
            return new TileCoord(rx, rz, tx, tz);
        }

        public int minChunkX() {
            return (regionX << 5) + (tileX << 3);
        }

        public int minChunkZ() {
            return (regionZ << 5) + (tileZ << 3);
        }

        public int centerChunkX() {
            return minChunkX() + (TILE_CHUNKS / 2);
        }

        public int centerChunkZ() {
            return minChunkZ() + (TILE_CHUNKS / 2);
        }

        public int baseRegionX16() {
            return minChunkX() >> CdnUrlSchema.BASE_REGION_SHIFT;
        }

        public int baseRegionZ16() {
            return minChunkZ() >> CdnUrlSchema.BASE_REGION_SHIFT;
        }
    }

    public record Config(
            boolean enabled,
            int maxClientRequestedDistanceChunks,
            boolean diskConvertEnabled,
            int diskConvertMaxDistanceChunks,
            int diskReadThreads,
            String diskReadCpuCores,
            int lodGenerateThreads,
            String lodGenerateCpuCores,
            boolean terrainGenEnabled,
            TerrainGenMode terrainGenMode,
            int terrainGenMaxDistanceChunks,
            int terrainGenThreads,
            String terrainGenCpuCores,
            boolean prioritizeNativeGen,
            double pauseAboveMspt,
            int maxPendingTiles,
            int maxTilesPerPlayerPerSec
    ) {
        public Config {
            maxClientRequestedDistanceChunks = Math.clamp(maxClientRequestedDistanceChunks, 0, 1024);
            diskConvertMaxDistanceChunks = Math.clamp(diskConvertMaxDistanceChunks, 0, 1024);
            diskReadThreads = Math.clamp(diskReadThreads, 1, 64);
            diskReadCpuCores = diskReadCpuCores == null ? "" : diskReadCpuCores.trim();
            lodGenerateThreads = Math.clamp(lodGenerateThreads, 1, 64);
            lodGenerateCpuCores = lodGenerateCpuCores == null ? "" : lodGenerateCpuCores.trim();
            terrainGenMode = terrainGenMode == null ? TerrainGenMode.FEATURES : terrainGenMode;
            terrainGenMaxDistanceChunks = Math.clamp(terrainGenMaxDistanceChunks, 0, 1024);
            terrainGenThreads = Math.clamp(terrainGenThreads, 1, 64);
            terrainGenCpuCores = terrainGenCpuCores == null ? "" : terrainGenCpuCores.trim();
            pauseAboveMspt = Double.isFinite(pauseAboveMspt) ? Math.clamp(pauseAboveMspt, 10.0, 200.0) : 35.0;
            maxPendingTiles = Math.clamp(maxPendingTiles, 16, 16_384);
            maxTilesPerPlayerPerSec = Math.clamp(maxTilesPerPlayerPerSec, 1, 1024);
        }
    }

    /** Platform SPI implemented by NeoForge and Paper backends. */
    public interface PlatformBackend {
        enum TileProbeResult {
            ALREADY_PUBLISHED,
            EXISTS_ON_DISK,
            NEEDS_GENERATION,
            SKIP
        }

        TileProbeResult probeTile(String dimKey, TileCoord tile);

        int convertTileFromDisk(
                String dimKey,
                TileCoord tile,
                Executor lodEncodeExecutor,
                BooleanSupplier cancelled);

        int generateTileTerrain(
                String dimKey,
                TileCoord tile,
                TerrainGenMode mode,
                Executor lodEncodeExecutor,
                BooleanSupplier shouldYield,
                BooleanSupplier cancelled);

        int activeNativeGenerationCount();

        double currentServerMspt();

        boolean isPlayerNearTile(
                UUID playerId,
                String dimKey,
                int tileCenterChunkX,
                int tileCenterChunkZ,
                int maxDistanceChunks);
    }

    public record StatusSnapshot(
            boolean enabled,
            int pendingDiskTiles,
            int inFlightDiskTiles,
            int pendingTerrainGenTiles,
            int inFlightTerrainGenTiles,
            long completedDiskTiles,
            long completedDiskColumns,
            long completedGenTiles,
            long completedGenColumns,
            long alreadyPublishedTiles,
            long skippedTiles,
            long cancelledTiles,
            long rateLimitedTiles,
            long deduplicatedRequests,
            long nativeYieldPauses,
            long msptYieldPauses,
            CpuAffinityBinder.BindingResult diskReadAffinity,
            CpuAffinityBinder.BindingResult lodEncodeAffinity,
            CpuAffinityBinder.BindingResult terrainGenAffinity
    ) {}

    private record TileKey(String dimKey, TileCoord tile) {}

    private record PlayerState(String dimKey, int chunkX, int chunkZ, long updatedNanos) {}

    private static final long PRELOAD_PRIORITY_BASE = Long.MAX_VALUE / 2L;

    private static final class TileTaskEntry {
        final TileKey key;
        final Set<UUID> requesters = new LinkedHashSet<>(4);
        long preloadGeneration;
        boolean preloadAllowTerrainGen;
        long preloadOrder;

        TileTaskEntry(TileKey key, UUID initialRequester) {
            this.key = key;
            if (initialRequester != null) {
                this.requesters.add(initialRequester);
            }
        }

        TileTaskEntry(TileKey key, long preloadGeneration, boolean preloadAllowTerrainGen, long preloadOrder) {
            this.key = key;
            this.preloadGeneration = preloadGeneration;
            this.preloadAllowTerrainGen = preloadAllowTerrainGen;
            this.preloadOrder = preloadOrder;
        }
    }

    private static final class RateBucket {
        double tokens;
        long lastRefillNanos;

        RateBucket(int initialTokens, long nowNanos) {
            this.tokens = initialTokens;
            this.lastRefillNanos = nowNanos;
        }

        synchronized boolean tryConsume(long nowNanos, int maxPerSec) {
            long elapsed = Math.max(0L, nowNanos - lastRefillNanos);
            if (elapsed > 0L) {
                double added = (elapsed / 1_000_000_000.0) * maxPerSec;
                tokens = Math.min(maxPerSec, tokens + added);
                lastRefillNanos = nowNanos;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private final Config config;
    private final PlatformBackend backend;
    private final long cooldownNanos;
    private final long yieldPollMillis;
    private final int maxCooldownEntries;

    private final ThreadPoolExecutor diskReadExecutor;
    private final ThreadPoolExecutor lodEncodeExecutor;
    private final ThreadPoolExecutor terrainGenExecutor;

    private final AtomicReference<CpuAffinityBinder.BindingResult> diskReadAffinity;
    private final AtomicReference<CpuAffinityBinder.BindingResult> lodEncodeAffinity;
    private final AtomicReference<CpuAffinityBinder.BindingResult> terrainGenAffinity;

    /** Shared pure-Java 8×8 tile probe evaluator used by NeoForge and Paper on-demand services. */
    public static PlatformBackend.TileProbeResult evaluateTileProbe(
            long publishedMask, long borderMask, long loadedMask, long mcaMask, long nonFullMcaMask) {
        if (borderMask == 0L) {
            return PlatformBackend.TileProbeResult.SKIP;
        }
        long unpublishedInBorder = borderMask & ~publishedMask;
        if (unpublishedInBorder == 0L) {
            return PlatformBackend.TileProbeResult.ALREADY_PUBLISHED;
        }
        long effectiveMca = mcaMask & ~nonFullMcaMask;
        if ((unpublishedInBorder & (loadedMask | effectiveMca)) != 0L) {
            return PlatformBackend.TileProbeResult.EXISTS_ON_DISK;
        }
        return PlatformBackend.TileProbeResult.NEEDS_GENERATION;
    }

    private final class WorkerLane {
        final LinkedHashMap<TileKey, TileTaskEntry> pending = new LinkedHashMap<>();
        final LinkedHashMap<TileKey, TileTaskEntry> inFlight = new LinkedHashMap<>();
        private final ThreadPoolExecutor executor;
        private final int maxWorkers;
        private final java.util.function.Consumer<TileTaskEntry> processor;
        private int activeWorkers = 0;

        WorkerLane(ThreadPoolExecutor executor, int maxWorkers, java.util.function.Consumer<TileTaskEntry> processor) {
            this.executor = executor;
            this.maxWorkers = maxWorkers;
            this.processor = processor;
        }

        void ensureDispatched() {
            int toSubmit = 0;
            synchronized (queueLock) {
                if (!closed && !pending.isEmpty()) {
                    int idleDispatched = Math.max(0, activeWorkers - inFlight.size());
                    int needed = Math.min(maxWorkers - activeWorkers, Math.max(0, pending.size() - idleDispatched));
                    if (needed > 0) {
                        activeWorkers += needed;
                        toSubmit = needed;
                    }
                }
            }
            for (int i = 0; i < toSubmit; i++) {
                try {
                    executor.execute(this::drain);
                } catch (RuntimeException rejected) {
                    synchronized (queueLock) {
                        activeWorkers = Math.max(0, activeWorkers - (toSubmit - i));
                    }
                    break;
                }
            }
        }

        private void drain() {
            try {
                while (!closed) {
                    TileTaskEntry entry;
                    synchronized (queueLock) {
                        if (closed) return;
                        entry = pollNearestPendingLocked(pending);
                        if (entry == null) return;
                        inFlight.put(entry.key, entry);
                    }
                    processor.accept(entry);
                }
            } finally {
                boolean needMore;
                synchronized (queueLock) {
                    activeWorkers = Math.max(0, activeWorkers - 1);
                    needMore = !closed && !pending.isEmpty() && activeWorkers < maxWorkers;
                }
                if (needMore) {
                    ensureDispatched();
                }
            }
        }
    }

    private final Object queueLock = new Object();
    private final WorkerLane diskLane;
    private final WorkerLane terrainGenLane;

    private final ConcurrentHashMap<UUID, PlayerState> activePlayers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, RateBucket> playerBuckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TileKey, Long> cooldownUntilNanos = new ConcurrentHashMap<>();

    private final ReentrantLock yieldLock = new ReentrantLock();
    private final Condition yieldWake = yieldLock.newCondition();

    private final AtomicLong completedDiskTiles = new AtomicLong();
    private final AtomicLong completedDiskColumns = new AtomicLong();
    private final AtomicLong completedGenTiles = new AtomicLong();
    private final AtomicLong completedGenColumns = new AtomicLong();
    private final AtomicLong alreadyPublishedTiles = new AtomicLong();
    private final AtomicLong skippedTiles = new AtomicLong();
    private final AtomicLong cancelledTiles = new AtomicLong();
    private final AtomicLong rateLimitedTiles = new AtomicLong();
    private final AtomicLong deduplicatedRequests = new AtomicLong();
    private final AtomicLong nativeYieldPauses = new AtomicLong();
    private final AtomicLong msptYieldPauses = new AtomicLong();

    private final AtomicLong preloadGeneration = new AtomicLong(1L);
    private final AtomicLong preloadOrderSeq = new AtomicLong(0L);
    private volatile PreloadTileListener preloadTileListener;

    /** Optional per-tile completion callback for admin preload/backfill jobs. */
    @FunctionalInterface
    public interface PreloadTileListener {
        void onPreloadTileFinished(String dimKey, TileCoord tile, PreloadOutcome outcome, int publishedColumns);
    }

    public enum PreloadOutcome {
        CONVERTED_DISK,
        GENERATED_TERRAIN,
        ALREADY_PUBLISHED,
        SKIPPED,
        CANCELLED
    }

    private volatile boolean closed;

    public OnDemandLodScheduler(Config config, PlatformBackend backend) {
        this(config, backend, DEFAULT_COOLDOWN_NANOS, DEFAULT_YIELD_POLL_MILLIS);
    }

    OnDemandLodScheduler(Config config, PlatformBackend backend, long cooldownNanos, long yieldPollMillis) {
        this.config = Objects.requireNonNull(config, "config");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.cooldownNanos = Math.max(0L, cooldownNanos);
        this.yieldPollMillis = Math.clamp(yieldPollMillis, 1L, 1_000L);
        this.maxCooldownEntries = Math.max(4096, config.maxPendingTiles() * 8);

        this.diskReadAffinity = new AtomicReference<>(initialAffinityResult(config.diskReadCpuCores()));
        this.lodEncodeAffinity = new AtomicReference<>(initialAffinityResult(config.lodGenerateCpuCores()));
        this.terrainGenAffinity = new AtomicReference<>(initialAffinityResult(config.terrainGenCpuCores()));

        ThreadFactory diskTf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-mctg-lod-disk-read",
                config.diskReadCpuCores(),
                Thread.NORM_PRIORITY - 1,
                true,
                res -> {
                    diskReadAffinity.set(res);
                    logAffinity("diskRead", res);
                });
        ThreadFactory encodeTf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-mctg-lod-encode",
                config.lodGenerateCpuCores(),
                Thread.NORM_PRIORITY - 1,
                true,
                res -> {
                    lodEncodeAffinity.set(res);
                    logAffinity("lodEncode", res);
                });
        ThreadFactory genTf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-mctg-lod-terraingen",
                config.terrainGenCpuCores(),
                Thread.MIN_PRIORITY + 1,
                true,
                res -> {
                    terrainGenAffinity.set(res);
                    logAffinity("terrainGen", res);
                });

        this.diskReadExecutor = newFixedPool(config.diskReadThreads(), diskTf);
        this.lodEncodeExecutor = newFixedPool(config.lodGenerateThreads(), encodeTf);
        this.terrainGenExecutor = newFixedPool(config.terrainGenThreads(), genTf);
        this.diskLane = new WorkerLane(this.diskReadExecutor, config.diskReadThreads(), this::processDiskTile);
        this.terrainGenLane = new WorkerLane(this.terrainGenExecutor, config.terrainGenThreads(), this::processTerrainGenTile);
    }

    private static ThreadPoolExecutor newFixedPool(int threads, ThreadFactory tf) {
        return new ThreadPoolExecutor(
                threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), tf);
    }

    private static CpuAffinityBinder.BindingResult initialAffinityResult(String spec) {
        int[] parsed = CpuAffinityBinder.parseCoreSpec(spec);
        String detail = parsed.length == 0 ? "unbound (auto)" : "pending first worker start";
        return new CpuAffinityBinder.BindingResult(false, parsed, new int[0], detail);
    }

    private static void logAffinity(String poolName, CpuAffinityBinder.BindingResult res) {
        if (res == null || res.requestedCores().length == 0) {
            return;
        }
        if (res.bound()) {
            LSSLogger.info("[vss-mctg] On-demand LOD " + poolName + " pool affinity: " + res.detail());
        } else {
            LSSLogger.warn("[vss-mctg] On-demand LOD " + poolName + " pool affinity fallback: " + res.detail());
        }
    }

    public Config config() {
        return config;
    }

    public Executor lodEncodeExecutor() {
        return lodEncodeExecutor;
    }

    public int effectiveOuterMaxDistance() {
        return Math.max(effectiveDiskMaxDistance(), effectiveGenMaxDistance());
    }

    private record ScoredTile(TileCoord tile, long distSq, int gtz, int gtx) {}

    private static final Comparator<ScoredTile> WORST_TILE_FIRST = (a, b) -> {
        int cmp = Long.compare(b.distSq(), a.distSq());
        if (cmp != 0) return cmp;
        cmp = Integer.compare(b.gtz(), a.gtz());
        if (cmp != 0) return cmp;
        return Integer.compare(b.gtx(), a.gtx());
    };

    private static final Comparator<ScoredTile> BEST_TILE_FIRST = WORST_TILE_FIRST.reversed();

    volatile int lastScanVisitedTilesForTest;

    /** Returns {@code true} if {@code (dimKey, tile)} is currently pending or in flight in any worker queue. */
    public boolean isTileQueuedOrInFlight(String dimKey, TileCoord tile) {
        if (dimKey == null || tile == null) {
            return false;
        }
        TileKey key = new TileKey(dimKey, tile);
        synchronized (queueLock) {
            return findTrackedLocked(key) != null;
        }
    }

    private Set<TileKey> snapshotTrackedKeys() {
        synchronized (queueLock) {
            int total = diskLane.pending.size() + diskLane.inFlight.size()
                    + terrainGenLane.pending.size() + terrainGenLane.inFlight.size();
            if (total == 0) {
                return Set.of();
            }
            Set<TileKey> snap = new HashSet<>(total * 2);
            snap.addAll(diskLane.pending.keySet());
            snap.addAll(diskLane.inFlight.keySet());
            snap.addAll(terrainGenLane.pending.keySet());
            snap.addAll(terrainGenLane.inFlight.keySet());
            return snap;
        }
    }

    /**
     * Collects up to {@code maxTiles} candidate {@link TileCoord}s around {@code (centerCx, centerCz)}
     * within {@code min(desiredRadiusChunks, effectiveOuterMaxDistance())}, scanning outward ring-by-ring
     * (skipping already queued/in-flight and cooling-down tiles) and stopping early as soon as the
     * minimum Euclidean distance of the next Chebyshev ring exceeds the {@code maxTiles}-th nearest hit.
     */
    public List<TileCoord> collectCandidateTilesAround(
            String dimKey,
            int centerCx,
            int centerCz,
            int desiredRadiusChunks,
            int maxTiles,
            Predicate<TileCoord> needsWorkFilter) {
        int radius = Math.min(Math.max(0, desiredRadiusChunks), effectiveOuterMaxDistance());
        if (closed || !config.enabled() || radius <= 0 || maxTiles <= 0 || dimKey == null) {
            lastScanVisitedTilesForTest = 0;
            return List.of();
        }
        long nowNanos = System.nanoTime();
        Set<TileKey> tracked = snapshotTrackedKeys();

        int centerGtx = centerCx >> 3;
        int centerGtz = centerCz >> 3;
        int minGtx = (centerCx - radius) >> 3;
        int maxGtx = (centerCx + radius) >> 3;
        int minGtz = (centerCz - radius) >> 3;
        int maxGtz = (centerCz + radius) >> 3;

        int maxRing = Math.max(
                Math.max(centerGtx - minGtx, maxGtx - centerGtx),
                Math.max(centerGtz - minGtz, maxGtz - centerGtz));

        PriorityQueue<ScoredTile> bestHeap = new PriorityQueue<>(Math.min(maxTiles, 128), WORST_TILE_FIRST);
        int visited = 0;

        for (int r = 0; r <= maxRing; r++) {
            if (r == 0) {
                if (centerGtx >= minGtx && centerGtx <= maxGtx
                        && centerGtz >= minGtz && centerGtz <= maxGtz) {
                    visited++;
                    tryAcceptSpiralTile(
                            dimKey, centerCx, centerCz, radius, maxTiles, nowNanos,
                            tracked, needsWorkFilter, bestHeap, centerGtx, centerGtz);
                }
                continue;
            }

            if (bestHeap.size() >= maxTiles) {
                long minRingDistSq = computeMinRingDistSq(r, centerGtx, centerGtz, centerCx, centerCz);
                if (minRingDistSq > bestHeap.peek().distSq()) {
                    break;
                }
            }

            int xLo = Math.max(minGtx, centerGtx - r);
            int xHi = Math.min(maxGtx, centerGtx + r);

            // Top edge: gtz = centerGtz - r
            int topZ = centerGtz - r;
            if (topZ >= minGtz && topZ <= maxGtz) {
                for (int gtx = xLo; gtx <= xHi; gtx++) {
                    visited++;
                    tryAcceptSpiralTile(
                            dimKey, centerCx, centerCz, radius, maxTiles, nowNanos,
                            tracked, needsWorkFilter, bestHeap, gtx, topZ);
                }
            }

            // Side edges (excluding top & bottom corners): gtz in [centerGtz - r + 1 .. centerGtz + r - 1]
            int zMidLo = Math.max(minGtz, centerGtz - r + 1);
            int zMidHi = Math.min(maxGtz, centerGtz + r - 1);
            int leftX = centerGtx - r;
            int rightX = centerGtx + r;
            boolean hasLeft = leftX >= minGtx && leftX <= maxGtx;
            boolean hasRight = rightX >= minGtx && rightX <= maxGtx;
            if (hasLeft || hasRight) {
                for (int gtz = zMidLo; gtz <= zMidHi; gtz++) {
                    if (hasLeft) {
                        visited++;
                        tryAcceptSpiralTile(
                                dimKey, centerCx, centerCz, radius, maxTiles, nowNanos,
                                tracked, needsWorkFilter, bestHeap, leftX, gtz);
                    }
                    if (hasRight) {
                        visited++;
                        tryAcceptSpiralTile(
                                dimKey, centerCx, centerCz, radius, maxTiles, nowNanos,
                                tracked, needsWorkFilter, bestHeap, rightX, gtz);
                    }
                }
            }

            // Bottom edge: gtz = centerGtz + r
            int botZ = centerGtz + r;
            if (botZ >= minGtz && botZ <= maxGtz) {
                for (int gtx = xLo; gtx <= xHi; gtx++) {
                    visited++;
                    tryAcceptSpiralTile(
                            dimKey, centerCx, centerCz, radius, maxTiles, nowNanos,
                            tracked, needsWorkFilter, bestHeap, gtx, botZ);
                }
            }
        }

        lastScanVisitedTilesForTest = visited;
        if (bestHeap.isEmpty()) {
            return List.of();
        }
        List<ScoredTile> ordered = new ArrayList<>(bestHeap);
        ordered.sort(BEST_TILE_FIRST);
        List<TileCoord> out = new ArrayList<>(ordered.size());
        for (ScoredTile st : ordered) {
            out.add(st.tile());
        }
        return out;
    }

    private static long computeMinRingDistSq(
            int r, int centerGtx, int centerGtz, int centerCx, int centerCz) {
        long dPosX = Math.abs((((long) centerGtx + r) << 3) + 4L - centerCx);
        long dNegX = Math.abs((((long) centerGtx - r) << 3) + 4L - centerCx);
        long dPosZ = Math.abs((((long) centerGtz + r) << 3) + 4L - centerCz);
        long dNegZ = Math.abs((((long) centerGtz - r) << 3) + 4L - centerCz);
        long minAxis = Math.min(Math.min(dPosX, dNegX), Math.min(dPosZ, dNegZ));
        return minAxis * minAxis;
    }

    private void tryAcceptSpiralTile(
            String dimKey,
            int centerCx,
            int centerCz,
            int radius,
            int maxTiles,
            long nowNanos,
            Set<TileKey> tracked,
            Predicate<TileCoord> needsWorkFilter,
            PriorityQueue<ScoredTile> bestHeap,
            int gtx,
            int gtz) {
        long dx = (((long) gtx) << 3) + 4L - centerCx;
        long dz = (((long) gtz) << 3) + 4L - centerCz;
        if (Math.max(Math.abs(dx), Math.abs(dz)) > radius) {
            return;
        }
        long distSq = dx * dx + dz * dz;
        if (bestHeap.size() >= maxTiles) {
            ScoredTile worst = bestHeap.peek();
            if (distSq > worst.distSq()
                    || (distSq == worst.distSq()
                            && (gtz > worst.gtz() || (gtz == worst.gtz() && gtx >= worst.gtx())))) {
                return;
            }
        }
        int mcaRx = gtx >> 2;
        int tx = gtx & 3;
        int mcaRz = gtz >> 2;
        int tz = gtz & 3;
        if (!TileCoord.isValid(mcaRx, mcaRz, tx, tz)) {
            return;
        }
        TileCoord tc = new TileCoord(mcaRx, mcaRz, tx, tz);
        TileKey key = new TileKey(dimKey, tc);
        if (!tracked.isEmpty() && tracked.contains(key)) {
            return;
        }
        if (isInCooldown(key, nowNanos)) {
            return;
        }
        if (needsWorkFilter != null && !needsWorkFilter.test(tc)) {
            return;
        }
        if (bestHeap.size() >= maxTiles) {
            bestHeap.poll();
        }
        bestHeap.offer(new ScoredTile(tc, distSq, gtz, gtx));
    }

    /**
     * Submits candidate tiles for {@code playerId} after enforcing server-authoritative proximity,
     * per-player rate limits, cooldowns, and cross-player deduplication.
     */
    public int submitPlayerTiles(
            UUID playerId,
            String dimKey,
            int playerAuthoritativeCx,
            int playerAuthoritativeCz,
            List<TileCoord> tiles) {
        if (closed || !config.enabled() || playerId == null || dimKey == null || dimKey.isBlank()
                || tiles == null || tiles.isEmpty()) {
            return 0;
        }
        int effectiveOuterMax = effectiveOuterMaxDistance();
        if (effectiveOuterMax <= 0) {
            return 0;
        }

        long nowNanos = System.nanoTime();
        activePlayers.put(playerId, new PlayerState(dimKey, playerAuthoritativeCx, playerAuthoritativeCz, nowNanos));
        RateBucket bucket = playerBuckets.computeIfAbsent(
                playerId, ignored -> new RateBucket(config.maxTilesPerPlayerPerSec(), nowNanos));

        int accepted = 0;
        boolean addedNewDiskTile = false;

        for (TileCoord tile : tiles) {
            if (closed) {
                break;
            }
            int centerCx = tile.centerChunkX();
            int centerCz = tile.centerChunkZ();
            long dx = Math.abs((long) centerCx - playerAuthoritativeCx);
            long dz = Math.abs((long) centerCz - playerAuthoritativeCz);
            if (Math.max(dx, dz) > effectiveOuterMax) {
                continue;
            }
            if (!safeIsPlayerNearTile(playerId, dimKey, centerCx, centerCz, effectiveOuterMax)) {
                continue;
            }

            TileKey key = new TileKey(dimKey, tile);
            if (isInCooldown(key, nowNanos)) {
                continue;
            }

            synchronized (queueLock) {
                if (closed) {
                    break;
                }
                TileTaskEntry existing = findTrackedLocked(key);
                if (existing != null) {
                    if (existing.requesters.add(playerId)) {
                        deduplicatedRequests.incrementAndGet();
                    }
                    accepted++;
                    continue;
                }
                if (diskLane.pending.size() + terrainGenLane.pending.size() >= config.maxPendingTiles()) {
                    long incomingDistSq = dx * dx + dz * dz;
                    LinkedHashMap<TileKey, TileTaskEntry> victimMap =
                            !diskLane.pending.isEmpty() ? diskLane.pending : terrainGenLane.pending;
                    TileKey farthestKey = null;
                    long farthestDistSq = -1L;
                    for (Map.Entry<TileKey, TileTaskEntry> e : victimMap.entrySet()) {
                        long dSq = nearestActiveRequesterDistSqLocked(e.getValue());
                        if (dSq > farthestDistSq) {
                            farthestDistSq = dSq;
                            farthestKey = e.getKey();
                        }
                    }
                    if (farthestKey == null || incomingDistSq >= farthestDistSq) {
                        continue;
                    }
                    if (!bucket.tryConsume(nowNanos, config.maxTilesPerPlayerPerSec())) {
                        rateLimitedTiles.incrementAndGet();
                        continue;
                    }
                    victimMap.remove(farthestKey);
                    cancelledTiles.incrementAndGet();
                } else if (!bucket.tryConsume(nowNanos, config.maxTilesPerPlayerPerSec())) {
                    rateLimitedTiles.incrementAndGet();
                    continue;
                }
                diskLane.pending.put(key, new TileTaskEntry(key, playerId));
                accepted++;
                addedNewDiskTile = true;
            }
        }

        if (addedNewDiskTile) {
            diskLane.ensureDispatched();
        }
        return accepted;
    }

    /** Registers or clears the listener notified whenever a preload-tagged tile finishes processing. */
    public void setPreloadTileListener(PreloadTileListener listener) {
        this.preloadTileListener = listener;
    }

    /**
     * Starts a fresh admin preload session generation (cancelling any leftover preload-only tiles
     * from a prior run without disturbing live player requests) and returns the new generation token.
     */
    public long beginPreloadSession() {
        long nextGen = preloadGeneration.incrementAndGet();
        preloadOrderSeq.set(0L);
        pruneStalePreloadEntries(nextGen);
        signalYieldWaiters();
        return nextGen;
    }

    /** Cancels all pending and in-flight preload-only tiles without affecting live player requests. */
    public int cancelPreloadTiles() {
        long nextGen = preloadGeneration.incrementAndGet();
        int removed = pruneStalePreloadEntries(nextGen);
        signalYieldWaiters();
        return removed;
    }

    /** Returns the number of currently pending + in-flight tiles tagged with the active preload session. */
    public int activePreloadTileCount(long sessionGeneration) {
        if (sessionGeneration <= 0L || sessionGeneration != preloadGeneration.get()) {
            return 0;
        }
        synchronized (queueLock) {
            int count = 0;
            count += countPreloadEntriesLocked(diskLane.pending, sessionGeneration);
            count += countPreloadEntriesLocked(diskLane.inFlight, sessionGeneration);
            count += countPreloadEntriesLocked(terrainGenLane.pending, sessionGeneration);
            count += countPreloadEntriesLocked(terrainGenLane.inFlight, sessionGeneration);
            return count;
        }
    }

    /**
     * Submits server-wide admin preload tiles (for {@code backfill} or {@code pregen}) without
     * requiring any nearby player and without per-player rate limiting. Online player tiles always
     * retain strict scheduling priority and can evict preload-only entries if the queue fills.
     *
     * @param sessionGeneration generation token returned by {@link #beginPreloadSession()}
     * @param dimKey            normalized dimension key
     * @param tiles             ordered batch of tiles to enqueue
     * @param allowTerrainGen   {@code false} for disk-only backfill, {@code true} for pregen
     * @param maxTotalPending   soft cap on total pending tiles so live player traffic always has headroom
     * @return number of tiles accepted or merged into the active preload session
     */
    public int submitPreloadTiles(
            long sessionGeneration,
            String dimKey,
            List<TileCoord> tiles,
            boolean allowTerrainGen,
            int maxTotalPending) {
        if (closed || !config.enabled() || sessionGeneration <= 0L
                || sessionGeneration != preloadGeneration.get()
                || dimKey == null || dimKey.isBlank()
                || tiles == null || tiles.isEmpty()) {
            return 0;
        }
        if (!config.diskConvertEnabled() && !(allowTerrainGen && config.terrainGenEnabled())) {
            return 0;
        }
        int effectiveCap = Math.min(config.maxPendingTiles(), Math.max(1, maxTotalPending));
        int accepted = 0;
        boolean addedNewDiskTile = false;

        synchronized (queueLock) {
            if (closed || sessionGeneration != preloadGeneration.get()) {
                return 0;
            }
            for (TileCoord tile : tiles) {
                if (tile == null) {
                    continue;
                }
                TileKey key = new TileKey(dimKey, tile);
                TileTaskEntry existing = findTrackedLocked(key);
                if (existing != null) {
                    if (existing.preloadGeneration != sessionGeneration) {
                        existing.preloadGeneration = sessionGeneration;
                        existing.preloadAllowTerrainGen = allowTerrainGen;
                        existing.preloadOrder = preloadOrderSeq.incrementAndGet();
                        accepted++;
                    } else if (allowTerrainGen && !existing.preloadAllowTerrainGen) {
                        existing.preloadAllowTerrainGen = true;
                    }
                    continue;
                }
                if (diskLane.pending.size() + terrainGenLane.pending.size() >= effectiveCap) {
                    break;
                }
                long order = preloadOrderSeq.incrementAndGet();
                diskLane.pending.put(key, new TileTaskEntry(key, sessionGeneration, allowTerrainGen, order));
                accepted++;
                addedNewDiskTile = true;
            }
        }

        if (addedNewDiskTile) {
            diskLane.ensureDispatched();
        }
        return accepted;
    }

    private int pruneStalePreloadEntries(long currentGen) {
        int removed = 0;
        synchronized (queueLock) {
            removed += pruneStalePreloadFromMapLocked(diskLane.pending, currentGen);
            removed += pruneStalePreloadFromMapLocked(terrainGenLane.pending, currentGen);
        }
        return removed;
    }

    private int pruneStalePreloadFromMapLocked(LinkedHashMap<TileKey, TileTaskEntry> pending, long currentGen) {
        int removed = 0;
        Iterator<Map.Entry<TileKey, TileTaskEntry>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            TileTaskEntry entry = it.next().getValue();
            if (entry.preloadGeneration != 0L && entry.preloadGeneration != currentGen) {
                entry.preloadGeneration = 0L;
                entry.preloadAllowTerrainGen = false;
                if (entry.requesters.isEmpty()) {
                    it.remove();
                    cancelledTiles.incrementAndGet();
                    removed++;
                }
            }
        }
        return removed;
    }

    private static int countPreloadEntriesLocked(LinkedHashMap<TileKey, TileTaskEntry> map, long sessionGen) {
        int count = 0;
        for (TileTaskEntry e : map.values()) {
            if (e.preloadGeneration == sessionGen) {
                count++;
            }
        }
        return count;
    }

    private boolean isPreloadActive(TileTaskEntry entry) {
        long gen = entry.preloadGeneration;
        return gen != 0L && gen == preloadGeneration.get();
    }

    private void notifyPreloadFinished(TileTaskEntry entry, PreloadOutcome outcome, int publishedCols) {
        PreloadTileListener listener = this.preloadTileListener;
        if (listener == null || entry.preloadGeneration == 0L) {
            return;
        }
        try {
            listener.onPreloadTileFinished(entry.key.dimKey(), entry.key.tile(), outcome, publishedCols);
        } catch (Throwable ignored) {
        }
    }

    public void updatePlayerPosition(UUID playerId, String dimKey, int chunkX, int chunkZ) {
        if (closed || playerId == null || dimKey == null || dimKey.isBlank()) return;
        activePlayers.put(playerId, new PlayerState(dimKey, chunkX, chunkZ, System.nanoTime()));
    }

    public void removePlayer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        activePlayers.remove(playerId);
        playerBuckets.remove(playerId);
        boolean cancelledAny = false;
        synchronized (queueLock) {
            cancelledAny |= prunePlayerFromPendingLocked(diskLane.pending, playerId);
            cancelledAny |= prunePlayerFromPendingLocked(terrainGenLane.pending, playerId);
            for (TileTaskEntry e : diskLane.inFlight.values()) {
                e.requesters.remove(playerId);
            }
            for (TileTaskEntry e : terrainGenLane.inFlight.values()) {
                if (e.requesters.remove(playerId) && e.requesters.isEmpty() && !isPreloadActive(e)) {
                    cancelledAny = true;
                }
            }
        }
        if (cancelledAny) {
            signalYieldWaiters();
        }
    }

    public void invalidateChunk(String dimKey, int chunkX, int chunkZ) {
        if (dimKey != null && Math.abs((long) (chunkX >> 5)) <= CdnUrlSchema.MAX_ABS_MCA_REGION
                && Math.abs((long) (chunkZ >> 5)) <= CdnUrlSchema.MAX_ABS_MCA_REGION) {
            cooldownUntilNanos.remove(new TileKey(dimKey, TileCoord.fromChunk(chunkX, chunkZ)));
        }
    }

    public boolean pauseWhileYielding(BooleanSupplier cancelled) {
        for (int iter = 0; iter < MAX_YIELD_ITERATIONS; iter++) {
            if (closed || Thread.currentThread().isInterrupted()
                    || (cancelled != null && cancelled.getAsBoolean())) {
                return false;
            }
            if (!checkAndRecordYield()) {
                return true;
            }
            if (!sleepYieldInterval()) {
                return false;
            }
        }
        return false;
    }

    public StatusSnapshot status() {
        int pendDisk;
        int flightDisk;
        int pendGen;
        int flightGen;
        synchronized (queueLock) {
            pendDisk = diskLane.pending.size();
            flightDisk = diskLane.inFlight.size();
            pendGen = terrainGenLane.pending.size();
            flightGen = terrainGenLane.inFlight.size();
        }
        return new StatusSnapshot(
                config.enabled(),
                pendDisk,
                flightDisk,
                pendGen,
                flightGen,
                completedDiskTiles.get(),
                completedDiskColumns.get(),
                completedGenTiles.get(),
                completedGenColumns.get(),
                alreadyPublishedTiles.get(),
                skippedTiles.get(),
                cancelledTiles.get(),
                rateLimitedTiles.get(),
                deduplicatedRequests.get(),
                nativeYieldPauses.get(),
                msptYieldPauses.get(),
                diskReadAffinity.get(),
                lodEncodeAffinity.get(),
                terrainGenAffinity.get());
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        preloadGeneration.incrementAndGet();
        synchronized (queueLock) {
            cancelledTiles.addAndGet(diskLane.pending.size() + terrainGenLane.pending.size());
            diskLane.pending.clear();
            terrainGenLane.pending.clear();
        }
        activePlayers.clear();
        playerBuckets.clear();
        signalYieldWaiters();

        shutdownPoolGracefully(diskReadExecutor);
        shutdownPoolGracefully(terrainGenExecutor);
        shutdownPoolGracefully(lodEncodeExecutor);
    }

    private void shutdownPoolGracefully(ThreadPoolExecutor pool) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(2L, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                pool.awaitTermination(2L, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ie) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private int effectiveDiskMaxDistance() {
        return config.diskConvertEnabled()
                ? Math.min(config.diskConvertMaxDistanceChunks(), config.maxClientRequestedDistanceChunks())
                : 0;
    }

    private int effectiveGenMaxDistance() {
        return config.terrainGenEnabled()
                ? Math.min(config.terrainGenMaxDistanceChunks(), config.maxClientRequestedDistanceChunks())
                : 0;
    }

    private TileTaskEntry findTrackedLocked(TileKey key) {
        TileTaskEntry e = diskLane.pending.get(key);
        if (e != null) return e;
        e = diskLane.inFlight.get(key);
        if (e != null) return e;
        e = terrainGenLane.pending.get(key);
        if (e != null) return e;
        return terrainGenLane.inFlight.get(key);
    }

    private boolean prunePlayerFromPendingLocked(LinkedHashMap<TileKey, TileTaskEntry> pending, UUID playerId) {
        boolean removedAny = false;
        Iterator<Map.Entry<TileKey, TileTaskEntry>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            TileTaskEntry entry = it.next().getValue();
            if (entry.requesters.remove(playerId) && entry.requesters.isEmpty() && !isPreloadActive(entry)) {
                it.remove();
                cancelledTiles.incrementAndGet();
                removedAny = true;
            }
        }
        return removedAny;
    }

    private boolean hasActiveOuterDemand(TileTaskEntry entry, int outerMax) {
        return isPreloadActive(entry) || (outerMax > 0 && hasActiveRequesterNear(entry, outerMax));
    }

    private boolean hasActiveDiskDemand(TileTaskEntry entry, int diskMax) {
        return isPreloadActive(entry) || (diskMax > 0 && hasActiveRequesterNear(entry, diskMax));
    }

    private boolean hasActiveGenDemand(TileTaskEntry entry, int genMax) {
        return (isPreloadActive(entry) && entry.preloadAllowTerrainGen)
                || (genMax > 0 && hasActiveRequesterNear(entry, genMax));
    }

    private boolean isPreloadOnly(TileTaskEntry entry) {
        synchronized (queueLock) {
            return isPreloadActive(entry) && entry.requesters.isEmpty();
        }
    }

    private void processDiskTile(TileTaskEntry entry) {
        String dimKey = entry.key.dimKey();
        TileCoord tile = entry.key.tile();
        boolean handedOffToGen = false;
        try {
            int outerMax = effectiveOuterMaxDistance();
            if (closed || !hasActiveOuterDemand(entry, outerMax)) {
                cancelledTiles.incrementAndGet();
                notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                return;
            }

            PlatformBackend.TileProbeResult probe = backend.probeTile(dimKey, tile);
            if (probe == null) {
                probe = PlatformBackend.TileProbeResult.SKIP;
            }
            switch (probe) {
                case ALREADY_PUBLISHED -> {
                    alreadyPublishedTiles.incrementAndGet();
                    recordCooldown(entry.key);
                    notifyPreloadFinished(entry, PreloadOutcome.ALREADY_PUBLISHED, 0);
                }
                case SKIP -> {
                    skippedTiles.incrementAndGet();
                    recordCooldown(entry.key);
                    notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
                }
                case EXISTS_ON_DISK -> {
                    int diskMax = effectiveDiskMaxDistance();
                    if (!config.diskConvertEnabled() || !hasActiveDiskDemand(entry, diskMax)) {
                        cancelledTiles.incrementAndGet();
                        notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                        return;
                    }
                    BooleanSupplier cancelled = () -> closed || !hasActiveDiskDemand(entry, diskMax);
                    if (isPreloadOnly(entry) && (!pauseWhileYielding(cancelled) || cancelled.getAsBoolean())) {
                        cancelledTiles.incrementAndGet();
                        notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                        return;
                    }
                    int publishedCols = Math.max(0, backend.convertTileFromDisk(dimKey, tile, lodEncodeExecutor, cancelled));
                    if (publishedCols > 0) {
                        completedDiskTiles.incrementAndGet();
                        completedDiskColumns.addAndGet(publishedCols);
                        recordCooldown(entry.key);
                        notifyPreloadFinished(entry, PreloadOutcome.CONVERTED_DISK, publishedCols);
                    } else if (cancelled.getAsBoolean()) {
                        cancelledTiles.incrementAndGet();
                        notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                    } else {
                        skippedTiles.incrementAndGet();
                        recordCooldown(entry.key);
                        notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
                    }
                }
                case NEEDS_GENERATION -> {
                    int genMax = effectiveGenMaxDistance();
                    if (!config.terrainGenEnabled()) {
                        skippedTiles.incrementAndGet();
                        recordCooldown(entry.key);
                        notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
                        return;
                    }
                    if (!hasActiveGenDemand(entry, genMax)) {
                        skippedTiles.incrementAndGet();
                        notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
                        return;
                    }
                    synchronized (queueLock) {
                        diskLane.inFlight.remove(entry.key);
                        boolean hasDemand = !entry.requesters.isEmpty()
                                || (isPreloadActive(entry) && entry.preloadAllowTerrainGen);
                        if (!closed && hasDemand
                                && terrainGenLane.pending.size() < config.maxPendingTiles()) {
                            terrainGenLane.pending.put(entry.key, entry);
                            handedOffToGen = true;
                        } else {
                            cancelledTiles.incrementAndGet();
                        }
                    }
                    if (handedOffToGen) {
                        terrainGenLane.ensureDispatched();
                    } else {
                        notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                    }
                }
            }
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] On-demand disk probe/convert failed for " + dimKey + " " + tile
                    + ": " + t.getMessage());
            skippedTiles.incrementAndGet();
            recordCooldown(entry.key);
            notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
        } finally {
            if (!handedOffToGen) {
                synchronized (queueLock) {
                    diskLane.inFlight.remove(entry.key);
                }
            }
        }
    }

    private void processTerrainGenTile(TileTaskEntry entry) {
        String dimKey = entry.key.dimKey();
        TileCoord tile = entry.key.tile();
        try {
            int genMax = effectiveGenMaxDistance();
            if (closed || !config.terrainGenEnabled() || !hasActiveGenDemand(entry, genMax)) {
                cancelledTiles.incrementAndGet();
                notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                return;
            }
            BooleanSupplier cancelled = () -> closed || !hasActiveGenDemand(entry, genMax);
            if (!pauseWhileYielding(cancelled) || cancelled.getAsBoolean()) {
                cancelledTiles.incrementAndGet();
                notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
                return;
            }

            BooleanSupplier shouldYield = this::checkAndRecordYield;
            int publishedCols = Math.max(0, backend.generateTileTerrain(
                    dimKey, tile, config.terrainGenMode(), lodEncodeExecutor, shouldYield, cancelled));
            if (publishedCols > 0) {
                completedGenTiles.incrementAndGet();
                completedGenColumns.addAndGet(publishedCols);
                recordCooldown(entry.key);
                notifyPreloadFinished(entry, PreloadOutcome.GENERATED_TERRAIN, publishedCols);
            } else if (cancelled.getAsBoolean()) {
                cancelledTiles.incrementAndGet();
                notifyPreloadFinished(entry, PreloadOutcome.CANCELLED, 0);
            } else {
                skippedTiles.incrementAndGet();
                recordCooldown(entry.key);
                notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
            }
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] On-demand terrain generation failed for " + dimKey + " " + tile
                    + ": " + t.getMessage());
            skippedTiles.incrementAndGet();
            recordCooldown(entry.key);
            notifyPreloadFinished(entry, PreloadOutcome.SKIPPED, 0);
        } finally {
            synchronized (queueLock) {
                terrainGenLane.inFlight.remove(entry.key);
            }
        }
    }

    private boolean checkAndRecordYield() {
        boolean nativeBusy = false;
        boolean msptHigh = false;
        if (config.prioritizeNativeGen()) {
            try {
                nativeBusy = backend.activeNativeGenerationCount() > 0;
            } catch (Throwable ignored) {
            }
        }
        try {
            double mspt = backend.currentServerMspt();
            msptHigh = Double.isFinite(mspt) && mspt > config.pauseAboveMspt();
        } catch (Throwable ignored) {
        }
        if (nativeBusy) {
            nativeYieldPauses.incrementAndGet();
        }
        if (msptHigh) {
            msptYieldPauses.incrementAndGet();
        }
        return nativeBusy || msptHigh;
    }

    private boolean sleepYieldInterval() {
        yieldLock.lock();
        try {
            if (closed) {
                return false;
            }
            yieldWake.await(yieldPollMillis, TimeUnit.MILLISECONDS);
            return !closed;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            yieldLock.unlock();
        }
    }

    private void signalYieldWaiters() {
        yieldLock.lock();
        try {
            yieldWake.signalAll();
        } finally {
            yieldLock.unlock();
        }
    }

    private TileTaskEntry pollNearestPendingLocked(LinkedHashMap<TileKey, TileTaskEntry> pending) {
        if (pending.isEmpty()) {
            return null;
        }
        TileKey bestKey = null;
        TileTaskEntry bestEntry = null;
        long bestDistSq = Long.MAX_VALUE;

        Iterator<Map.Entry<TileKey, TileTaskEntry>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<TileKey, TileTaskEntry> mapEntry = it.next();
            TileTaskEntry candidate = mapEntry.getValue();
            long distSq = nearestActiveRequesterDistSqLocked(candidate);
            if (distSq == Long.MAX_VALUE) {
                it.remove();
                cancelledTiles.incrementAndGet();
                continue;
            }
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestKey = mapEntry.getKey();
                bestEntry = candidate;
            }
        }
        if (bestKey != null) {
            pending.remove(bestKey);
        }
        return bestEntry;
    }

    private long nearestActiveRequesterDistSqLocked(TileTaskEntry entry) {
        int centerCx = entry.key.tile().centerChunkX();
        int centerCz = entry.key.tile().centerChunkZ();
        String dimKey = entry.key.dimKey();
        long best = Long.MAX_VALUE;
        Iterator<UUID> it = entry.requesters.iterator();
        while (it.hasNext()) {
            UUID pid = it.next();
            PlayerState ps = activePlayers.get(pid);
            if (ps == null || !dimKey.equals(ps.dimKey())) {
                it.remove();
                continue;
            }
            long dx = (long) centerCx - ps.chunkX();
            long dz = (long) centerCz - ps.chunkZ();
            long dSq = dx * dx + dz * dz;
            if (dSq < best) {
                best = dSq;
            }
        }
        if (best == Long.MAX_VALUE && isPreloadActive(entry)) {
            // Strictly lower priority than any live player tile; FIFO order within preload.
            long order = Math.max(0L, Math.min(entry.preloadOrder, (Long.MAX_VALUE - PRELOAD_PRIORITY_BASE) - 1L));
            return PRELOAD_PRIORITY_BASE + order;
        }
        return best;
    }

    private boolean hasActiveRequesterNear(TileTaskEntry entry, int maxDistanceChunks) {
        if (maxDistanceChunks <= 0) {
            return false;
        }
        List<UUID> snapshot;
        String dimKey = entry.key.dimKey();
        synchronized (queueLock) {
            if (entry.requesters.isEmpty()) {
                return false;
            }
            snapshot = new ArrayList<>(entry.requesters.size());
            Iterator<UUID> it = entry.requesters.iterator();
            while (it.hasNext()) {
                UUID pid = it.next();
                PlayerState ps = activePlayers.get(pid);
                if (ps == null || !dimKey.equals(ps.dimKey())) {
                    it.remove();
                } else {
                    snapshot.add(pid);
                }
            }
        }
        if (snapshot.isEmpty()) {
            return false;
        }
        int centerCx = entry.key.tile().centerChunkX();
        int centerCz = entry.key.tile().centerChunkZ();
        for (UUID pid : snapshot) {
            if (safeIsPlayerNearTile(pid, dimKey, centerCx, centerCz, maxDistanceChunks)) {
                return true;
            }
        }
        return false;
    }

    private boolean safeIsPlayerNearTile(UUID playerId, String dimKey, int centerCx, int centerCz, int maxDist) {
        try {
            return backend.isPlayerNearTile(playerId, dimKey, centerCx, centerCz, maxDist);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isInCooldown(TileKey key, long nowNanos) {
        if (cooldownNanos <= 0L) {
            return false;
        }
        Long until = cooldownUntilNanos.get(key);
        if (until == null) {
            return false;
        }
        if ((until - nowNanos) > 0L) {
            return true;
        }
        cooldownUntilNanos.remove(key, until);
        return false;
    }

    private void recordCooldown(TileKey key) {
        if (cooldownNanos <= 0L) {
            return;
        }
        long now = System.nanoTime();
        if (cooldownUntilNanos.size() >= maxCooldownEntries) {
            pruneCooldownMap(now);
        }
        cooldownUntilNanos.put(key, now + cooldownNanos);
    }

    private void pruneCooldownMap(long nowNanos) {
        cooldownUntilNanos.entrySet().removeIf(e -> (nowNanos - e.getValue()) >= 0L);
        if (cooldownUntilNanos.size() >= maxCooldownEntries) {
            int toDrop = cooldownUntilNanos.size() - (maxCooldownEntries / 2);
            Iterator<TileKey> it = cooldownUntilNanos.keySet().iterator();
            while (toDrop > 0 && it.hasNext()) {
                it.next();
                it.remove();
                toDrop--;
            }
        }
    }
}
