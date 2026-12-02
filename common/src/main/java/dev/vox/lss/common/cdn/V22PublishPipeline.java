package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.wire.WireBytes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * <b>v22 Chain [Stage 2/7 — Two-Beat 15s Pipeline]</b>: Upstream NeoForge/Paper Anti-Xray captures &amp;
 * cold {@code .mca} batches &rarr; downstream {@link V22RegionStore} &amp; {@link V22BeatStageBuffer}.
 * <ul>
 *   <li><b>Lock-Order DAG</b>: {@code dirtyLock} is a pure-RAM leaf monitor; background workers strictly obey
 *       {@code columnCommitLocks[64] -> {namespaceLock.read -> RegionEntry.lock -> commitLogLock, beatLock}} and
 *       {@code RegionEntry.mergeLock -> {dirtyLock, namespaceLock.read -> RegionEntry.lock -> commitLogLock, beatLock}}
 *       (gameplay threads never acquire {@code columnCommitLocks} or {@code mergeLock}).</li>
 *   <li><b>Invariants</b>: monotonic per-column {@code commitOrder} &amp; live-seq fencing prevent capture/cold-{@code .v22r}
 *       rollback; {@code expectedEpoch} fences switched identities; post-beat compaction preserves 0-byte Base fast-forward.</li>
 * </ul>
 */
public final class V22PublishPipeline implements AutoCloseable {
    /** Conservative wire byte ceiling per {@link BridgeControlWire.Beat15sUpdate} slice (< 256 KiB cap). */
    static final int MAX_BEAT_SLICE_WIRE_BYTES = V22BeatStageBuffer.MAX_BEAT_SLICE_WIRE_BYTES;

    public static final String PENDING_DIRTY_FILE_NAME = "pending-dirty.bin";
    private static final int PENDING_DIRTY_MAGIC = 0x56323244; // "V22D"
    private static final int PENDING_DIRTY_VERSION = 1;
    private static final int MAX_PERSISTED_PENDING_DIRTY = 262_144;
    private static final long GRACEFUL_DRAIN_ENCODE_TIMEOUT_MS = 5_000L;
    private static final long GRACEFUL_DRAIN_COMPACT_TIMEOUT_MS = 2_000L;

    private static final int COLUMN_COMMIT_LOCK_MASK = 63;

    @FunctionalInterface
    public interface ColumnCommitListener {
        void onColumnCommitted(String dimKey, int chunkX, int chunkZ, long commitOrder);

        default void onColumnCommitted(
                String dimKey, int chunkX, int chunkZ, long commitOrder, long sourceSeq) {
            onColumnCommitted(dimKey, chunkX, chunkZ, commitOrder);
        }

        static ColumnCommitListener withSourceSeq(ColumnCommitSourceListener listener) {
            if (listener == null) {
                return null;
            }
            return new ColumnCommitListener() {
                @Override
                public void onColumnCommitted(String dimKey, int chunkX, int chunkZ, long commitOrder) {
                    listener.onColumnCommitted(dimKey, chunkX, chunkZ, commitOrder, 0L);
                }

                @Override
                public void onColumnCommitted(
                        String dimKey, int chunkX, int chunkZ, long commitOrder, long sourceSeq) {
                    listener.onColumnCommitted(dimKey, chunkX, chunkZ, commitOrder, sourceSeq);
                }
            };
        }
    }

    @FunctionalInterface
    public interface ColumnCommitSourceListener {
        void onColumnCommitted(String dimKey, int chunkX, int chunkZ, long commitOrder, long sourceSeq);
    }

    public record ColumnKey(String dimKey, int chunkX, int chunkZ) {
        public ColumnKey {
            dimKey = CdnUrlSchema.normalizeDimSegment(dimKey);
            CdnUrlSchema.validateChunk(chunkX, chunkZ);
        }
    }

    private record StagedCapture(
            long expectedEpoch,
            V22Codec.ColumnPayload column,
            long commitOrder,
            long sourceSeq) {}

    private final V22RegionStore store;
    private final V22BaseCompactor compactor;
    private final int zstdLevel;
    private final int publishIntervalSec;

    private final Object dirtyLock = new Object();
    /**
     * Background-only 64-way striped commit locks serializing per-column {@code store.putDelta} +
     * {@code committedLiveSeq} monotonic checks across {@code encodePool} and direct-commit workers.
     * Gameplay threads NEVER acquire these locks.
     */
    private final Object[] columnCommitLocks = new Object[COLUMN_COMMIT_LOCK_MASK + 1];
    private final LinkedHashSet<ColumnKey> dirtyQueue = new LinkedHashSet<>();
    private final Set<ColumnKey> inFlightColumns = new HashSet<>();
    private final Set<ColumnKey> polledKeys = new HashSet<>();
    private final Map<ColumnKey, Long> workerRunningOrders = new HashMap<>();
    private final Set<ColumnKey> dirtyWhileInFlight = new HashSet<>();
    private final Map<ColumnKey, StagedCapture> stagedCaptures = new HashMap<>();
    private final LinkedHashSet<ColumnKey> deferredStagedKeys = new LinkedHashSet<>();
    private final Map<ColumnKey, Integer> activeDirectCounts = new HashMap<>();

    /**
     * Distinguishes genuinely active/queued live captures ({@code inFlightLiveSeq}, reclaimed as soon as
     * capture completes or unloads unscheduled) from actually committed live columns ({@code committedLiveSeq}),
     * so abandoned unscheduled captures never block subsequent {@code .mca}/cold backfill!
     */
    private final AtomicLong liveMutationGen = new AtomicLong(1L);
    private final ConcurrentHashMap<ColumnKey, Long> inFlightLiveSeq = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ColumnKey, Long> committedLiveSeq = new ConcurrentHashMap<>();

    private final V22BeatStageBuffer beatBuffer;

    private final Set<V22RegionStore.RegionKey> pendingCompactions = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeBackgroundTasks = new AtomicInteger(0);

    private final ThreadPoolExecutor encodePool;
    private final ThreadPoolExecutor compactPool;
    private final ScheduledExecutorService beatScheduler;
    private final ScheduledExecutorService maintenanceScheduler;

    private final AtomicBoolean storageWriteHalted = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final int initialReplayedDirtyCount;
    volatile long gracefulDrainTimeoutMillisForTest = GRACEFUL_DRAIN_ENCODE_TIMEOUT_MS;
    private volatile Consumer<BridgeControlWire.Beat15sUpdate> beatListener;
    private volatile Consumer<String> storageErrorListener;
    private volatile ColumnCommitListener columnCommitListener;
    volatile BiConsumer<ColumnKey, Long> beforeColumnCommitHookForTest;
    volatile Consumer<ColumnKey> beforeEncodePoolExecuteHookForTest;

