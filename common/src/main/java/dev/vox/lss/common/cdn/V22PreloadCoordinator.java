package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-Java, platform-agnostic coordinator for admin-triggered v22 CDN LOD preloading
 * ({@code backfill} of existing {@code .mca} regions and outward-spiral {@code pregen} within a
 * chunk radius), shared by NeoForge and Paper/Folia sub-servers.
 *
 * <p>All filesystem enumeration, 4 KiB {@code .mca} header inspection, and tile batch submission
 * run off the server main thread on a single low-priority daemon worker, feeding bounded waves
 * into {@link OnDemandLodScheduler} so live players always retain scheduling priority and memory
 * usage remains O(1) regardless of world size or pregen radius.
 */
public final class V22PreloadCoordinator implements AutoCloseable {
    public static final int MAX_PREGEN_RADIUS_CHUNKS = 2048;
    private static final int DEFAULT_BATCH_SIZE = 32;
    private static final long DEFAULT_POLL_MILLIS = 50L;
    private static final Pattern MCA_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

    public enum State {
        IDLE,
        RUNNING,
        COMPLETED,
        STOPPED,
        FAILED
    }

    public enum Mode {
        NONE,
        BACKFILL,
        PREGEN
    }

    /** Immutable descriptor for a loaded server dimension targeted by backfill or pregen. */
    public record DimensionTarget(String dimKey, Path regionDir, int spawnChunkX, int spawnChunkZ) {
        public DimensionTarget {
            Objects.requireNonNull(dimKey, "dimKey");
            if (dimKey.isBlank()) {
                throw new IllegalArgumentException("dimKey must not be blank");
            }
        }
    }

    /** Result of attempting to start a backfill or pregen job. */
    public record StartResult(boolean started, String message) {}

    /** Point-in-time status snapshot suitable for {@code /vsslod mctg <backfill|pregen> status}. */
    public record StatusSnapshot(
            State state,
            Mode mode,
            String scopeLabel,
            boolean terrainGenRequested,
            long scannedTiles,
            long alreadyPublishedSkipped,
            long submittedTiles,
            int activeQueuedOrInFlightTiles,
            long convertedDiskTiles,
            long convertedDiskColumns,
            long generatedTerrainTiles,
            long generatedTerrainColumns,
            long skippedTiles,
            long cancelledTiles,
            double elapsedSeconds,
            double tilesPerSecond,
            String failureMessage
    ) {
        public String formatDetailed() {
            if (state == State.IDLE) {
                return "v22 preload: idle (use 'mctg backfill start [all|<dim>]' or 'mctg pregen start <radiusChunks> [centerCx centerCz]')";
            }
            StringBuilder sb = new StringBuilder(192);
            sb.append("v22 preload [").append(mode.name().toLowerCase(Locale.ROOT))
                    .append("]: state=").append(state.name().toLowerCase(Locale.ROOT))
                    .append(", scope=").append(scopeLabel);
            if (mode == Mode.PREGEN) {
                sb.append(", terrainGen=").append(terrainGenRequested ? "on" : "disk-only");
            }
            sb.append(", scanned=").append(scannedTiles).append("t")
                    .append(", alreadyPub=").append(alreadyPublishedSkipped).append("t")
                    .append(", submitted=").append(submittedTiles).append("t")
                    .append(", activeQ=").append(activeQueuedOrInFlightTiles).append("t")
                    .append(", disk=").append(convertedDiskTiles).append("t(").append(convertedDiskColumns).append("c)")
                    .append(", gen=").append(generatedTerrainTiles).append("t(").append(generatedTerrainColumns).append("c)")
                    .append(", skipped=").append(skippedTiles).append("t")
                    .append(", elapsed=").append(String.format(Locale.ROOT, "%.1fs", elapsedSeconds))
                    .append(", rate=").append(String.format(Locale.ROOT, "%.2f t/s", tilesPerSecond));
            if (failureMessage != null && !failureMessage.isBlank()) {
                sb.append(", error=").append(failureMessage);
            }
            return sb.toString();
        }

        public String formatCompact() {
            if (state == State.IDLE) {
                return "preload=idle";
            }
            return "preload={" + mode.name().toLowerCase(Locale.ROOT)
                    + ":" + state.name().toLowerCase(Locale.ROOT)
                    + ", scope=" + scopeLabel
                    + ", disk=" + convertedDiskTiles + "t(" + convertedDiskColumns + "c)"
                    + ", gen=" + generatedTerrainTiles + "t(" + generatedTerrainColumns + "c)"
                    + ", activeQ=" + activeQueuedOrInFlightTiles
                    + ", rate=" + String.format(Locale.ROOT, "%.2ft/s", tilesPerSecond) + "}";
        }
    }

