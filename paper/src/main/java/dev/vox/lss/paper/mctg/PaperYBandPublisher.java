package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.paper.FoliaSupport;
import dev.vox.lss.paper.PaperIdentityTables;
import dev.vox.lss.paper.PaperXrayMaskManager;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Paper / Folia 1.21.1 v22 full-height column publisher feeding {@link V22PublishPipeline}
 * and {@link V22RegionStore}.
 *
 * <p>Hardened invariants:
 * <ul>
 *   <li><b>Anti-Xray fail-closed gate</b>: every live, unload, on-demand {@code .mca}, and offscreen
 *       terrain capture MUST match the active {@link MctgSubServerConfig.PublishedPolicySnapshot}
 *       epoch/identity/Xray-fingerprint and pass through {@link PaperXrayMaskManager} +
 *       {@code extraHiddenXrayBlocks} before encoding;</li>
 *   <li><b>Non-blocking pre-unload capture</b>: {@link #captureBeforeUnload} performs ONLY lightweight
 *       block-reference snapshot capture on the main/Folia region thread and hands palette packing,
 *       Zstd compression, and disk writes to a dedicated async daemon worker — NEVER blocking MSPT
 *       with synchronous Zstd/I/O on queue saturation;</li>
 *   <li><b>Cold batch direct {@code .v22r} Base</b>: {@link #encodeAndCommitColdBaseBatch} writes
 *       on-demand {@code .mca} and offscreen terrain tiles directly into 16×16 {@code .v22r} Base
 *       blobs while protecting live gameplay mutations;</li>
 *   <li><b>Folia region-ownership compliant</b>: dispatches chunk snapshot reads onto the chunk's
 *       owning {@code RegionScheduler} on Folia.</li>
 * </ul>
 */
public final class PaperYBandPublisher implements AutoCloseable {

    record DetachedSection(
            int sectionY,
            BlockState[] blocks,
            String[] biomes,
            byte[] blockLight,
            byte[] skyLight
    ) {}

    record RawPaperSection(
            int sectionY,
            PalettedContainer<BlockState> statesCopy,
            PalettedContainerRO<Holder<Biome>> biomesCopy,
            byte[] blockLight,
            byte[] skyLight
    ) {}

    record CapturedColumn(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached,
            long captureSeq,
            Supplier<List<DetachedSection>> detachedSupplier
    ) {
        CapturedColumn(
                MctgSubServerConfig.PublishedPolicySnapshot policy,
                String dimKey,
                int cx,
                int cz,
                int minSy,
                int maxSy,
                boolean hasSky,
                List<DetachedSection> detached,
                long captureSeq) {
            this(policy, dimKey, cx, cz, minSy, maxSy, hasSky, detached, captureSeq, null);
        }

        CapturedColumn(
                MctgSubServerConfig.PublishedPolicySnapshot policy,
                String dimKey,
                int cx,
                int cz,
                int minSy,
                int maxSy,
                boolean hasSky,
                List<DetachedSection> detached) {
            this(policy, dimKey, cx, cz, minSy, maxSy, hasSky, detached, 0L, null);
        }

        List<DetachedSection> resolveDetached() {
            return detachedSupplier != null ? detachedSupplier.get() : detached;
        }
    }

    private final class UnloadTask implements Runnable {
        final CapturedColumn snap;
        final V22PublishPipeline.ColumnKey key;
        final long captureSeq;

        UnloadTask(CapturedColumn snap, V22PublishPipeline.ColumnKey key, long captureSeq) {
            this.snap = snap;
            this.key = key;
            this.captureSeq = captureSeq;
        }

        @Override
        public void run() {
            long reservedOrder = 0L;
            try {
                if (closed || isStorageWriteHalted() || !isPolicyStillActive(snap.policy())
                        || !isUnloadSeqStillCurrent(key, captureSeq)) {
                    return;
                }
                V22Codec.ColumnPayload payload = buildColumnPayload(snap);
                boolean overflowToDirect = false;
                synchronized (captureLockFor(key)) {
                    if (closed || isStorageWriteHalted() || !isPolicyStillActive(snap.policy())
                            || !isUnloadSeqStillCurrentLocked(key, captureSeq)) {
                        return;
                    }
                    long commitOrder = pipeline.reserveLiveCommitOrder(key);
                    if (!pipeline.submitCapturedColumn(
                            snap.policy().catalogEpoch(), key, payload, commitOrder, captureSeq)) {
                        overflowToDirect = true;
                        reservedOrder = commitOrder;
                    }
                }
                if (overflowToDirect) {
                    // Release captureLockFor(key) BEFORE Zstd/disk I/O so gameplay threads calling markDirty
                    // on same-stripe chunks (e.g. (64,0) while (0,0) writes) NEVER enter BLOCKED!
                    // Serialize overflow direct writes with directCommitLockFor(key) and guard cross-channel
                    // races against encodePool via V22PublishPipeline's monotonic commitOrder gate.
                    synchronized (directCommitLockFor(key)) {
                        if (closed || isStorageWriteHalted() || !isPolicyStillActive(snap.policy())
                                || !isUnloadSeqStillCurrent(key, captureSeq)) {
                            pipeline.releaseReservedCommitOrder(key);
                            reservedOrder = 0L;
                            return;
                        }
                        long orderToCommit = reservedOrder;
                        reservedOrder = 0L;
                        pipeline.encodeAndCommitDirectWithOrder(
                                snap.policy().catalogEpoch(), snap.dimKey(), payload, orderToCommit, captureSeq);
                    }
                }
            } catch (Throwable t) {
                if (reservedOrder != 0L) {
                    pipeline.releaseReservedCommitOrder(key);
                }
                LSSLogger.warn("vss-mctg Paper async unload encode failed at "
                        + snap.cx() + "," + snap.cz() + ": " + t.getMessage());
            } finally {
                finishUnloadTask(key);
            }
        }
    }

    record VerifiedPolicy(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            PaperXrayMaskManager.MaskEntry mask
    ) {}

    private static final int CAPTURE_LOCK_STRIPES = 64;
    static final int MAX_EVICTED_RESEED_ENTRIES = PaperEvictedReseedTracker.MAX_TIER1_ENTRIES;
    static final int MAX_EVICTED_RESEED_REGIONS = PaperEvictedReseedTracker.MAX_TIER2_REGIONS;

    private final Plugin plugin;
    private final PaperMctgConfig config;
    private final V22RegionStore store;
    private final V22PublishPipeline pipeline;
    private final SubServerTunnelService tunnel;
    private final Set<Block> hiddenXrayBlocks;
    private final Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy;
    private final Runnable verifyPolicy;
    private volatile boolean closed;

    /** Ultra-short memory-only lock stripes shared with gameplay threads (ZERO Zstd/disk I/O under this lock). */
    private final Object[] captureLocks = new Object[CAPTURE_LOCK_STRIPES];
    /** Background-only direct-write serialization stripes decoupled from gameplay markDirty/markLoaded. */
    private final Object[] directCommitLocks = new Object[CAPTURE_LOCK_STRIPES];
    private final AtomicLong captureSeqGen = new AtomicLong(0L);
    private final ConcurrentHashMap<V22PublishPipeline.ColumnKey, Long> latestColumnCaptureSeq = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<V22PublishPipeline.ColumnKey, Integer> pendingUnloadCounts = new ConcurrentHashMap<>();
    private final Set<V22PublishPipeline.ColumnKey> mutatedLiveChunks = ConcurrentHashMap.newKeySet();
    private final Set<V22PublishPipeline.ColumnKey> pendingSeedChunks = ConcurrentHashMap.newKeySet();
    /**
     * Bounded per-column highest disk-committed {@code captureSeq} tracker alive strictly while
     * {@code pendingUnloadCounts.containsKey(key)} ({@code <= 1,024} keys), cleared when
     * {@code pendingUnloadCounts} drops to zero in {@link #finishUnloadTask} or {@link #close}.
     */
    private final ConcurrentHashMap<V22PublishPipeline.ColumnKey, AtomicLong> unloadCommitTrackers = new ConcurrentHashMap<>();
    /** Lossless 3-tier evicted-unload reseed tracker. */
    private final PaperEvictedReseedTracker evictedReseedTracker = new PaperEvictedReseedTracker();

    /** Dedicated daemon pool offloading live tick {@code buildColumnPayload} packing off Paper main / Folia region threads. */
    private final ThreadPoolExecutor livePackExecutor;

    /** Dedicated daemon worker for pre-unload packing &amp; overflow fallback so gameplay threads NEVER run Zstd/disk I/O. */
    private final ThreadPoolExecutor unloadAsyncExecutor = new ThreadPoolExecutor(
            1, 1, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1024),
            r -> {
                Thread t = new Thread(r, "vss-mctg-paper-unload-async");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            },
            (r, executor) -> {
                if (executor.isShutdown()) {
                    if (r instanceof UnloadTask dropped) {
                        finishUnloadTask(dropped.key);
                    }
                    return;
                }
                Runnable evicted = executor.getQueue().poll();
                if (evicted instanceof UnloadTask evictedTask) {
                    recordEvictedPendingReseed(evictedTask.key, evictedTask.captureSeq);
                    finishUnloadTask(evictedTask.key);
                }
                try {
                    executor.execute(r);
                } catch (RejectedExecutionException rejected) {
                    if (r instanceof UnloadTask dropped) {
                        if (!executor.isShutdown()) {
                            recordEvictedPendingReseed(dropped.key, dropped.captureSeq);
                        }
                        finishUnloadTask(dropped.key);
                    }
                }
            });

    public PaperYBandPublisher(
            Plugin plugin,
            PaperMctgConfig config,
            V22RegionStore store,
            V22PublishPipeline pipeline,
            SubServerTunnelService tunnel,
            Set<Block> hiddenXrayBlocks,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy,
            Runnable verifyPolicy) {
        for (int i = 0; i < CAPTURE_LOCK_STRIPES; i++) {
            this.captureLocks[i] = new Object();
            this.directCommitLocks[i] = new Object();
        }
        this.plugin = plugin;
        this.config = config;
        this.store = store;
        this.pipeline = pipeline;
        this.tunnel = tunnel;
        this.hiddenXrayBlocks = hiddenXrayBlocks == null ? Set.of() : Set.copyOf(hiddenXrayBlocks);
        this.publishedPolicy = publishedPolicy;
        this.verifyPolicy = verifyPolicy == null ? () -> {} : verifyPolicy;
        int packThreads = Math.max(1, Math.min(4, config == null ? 1 : config.lodGenerateThreads));
        AtomicInteger packThreadIdx = new AtomicInteger(1);
        this.livePackExecutor = new ThreadPoolExecutor(
                packThreads, packThreads, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4096),
                r -> {
                    Thread t = new Thread(r, "vss-mctg-paper-live-pack-" + packThreadIdx.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                });
        this.livePackExecutor.allowCoreThreadTimeOut(true);
        this.unloadAsyncExecutor.allowCoreThreadTimeOut(true);
        if (this.pipeline != null) {
            this.pipeline.setColumnCommitListener(
                    V22PublishPipeline.ColumnCommitListener.withSourceSeq(this::onColumnCommittedToDisk));
        }
    }

    public boolean isStorageWriteHalted() {
        return pipeline.isStorageWriteHalted();
    }

    public boolean resumePublishing() {
        return pipeline.resumePublishing();
    }

    public void setStorageErrorListener(Consumer<String> listener) {
        pipeline.setStorageErrorListener(listener);
    }

    public V22PublishPipeline pipeline() {
        return pipeline;
    }

    public V22RegionStore store() {
        return store;
    }

    Set<Block> hiddenXrayBlocks() {
        return hiddenXrayBlocks;
    }

    /**
     * Seeds a newly loaded chunk ONLY when it is freshly generated ({@code isNewChunk}) or not yet
     * published in {@link V22RegionStore}. Pass-through loads of already-published chunks pay zero
     * dirty enqueue, zero re-encoding, and zero compaction amplification.
     */
    public boolean markLoaded(ServerLevel level, int cx, int cz, boolean isNewChunk) {
        if (closed || isStorageWriteHalted() || level == null || !config.enabled) {
            return false;
        }
        String dimKey = CdnUrlSchema.encodeDimensionKey(level.dimension().location().toString());
        return markLoadedDim(dimKey, cx, cz, isNewChunk);
    }

    /** Package-private helper for unit testing pass-through vs first-seed / evicted-reseed chunk loads. */
    boolean markLoadedDim(String dimKey, int cx, int cz, boolean isNewChunk) {
        if (closed || isStorageWriteHalted() || dimKey == null || !config.enabled) {
            return false;
        }
        var key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        // ORDER MATTERS: read pendingUnloadCounts BEFORE needsEvictedReseed (NO CHM.isEmpty() short-circuit!).
        // RejectedExecutionHandler records evicted reseed strictly BEFORE finishUnloadTask removes
        // pendingUnloadCounts, so linearizable containsKey(key) == false guarantees any prior eviction
        // of this column is already visible to the subsequent needsEvictedReseed(key) check.
        boolean hasPendingUnload = pendingUnloadCounts.containsKey(key);
        boolean hasEvictedReseed = needsEvictedReseed(key);
        if (!isNewChunk && !hasPendingUnload && !hasEvictedReseed && isColumnPublished(store, dimKey, cx, cz)) {
            return false;
        }
        synchronized (captureLockFor(key)) {
            boolean stillPendingUnload = pendingUnloadCounts.containsKey(key);
            boolean stillEvictedReseed = needsEvictedReseed(key);
            if (!isNewChunk && !stillPendingUnload && !stillEvictedReseed && isColumnPublished(store, dimKey, cx, cz)) {
                return false;
            }
            if (stillPendingUnload) {
                latestColumnCaptureSeq.put(key, captureSeqGen.incrementAndGet());
            }
            if (isNewChunk || stillEvictedReseed || stillPendingUnload) {
                mutatedLiveChunks.add(key);
            }
            pendingSeedChunks.add(key);
            pipeline.markDirty(dimKey, cx, cz);
        }
        return true;
    }

    public void markDirty(ServerLevel level, int cx, int cz) {
        if (closed || isStorageWriteHalted() || level == null || !config.enabled) {
            return;
        }
        String dimKey = CdnUrlSchema.encodeDimensionKey(level.dimension().location().toString());
        markDirtyDim(dimKey, cx, cz);
    }

    /**
     * Package-private helper atomically superseding any queued unload snapshot AND registering
     * the new dirty todo under the same per-column lock stripe so an in-flight {@link UnloadTask}
     * can never wipe a freshly queued live dirty entry.
     */
    void markDirtyDim(String dimKey, int cx, int cz) {
        if (closed || isStorageWriteHalted() || dimKey == null || !config.enabled) {
            return;
        }
        var key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        synchronized (captureLockFor(key)) {
            if (pendingUnloadCounts.containsKey(key)) {
                latestColumnCaptureSeq.put(key, captureSeqGen.incrementAndGet());
            }
            mutatedLiveChunks.add(key);
            pendingSeedChunks.add(key);
            pipeline.markDirty(dimKey, cx, cz);
        }
    }

    /**
     * Captures a lightweight detached chunk snapshot synchronously during {@code ChunkUnloadEvent}
     * ONLY when the chunk had real live block mutations or an unpublished initial seed pending
     * (never re-encoding unchanged pass-through chunks whose {@code isUnsaved()} only flipped from
     * inhabitedTime/entity ticks), then hands palette packing, Zstd encoding, and disk commits
     * exclusively to {@link #unloadAsyncExecutor}.
     */
    public void captureBeforeUnload(ServerLevel level, int cx, int cz) {
        if (closed || isStorageWriteHalted() || level == null || !config.enabled) {
            return;
        }
        String dimKey = CdnUrlSchema.encodeDimensionKey(level.dimension().location().toString());
        if (!consumeUnloadCaptureEligibility(dimKey, cx, cz)) {
            return;
        }
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        if (chunk == null) {
            return;
        }
        CapturedColumn snap = captureDetachedSnapshot(level, chunk);
        if (snap == null) {
            return;
        }
        enqueueUnloadAsync(snap);
    }

    /** Package-private gate determining whether an unloading chunk actually requires a pre-unload capture. */
    boolean consumeUnloadCaptureEligibility(String dimKey, int cx, int cz) {
        if (dimKey == null) {
            return false;
        }
        var key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        synchronized (captureLockFor(key)) {
            boolean wasMutated = mutatedLiveChunks.remove(key);
            boolean wasPendingSeed = pendingSeedChunks.remove(key);
            return wasMutated || (wasPendingSeed && !isColumnPublished(store, dimKey, cx, cz));
        }
    }

    /** Package-private seam allowing tests to verify non-blocking off-thread unload submission &amp; ordering. */
    void enqueueUnloadAsync(CapturedColumn snap) {
        if (closed || isStorageWriteHalted() || snap == null) {
            return;
        }
        var key = new V22PublishPipeline.ColumnKey(snap.dimKey(), snap.cx(), snap.cz());
        final long seq;
        synchronized (captureLockFor(key)) {
            seq = snap.captureSeq() > 0L ? snap.captureSeq() : captureSeqGen.incrementAndGet();
            Long current = latestColumnCaptureSeq.get(key);
            if (current != null && current > seq) {
                return;
            }
            latestColumnCaptureSeq.put(key, seq);
            pendingUnloadCounts.merge(key, 1, Integer::sum);
            unloadCommitTrackers.computeIfAbsent(key, k -> new AtomicLong(0L));
        }
        var task = new UnloadTask(snap, key, seq);
        try {
            unloadAsyncExecutor.execute(task);
        } catch (RejectedExecutionException ignored) {
            if (!unloadAsyncExecutor.isShutdown()) {
                recordEvictedPendingReseed(key, seq);
            }
            finishUnloadTask(key);
        }
    }

    long nextCaptureSeq() {
        return captureSeqGen.incrementAndGet();
    }

    int trackedCaptureSeqEntriesForTest() {
        return latestColumnCaptureSeq.size();
    }

    int pendingUnloadCountEntriesForTest() {
        return pendingUnloadCounts.size();
    }

    boolean isEvictedPendingReseedForTest(String dimKey, int cx, int cz) {
        return needsEvictedReseed(new V22PublishPipeline.ColumnKey(dimKey, cx, cz));
    }

    long evictedMinCaptureSeqForTest(String dimKey, int cx, int cz) {
        return evictedReseedTracker.minCaptureSeqForTest(new V22PublishPipeline.ColumnKey(dimKey, cx, cz));
    }

    void recordEvictedPendingReseedForTest(String dimKey, int cx, int cz, long evictedCaptureSeq) {
        recordEvictedPendingReseed(new V22PublishPipeline.ColumnKey(dimKey, cx, cz), evictedCaptureSeq);
    }

    void onColumnCommittedToDiskForTest(String dimKey, int cx, int cz, long committedOrder, long committedCaptureSeq) {
        onColumnCommittedToDisk(dimKey, cx, cz, committedOrder, committedCaptureSeq);
    }

    int evictedTier1SizeForTest() {
        return evictedReseedTracker.tier1Size();
    }

    int evictedTier2RegionCountForTest() {
        return evictedReseedTracker.tier2RegionCount();
    }

    int evictedTier3DimCountForTest() {
        return evictedReseedTracker.tier3DimCount();
    }

    private boolean needsEvictedReseed(V22PublishPipeline.ColumnKey key) {
        return evictedReseedTracker.needsReseed(key);
    }

    private void recordEvictedPendingReseed(V22PublishPipeline.ColumnKey key, long evictedCaptureSeq) {
        evictedReseedTracker.recordEviction(key, evictedCaptureSeq, unloadCommitTrackers);
    }

    /**
     * Invoked by {@link V22PublishPipeline} strictly AFTER {@code store.putDelta} succeeds on disk
     * (never on encode-pool enqueue, I/O failure, halted writes, or stale epoch/commitOrder).
     * Pure O(1) comparison with zero bounded order maps!
     */
    private void onColumnCommittedToDisk(
            String dimKey, int cx, int cz, long committedOrder, long committedCaptureSeq) {
        if (dimKey == null || committedCaptureSeq <= 0L) {
            return;
        }
        var key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        AtomicLong tracker = unloadCommitTrackers.get(key);
        if (tracker != null) {
            tracker.accumulateAndGet(committedCaptureSeq, Math::max);
        }
        evictedReseedTracker.satisfyOnDiskCommit(key, committedCaptureSeq);
        if (tracker != null) {
            // Secondary clear pass after unloadCommitTrackers update to strictly close any bidirectional
            // Store-Load interleaving with a concurrent recordEvictedPendingReseed.
            evictedReseedTracker.satisfyOnDiskCommit(key, committedCaptureSeq);
        }
    }

    private Object captureLockFor(V22PublishPipeline.ColumnKey key) {
        return captureLocks[key.hashCode() & (CAPTURE_LOCK_STRIPES - 1)];
    }

    private Object directCommitLockFor(V22PublishPipeline.ColumnKey key) {
        return directCommitLocks[key.hashCode() & (CAPTURE_LOCK_STRIPES - 1)];
    }

    private boolean isUnloadSeqStillCurrent(V22PublishPipeline.ColumnKey key, long seq) {
        Long latest = latestColumnCaptureSeq.get(key);
        return latest != null && latest.longValue() == seq;
    }

    private boolean isUnloadSeqStillCurrentLocked(V22PublishPipeline.ColumnKey key, long seq) {
        Long latest = latestColumnCaptureSeq.get(key);
        return latest != null && latest.longValue() == seq;
    }

    private void finishUnloadTask(V22PublishPipeline.ColumnKey key) {
        synchronized (captureLockFor(key)) {
            Integer remaining = pendingUnloadCounts.computeIfPresent(key, (k, v) -> v <= 1 ? null : v - 1);
            if (remaining == null) {
                latestColumnCaptureSeq.remove(key);
                unloadCommitTrackers.remove(key);
            }
        }
    }

    public void onServerTick(MinecraftServer server) {
        if (closed || isStorageWriteHalted() || server == null || !config.enabled) {
            return;
        }
        List<V22PublishPipeline.ColumnKey> batch = pipeline.pollDirtyBatch(config.dirtyPublishBudgetPerTick, null);
        if (batch.isEmpty()) {
            return;
        }
        Map<String, ServerLevel> levelsByDim = new HashMap<>(4);
        for (ServerLevel lvl : server.getAllLevels()) {
            levelsByDim.put(CdnUrlSchema.encodeDimensionKey(lvl.dimension().location().toString()), lvl);
        }
        for (int i = 0; i < batch.size(); i++) {
            V22PublishPipeline.ColumnKey key = batch.get(i);
            ServerLevel level = levelsByDim.get(key.dimKey());
            if (level == null || (FoliaSupport.IS_FOLIA && (plugin == null || !plugin.isEnabled()))) {
                dropLiveFlagsAndRelease(key);
                continue;
            }
            if (FoliaSupport.IS_FOLIA) {
                plugin.getServer().getRegionScheduler().execute(
                        plugin, level.getWorld(), key.chunkX(), key.chunkZ(), () -> captureAndSubmit(level, key));
            } else if (!captureAndSubmit(level, key)) {
                for (int j = i + 1; j < batch.size(); j++) {
                    pipeline.releaseUnscheduled(batch.get(j), true);
                }
                break;
            }
        }
    }

    private void dropLiveFlagsAndRelease(V22PublishPipeline.ColumnKey key) {
        mutatedLiveChunks.remove(key);
        pendingSeedChunks.remove(key);
        pipeline.releaseUnscheduled(key, false);
    }

    private boolean captureAndSubmit(ServerLevel level, V22PublishPipeline.ColumnKey key) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(key.chunkX(), key.chunkZ());
        if (chunk == null) {
            dropLiveFlagsAndRelease(key);
            return true;
        }
        VerifiedPolicy verified = verifyActivePolicyForLevel(level);
        if (verified == null) {
            pipeline.releaseUnscheduled(key, true);
            return true;
        }
        final boolean wasMutated;
        final boolean wasPendingSeed;
        synchronized (captureLockFor(key)) {
            wasMutated = mutatedLiveChunks.remove(key);
            wasPendingSeed = pendingSeedChunks.remove(key);
        }
        CapturedColumn snap;
        try {
            snap = extractLiveColumn(level, chunk, verified.policy(), verified.mask());
        } catch (RuntimeException invalidCapture) {
            pipeline.releaseUnscheduled(key, false);
            LSSLogger.warn("Skipping column capture at " + key.chunkX() + "," + key.chunkZ() + ": " + invalidCapture.getMessage());
            return true;
        }
        return scheduleLivePackAsync(key, snap, wasMutated, wasPendingSeed);
    }

    /**
     * Offloads {@link #buildColumnPayload(CapturedColumn)} off Paper main / Folia region threads onto
     * {@link #livePackExecutor} while reserving {@code commitOrder} &amp; bumping {@code captureSeq}
     * atomically on the gameplay thread and restoring mutation/seed flags on any rejection or failure.
     */
    boolean scheduleLivePackAsync(
            V22PublishPipeline.ColumnKey key,
            CapturedColumn snap,
            boolean wasMutated,
            boolean wasPendingSeed) {
        if (closed || isStorageWriteHalted() || snap == null) {
            restoreFlagsIfNeeded(key, wasMutated, wasPendingSeed);
            pipeline.releaseUnscheduled(key, false);
            return false;
        }
        final long snapSeq;
        final long commitOrder;
        synchronized (captureLockFor(key)) {
            snapSeq = snap.captureSeq() > 0L ? snap.captureSeq() : captureSeqGen.incrementAndGet();
            if (pendingUnloadCounts.containsKey(key)) {
                latestColumnCaptureSeq.merge(key, snapSeq, Math::max);
            }
            commitOrder = pipeline.reserveLiveCommitOrder(key);
        }
        try {
            livePackExecutor.execute(() -> {
                boolean handedToPipeline = false;
                try {
                    if (closed || isStorageWriteHalted() || !isPolicyStillActive(snap.policy())) {
                        return;
                    }
                    V22Codec.ColumnPayload payload = buildColumnPayload(snap);
                    boolean submitted = pipeline.submitCapturedColumn(
                            snap.policy().catalogEpoch(), key, payload, commitOrder, snapSeq);
                    if (submitted) {
                        handedToPipeline = true;
                    }
                } catch (Throwable t) {
                    LSSLogger.warn("vss-mctg Paper async live pack failed at "
                            + snap.cx() + "," + snap.cz() + ": " + t.getMessage());
                } finally {
                    if (!handedToPipeline) {
                        releaseFailedLivePack(key, wasMutated, wasPendingSeed);
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException saturated) {
            releaseFailedLivePack(key, wasMutated, wasPendingSeed);
            return false;
        }
    }

    private void releaseFailedLivePack(
            V22PublishPipeline.ColumnKey key, boolean wasMutated, boolean wasPendingSeed) {
        pipeline.releaseReservedCommitOrder(key);
        boolean retryable = !closed && !isStorageWriteHalted();
        if (retryable) {
            restoreFlagsIfNeeded(key, wasMutated, wasPendingSeed);
        }
        pipeline.releaseUnscheduled(key, retryable);
    }

    private void restoreFlagsIfNeeded(
            V22PublishPipeline.ColumnKey key, boolean wasMutated, boolean wasPendingSeed) {
        if (!wasMutated && !wasPendingSeed) {
            return;
        }
        synchronized (captureLockFor(key)) {
            if (wasMutated) mutatedLiveChunks.add(key);
            if (wasPendingSeed) pendingSeedChunks.add(key);
        }
    }

    /** Single authoritative fail-closed Anti-Xray &amp; policy-epoch verification gate. */
    VerifiedPolicy verifyActivePolicyForLevel(ServerLevel level) {
        if (level == null) {
            return null;
        }
        var snap = publishedPolicy == null ? null : publishedPolicy.get();
        var namespace = tunnel == null ? null : tunnel.publicationNamespace();
        String dimension = level.dimension().location().toString();
        var mask = PaperXrayMaskManager.verifiedEntryForActive(level);
        if (snap == null || namespace == null
                || snap.catalogEpoch() != store.currentEpoch()
                || snap.catalogEpoch() != namespace.epoch()
                || !snap.identity().equals(namespace.identity())
                || !PaperXrayMaskManager.fingerprint(mask).equals(snap.xrayFingerprintsByDimension().get(dimension))) {
            verifyPolicy.run();
            return null;
        }
        return new VerifiedPolicy(snap, mask);
    }

    boolean isPolicyStillActive(MctgSubServerConfig.PublishedPolicySnapshot policy) {
        if (policy == null || policy.catalogEpoch() != store.currentEpoch()) {
            return false;
        }
        var livePolicy = publishedPolicy == null ? null : publishedPolicy.get();
        return livePolicy != null
                && policy.identity().equals(livePolicy.identity())
                && policy.catalogEpoch() == livePolicy.catalogEpoch();
    }

    /** Captures a detached, Anti-Xray masked snapshot from a live {@link LevelChunk} on its owning thread. */
    CapturedColumn captureDetachedSnapshot(ServerLevel level, LevelChunk chunk) {
        if (level == null || chunk == null) {
            return null;
        }
        VerifiedPolicy verified = verifyActivePolicyForLevel(level);
        if (verified == null) {
            return null;
        }
        try {
            return extractLiveColumn(level, chunk, verified.policy(), verified.mask());
        } catch (RuntimeException invalidCapture) {
            LSSLogger.warn("Skipping column capture: " + invalidCapture.getMessage());
            return null;
        }
    }

    private CapturedColumn extractLiveColumn(
            ServerLevel level,
            LevelChunk chunk,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            PaperXrayMaskManager.MaskEntry mask) {
        ChunkPos pos = chunk.getPos();
        int rawMinSy = level.getMinSection();
        boolean hasSky = level.dimensionType().hasSkyLight();
        String dimKey = CdnUrlSchema.encodeDimensionKey(level.dimension().location().toString());
        LevelChunkSection[] sections = chunk.getSections();
        int rawMaxSy = rawMinSy + Math.max(0, sections.length - 1);
        int clampedMinSy = Math.max(V22Codec.VOXY_MIN_SAFE_SECTION_Y, Math.min(V22Codec.VOXY_MAX_SAFE_SECTION_Y, rawMinSy));
        int clampedMaxSy = Math.max(V22Codec.VOXY_MIN_SAFE_SECTION_Y, Math.min(V22Codec.VOXY_MAX_SAFE_SECTION_Y, rawMaxSy));

        var lightEngine = level.getLightEngine();
        var blockLightL = lightEngine.getLayerListener(LightLayer.BLOCK);
        var skyLightL = lightEngine.getLayerListener(LightLayer.SKY);

        List<RawPaperSection> rawSections = new ArrayList<>(sections.length);
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null) continue;
            int sy = rawMinSy + i;
            if (sy < clampedMinSy || sy > clampedMaxSy) continue;
            SectionPos sp = SectionPos.of(pos.x, sy, pos.z);
            DataLayer bl = blockLightL.getDataLayerData(sp);
            DataLayer sl = hasSky ? skyLightL.getDataLayerData(sp) : null;
            byte[] blCopy = (bl != null && !bl.isEmpty()) ? bl.getData().clone() : null;
            byte[] slCopy = (sl != null && !sl.isEmpty()) ? sl.getData().clone() : null;

            boolean nonAir = !sec.hasOnlyAir();
            if (!nonAir && blCopy == null && slCopy == null) {
                continue;
            }
            PalettedContainer<BlockState> statesCopy = nonAir ? sec.getStates().copy() : null;
            PalettedContainerRO<Holder<Biome>> biomesCopy = sec.getBiomes().recreate();
            rawSections.add(new RawPaperSection(sy, statesCopy, biomesCopy, blCopy, slCopy));
        }

        return new CapturedColumn(
                snap,
                dimKey,
                pos.x,
                pos.z,
                clampedMinSy,
                clampedMaxSy,
                hasSky,
                null,
                captureSeqGen.incrementAndGet(),
                () -> expandRawPaperSectionsOffThread(level, rawSections, mask, hiddenXrayBlocks));
    }

    static List<DetachedSection> expandRawPaperSectionsOffThread(
            ServerLevel level,
            List<RawPaperSection> rawSections,
            PaperXrayMaskManager.MaskEntry mask,
            Set<Block> extraHiddenBlocks) {
        if (rawSections == null || rawSections.isEmpty()) {
            return List.of();
        }
        List<DetachedSection> detached = new ArrayList<>(rawSections.size());
        boolean hasExtra = extraHiddenBlocks != null && !extraHiddenBlocks.isEmpty();

        for (RawPaperSection raw : rawSections) {
            BlockState[] states = null;
            if (raw.statesCopy() != null) {
                states = new BlockState[4096];
                BlockState replacement = raw.sectionY() < 0
                        ? Blocks.DEEPSLATE.defaultBlockState()
                        : Blocks.STONE.defaultBlockState();
                PalettedContainer<BlockState> stateSrc = mask != null
                        ? PaperXrayMaskManager.createAndMaskSection(
                                level, raw.statesCopy(), raw.biomesCopy(), raw.sectionY(), mask).getStates()
                        : raw.statesCopy();
                for (int y = 0; y < 16; y++) {
                    int yBase = y << 8;
                    for (int z = 0; z < 16; z++) {
                        int zBase = yBase | (z << 4);
                        for (int x = 0; x < 16; x++) {
                            BlockState st = stateSrc.get(x, y, z);
                            if (hasExtra && extraHiddenBlocks.contains(st.getBlock())) {
                                st = replacement;
                            }
                            states[zBase | x] = st;
                        }
                    }
                }
            }
            String[] biomes = extractSectionBiomes(raw.biomesCopy());
            detached.add(new DetachedSection(raw.sectionY(), states, biomes, raw.blockLight(), raw.skyLight()));
        }
        return detached;
    }

    /**
     * Directly commits a batch of cold ({@code .mca} / Offscreen) columns belonging to 16×16 Base region
     * {@code (rx16, rz16)} into a single {@code .v22r} Base file via {@link V22PublishPipeline#encodeAndCommitBaseBatch},
     * eliminating 256-file {@code .v22c} write amplification while preserving live gameplay edits.
     */
    boolean encodeAndCommitColdBaseBatch(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            String dimKey,
            int rx16,
            int rz16,
            List<V22Codec.ColumnPayload> columns) {
        if (closed || isStorageWriteHalted() || columns == null || columns.isEmpty() || !isPolicyStillActive(policy)) {
            return false;
        }
        try {
            return pipeline.encodeAndCommitBaseBatch(policy.catalogEpoch(), dimKey, rx16, rz16, columns);
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg Paper failed committing cold v22 Base batch r(" + rx16 + "," + rz16 + "): " + t.getMessage());
            return false;
        }
    }

    /** Encodes and commits a single detached column (using {@code encodeAndCommitColdColumn} when {@code onlyIfColumnAbsent}). */
    boolean encodeAndCommitDetached(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached,
            boolean onlyIfColumnAbsent) {
        long observedLiveSeq = pipeline.currentLiveColumnSeq(dimKey, cx, cz);
        return encodeAndCommitDetached(
                policy, dimKey, cx, cz, minSy, maxSy, hasSky, detached, onlyIfColumnAbsent, observedLiveSeq);
    }

    boolean encodeAndCommitDetached(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached,
            boolean onlyIfColumnAbsent,
            long observedLiveSeq) {
        if (closed || isStorageWriteHalted() || !isPolicyStillActive(policy)) {
            return false;
        }
        if (onlyIfColumnAbsent && isColumnPublished(store, dimKey, cx, cz)) {
            return false;
        }
        try {
            V22Codec.ColumnPayload payload = buildColumnPayload(cx, cz, minSy, maxSy, hasSky, detached);
            if (onlyIfColumnAbsent) {
                return pipeline.encodeAndCommitColdColumn(policy.catalogEpoch(), dimKey, payload, observedLiveSeq);
            }
            var key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
            // Acquire background directCommitLockFor(key) OUTER, bump captureSeq & reserve commitOrder
            // inside captureLockFor(key) (nanoseconds), then release captureLockFor(key) BEFORE Zstd/disk I/O
            // so gameplay markDirty never blocks on disk writes while cross-channel commits stay ordered!
            synchronized (directCommitLockFor(key)) {
                final long liveSeq;
                final long commitOrder;
                synchronized (captureLockFor(key)) {
                    liveSeq = captureSeqGen.incrementAndGet();
                    if (pendingUnloadCounts.containsKey(key)) {
                        latestColumnCaptureSeq.put(key, liveSeq);
                    }
                    commitOrder = pipeline.reserveLiveCommitOrder(key);
                }
                return pipeline.encodeAndCommitDirectWithOrder(
                        policy.catalogEpoch(), dimKey, payload, commitOrder, liveSeq);
            }
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg Paper failed publishing v22 column " + cx + "," + cz + ": " + t.getMessage());
            return false;
        }
    }

    /** Encodes and commits a single cold column payload with {@code observedLiveSeq} guard. */
    boolean encodeAndCommitColdColumn(
            MctgSubServerConfig.PublishedPolicySnapshot policy,
            String dimKey,
            V22Codec.ColumnPayload payload,
            long observedLiveSeq) {
        if (closed || isStorageWriteHalted() || payload == null || !isPolicyStillActive(policy)) {
            return false;
        }
        try {
            return pipeline.encodeAndCommitColdColumn(policy.catalogEpoch(), dimKey, payload, observedLiveSeq);
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg Paper failed publishing cold v22 column "
                    + payload.chunkX() + "," + payload.chunkZ() + ": " + t.getMessage());
            return false;
        }
    }

    /**
     * O(1) canonical block-state identity lookup backed by {@link PaperIdentityTables#blockIdentityFor(int)},
     * eliminating per-block {@code HashMap/TreeMap/StringBuilder/regex} allocation storms during packing.
     */
    static String blockStateIdentity(BlockState st) {
        if (st == null) {
            return "minecraft:air";
        }
        int globalId = Block.BLOCK_STATE_REGISTRY.getId(st);
        String cached = PaperIdentityTables.blockIdentityFor(globalId);
        return cached != null ? cached : PaperIdentityTables.canonicalOf(st);
    }

    /** Extracts 64 biome names with a reference-equality fast path (>85% of sections are single-biome). */
    static String[] extractSectionBiomes(LevelChunkSection sec) {
        return extractSectionBiomes(sec.getBiomes());
    }

    /** Extracts 64 biome names from a paletted biome container with a reference-equality fast path. */
    static String[] extractSectionBiomes(PalettedContainerRO<Holder<Biome>> biomeContainer) {
        String[] biomes = new String[64];
        Holder<Biome> lastHolder = null;
        String lastId = "minecraft:plains";
        for (int y = 0; y < 4; y++) {
            int yBase = y << 4;
            for (int z = 0; z < 4; z++) {
                int zBase = yBase | (z << 2);
                for (int x = 0; x < 4; x++) {
                    Holder<Biome> b = biomeContainer.get(x, y, z);
                    if (b != lastHolder) {
                        lastHolder = b;
                        lastId = b.unwrapKey()
                                .map(k -> k.location().toString())
                                .orElse("minecraft:plains");
                    }
                    biomes[zBase | x] = lastId;
                }
            }
        }
        return biomes;
    }

    static V22Codec.ColumnPayload buildColumnPayload(CapturedColumn snap) {
        return buildColumnPayload(
                snap.cx(), snap.cz(), snap.minSy(), snap.maxSy(), snap.hasSky(), snap.resolveDetached());
    }

    static V22Codec.ColumnPayload buildColumnPayload(
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached) {
        if (detached == null || detached.isEmpty()) {
            return V22Codec.ColumnPayload.allAir(cx, cz, minSy, maxSy, hasSky);
        }
        IdentityDictionary dict = new IdentityDictionary();
        List<V22Codec.EncodedSection> encoded = new ArrayList<>(detached.size());
        for (DetachedSection ds : detached) {
            encoded.add(V22Codec.packSection(
                    ds.sectionY(),
                    ds.blocks(),
                    st -> st == null || st.isAir(),
                    PaperYBandPublisher::blockStateIdentity,
                    ds.biomes(),
                    ds.blockLight(),
                    ds.skyLight(),
                    dict));
        }
        return new V22Codec.ColumnPayload(cx, cz, minSy, maxSy, hasSky, dict.entries(), encoded);
    }

    static boolean isColumnPublished(V22RegionStore store, String dimKey, int cx, int cz) {
        if (store == null || dimKey == null) {
            return false;
        }
        return store.hasPublishedColumn(dimKey, cx, cz);
    }

    @Override
    public void close() {
        livePackExecutor.shutdown();
        unloadAsyncExecutor.shutdown();
        try {
            if (!livePackExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                livePackExecutor.shutdownNow();
            }
            if (!unloadAsyncExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                unloadAsyncExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            livePackExecutor.shutdownNow();
            unloadAsyncExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        closed = true;
        if (pipeline != null) {
            pipeline.setColumnCommitListener(null);
        }
        livePackExecutor.shutdownNow();
        unloadAsyncExecutor.shutdownNow();
        latestColumnCaptureSeq.clear();
        pendingUnloadCounts.clear();
        mutatedLiveChunks.clear();
        pendingSeedChunks.clear();
        evictedReseedTracker.clear();
        unloadCommitTrackers.clear();
    }
}