    public V22PublishPipeline(
            V22RegionStore store,
            V22BaseCompactor compactor,
            int zstdLevel,
            int publishIntervalSec,
            int encodeThreads,
            String encodeCpuCores) {
        this.store = Objects.requireNonNull(store, "store");
        this.compactor = Objects.requireNonNull(compactor, "compactor");
        this.beatBuffer = new V22BeatStageBuffer(this.store);
        this.zstdLevel = Math.clamp(zstdLevel, 1, 9);
        this.publishIntervalSec = Math.max(0, publishIntervalSec);
        for (int i = 0; i < columnCommitLocks.length; i++) {
            columnCommitLocks[i] = new Object();
        }

        int workers = Math.clamp(encodeThreads, 1, 32);
        var encodeTf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-mctg-v22-encode", encodeCpuCores, Thread.NORM_PRIORITY - 1, true, null);
        this.encodePool = new ThreadPoolExecutor(
                workers, workers, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(512), encodeTf);

        int compactWorkers = Math.clamp(Math.max(2, workers), 2, 8);
        var compactTf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-mctg-v22-compact", encodeCpuCores, Thread.MIN_PRIORITY + 1, true, null);
        this.compactPool = new ThreadPoolExecutor(
                compactWorkers, compactWorkers, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256), compactTf);
        this.compactPool.allowCoreThreadTimeOut(true);

        this.initialReplayedDirtyCount = replayPendingDirtyFromDisk();