    private record McaRegionCoord(int rx, int rz, Path path, long distSqFromSpawn) {}

    private static final class JobCounters {
        final Mode mode;
        final String scopeLabel;
        final boolean terrainGenRequested;
        final long sessionGen;
        final long startNanos;
        volatile long endNanos = 0L;
        final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        final AtomicReference<String> failureMessage = new AtomicReference<>(null);

        final AtomicLong scannedTiles = new AtomicLong();
        final AtomicLong alreadyPublishedSkipped = new AtomicLong();
        final AtomicLong submittedTiles = new AtomicLong();
        final AtomicLong convertedDiskTiles = new AtomicLong();
        final AtomicLong convertedDiskColumns = new AtomicLong();
        final AtomicLong generatedTerrainTiles = new AtomicLong();
        final AtomicLong generatedTerrainColumns = new AtomicLong();
        final AtomicLong skippedTiles = new AtomicLong();
        final AtomicLong cancelledTiles = new AtomicLong();

        JobCounters(Mode mode, String scopeLabel, boolean terrainGenRequested, long sessionGen) {
            this.mode = mode;
            this.scopeLabel = scopeLabel;
            this.terrainGenRequested = terrainGenRequested;
            this.sessionGen = sessionGen;
            this.startNanos = System.nanoTime();
        }

        void finish(State terminalState, String error) {
            if (error != null) {
                failureMessage.set(error);
            }
            endNanos = System.nanoTime();
            state.set(terminalState);
        }
    }

    private final OnDemandLodScheduler scheduler;
    private final BiPredicate<String, OnDemandLodScheduler.TileCoord> alreadyPublishedPredicate;
    private final BooleanSupplier storageWriteHaltedSupplier;
    private final int batchSize;
    private final long pollMillis;
    private final ExecutorService worker;

    private final Object jobLock = new Object();
    private final Object wakeMonitor = new Object();
    private volatile JobCounters currentJob;
    private volatile boolean closed;

    public V22PreloadCoordinator(
            OnDemandLodScheduler scheduler,
            BiPredicate<String, OnDemandLodScheduler.TileCoord> alreadyPublishedPredicate,
            BooleanSupplier storageWriteHaltedSupplier) {
        this(scheduler, alreadyPublishedPredicate, storageWriteHaltedSupplier, DEFAULT_BATCH_SIZE, DEFAULT_POLL_MILLIS);
    }

    V22PreloadCoordinator(
            OnDemandLodScheduler scheduler,
            BiPredicate<String, OnDemandLodScheduler.TileCoord> alreadyPublishedPredicate,
            BooleanSupplier storageWriteHaltedSupplier,
            int batchSize,
            long pollMillis) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.alreadyPublishedPredicate = alreadyPublishedPredicate == null ? (d, t) -> false : alreadyPublishedPredicate;
        this.storageWriteHaltedSupplier = storageWriteHaltedSupplier == null ? () -> false : storageWriteHaltedSupplier;
        this.batchSize = Math.clamp(batchSize, 1, 256);
        this.pollMillis = Math.clamp(pollMillis, 1L, 1_000L);
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vss-mctg-v22-preload");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        this.scheduler.setPreloadTileListener(this::onTileFinished);
    }

    private void onTileFinished(
            String dimKey,
            OnDemandLodScheduler.TileCoord tile,
            OnDemandLodScheduler.PreloadOutcome outcome,
            int publishedColumns) {
        JobCounters job = this.currentJob;
        if (job == null || job.state.get() != State.RUNNING) {
            return;
        }
        switch (outcome) {
            case CONVERTED_DISK -> {
                job.convertedDiskTiles.incrementAndGet();
                job.convertedDiskColumns.addAndGet(Math.max(0, publishedColumns));
            }
            case GENERATED_TERRAIN -> {
                job.generatedTerrainTiles.incrementAndGet();
                job.generatedTerrainColumns.addAndGet(Math.max(0, publishedColumns));
            }
            case ALREADY_PUBLISHED -> job.alreadyPublishedSkipped.incrementAndGet();
            case SKIPPED -> job.skippedTiles.incrementAndGet();
            case CANCELLED -> job.cancelledTiles.incrementAndGet();
        }
    }

    public boolean isRunning() {
        JobCounters job = this.currentJob;
        return job != null && job.state.get() == State.RUNNING;
    }

    /**
     * Starts an asynchronous disk-only backfill of all existing {@code .mca} region files across
     * {@code targets} into the v22 CDN region store (zero terrain generation).
     */
    public StartResult startBackfill(List<DimensionTarget> targets) {
        if (closed) {
            return new StartResult(false, "v22 preload coordinator is closed.");
        }
        if (!scheduler.config().enabled()) {
            return new StartResult(false, "v22 on-demand LOD pipeline is disabled in config (on_demand_lod_enabled: false).");
        }
        if (!scheduler.config().diskConvertEnabled()) {
            return new StartResult(false, "v22 disk conversion is disabled in config (disk_convert_enabled: false).");
        }
        if (storageWriteHaltedSupplier.getAsBoolean()) {
            return new StartResult(false, "v22 LOD publishing is currently halted due to storage error; run 'mctg resume' first.");
        }
        if (targets == null || targets.isEmpty()) {
            return new StartResult(false, "No loaded dimensions matched the backfill target.");
        }
        List<DimensionTarget> copy = List.copyOf(targets);
        String scope = copy.size() == 1
                ? copy.get(0).dimKey()
                : "all(" + copy.size() + " dims)";

        JobCounters job;
        synchronized (jobLock) {
            if (isRunning()) {
                return new StartResult(false,
                        "A v22 preload job is already running (" + formatSummaryBrief(currentJob)
                                + "). Run 'mctg backfill stop' or 'mctg pregen stop' first.");
            }
            long sessionGen = scheduler.beginPreloadSession();
            job = new JobCounters(Mode.BACKFILL, scope, false, sessionGen);
            this.currentJob = job;
        }

        try {
            worker.execute(() -> runBackfillJob(job, copy));
        } catch (RuntimeException rejected) {
            job.finish(State.FAILED, "preload worker unavailable");
            return new StartResult(false, "Failed to schedule backfill worker: " + rejected.getMessage());
        }
        LSSLogger.info("[vss-mctg] Started v22 CDN backfill: scope=" + scope);
        return new StartResult(true,
                "Started v22 CDN backfill for " + scope
                        + " (disk-only .mca -> .v22r conversion; yields automatically to live players & MSPT).");
    }

    /**
     * Starts an asynchronous outward-spiral pregen around {@code (centerChunkX, centerChunkZ)}
     * up to {@code radiusChunks}, converting existing {@code .mca} regions and (when
     * {@code terrain_gen_enabled: true}) offscreen-generating missing terrain.
     */
    public StartResult startPregen(
            DimensionTarget target,
            int centerChunkX,
            int centerChunkZ,
            int radiusChunks) {
        if (closed) {
            return new StartResult(false, "v22 preload coordinator is closed.");
        }
        if (!scheduler.config().enabled()) {
            return new StartResult(false, "v22 on-demand LOD pipeline is disabled in config (on_demand_lod_enabled: false).");
        }
        boolean allowGen = scheduler.config().terrainGenEnabled();
        if (!scheduler.config().diskConvertEnabled() && !allowGen) {
            return new StartResult(false, "Both disk_convert_enabled and terrain_gen_enabled are false in config.");
        }
        if (storageWriteHaltedSupplier.getAsBoolean()) {
            return new StartResult(false, "v22 LOD publishing is currently halted due to storage error; run 'mctg resume' first.");
        }
        if (target == null) {
            return new StartResult(false, "Target dimension is not loaded.");
        }
        int clampedRadius = Math.clamp(radiusChunks, 1, MAX_PREGEN_RADIUS_CHUNKS);
        String scope = target.dimKey() + " center=(" + centerChunkX + "," + centerChunkZ + ") r=" + clampedRadius + "c";

        JobCounters job;
        synchronized (jobLock) {
            if (isRunning()) {
                return new StartResult(false,
                        "A v22 preload job is already running (" + formatSummaryBrief(currentJob)
                                + "). Run 'mctg pregen stop' or 'mctg backfill stop' first.");
            }
            long sessionGen = scheduler.beginPreloadSession();
            job = new JobCounters(Mode.PREGEN, scope, allowGen, sessionGen);
            this.currentJob = job;
        }

        try {
            worker.execute(() -> runPregenJob(job, target, centerChunkX, centerChunkZ, clampedRadius, allowGen));
        } catch (RuntimeException rejected) {
            job.finish(State.FAILED, "preload worker unavailable");
            return new StartResult(false, "Failed to schedule pregen worker: " + rejected.getMessage());
        }
        String modeNote = allowGen
                ? "disk conversion + offscreen terrain gen (" + scheduler.config().terrainGenMode() + ")"
                : "disk-only (.mca conversion; terrain_gen_enabled=false in config)";
        LSSLogger.info("[vss-mctg] Started v22 CDN pregen: scope=" + scope + ", mode=" + modeNote);
        return new StartResult(true,
                "Started v22 CDN pregen for " + scope + " (" + modeNote
                        + "; yields automatically to live players, native worldgen & MSPT).");
    }

    /** Stops any currently running backfill or pregen job immediately. */
    public StartResult stop() {
        JobCounters job;
        synchronized (jobLock) {
            job = this.currentJob;
            if (job == null || job.state.get() != State.RUNNING) {
                return new StartResult(false, "No v22 preload job is currently running.");
            }
            job.stopRequested.set(true);
        }
        int cancelled = scheduler.cancelPreloadTiles();
        wakeWorker();
        LSSLogger.info("[vss-mctg] Stop requested for v22 CDN preload (" + job.scopeLabel + "), cancelledPending=" + cancelled);
        return new StartResult(true,
                "Stopping v22 CDN " + job.mode.name().toLowerCase(Locale.ROOT)
                        + " (" + job.scopeLabel + "); cancelled " + cancelled + " queued tiles.");
    }

    public StatusSnapshot status() {
        JobCounters job = this.currentJob;
        if (job == null) {
            return new StatusSnapshot(
                    State.IDLE, Mode.NONE, "none", false,
                    0L, 0L, 0L, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0.0, 0.0, null);
        }
        State st = job.state.get();
        long end = st == State.RUNNING ? System.nanoTime() : job.endNanos;
        double elapsedSec = Math.max(0.0, (end - job.startNanos) / 1_000_000_000.0);
        long diskTiles = job.convertedDiskTiles.get();
        long genTiles = job.generatedTerrainTiles.get();
        long doneWork = diskTiles + genTiles + job.skippedTiles.get();
        double rate = elapsedSec > 0.05 ? (doneWork / elapsedSec) : 0.0;
        int activeQ = st == State.RUNNING ? scheduler.activePreloadTileCount(job.sessionGen) : 0;
        return new StatusSnapshot(
                st,
                job.mode,
                job.scopeLabel,
                job.terrainGenRequested,
                job.scannedTiles.get(),
                job.alreadyPublishedSkipped.get(),
                job.submittedTiles.get(),
                activeQ,
                diskTiles,
                job.convertedDiskColumns.get(),
                genTiles,
                job.generatedTerrainColumns.get(),
                job.skippedTiles.get(),
                job.cancelledTiles.get(),
                elapsedSec,
                rate,
                job.failureMessage.get());
    }

    public String formatStatusDetailed() {
        return status().formatDetailed();
    }

    public String formatStatusCompact() {
        return status().formatCompact();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        JobCounters job = this.currentJob;
        if (job != null) {
            job.stopRequested.set(true);
        }
        scheduler.cancelPreloadTiles();
        scheduler.setPreloadTileListener(null);
        wakeWorker();
        worker.shutdown();
        try {
            if (!worker.awaitTermination(2L, TimeUnit.SECONDS)) {
                worker.shutdownNow();
                worker.awaitTermination(1L, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ie) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ---- Background worker loops ----

    private void runBackfillJob(JobCounters job, List<DimensionTarget> targets) {
        try {
            int maxQueueCap = Math.max(batchSize, scheduler.config().maxPendingTiles() / 2);
            int lowWatermark = Math.max(batchSize, maxQueueCap / 2);
            List<OnDemandLodScheduler.TileCoord> batch = new ArrayList<>(batchSize);

            for (DimensionTarget target : targets) {
                if (shouldAbort(job)) {
                    break;
                }
                List<McaRegionCoord> regions = listMcaRegionsSorted(target);
                for (McaRegionCoord region : regions) {
                    if (shouldAbort(job)) {
                        break;
                    }
                    AnvilRegionReader.McaHeaderSnapshot header = AnvilRegionReader.readHeaderSnapshot(region.path());
                    if (!header.exists()) {
                        continue;
                    }
                    for (int tz = 0; tz < OnDemandLodScheduler.TILES_PER_MCA_REGION_AXIS; tz++) {
                        for (int tx = 0; tx < OnDemandLodScheduler.TILES_PER_MCA_REGION_AXIS; tx++) {
                            if (shouldAbort(job)) {
                                break;
                            }
                            if (header.tile8x8ExistenceMask(tx, tz) == 0L) {
                                continue;
                            }
                            job.scannedTiles.incrementAndGet();
                            OnDemandLodScheduler.TileCoord tc =
                                    new OnDemandLodScheduler.TileCoord(region.rx(), region.rz(), tx, tz);
                            if (safeIsAlreadyPublished(target.dimKey(), tc)) {
                                job.alreadyPublishedSkipped.incrementAndGet();
                                continue;
                            }
                            batch.add(tc);
                            if (batch.size() >= batchSize) {
                                submitBatchWithBackpressure(job, target.dimKey(), batch, false, maxQueueCap, lowWatermark);
                                batch.clear();
                            }
                        }
                    }
                }
                if (!batch.isEmpty() && !shouldAbort(job)) {
                    submitBatchWithBackpressure(job, target.dimKey(), batch, false, maxQueueCap, lowWatermark);
                    batch.clear();
                }
            }

            if (!shouldAbort(job)) {
                waitForDrain(job);
            }
            if (shouldAbort(job)) {
                scheduler.cancelPreloadTiles();
                job.finish(State.STOPPED, null);
                LSSLogger.info("[vss-mctg] Stopped v22 CDN backfill: " + status().formatDetailed());
            } else {
                job.finish(State.COMPLETED, null);
                LSSLogger.info("[vss-mctg] Completed v22 CDN backfill: " + status().formatDetailed());
            }
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] v22 CDN backfill failed: " + t.getMessage());
            scheduler.cancelPreloadTiles();
            job.finish(State.FAILED, t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    private void runPregenJob(
            JobCounters job,
            DimensionTarget target,
            int centerChunkX,
            int centerChunkZ,
            int radiusChunks,
            boolean allowTerrainGen) {
        try {
            int maxQueueCap = Math.max(batchSize, scheduler.config().maxPendingTiles() / 2);
            int lowWatermark = Math.max(batchSize, maxQueueCap / 2);
            List<OnDemandLodScheduler.TileCoord> batch = new ArrayList<>(batchSize);

            int centerGtx = centerChunkX >> 3;
            int centerGtz = centerChunkZ >> 3;
            int minGtx = (centerChunkX - radiusChunks) >> 3;
            int maxGtx = (centerChunkX + radiusChunks) >> 3;
            int minGtz = (centerChunkZ - radiusChunks) >> 3;
            int maxGtz = (centerChunkZ + radiusChunks) >> 3;

            int maxRing = Math.max(
                    Math.max(centerGtx - minGtx, maxGtx - centerGtx),
                    Math.max(centerGtz - minGtz, maxGtz - centerGtz));

            for (int r = 0; r <= maxRing && !shouldAbort(job); r++) {
                if (r == 0) {
                    maybeCollectPregenTile(
                            job, target.dimKey(), centerGtx, centerGtz,
                            centerChunkX, centerChunkZ, radiusChunks,
                            batch, allowTerrainGen, maxQueueCap, lowWatermark);
                    continue;
                }
                int xLo = Math.max(minGtx, centerGtx - r);
                int xHi = Math.min(maxGtx, centerGtx + r);

                int topZ = centerGtz - r;
                if (topZ >= minGtz && topZ <= maxGtz) {
                    for (int gtx = xLo; gtx <= xHi && !shouldAbort(job); gtx++) {
                        maybeCollectPregenTile(
                                job, target.dimKey(), gtx, topZ,
                                centerChunkX, centerChunkZ, radiusChunks,
                                batch, allowTerrainGen, maxQueueCap, lowWatermark);
                    }
                }
                int zMidLo = Math.max(minGtz, centerGtz - r + 1);
                int zMidHi = Math.min(maxGtz, centerGtz + r - 1);
                int leftX = centerGtx - r;
                int rightX = centerGtx + r;
                boolean hasLeft = leftX >= minGtx && leftX <= maxGtx;
                boolean hasRight = rightX >= minGtx && rightX <= maxGtx;
                if (hasLeft || hasRight) {
                    for (int gtz = zMidLo; gtz <= zMidHi && !shouldAbort(job); gtz++) {
                        if (hasLeft) {
                            maybeCollectPregenTile(
                                    job, target.dimKey(), leftX, gtz,
                                    centerChunkX, centerChunkZ, radiusChunks,
                                    batch, allowTerrainGen, maxQueueCap, lowWatermark);
                        }
                        if (hasRight && !shouldAbort(job)) {
                            maybeCollectPregenTile(
                                    job, target.dimKey(), rightX, gtz,
                                    centerChunkX, centerChunkZ, radiusChunks,
                                    batch, allowTerrainGen, maxQueueCap, lowWatermark);
                        }
                    }
                }
                int botZ = centerGtz + r;
                if (botZ >= minGtz && botZ <= maxGtz) {
                    for (int gtx = xLo; gtx <= xHi && !shouldAbort(job); gtx++) {
                        maybeCollectPregenTile(
                                job, target.dimKey(), gtx, botZ,
                                centerChunkX, centerChunkZ, radiusChunks,
                                batch, allowTerrainGen, maxQueueCap, lowWatermark);
                    }
                }
            }

            if (!batch.isEmpty() && !shouldAbort(job)) {
                submitBatchWithBackpressure(job, target.dimKey(), batch, allowTerrainGen, maxQueueCap, lowWatermark);
                batch.clear();
            }

            if (!shouldAbort(job)) {
                waitForDrain(job);
            }
            if (shouldAbort(job)) {
                scheduler.cancelPreloadTiles();
                job.finish(State.STOPPED, null);
                LSSLogger.info("[vss-mctg] Stopped v22 CDN pregen: " + status().formatDetailed());
            } else {
                job.finish(State.COMPLETED, null);
                LSSLogger.info("[vss-mctg] Completed v22 CDN pregen: " + status().formatDetailed());
            }
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] v22 CDN pregen failed: " + t.getMessage());
            scheduler.cancelPreloadTiles();
            job.finish(State.FAILED, t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    private void maybeCollectPregenTile(
            JobCounters job,
            String dimKey,
            int gtx,
            int gtz,
            int centerChunkX,
            int centerChunkZ,
            int radiusChunks,
            List<OnDemandLodScheduler.TileCoord> batch,
            boolean allowTerrainGen,
            int maxQueueCap,
            int lowWatermark) {
        long dx = (((long) gtx) << 3) + 4L - centerChunkX;
        long dz = (((long) gtz) << 3) + 4L - centerChunkZ;
        if (Math.max(Math.abs(dx), Math.abs(dz)) > radiusChunks) {
            return;
        }
        int mcaRx = gtx >> 2;
        int tx = gtx & 3;
        int mcaRz = gtz >> 2;
        int tz = gtz & 3;
        if (!OnDemandLodScheduler.TileCoord.isValid(mcaRx, mcaRz, tx, tz)) {
            return;
        }
        job.scannedTiles.incrementAndGet();
        OnDemandLodScheduler.TileCoord tc = new OnDemandLodScheduler.TileCoord(mcaRx, mcaRz, tx, tz);
        if (safeIsAlreadyPublished(dimKey, tc)) {
            job.alreadyPublishedSkipped.incrementAndGet();
            return;
        }
        batch.add(tc);
        if (batch.size() >= batchSize) {
            submitBatchWithBackpressure(job, dimKey, batch, allowTerrainGen, maxQueueCap, lowWatermark);
            batch.clear();
        }
    }

    private void submitBatchWithBackpressure(
            JobCounters job,
            String dimKey,
            List<OnDemandLodScheduler.TileCoord> batch,
            boolean allowTerrainGen,
            int maxQueueCap,
            int lowWatermark) {
        int offset = 0;
        while (offset < batch.size() && !shouldAbort(job)) {
            if (storageWriteHaltedSupplier.getAsBoolean()) {
                sleepPoll();
                continue;
            }
            if (scheduler.activePreloadTileCount(job.sessionGen) >= lowWatermark) {
                sleepPoll();
                continue;
            }
            List<OnDemandLodScheduler.TileCoord> remaining =
                    offset == 0 ? batch : batch.subList(offset, batch.size());
            int accepted = scheduler.submitPreloadTiles(
                    job.sessionGen, dimKey, remaining, allowTerrainGen, maxQueueCap);
            if (accepted > 0) {
                job.submittedTiles.addAndGet(accepted);
                offset += accepted;
            } else {
                sleepPoll();
            }
        }
    }

    private void waitForDrain(JobCounters job) {
        while (!shouldAbort(job) && scheduler.activePreloadTileCount(job.sessionGen) > 0) {
            sleepPoll();
        }
    }

    private boolean shouldAbort(JobCounters job) {
        return closed || job.stopRequested.get() || Thread.currentThread().isInterrupted();
    }

    private boolean safeIsAlreadyPublished(String dimKey, OnDemandLodScheduler.TileCoord tc) {
        try {
            return alreadyPublishedPredicate.test(dimKey, tc);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void sleepPoll() {
        synchronized (wakeMonitor) {
            if (closed) {
                return;
            }
            try {
                wakeMonitor.wait(pollMillis);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void wakeWorker() {
        synchronized (wakeMonitor) {
            wakeMonitor.notifyAll();
        }
    }

    static List<McaRegionCoord> listMcaRegionsSorted(DimensionTarget target) {
        Path regionDir = target.regionDir();
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return List.of();
        }
        int spawnRx = target.spawnChunkX() >> 5;
        int spawnRz = target.spawnChunkZ() >> 5;
        List<McaRegionCoord> out = new ArrayList<>();
        try (Stream<Path> entries = Files.list(regionDir)) {
            entries.forEach(path -> {
                Path fileName = path.getFileName();
                if (fileName == null) return;
                Matcher m = MCA_FILE_PATTERN.matcher(fileName.toString());
                if (!m.matches()) return;
                try {
                    int rx = Integer.parseInt(m.group(1));
                    int rz = Integer.parseInt(m.group(2));
                    if (Math.abs((long) rx) > CdnUrlSchema.MAX_ABS_MCA_REGION
                            || Math.abs((long) rz) > CdnUrlSchema.MAX_ABS_MCA_REGION) {
                        return;
                    }
                    long dx = (long) rx - spawnRx;
                    long dz = (long) rz - spawnRz;
                    out.add(new McaRegionCoord(rx, rz, path, dx * dx + dz * dz));
                } catch (NumberFormatException ignored) {
                }
            });
        } catch (IOException ioe) {
            LSSLogger.warn("[vss-mctg] Failed to list region directory " + regionDir + ": " + ioe.getMessage());
            return List.of();
        }
        out.sort(Comparator.comparingLong(McaRegionCoord::distSqFromSpawn)
                .thenComparingInt(McaRegionCoord::rz)
                .thenComparingInt(McaRegionCoord::rx));
        return out;
    }

    private String formatSummaryBrief(JobCounters job) {
        return job.mode.name().toLowerCase(Locale.ROOT) + ":" + job.scopeLabel;
    }
}