        this.maintenanceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "vss-mctg-v22-maint");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
        this.maintenanceScheduler.scheduleWithFixedDelay(
                this::runMaintenanceSafely, 10L, 10L, TimeUnit.SECONDS);

        if (this.publishIntervalSec > 0) {
            this.beatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "vss-mctg-v22-beat");
                t.setDaemon(true);
                return t;
            });
            this.beatScheduler.scheduleAtFixedRate(
                    this::runScheduledBeatSafely,
                    this.publishIntervalSec,
                    this.publishIntervalSec,
                    TimeUnit.SECONDS);
        } else {
            this.beatScheduler = null;
        }
    }

    public Path pendingDirtyFilePath() {
        return store.rootDir().resolve(PENDING_DIRTY_FILE_NAME);
    }

    /** Returns how many persisted {@code pending-dirty.bin} coordinates were automatically replayed on startup. */
    public int initialReplayedDirtyCount() {
        return initialReplayedDirtyCount;
    }

    /**
     * Loads and replays {@code <store.rootDir()>/pending-dirty.bin} (if present) into {@code dirtyQueue}
     * and marks those columns stale in {@link V22RegionStore} until refreshed; safely returns {@code 0}
     * when no file exists or if the file is corrupt.
     */
    public int replayPendingDirtyFromDisk() {
        if (closed.get()) {
            return 0;
        }
        Path file = pendingDirtyFilePath();
        if (!Files.isRegularFile(file)) {
            return 0;
        }
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (IOException e) {
            LSSLogger.warn("[vss-mctg] Failed reading pending-dirty.bin: " + e.getMessage());
            return 0;
        } finally {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
        }
        if (raw.length < 14) {
            return 0;
        }
        try {
            int bodyLen = raw.length - 8;
            long expectedChecksum = ByteBuffer.wrap(raw, bodyLen, 8).order(ByteOrder.BIG_ENDIAN).getLong();
            if (Xxh3Hash64.rawHash(raw, 0, bodyLen) != expectedChecksum) {
                LSSLogger.warn("[vss-mctg] Corrupt pending-dirty.bin checksum; skipping replay");
                return 0;
            }
            WireBytes.Reader r = new WireBytes.Reader(raw, 0, bodyLen);
            if (r.readInt() != PENDING_DIRTY_MAGIC || r.readUnsignedByte() != PENDING_DIRTY_VERSION) {
                return 0;
            }
            int count = r.readVarIntCount("pendingDirtyCount");
            if (count > MAX_PERSISTED_PENDING_DIRTY) {
                return 0;
            }
            List<ColumnKey> keys = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String dim = CdnUrlSchema.normalizeDimSegment(r.readUtf(256));
                int cx = V22Codec.readZigZag(r);
                int cz = V22Codec.readZigZag(r);
                keys.add(new ColumnKey(dim, cx, cz));
            }
            if (r.remaining() != 0) {
                return 0;
            }
            int replayed = 0;
            for (ColumnKey k : keys) {
                store.markStaleReplayColumn(k);
                markDirty(k.dimKey(), k.chunkX(), k.chunkZ());
                replayed++;
            }
            return replayed;
        } catch (Exception badPending) {
            LSSLogger.warn("[vss-mctg] Malformed pending-dirty.bin (" + badPending.getMessage() + "); skipping replay");
            return 0;
        }
    }

    public V22RegionStore store() {
        return store;
    }

    public V22BaseCompactor compactor() {
        return compactor;
    }

    public void setBeatListener(Consumer<BridgeControlWire.Beat15sUpdate> listener) {
        this.beatListener = listener;
    }

    public void setStorageErrorListener(Consumer<String> listener) {
        this.storageErrorListener = listener;
    }

    public void setColumnCommitListener(ColumnCommitListener listener) {
        this.columnCommitListener = listener;
    }

    public boolean isStorageWriteHalted() {
        return storageWriteHalted.get();
    }

    public boolean resumePublishing() {
        return storageWriteHalted.compareAndSet(true, false);
    }

    /**
     * Atomically switches {@link V22RegionStore} to {@code newIdentity}'s isolated directory
     * (without deleting any previous identity directory) and purges all pending/ready queues.
     */
    public long switchIdentity(CdnIdentity newIdentity) throws IOException {
        long nextEpoch = store.switchIdentity(newIdentity);
        clearPendingAndReadyOnEpochChange();
        return nextEpoch;
    }

    /** Clears transient dirty/ready/backoff state after an epoch/identity switch. */
    public void clearPendingAndReadyOnEpochChange() {
        int clearedDeferred = 0;
        synchronized (dirtyLock) {
            for (ColumnKey dk : deferredStagedKeys) {
                workerRunningOrders.remove(dk);
                inFlightColumns.remove(dk);
                clearedDeferred++;
            }
            deferredStagedKeys.clear();
            dirtyQueue.clear();
            polledKeys.clear();
            dirtyWhileInFlight.clear();
            stagedCaptures.clear();
            activeDirectCounts.clear();
            inFlightLiveSeq.clear();
        }
        if (clearedDeferred > 0) {
            activeBackgroundTasks.addAndGet(-clearedDeferred);
        }
        committedLiveSeq.clear();
        compactor.clearBackoffs();
        beatBuffer.clearAll();
    }

    /** Marks {@code (dimKey, chunkX, chunkZ)} dirty in O(1) without blocking gameplay threads. */
    public void markDirty(String dimKey, int chunkX, int chunkZ) {
        if (closed.get() || storageWriteHalted.get() || dimKey == null) {
            return;
        }
        ColumnKey key = new ColumnKey(dimKey, chunkX, chunkZ);
        synchronized (dirtyLock) {
            inFlightLiveSeq.merge(key, liveMutationGen.incrementAndGet(), Math::max);
            if (inFlightColumns.contains(key)) {
                dirtyWhileInFlight.add(key);
            } else {
                dirtyQueue.add(key);
            }
        }
    }

    public long currentLiveColumnSeq(String dimKey, int chunkX, int chunkZ) {
        ColumnKey key = new ColumnKey(dimKey, chunkX, chunkZ);
        return Math.max(committedLiveSeq.getOrDefault(key, 0L), inFlightLiveSeq.getOrDefault(key, 0L));
    }

    public boolean hasLiveColumnActivity(String dimKey, int chunkX, int chunkZ) {
        ColumnKey key = new ColumnKey(dimKey, chunkX, chunkZ);
        synchronized (dirtyLock) {
            return isKeyInFlightOrQueuedLocked(key);
        }
    }

    private boolean isKeyInFlightOrQueuedLocked(ColumnKey key) {
        return dirtyQueue.contains(key)
                || inFlightColumns.contains(key)
                || polledKeys.contains(key)
                || workerRunningOrders.containsKey(key)
                || dirtyWhileInFlight.contains(key)
                || stagedCaptures.containsKey(key)
                || deferredStagedKeys.contains(key)
                || activeDirectCounts.containsKey(key);
    }

    private void cleanupFinishedInFlightSeqLocked(ColumnKey key) {
        if (!isKeyInFlightOrQueuedLocked(key)) {
            inFlightLiveSeq.remove(key);
        }
    }

    public int pendingDirtyCount() {
        synchronized (dirtyLock) {
            return dirtyQueue.size() + dirtyWhileInFlight.size() + stagedCaptures.size();
        }
    }

    /**
     * Polls up to {@code budget} dirty columns ready for main-thread / region-thread snapshot
     * extraction (filtering via {@code canCaptureNow}, e.g., Anti-Xray settled check).
     */
    public List<ColumnKey> pollDirtyBatch(int budget, Predicate<ColumnKey> canCaptureNow) {
        if (shuttingDown.get() || closed.get() || storageWriteHalted.get() || budget <= 0) {
            return List.of();
        }
        List<ColumnKey> out = new ArrayList<>(Math.min(budget, 64));
        synchronized (dirtyLock) {
            if (dirtyQueue.isEmpty()) {
                return List.of();
            }
            Iterator<ColumnKey> it = dirtyQueue.iterator();
            while (out.size() < budget && it.hasNext()) {
                ColumnKey key = it.next();
                if (canCaptureNow != null && !canCaptureNow.test(key)) {
                    continue;
                }
                it.remove();
                if (inFlightColumns.add(key)) {
                    polledKeys.add(key);
                    out.add(key);
                } else {
                    dirtyWhileInFlight.add(key);
                }
            }
        }
        return out;
    }

    /** Releases an acquired {@link ColumnKey} when chunk was unloaded or capture was skipped. */
    public void releaseUnscheduled(ColumnKey key, boolean requeueDirty) {
        if (key == null) return;
        synchronized (dirtyLock) {
            polledKeys.remove(key);
            if (workerRunningOrders.containsKey(key)) {
                if (requeueDirty) {
                    dirtyWhileInFlight.add(key);
                }
                return;
            }
            inFlightColumns.remove(key);
            stagedCaptures.remove(key);
            if (dirtyWhileInFlight.remove(key) || requeueDirty) {
                dirtyQueue.add(key);
            } else {
                cleanupFinishedInFlightSeqLocked(key);
            }
        }
    }

    /**
     * Reserves a strictly monotonic live {@code commitOrder} in O(1) memory under {@code dirtyLock}
     * (zero I/O, non-blocking, safe to invoke inside gameplay/publisher stripe locks).
     */
    public long reserveLiveCommitOrder(ColumnKey key) {
        Objects.requireNonNull(key, "key");
        synchronized (dirtyLock) {
            long order = liveMutationGen.incrementAndGet();
            if (!closed.get() && !storageWriteHalted.get()) {
                inFlightLiveSeq.merge(key, order, Math::max);
            }
            return order;
        }
    }

    public long reserveLiveCommitOrder(String dimKey, int chunkX, int chunkZ) {
        return reserveLiveCommitOrder(new ColumnKey(dimKey, chunkX, chunkZ));
    }

    /** Reclaims {@code inFlightLiveSeq} if a reserved commit order was cancelled before submission. */
    public void releaseReservedCommitOrder(ColumnKey key) {
        if (key == null) return;
        synchronized (dirtyLock) {
            cleanupFinishedInFlightSeqLocked(key);
        }
    }

    public void releaseReservedCommitOrder(String dimKey, int chunkX, int chunkZ) {
        if (dimKey == null) return;
        releaseReservedCommitOrder(new ColumnKey(dimKey, chunkX, chunkZ));
    }

    private Object columnCommitLockFor(ColumnKey key) {
        int h = key.hashCode();
        h ^= (h >>> 16);
        return columnCommitLocks[h & COLUMN_COMMIT_LOCK_MASK];
    }

    /**
     * Submits a live-captured column snapshot (polled or pre-unload) with strict per-column
     * single-flight serialization on {@code encodePool}.
     */
    public boolean submitCapturedColumn(long expectedEpoch, ColumnKey key, V22Codec.ColumnPayload column) {
        return submitCapturedColumn(expectedEpoch, key, column, 0L, 0L);
    }

    /**
     * Submits a live-captured column snapshot bound to an explicit monotonic {@code commitOrder}
     * (reserved via {@link #reserveLiveCommitOrder}, or {@code <= 0L} to allocate automatically).
     */
    public boolean submitCapturedColumn(
            long expectedEpoch,
            ColumnKey key,
            V22Codec.ColumnPayload column,
            long commitOrder) {
        return submitCapturedColumn(expectedEpoch, key, column, commitOrder, 0L);
    }

    /**
     * Submits a live-captured column snapshot carrying an opaque caller {@code sourceSeq} (such as a
     * publisher capture sequence) delivered verbatim to {@link ColumnCommitListener} strictly after
     * true disk commit confirmation.
     */
    public boolean submitCapturedColumn(
            long expectedEpoch,
            ColumnKey key,
            V22Codec.ColumnPayload column,
            long commitOrder,
            long sourceSeq) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(column, "column");

        final boolean wasPolled;
        final long effOrder;
        synchronized (dirtyLock) {
            wasPolled = polledKeys.remove(key);
            if (shuttingDown.get() || closed.get() || storageWriteHalted.get()) {
                if (!workerRunningOrders.containsKey(key)) {
                    inFlightColumns.remove(key);
                    stagedCaptures.remove(key);
                    if ((shuttingDown.get() || closed.get()) && (wasPolled || dirtyWhileInFlight.remove(key))) {
                        dirtyQueue.add(key);
                    } else {
                        dirtyWhileInFlight.remove(key);
                        cleanupFinishedInFlightSeqLocked(key);
                    }
                } else if (shuttingDown.get() || closed.get()) {
                    dirtyWhileInFlight.add(key);
                }
                return false;
            }
            long prevMaxIssued = Math.max(
                    committedLiveSeq.getOrDefault(key, 0L),
                    inFlightLiveSeq.getOrDefault(key, 0L));
            effOrder = commitOrder > 0L ? commitOrder : liveMutationGen.incrementAndGet();
            inFlightLiveSeq.merge(key, effOrder, Math::max);
            if (committedLiveSeq.getOrDefault(key, 0L) >= effOrder) {
                if (!workerRunningOrders.containsKey(key)) {
                    inFlightColumns.remove(key);
                    if (dirtyWhileInFlight.remove(key)) {
                        dirtyQueue.add(key);
                    } else {
                        cleanupFinishedInFlightSeqLocked(key);
                    }
                }
                return true;
            }
            // Only clear pending dirty flags if no newer markDirty / reservation superseded effOrder!
            if (!wasPolled && effOrder >= prevMaxIssued) {
                dirtyQueue.remove(key);
                dirtyWhileInFlight.remove(key);
            }
            Long runningOrder = workerRunningOrders.get(key);
            if (runningOrder != null) {
                if (effOrder >= runningOrder) {
                    StagedCapture prevStaged = stagedCaptures.get(key);
                    if (prevStaged == null || effOrder >= prevStaged.commitOrder()) {
                        stagedCaptures.put(key, new StagedCapture(expectedEpoch, column, effOrder, sourceSeq));
                    }
                }
                return true;
            }
            inFlightColumns.add(key);
            workerRunningOrders.put(key, effOrder);
        }

        Consumer<ColumnKey> preExecHook = beforeEncodePoolExecuteHookForTest;
        if (preExecHook != null) {
            preExecHook.accept(key);
        }

        activeBackgroundTasks.incrementAndGet();
        try {
            encodePool.execute(() -> {
                try {
                    runEncodeLoop(key, expectedEpoch, column, effOrder, sourceSeq);
                    drainDeferredStagedCaptures();
                } finally {
                    activeBackgroundTasks.decrementAndGet();
                }
            });
            return true;
        } catch (RejectedExecutionException saturated) {
            boolean handedToDeferred = false;
            synchronized (dirtyLock) {
                StagedCapture newerStaged = stagedCaptures.get(key);
                if (newerStaged != null && !closed.get() && !storageWriteHalted.get()) {
                    // Preserve acknowledged newer staged snapshot so its caller's return-true contract holds!
                    workerRunningOrders.put(key, newerStaged.commitOrder());
                    inFlightColumns.add(key);
                    if (deferredStagedKeys.add(key)) {
                        handedToDeferred = true;
                    }
                } else {
                    workerRunningOrders.remove(key);
                    stagedCaptures.remove(key);
                    deferredStagedKeys.remove(key);
                    inFlightColumns.remove(key);
                    if (dirtyWhileInFlight.remove(key) || wasPolled) {
                        dirtyQueue.add(key);
                    } else {
                        cleanupFinishedInFlightSeqLocked(key);
                    }
                }
            }
            if (handedToDeferred) {
                tryScheduleDeferredDrain();
            } else {
                activeBackgroundTasks.decrementAndGet();
            }
            return false;
        }
    }

    private void tryScheduleDeferredDrain() {
        if (closed.get() || storageWriteHalted.get()) {
            drainDeferredStagedCaptures();
            return;
        }
        activeBackgroundTasks.incrementAndGet();
        try {
            encodePool.execute(() -> {
                try {
                    drainDeferredStagedCaptures();
                } finally {
                    activeBackgroundTasks.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException ignored) {
            activeBackgroundTasks.decrementAndGet();
            if (closed.get() || storageWriteHalted.get()) {
                drainDeferredStagedCaptures();
            }
        }
    }

    private void drainDeferredStagedCaptures() {
        while (true) {
            final ColumnKey nextKey;
            final StagedCapture nextCap;
            synchronized (dirtyLock) {
                Iterator<ColumnKey> it = deferredStagedKeys.iterator();
                if (!it.hasNext()) {
                    return;
                }
                nextKey = it.next();
                it.remove();
                nextCap = stagedCaptures.remove(nextKey);
                if (nextCap == null || closed.get() || storageWriteHalted.get()) {
                    workerRunningOrders.remove(nextKey);
                    inFlightColumns.remove(nextKey);
                    if (dirtyWhileInFlight.remove(nextKey)) {
                        dirtyQueue.add(nextKey);
                    } else {
                        cleanupFinishedInFlightSeqLocked(nextKey);
                    }
                    activeBackgroundTasks.decrementAndGet();
                    continue;
                }
                workerRunningOrders.put(nextKey, nextCap.commitOrder());
            }
            try {
                runEncodeLoop(
                        nextKey, nextCap.expectedEpoch(), nextCap.column(), nextCap.commitOrder(), nextCap.sourceSeq());
            } finally {
                activeBackgroundTasks.decrementAndGet();
            }
        }
    }

    private void runEncodeLoop(
            ColumnKey key,
            long initialEpoch,
            V22Codec.ColumnPayload initialColumn,
            long initialOrder,
            long initialSourceSeq) {
        long curEpoch = initialEpoch;
        V22Codec.ColumnPayload curCol = initialColumn;
        long curOrder = initialOrder;
        long curSourceSeq = initialSourceSeq;
        while (true) {
            try {
                if (!closed.get() && !storageWriteHalted.get()) {
                    String normDim = CdnUrlSchema.normalizeDimSegment(key.dimKey());
                    encodeAndCommitInternal(curEpoch, normDim, curCol, true, curOrder, curSourceSeq);
                }
            } catch (Throwable t) {
                LSSLogger.warn("[vss-mctg] Unexpected v22 column encode error for " + key + ": " + t.getMessage());
            }
            synchronized (dirtyLock) {
                if (deferredStagedKeys.remove(key)) {
                    // Active worker is already draining this key directly; balance the deferred token!
                    activeBackgroundTasks.decrementAndGet();
                }
                StagedCapture next = stagedCaptures.remove(key);
                if (next != null && !closed.get() && !storageWriteHalted.get()) {
                    curEpoch = next.expectedEpoch();
                    curCol = next.column();
                    curOrder = next.commitOrder();
                    curSourceSeq = next.sourceSeq();
                    workerRunningOrders.put(key, curOrder);
                    continue;
                }
                workerRunningOrders.remove(key);
                inFlightColumns.remove(key);
                if (dirtyWhileInFlight.remove(key)) {
                    dirtyQueue.add(key);
                } else {
                    cleanupFinishedInFlightSeqLocked(key);
                }
                return;
            }
        }
    }

    /**
     * Synchronously encodes and commits a single live column on the caller's worker thread.
     */
    public boolean encodeAndCommitDirect(long expectedEpoch, String dimKey, V22Codec.ColumnPayload column) {
        if (closed.get() || storageWriteHalted.get() || dimKey == null || column == null) {
            return false;
        }
        ColumnKey key = new ColumnKey(dimKey, column.chunkX(), column.chunkZ());
        long order = reserveLiveCommitOrder(key);
        return encodeAndCommitDirectWithOrder(expectedEpoch, dimKey, column, order, 0L);
    }

    /**
     * Synchronously encodes and commits a single live column guarded by {@code commitOrder}
     * (reserved via {@link #reserveLiveCommitOrder}), aborting before disk commit if a newer
     * {@code commitOrder} has already landed via {@code encodePool} or another direct worker.
     */
    public boolean encodeAndCommitDirectWithOrder(
            long expectedEpoch,
            String dimKey,
            V22Codec.ColumnPayload column,
            long commitOrder) {
        return encodeAndCommitDirectWithOrder(expectedEpoch, dimKey, column, commitOrder, 0L);
    }

    /**
     * Synchronously encodes and commits a single live column guarded by {@code commitOrder},
     * carrying an opaque caller {@code sourceSeq} delivered to {@link ColumnCommitListener} strictly
     * after true disk commit confirmation.
     */
    public boolean encodeAndCommitDirectWithOrder(
            long expectedEpoch,
            String dimKey,
            V22Codec.ColumnPayload column,
            long commitOrder,
            long sourceSeq) {
        if (closed.get() || storageWriteHalted.get() || dimKey == null || column == null) {
            return false;
        }
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        ColumnKey key = new ColumnKey(normDim, column.chunkX(), column.chunkZ());
        final long effOrder;
        synchronized (dirtyLock) {
            effOrder = commitOrder > 0L ? commitOrder : liveMutationGen.incrementAndGet();
            activeDirectCounts.merge(key, 1, Integer::sum);
            inFlightLiveSeq.merge(key, effOrder, Math::max);
        }
        try {
            return encodeAndCommitInternal(expectedEpoch, normDim, column, true, effOrder, sourceSeq);
        } finally {
            synchronized (dirtyLock) {
                activeDirectCounts.computeIfPresent(key, (k, v) -> v <= 1 ? null : v - 1);
                long latestInFlight = inFlightLiveSeq.getOrDefault(key, 0L);
                if (committedLiveSeq.getOrDefault(key, 0L) >= effOrder && effOrder >= latestInFlight) {
                    dirtyQueue.remove(key);
                    dirtyWhileInFlight.remove(key);
                    polledKeys.remove(key);
                    if (!workerRunningOrders.containsKey(key) && !deferredStagedKeys.contains(key)) {
                        inFlightColumns.remove(key);
                    }
                }
                cleanupFinishedInFlightSeqLocked(key);
            }
        }
    }

    /**
     * Synchronously encodes and commits a single cold ({@code .mca} / Offscreen) column only if
     * live gameplay has NOT touched the column ({@code observedLiveSeq == currentLiveColumnSeq}
     * and no active delta exists). Prefer {@link #encodeAndCommitBaseBatch} for bulk tiles!
     */
    public boolean encodeAndCommitColdColumn(
            long expectedEpoch,
            String dimKey,
            V22Codec.ColumnPayload column,
            long observedLiveSeq) {
        if (closed.get() || storageWriteHalted.get() || dimKey == null || column == null) {
            return false;
        }
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        ColumnKey key = new ColumnKey(normDim, column.chunkX(), column.chunkZ());
        if (currentLiveColumnSeq(normDim, column.chunkX(), column.chunkZ()) != observedLiveSeq
                || hasLiveColumnActivity(normDim, column.chunkX(), column.chunkZ())
                || (store.hasActiveDelta(normDim, column.chunkX(), column.chunkZ())
                    && !store.isStaleReplayColumn(key))
                || committedLiveSeq.containsKey(key)) {
            return false;
        }
        return encodeAndCommitInternal(expectedEpoch, normDim, column, false, 0L, 0L);
    }

    /**
     * Packs a batch of cold ({@code .mca} / Offscreen) columns belonging to 16×16 Base region
     * {@code (rx16, rz16)} directly into a single {@code .v22r} Base file (merging seamlessly with
     * any prior tiles in the same region under {@code entry.mergeLock}), completely avoiding
     * 256-file {@code .v22c} write amplification and sub-64 fragmentation while skipping any
     * columns already touched by live gameplay!
     */
    public boolean encodeAndCommitBaseBatch(
            long expectedEpoch,
            String dimKey,
            int rx16,
            int rz16,
            List<V22Codec.ColumnPayload> columns) {
        if (closed.get() || storageWriteHalted.get() || dimKey == null || columns == null || columns.isEmpty()) {
            return false;
        }
        if (store.currentEpoch() != expectedEpoch) {
            return false;
        }
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        CdnUrlSchema.validateBaseRegion(rx16, rz16);

        V22RegionStore.RegionEntry entry = store.getOrCreateRegion(normDim, rx16, rz16);
        synchronized (entry.mergeLock) {
            if (closed.get() || storageWriteHalted.get() || store.currentEpoch() != expectedEpoch) {
                return false;
            }
            boolean anyStaleResolved = false;
            Map<Integer, V22Codec.ColumnPayload> filteredOverlay = new TreeMap<>();
            for (V22Codec.ColumnPayload col : columns) {
                if (col == null) continue;
                if (CdnUrlSchema.chunkToBaseCoord(col.chunkX()) != rx16
                        || CdnUrlSchema.chunkToBaseCoord(col.chunkZ()) != rz16) {
                    continue;
                }
                int localIdx = CdnUrlSchema.localChunkIndex(col.chunkX(), col.chunkZ());
                ColumnKey key = new ColumnKey(normDim, col.chunkX(), col.chunkZ());
                // Never overwrite a column that live gameplay in this session is capturing or has committed!
                if (hasLiveColumnActivity(normDim, col.chunkX(), col.chunkZ())
                        || committedLiveSeq.containsKey(key)) {
                    continue;
                }
                if (entry.activeDeltas.containsKey(localIdx)) {
                    if (store.isStaleReplayColumn(key)
                            && refreshStaleActiveDeltaFromCold(expectedEpoch, normDim, rx16, rz16, key, col)) {
                        anyStaleResolved = true;
                    }
                    continue;
                }
                filteredOverlay.put(localIdx, col);
            }
            if (filteredOverlay.isEmpty()) {
                return anyStaleResolved;
            }

            long oldBaseHash = entry.baseHash64;
            V22Codec.BasePayload existingBase = null;
            if (oldBaseHash != 0L) {
                byte[] baseBytes = store.readBlobBytes(V22Codec.KIND_BASE, normDim, rx16, rz16, oldBaseHash);
                if (baseBytes != null) {
                    try {
                        existingBase = V22Codec.decodeBase(baseBytes, oldBaseHash);
                    } catch (RuntimeException badOldBase) {
                        LSSLogger.warn("[vss-mctg] Rebuilding corrupt Base during cold batch for "
                                + normDim + " r(" + rx16 + "," + rz16 + "): " + badOldBase.getMessage());
                    }
                }
            }

            // Re-check live activity right before encoding Base so late live arrivals still win
            for (var it = filteredOverlay.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                int cx = CdnUrlSchema.chunkXFromBase(rx16, e.getKey());
                int cz = CdnUrlSchema.chunkZFromBase(rz16, e.getKey());
                ColumnKey key = new ColumnKey(normDim, cx, cz);
                if (hasLiveColumnActivity(normDim, cx, cz) || committedLiveSeq.containsKey(key)) {
                    it.remove();
                } else if (entry.activeDeltas.containsKey(e.getKey())) {
                    if (store.isStaleReplayColumn(key)
                            && refreshStaleActiveDeltaFromCold(expectedEpoch, normDim, rx16, rz16, key, e.getValue())) {
                        anyStaleResolved = true;
                    }
                    it.remove();
                }
            }
            if (filteredOverlay.isEmpty()) {
                return anyStaleResolved;
            }

            V22Codec.BasePayload merged = V22BaseCompactor.buildMergedBase(rx16, rz16, existingBase, filteredOverlay);
            V22Codec.EncodedBlob encodedBase = V22Codec.encodeBase(merged, zstdLevel);
            if (oldBaseHash != 0L && encodedBase.hash64() == oldBaseHash) {
                for (V22Codec.ColumnPayload col : filteredOverlay.values()) {
                    if (store.clearStaleReplaySlot(normDim, col.chunkX(), col.chunkZ())) {
                        anyStaleResolved = true;
                    }
                }
                return anyStaleResolved;
            }

            long[] mergedColHashes = new long[V22Codec.COLUMNS_PER_BASE];
            synchronized (entry.lock) {
                if (entry.baseHash64 == oldBaseHash && oldBaseHash != 0L) {
                    System.arraycopy(entry.baseColHashes64, 0, mergedColHashes, 0, V22Codec.COLUMNS_PER_BASE);
                }
            }
            if (existingBase != null) {
                boolean missingAnyOld = false;
                for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                    if (existingBase.isColumnPresent(idx)
                            && !filteredOverlay.containsKey(idx)
                            && mergedColHashes[idx] == 0L) {
                        missingAnyOld = true;
                        break;
                    }
                }
                if (missingAnyOld) {
                    long[] derivedOld = V22Codec.deriveBaseColumnHashes(existingBase);
                    for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                        if (mergedColHashes[idx] == 0L && derivedOld[idx] != 0L) {
                            mergedColHashes[idx] = derivedOld[idx];
                        }
                    }
                }
            }
            for (Map.Entry<Integer, V22Codec.ColumnPayload> oe : filteredOverlay.entrySet()) {
                mergedColHashes[oe.getKey()] = V22Codec.computeDeltaHash64(oe.getValue());
            }

            try {
                V22RegionStore.PutBaseOutcome out = store.putBaseDirect(
                        expectedEpoch, normDim, rx16, rz16, encodedBase, merged.presenceBitmap(), mergedColHashes);
                if (!out.committed()) {
                    return false;
                }
                var batchItem = new BridgeControlWire.BaseMergeItem(
                        rx16, rz16, out.oldBaseHash64(), out.newBaseHash64(), new short[0], new long[0]);
                beatBuffer.stageColdBaseBatch(expectedEpoch, normDim, batchItem, out.retainedActiveDeltas());
                return true;
            } catch (IOException ioFailure) {
                handleStorageIoFailure(ioFailure);
                return false;
            }
        }
    }

    private boolean refreshStaleActiveDeltaFromCold(
            long expectedEpoch,
            String normDim,
            int rx16,
            int rz16,
            ColumnKey key,
            V22Codec.ColumnPayload col) {
        if (closed.get() || storageWriteHalted.get() || store.currentEpoch() != expectedEpoch) {
            return false;
        }
        V22Codec.EncodedBlob blob = V22Codec.encodeDelta(col, zstdLevel);
        synchronized (columnCommitLockFor(key)) {
            if (closed.get() || storageWriteHalted.get() || store.currentEpoch() != expectedEpoch) {
                return false;
            }
            if (hasLiveColumnActivity(normDim, col.chunkX(), col.chunkZ())
                    || committedLiveSeq.containsKey(key)
                    || !store.isStaleReplayColumn(key)) {
                return false;
            }
            try {
                V22RegionStore.PutDeltaOutcome out = store.putDelta(
                        expectedEpoch, normDim, col.chunkX(), col.chunkZ(), blob);
                if (out.writtenOrChanged() && store.currentEpoch() == expectedEpoch) {
                    boolean hitThreshold = out.activeDeltaCount() >= compactor.compactDeltaThreshold();
                    beatBuffer.stageCommittedDelta(
                            expectedEpoch, normDim, col.chunkX(), col.chunkZ(), rx16, rz16, hitThreshold);
                }
                return out.writtenOrChanged() || out.deduplicatedSkip();
            } catch (IOException ioFailure) {
                handleStorageIoFailure(ioFailure);
                return false;
            }
        }
    }

    private boolean encodeAndCommitInternal(
            long expectedEpoch,
            String normDim,
            V22Codec.ColumnPayload column,
            boolean isLiveCommit,
            long commitOrder,
            long sourceSeq) {
        if (store.currentEpoch() != expectedEpoch || storageWriteHalted.get()) {
            return false;
        }
        ColumnKey key = new ColumnKey(normDim, column.chunkX(), column.chunkZ());
        if (isLiveCommit && committedLiveSeq.getOrDefault(key, 0L) >= commitOrder) {
            return false;
        }
        V22Codec.EncodedBlob blob = V22Codec.encodeDelta(column, zstdLevel);
        if (store.currentEpoch() != expectedEpoch) {
            return false;
        }
        BiConsumer<ColumnKey, Long> hook = beforeColumnCommitHookForTest;
        if (hook != null) {
            hook.accept(key, commitOrder);
        }
        boolean changed = false;
        boolean diskCommitted = false;
        synchronized (columnCommitLockFor(key)) {
            if (store.currentEpoch() != expectedEpoch || storageWriteHalted.get()) {
                return false;
            }
            if (isLiveCommit) {
                if (committedLiveSeq.getOrDefault(key, 0L) >= commitOrder) {
                    return false;
                }
            } else {
                if (committedLiveSeq.containsKey(key)
                        || (store.hasActiveDelta(normDim, column.chunkX(), column.chunkZ())
                            && !store.isStaleReplayColumn(key))) {
                    return false;
                }
            }
            try {
                V22RegionStore.PutDeltaOutcome out = store.putDelta(
                        expectedEpoch, normDim, column.chunkX(), column.chunkZ(), blob);
                changed = out.writtenOrChanged();
                diskCommitted = (changed || out.deduplicatedSkip()) && store.currentEpoch() == expectedEpoch;
                if (isLiveCommit && diskCommitted) {
                    committedLiveSeq.merge(key, commitOrder, Math::max);
                }
                if (changed) {
                    int rx16 = CdnUrlSchema.chunkToBaseCoord(column.chunkX());
                    int rz16 = CdnUrlSchema.chunkToBaseCoord(column.chunkZ());
                    boolean hitThreshold = out.activeDeltaCount() >= compactor.compactDeltaThreshold();
                    beatBuffer.stageCommittedDelta(
                            expectedEpoch, normDim, column.chunkX(), column.chunkZ(), rx16, rz16, hitThreshold);
                }
            } catch (IOException ioFailure) {
                handleStorageIoFailure(ioFailure);
                return false;
            }
        }
        if (diskCommitted) {
            ColumnCommitListener listener = this.columnCommitListener;
            if (listener != null) {
                try {
                    listener.onColumnCommitted(normDim, column.chunkX(), column.chunkZ(), commitOrder, sourceSeq);
                } catch (Throwable t) {
                    LSSLogger.warn("[vss-mctg] ColumnCommitListener error for " + key + ": " + t.getMessage());
                }
            }
        }
        return changed;
    }

    private void handleStorageIoFailure(IOException ioFailure) {
        if (storageWriteHalted.compareAndSet(false, true)) {
            String msg = "Halted v22 LOD disk writes due to I/O error: " + ioFailure.getMessage();
            LSSLogger.error("[vss-mctg] " + msg, ioFailure);
            Consumer<String> errListener = storageErrorListener;
            if (errListener != null) {
                errListener.accept(msg);
            }
        }
    }

    private void scheduleCompaction(long expectedEpoch, String normDim, int rx16, int rz16) {
        if (closed.get() || store.currentEpoch() != expectedEpoch) {
            return;
        }
        V22RegionStore.RegionKey rk = new V22RegionStore.RegionKey(normDim, rx16, rz16);
        if (!compactor.shouldCompact(normDim, rx16, rz16)) {
            if (compactor.isCoolingDownOrBusy(normDim, rx16, rz16)) {
                // Keep candidate queued across intermediate 15s beats while 30s/60s/300s backoff cools down!
                beatBuffer.addCompactionCandidateIfEpochMatches(expectedEpoch, closed.get(), rk);
            }
            return;
        }
        if (!pendingCompactions.add(rk)) {
            return;
        }
        activeBackgroundTasks.incrementAndGet();
        try {
            compactPool.execute(() -> {
                V22BaseCompactor.CompactionOutcome outcome = V22BaseCompactor.CompactionOutcome.SKIPPED;
                try {
                    if (closed.get() || store.currentEpoch() != expectedEpoch) {
                        return;
                    }
                    V22RegionStore.RegionEntry regionEntry = store.getRegion(normDim, rx16, rz16);
                    if (regionEntry == null) {
                        return;
                    }
                    synchronized (regionEntry.mergeLock) {
                        if (closed.get() || store.currentEpoch() != expectedEpoch) {
                            return;
                        }
                        outcome = compactor.compactRegion(normDim, rx16, rz16);
                        if (outcome.status() == V22BaseCompactor.CompactionStatus.COMPACTED
                                && outcome.mergeItem() != null
                                && store.currentEpoch() == expectedEpoch) {
                            beatBuffer.stageCompactedBase(expectedEpoch, normDim, outcome);
                        }
                    }
                } finally {
                    pendingCompactions.remove(rk);
                    activeBackgroundTasks.decrementAndGet();
                    if (!closed.get() && store.currentEpoch() == expectedEpoch) {
                        if (outcome.status() == V22BaseCompactor.CompactionStatus.FAILED
                                || compactor.shouldCompact(normDim, rx16, rz16)
                                || compactor.isCoolingDownOrBusy(normDim, rx16, rz16)) {
                            // Re-register for a future post-beat scan once backoff expires (no spin-loop!)
                            beatBuffer.addCompactionCandidate(rk);
                        }
                    }
                }
            });
        } catch (RejectedExecutionException saturated) {
            pendingCompactions.remove(rk);
            activeBackgroundTasks.decrementAndGet();
            beatBuffer.addCompactionCandidate(rk);
        }
    }

    /**
     * Atomically swaps and flushes all completed-on-disk Deltas and Base merges into bounded
     * per-dimension {@link BridgeControlWire.Beat15sUpdate} slices, invokes {@link #setBeatListener},
     * and <i>then</i> schedules background Base compactions for regions that crossed threshold.
     */
    public List<BridgeControlWire.Beat15sUpdate> flushReadyBeat() {
        V22BeatStageBuffer.FlushedBeat flushed = beatBuffer.flushAndNotify(this.beatListener);
        if (!flushed.toCompact().isEmpty() && !closed.get()) {
            long curEpoch = store.currentEpoch();
            for (V22RegionStore.RegionKey rk : flushed.toCompact()) {
                scheduleCompaction(curEpoch, rk.dimKey(), rk.regionX(), rk.regionZ());
            }
        }
        return flushed.updates();
    }

    /** Waits up to {@code timeoutMillis} for all active background encode and compaction tasks to finish. */
    public boolean awaitIdle(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
        while (System.nanoTime() < deadline) {
            if (activeBackgroundTasks.get() == 0
                    && pendingCompactions.isEmpty()
                    && encodePool.getQueue().isEmpty()
                    && compactPool.getQueue().isEmpty()) {
                return true;
            }
            Thread.sleep(5L);
        }
        return activeBackgroundTasks.get() == 0 && pendingCompactions.isEmpty();
    }

    static List<BridgeControlWire.Beat15sUpdate> sliceBeatUpdates(
            String dim,
            List<BridgeControlWire.DeltaItem> allDeltas,
            List<BridgeControlWire.BaseMergeItem> allMerges) {
        return V22BeatStageBuffer.sliceBeatUpdates(dim, allDeltas, allMerges);
    }

    void recordReadyDeltaForTest(String dimKey, int chunkX, int chunkZ, long hash64) {
        beatBuffer.recordReadyDeltaForTest(dimKey, chunkX, chunkZ, hash64);
    }

    void recordReadyMergeForTest(String dimKey, BridgeControlWire.BaseMergeItem merge) {
        beatBuffer.recordReadyMergeForTest(dimKey, merge);
    }

    void stageBaseMergeForTest(String dimKey, BridgeControlWire.BaseMergeItem merge) {
        beatBuffer.stageBaseMergeForTest(dimKey, merge);
    }

    void stageRetainedActiveDeltasForTest(String dimKey, List<BridgeControlWire.DeltaItem> retainedActiveDeltas) {
        beatBuffer.stageRetainedActiveDeltasForTest(dimKey, retainedActiveDeltas);
    }

    void beatBufferForTestStageCompacted(
            long expectedEpoch, String dimKey, V22BaseCompactor.CompactionOutcome outcome) {
        beatBuffer.stageCompactedBase(expectedEpoch, CdnUrlSchema.normalizeDimSegment(dimKey), outcome);
    }

    long[] historicalDeltaBitmapForTest(String dimKey, int rx16, int rz16) {
        return beatBuffer.historicalDeltaBitmapForTest(dimKey, rx16, rz16);
    }

    int compactionCandidateCountForTest() {
        return beatBuffer.compactionCandidateCountForTest();
    }

    ThreadPoolExecutor encodePoolForTest() {
        return encodePool;
    }

    private void runScheduledBeatSafely() {
        if (closed.get() || shuttingDown.get()) return;
        try {
            flushReadyBeat();
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] Scheduled 15s beat error: " + t.getMessage());
        }
    }

    private void runMaintenanceSafely() {
        if (closed.get() || shuttingDown.get()) return;
        try {
            store.reapExpiredGraceFiles();
            store.saveIndexIfDirty();
            store.reapHistoricalIdentityDirs();
        } catch (Throwable t) {
            LSSLogger.warn("[vss-mctg] Background v22 store maintenance error: " + t.getMessage());
        }
    }

    private void persistPendingDirtyOnClose() {
        LinkedHashSet<ColumnKey> remaining = new LinkedHashSet<>();
        synchronized (dirtyLock) {
            addBoundedKeys(remaining, dirtyQueue);
            addBoundedKeys(remaining, dirtyWhileInFlight);
            addBoundedKeys(remaining, polledKeys);
            addBoundedKeys(remaining, inFlightColumns);
            addBoundedKeys(remaining, stagedCaptures.keySet());
            addBoundedKeys(remaining, deferredStagedKeys);
        }
        addBoundedKeys(remaining, store.staleReplayColumns);

        Path target = pendingDirtyFilePath();
        if (remaining.isEmpty()) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
            return;
        }
        try {
            Path dir = store.rootDir();
            Files.createDirectories(dir);
            WireBytes.Writer w = new WireBytes.Writer(32 + remaining.size() * 24);
            w.writeInt(PENDING_DIRTY_MAGIC);
            w.writeByte(PENDING_DIRTY_VERSION);
            w.writeVarInt(remaining.size());
            for (ColumnKey k : remaining) {
                w.writeUtf(k.dimKey(), 256);
                V22Codec.writeZigZag(w, k.chunkX());
                V22Codec.writeZigZag(w, k.chunkZ());
            }
            int bodyLen = w.size();
            long checksum = Xxh3Hash64.rawHash(w.internalArray(), 0, bodyLen);
            w.writeLong(checksum);

            Path tmp = dir.resolve(PENDING_DIRTY_FILE_NAME + ".tmp");
            try (FileChannel ch = FileChannel.open(
                    tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer src = ByteBuffer.wrap(w.internalArray(), 0, w.size());
                while (src.hasRemaining()) {
                    ch.write(src);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LSSLogger.warn("[vss-mctg] Failed persisting pending-dirty.bin on close: " + e.getMessage());
        }
    }

    private static void addBoundedKeys(LinkedHashSet<ColumnKey> dst, Iterable<ColumnKey> src) {
        if (dst.size() >= MAX_PERSISTED_PENDING_DIRTY) {
            return;
        }
        for (ColumnKey k : src) {
            if (k != null) {
                dst.add(k);
                if (dst.size() >= MAX_PERSISTED_PENDING_DIRTY) {
                    return;
                }
            }
        }
    }

    @Override
    public void close() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return;
        }
        if (beatScheduler != null) {
            beatScheduler.shutdownNow();
        }
        maintenanceScheduler.shutdownNow();

        // Gracefully drain already-submitted encodePool & compactPool tasks BEFORE setting closed = true!
        encodePool.shutdown();
        compactPool.shutdown();
        long drainMs = Math.max(10L, gracefulDrainTimeoutMillisForTest);
        try {
            if (!encodePool.awaitTermination(drainMs, TimeUnit.MILLISECONDS)) {
                closed.set(true);
                encodePool.shutdownNow();
                encodePool.awaitTermination(500L, TimeUnit.MILLISECONDS);
            }
            if (!compactPool.awaitTermination(GRACEFUL_DRAIN_COMPACT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                closed.set(true);
                compactPool.shutdownNow();
            }
        } catch (InterruptedException ie) {
            closed.set(true);
            encodePool.shutdownNow();
            compactPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // Drain any remaining deferred staged captures synchronously if encodePool finished cleanly
        if (!closed.get() && !storageWriteHalted.get()) {
            drainDeferredStagedCaptures();
        }
        closed.set(true);
        persistPendingDirtyOnClose();
        drainDeferredStagedCaptures();
        store.saveIndexIfDirty();
    }
}
