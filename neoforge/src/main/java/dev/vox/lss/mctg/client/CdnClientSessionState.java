package dev.vox.lss.mctg.client;

import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import dev.vox.lss.common.cdn.V22Codec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

/**
 * Pure in-memory client LOD session state machine (zero HTTP/socket I/O), managing:
 * <ul>
 *   <li>Strict Base-before-Delta serialization per {@code 16×16} region;</li>
 *   <li>Monotonic target sequence numbers and {@code 0L} tombstones across {@code Base A -> B -> A}
 *       reverts, baseline snapshots, and compaction merges;</li>
 *   <li>Engine-readiness parking ({@code waitingForEngineBases}/{@code waitingForEngineDeltas}) so slow Voxy
 *       world-directory switches exceeding 8 fast retries never drop Bases or deferred Deltas;</li>
 *   <li>Strict epoch + in-flight-identity entry guards on {@link #onBaseFinished} and {@link #onDeltaFinished}
 *       preventing late callbacks across {@code A -> B -> A} dimension switches from polluting new state;</li>
 *   <li>Distance-ranked bounded priority queue ({@link #MAX_QUEUED_TASKS}) with farthest-eviction
 *       overflow recovery and O(1) protected-bound 65,536 target pruning.</li>
 * </ul>
 */
final class CdnClientSessionState {
    static final int MAX_QUEUED_TASKS = 4096;
    static final int MAX_OVERFLOW_BASES = 24_576;
    static final int MAX_OVERFLOW_DELTAS = 65_536;
    static final int MAX_WAITING_FOR_ENGINE_BASES = 8192;
    static final int MAX_WAITING_FOR_ENGINE_DELTAS = 16384;
    private static final int MAX_BASE_RETRIES = 6;
    private static final int MAX_DELTA_RETRIES = 4;
    private static final int MAX_SINK_NOT_READY_RETRIES = 8;
    private static final long DELTA_RETRY_BASE_MS = 100L;
    private static final long DELTA_RETRY_MAX_MS = 1_600L;
    private static final long SINK_NOT_READY_BASE_MS = 250L;
    private static final long SINK_NOT_READY_MAX_MS = 2_000L;
    static final int MAX_TRACKED_DELTA_TARGETS = 65_536;
    static final int MAX_TRACKED_BASE_TARGETS = 49_152;
    private static final int DELTA_PRUNE_STEP = 4096;
    private static final int BASE_PRUNE_STEP = 1024;
    static final long OUT_OF_RANGE_HYSTERESIS_MS = 3_000L;
    private static final int MAX_QUARANTINE_BASES = 8_192;
    private static final int MAX_QUARANTINE_DELTAS = 32_768;

    record TaskKey(boolean isBase, String dimKey, int x, int z) {}

    record TargetBase(long hash64, long seq) {
        boolean samePayloadAs(TargetBase other) {
            return other != null && this.hash64 == other.hash64;
        }
    }

    private record BaseTargetRegistration(TargetBase target, boolean wasAlreadyAccepted) {}

    record TargetDelta(long hash64, long seq, boolean clearColumn) {
        TargetDelta(long hash64, long seq) {
            this(hash64, seq, false);
        }

        boolean isLiveTarget() {
            return clearColumn || hash64 != 0L;
        }

        boolean samePayloadAs(TargetDelta other) {
            return other != null
                    && this.clearColumn == other.clearColumn
                    && this.hash64 == other.hash64;
        }
    }

    private <V extends RankedWorkTable.ParkedWork> RankedWorkTable<V22ClientSyncState.RegionKey, V> baseTable() {
        return new RankedWorkTable<>(k -> regionCenter(k.regionX()), k -> regionCenter(k.regionZ()),
                V22ClientSyncState.RegionKey::dimKey, this::rankedDistance);
    }

    private <V extends RankedWorkTable.ParkedWork> RankedWorkTable<TaskKey, V> deltaTable() {
        return new RankedWorkTable<>(TaskKey::x, TaskKey::z, TaskKey::dimKey, this::rankedDistance);
    }

    private static <K, V> LinkedHashMap<K, V> boundedLruMap(int initialCap, int maxEntries) {
        return new LinkedHashMap<>(initialCap, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxEntries;
            }
        };
    }

    private record OverflowBase(
            TargetBase target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) implements RankedWorkTable.ParkedWork {
        OverflowBase(TargetBase target, boolean waitingForEngine, long fallbackWakeAtMs, long parkedAtReadyGen) {
            this(target, waitingForEngine, fallbackWakeAtMs, parkedAtReadyGen, 0, 0, 0L);
        }
    }

    private record OverflowDelta(
            TargetDelta target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) implements RankedWorkTable.ParkedWork {
        OverflowDelta(TargetDelta target, boolean waitingForEngine, long fallbackWakeAtMs, long parkedAtReadyGen) {
            this(target, waitingForEngine, fallbackWakeAtMs, parkedAtReadyGen, 0, 0, 0L);
        }
    }

    private record DeferredDelta(
            TargetDelta target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) {
        DeferredDelta(
                TargetDelta target,
                boolean waitingForEngine,
                long fallbackWakeAtMs,
                long parkedAtReadyGen) {
            this(target, waitingForEngine, fallbackWakeAtMs, parkedAtReadyGen, 0, 0, 0L);
        }
    }

    private record QuarantinedBase(OverflowBase base, long outOfRangeSinceMs) {}

    private record QuarantinedDelta(OverflowDelta delta, long outOfRangeSinceMs) {}

    static final class FetchTask implements Comparable<FetchTask> {
        private final int epoch;
        private final boolean isBase;
        private final String dimKey;
        private final int x;
        private final int z;
        private final long hash64;
        private final long distSq;
        private final int attempt;
        private final int sinkWaitAttempt;
        private final long readyAtMs;
        private final long announceSeq;
        private final boolean clearColumn;
        private volatile boolean cancelled;
        private boolean transferAbandoned;
        private Runnable abortTransfer;

        FetchTask(
                int epoch,
                boolean isBase,
                String dimKey,
                int x,
                int z,
                long hash64,
                long distSq,
                int attempt,
                int sinkWaitAttempt,
                long readyAtMs,
                long announceSeq,
                boolean clearColumn) {
            this.epoch = epoch;
            this.isBase = isBase;
            this.dimKey = dimKey;
            this.x = x;
            this.z = z;
            this.hash64 = hash64;
            this.distSq = distSq;
            this.attempt = attempt;
            this.sinkWaitAttempt = sinkWaitAttempt;
            this.readyAtMs = readyAtMs;
            this.announceSeq = announceSeq;
            this.clearColumn = clearColumn;
        }

        FetchTask(
                int epoch,
                boolean isBase,
                String dimKey,
                int x,
                int z,
                long hash64,
                long distSq,
                int attempt,
                int sinkWaitAttempt,
                long readyAtMs,
                long announceSeq) {
            this(epoch, isBase, dimKey, x, z, hash64, distSq, attempt, sinkWaitAttempt, readyAtMs, announceSeq, false);
        }

        FetchTask(
                int epoch,
                boolean isBase,
                String dimKey,
                int x,
                int z,
                long hash64,
                long distSq,
                int attempt,
                long readyAtMs,
                long announceSeq) {
            this(epoch, isBase, dimKey, x, z, hash64, distSq, attempt, 0, readyAtMs, announceSeq, false);
        }

        int epoch() { return epoch; }
        boolean isBase() { return isBase; }
        String dimKey() { return dimKey; }
        int x() { return x; }
        int z() { return z; }
        long hash64() { return hash64; }
        long distSq() { return distSq; }
        int attempt() { return attempt; }
        int sinkWaitAttempt() { return sinkWaitAttempt; }
        long readyAtMs() { return readyAtMs; }
        long announceSeq() { return announceSeq; }
        boolean clearColumn() { return clearColumn; }

        void markCancelled() {
            this.cancelled = true;
        }

        // The callback only schedules cancellation on an I/O thread.
        synchronized void onTransferAbandoned(Runnable callback) {
            if (transferAbandoned && callback != null) callback.run();
            else abortTransfer = callback;
        }

        synchronized void abandonTransfer() {
            markCancelled();
            transferAbandoned = true;
            if (abortTransfer != null) {
                abortTransfer.run();
                abortTransfer = null;
            }
        }

        boolean isCancelled() {
            return this.cancelled;
        }

        boolean isClearColumn() {
            return !isBase && clearColumn;
        }

        boolean sameDeltaPayloadAs(TargetDelta target) {
            return target != null
                    && !isBase
                    && this.clearColumn == target.clearColumn()
                    && this.hash64 == target.hash64();
        }

        TaskKey key() {
            return new TaskKey(isBase, dimKey, x, z);
        }

        TargetBase targetBase() {
            return new TargetBase(hash64, announceSeq);
        }

        TargetDelta targetDelta() {
            return new TargetDelta(hash64, announceSeq, clearColumn);
        }

        V22ClientSyncState.RegionKey regionKey() {
            int rx = isBase ? x : CdnUrlSchema.chunkToBaseCoord(x);
            int rz = isBase ? z : CdnUrlSchema.chunkToBaseCoord(z);
            return new V22ClientSyncState.RegionKey(dimKey, rx, rz);
        }

        FetchTask withDistSq(long nextDistSq) {
            if (this.distSq == nextDistSq) return this;
            FetchTask updated = new FetchTask(
                    epoch, isBase, dimKey, x, z, hash64, nextDistSq,
                    attempt, sinkWaitAttempt, readyAtMs, announceSeq, clearColumn);
            if (this.cancelled) {
                updated.markCancelled();
            }
            return updated;
        }

        @Override
        public int compareTo(FetchTask o) {
            int cmp = Long.compare(this.distSq, o.distSq);
            if (cmp != 0) return cmp;
            cmp = Boolean.compare(o.isBase, this.isBase); // Base before Delta at equal distance
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.x, o.x);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.z, o.z);
            if (cmp != 0) return cmp;
            cmp = this.dimKey.compareTo(o.dimKey);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.epoch, o.epoch);
            if (cmp != 0) return cmp;
            cmp = Boolean.compare(this.clearColumn, o.clearColumn);
            if (cmp != 0) return cmp;
            cmp = Long.compare(this.hash64, o.hash64);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.attempt, o.attempt);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(this.sinkWaitAttempt, o.sinkWaitAttempt);
            if (cmp != 0) return cmp;
            cmp = Long.compare(this.readyAtMs, o.readyAtMs);
            if (cmp != 0) return cmp;
            return Long.compare(this.announceSeq, o.announceSeq);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof FetchTask o)) return false;
            return epoch == o.epoch
                    && isBase == o.isBase
                    && x == o.x
                    && z == o.z
                    && hash64 == o.hash64
                    && distSq == o.distSq
                    && attempt == o.attempt
                    && sinkWaitAttempt == o.sinkWaitAttempt
                    && readyAtMs == o.readyAtMs
                    && announceSeq == o.announceSeq
                    && clearColumn == o.clearColumn
                    && Objects.equals(dimKey, o.dimKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    epoch, isBase, dimKey, x, z, hash64, distSq,
                    attempt, sinkWaitAttempt, readyAtMs, announceSeq, clearColumn);
        }

        @Override
        public String toString() {
            return "FetchTask[" + (isBase ? "base" : (clearColumn ? "clear" : "delta"))
                    + " dim=" + dimKey + " (" + x + "," + z + ") hash=" + Long.toHexString(hash64)
                    + " attempt=" + attempt + " seq=" + announceSeq + "]";
        }
    }

    final BridgeControlWire.SyncBootstrap bootstrap;
    volatile long activeSwitchGeneration;
    final V22ClientSyncState syncState;
    final String receiptDirectory;
    final int maxStreams;
    final Semaphore streamPermits;
    final AtomicInteger inFlightStreams = new AtomicInteger(0);
    final AtomicBoolean closed = new AtomicBoolean(false);
    final AtomicBoolean codecUnavailableLatched = new AtomicBoolean(false);
    final AtomicLong deltaRetriesEnqueued = new AtomicLong(0L);
    final AtomicLong sinkNotReadyRetries = new AtomicLong(0L);

    private final NavigableSet<FetchTask> queue = new TreeSet<>();
    private final Map<TaskKey, FetchTask> queuedTasks = new HashMap<>();
    private final Map<TaskKey, FetchTask> inFlightTasks = new HashMap<>();
    private final Set<FetchTask> tasksHandedToSink = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<FetchTask> invalidatedInFlightTasks = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<V22ClientSyncState.RegionKey, Integer> inFlightDeltaCountByRegion = new HashMap<>();
    private final Map<V22ClientSyncState.RegionKey, TargetBase> pendingBases = new HashMap<>();
    private final Map<V22ClientSyncState.RegionKey, TargetBase> deferredBases = new HashMap<>();
    private final LinkedHashMap<V22ClientSyncState.RegionKey, Boolean> pendingBaseReplayRegions = new LinkedHashMap<>();
    private final Map<V22ClientSyncState.RegionKey, Map<Long, DeferredDelta>> deferredDeltas = new HashMap<>();
    private final LinkedHashSet<V22ClientSyncState.RegionKey> regionsReadyToReleaseDeferred = new LinkedHashSet<>();
    private int deferredDeltaCount = 0;
    private final Map<TaskKey, TargetDelta> pendingReplacementDeltas = new HashMap<>();
    private final RankedWorkTable<V22ClientSyncState.RegionKey, OverflowBase> overflowBases = baseTable();
    private final RankedWorkTable<V22ClientSyncState.RegionKey, OverflowBase> stagedRetryBases = baseTable();
    private final RankedWorkTable<TaskKey, OverflowDelta> overflowDeltas = deltaTable();
    private final Map<V22ClientSyncState.RegionKey, Set<TaskKey>> overflowDeltasByRegion = new HashMap<>();
    private final RankedWorkTable<V22ClientSyncState.RegionKey, OverflowBase> waitingForEngineBases = baseTable();
    private final RankedWorkTable<TaskKey, OverflowDelta> waitingForEngineDeltas = deltaTable();
    private final Map<V22ClientSyncState.RegionKey, Set<TaskKey>> waitingForEngineDeltasByRegion = new HashMap<>();
    private final LinkedHashMap<V22ClientSyncState.RegionKey, QuarantinedBase> quarantinedBases = new LinkedHashMap<>();
    private final LinkedHashMap<TaskKey, QuarantinedDelta> quarantinedDeltas = new LinkedHashMap<>();
    private final LinkedHashMap<V22ClientSyncState.RegionKey, Long> lastDelta404RevalidatedBase = boundedLruMap(32, 1024);
    private final LinkedHashMap<V22ClientSyncState.RegionKey, Long> lastBase404RevalidatedHash = boundedLruMap(32, 1024);
    private final LinkedHashMap<TaskKey, Long> lastDelta404RevalidatedHash = boundedLruMap(64, 4096);
    private final LinkedHashSet<TaskKey> activeClearColumnKeys = new LinkedHashSet<>();
    private long clearOnlyScanSteps = 0L;
    private final Map<V22ClientSyncState.RegionKey, TargetBase> latestBaseTargets = new LinkedHashMap<>();
    private final Map<TaskKey, TargetDelta> latestDeltaTargets = new LinkedHashMap<>();
    private int nextDeltaPruneThreshold = MAX_TRACKED_DELTA_TARGETS;
    private int nextBasePruneThreshold = MAX_TRACKED_BASE_TARGETS;
    private int nextReplayPruneThreshold = MAX_TRACKED_BASE_TARGETS;
    private int basePruneScanCount = 0;
    private long nextBaseSeq = 0L;
    private long nextDeltaSeq = 0L;
    private long engineReadyGeneration = 0L;

    volatile String activeDimKey;
    volatile int dimEpoch;
    volatile int playerCx;
    volatile int playerCz;
    volatile boolean hasPlayerPos;
    private volatile boolean hasEngineWaiters = false;
    private volatile boolean lastObservedSinkReady = true;
    private int rankedPlayerCx;
    private int rankedPlayerCz;
    private boolean rankedWithPlayerPos;
    private long lastTickNowMs;
    private int lastTickRadiusChunks = -1;
    volatile String lastSentViewDim;
    volatile int lastSentViewRadius = -1;
    volatile long lastViewSyncSentMs;
    volatile int minPrunedRadiusChunks = Integer.MAX_VALUE;
    volatile boolean delta404RevalidationPending = false;

    CdnClientSessionState(BridgeControlWire.SyncBootstrap bootstrap, V22ClientSyncState syncState, int initialEpoch) {
        this.bootstrap = bootstrap;
        this.activeSwitchGeneration = bootstrap.switchGeneration();
        this.syncState = syncState;
        var parent = syncState.syncFile() == null ? null : syncState.syncFile().getParent();
        this.receiptDirectory = parent == null || parent.getFileName() == null ? null : parent.getFileName().toString();
        this.maxStreams = Math.clamp(bootstrap.maxConcurrentStreams(), 1, 64);
        this.streamPermits = new Semaphore(this.maxStreams);
        this.dimEpoch = initialEpoch;
    }

    boolean isLive(int expectedEpoch) {
        return !closed.get() && dimEpoch == expectedEpoch;
    }

    private static V22ClientSyncState.RegionKey regionKeyForDeltaTaskKey(TaskKey tk) {
        return new V22ClientSyncState.RegionKey(
                tk.dimKey(),
                CdnUrlSchema.chunkToBaseCoord(tk.x()),
                CdnUrlSchema.chunkToBaseCoord(tk.z()));
    }

    private static void unlinkRegionDeltaIndexLocked(
            Map<V22ClientSyncState.RegionKey, Set<TaskKey>> byRegion, TaskKey key) {
        V22ClientSyncState.RegionKey rk = regionKeyForDeltaTaskKey(key);
        Set<TaskKey> bucket = byRegion.get(rk);
        if (bucket != null) {
            bucket.remove(key);
            if (bucket.isEmpty()) {
                byRegion.remove(rk);
            }
        }
    }

    private OverflowDelta putIndexedDeltaLocked(
            RankedWorkTable<TaskKey, OverflowDelta> table,
            Map<V22ClientSyncState.RegionKey, Set<TaskKey>> byRegion,
            TaskKey key,
            OverflowDelta next) {
        OverflowDelta prev = table.put(key, next);
        if (prev == null) {
            byRegion.computeIfAbsent(regionKeyForDeltaTaskKey(key), ignored -> new HashSet<>()).add(key);
        }
        if (next.target().clearColumn()) {
            activeClearColumnKeys.add(key);
        } else {
            syncActiveClearColumnKeyLocked(key);
        }
        refreshHasEngineWaitersLocked();
        return prev;
    }

    private OverflowDelta removeIndexedDeltaLocked(
            RankedWorkTable<TaskKey, OverflowDelta> table,
            Map<V22ClientSyncState.RegionKey, Set<TaskKey>> byRegion,
            TaskKey key) {
        OverflowDelta removed = table.remove(key);
        if (removed != null) {
            unlinkRegionDeltaIndexLocked(byRegion, key);
            if (removed.target().clearColumn()) {
                syncActiveClearColumnKeyLocked(key);
            }
            refreshHasEngineWaitersLocked();
        }
        return removed;
    }

    private boolean isEngineWaitSatisfiedLocked(long fallbackWakeAtMs, long parkedAtReadyGen, long nowMs) {
        return lastObservedSinkReady
                && (parkedAtReadyGen < engineReadyGeneration || nowMs >= fallbackWakeAtMs);
    }

    private void refreshHasEngineWaitersLocked() {
        this.hasEngineWaiters = !waitingForEngineBases.isEmpty()
                || !waitingForEngineDeltas.isEmpty()
                || hasOverflowEngineWaitersLocked();
    }

    private boolean hasOverflowEngineWaitersLocked() {
        return overflowBases.hasWaiters() || overflowDeltas.hasWaiters() || stagedRetryBases.hasWaiters();
    }

    private OverflowBase putStagedRetryBaseLocked(
            V22ClientSyncState.RegionKey rk, OverflowBase next) {
        regionsReadyToReleaseDeferred.remove(rk);
        OverflowBase prev = stagedRetryBases.put(rk, next);
        refreshHasEngineWaitersLocked();
        return prev;
    }

    private OverflowBase removeStagedRetryBaseLocked(V22ClientSyncState.RegionKey rk) {
        OverflowBase removed = stagedRetryBases.remove(rk);
        if (removed != null && removed.waitingForEngine()) {
            refreshHasEngineWaitersLocked();
        }
        return removed;
    }

    private boolean hasStoredClearColumnLocked(TaskKey tk) {
        if (tk == null || tk.isBase()) return false;
        FetchTask qt = queuedTasks.get(tk);
        if (qt != null && qt.isClearColumn()) return true;
        OverflowDelta wd = waitingForEngineDeltas.get(tk);
        if (wd != null && wd.target().clearColumn()) return true;
        OverflowDelta od = overflowDeltas.get(tk);
        if (od != null && od.target().clearColumn()) return true;
        TargetDelta rep = pendingReplacementDeltas.get(tk);
        if (rep != null && rep.clearColumn()) return true;
        V22ClientSyncState.RegionKey rk = regionKeyForDeltaTaskKey(tk);
        Map<Long, DeferredDelta> dm = deferredDeltas.get(rk);
        if (dm != null) {
            DeferredDelta dd = dm.get(CdnUrlSchema.packCoords(tk.x(), tk.z()));
            if (dd != null && dd.target().clearColumn()) return true;
        }
        return false;
    }

    private void syncActiveClearColumnKeyLocked(TaskKey key) {
        if (key == null || key.isBase()) return;
        if (hasStoredClearColumnLocked(key)) {
            activeClearColumnKeys.add(key);
        } else {
            activeClearColumnKeys.remove(key);
        }
    }

    private OverflowDelta putWaitingDeltaEntryLocked(TaskKey key, OverflowDelta next) {
        return putIndexedDeltaLocked(waitingForEngineDeltas, waitingForEngineDeltasByRegion, key, next);
    }

    private OverflowDelta removeWaitingDeltaEntryLocked(TaskKey key) {
        return removeIndexedDeltaLocked(waitingForEngineDeltas, waitingForEngineDeltasByRegion, key);
    }

    private OverflowBase putOverflowBaseEntryLocked(
            V22ClientSyncState.RegionKey rk, OverflowBase next) {
        OverflowBase prev = overflowBases.put(rk, next);
        refreshHasEngineWaitersLocked();
        return prev;
    }

    private OverflowBase removeOverflowBaseEntryLocked(V22ClientSyncState.RegionKey rk) {
        OverflowBase removed = overflowBases.remove(rk);
        if (removed != null && removed.waitingForEngine()) {
            refreshHasEngineWaitersLocked();
        }
        return removed;
    }

    private OverflowDelta putOverflowDeltaEntryLocked(TaskKey key, OverflowDelta next) {
        return putIndexedDeltaLocked(overflowDeltas, overflowDeltasByRegion, key, next);
    }

    private OverflowDelta removeOverflowDeltaEntryLocked(TaskKey key) {
        return removeIndexedDeltaLocked(overflowDeltas, overflowDeltasByRegion, key);
    }

    private boolean hasInFlightSinkBaseLocked(V22ClientSyncState.RegionKey rk) {
        FetchTask b = inFlightTasks.get(new TaskKey(true, rk.dimKey(), rk.regionX(), rk.regionZ()));
        return b != null && tasksHandedToSink.contains(b);
    }

    private boolean hasQueuedOrParkedBaseLocked(V22ClientSyncState.RegionKey rk) {
        return pendingBases.containsKey(rk)
                || deferredBases.containsKey(rk)
                || overflowBases.containsKey(rk)
                || stagedRetryBases.containsKey(rk)
                || waitingForEngineBases.containsKey(rk)
                || quarantinedBases.containsKey(rk)
                || hasInFlightSinkBaseLocked(rk);
    }

    private boolean hasUnappliedTargetBaseLocked(V22ClientSyncState.RegionKey rk) {
        if (pendingBaseReplayRegions.containsKey(rk)
                || syncState.needsBaseReplay(rk.dimKey(), rk.regionX(), rk.regionZ())) {
            return true;
        }
        TargetBase latest = latestBaseTargets.get(rk);
        return latest != null
                && latest.hash64() != 0L
                && syncState.getBaseHash(rk.dimKey(), rk.regionX(), rk.regionZ()) != latest.hash64();
    }

    private boolean hasUnappliedBaseLocked(V22ClientSyncState.RegionKey rk) {
        return hasQueuedOrParkedBaseLocked(rk)
                || hasUnappliedTargetBaseLocked(rk);
    }

    private boolean isCurrentBaseTargetLocked(V22ClientSyncState.RegionKey rk, TargetBase candidate) {
        if (candidate == null || candidate.hash64() == 0L) return false;
        TargetBase latest = latestBaseTargets.get(rk);
        return latest != null
                && latest.hash64() != 0L
                && latest.seq() == candidate.seq()
                && latest.hash64() == candidate.hash64();
    }

    private boolean isCurrentBaseTaskLocked(FetchTask task) {
        if (!task.isBase()) return true;
        TargetBase latest = latestBaseTargets.get(task.regionKey());
        return latest != null
                && latest.hash64() != 0L
                && latest.seq() == task.announceSeq()
                && latest.hash64() == task.hash64();
    }

    private boolean isCurrentDeltaTargetLocked(TaskKey deltaKey, TargetDelta candidate) {
        if (candidate == null || !candidate.isLiveTarget()) return false;
        TargetDelta latest = latestDeltaTargets.get(deltaKey);
        return latest != null
                && latest.isLiveTarget()
                && latest.clearColumn() == candidate.clearColumn()
                && latest.seq() == candidate.seq()
                && latest.hash64() == candidate.hash64();
    }

    private boolean isCurrentDeltaTaskLocked(FetchTask task) {
        if (task.isBase()) return true;
        TargetDelta latest = latestDeltaTargets.get(task.key());
        return latest != null
                && latest.isLiveTarget()
                && latest.clearColumn() == task.clearColumn()
                && latest.seq() == task.announceSeq()
                && latest.hash64() == task.hash64();
    }

    private boolean needsDeltaTargetInSyncStateLocked(
            String dimKey, int cx, int cz, TargetDelta target) {
        if (target == null || !target.isLiveTarget()) {
            return false;
        }
        if (target.clearColumn()) {
            int rx = CdnUrlSchema.chunkToBaseCoord(cx);
            int rz = CdnUrlSchema.chunkToBaseCoord(cz);
            return syncState.getBaseHash(dimKey, rx, rz) == 0L
                    && syncState.hasDirtyOrAppliedDelta(dimKey, cx, cz);
        }
        return syncState.needsDelta(dimKey, cx, cz, target.hash64());
    }

    private boolean needsDeltaTaskInSyncStateLocked(FetchTask task) {
        return needsDeltaTargetInSyncStateLocked(
                task.dimKey(), task.x(), task.z(), task.targetDelta());
    }

    private void putDeferredDeltaLocked(
            V22ClientSyncState.RegionKey rk, TaskKey deltaKey, TargetDelta target) {
        putDeferredDeltaLocked(rk, deltaKey, target, false, 0L, 0L, 0, 0, 0L);
    }

    private void putDeferredDeltaLocked(
            V22ClientSyncState.RegionKey rk,
            TaskKey deltaKey,
            TargetDelta target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen) {
        putDeferredDeltaLocked(
                rk, deltaKey, target, waitingForEngine, fallbackWakeAtMs, parkedAtReadyGen, 0, 0, 0L);
    }

    private void putDeferredDeltaLocked(
            V22ClientSyncState.RegionKey rk,
            TaskKey deltaKey,
            TargetDelta target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) {
        if (!isCurrentDeltaTargetLocked(deltaKey, target)) {
            return;
        }
        Map<Long, DeferredDelta> map = deferredDeltas.computeIfAbsent(rk, ignored -> new HashMap<>());
        long packed = CdnUrlSchema.packCoords(deltaKey.x(), deltaKey.z());
        DeferredDelta prev = map.get(packed);
        if (prev == null) {
            map.put(
                    packed,
                    new DeferredDelta(
                            target,
                            waitingForEngine,
                            fallbackWakeAtMs,
                            parkedAtReadyGen,
                            attempt,
                            sinkWaitAttempt,
                            readyAtMs));
            deferredDeltaCount++;
        } else if (target.seq() >= prev.target().seq()) {
            boolean keepWait = waitingForEngine;
            long keepWake = fallbackWakeAtMs;
            long keepGen = parkedAtReadyGen;
            int keepAttempt = attempt;
            int keepSinkWait = sinkWaitAttempt;
            long keepReadyAt = readyAtMs;
            if (prev.target().samePayloadAs(target)) {
                if (!keepWait && prev.waitingForEngine()) {
                    keepWait = true;
                    keepWake = prev.fallbackWakeAtMs();
                    keepGen = prev.parkedAtReadyGen();
                }
                if (keepAttempt == 0 && keepSinkWait == 0 && keepReadyAt == 0L) {
                    keepAttempt = prev.attempt();
                    keepSinkWait = prev.sinkWaitAttempt();
                    keepReadyAt = prev.readyAtMs();
                }
            }
            map.put(
                    packed,
                    new DeferredDelta(
                            target, keepWait, keepWake, keepGen, keepAttempt, keepSinkWait, keepReadyAt));
        }
        if (target.clearColumn()) {
            activeClearColumnKeys.add(deltaKey);
        } else {
            syncActiveClearColumnKeyLocked(deltaKey);
        }
    }

    private void removeDeferredDeltaSlotLocked(V22ClientSyncState.RegionKey rk, long packedCoords) {
        Map<Long, DeferredDelta> defMap = deferredDeltas.get(rk);
        if (defMap != null) {
            DeferredDelta removed = defMap.remove(packedCoords);
            if (removed != null) {
                deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                if (defMap.isEmpty()) {
                    deferredDeltas.remove(rk);
                    regionsReadyToReleaseDeferred.remove(rk);
                }
                if (removed.target().clearColumn()) {
                    syncActiveClearColumnKeyLocked(new TaskKey(
                            false,
                            rk.dimKey(),
                            CdnUrlSchema.unpackX(packedCoords),
                            CdnUrlSchema.unpackZ(packedCoords)));
                }
            }
        }
    }

    private Map<Long, DeferredDelta> takeDeferredRegionMapLocked(V22ClientSyncState.RegionKey rk) {
        regionsReadyToReleaseDeferred.remove(rk);
        Map<Long, DeferredDelta> waiting = deferredDeltas.remove(rk);
        if (waiting != null && !waiting.isEmpty()) {
            deferredDeltaCount = Math.max(0, deferredDeltaCount - waiting.size());
            for (var e : waiting.entrySet()) {
                if (e.getValue().target().clearColumn()) {
                    long packed = e.getKey();
                    syncActiveClearColumnKeyLocked(new TaskKey(
                            false,
                            rk.dimKey(),
                            CdnUrlSchema.unpackX(packed),
                            CdnUrlSchema.unpackZ(packed)));
                }
            }
        }
        return waiting;
    }

    private boolean isInDeferredDeltasLocked(TaskKey deltaKey) {
        V22ClientSyncState.RegionKey rk = new V22ClientSyncState.RegionKey(
                deltaKey.dimKey(),
                CdnUrlSchema.chunkToBaseCoord(deltaKey.x()),
                CdnUrlSchema.chunkToBaseCoord(deltaKey.z()));
        Map<Long, DeferredDelta> map = deferredDeltas.get(rk);
        return map != null && map.containsKey(CdnUrlSchema.packCoords(deltaKey.x(), deltaKey.z()));
    }

    private void pruneLatestDeltaTargetsIfOversizedLocked(TaskKey protectedKey) {
        int size = latestDeltaTargets.size();
        if (size <= MAX_TRACKED_DELTA_TARGETS) {
            nextDeltaPruneThreshold = MAX_TRACKED_DELTA_TARGETS;
            return;
        }
        int maxProtected = queuedTasks.size()
                + inFlightTasks.size()
                + overflowDeltas.size()
                + pendingReplacementDeltas.size()
                + waitingForEngineDeltas.size()
                + deferredDeltaCount;
        if (size - maxProtected < DELTA_PRUNE_STEP) {
            return;
        }
        if (size <= nextDeltaPruneThreshold) {
            return;
        }
        int targetCap = MAX_TRACKED_DELTA_TARGETS / 2;
        var it = latestDeltaTargets.entrySet().iterator();
        while (it.hasNext() && latestDeltaTargets.size() > targetCap) {
            TaskKey tk = it.next().getKey();
            if (tk.equals(protectedKey)) {
                continue;
            }
            if (!queuedTasks.containsKey(tk)
                    && !inFlightTasks.containsKey(tk)
                    && !overflowDeltas.containsKey(tk)
                    && !pendingReplacementDeltas.containsKey(tk)
                    && !waitingForEngineDeltas.containsKey(tk)
                    && !isInDeferredDeltasLocked(tk)) {
                quarantinedDeltas.remove(tk);
                it.remove();
            }
        }
        int after = latestDeltaTargets.size();
        nextDeltaPruneThreshold = after <= MAX_TRACKED_DELTA_TARGETS
                ? MAX_TRACKED_DELTA_TARGETS
                : after + DELTA_PRUNE_STEP;
    }

    private boolean isActiveBaseRegionLocked(V22ClientSyncState.RegionKey rk) {
        TaskKey baseKey = new TaskKey(true, rk.dimKey(), rk.regionX(), rk.regionZ());
        return pendingBases.containsKey(rk)
                || deferredBases.containsKey(rk)
                || overflowBases.containsKey(rk)
                || stagedRetryBases.containsKey(rk)
                || waitingForEngineBases.containsKey(rk)
                || quarantinedBases.containsKey(rk)
                || queuedTasks.containsKey(baseKey)
                || inFlightTasks.containsKey(baseKey);
    }

    private void markPendingBaseReplayLocked(V22ClientSyncState.RegionKey rk) {
        regionsReadyToReleaseDeferred.remove(rk);
        pendingBaseReplayRegions.remove(rk);
        pendingBaseReplayRegions.put(rk, Boolean.TRUE);
        int size = pendingBaseReplayRegions.size();
        if (size <= MAX_TRACKED_BASE_TARGETS) {
            nextReplayPruneThreshold = MAX_TRACKED_BASE_TARGETS;
            return;
        }
        if (size <= nextReplayPruneThreshold) {
            return;
        }
        int targetCap = MAX_TRACKED_BASE_TARGETS - BASE_PRUNE_STEP;
        int needRemove = size - targetCap;
        if (needRemove <= 0) {
            return;
        }
        basePruneScanCount++;
        record ReplayEvictCand(
                V22ClientSyncState.RegionKey rk, boolean otherDim, long distSq, int order) {}
        List<ReplayEvictCand> cands = new ArrayList<>();
        int ord = 0;
        for (V22ClientSyncState.RegionKey k : pendingBaseReplayRegions.keySet()) {
            ord++;
            if (k.equals(rk) || isActiveBaseRegionLocked(k)) {
                continue;
            }
            boolean otherDim = activeDimKey != null && !activeDimKey.equals(k.dimKey());
            long dist = (!otherDim && hasPlayerPos) ? regionDistSq(k.regionX(), k.regionZ()) : 0L;
            cands.add(new ReplayEvictCand(k, otherDim, dist, ord));
        }
        cands.sort((a, b) -> {
            if (a.otherDim() != b.otherDim()) {
                return a.otherDim() ? -1 : 1;
            }
            if (!a.otherDim() && hasPlayerPos) {
                int c = Long.compare(b.distSq(), a.distSq());
                if (c != 0) return c;
            }
            return Integer.compare(a.order(), b.order());
        });
        int limit = Math.min(needRemove, cands.size());
        for (int i = 0; i < limit; i++) {
            V22ClientSyncState.RegionKey victim = cands.get(i).rk();
            pendingBaseReplayRegions.remove(victim);
            latestBaseTargets.remove(victim);
            syncState.invalidateRegion(victim.dimKey(), victim.regionX(), victim.regionZ());
        }
        int after = pendingBaseReplayRegions.size();
        nextReplayPruneThreshold = after <= MAX_TRACKED_BASE_TARGETS
                ? MAX_TRACKED_BASE_TARGETS
                : after + BASE_PRUNE_STEP;
    }

    private boolean isActiveInWindowBaseRegionLocked(V22ClientSyncState.RegionKey rk) {
        TaskKey baseKey = new TaskKey(true, rk.dimKey(), rk.regionX(), rk.regionZ());
        return pendingBases.containsKey(rk)
                || deferredBases.containsKey(rk)
                || overflowBases.containsKey(rk)
                || stagedRetryBases.containsKey(rk)
                || waitingForEngineBases.containsKey(rk)
                || queuedTasks.containsKey(baseKey)
                || inFlightTasks.containsKey(baseKey);
    }

    private void pruneLatestBaseTargetsIfOversizedLocked(V22ClientSyncState.RegionKey protectedRk) {
        int size = latestBaseTargets.size();
        if (size <= MAX_TRACKED_BASE_TARGETS) {
            nextBasePruneThreshold = MAX_TRACKED_BASE_TARGETS;
            return;
        }
        int maxProtected = pendingBases.size()
                + deferredBases.size()
                + overflowBases.size()
                + stagedRetryBases.size()
                + waitingForEngineBases.size()
                + queuedTasks.size()
                + inFlightTasks.size();
        if (size - maxProtected < BASE_PRUNE_STEP) {
            return;
        }
        if (size <= nextBasePruneThreshold) {
            return;
        }
        basePruneScanCount++;

        // Pass 1: reclaim non-active, already-synced Base target entries first (preserving pendingBaseReplayRegions!)
        int targetCap = MAX_TRACKED_BASE_TARGETS / 2;
        var it = latestBaseTargets.entrySet().iterator();
        while (it.hasNext() && latestBaseTargets.size() > targetCap) {
            V22ClientSyncState.RegionKey rk = it.next().getKey();
            if (rk.equals(protectedRk)) {
                continue;
            }
            if (!isActiveBaseRegionLocked(rk) && !hasUnappliedTargetBaseLocked(rk)) {
                it.remove();
            }
        }

        // Pass 2: if > MAX_TRACKED_BASE_TARGETS permanently failed/replay-stalled inactive entries remain, evict
        // farthest (or non-active-dim / oldest) down to MAX_TRACKED_BASE_TARGETS - BASE_PRUNE_STEP and sync-remove
        // pendingBaseReplayRegions while invalidating syncState & recording dimsWithPrunedReplayRegions!
        if (latestBaseTargets.size() > MAX_TRACKED_BASE_TARGETS) {
            int pass2Cap = MAX_TRACKED_BASE_TARGETS - BASE_PRUNE_STEP;
            int needRemove = latestBaseTargets.size() - pass2Cap;
            if (needRemove > 0) {
                record EvictCand(V22ClientSyncState.RegionKey rk, boolean otherDim, long distSq, long seq) {}
                List<EvictCand> evictable = new ArrayList<>();
                for (var e : latestBaseTargets.entrySet()) {
                    V22ClientSyncState.RegionKey rk = e.getKey();
                    if (rk.equals(protectedRk) || isActiveInWindowBaseRegionLocked(rk)) {
                        continue;
                    }
                    boolean otherDim = activeDimKey != null && !activeDimKey.equals(rk.dimKey());
                    long dist = (!otherDim && hasPlayerPos) ? regionDistSq(rk.regionX(), rk.regionZ()) : 0L;
                    evictable.add(new EvictCand(rk, otherDim, dist, e.getValue().seq()));
                }
                evictable.sort((a, b) -> {
                    if (a.otherDim() != b.otherDim()) {
                        return a.otherDim() ? -1 : 1;
                    }
                    if (!a.otherDim() && hasPlayerPos) {
                        int c = Long.compare(b.distSq(), a.distSq());
                        if (c != 0) return c;
                    }
                    return Long.compare(a.seq(), b.seq());
                });
                int limit = Math.min(needRemove, evictable.size());
                for (int i = 0; i < limit; i++) {
                    V22ClientSyncState.RegionKey victim = evictable.get(i).rk();
                    quarantinedBases.remove(victim);
                    boolean wasUnapplied = hasUnappliedTargetBaseLocked(victim);
                    TargetBase removedTarget = latestBaseTargets.remove(victim);
                    boolean removedReplay = pendingBaseReplayRegions.remove(victim) != null;
                    if (wasUnapplied
                            || removedReplay
                            || (removedTarget != null
                                && removedTarget.hash64() != 0L
                                && syncState.getBaseHash(
                                        victim.dimKey(), victim.regionX(), victim.regionZ())
                                    != removedTarget.hash64())) {
                        syncState.invalidateRegion(victim.dimKey(), victim.regionX(), victim.regionZ());
                    }
                }
            }
        }

        int after = latestBaseTargets.size();
        nextBasePruneThreshold = after <= MAX_TRACKED_BASE_TARGETS
                ? MAX_TRACKED_BASE_TARGETS
                : after + BASE_PRUNE_STEP;
        int replayAfter = pendingBaseReplayRegions.size();
        nextReplayPruneThreshold = replayAfter <= MAX_TRACKED_BASE_TARGETS
                ? MAX_TRACKED_BASE_TARGETS
                : replayAfter + BASE_PRUNE_STEP;
    }

    private BaseTargetRegistration registerBaseTargetAndRevokeSupersededLocked(
            V22ClientSyncState.RegionKey rk, TaskKey baseKey, long targetBaseHash) {
        boolean wasAlreadyAccepted = queuedTasks.containsKey(baseKey)
                || overflowBases.containsKey(rk)
                || stagedRetryBases.containsKey(rk)
                || waitingForEngineBases.containsKey(rk)
                || quarantinedBases.containsKey(rk)
                || pendingBases.containsKey(rk)
                || deferredBases.containsKey(rk);
        TargetBase prev = latestBaseTargets.get(rk);
        if (targetBaseHash == 0L) {
            lastBase404RevalidatedHash.remove(rk);
            lastDelta404RevalidatedBase.remove(rk);
            if ((prev != null && prev.hash64() != 0L)
                    || wasAlreadyAccepted
                    || inFlightTasks.containsKey(baseKey)) {
                TargetBase tombstone = new TargetBase(0L, ++nextBaseSeq);
                latestBaseTargets.put(rk, tombstone);
                revokeSupersededBaseTasksLocked(rk, baseKey, null);
                return new BaseTargetRegistration(tombstone, wasAlreadyAccepted);
            }
            return new BaseTargetRegistration(prev, wasAlreadyAccepted);
        }
        if (prev == null || prev.hash64() != targetBaseHash) {
            Long prevRevalBase = lastBase404RevalidatedHash.get(rk);
            if (prevRevalBase != null && prevRevalBase != targetBaseHash) {
                lastBase404RevalidatedHash.remove(rk);
            }
            Long prevDeltaRevalBase = lastDelta404RevalidatedBase.get(rk);
            if (prevDeltaRevalBase != null && prevDeltaRevalBase != targetBaseHash) {
                lastDelta404RevalidatedBase.remove(rk);
            }
        }
        if (prev != null && prev.hash64() == targetBaseHash) {
            OverflowBase existingOv = overflowBases.get(rk);
            if (existingOv != null && existingOv.waitingForEngine()
                    && existingOv.target().hash64() == targetBaseHash
                    && !isEngineWaitSatisfiedLocked(
                            existingOv.fallbackWakeAtMs(), existingOv.parkedAtReadyGen(), 0L)) {
                TargetBase refreshed = new TargetBase(targetBaseHash, ++nextBaseSeq);
                latestBaseTargets.put(rk, refreshed);
                putOverflowBaseEntryLocked(
                        rk,
                        new OverflowBase(
                                refreshed,
                                true,
                                existingOv.fallbackWakeAtMs(),
                                existingOv.parkedAtReadyGen(),
                                existingOv.attempt(),
                                existingOv.sinkWaitAttempt(),
                                existingOv.readyAtMs()));
                return new BaseTargetRegistration(refreshed, true);
            }
            OverflowBase existingStaged = stagedRetryBases.get(rk);
            if (existingStaged != null && existingStaged.waitingForEngine()
                    && existingStaged.target().hash64() == targetBaseHash
                    && !isEngineWaitSatisfiedLocked(
                            existingStaged.fallbackWakeAtMs(), existingStaged.parkedAtReadyGen(), 0L)) {
                TargetBase refreshed = new TargetBase(targetBaseHash, ++nextBaseSeq);
                latestBaseTargets.put(rk, refreshed);
                putStagedRetryBaseLocked(
                        rk,
                        new OverflowBase(
                                refreshed,
                                true,
                                existingStaged.fallbackWakeAtMs(),
                                existingStaged.parkedAtReadyGen(),
                                existingStaged.attempt(),
                                existingStaged.sinkWaitAttempt(),
                                existingStaged.readyAtMs()));
                return new BaseTargetRegistration(refreshed, true);
            }
            return new BaseTargetRegistration(prev, wasAlreadyAccepted);
        }
        TargetBase next = new TargetBase(targetBaseHash, ++nextBaseSeq);
        latestBaseTargets.put(rk, next);
        revokeSupersededBaseTasksLocked(rk, baseKey, next);
        return new BaseTargetRegistration(next, wasAlreadyAccepted);
    }

    private void revokeSupersededBaseTasksLocked(
            V22ClientSyncState.RegionKey rk, TaskKey baseKey, TargetBase keepTarget) {
        FetchTask oldQueued = queuedTasks.get(baseKey);
        if (oldQueued != null && (keepTarget == null
                || oldQueued.hash64() != keepTarget.hash64()
                || oldQueued.announceSeq() != keepTarget.seq())) {
            oldQueued.markCancelled();
            queuedTasks.remove(baseKey, oldQueued);
            queue.remove(oldQueued);
        }
        OverflowBase ov = overflowBases.get(rk);
        if (ov != null && (keepTarget == null || !ov.target().equals(keepTarget))) {
            removeOverflowBaseEntryLocked(rk);
        }
        OverflowBase staged = stagedRetryBases.get(rk);
        if (staged != null && (keepTarget == null || !staged.target().equals(keepTarget))) {
            removeStagedRetryBaseLocked(rk);
        }
        OverflowBase wb = waitingForEngineBases.get(rk);
        if (wb != null && (keepTarget == null || !wb.target().equals(keepTarget))) {
            waitingForEngineBases.remove(rk);
            refreshHasEngineWaitersLocked();
        }
        QuarantinedBase qb = quarantinedBases.get(rk);
        if (qb != null && (keepTarget == null || !qb.base().target().equals(keepTarget))) {
            quarantinedBases.remove(rk);
        }
        TargetBase def = deferredBases.get(rk);
        if (def != null && (keepTarget == null || !def.equals(keepTarget))) {
            deferredBases.remove(rk);
        }
        TargetBase pend = pendingBases.get(rk);
        if (pend != null && (keepTarget == null || !pend.equals(keepTarget))) {
            pendingBases.remove(rk);
        }
        FetchTask inFlight = inFlightTasks.get(baseKey);
        if (inFlight != null
                && (keepTarget == null
                    || inFlight.hash64() != keepTarget.hash64()
                    || inFlight.announceSeq() != keepTarget.seq())) {
            inFlight.markCancelled();
            if (!tasksHandedToSink.contains(inFlight)) {
                // Still in HTTP (never handed to Voxy sink): detach immediately so A -> B -> A needs 0 re-fetch!
                inFlightTasks.remove(baseKey, inFlight);
                invalidatedInFlightTasks.remove(inFlight);
            } else {
                invalidatedInFlightTasks.add(inFlight);
            }
        }
    }

    private void invalidateInFlightDeltasInRegionLocked(V22ClientSyncState.RegionKey rk) {
        if (inFlightDeltaCountByRegion.getOrDefault(rk, 0) <= 0) {
            return;
        }
        for (FetchTask t : inFlightTasks.values()) {
            if (!t.isBase() && rk.equals(t.regionKey())) {
                t.markCancelled();
                invalidatedInFlightTasks.add(t);
            }
        }
    }

    private boolean revokeAbsentRegionDeltasLocked(
            String dimKey,
            int rx,
            int rz,
            V22ClientSyncState.RegionKey rk,
            long[] presentMask,
            boolean keepActiveClearTargets) {
        boolean anySinkTouchedByRevokedDelta = false;
        boolean hasAnyDeltaState = !latestDeltaTargets.isEmpty()
                || !queuedTasks.isEmpty()
                || !inFlightTasks.isEmpty()
                || !overflowDeltas.isEmpty()
                || !waitingForEngineDeltas.isEmpty()
                || !quarantinedDeltas.isEmpty()
                || !pendingReplacementDeltas.isEmpty()
                || deferredDeltas.containsKey(rk);
        if (!hasAnyDeltaState) {
            return false;
        }
        boolean waiterRemoved = false;
        for (int localIdx = 0; localIdx < V22Codec.COLUMNS_PER_BASE; localIdx++) {
            if ((presentMask[localIdx >>> 6] & (1L << (localIdx & 63))) != 0L) {
                continue;
            }
            int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
            int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
            TaskKey deltaKey = new TaskKey(false, dimKey, cx, cz);
            TargetDelta curTarget = latestDeltaTargets.get(deltaKey);
            if (keepActiveClearTargets && curTarget != null && curTarget.clearColumn()) {
                continue;
            }
            Map<Long, DeferredDelta> defMap = deferredDeltas.get(rk);
            long packed = CdnUrlSchema.packCoords(cx, cz);
            boolean inDef = defMap != null && defMap.containsKey(packed);
            FetchTask inFlight = inFlightTasks.get(deltaKey);
            boolean tracked = (curTarget != null && curTarget.isLiveTarget())
                    || inDef
                    || queuedTasks.containsKey(deltaKey)
                    || inFlight != null
                    || overflowDeltas.containsKey(deltaKey)
                    || waitingForEngineDeltas.containsKey(deltaKey)
                    || quarantinedDeltas.containsKey(deltaKey)
                    || pendingReplacementDeltas.containsKey(deltaKey);
            if (!tracked) {
                continue;
            }
            if (inFlight != null) {
                inFlight.markCancelled();
                if (tasksHandedToSink.contains(inFlight)) {
                    anySinkTouchedByRevokedDelta = true;
                    syncState.invalidateDelta(dimKey, cx, cz);
                }
            }
            latestDeltaTargets.put(deltaKey, new TargetDelta(0L, ++nextDeltaSeq));
            FetchTask oldQueued = queuedTasks.remove(deltaKey);
            if (oldQueued != null) {
                oldQueued.markCancelled();
                queue.remove(oldQueued);
            }
            removeOverflowDeltaEntryLocked(deltaKey);
            if (removeWaitingDeltaEntryLocked(deltaKey) != null) {
                waiterRemoved = true;
            }
            quarantinedDeltas.remove(deltaKey);
            pendingReplacementDeltas.remove(deltaKey);
            if (inDef) {
                removeDeferredDeltaSlotLocked(rk, packed);
            }
            activeClearColumnKeys.remove(deltaKey);
        }
        if (waiterRemoved) {
            refreshHasEngineWaitersLocked();
        }
        return anySinkTouchedByRevokedDelta;
    }

    private boolean hasAppliedDeltaAbsentFromSnapLocked(
            String dimKey, int rx, int rz, long[] presentMask) {
        for (int localIdx = 0; localIdx < V22Codec.COLUMNS_PER_BASE; localIdx++) {
            if ((presentMask[localIdx >>> 6] & (1L << (localIdx & 63))) != 0L) {
                continue;
            }
            int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
            int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
            if (syncState.hasDirtyOrAppliedDelta(dimKey, cx, cz)) {
                return true;
            }
        }
        return false;
    }

    private void releaseDeferredDeltasWithoutPendingBaseLocked(
            int epoch, V22ClientSyncState.RegionKey rk, boolean baseJustAppliedToEngine) {
        if (hasUnappliedBaseLocked(rk)) {
            regionsReadyToReleaseDeferred.remove(rk);
            return;
        }
        Map<Long, DeferredDelta> waiting = deferredDeltas.get(rk);
        if (waiting == null || waiting.isEmpty()) {
            deferredDeltas.remove(rk);
            regionsReadyToReleaseDeferred.remove(rk);
            return;
        }
        if (!isLive(epoch)) {
            takeDeferredRegionMapLocked(rk);
            return;
        }
        var it = waiting.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, DeferredDelta> e = it.next();
            int cx = CdnUrlSchema.unpackX(e.getKey());
            int cz = CdnUrlSchema.unpackZ(e.getKey());
            TaskKey deltaKey = new TaskKey(false, rk.dimKey(), cx, cz);
            DeferredDelta dd = e.getValue();
            TargetDelta target = dd.target();
            if (!isCurrentDeltaTargetLocked(deltaKey, target)) {
                it.remove();
                deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                if (target.clearColumn()) {
                    syncActiveClearColumnKeyLocked(deltaKey);
                }
                continue;
            }
            if (!hasUnappliedBaseLocked(rk)
                    && inFlightTasks.get(deltaKey) == null
                    && !needsDeltaTargetInSyncStateLocked(rk.dimKey(), cx, cz, target)) {
                it.remove();
                deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                if (target.clearColumn()) {
                    syncActiveClearColumnKeyLocked(deltaKey);
                }
                continue;
            }
            boolean keepEngineWait = !baseJustAppliedToEngine && dd.waitingForEngine();
            boolean parkInWaiting = keepEngineWait
                    && inFlightTasks.get(deltaKey) == null
                    && !hasUnappliedBaseLocked(rk)
                    && !isEngineWaitSatisfiedLocked(
                            dd.fallbackWakeAtMs(), dd.parkedAtReadyGen(), 0L);
            if (parkInWaiting) {
                if (waitingForEngineDeltas.size() >= MAX_WAITING_FOR_ENGINE_DELTAS
                        && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !waitingForEngineDeltas.containsKey(deltaKey)
                        && !overflowDeltas.containsKey(deltaKey)) {
                    regionsReadyToReleaseDeferred.add(rk);
                    break;
                }
                it.remove();
                deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                rememberWaitingForEngineDeltaLocked(
                        deltaKey, target, dd.fallbackWakeAtMs(), dd.parkedAtReadyGen());
                if (target.clearColumn()) {
                    syncActiveClearColumnKeyLocked(deltaKey);
                }
                continue;
            }
            if (!hasUnappliedBaseLocked(rk)
                    && !inFlightTasks.containsKey(deltaKey)
                    && !queuedTasks.containsKey(deltaKey)
                    && !overflowDeltas.containsKey(deltaKey)
                    && queuedTasks.size() >= MAX_QUEUED_TASKS
                    && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS) {
                if (baseJustAppliedToEngine) {
                    for (Map.Entry<Long, DeferredDelta> rem : waiting.entrySet()) {
                        DeferredDelta rdd = rem.getValue();
                        if (rdd.waitingForEngine()) {
                            rem.setValue(new DeferredDelta(
                                    rdd.target(),
                                    false,
                                    0L,
                                    0L,
                                    rdd.attempt(),
                                    rdd.sinkWaitAttempt(),
                                    rdd.readyAtMs()));
                        }
                    }
                }
                regionsReadyToReleaseDeferred.add(rk);
                break;
            }
            it.remove();
            deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
            dispatchDeltaTargetLocked(
                    epoch,
                    rk.dimKey(),
                    cx,
                    cz,
                    rk,
                    deltaKey,
                    target,
                    keepEngineWait,
                    keepEngineWait ? dd.fallbackWakeAtMs() : 0L,
                    keepEngineWait ? dd.parkedAtReadyGen() : 0L,
                    dd.attempt(),
                    dd.sinkWaitAttempt(),
                    dd.readyAtMs(),
                    true, chunkDistSq(cx, cz));
            if (target.clearColumn()) {
                syncActiveClearColumnKeyLocked(deltaKey);
            }
        }
        if (waiting.isEmpty()) {
            deferredDeltas.remove(rk);
            regionsReadyToReleaseDeferred.remove(rk);
        } else if (!hasUnappliedBaseLocked(rk)) {
            regionsReadyToReleaseDeferred.add(rk);
        } else {
            regionsReadyToReleaseDeferred.remove(rk);
        }
    }

    private boolean acceptInboundDimensionLocked(String dimKey) {
        if (closed.get() || dimKey == null || dimKey.isEmpty() || dimKey.length() > 256) {
            return false;
        }
        if (this.activeDimKey == null) {
            this.activeDimKey = dimKey;
            return true;
        }
        return this.activeDimKey.equals(dimKey);
    }

    synchronized void ensureActiveDimension(String dimKey, IntSupplier nextEpochSupplier) {
        if (closed.get() || dimKey == null) return;
        if (this.activeDimKey == null) {
            this.activeDimKey = dimKey;
        } else if (!this.activeDimKey.equals(dimKey)) {
            resetDimension(nextEpochSupplier.getAsInt(), dimKey);
        }
    }

    synchronized void onRegionBaselineBatch(
            String dimKey, List<BridgeControlWire.RegionSnap> regions) {
        if (regions == null || regions.isEmpty() || !acceptInboundDimensionLocked(dimKey)) return;
        int ep = this.dimEpoch;
        for (BridgeControlWire.RegionSnap snap : regions) {
            onRegionSnap(ep, dimKey, snap);
        }
    }

    synchronized int onBeat15sUpdate(
            String dimKey,
            List<BridgeControlWire.BaseMergeItem> merges,
            List<BridgeControlWire.DeltaItem> deltas) {
        if (!acceptInboundDimensionLocked(dimKey)) return 0;
        int ep = this.dimEpoch;
        int fastForwarded = 0;
        if (merges != null) {
            for (BridgeControlWire.BaseMergeItem merge : merges) {
                if (onBaseMerge(ep, dimKey, merge)) {
                    fastForwarded++;
                }
            }
        }
        if (deltas != null) {
            for (BridgeControlWire.DeltaItem d : deltas) {
                announceDelta(ep, dimKey, d.chunkX(), d.chunkZ(), d.colHash64());
            }
        }
        return fastForwarded;
    }

    synchronized void onRegionSnap(int epoch, String dimKey, BridgeControlWire.RegionSnap snap) {
        if (!isLive(epoch) || snap == null) return;
        int rx = snap.regionX();
        int rz = snap.regionZ();
        V22ClientSyncState.RegionKey rk = new V22ClientSyncState.RegionKey(dimKey, rx, rz);
        TaskKey baseKey = new TaskKey(true, dimKey, rx, rz);

        short[] idxArr = snap.deltaIndices();
        long[] hashArr = snap.deltaHashes64();
        long[] presentMask = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        for (int i = 0; i < idxArr.length; i++) {
            if (hashArr[i] != 0L) {
                int localIdx = idxArr[i] & 0xFF;
                presentMask[localIdx >>> 6] |= 1L << (localIdx & 63);
            }
        }

        // 1. Reconcile authoritative Base target (even when needBaseFetch == false, e.g. Base A -> B -> A)
        long targetBaseHash = snap.baseHash64();
        BaseTargetRegistration baseReg = registerBaseTargetAndRevokeSupersededLocked(rk, baseKey, targetBaseHash);
        TargetBase baseTarget = baseReg.target();

        // 2. Revoke any tracked/queued/deferred/overflowed/in-flight deltas that disappeared from snap
        boolean sinkTouchedByRevokedDelta = revokeAbsentRegionDeltasLocked(
                dimKey, rx, rz, rk, presentMask, targetBaseHash == 0L);

        if (targetBaseHash == 0L) {
            pendingBaseReplayRegions.remove(rk);
            FetchTask inFlightBase = inFlightTasks.get(baseKey);
            boolean sinkTouchedByOtherBase = inFlightBase != null && tasksHandedToSink.contains(inFlightBase);
            syncState.confirmZeroBase(dimKey, rx, rz, sinkTouchedByOtherBase);
            for (int localIdx = 0; localIdx < V22Codec.COLUMNS_PER_BASE; localIdx++) {
                if ((presentMask[localIdx >>> 6] & (1L << (localIdx & 63))) == 0L) {
                    int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
                    int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
                    if (syncState.hasDirtyOrAppliedDelta(dimKey, cx, cz)) {
                        syncState.invalidateDelta(dimKey, cx, cz);
                        announceClearDeltaLocked(epoch, dimKey, cx, cz);
                    }
                }
            }
        } else if (baseTarget != null) {
            sinkTouchedByRevokedDelta |= revokeRegionClearColumnsLocked(dimKey, rx, rz, rk);
            FetchTask inFlightBase = inFlightTasks.get(baseKey);
            boolean sinkTouchedByOtherBase = inFlightBase != null
                    && tasksHandedToSink.contains(inFlightBase)
                    && (inFlightBase.hash64() != targetBaseHash
                        || inFlightBase.announceSeq() != baseTarget.seq());
            boolean forceReplay = sinkTouchedByOtherBase
                    || sinkTouchedByRevokedDelta
                    || hasAppliedDeltaAbsentFromSnapLocked(dimKey, rx, rz, presentMask);
            if (forceReplay) {
                markPendingBaseReplayLocked(rk);
                syncState.invalidateRegion(dimKey, rx, rz);
            } else if (pendingBaseReplayRegions.containsKey(rk)
                    || syncState.needsBaseReplay(dimKey, rx, rz)) {
                syncState.invalidateRegion(dimKey, rx, rz);
            }
            V22ClientSyncState.BaselineDiff diff = syncState.diffBaseline(dimKey, snap);
            boolean needFetch = diff.needBaseFetch()
                    || forceReplay
                    || pendingBaseReplayRegions.containsKey(rk)
                    || syncState.needsBaseReplay(dimKey, rx, rz);
            if (needFetch) {
                dispatchBaseTargetLocked(
                        epoch, dimKey, rx, rz, rk, baseKey, baseTarget, baseReg.wasAlreadyAccepted());
            }
        }
        if (hasUnappliedBaseLocked(rk)) {
            regionsReadyToReleaseDeferred.remove(rk);
            invalidateInFlightDeltasInRegionLocked(rk);
        }

        // 3. Announce all active deltas present in snap
        for (int i = 0; i < idxArr.length; i++) {
            int localIdx = idxArr[i] & 0xFF;
            announceDelta(epoch, dimKey,
                    CdnUrlSchema.chunkXFromBase(rx, localIdx),
                    CdnUrlSchema.chunkZFromBase(rz, localIdx),
                    hashArr[i]);
        }

        // 4. If Base A -> B -> A cancelled B and left no pending Base, release any still-current deferred deltas
        releaseDeferredDeltasWithoutPendingBaseLocked(epoch, rk, false);
        pruneLatestBaseTargetsIfOversizedLocked(rk);
        pruneLatestDeltaTargetsIfOversizedLocked(null);
    }

    private boolean revokeAbsorbedMergeDeltasLocked(
            String dimKey, int rx, int rz, V22ClientSyncState.RegionKey rk, short[] absorbedIndices) {
        if (absorbedIndices == null || absorbedIndices.length == 0) {
            return false;
        }
        boolean anySinkTouchedByRevokedDelta = false;
        boolean waiterRemoved = false;
        for (short rawIdx : absorbedIndices) {
            int localIdx = rawIdx & 0xFF;
            int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
            int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
            TaskKey deltaKey = new TaskKey(false, dimKey, cx, cz);
            FetchTask inFlight = inFlightTasks.get(deltaKey);
            if (inFlight != null) {
                inFlight.markCancelled();
                if (tasksHandedToSink.contains(inFlight)) {
                    anySinkTouchedByRevokedDelta = true;
                    syncState.invalidateDelta(dimKey, cx, cz);
                }
            }
            latestDeltaTargets.put(deltaKey, new TargetDelta(0L, ++nextDeltaSeq));
            FetchTask oldQueued = queuedTasks.remove(deltaKey);
            if (oldQueued != null) {
                oldQueued.markCancelled();
                queue.remove(oldQueued);
            }
            removeOverflowDeltaEntryLocked(deltaKey);
            if (removeWaitingDeltaEntryLocked(deltaKey) != null) {
                waiterRemoved = true;
            }
            quarantinedDeltas.remove(deltaKey);
            pendingReplacementDeltas.remove(deltaKey);
            removeDeferredDeltaSlotLocked(rk, CdnUrlSchema.packCoords(cx, cz));
            activeClearColumnKeys.remove(deltaKey);
        }
        if (waiterRemoved) {
            refreshHasEngineWaitersLocked();
        }
        return anySinkTouchedByRevokedDelta;
    }

    private boolean revokeRegionClearColumnsLocked(
            String dimKey, int rx, int rz, V22ClientSyncState.RegionKey rk) {
        boolean hasAnyDeltaState = !latestDeltaTargets.isEmpty()
                || !queuedTasks.isEmpty()
                || !inFlightTasks.isEmpty()
                || !overflowDeltas.isEmpty()
                || !waitingForEngineDeltas.isEmpty()
                || !pendingReplacementDeltas.isEmpty()
                || deferredDeltas.containsKey(rk);
        if (!hasAnyDeltaState) {
            return false;
        }
        boolean anySinkTouched = false;
        boolean waiterRemoved = false;
        Map<Long, DeferredDelta> defMap = deferredDeltas.get(rk);
        for (int localIdx = 0; localIdx < V22Codec.COLUMNS_PER_BASE; localIdx++) {
            int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
            int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
            TaskKey deltaKey = new TaskKey(false, dimKey, cx, cz);
            TargetDelta curTarget = latestDeltaTargets.get(deltaKey);
            FetchTask oldQueued = queuedTasks.get(deltaKey);
            OverflowDelta ov = overflowDeltas.get(deltaKey);
            OverflowDelta wd = waitingForEngineDeltas.get(deltaKey);
            TargetDelta rep = pendingReplacementDeltas.get(deltaKey);
            long packed = CdnUrlSchema.packCoords(cx, cz);
            DeferredDelta dd = defMap == null ? null : defMap.get(packed);
            FetchTask inFlight = inFlightTasks.get(deltaKey);
            boolean hasClear = (curTarget != null && curTarget.clearColumn())
                    || (oldQueued != null && oldQueued.isClearColumn())
                    || (ov != null && ov.target().clearColumn())
                    || (wd != null && wd.target().clearColumn())
                    || (rep != null && rep.clearColumn())
                    || (dd != null && dd.target().clearColumn())
                    || (inFlight != null && inFlight.isClearColumn());
            if (!hasClear) {
                continue;
            }
            if (curTarget != null && curTarget.clearColumn()) {
                latestDeltaTargets.put(deltaKey, new TargetDelta(0L, ++nextDeltaSeq));
            }
            if (oldQueued != null && oldQueued.isClearColumn()) {
                oldQueued.markCancelled();
                queuedTasks.remove(deltaKey, oldQueued);
                queue.remove(oldQueued);
            }
            if (ov != null && ov.target().clearColumn()) {
                removeOverflowDeltaEntryLocked(deltaKey);
            }
            if (wd != null && wd.target().clearColumn()) {
                if (removeWaitingDeltaEntryLocked(deltaKey) != null) {
                    waiterRemoved = true;
                }
            }
            if (rep != null && rep.clearColumn()) {
                pendingReplacementDeltas.remove(deltaKey, rep);
            }
            if (dd != null && dd.target().clearColumn()) {
                removeDeferredDeltaSlotLocked(rk, packed);
                defMap = deferredDeltas.get(rk);
            }
            activeClearColumnKeys.remove(deltaKey);
            if (inFlight != null && inFlight.isClearColumn()) {
                inFlight.markCancelled();
                invalidatedInFlightTasks.add(inFlight);
                if (tasksHandedToSink.contains(inFlight)) {
                    anySinkTouched = true;
                    syncState.invalidateDelta(dimKey, cx, cz);
                }
            }
        }
        if (waiterRemoved) {
            refreshHasEngineWaitersLocked();
        }
        return anySinkTouched;
    }

    synchronized boolean onBaseMerge(int epoch, String dimKey, BridgeControlWire.BaseMergeItem merge) {
        if (!isLive(epoch) || merge == null || merge.newBaseHash64() == 0L) return false;
        int rx = merge.regionX();
        int rz = merge.regionZ();
        V22ClientSyncState.RegionKey rk = new V22ClientSyncState.RegionKey(dimKey, rx, rz);
        TaskKey baseKey = new TaskKey(true, dimKey, rx, rz);

        // Always advance authoritative Base target & revoke superseded Base tasks (even if localBase == A!)
        BaseTargetRegistration baseReg = registerBaseTargetAndRevokeSupersededLocked(rk, baseKey, merge.newBaseHash64());
        TargetBase target = baseReg.target();
        // Always revoke absorbed slots + any stale 0L-era clearColumn tasks across all queues/tables!
        boolean sinkTouchedByRevokedDelta =
                revokeRegionClearColumnsLocked(dimKey, rx, rz, rk)
                        | revokeAbsorbedMergeDeltasLocked(dimKey, rx, rz, rk, merge.absorbedIndices());

        FetchTask inFlightBase = inFlightTasks.get(baseKey);
        boolean sinkTouchedByOtherBase = inFlightBase != null
                && tasksHandedToSink.contains(inFlightBase)
                && (inFlightBase.hash64() != target.hash64()
                    || inFlightBase.announceSeq() != target.seq());
        if (sinkTouchedByOtherBase || sinkTouchedByRevokedDelta) {
            markPendingBaseReplayLocked(rk);
            syncState.invalidateRegion(dimKey, rx, rz);
            dispatchBaseTargetLocked(epoch, dimKey, rx, rz, rk, baseKey, target, baseReg.wasAlreadyAccepted());
            if (hasUnappliedBaseLocked(rk)) {
                regionsReadyToReleaseDeferred.remove(rk);
                invalidateInFlightDeltasInRegionLocked(rk);
            }
            pruneLatestBaseTargetsIfOversizedLocked(rk);
            pruneLatestDeltaTargetsIfOversizedLocked(null);
            return false;
        }
        if (pendingBaseReplayRegions.containsKey(rk) || syncState.needsBaseReplay(dimKey, rx, rz)) {
            syncState.invalidateRegion(dimKey, rx, rz);
            dispatchBaseTargetLocked(epoch, dimKey, rx, rz, rk, baseKey, target, baseReg.wasAlreadyAccepted());
            if (hasUnappliedBaseLocked(rk)) {
                regionsReadyToReleaseDeferred.remove(rk);
                invalidateInFlightDeltasInRegionLocked(rk);
            }
            pruneLatestBaseTargetsIfOversizedLocked(rk);
            pruneLatestDeltaTargetsIfOversizedLocked(null);
            return false;
        }

        V22ClientSyncState.FastForwardResult res = syncState.tryFastForwardBase(dimKey, merge);
        if (res == V22ClientSyncState.FastForwardResult.FAST_FORWARDED) {
            releaseDeferredDeltasWithoutPendingBaseLocked(epoch, rk, false);
            pruneLatestBaseTargetsIfOversizedLocked(rk);
            pruneLatestDeltaTargetsIfOversizedLocked(null);
            return true;
        }
        if (res == V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH) {
            if (syncState.getBaseHash(dimKey, rx, rz) == merge.newBaseHash64()) {
                markPendingBaseReplayLocked(rk);
                syncState.invalidateRegion(dimKey, rx, rz);
            }
            dispatchBaseTargetLocked(epoch, dimKey, rx, rz, rk, baseKey, target, baseReg.wasAlreadyAccepted());
            if (hasUnappliedBaseLocked(rk)) {
                regionsReadyToReleaseDeferred.remove(rk);
                invalidateInFlightDeltasInRegionLocked(rk);
            }
        } else {
            // ALREADY_ALIGNED (e.g. Base A -> B -> A where localBase is already A): B is already revoked!
            releaseDeferredDeltasWithoutPendingBaseLocked(epoch, rk, false);
        }
        pruneLatestBaseTargetsIfOversizedLocked(rk);
        pruneLatestDeltaTargetsIfOversizedLocked(null);
        return false;
    }

    private void dispatchBaseTargetLocked(
            int epoch,
            String dimKey,
            int rx16,
            int rz16,
            V22ClientSyncState.RegionKey rk,
            TaskKey baseKey,
            TargetBase target) {
        dispatchBaseTargetLocked(epoch, dimKey, rx16, rz16, rk, baseKey, target,
                false, 0L, 0L, 0, 0, 0L, false, regionDistSq(rx16, rz16));
    }

    private void dispatchBaseTargetLocked(
            int epoch,
            String dimKey,
            int rx16,
            int rz16,
            V22ClientSyncState.RegionKey rk,
            TaskKey baseKey,
            TargetBase target,
            boolean wasAlreadyAccepted) {
        dispatchBaseTargetLocked(
                epoch, dimKey, rx16, rz16, rk, baseKey, target, false, 0L, 0L, 0, 0, 0L,
                wasAlreadyAccepted, regionDistSq(rx16, rz16));
    }

    private void dispatchBaseTargetLocked(
            int epoch,
            String dimKey,
            int rx16,
            int rz16,
            V22ClientSyncState.RegionKey rk,
            TaskKey baseKey,
            TargetBase target,
            boolean preserveEngineWaitOnOverflow,
            long preserveWakeAtMs,
            long preserveReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) {
        dispatchBaseTargetLocked(
                epoch,
                dimKey,
                rx16,
                rz16,
                rk,
                baseKey,
                target,
                preserveEngineWaitOnOverflow,
                preserveWakeAtMs,
                preserveReadyGen,
                attempt,
                sinkWaitAttempt,
                readyAtMs,
                false, regionDistSq(rx16, rz16));
    }

    private void dispatchBaseTargetLocked(
            int epoch,
            String dimKey,
            int rx16,
            int rz16,
            V22ClientSyncState.RegionKey rk,
            TaskKey baseKey,
            TargetBase target,
            boolean preserveEngineWaitOnOverflow,
            long preserveWakeAtMs,
            long preserveReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs,
            boolean wasAlreadyAccepted,
            long distSq) {
        if (!isLive(epoch) || !isCurrentBaseTargetLocked(rk, target)) return;
        QuarantinedBase removedQuarantine = quarantinedBases.remove(rk);
        regionsReadyToReleaseDeferred.remove(rk);
        invalidateInFlightDeltasInRegionLocked(rk);
        boolean accepted = wasAlreadyAccepted || removedQuarantine != null;
        OverflowBase existingOv = overflowBases.get(rk);
        if (existingOv != null
                && existingOv.waitingForEngine()
                && existingOv.target().hash64() == target.hash64()
                && !isEngineWaitSatisfiedLocked(
                        existingOv.fallbackWakeAtMs(), existingOv.parkedAtReadyGen(), 0L)) {
            putOverflowBaseEntryLocked(
                    rk,
                    new OverflowBase(
                            target,
                            true,
                            existingOv.fallbackWakeAtMs(),
                            existingOv.parkedAtReadyGen(),
                            existingOv.attempt(),
                            existingOv.sinkWaitAttempt(),
                            existingOv.readyAtMs()));
            absorbOverflowDeltasIntoDeferredLocked(rk);
            return;
        }
        OverflowBase existingStaged = stagedRetryBases.get(rk);
        if (existingStaged != null
                && existingStaged.waitingForEngine()
                && existingStaged.target().hash64() == target.hash64()
                && !isEngineWaitSatisfiedLocked(
                        existingStaged.fallbackWakeAtMs(), existingStaged.parkedAtReadyGen(), 0L)) {
            putStagedRetryBaseLocked(
                    rk,
                    new OverflowBase(
                            target,
                            true,
                            existingStaged.fallbackWakeAtMs(),
                            existingStaged.parkedAtReadyGen(),
                            existingStaged.attempt(),
                            existingStaged.sinkWaitAttempt(),
                            existingStaged.readyAtMs()));
            absorbOverflowDeltasIntoDeferredLocked(rk);
            return;
        }
        int useAttempt = attempt;
        int useSinkWait = sinkWaitAttempt;
        long useReadyAt = readyAtMs;
        boolean keepWaitOnSpill = preserveEngineWaitOnOverflow;
        long keepWakeAtOnSpill = preserveWakeAtMs;
        long keepGenOnSpill = preserveReadyGen;
        OverflowBase metaOv = existingOv != null ? existingOv : existingStaged;
        if (metaOv != null && metaOv.target().hash64() == target.hash64()) {
            if (useAttempt == 0 && useSinkWait == 0 && useReadyAt == 0L) {
                useAttempt = metaOv.attempt();
                useSinkWait = metaOv.sinkWaitAttempt();
                useReadyAt = metaOv.readyAtMs();
            }
            if (metaOv.waitingForEngine()) {
                keepWaitOnSpill = true;
                keepWakeAtOnSpill = metaOv.fallbackWakeAtMs();
                keepGenOnSpill = metaOv.parkedAtReadyGen();
            }
        }
        TargetBase existingPending = pendingBases.get(rk);
        boolean genuinelyTracked = inFlightTasks.containsKey(baseKey)
                || queuedTasks.containsKey(baseKey)
                || deferredBases.containsKey(rk)
                || waitingForEngineBases.containsKey(rk);
        if (existingPending != null && existingPending.equals(target) && genuinelyTracked) {
            removeOverflowBaseEntryLocked(rk);
            removeStagedRetryBaseLocked(rk);
            return;
        }
        if (existingPending != null && !genuinelyTracked) {
            pendingBases.remove(rk);
        }

        if (waitingForEngineBases.remove(rk) != null) {
            accepted = true;
            refreshHasEngineWaitersLocked();
        }

        boolean baseInFlight = inFlightTasks.containsKey(baseKey);
        boolean deltasInFlight = inFlightDeltaCountByRegion.getOrDefault(rk, 0) > 0;
        if (baseInFlight || deltasInFlight) {
            // Strictly serialize against any in-flight Base or Delta in this region
            pendingBases.put(rk, target);
            deferredBases.put(rk, target);
            removeOverflowBaseEntryLocked(rk);
            removeStagedRetryBaseLocked(rk);
            absorbOverflowDeltasIntoDeferredLocked(rk);
            return;
        }
        deferredBases.remove(rk);
        FetchTask candidate = new FetchTask(
                epoch, true, dimKey, rx16, rz16, target.hash64(),
                distSq, useAttempt, useSinkWait, useReadyAt, target.seq());
        OverflowBase removedSelfOv = removeOverflowBaseEntryLocked(rk);
        OverflowBase removedSelfStaged = removeStagedRetryBaseLocked(rk);
        accepted = accepted || removedSelfOv != null || removedSelfStaged != null || queuedTasks.containsKey(baseKey);
        boolean stageWithoutEvictingFullOverflow =
                accepted
                && queuedTasks.size() >= MAX_QUEUED_TASKS
                && overflowBases.size() >= MAX_OVERFLOW_BASES
                && !queuedTasks.containsKey(baseKey);
        if (!stageWithoutEvictingFullOverflow && enqueueLocked(candidate)) {
            pendingBases.put(rk, target);
            absorbOverflowDeltasIntoDeferredLocked(rk);
        } else {
            // Never leave a zombie pendingBases entry when rejected by a full nearer queue!
            pendingBases.remove(rk, target);
            if (removedSelfOv != null && removedSelfOv.target().equals(target)) {
                putOverflowBaseEntryLocked(rk, removedSelfOv);
            } else if (accepted
                    && overflowBases.size() >= MAX_OVERFLOW_BASES
                    && !overflowBases.containsKey(rk)) {
                putStagedRetryBaseLocked(
                        rk,
                        new OverflowBase(
                                target,
                                keepWaitOnSpill,
                                keepWakeAtOnSpill,
                                keepGenOnSpill,
                                useAttempt,
                                useSinkWait,
                                useReadyAt));
            } else {
                rememberOverflowBaseLocked(
                        rk,
                        target,
                        keepWaitOnSpill,
                        keepWakeAtOnSpill,
                        keepGenOnSpill,
                        useAttempt,
                        useSinkWait,
                        useReadyAt);
            }
            absorbOverflowDeltasIntoDeferredLocked(rk);
        }
    }

    synchronized void announceDelta(int epoch, String dimKey, int cx, int cz, long hash64) {
        if (!isLive(epoch) || hash64 == 0L) return;
        announceDeltaOrClearLocked(epoch, dimKey, cx, cz, hash64, false);
    }

    private void announceClearDeltaLocked(int epoch, String dimKey, int cx, int cz) {
        if (!isLive(epoch)) return;
        announceDeltaOrClearLocked(epoch, dimKey, cx, cz, 0L, true);
    }

    private void announceDeltaOrClearLocked(
            int epoch, String dimKey, int cx, int cz, long hash64, boolean clearColumn) {
        V22ClientSyncState.RegionKey rk = new V22ClientSyncState.RegionKey(
                dimKey, CdnUrlSchema.chunkToBaseCoord(cx), CdnUrlSchema.chunkToBaseCoord(cz));
        TaskKey deltaKey = new TaskKey(false, dimKey, cx, cz);
        Long prevRevalDelta = lastDelta404RevalidatedHash.get(deltaKey);
        if (clearColumn || (prevRevalDelta != null && prevRevalDelta != hash64)) {
            lastDelta404RevalidatedHash.remove(deltaKey);
        }

        // If this exact (coord, payload) is already parked waiting for Voxy engine alignment (either in
        // waitingForEngineDeltas or spilled into overflowDeltas with waitingForEngine == true, and no Base
        // now requires deferring/blocking it), refresh announceSeq in place and NEVER pop it back into queue!
        boolean unappliedBaseBefore = hasUnappliedBaseLocked(rk);
        OverflowDelta existingWait = waitingForEngineDeltas.get(deltaKey);
        if (existingWait != null
                && existingWait.target().clearColumn() == clearColumn
                && existingWait.target().hash64() == hash64
                && !unappliedBaseBefore
                && !isEngineWaitSatisfiedLocked(
                        existingWait.fallbackWakeAtMs(), existingWait.parkedAtReadyGen(), 0L)) {
            TargetDelta refreshed = new TargetDelta(hash64, ++nextDeltaSeq, clearColumn);
            latestDeltaTargets.put(deltaKey, refreshed);
            putWaitingDeltaEntryLocked(
                    deltaKey,
                    new OverflowDelta(
                            refreshed, true,
                            existingWait.fallbackWakeAtMs(),
                            existingWait.parkedAtReadyGen()));
            pruneLatestDeltaTargetsIfOversizedLocked(deltaKey);
            return;
        }
        OverflowDelta existingOv = overflowDeltas.get(deltaKey);
        if (existingOv != null
                && existingOv.waitingForEngine()
                && existingOv.target().clearColumn() == clearColumn
                && existingOv.target().hash64() == hash64
                && !unappliedBaseBefore
                && !isEngineWaitSatisfiedLocked(
                        existingOv.fallbackWakeAtMs(), existingOv.parkedAtReadyGen(), 0L)) {
            TargetDelta refreshed = new TargetDelta(hash64, ++nextDeltaSeq, clearColumn);
            latestDeltaTargets.put(deltaKey, refreshed);
            putOverflowDeltaEntryLocked(
                    deltaKey,
                    new OverflowDelta(
                            refreshed,
                            true,
                            existingOv.fallbackWakeAtMs(),
                            existingOv.parkedAtReadyGen(),
                            existingOv.attempt(),
                            existingOv.sinkWaitAttempt(),
                            existingOv.readyAtMs()));
            pruneLatestDeltaTargetsIfOversizedLocked(deltaKey);
            return;
        }
        if (!unappliedBaseBefore) {
            long packed = CdnUrlSchema.packCoords(cx, cz);
            Map<Long, DeferredDelta> defMap = deferredDeltas.get(rk);
            DeferredDelta existingDef = defMap == null ? null : defMap.get(packed);
            if (existingDef != null
                    && existingDef.waitingForEngine()
                    && existingDef.target().clearColumn() == clearColumn
                    && existingDef.target().hash64() == hash64
                    && !isEngineWaitSatisfiedLocked(
                            existingDef.fallbackWakeAtMs(), existingDef.parkedAtReadyGen(), 0L)) {
                TargetDelta refreshed = new TargetDelta(hash64, ++nextDeltaSeq, clearColumn);
                latestDeltaTargets.put(deltaKey, refreshed);
                if (waitingForEngineDeltas.size() >= MAX_WAITING_FOR_ENGINE_DELTAS
                        && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !waitingForEngineDeltas.containsKey(deltaKey)
                        && !overflowDeltas.containsKey(deltaKey)) {
                    putDeferredDeltaLocked(
                            rk,
                            deltaKey,
                            refreshed,
                            true,
                            existingDef.fallbackWakeAtMs(),
                            existingDef.parkedAtReadyGen());
                    regionsReadyToReleaseDeferred.add(rk);
                } else {
                    removeDeferredDeltaSlotLocked(rk, packed);
                    rememberWaitingForEngineDeltaLocked(
                            deltaKey,
                            refreshed,
                            existingDef.fallbackWakeAtMs(),
                            existingDef.parkedAtReadyGen());
                }
                pruneLatestDeltaTargetsIfOversizedLocked(deltaKey);
                return;
            }
        }

        boolean wasInDeferredRelease = !unappliedBaseBefore && isInDeferredDeltasLocked(deltaKey);
        boolean wasAlreadyAccepted;
        TargetDelta prevTarget = latestDeltaTargets.get(deltaKey);
        TargetDelta target;
        if (prevTarget != null
                && prevTarget.clearColumn() == clearColumn
                && prevTarget.hash64() == hash64) {
            target = prevTarget;
            wasAlreadyAccepted = clearColumn
                    || wasInDeferredRelease
                    || queuedTasks.containsKey(deltaKey)
                    || overflowDeltas.containsKey(deltaKey)
                    || waitingForEngineDeltas.containsKey(deltaKey)
                    || quarantinedDeltas.containsKey(deltaKey)
                    || pendingReplacementDeltas.containsKey(deltaKey)
                    || isInDeferredDeltasLocked(deltaKey);
        } else {
            target = new TargetDelta(hash64, ++nextDeltaSeq, clearColumn);
            latestDeltaTargets.put(deltaKey, target);
            // Immediately revoke any older task/entry for this column across queue, overflow, and waiting tables
            FetchTask oldQueued = queuedTasks.remove(deltaKey);
            if (oldQueued != null) {
                oldQueued.markCancelled();
                queue.remove(oldQueued);
            }
            OverflowDelta removedOv = removeOverflowDeltaEntryLocked(deltaKey);
            OverflowDelta removedWait = removeWaitingDeltaEntryLocked(deltaKey);
            QuarantinedDelta removedQuar = quarantinedDeltas.remove(deltaKey);
            boolean hadReplacement = pendingReplacementDeltas.remove(deltaKey) != null;
            boolean hadDeferred = isInDeferredDeltasLocked(deltaKey);
            removeDeferredDeltaSlotLocked(rk, CdnUrlSchema.packCoords(cx, cz));
            wasAlreadyAccepted = clearColumn
                    || oldQueued != null
                    || removedOv != null
                    || removedWait != null
                    || removedQuar != null
                    || hadReplacement
                    || hadDeferred;
        }

        // If an in-flight Delta for this slot already touched Voxy sink under a different/invalidated target,
        // invalidate syncState immediately so reverting B -> A NEVER skips re-fetching A!
        FetchTask inFlight = inFlightTasks.get(deltaKey);
        if (inFlight != null
                && (!inFlight.sameDeltaPayloadAs(target)
                    || inFlight.announceSeq() != target.seq()
                    || invalidatedInFlightTasks.contains(inFlight))) {
            inFlight.markCancelled();
            if (tasksHandedToSink.contains(inFlight)) {
                syncState.invalidateDelta(dimKey, cx, cz);
            }
        }

        // Never consult stale old-Base syncState while an unapplied Base for this region is pending/queued/overflowed!
        boolean unappliedBase = hasUnappliedBaseLocked(rk);
        if (unappliedBase || inFlight != null || needsDeltaTargetInSyncStateLocked(dimKey, cx, cz, target)) {
            if (!unappliedBase
                    && wasInDeferredRelease
                    && inFlight == null
                    && !queuedTasks.containsKey(deltaKey)
                    && !overflowDeltas.containsKey(deltaKey)
                    && queuedTasks.size() >= MAX_QUEUED_TASKS
                    && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS) {
                removeWaitingDeltaEntryLocked(deltaKey);
                putDeferredDeltaLocked(rk, deltaKey, target);
                regionsReadyToReleaseDeferred.add(rk);
            } else {
                dispatchDeltaTargetLocked(
                        epoch, dimKey, cx, cz, rk, deltaKey, target, false, 0L, 0L, 0, 0, 0L,
                        wasAlreadyAccepted, chunkDistSq(cx, cz));
            }
        }
        syncActiveClearColumnKeyLocked(deltaKey);
        // Prune only AFTER dispatching AND explicitly protect deltaKey so a brand-new target is NEVER evicted!
        pruneLatestDeltaTargetsIfOversizedLocked(deltaKey);
    }

    private void dispatchDeltaTargetLocked(
            int epoch,
            String dimKey,
            int cx,
            int cz,
            V22ClientSyncState.RegionKey rk,
            TaskKey deltaKey,
            TargetDelta target) {
        dispatchDeltaTargetLocked(epoch, dimKey, cx, cz, rk, deltaKey, target,
                false, 0L, 0L, 0, 0, 0L, false, chunkDistSq(cx, cz));
    }

    private void dispatchDeltaTargetLocked(
            int epoch,
            String dimKey,
            int cx,
            int cz,
            V22ClientSyncState.RegionKey rk,
            TaskKey deltaKey,
            TargetDelta target,
            boolean preserveEngineWaitOnOverflow,
            long preserveWakeAtMs,
            long preserveReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) {
        dispatchDeltaTargetLocked(
                epoch,
                dimKey,
                cx,
                cz,
                rk,
                deltaKey,
                target,
                preserveEngineWaitOnOverflow,
                preserveWakeAtMs,
                preserveReadyGen,
                attempt,
                sinkWaitAttempt,
                readyAtMs,
                false, chunkDistSq(cx, cz));
    }

    private void dispatchDeltaTargetLocked(
            int epoch,
            String dimKey,
            int cx,
            int cz,
            V22ClientSyncState.RegionKey rk,
            TaskKey deltaKey,
            TargetDelta target,
            boolean preserveEngineWaitOnOverflow,
            long preserveWakeAtMs,
            long preserveReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs,
            boolean wasAlreadyAccepted,
            long distSq) {
        if (!isLive(epoch) || !isCurrentDeltaTargetLocked(deltaKey, target)) return;
        TargetBase latestRegionBase = latestBaseTargets.get(rk);
        if (target.clearColumn()
                && ((latestRegionBase != null && latestRegionBase.hash64() != 0L)
                    || hasUnappliedTargetBaseLocked(rk)
                    || syncState.getBaseHash(dimKey, rk.regionX(), rk.regionZ()) != 0L
                    || !syncState.hasDirtyOrAppliedDelta(dimKey, cx, cz))) {
            removeWaitingDeltaEntryLocked(deltaKey);
            FetchTask staleQueued = queuedTasks.remove(deltaKey);
            if (staleQueued != null) {
                queue.remove(staleQueued);
            }
            removeOverflowDeltaEntryLocked(deltaKey);
            pendingReplacementDeltas.remove(deltaKey);
            removeDeferredDeltaSlotLocked(rk, CdnUrlSchema.packCoords(cx, cz));
            if (isCurrentDeltaTargetLocked(deltaKey, target)) {
                latestDeltaTargets.put(deltaKey, new TargetDelta(0L, ++nextDeltaSeq));
            }
            syncActiveClearColumnKeyLocked(deltaKey);
            return;
        }
        if (hasQueuedOrParkedBaseLocked(rk)) {
            // Unified deferredDeltas bucket: ALL unapplied region Bases (pending/deferred/waiting/overflow/staged)
            // hold their dependent Deltas in deferredDeltas so overflowDeltas is NEVER exhausted!
            regionsReadyToReleaseDeferred.remove(rk);
            OverflowDelta removedWait = removeWaitingDeltaEntryLocked(deltaKey);
            OverflowDelta removedOv = removeOverflowDeltaEntryLocked(deltaKey);
            FetchTask existingQueued = queuedTasks.remove(deltaKey);
            if (existingQueued != null) {
                queue.remove(existingQueued);
            }
            pendingReplacementDeltas.remove(deltaKey);
            int defAttempt = attempt;
            int defSinkWait = sinkWaitAttempt;
            long defReadyAt = readyAtMs;
            if (defAttempt == 0 && defSinkWait == 0 && defReadyAt == 0L) {
                if (existingQueued != null && existingQueued.sameDeltaPayloadAs(target)) {
                    defAttempt = existingQueued.attempt();
                    defSinkWait = existingQueued.sinkWaitAttempt();
                    defReadyAt = existingQueued.readyAtMs();
                } else if (removedOv != null && removedOv.target().samePayloadAs(target)) {
                    defAttempt = removedOv.attempt();
                    defSinkWait = removedOv.sinkWaitAttempt();
                    defReadyAt = removedOv.readyAtMs();
                }
            }
            if (removedWait != null && removedWait.target().samePayloadAs(target)) {
                putDeferredDeltaLocked(
                        rk,
                        deltaKey,
                        target,
                        true,
                        removedWait.fallbackWakeAtMs(),
                        removedWait.parkedAtReadyGen(),
                        defAttempt,
                        defSinkWait,
                        defReadyAt);
            } else if (removedOv != null && removedOv.waitingForEngine()
                    && removedOv.target().samePayloadAs(target)) {
                putDeferredDeltaLocked(
                        rk,
                        deltaKey,
                        target,
                        true,
                        removedOv.fallbackWakeAtMs(),
                        removedOv.parkedAtReadyGen(),
                        defAttempt,
                        defSinkWait,
                        defReadyAt);
            } else if (preserveEngineWaitOnOverflow) {
                putDeferredDeltaLocked(
                        rk,
                        deltaKey,
                        target,
                        true,
                        preserveWakeAtMs,
                        preserveReadyGen,
                        defAttempt,
                        defSinkWait,
                        defReadyAt);
            } else {
                putDeferredDeltaLocked(
                        rk, deltaKey, target, false, 0L, 0L, defAttempt, defSinkWait, defReadyAt);
            }
            syncActiveClearColumnKeyLocked(deltaKey);
            return;
        }
        if (hasUnappliedTargetBaseLocked(rk)) {
            // Hard Base-before-Delta barrier: target Base for this region is still unapplied (e.g. dropped/evicted
            // or pending forced same-hash replay); NEVER allow any delta of this region into queue or onto Voxy!
            removeWaitingDeltaEntryLocked(deltaKey);
            FetchTask existingQueued = queuedTasks.remove(deltaKey);
            if (existingQueued != null) {
                queue.remove(existingQueued);
            }
            removeOverflowDeltaEntryLocked(deltaKey);
            pendingReplacementDeltas.remove(deltaKey);
            syncActiveClearColumnKeyLocked(deltaKey);
            return;
        }
        boolean accepted = wasAlreadyAccepted;
        boolean keepWaitOnSpill = preserveEngineWaitOnOverflow;
        long keepWakeAtOnSpill = preserveWakeAtMs;
        long keepGenOnSpill = preserveReadyGen;
        int useAttempt = attempt;
        int useSinkWait = sinkWaitAttempt;
        long useReadyAt = readyAtMs;

        long packed = CdnUrlSchema.packCoords(cx, cz);
        Map<Long, DeferredDelta> defMap = deferredDeltas.get(rk);
        DeferredDelta existingDef = defMap == null ? null : defMap.get(packed);
        if (existingDef != null) {
            accepted = true;
            boolean sameDefHash = existingDef.target().samePayloadAs(target);
            if (sameDefHash && useAttempt == 0 && useSinkWait == 0 && useReadyAt == 0L) {
                useAttempt = existingDef.attempt();
                useSinkWait = existingDef.sinkWaitAttempt();
                useReadyAt = existingDef.readyAtMs();
            }
            boolean sameDefWait = existingDef.waitingForEngine() && sameDefHash;
            boolean parkInWaiting = sameDefWait
                    && !isEngineWaitSatisfiedLocked(
                            existingDef.fallbackWakeAtMs(), existingDef.parkedAtReadyGen(), 0L);
            if (parkInWaiting) {
                if (waitingForEngineDeltas.size() >= MAX_WAITING_FOR_ENGINE_DELTAS
                        && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !waitingForEngineDeltas.containsKey(deltaKey)
                        && !overflowDeltas.containsKey(deltaKey)) {
                    putDeferredDeltaLocked(
                            rk,
                            deltaKey,
                            target,
                            true,
                            existingDef.fallbackWakeAtMs(),
                            existingDef.parkedAtReadyGen(),
                            useAttempt,
                            useSinkWait,
                            useReadyAt);
                    regionsReadyToReleaseDeferred.add(rk);
                    return;
                }
                removeDeferredDeltaSlotLocked(rk, packed);
                rememberWaitingForEngineDeltaLocked(
                        deltaKey,
                        target,
                        existingDef.fallbackWakeAtMs(),
                        existingDef.parkedAtReadyGen());
                return;
            }
            if (!inFlightTasks.containsKey(deltaKey)
                    && !queuedTasks.containsKey(deltaKey)
                    && !overflowDeltas.containsKey(deltaKey)
                    && queuedTasks.size() >= MAX_QUEUED_TASKS
                    && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS) {
                putDeferredDeltaLocked(
                        rk,
                        deltaKey,
                        target,
                        sameDefWait || keepWaitOnSpill,
                        sameDefWait ? existingDef.fallbackWakeAtMs() : keepWakeAtOnSpill,
                        sameDefWait ? existingDef.parkedAtReadyGen() : keepGenOnSpill,
                        useAttempt,
                        useSinkWait,
                        useReadyAt);
                regionsReadyToReleaseDeferred.add(rk);
                return;
            }
            removeDeferredDeltaSlotLocked(rk, packed);
            if (sameDefWait) {
                keepWaitOnSpill = true;
                keepWakeAtOnSpill = existingDef.fallbackWakeAtMs();
                keepGenOnSpill = existingDef.parkedAtReadyGen();
            }
        }
        OverflowDelta existingWait = waitingForEngineDeltas.get(deltaKey);
        if (existingWait != null) {
            accepted = true;
            if (existingWait.target().samePayloadAs(target)) {
                if (!isEngineWaitSatisfiedLocked(
                        existingWait.fallbackWakeAtMs(), existingWait.parkedAtReadyGen(), 0L)) {
                    putWaitingDeltaEntryLocked(
                            deltaKey,
                            new OverflowDelta(target, true,
                                    existingWait.fallbackWakeAtMs(),
                                    existingWait.parkedAtReadyGen()));
                    return;
                }
                keepWaitOnSpill = true;
                keepWakeAtOnSpill = existingWait.fallbackWakeAtMs();
                keepGenOnSpill = existingWait.parkedAtReadyGen();
            }
            removeWaitingDeltaEntryLocked(deltaKey);
        }
        OverflowDelta existingOv = overflowDeltas.get(deltaKey);
        if (existingOv != null) {
            accepted = true;
            if (existingOv.target().samePayloadAs(target)) {
                if (useAttempt == 0 && useSinkWait == 0 && useReadyAt == 0L) {
                    useAttempt = existingOv.attempt();
                    useSinkWait = existingOv.sinkWaitAttempt();
                    useReadyAt = existingOv.readyAtMs();
                }
                if (existingOv.waitingForEngine()) {
                    if (!isEngineWaitSatisfiedLocked(
                            existingOv.fallbackWakeAtMs(), existingOv.parkedAtReadyGen(), 0L)) {
                        putOverflowDeltaEntryLocked(
                                deltaKey,
                                new OverflowDelta(
                                        target,
                                        true,
                                        existingOv.fallbackWakeAtMs(),
                                        existingOv.parkedAtReadyGen(),
                                        useAttempt,
                                        useSinkWait,
                                        useReadyAt));
                        return;
                    }
                    keepWaitOnSpill = true;
                    keepWakeAtOnSpill = existingOv.fallbackWakeAtMs();
                    keepGenOnSpill = existingOv.parkedAtReadyGen();
                }
            } else if (existingOv.waitingForEngine()) {
                removeOverflowDeltaEntryLocked(deltaKey);
            }
        }
        FetchTask inFlight = inFlightTasks.get(deltaKey);
        if (inFlight != null) {
            FetchTask existingQueued = queuedTasks.remove(deltaKey);
            if (existingQueued != null) {
                existingQueued.markCancelled();
                queue.remove(existingQueued);
            }
            removeOverflowDeltaEntryLocked(deltaKey);
            quarantinedDeltas.remove(deltaKey);
            // Serialize same-coordinate deltas (and keep target across A -> B -> A in-flight invalidation!)
            if (!inFlight.sameDeltaPayloadAs(target)
                    || inFlight.announceSeq() != target.seq()
                    || invalidatedInFlightTasks.contains(inFlight)) {
                inFlight.markCancelled();
                if (tasksHandedToSink.contains(inFlight)) {
                    syncState.invalidateDelta(dimKey, cx, cz);
                }
                pendingReplacementDeltas.put(deltaKey, target);
            } else {
                pendingReplacementDeltas.remove(deltaKey);
            }
            syncActiveClearColumnKeyLocked(deltaKey);
            return;
        }
        quarantinedDeltas.remove(deltaKey);
        pendingReplacementDeltas.remove(deltaKey);
        FetchTask existingQueued = queuedTasks.get(deltaKey);
        if (existingQueued != null) {
            accepted = true;
        }
        if (existingQueued != null
                && existingQueued.epoch() == epoch
                && existingQueued.sameDeltaPayloadAs(target)
                && existingQueued.announceSeq() == target.seq()) {
            // Preserve active retry backoff (attempt / sinkWaitAttempt / readyAtMs) on duplicate same-hash announce!
            removeOverflowDeltaEntryLocked(deltaKey);
            syncActiveClearColumnKeyLocked(deltaKey);
            return;
        }
        FetchTask candidate = new FetchTask(
                epoch,
                false,
                dimKey,
                cx,
                cz,
                target.hash64(),
                distSq,
                useAttempt,
                useSinkWait,
                useReadyAt,
                target.seq(),
                target.clearColumn());
        OverflowDelta removedSelfOv = removeOverflowDeltaEntryLocked(deltaKey);
        if (removedSelfOv != null) {
            accepted = true;
        }
        if (accepted
                && queuedTasks.size() >= MAX_QUEUED_TASKS
                && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                && !queuedTasks.containsKey(deltaKey)) {
            putDeferredDeltaLocked(
                    rk,
                    deltaKey,
                    target,
                    keepWaitOnSpill,
                    keepWakeAtOnSpill,
                    keepGenOnSpill,
                    useAttempt,
                    useSinkWait,
                    useReadyAt);
            regionsReadyToReleaseDeferred.add(rk);
            return;
        }
        if (!enqueueLocked(candidate)) {
            if (removedSelfOv != null && removedSelfOv.target().equals(target)) {
                putOverflowDeltaEntryLocked(deltaKey, removedSelfOv);
            } else if (accepted && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS) {
                putDeferredDeltaLocked(
                        rk,
                        deltaKey,
                        target,
                        keepWaitOnSpill,
                        keepWakeAtOnSpill,
                        keepGenOnSpill,
                        useAttempt,
                        useSinkWait,
                        useReadyAt);
                regionsReadyToReleaseDeferred.add(rk);
            } else {
                rememberOverflowDeltaLocked(
                        deltaKey,
                        target,
                        keepWaitOnSpill,
                        keepWakeAtOnSpill,
                        keepGenOnSpill,
                        useAttempt,
                        useSinkWait,
                        useReadyAt);
            }
        }
        syncActiveClearColumnKeyLocked(deltaKey);
    }

    synchronized void onBaseFinished(
            FetchTask task, boolean applied, boolean sinkNotReady, boolean retryableFailure, long nowMs) {
        onBaseFinished(task, applied, sinkNotReady, retryableFailure, nowMs, -1L, false);
    }

    synchronized void onBaseFinished(
            FetchTask task,
            boolean applied,
            boolean sinkNotReady,
            boolean retryableFailure,
            long nowMs,
            long retryDelayOverrideMs) {
        onBaseFinished(task, applied, sinkNotReady, retryableFailure, nowMs, retryDelayOverrideMs, false);
    }

    synchronized void onBaseFinished(
            FetchTask task,
            boolean applied,
            boolean sinkNotReady,
            boolean retryableFailure,
            long nowMs,
            long retryDelayOverrideMs,
            boolean permanent404) {
        task.markCancelled();
        boolean wasHandedToSink = tasksHandedToSink.remove(task);
        invalidatedInFlightTasks.remove(task);
        boolean stillRegisteredInFlight = isLive(task.epoch()) && inFlightTasks.get(task.key()) == task;
        if (!applied && wasHandedToSink && stillRegisteredInFlight) {
            V22ClientSyncState.RegionKey dirtyRk = task.regionKey();
            TargetBase curBase = latestBaseTargets.get(dirtyRk);
            if (curBase == null
                    || curBase.hash64() != 0L
                    || syncState.getBaseHash(task.dimKey(), task.x(), task.z()) != 0L) {
                syncState.invalidateRegion(task.dimKey(), task.x(), task.z());
            }
            if (curBase != null && curBase.hash64() != 0L) {
                markPendingBaseReplayLocked(dirtyRk);
            }
        }
        // Reject stale callbacks from prior dimensions or early-detached superseded HTTP tasks BEFORE touching region state!
        if (!isLive(task.epoch()) || !inFlightTasks.remove(task.key(), task)) {
            return;
        }
        V22ClientSyncState.RegionKey rk = task.regionKey();

        // If a newer Base superseded this one while in-flight, dispatch it next without releasing deferred deltas
        TargetBase nextBase = deferredBases.remove(rk);
        if (nextBase != null) {
            if (isCurrentBaseTargetLocked(rk, nextBase)) {
                if (inFlightDeltaCountByRegion.getOrDefault(rk, 0) == 0 && !inFlightTasks.containsKey(task.key())) {
                    FetchTask nextTask = new FetchTask(task.epoch(), true, task.dimKey(), task.x(), task.z(),
                            nextBase.hash64(), regionDistSq(task.x(), task.z()), 0, 0L, nextBase.seq());
                    boolean stageWithoutEvictingFullOverflow =
                            queuedTasks.size() >= MAX_QUEUED_TASKS
                            && overflowBases.size() >= MAX_OVERFLOW_BASES
                            && !queuedTasks.containsKey(task.key())
                            && !overflowBases.containsKey(rk);
                    if (!stageWithoutEvictingFullOverflow && enqueueLocked(nextTask)) {
                        pendingBases.put(rk, nextBase);
                    } else {
                        pendingBases.remove(rk, nextBase);
                        if (overflowBases.size() >= MAX_OVERFLOW_BASES && !overflowBases.containsKey(rk)) {
                            putStagedRetryBaseLocked(rk, new OverflowBase(nextBase, false, 0L, 0L));
                        } else {
                            rememberOverflowBaseLocked(rk, nextBase);
                        }
                        absorbOverflowDeltasIntoDeferredLocked(rk);
                    }
                } else {
                    pendingBases.put(rk, nextBase);
                    deferredBases.put(rk, nextBase);
                }
                return;
            }
            pendingBases.remove(rk, nextBase);
        }

        if (!isCurrentBaseTaskLocked(task)) {
            pendingBases.remove(rk, task.targetBase());
            releaseDeferredDeltasWithoutPendingBaseLocked(task.epoch(), rk, false);
            pruneLatestBaseTargetsIfOversizedLocked(null);
            pruneLatestDeltaTargetsIfOversizedLocked(null);
            return;
        }

        if (applied) {
            if (pendingBases.remove(rk, task.targetBase())) {
                releaseDeferredDeltasWithoutPendingBaseLocked(task.epoch(), rk, true);
            }
        } else if (sinkNotReady && Objects.equals(pendingBases.get(rk), task.targetBase())) {
            sinkNotReadyRetries.incrementAndGet();
            if (task.sinkWaitAttempt() < MAX_SINK_NOT_READY_RETRIES) {
                // Voxy world/engine is still switching directories: retry cleanly (250ms->500ms->1s->2s)
                long backoffMs = Math.min(
                        SINK_NOT_READY_MAX_MS, SINK_NOT_READY_BASE_MS << Math.min(task.sinkWaitAttempt(), 3));
                FetchTask retryBase = new FetchTask(
                        task.epoch(), true, task.dimKey(), task.x(), task.z(),
                        task.hash64(), regionDistSq(task.x(), task.z()),
                        task.attempt(), task.sinkWaitAttempt() + 1, nowMs + backoffMs, task.announceSeq());
                boolean stageWithoutEvictingFullOverflow =
                        queuedTasks.size() >= MAX_QUEUED_TASKS
                        && overflowBases.size() >= MAX_OVERFLOW_BASES
                        && !queuedTasks.containsKey(task.key())
                        && !overflowBases.containsKey(rk);
                if (stageWithoutEvictingFullOverflow || !enqueueLocked(retryBase)) {
                    pendingBases.remove(rk, task.targetBase());
                    if (overflowBases.size() >= MAX_OVERFLOW_BASES && !overflowBases.containsKey(rk)) {
                        putStagedRetryBaseLocked(
                                rk,
                                new OverflowBase(
                                        task.targetBase(),
                                        false,
                                        0L,
                                        0L,
                                        retryBase.attempt(),
                                        retryBase.sinkWaitAttempt(),
                                        retryBase.readyAtMs()));
                    } else {
                        rememberOverflowBaseLocked(
                                rk,
                                task.targetBase(),
                                false,
                                0L,
                                0L,
                                retryBase.attempt(),
                                retryBase.sinkWaitAttempt(),
                                retryBase.readyAtMs());
                    }
                    absorbOverflowDeltasIntoDeferredLocked(rk);
                }
            } else {
                // Fast backoff exhausted: park Base (keeping pendingBases + deferredDeltas intact!) until engine aligns
                rememberWaitingForEngineBaseLocked(
                        rk, task.targetBase(), nowMs + SINK_NOT_READY_MAX_MS, engineReadyGeneration);
            }
        } else if (retryableFailure
                && Objects.equals(pendingBases.get(rk), task.targetBase())
                && task.attempt() < MAX_BASE_RETRIES) {
            // Transient outage/IO/404 failure: keep deferredDeltas held and retry Base
            long retryReadyMs = retryDelayOverrideMs >= 0L
                    ? nowMs + retryDelayOverrideMs
                    : (task.attempt() == 0
                        ? 0L
                        : nowMs + Math.min(2_000L, 100L << Math.min(task.attempt(), 4)));
            FetchTask retryBase = new FetchTask(
                    task.epoch(), true, task.dimKey(), task.x(), task.z(),
                    task.hash64(), regionDistSq(task.x(), task.z()),
                    task.attempt() + 1, task.sinkWaitAttempt(), retryReadyMs, task.announceSeq());
            boolean stageWithoutEvictingFullOverflow =
                    queuedTasks.size() >= MAX_QUEUED_TASKS
                    && overflowBases.size() >= MAX_OVERFLOW_BASES
                    && !queuedTasks.containsKey(task.key())
                    && !overflowBases.containsKey(rk);
            if (stageWithoutEvictingFullOverflow || !enqueueLocked(retryBase)) {
                pendingBases.remove(rk, task.targetBase());
                if (overflowBases.size() >= MAX_OVERFLOW_BASES && !overflowBases.containsKey(rk)) {
                    putStagedRetryBaseLocked(
                            rk,
                            new OverflowBase(
                                    task.targetBase(),
                                    false,
                                    0L,
                                    0L,
                                    retryBase.attempt(),
                                    retryBase.sinkWaitAttempt(),
                                    retryBase.readyAtMs()));
                } else {
                    rememberOverflowBaseLocked(
                            rk,
                            task.targetBase(),
                            false,
                            0L,
                            0L,
                            retryBase.attempt(),
                            retryBase.sinkWaitAttempt(),
                            retryBase.readyAtMs());
                }
                absorbOverflowDeltasIntoDeferredLocked(rk);
            }
        } else {
            // Permanent drop (404 / corrupt / max retries): invalidate any stale non-zero Base A in syncState and
            // mark pendingBaseReplayRegions so cross-epoch early Delta beats NEVER apply onto old Base A!
            syncState.invalidateRegion(task.dimKey(), task.x(), task.z());
            markPendingBaseReplayLocked(rk);
            if (permanent404 && task.hash64() != 0L) {
                Long prevBaseReval = lastBase404RevalidatedHash.get(rk);
                if (prevBaseReval == null || prevBaseReval != task.hash64()) {
                    lastBase404RevalidatedHash.put(rk, task.hash64());
                    this.delta404RevalidationPending = true;
                }
            }
            if (pendingBases.remove(rk, task.targetBase())) {
                takeDeferredRegionMapLocked(rk);
            }
        }
        pruneLatestBaseTargetsIfOversizedLocked(null);
        pruneLatestDeltaTargetsIfOversizedLocked(null);
    }

    synchronized void onDeltaFinished(
            FetchTask task, boolean applied, boolean sinkNotReady, boolean retryableFailure, long nowMs) {
        onDeltaFinished(task, applied, sinkNotReady, retryableFailure, nowMs, -1L, false);
    }

    synchronized void onDeltaFinished(
            FetchTask task,
            boolean applied,
            boolean sinkNotReady,
            boolean retryableFailure,
            long nowMs,
            long retryDelayOverrideMs,
            boolean permanent404) {
        task.markCancelled();
        boolean wasHandedToSink = tasksHandedToSink.remove(task);
        boolean wasInvalidated = invalidatedInFlightTasks.remove(task);
        if (!applied && wasHandedToSink) {
            syncState.invalidateDelta(task.dimKey(), task.x(), task.z());
        }
        // Reject stale callbacks from prior dimensions BEFORE decrementing inFlightDeltaCountByRegion or touching deferredBases!
        if (!isLive(task.epoch()) || !inFlightTasks.remove(task.key(), task)) {
            return;
        }
        V22ClientSyncState.RegionKey rk = task.regionKey();
        Integer after = inFlightDeltaCountByRegion.compute(rk, (k, v) -> (v == null || v <= 1) ? null : v - 1);
        int remaining = after == null ? 0 : after;

        if (remaining == 0) {
            TargetBase waitingBase = deferredBases.remove(rk);
            if (waitingBase != null) {
                if (isCurrentBaseTargetLocked(rk, waitingBase)) {
                    FetchTask baseTask = new FetchTask(
                            task.epoch(), true, task.dimKey(), rk.regionX(), rk.regionZ(),
                            waitingBase.hash64(), regionDistSq(rk.regionX(), rk.regionZ()),
                            0, 0L, waitingBase.seq());
                    boolean stageWithoutEvictingFullOverflow =
                            queuedTasks.size() >= MAX_QUEUED_TASKS
                            && overflowBases.size() >= MAX_OVERFLOW_BASES
                            && !queuedTasks.containsKey(baseTask.key())
                            && !overflowBases.containsKey(rk);
                    if (!stageWithoutEvictingFullOverflow && enqueueLocked(baseTask)) {
                        pendingBases.put(rk, waitingBase);
                    } else {
                        pendingBases.remove(rk, waitingBase);
                        if (overflowBases.size() >= MAX_OVERFLOW_BASES && !overflowBases.containsKey(rk)) {
                            putStagedRetryBaseLocked(rk, new OverflowBase(waitingBase, false, 0L, 0L));
                        } else {
                            rememberOverflowBaseLocked(rk, waitingBase);
                        }
                        absorbOverflowDeltasIntoDeferredLocked(rk);
                    }
                } else {
                    pendingBases.remove(rk, waitingBase);
                    releaseDeferredDeltasWithoutPendingBaseLocked(task.epoch(), rk, false);
                }
            }
        }

        TargetDelta replacement = pendingReplacementDeltas.remove(task.key());
        if (replacement != null) {
            boolean sameTargetAsTask = task.sameDeltaPayloadAs(replacement)
                    && replacement.seq() == task.announceSeq();
            if (!sameTargetAsTask || applied || (!sinkNotReady && !retryableFailure)) {
                if (isCurrentDeltaTargetLocked(task.key(), replacement)
                        && (hasUnappliedBaseLocked(rk)
                            || needsDeltaTargetInSyncStateLocked(task.dimKey(), task.x(), task.z(), replacement))) {
                    if (!hasUnappliedBaseLocked(rk)
                            && queuedTasks.size() >= MAX_QUEUED_TASKS
                            && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                            && !queuedTasks.containsKey(task.key())
                            && !overflowDeltas.containsKey(task.key())) {
                        putDeferredDeltaLocked(rk, task.key(), replacement);
                        regionsReadyToReleaseDeferred.add(rk);
                    } else {
                        dispatchDeltaTargetLocked(
                                task.epoch(), task.dimKey(), task.x(), task.z(), rk, task.key(), replacement,
                                false, 0L, 0L, 0, 0, 0L, true, chunkDistSq(task.x(), task.z()));
                    }
                }
                syncActiveClearColumnKeyLocked(task.key());
                pruneLatestDeltaTargetsIfOversizedLocked(null);
                return;
            }
        }
        if (wasInvalidated
                && !applied
                && !sinkNotReady
                && !retryableFailure
                && isCurrentDeltaTaskLocked(task)
                && (hasUnappliedBaseLocked(rk)
                    || needsDeltaTaskInSyncStateLocked(task))) {
            if (!hasUnappliedBaseLocked(rk)
                    && queuedTasks.size() >= MAX_QUEUED_TASKS
                    && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                    && !queuedTasks.containsKey(task.key())
                    && !overflowDeltas.containsKey(task.key())) {
                putDeferredDeltaLocked(rk, task.key(), task.targetDelta());
                regionsReadyToReleaseDeferred.add(rk);
            } else {
                dispatchDeltaTargetLocked(
                        task.epoch(), task.dimKey(), task.x(), task.z(), rk, task.key(), task.targetDelta(),
                        false, 0L, 0L, 0, 0, 0L, true, chunkDistSq(task.x(), task.z()));
            }
            syncActiveClearColumnKeyLocked(task.key());
            pruneLatestDeltaTargetsIfOversizedLocked(null);
            return;
        }

        if (!applied && sinkNotReady
                && isCurrentDeltaTaskLocked(task)
                && (hasUnappliedBaseLocked(rk)
                    || needsDeltaTaskInSyncStateLocked(task))) {
            sinkNotReadyRetries.incrementAndGet();
            deltaRetriesEnqueued.incrementAndGet();
            if (hasQueuedOrParkedBaseLocked(rk)) {
                boolean exhausted = task.sinkWaitAttempt() >= MAX_SINK_NOT_READY_RETRIES;
                long backoffMs = Math.min(
                        SINK_NOT_READY_MAX_MS, SINK_NOT_READY_BASE_MS << Math.min(task.sinkWaitAttempt(), 3));
                putDeferredDeltaLocked(
                        rk,
                        task.key(),
                        task.targetDelta(),
                        exhausted,
                        exhausted ? nowMs + SINK_NOT_READY_MAX_MS : 0L,
                        exhausted ? engineReadyGeneration : 0L,
                        task.attempt(),
                        exhausted ? 0 : task.sinkWaitAttempt() + 1,
                        exhausted ? 0L : nowMs + backoffMs);
            } else if (hasUnappliedTargetBaseLocked(rk)) {
                // Target Base is unapplied (dropped/evicted): do not re-enqueue onto missing Base!
            } else if (task.sinkWaitAttempt() < MAX_SINK_NOT_READY_RETRIES) {
                long backoffMs = Math.min(
                        SINK_NOT_READY_MAX_MS, SINK_NOT_READY_BASE_MS << Math.min(task.sinkWaitAttempt(), 3));
                FetchTask retryDelta = new FetchTask(
                        task.epoch(), false, task.dimKey(), task.x(), task.z(),
                        task.hash64(), chunkDistSq(task.x(), task.z()),
                        task.attempt(), task.sinkWaitAttempt() + 1, nowMs + backoffMs,
                        task.announceSeq(), task.clearColumn());
                boolean stageWithoutEvictingFullOverflow =
                        queuedTasks.size() >= MAX_QUEUED_TASKS
                        && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !queuedTasks.containsKey(task.key())
                        && !overflowDeltas.containsKey(task.key());
                if (stageWithoutEvictingFullOverflow || !enqueueLocked(retryDelta)) {
                    if (overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                            && !overflowDeltas.containsKey(task.key())) {
                        putDeferredDeltaLocked(
                                rk,
                                task.key(),
                                task.targetDelta(),
                                false,
                                0L,
                                0L,
                                retryDelta.attempt(),
                                retryDelta.sinkWaitAttempt(),
                                retryDelta.readyAtMs());
                        regionsReadyToReleaseDeferred.add(rk);
                    } else {
                        rememberOverflowDeltaLocked(
                                task.key(),
                                task.targetDelta(),
                                false,
                                0L,
                                0L,
                                retryDelta.attempt(),
                                retryDelta.sinkWaitAttempt(),
                                retryDelta.readyAtMs());
                    }
                }
            } else {
                rememberWaitingForEngineDeltaLocked(
                        task.key(),
                        task.targetDelta(),
                        nowMs + SINK_NOT_READY_MAX_MS,
                        engineReadyGeneration);
            }
            syncActiveClearColumnKeyLocked(task.key());
            pruneLatestDeltaTargetsIfOversizedLocked(null);
            return;
        }

        if (!applied && retryableFailure
                && isCurrentDeltaTaskLocked(task)
                && task.attempt() < MAX_DELTA_RETRIES
                && (hasUnappliedBaseLocked(rk)
                    || needsDeltaTaskInSyncStateLocked(task))) {
            deltaRetriesEnqueued.incrementAndGet();
            long backoffMs = retryDelayOverrideMs >= 0L
                    ? retryDelayOverrideMs
                    : Math.min(DELTA_RETRY_MAX_MS, DELTA_RETRY_BASE_MS << Math.min(task.attempt(), 4));
            if (hasQueuedOrParkedBaseLocked(rk)) {
                putDeferredDeltaLocked(
                        rk,
                        task.key(),
                        task.targetDelta(),
                        false,
                        0L,
                        0L,
                        task.attempt() + 1,
                        task.sinkWaitAttempt(),
                        nowMs + backoffMs);
            } else if (!hasUnappliedTargetBaseLocked(rk)) {
                FetchTask retryDelta = new FetchTask(
                        task.epoch(), false, task.dimKey(), task.x(), task.z(),
                        task.hash64(), chunkDistSq(task.x(), task.z()),
                        task.attempt() + 1, task.sinkWaitAttempt(), nowMs + backoffMs,
                        task.announceSeq(), task.clearColumn());
                boolean stageWithoutEvictingFullOverflow =
                        queuedTasks.size() >= MAX_QUEUED_TASKS
                        && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !queuedTasks.containsKey(task.key())
                        && !overflowDeltas.containsKey(task.key());
                if (stageWithoutEvictingFullOverflow || !enqueueLocked(retryDelta)) {
                    if (overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                            && !overflowDeltas.containsKey(task.key())) {
                        putDeferredDeltaLocked(
                                rk,
                                task.key(),
                                task.targetDelta(),
                                false,
                                0L,
                                0L,
                                retryDelta.attempt(),
                                retryDelta.sinkWaitAttempt(),
                                retryDelta.readyAtMs());
                        regionsReadyToReleaseDeferred.add(rk);
                    } else {
                        rememberOverflowDeltaLocked(
                                task.key(),
                                task.targetDelta(),
                                false,
                                0L,
                                0L,
                                retryDelta.attempt(),
                                retryDelta.sinkWaitAttempt(),
                                retryDelta.readyAtMs());
                    }
                }
            }
        } else if (!applied && permanent404 && !task.isClearColumn()) {
            revalidateRegionBaseAfterPermanentDelta404Locked(task, rk);
        }
        syncActiveClearColumnKeyLocked(task.key());
        pruneLatestDeltaTargetsIfOversizedLocked(null);
    }

    private void revalidateRegionBaseAfterPermanentDelta404Locked(
            FetchTask deltaTask, V22ClientSyncState.RegionKey rk) {
        if (deltaTask.hash64() == 0L) {
            return;
        }
        Long prevDeltaReval = lastDelta404RevalidatedHash.get(deltaTask.key());
        if (prevDeltaReval != null && prevDeltaReval == deltaTask.hash64()) {
            return;
        }
        lastDelta404RevalidatedHash.put(deltaTask.key(), deltaTask.hash64());
        this.delta404RevalidationPending = true;
        TargetBase latestBase = latestBaseTargets.get(rk);
        if (latestBase != null
                && latestBase.hash64() != 0L
                && !isActiveBaseRegionLocked(rk)) {
            Long prevReval = lastDelta404RevalidatedBase.get(rk);
            if (prevReval == null || prevReval != latestBase.hash64()) {
                lastDelta404RevalidatedBase.put(rk, latestBase.hash64());
                syncState.invalidateRegion(rk.dimKey(), rk.regionX(), rk.regionZ());
                markPendingBaseReplayLocked(rk);
                TaskKey baseKey = new TaskKey(true, rk.dimKey(), rk.regionX(), rk.regionZ());
                dispatchBaseTargetLocked(
                        deltaTask.epoch(), rk.dimKey(), rk.regionX(), rk.regionZ(), rk, baseKey, latestBase, true);
            }
        }
    }

    private void rememberWaitingForEngineBaseLocked(
            V22ClientSyncState.RegionKey rk,
            TargetBase target,
            long fallbackWakeAtMs,
            long parkedAtReadyGen) {
        if (!isCurrentBaseTargetLocked(rk, target)) {
            return;
        }
        OverflowBase prev = waitingForEngineBases.get(rk);
        if (prev != null) {
            if (prev.target().seq() > target.seq()) {
                return;
            }
            pendingBases.put(rk, target);
            removeOverflowBaseEntryLocked(rk);
            removeStagedRetryBaseLocked(rk);
            waitingForEngineBases.put(rk, new OverflowBase(target, true, fallbackWakeAtMs, parkedAtReadyGen));
            absorbOverflowDeltasIntoDeferredLocked(rk);
            refreshHasEngineWaitersLocked();
            return;
        }
        long candDist = rankedRegionDistance(rk.regionX(), rk.regionZ());
        while (waitingForEngineBases.size() >= MAX_WAITING_FOR_ENGINE_BASES) {
            var worst = waitingForEngineBases.farthest();
            var worstKey = worst.key();
            if (candDist >= worst.distSq()) {
                // Hard cap <= 8,192: incoming Base is farther than all 8,192 waiting Bases -> spill to overflowBases
                // (or stagedRetryBases if overflowBases is full) while keeping dependent Deltas inside deferredDeltas!
                pendingBases.remove(rk, target);
                if (overflowBases.size() >= MAX_OVERFLOW_BASES && !overflowBases.containsKey(rk)) {
                    putStagedRetryBaseLocked(
                            rk, new OverflowBase(target, true, fallbackWakeAtMs, parkedAtReadyGen));
                } else {
                    rememberOverflowBaseLocked(rk, target, true, fallbackWakeAtMs, parkedAtReadyGen);
                }
                absorbOverflowDeltasIntoDeferredLocked(rk);
                refreshHasEngineWaitersLocked();
                return;
            }
            OverflowBase evicted = waitingForEngineBases.remove(worstKey);
            if (evicted != null) {
                pendingBases.remove(worstKey, evicted.target());
                if (isCurrentBaseTargetLocked(worstKey, evicted.target())) {
                    if (overflowBases.size() >= MAX_OVERFLOW_BASES && !overflowBases.containsKey(worstKey)) {
                        putStagedRetryBaseLocked(
                                worstKey,
                                new OverflowBase(
                                        evicted.target(),
                                        true,
                                        evicted.fallbackWakeAtMs(),
                                        evicted.parkedAtReadyGen()));
                    } else {
                        rememberOverflowBaseLocked(
                                worstKey,
                                evicted.target(),
                                true,
                                evicted.fallbackWakeAtMs(),
                                evicted.parkedAtReadyGen());
                    }
                    absorbOverflowDeltasIntoDeferredLocked(worstKey);
                } else if (!hasQueuedOrParkedBaseLocked(worstKey)) {
                    takeDeferredRegionMapLocked(worstKey);
                }
            }
        }
        pendingBases.put(rk, target);
        removeOverflowBaseEntryLocked(rk);
        removeStagedRetryBaseLocked(rk);
        waitingForEngineBases.put(rk, new OverflowBase(target, true, fallbackWakeAtMs, parkedAtReadyGen));
        absorbOverflowDeltasIntoDeferredLocked(rk);
        refreshHasEngineWaitersLocked();
    }

    private void rememberWaitingForEngineDeltaLocked(
            TaskKey key,
            TargetDelta target,
            long fallbackWakeAtMs,
            long parkedAtReadyGen) {
        if (!isCurrentDeltaTargetLocked(key, target)) {
            return;
        }
        OverflowDelta prev = waitingForEngineDeltas.get(key);
        if (prev != null) {
            if (prev.target().seq() > target.seq()) {
                return;
            }
            putWaitingDeltaEntryLocked(key, new OverflowDelta(target, true, fallbackWakeAtMs, parkedAtReadyGen));
            return;
        }
        long candDist = rankedDistance(key.x(), key.z());
        while (waitingForEngineDeltas.size() >= MAX_WAITING_FOR_ENGINE_DELTAS) {
            var worst = waitingForEngineDeltas.farthest();
            var worstKey = worst.key();
            if (candDist >= worst.distSq()) {
                if (overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !overflowDeltas.containsKey(key)) {
                    V22ClientSyncState.RegionKey rk = regionKeyForDeltaTaskKey(key);
                    putDeferredDeltaLocked(rk, key, target, true, fallbackWakeAtMs, parkedAtReadyGen);
                    if (!hasUnappliedBaseLocked(rk)) {
                        regionsReadyToReleaseDeferred.add(rk);
                    }
                } else {
                    rememberOverflowDeltaLocked(key, target, true, fallbackWakeAtMs, parkedAtReadyGen);
                }
                return;
            }
            OverflowDelta evicted = removeWaitingDeltaEntryLocked(worstKey);
            if (evicted != null && isCurrentDeltaTargetLocked(worstKey, evicted.target())) {
                if (overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                        && !overflowDeltas.containsKey(worstKey)) {
                    V22ClientSyncState.RegionKey evictedRk = regionKeyForDeltaTaskKey(worstKey);
                    putDeferredDeltaLocked(
                            evictedRk,
                            worstKey,
                            evicted.target(),
                            true,
                            evicted.fallbackWakeAtMs(),
                            evicted.parkedAtReadyGen());
                    if (!hasUnappliedBaseLocked(evictedRk)) {
                        regionsReadyToReleaseDeferred.add(evictedRk);
                    }
                } else {
                    rememberOverflowDeltaLocked(
                            worstKey,
                            evicted.target(),
                            true,
                            evicted.fallbackWakeAtMs(),
                            evicted.parkedAtReadyGen());
                }
            }
        }
        putWaitingDeltaEntryLocked(key, new OverflowDelta(target, true, fallbackWakeAtMs, parkedAtReadyGen));
    }

    private boolean canPreemptFullQueueLocked(boolean candIsBase, long candDistSq) {
        if (queuedTasks.size() < MAX_QUEUED_TASKS) {
            return true;
        }
        FetchTask tail = queue.isEmpty() ? null : queue.last();
        if (tail == null) {
            return false;
        }
        boolean strictlyHigherPriority = candDistSq < tail.distSq()
                || (candDistSq == tail.distSq() && candIsBase && !tail.isBase());
        if (!strictlyHigherPriority) {
            return false;
        }
        return tail.isBase()
                ? overflowBases.size() < MAX_OVERFLOW_BASES
                : overflowDeltas.size() < MAX_OVERFLOW_DELTAS;
    }

    private void wakeReadyEngineWaitersLocked(int radiusChunks, long nowMs) {
        if (lastObservedSinkReady) refillRankedLocked(radiusChunks, nowMs, true);
    }

    private boolean enqueueLocked(FetchTask task) {
        TaskKey tk = task.key();
        FetchTask existing = queuedTasks.get(tk);
        if (existing != null) {
            if (existing.epoch() == task.epoch()
                    && existing.clearColumn() == task.clearColumn()
                    && existing.hash64() == task.hash64()
                    && existing.distSq() == task.distSq()
                    && existing.attempt() == task.attempt()
                    && existing.sinkWaitAttempt() == task.sinkWaitAttempt()
                    && existing.readyAtMs() == task.readyAtMs()
                    && existing.announceSeq() == task.announceSeq()) {
                return true;
            }
            queue.remove(existing);
            queuedTasks.put(tk, task);
            queue.add(task);
            if (!task.isBase()) {
                if (task.isClearColumn()) {
                    activeClearColumnKeys.add(tk);
                } else {
                    syncActiveClearColumnKeyLocked(tk);
                }
            }
            return true;
        }
        if (queuedTasks.size() >= MAX_QUEUED_TASKS) {
            FetchTask farthest = queue.isEmpty() ? null : queue.last();
            if (farthest == null || task.compareTo(farthest) >= 0) {
                return false;
            }
            if (task.isBase() != farthest.isBase()) {
                boolean farthestOverflowFull = farthest.isBase()
                        ? overflowBases.size() >= MAX_OVERFLOW_BASES
                        : overflowDeltas.size() >= MAX_OVERFLOW_DELTAS;
                boolean taskOverflowHasRoom = task.isBase()
                        ? overflowBases.size() < MAX_OVERFLOW_BASES
                        : overflowDeltas.size() < MAX_OVERFLOW_DELTAS;
                if (farthestOverflowFull && taskOverflowHasRoom) {
                    return false;
                }
            }
            queue.pollLast();
            queuedTasks.remove(farthest.key(), farthest);
            onTaskEvictedFromQueueLocked(farthest);
        }
        queuedTasks.put(tk, task);
        queue.add(task);
        if (!task.isBase()) {
            if (task.isClearColumn()) {
                activeClearColumnKeys.add(tk);
            } else {
                syncActiveClearColumnKeyLocked(tk);
            }
        }
        return true;
    }

    private void onTaskEvictedFromQueueLocked(FetchTask evicted) {
        if (evicted.isBase()) {
            V22ClientSyncState.RegionKey evictedRk = evicted.regionKey();
            // Clean pendingBases immediately so no evicted Base ever becomes an unrecoverable zombie lock!
            pendingBases.remove(evictedRk, evicted.targetBase());
            if (isCurrentBaseTaskLocked(evicted)) {
                rememberOverflowBaseLocked(
                        evictedRk,
                        evicted.targetBase(),
                        false,
                        0L,
                        0L,
                        evicted.attempt(),
                        evicted.sinkWaitAttempt(),
                        evicted.readyAtMs());
                absorbOverflowDeltasIntoDeferredLocked(evictedRk);
            } else if (!hasQueuedOrParkedBaseLocked(evictedRk)) {
                takeDeferredRegionMapLocked(evictedRk);
            }
        } else if (isCurrentDeltaTaskLocked(evicted)) {
            rememberOverflowDeltaLocked(
                    evicted.key(),
                    evicted.targetDelta(),
                    false,
                    0L,
                    0L,
                    evicted.attempt(),
                    evicted.sinkWaitAttempt(),
                    evicted.readyAtMs());
            if (evicted.isClearColumn()) {
                syncActiveClearColumnKeyLocked(evicted.key());
            }
        } else if (evicted.isClearColumn()) {
            syncActiveClearColumnKeyLocked(evicted.key());
        }
    }

    private void rememberOverflowBaseLocked(V22ClientSyncState.RegionKey rk, TargetBase target) {
        rememberOverflowBaseLocked(rk, target, false, 0L, 0L, 0, 0, 0L);
    }

    private void rememberOverflowBaseLocked(
            V22ClientSyncState.RegionKey rk,
            TargetBase target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen) {
        rememberOverflowBaseLocked(rk, target, waitingForEngine, fallbackWakeAtMs, parkedAtReadyGen, 0, 0, 0L);
    }

    private void rememberOverflowBaseLocked(
            V22ClientSyncState.RegionKey rk,
            TargetBase target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) {
        if (!isCurrentBaseTargetLocked(rk, target)) {
            return;
        }
        regionsReadyToReleaseDeferred.remove(rk);
        OverflowBase prev = overflowBases.get(rk);
        if (prev != null && prev.target().seq() > target.seq()) {
            return;
        }
        boolean keepWait = waitingForEngine;
        long keepWakeAt = fallbackWakeAtMs;
        long keepGen = parkedAtReadyGen;
        int keepAttempt = attempt;
        int keepSinkWait = sinkWaitAttempt;
        long keepReadyAt = readyAtMs;
        if (prev != null && prev.target().samePayloadAs(target)) {
            if (!keepWait && prev.waitingForEngine()) {
                keepWait = true;
                keepWakeAt = prev.fallbackWakeAtMs();
                keepGen = prev.parkedAtReadyGen();
            }
            if (keepAttempt == 0 && keepSinkWait == 0 && keepReadyAt == 0L) {
                keepAttempt = prev.attempt();
                keepSinkWait = prev.sinkWaitAttempt();
                keepReadyAt = prev.readyAtMs();
            }
        }
        putOverflowBaseEntryLocked(
                rk,
                new OverflowBase(
                        target, keepWait, keepWakeAt, keepGen, keepAttempt, keepSinkWait, keepReadyAt));
        if (overflowBases.size() > MAX_OVERFLOW_BASES) {
            pruneFarthestOverflowBaseLocked();
        }
    }

    private void pruneFarthestOverflowBaseLocked() {
        discardBaseLocked(overflowBases, overflowBases.farthest().key());
    }

    private void rememberOverflowDeltaLocked(TaskKey key, TargetDelta target) {
        rememberOverflowDeltaLocked(key, target, false, 0L, 0L, 0, 0, 0L);
    }

    private void rememberOverflowDeltaLocked(
            TaskKey key,
            TargetDelta target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen) {
        rememberOverflowDeltaLocked(key, target, waitingForEngine, fallbackWakeAtMs, parkedAtReadyGen, 0, 0, 0L);
    }

    private void rememberOverflowDeltaLocked(
            TaskKey key,
            TargetDelta target,
            boolean waitingForEngine,
            long fallbackWakeAtMs,
            long parkedAtReadyGen,
            int attempt,
            int sinkWaitAttempt,
            long readyAtMs) {
        if (!isCurrentDeltaTargetLocked(key, target)) {
            return;
        }
        OverflowDelta prev = overflowDeltas.get(key);
        if (prev != null && prev.target().seq() > target.seq()) {
            return;
        }
        boolean keepWait = waitingForEngine;
        long keepWakeAt = fallbackWakeAtMs;
        long keepGen = parkedAtReadyGen;
        int keepAttempt = attempt;
        int keepSinkWait = sinkWaitAttempt;
        long keepReadyAt = readyAtMs;
        if (prev != null && prev.target().samePayloadAs(target)) {
            if (!keepWait && prev.waitingForEngine()) {
                keepWait = true;
                keepWakeAt = prev.fallbackWakeAtMs();
                keepGen = prev.parkedAtReadyGen();
            }
            if (keepAttempt == 0 && keepSinkWait == 0 && keepReadyAt == 0L) {
                keepAttempt = prev.attempt();
                keepSinkWait = prev.sinkWaitAttempt();
                keepReadyAt = prev.readyAtMs();
            }
        }
        putOverflowDeltaEntryLocked(
                key,
                new OverflowDelta(
                        target, keepWait, keepWakeAt, keepGen, keepAttempt, keepSinkWait, keepReadyAt));
        if (overflowDeltas.size() > MAX_OVERFLOW_DELTAS) {
            var worstKey = overflowDeltas.farthest().key();
            OverflowDelta evicted = removeOverflowDeltaEntryLocked(worstKey);
            if (evicted != null
                    && evicted.target().clearColumn()
                    && isCurrentDeltaTargetLocked(worstKey, evicted.target())) {
                V22ClientSyncState.RegionKey evictedRk = regionKeyForDeltaTaskKey(worstKey);
                putDeferredDeltaLocked(
                        evictedRk,
                        worstKey,
                        evicted.target(),
                        evicted.waitingForEngine(),
                        evicted.fallbackWakeAtMs(),
                        evicted.parkedAtReadyGen(),
                        evicted.attempt(),
                        evicted.sinkWaitAttempt(),
                        evicted.readyAtMs());
                if (!hasUnappliedBaseLocked(evictedRk)) {
                    regionsReadyToReleaseDeferred.add(evictedRk);
                }
                syncActiveClearColumnKeyLocked(worstKey);
            }
        }
    }

    private void absorbOverflowDeltasIntoDeferredLocked(V22ClientSyncState.RegionKey rk) {
        regionsReadyToReleaseDeferred.remove(rk);
        Set<TaskKey> ovKeys = overflowDeltasByRegion.remove(rk);
        if (ovKeys != null && !ovKeys.isEmpty()) {
            for (TaskKey tk : ovKeys) {
                OverflowDelta od = overflowDeltas.remove(tk);
                if (od != null) {
                    putDeferredDeltaLocked(
                            rk,
                            tk,
                            od.target(),
                            od.waitingForEngine(),
                            od.fallbackWakeAtMs(),
                            od.parkedAtReadyGen(),
                            od.attempt(),
                            od.sinkWaitAttempt(),
                            od.readyAtMs());
                    if (od.target().clearColumn()) {
                        syncActiveClearColumnKeyLocked(tk);
                    }
                }
            }
            refreshHasEngineWaitersLocked();
        }
        Set<TaskKey> waitKeys = waitingForEngineDeltasByRegion.remove(rk);
        if (waitKeys != null && !waitKeys.isEmpty()) {
            boolean removedAny = false;
            for (TaskKey tk : waitKeys) {
                OverflowDelta wd = waitingForEngineDeltas.remove(tk);
                if (wd != null) {
                    removedAny = true;
                    putDeferredDeltaLocked(
                            rk,
                            tk,
                            wd.target(),
                            true,
                            wd.fallbackWakeAtMs(),
                            wd.parkedAtReadyGen());
                    if (wd.target().clearColumn()) {
                        syncActiveClearColumnKeyLocked(tk);
                    }
                }
            }
            if (removedAny) {
                refreshHasEngineWaitersLocked();
            }
        }
    }

    private void noteRadiusPrunedLocked(int radiusChunks) {
        if (radiusChunks > 0 && lastSentViewRadius > 0 && radiusChunks < lastSentViewRadius) {
            minPrunedRadiusChunks = Math.min(minPrunedRadiusChunks, radiusChunks);
        }
    }

    synchronized void onTick(int cx, int cz, int radiusChunks, boolean sinkReady, long nowMs) {
        if (closed.get()) return;
        this.lastTickNowMs = nowMs;
        boolean radiusShrank = radiusChunks < lastTickRadiusChunks;
        this.lastTickRadiusChunks = radiusChunks;
        noteRadiusPrunedLocked(radiusChunks);
        boolean movedSignificantly = applyPlayerPositionLocked(cx, cz);
        if ((movedSignificantly || radiusShrank) && radiusChunks > 0) {
            for (FetchTask task : inFlightTasks.values()) {
                if (task.isCancelled() || task.isClearColumn() || !outsideView(task, radiusChunks + 64)) continue;
                task.abandonTransfer();
                // Keep the authoritative replacement behind the existing callback. Normal polling
                // parks it outside the view, or immediately resumes it if the player came back.
                if (task.isBase()) {
                    deferredBases.putIfAbsent(task.regionKey(), task.targetBase());
                } else {
                    pendingReplacementDeltas.putIfAbsent(task.key(), task.targetDelta());
                }
            }
        }
        boolean justBecameReady = !lastObservedSinkReady && sinkReady;
        if (justBecameReady) {
            engineReadyGeneration++;
        }
        lastObservedSinkReady = sinkReady;
        if (!quarantinedBases.isEmpty() || !quarantinedDeltas.isEmpty()) {
            reconcileOutOfRangeQuarantineLocked(radiusChunks, nowMs);
        }
        if (sinkReady
                && (!waitingForEngineBases.isEmpty()
                    || !waitingForEngineDeltas.isEmpty())) {
            wakeReadyEngineWaitersLocked(radiusChunks, nowMs);
        }
        if ((!overflowBases.isEmpty()
                    || !stagedRetryBases.isEmpty()
                    || !overflowDeltas.isEmpty()
                    || !regionsReadyToReleaseDeferred.isEmpty())
                && (movedSignificantly
                    || justBecameReady
                    || queuedTasks.size() < MAX_QUEUED_TASKS
                    || (!stagedRetryBases.isEmpty() && overflowBases.size() < MAX_OVERFLOW_BASES)
                    || (!regionsReadyToReleaseDeferred.isEmpty() && overflowDeltas.size() < MAX_OVERFLOW_DELTAS))) {
            refillOverflowLocked(radiusChunks, nowMs);
        }
    }

    private boolean applyPlayerPositionLocked(int cx, int cz) {
        boolean firstPos = !this.hasPlayerPos;
        this.playerCx = cx;
        this.playerCz = cz;
        this.hasPlayerPos = true;
        boolean movedSignificantly = firstPos
                || !this.rankedWithPlayerPos
                || Math.abs((long) cx - this.rankedPlayerCx) >= 16
                || Math.abs((long) cz - this.rankedPlayerCz) >= 16;
        if (movedSignificantly) {
            this.rankedPlayerCx = cx;
            this.rankedPlayerCz = cz;
            this.rankedWithPlayerPos = true;
            reRankQueuedTasksLocked();
            overflowBases.rerank();
            stagedRetryBases.rerank();
            overflowDeltas.rerank();
            waitingForEngineBases.rerank();
            waitingForEngineDeltas.rerank();
        }
        return movedSignificantly;
    }

    private void reRankQueuedTasksLocked() {
        int n = queuedTasks.size();
        if (n == 0) {
            queue.clear();
            return;
        }
        FetchTask[] updatedArr = new FetchTask[n];
        int count = 0;
        for (FetchTask old : queuedTasks.values()) {
            if (old.isBase() ? !isCurrentBaseTaskLocked(old) : !isCurrentDeltaTaskLocked(old)) {
                old.markCancelled();
                if (old.isClearColumn()) {
                    syncActiveClearColumnKeyLocked(old.key());
                }
                continue;
            }
            long nextDist = old.isBase()
                    ? rankedRegionDistance(old.x(), old.z())
                    : rankedDistance(old.x(), old.z());
            updatedArr[count++] = old.withDistSq(nextDist);
        }
        queue.clear();
        queuedTasks.clear();
        java.util.Arrays.sort(updatedArr, 0, count);
        for (int i = 0; i < count; i++) {
            FetchTask u = updatedArr[i];
            queuedTasks.put(u.key(), u);
            queue.add(u);
        }
    }

    private void refillOverflowLocked(int radiusChunks, long nowMs) {
        refillRankedLocked(radiusChunks, nowMs, false);
        drainPendingDeferredReleasesLocked(radiusChunks, nowMs);
    }

    private void refillRankedLocked(int radiusChunks, long nowMs, boolean engineWaiters) {
        int maxDist = radiusChunks > 0 ? radiusChunks + 64 : Integer.MAX_VALUE;
        int baseLimit = maxDist == Integer.MAX_VALUE ? maxDist : maxDist + 16;
        var bases = engineWaiters ? waitingForEngineBases : overflowBases;
        bases.discardOutside(hasPlayerPos, playerCx, playerCz, baseLimit,
                rk -> quarantineOrDiscardBaseLocked(bases, rk, radiusChunks, nowMs));
        if (!engineWaiters) {
            stagedRetryBases.discardOutside(hasPlayerPos, playerCx, playerCz, baseLimit,
                    rk -> quarantineOrDiscardBaseLocked(stagedRetryBases, rk, radiusChunks, nowMs));
        }
        while (!bases.isEmpty() || (!engineWaiters && !stagedRetryBases.isEmpty())) {
            boolean full = queuedTasks.size() >= MAX_QUEUED_TASKS;
            FetchTask tail = full && !queue.isEmpty() ? queue.last() : null;
            long retryLimit = tail != null && tail.readyAtMs() <= nowMs ? nowMs : Long.MAX_VALUE;
            var source = bases;
            var best = bases.nearest(engineReadyGeneration, lastObservedSinkReady, nowMs, retryLimit);
            if (!engineWaiters && (!full || overflowBases.size() < MAX_OVERFLOW_BASES)) {
                var staged = stagedRetryBases.nearest(engineReadyGeneration, lastObservedSinkReady, nowMs, retryLimit);
                // The previous stable sort visited overflow before staging at equal distance.
                if (staged != null && (best == null || staged.distSq() < best.distSq())) {
                    best = staged;
                    source = stagedRetryBases;
                }
            }
            if (best == null) break;
            var rk = best.key();
            var base = best.value();
            var key = new TaskKey(true, rk.dimKey(), rk.regionX(), rk.regionZ());
            if (!isCurrentBaseTargetLocked(rk, base.target())) {
                discardBaseLocked(source, rk);
                continue;
            }
            if (full) {
                if (engineWaiters) {
                    if (!inFlightTasks.containsKey(key) && !queuedTasks.containsKey(key)
                            && inFlightDeltaCountByRegion.getOrDefault(rk, 0) == 0
                            && !canPreemptFullQueueLocked(true, best.distSq())) {
                        break;
                    }
                } else if (tail == null || best.distSq() > tail.distSq()
                        || (best.distSq() == tail.distSq() && tail.isBase())
                        || (!tail.isBase() && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS)) {
                    break;
                }
            }
            source.remove(rk);
            dispatchBaseTargetLocked(dimEpoch, rk.dimKey(), rk.regionX(), rk.regionZ(), rk, key, base.target(),
                    base.waitingForEngine(), base.fallbackWakeAtMs(), base.parkedAtReadyGen(), base.attempt(),
                    base.sinkWaitAttempt(), base.readyAtMs(), true, best.distSq());
        }

        if (!engineWaiters) promoteStagedRetryBasesLocked();

        refillRankedDeltasLocked(maxDist, radiusChunks, nowMs, engineWaiters);
        refreshHasEngineWaitersLocked();
    }

    private void refillRankedDeltasLocked(int maxDist, int radiusChunks, long nowMs, boolean engineWaiters) {
        var deltas = engineWaiters ? waitingForEngineDeltas : overflowDeltas;
        deltas.discardOutside(hasPlayerPos, playerCx, playerCz, maxDist,
                key -> quarantineOrRemoveParkedDeltaLocked(key, engineWaiters, radiusChunks, nowMs));
        while (!deltas.isEmpty()) {
            boolean full = queuedTasks.size() >= MAX_QUEUED_TASKS;
            FetchTask tail = full && !queue.isEmpty() ? queue.last() : null;
            long retryLimit = tail != null && tail.readyAtMs() <= nowMs ? nowMs : Long.MAX_VALUE;
            var best = deltas.nearest(engineReadyGeneration, lastObservedSinkReady, nowMs, retryLimit);
            if (best == null) break;
            var key = best.key();
            var rk = regionKeyForDeltaTaskKey(key);
            var delta = best.value();
            if (!isCurrentDeltaTargetLocked(key, delta.target())) {
                removeParkedDeltaLocked(key, engineWaiters);
                continue;
            }
            if (hasQueuedOrParkedBaseLocked(rk)) {
                putDeferredDeltaLocked(rk, key, delta.target(), delta.waitingForEngine(), delta.fallbackWakeAtMs(),
                        delta.parkedAtReadyGen(), delta.attempt(), delta.sinkWaitAttempt(), delta.readyAtMs());
                removeParkedDeltaLocked(key, engineWaiters);
                continue;
            }
            if (hasUnappliedTargetBaseLocked(rk) || (!inFlightTasks.containsKey(key)
                    && !needsDeltaTargetInSyncStateLocked(key.dimKey(), key.x(), key.z(), delta.target()))) {
                removeParkedDeltaLocked(key, engineWaiters);
                continue;
            }
            if (full) {
                if (engineWaiters) {
                    if (!inFlightTasks.containsKey(key) && !queuedTasks.containsKey(key)
                            && !canPreemptFullQueueLocked(false, best.distSq())) {
                        break;
                    }
                } else if (tail == null || best.distSq() >= tail.distSq()
                        || (tail.isBase() && overflowBases.size() >= MAX_OVERFLOW_BASES)) {
                    break;
                }
            }
            removeParkedDeltaLocked(key, engineWaiters);
            dispatchDeltaTargetLocked(dimEpoch, key.dimKey(), key.x(), key.z(), rk, key, delta.target(),
                    delta.waitingForEngine(), delta.fallbackWakeAtMs(), delta.parkedAtReadyGen(), delta.attempt(),
                    delta.sinkWaitAttempt(), delta.readyAtMs(), true, best.distSq());
        }
    }

    private void promoteStagedRetryBasesLocked() {
        while (!stagedRetryBases.isEmpty() && overflowBases.size() < MAX_OVERFLOW_BASES) {
            var rk = stagedRetryBases.oldestKey();
            var staged = removeStagedRetryBaseLocked(rk);
            rememberOverflowBaseLocked(rk, staged.target(), staged.waitingForEngine(), staged.fallbackWakeAtMs(),
                    staged.parkedAtReadyGen(), staged.attempt(), staged.sinkWaitAttempt(), staged.readyAtMs());
        }
    }

    private void discardBaseLocked(RankedWorkTable<V22ClientSyncState.RegionKey, OverflowBase> source,
                                   V22ClientSyncState.RegionKey rk) {
        var base = source.remove(rk);
        if (base == null) return;
        if (source == waitingForEngineBases) pendingBases.remove(rk, base.target());
        if (base.waitingForEngine()) refreshHasEngineWaitersLocked();
        if (!hasQueuedOrParkedBaseLocked(rk)) takeDeferredRegionMapLocked(rk);
    }

    private void quarantineOrDiscardBaseLocked(
            RankedWorkTable<V22ClientSyncState.RegionKey, OverflowBase> source,
            V22ClientSyncState.RegionKey rk,
            int radiusChunks,
            long nowMs) {
        noteRadiusPrunedLocked(radiusChunks);
        var base = source.remove(rk);
        if (base == null) return;
        if (source == waitingForEngineBases) pendingBases.remove(rk, base.target());
        if (base.waitingForEngine()) refreshHasEngineWaitersLocked();
        if (nowMs > 0L && isCurrentBaseTargetLocked(rk, base.target())) {
            quarantineBaseLocked(rk, base, nowMs);
        } else if (!hasQueuedOrParkedBaseLocked(rk)) {
            takeDeferredRegionMapLocked(rk);
        }
    }

    private void quarantineBaseLocked(
            V22ClientSyncState.RegionKey rk, OverflowBase base, long nowMs) {
        QuarantinedBase prev = quarantinedBases.get(rk);
        long since = prev != null && prev.base().target().samePayloadAs(base.target())
                ? prev.outOfRangeSinceMs()
                : nowMs;
        quarantinedBases.remove(rk);
        quarantinedBases.put(rk, new QuarantinedBase(base, since));
        while (quarantinedBases.size() > MAX_QUARANTINE_BASES) {
            var eldest = quarantinedBases.entrySet().iterator();
            if (!eldest.hasNext()) break;
            var victim = eldest.next();
            eldest.remove();
            permanentlyDropQuarantinedBaseLocked(victim.getKey(), victim.getValue().base());
        }
    }

    private void permanentlyDropQuarantinedBaseLocked(
            V22ClientSyncState.RegionKey rk, OverflowBase base) {
        if (!hasQueuedOrParkedBaseLocked(rk)) {
            takeDeferredRegionMapLocked(rk);
        }
        TargetBase cur = latestBaseTargets.get(rk);
        if (cur != null && cur.equals(base.target()) && !isActiveBaseRegionLocked(rk)) {
            long appliedHash = syncState.getBaseHash(rk.dimKey(), rk.regionX(), rk.regionZ());
            if (appliedHash == 0L && !pendingBaseReplayRegions.containsKey(rk)
                    && !syncState.needsBaseReplay(rk.dimKey(), rk.regionX(), rk.regionZ())) {
                latestBaseTargets.remove(rk);
                syncState.pruneCleanInvalidatedRegion(rk.dimKey(), rk.regionX(), rk.regionZ());
            }
        }
    }

    private void removeParkedDeltaLocked(TaskKey key, boolean engineWaiter) {
        if (engineWaiter) removeWaitingDeltaEntryLocked(key);
        else removeOverflowDeltaEntryLocked(key);
    }

    private void quarantineOrRemoveParkedDeltaLocked(
            TaskKey key, boolean engineWaiter, int radiusChunks, long nowMs) {
        noteRadiusPrunedLocked(radiusChunks);
        OverflowDelta removed = engineWaiter
                ? removeWaitingDeltaEntryLocked(key)
                : removeOverflowDeltaEntryLocked(key);
        if (removed == null || removed.target().clearColumn()) {
            return;
        }
        if (nowMs > 0L && isCurrentDeltaTargetLocked(key, removed.target())) {
            quarantineDeltaLocked(key, removed, nowMs);
        }
    }

    private void quarantineDeltaLocked(TaskKey key, OverflowDelta delta, long nowMs) {
        QuarantinedDelta prev = quarantinedDeltas.get(key);
        long since = prev != null && prev.delta().target().samePayloadAs(delta.target())
                ? prev.outOfRangeSinceMs()
                : nowMs;
        quarantinedDeltas.remove(key);
        quarantinedDeltas.put(key, new QuarantinedDelta(delta, since));
        while (quarantinedDeltas.size() > MAX_QUARANTINE_DELTAS) {
            var eldest = quarantinedDeltas.entrySet().iterator();
            if (!eldest.hasNext()) break;
            var victim = eldest.next();
            eldest.remove();
            permanentlyDropQuarantinedDeltaLocked(victim.getKey(), victim.getValue().delta());
        }
    }

    private void permanentlyDropQuarantinedDeltaLocked(TaskKey key, OverflowDelta delta) {
        // Keep latestDeltaTargets monotonic fencing history intact (matching pre-quarantine discardOutside
        // behavior); oversized idle entries are reclaimed by pruneLatestDeltaTargetsIfOversizedLocked.
    }

    private void reconcileOutOfRangeQuarantineLocked(int radiusChunks, long nowMs) {
        int maxDist = radiusChunks > 0 ? radiusChunks + 64 : Integer.MAX_VALUE;
        int baseLimit = maxDist == Integer.MAX_VALUE ? maxDist : maxDist + 16;

        if (!quarantinedBases.isEmpty()) {
            List<Map.Entry<V22ClientSyncState.RegionKey, QuarantinedBase>> readyBases = null;
            var it = quarantinedBases.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                V22ClientSyncState.RegionKey rk = entry.getKey();
                QuarantinedBase qb = entry.getValue();
                OverflowBase b = qb.base();
                if (!isCurrentBaseTargetLocked(rk, b.target())) {
                    it.remove();
                    continue;
                }
                boolean inRange = !hasPlayerPos || baseLimit == Integer.MAX_VALUE
                        || Math.max(
                                Math.abs(regionCenter(rk.regionX()) - playerCx),
                                Math.abs(regionCenter(rk.regionZ()) - playerCz)) <= baseLimit;
                if (inRange) {
                    it.remove();
                    if (readyBases == null) readyBases = new ArrayList<>();
                    readyBases.add(entry);
                } else if (nowMs > 0L && nowMs - qb.outOfRangeSinceMs() >= OUT_OF_RANGE_HYSTERESIS_MS) {
                    it.remove();
                    permanentlyDropQuarantinedBaseLocked(rk, b);
                }
            }
            if (readyBases != null) {
                for (var e : readyBases) {
                    V22ClientSyncState.RegionKey rk = e.getKey();
                    OverflowBase b = e.getValue().base();
                    TaskKey bk = new TaskKey(true, rk.dimKey(), rk.regionX(), rk.regionZ());
                    dispatchBaseTargetLocked(
                            dimEpoch, rk.dimKey(), rk.regionX(), rk.regionZ(), rk, bk, b.target(),
                            b.waitingForEngine(), b.fallbackWakeAtMs(), b.parkedAtReadyGen(),
                            b.attempt(), b.sinkWaitAttempt(), b.readyAtMs(), true,
                            regionDistSq(rk.regionX(), rk.regionZ()));
                }
            }
        }

        if (!quarantinedDeltas.isEmpty()) {
            List<Map.Entry<TaskKey, QuarantinedDelta>> readyDeltas = null;
            var it = quarantinedDeltas.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                TaskKey tk = entry.getKey();
                QuarantinedDelta qd = entry.getValue();
                OverflowDelta d = qd.delta();
                if (!isCurrentDeltaTargetLocked(tk, d.target())) {
                    it.remove();
                    continue;
                }
                boolean inRange = !hasPlayerPos || maxDist == Integer.MAX_VALUE
                        || Math.max(Math.abs(tk.x() - playerCx), Math.abs(tk.z() - playerCz)) <= maxDist;
                if (inRange) {
                    it.remove();
                    if (readyDeltas == null) readyDeltas = new ArrayList<>();
                    readyDeltas.add(entry);
                } else if (nowMs > 0L && nowMs - qd.outOfRangeSinceMs() >= OUT_OF_RANGE_HYSTERESIS_MS) {
                    it.remove();
                    permanentlyDropQuarantinedDeltaLocked(tk, d);
                }
            }
            if (readyDeltas != null) {
                for (var e : readyDeltas) {
                    TaskKey tk = e.getKey();
                    OverflowDelta d = e.getValue().delta();
                    V22ClientSyncState.RegionKey rk = regionKeyForDeltaTaskKey(tk);
                    dispatchDeltaTargetLocked(
                            dimEpoch, tk.dimKey(), tk.x(), tk.z(), rk, tk, d.target(),
                            d.waitingForEngine(), d.fallbackWakeAtMs(), d.parkedAtReadyGen(),
                            d.attempt(), d.sinkWaitAttempt(), d.readyAtMs(), true,
                            chunkDistSq(tk.x(), tk.z()));
                }
            }
        }
    }

    private void drainPendingDeferredReleasesLocked(int radiusChunks, long nowMs) {
        if (regionsReadyToReleaseDeferred.isEmpty() || !isLive(dimEpoch)) {
            return;
        }
        int maxDist = radiusChunks > 0 ? radiusChunks + 64 : Integer.MAX_VALUE;
        var regIt = regionsReadyToReleaseDeferred.iterator();
        while (regIt.hasNext()) {
            V22ClientSyncState.RegionKey rk = regIt.next();
            if (hasUnappliedBaseLocked(rk)) {
                regIt.remove();
                continue;
            }
            Map<Long, DeferredDelta> waiting = deferredDeltas.get(rk);
            if (waiting == null || waiting.isEmpty()) {
                deferredDeltas.remove(rk);
                regIt.remove();
                continue;
            }
            boolean pausedForCapacity = false;
            var slotIt = waiting.entrySet().iterator();
            while (slotIt.hasNext()) {
                var e = slotIt.next();
                int cx = CdnUrlSchema.unpackX(e.getKey());
                int cz = CdnUrlSchema.unpackZ(e.getKey());
                TaskKey deltaKey = new TaskKey(false, rk.dimKey(), cx, cz);
                DeferredDelta dd = e.getValue();
                TargetDelta target = dd.target();
                if (!isCurrentDeltaTargetLocked(deltaKey, target)) {
                    slotIt.remove();
                    deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                    if (target.clearColumn()) {
                        syncActiveClearColumnKeyLocked(deltaKey);
                    }
                    continue;
                }
                if (hasPlayerPos && maxDist != Integer.MAX_VALUE) {
                    int cheb = Math.max(Math.abs(cx - playerCx), Math.abs(cz - playerCz));
                    if (cheb > maxDist) {
                        noteRadiusPrunedLocked(radiusChunks);
                        slotIt.remove();
                        deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                        if (target.clearColumn()) {
                            syncActiveClearColumnKeyLocked(deltaKey);
                        } else if (nowMs > 0L) {
                            quarantineDeltaLocked(
                                    deltaKey,
                                    new OverflowDelta(
                                            target,
                                            dd.waitingForEngine(),
                                            dd.fallbackWakeAtMs(),
                                            dd.parkedAtReadyGen(),
                                            dd.attempt(),
                                            dd.sinkWaitAttempt(),
                                            dd.readyAtMs()),
                                    nowMs);
                        }
                        continue;
                    }
                }
                if (inFlightTasks.get(deltaKey) == null
                        && !needsDeltaTargetInSyncStateLocked(rk.dimKey(), cx, cz, target)) {
                    slotIt.remove();
                    deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                    if (target.clearColumn()) {
                        syncActiveClearColumnKeyLocked(deltaKey);
                    }
                    continue;
                }
                boolean parkInWaiting = dd.waitingForEngine()
                        && inFlightTasks.get(deltaKey) == null
                        && !isEngineWaitSatisfiedLocked(dd.fallbackWakeAtMs(), dd.parkedAtReadyGen(), nowMs);
                if (parkInWaiting) {
                    if (waitingForEngineDeltas.size() >= MAX_WAITING_FOR_ENGINE_DELTAS
                            && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS
                            && !waitingForEngineDeltas.containsKey(deltaKey)
                            && !overflowDeltas.containsKey(deltaKey)) {
                        pausedForCapacity = true;
                        break;
                    }
                    slotIt.remove();
                    deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                    rememberWaitingForEngineDeltaLocked(
                            deltaKey, target, dd.fallbackWakeAtMs(), dd.parkedAtReadyGen());
                    if (target.clearColumn()) {
                        syncActiveClearColumnKeyLocked(deltaKey);
                    }
                    continue;
                }
                if (!inFlightTasks.containsKey(deltaKey)
                        && !queuedTasks.containsKey(deltaKey)
                        && !overflowDeltas.containsKey(deltaKey)
                        && queuedTasks.size() >= MAX_QUEUED_TASKS
                        && overflowDeltas.size() >= MAX_OVERFLOW_DELTAS) {
                    pausedForCapacity = true;
                    break;
                }
                slotIt.remove();
                deferredDeltaCount = Math.max(0, deferredDeltaCount - 1);
                if (dd.readyAtMs() > nowMs
                        && queuedTasks.size() >= MAX_QUEUED_TASKS
                        && !queuedTasks.containsKey(deltaKey)
                        && (overflowDeltas.size() < MAX_OVERFLOW_DELTAS
                            || overflowDeltas.containsKey(deltaKey))) {
                    rememberOverflowDeltaLocked(
                            deltaKey,
                            target,
                            dd.waitingForEngine(),
                            dd.fallbackWakeAtMs(),
                            dd.parkedAtReadyGen(),
                            dd.attempt(),
                            dd.sinkWaitAttempt(),
                            dd.readyAtMs());
                } else {
                    dispatchDeltaTargetLocked(
                            dimEpoch,
                            rk.dimKey(),
                            cx,
                            cz,
                            rk,
                            deltaKey,
                            target,
                            dd.waitingForEngine(),
                            dd.fallbackWakeAtMs(),
                            dd.parkedAtReadyGen(),
                            dd.attempt(),
                            dd.sinkWaitAttempt(),
                            dd.readyAtMs(),
                            true, chunkDistSq(cx, cz));
                }
                if (target.clearColumn()) {
                    syncActiveClearColumnKeyLocked(deltaKey);
                }
            }
            if (waiting.isEmpty()) {
                deferredDeltas.remove(rk);
                regIt.remove();
            } else if (pausedForCapacity) {
                break;
            }
        }
    }

    synchronized FetchTask pollNextClearColumnOnly(int radiusChunks, long nowMs) {
        if (activeClearColumnKeys.isEmpty() || !isLive(dimEpoch)) {
            return null;
        }
        int maxDist = radiusChunks > 0 ? radiusChunks + 64 : Integer.MAX_VALUE;
        TaskKey bestKey = null;
        V22ClientSyncState.RegionKey bestRk = null;
        TargetDelta bestTarget = null;
        FetchTask bestQueuedTask = null;
        long bestDist = Long.MAX_VALUE;
        int bestAttempt = 0;
        int bestSinkWait = 0;
        long bestReadyAt = 0L;
        int bestSource = 0; // 0 = queuedTasks, 1 = waitingForEngineDeltas, 2 = overflowDeltas, 3 = deferredDeltas

        List<TaskKey> snapshot = new ArrayList<>(activeClearColumnKeys);
        for (TaskKey tk : snapshot) {
            clearOnlyScanSteps++;
            if (!activeClearColumnKeys.contains(tk)) {
                continue;
            }
            if (!hasStoredClearColumnLocked(tk)) {
                activeClearColumnKeys.remove(tk);
                continue;
            }
            TargetDelta latest = latestDeltaTargets.get(tk);
            if (latest == null || !latest.clearColumn()) {
                FetchTask sq = queuedTasks.remove(tk);
                if (sq != null) queue.remove(sq);
                removeWaitingDeltaEntryLocked(tk);
                removeOverflowDeltaEntryLocked(tk);
                pendingReplacementDeltas.remove(tk);
                removeDeferredDeltaSlotLocked(regionKeyForDeltaTaskKey(tk), CdnUrlSchema.packCoords(tk.x(), tk.z()));
                activeClearColumnKeys.remove(tk);
                continue;
            }
            V22ClientSyncState.RegionKey rk = regionKeyForDeltaTaskKey(tk);
            TargetBase lb = latestBaseTargets.get(rk);
            if ((lb != null && lb.hash64() != 0L)
                    || syncState.getBaseHash(tk.dimKey(), rk.regionX(), rk.regionZ()) != 0L
                    || !syncState.hasDirtyOrAppliedDelta(tk.dimKey(), tk.x(), tk.z())) {
                FetchTask sq = queuedTasks.remove(tk);
                if (sq != null) queue.remove(sq);
                removeWaitingDeltaEntryLocked(tk);
                removeOverflowDeltaEntryLocked(tk);
                pendingReplacementDeltas.remove(tk);
                removeDeferredDeltaSlotLocked(rk, CdnUrlSchema.packCoords(tk.x(), tk.z()));
                latestDeltaTargets.put(tk, new TargetDelta(0L, ++nextDeltaSeq));
                activeClearColumnKeys.remove(tk);
                continue;
            }
            if (hasPlayerPos && maxDist != Integer.MAX_VALUE
                    && Math.max(Math.abs(tk.x() - playerCx), Math.abs(tk.z() - playerCz)) > maxDist) {
                FetchTask sq = queuedTasks.remove(tk);
                if (sq != null) queue.remove(sq);
                removeWaitingDeltaEntryLocked(tk);
                removeOverflowDeltaEntryLocked(tk);
                removeDeferredDeltaSlotLocked(rk, CdnUrlSchema.packCoords(tk.x(), tk.z()));
                syncActiveClearColumnKeyLocked(tk);
                continue;
            }
            if (hasQueuedOrParkedBaseLocked(rk)
                    || hasUnappliedTargetBaseLocked(rk)
                    || inFlightTasks.containsKey(tk)) {
                FetchTask sq = queuedTasks.get(tk);
                if (sq != null && sq.isClearColumn() && hasQueuedOrParkedBaseLocked(rk)) {
                    queuedTasks.remove(tk, sq);
                    queue.remove(sq);
                    putDeferredDeltaLocked(
                            rk, tk, sq.targetDelta(), false, 0L, 0L, sq.attempt(), sq.sinkWaitAttempt(), sq.readyAtMs());
                }
                continue;
            }

            FetchTask qt = queuedTasks.get(tk);
            if (qt != null && qt.isClearColumn() && isCurrentDeltaTaskLocked(qt)) {
                if (qt.readyAtMs() <= nowMs) {
                    long d = chunkDistSq(tk.x(), tk.z());
                    if (d < bestDist || (d == bestDist && (bestQueuedTask == null || qt.compareTo(bestQueuedTask) < 0))) {
                        bestKey = tk;
                        bestRk = rk;
                        bestTarget = qt.targetDelta();
                        bestQueuedTask = qt;
                        bestDist = d;
                        bestAttempt = qt.attempt();
                        bestSinkWait = qt.sinkWaitAttempt();
                        bestReadyAt = qt.readyAtMs();
                        bestSource = 0;
                    }
                }
                continue;
            }
            OverflowDelta wd = waitingForEngineDeltas.get(tk);
            if (wd != null && wd.target().clearColumn() && isCurrentDeltaTargetLocked(tk, wd.target())) {
                if (lastObservedSinkReady
                        && isEngineWaitSatisfiedLocked(wd.fallbackWakeAtMs(), wd.parkedAtReadyGen(), nowMs)) {
                    long d = chunkDistSq(tk.x(), tk.z());
                    if (d < bestDist) {
                        bestKey = tk;
                        bestRk = rk;
                        bestTarget = wd.target();
                        bestQueuedTask = null;
                        bestDist = d;
                        bestAttempt = 0;
                        bestSinkWait = 0;
                        bestReadyAt = 0L;
                        bestSource = 1;
                    }
                }
                continue;
            }
            OverflowDelta od = overflowDeltas.get(tk);
            if (od != null && od.target().clearColumn() && isCurrentDeltaTargetLocked(tk, od.target())) {
                if (od.readyAtMs() <= nowMs
                        && (!od.waitingForEngine()
                            || (lastObservedSinkReady
                                && isEngineWaitSatisfiedLocked(od.fallbackWakeAtMs(), od.parkedAtReadyGen(), nowMs)))) {
                    long d = chunkDistSq(tk.x(), tk.z());
                    if (d < bestDist) {
                        bestKey = tk;
                        bestRk = rk;
                        bestTarget = od.target();
                        bestQueuedTask = null;
                        bestDist = d;
                        bestAttempt = od.attempt();
                        bestSinkWait = od.sinkWaitAttempt();
                        bestReadyAt = od.readyAtMs();
                        bestSource = 2;
                    }
                }
                continue;
            }
            Map<Long, DeferredDelta> dm = deferredDeltas.get(rk);
            DeferredDelta dd = dm == null ? null : dm.get(CdnUrlSchema.packCoords(tk.x(), tk.z()));
            if (dd != null && dd.target().clearColumn() && isCurrentDeltaTargetLocked(tk, dd.target())) {
                if (dd.readyAtMs() <= nowMs
                        && (!dd.waitingForEngine()
                            || (lastObservedSinkReady
                                && isEngineWaitSatisfiedLocked(dd.fallbackWakeAtMs(), dd.parkedAtReadyGen(), nowMs)))) {
                    long d = chunkDistSq(tk.x(), tk.z());
                    if (d < bestDist) {
                        bestKey = tk;
                        bestRk = rk;
                        bestTarget = dd.target();
                        bestQueuedTask = null;
                        bestDist = d;
                        bestAttempt = dd.attempt();
                        bestSinkWait = dd.sinkWaitAttempt();
                        bestReadyAt = dd.readyAtMs();
                        bestSource = 3;
                    }
                }
            }
        }

        if (bestKey == null) {
            return null;
        }
        FetchTask picked;
        if (bestSource == 0) {
            queuedTasks.remove(bestKey, bestQueuedTask);
            queue.remove(bestQueuedTask);
            picked = bestQueuedTask;
        } else {
            if (bestSource == 1) {
                removeWaitingDeltaEntryLocked(bestKey);
            } else if (bestSource == 2) {
                removeOverflowDeltaEntryLocked(bestKey);
            } else {
                removeDeferredDeltaSlotLocked(bestRk, CdnUrlSchema.packCoords(bestKey.x(), bestKey.z()));
            }
            picked = new FetchTask(
                    dimEpoch,
                    false,
                    bestKey.dimKey(),
                    bestKey.x(),
                    bestKey.z(),
                    bestTarget.hash64(),
                    bestDist,
                    bestAttempt,
                    bestSinkWait,
                    bestReadyAt,
                    bestTarget.seq(),
                    true);
        }
        syncActiveClearColumnKeyLocked(bestKey);
        inFlightTasks.put(bestKey, picked);
        inFlightDeltaCountByRegion.merge(bestRk, 1, Integer::sum);
        return picked;
    }

    synchronized FetchTask pollNextLive(int radiusChunks, long nowMs) {
        int maxDist = radiusChunks > 0 ? radiusChunks + 64 : Integer.MAX_VALUE;
        List<FetchTask> coolingDown = new ArrayList<>(4);
        try {
            FetchTask first = pollReadyFromQueueLocked(maxDist, nowMs, coolingDown);
            if (first != null) {
                return first;
            }
            if (lastObservedSinkReady
                    && (!waitingForEngineBases.isEmpty() || !waitingForEngineDeltas.isEmpty())
                    && queuedTasks.size() < MAX_QUEUED_TASKS) {
                wakeReadyEngineWaitersLocked(radiusChunks, nowMs);
            }
            if (queuedTasks.size() < MAX_QUEUED_TASKS
                    && (!overflowBases.isEmpty()
                        || !stagedRetryBases.isEmpty()
                        || !overflowDeltas.isEmpty()
                        || !regionsReadyToReleaseDeferred.isEmpty())) {
                refillOverflowLocked(radiusChunks, nowMs);
            }
            if (!queue.isEmpty()) {
                return pollReadyFromQueueLocked(maxDist, nowMs, coolingDown);
            }
            return null;
        } finally {
            for (FetchTask cd : coolingDown) {
                if (queuedTasks.get(cd.key()) == cd) {
                    queue.add(cd);
                }
            }
        }
    }

    private boolean outsideView(FetchTask task, int maxDistance) {
        long x = task.isBase() ? regionCenter(task.x()) : task.x();
        long z = task.isBase() ? regionCenter(task.z()) : task.z();
        int limit = task.isBase() ? maxDistance + 16 : maxDistance;
        return Math.max(Math.abs(x - playerCx), Math.abs(z - playerCz)) > limit;
    }

    private FetchTask pollReadyFromQueueLocked(int maxDist, long nowMs, List<FetchTask> coolingDown) {
        FetchTask t;
        while ((t = queue.pollFirst()) != null) {
            if (queuedTasks.get(t.key()) != t || !isLive(t.epoch())) {
                continue;
            }
            if (t.isBase() ? !isCurrentBaseTaskLocked(t) : !isCurrentDeltaTaskLocked(t)) {
                t.markCancelled();
                queuedTasks.remove(t.key(), t);
                if (t.isClearColumn()) {
                    syncActiveClearColumnKeyLocked(t.key());
                }
                continue;
            }
            if (t.readyAtMs() > nowMs) {
                coolingDown.add(t);
                continue;
            }
            queuedTasks.remove(t.key(), t);
            V22ClientSyncState.RegionKey rk = t.regionKey();
            if (hasPlayerPos && maxDist != Integer.MAX_VALUE) {
                if (outsideView(t, maxDist)) {
                    noteRadiusPrunedLocked(lastTickRadiusChunks);
                    if (t.isBase()) {
                        pendingBases.remove(rk, t.targetBase());
                        deferredBases.remove(rk, t.targetBase());
                        if (nowMs > 0L && isCurrentBaseTargetLocked(rk, t.targetBase())) {
                            quarantineBaseLocked(
                                    rk,
                                    new OverflowBase(
                                            t.targetBase(), false, 0L, 0L,
                                            t.attempt(), t.sinkWaitAttempt(), t.readyAtMs()),
                                    nowMs);
                        } else if (!hasQueuedOrParkedBaseLocked(rk)) {
                            takeDeferredRegionMapLocked(rk);
                        }
                    } else if (t.isClearColumn()) {
                        syncActiveClearColumnKeyLocked(t.key());
                    } else if (nowMs > 0L && isCurrentDeltaTaskLocked(t)) {
                        quarantineDeltaLocked(
                                t.key(),
                                new OverflowDelta(
                                        t.targetDelta(), false, 0L, 0L,
                                        t.attempt(), t.sinkWaitAttempt(), t.readyAtMs()),
                                nowMs);
                    }
                    continue;
                }
            }
            if (!t.isBase() && hasQueuedOrParkedBaseLocked(rk)) {
                putDeferredDeltaLocked(
                        rk, t.key(), t.targetDelta(), false, 0L, 0L, t.attempt(), t.sinkWaitAttempt(), t.readyAtMs());
                continue;
            }
            if (!t.isBase() && hasUnappliedTargetBaseLocked(rk)) {
                // Hard Base-before-Delta barrier: never dispatch delta onto missing/old Base!
                if (t.isClearColumn()) {
                    syncActiveClearColumnKeyLocked(t.key());
                }
                continue;
            }
            if (!t.isBase() && t.isClearColumn()) {
                TargetBase latestRegionBase = latestBaseTargets.get(rk);
                if ((latestRegionBase != null && latestRegionBase.hash64() != 0L)
                        || syncState.getBaseHash(t.dimKey(), rk.regionX(), rk.regionZ()) != 0L
                        || !syncState.hasDirtyOrAppliedDelta(t.dimKey(), t.x(), t.z())) {
                    if (isCurrentDeltaTaskLocked(t)) {
                        latestDeltaTargets.put(t.key(), new TargetDelta(0L, ++nextDeltaSeq));
                    }
                    syncActiveClearColumnKeyLocked(t.key());
                    continue;
                }
            }
            if (t.isBase() && inFlightDeltaCountByRegion.getOrDefault(rk, 0) > 0) {
                if (isCurrentBaseTaskLocked(t)) {
                    deferredBases.put(rk, t.targetBase());
                }
                continue;
            }
            if (inFlightTasks.containsKey(t.key())) {
                if (t.isBase()) {
                    if (isCurrentBaseTaskLocked(t)) {
                        deferredBases.put(rk, t.targetBase());
                    }
                } else if (isCurrentDeltaTaskLocked(t)) {
                    pendingReplacementDeltas.put(t.key(), t.targetDelta());
                    syncActiveClearColumnKeyLocked(t.key());
                }
                continue;
            }
            if (t.isClearColumn()) {
                syncActiveClearColumnKeyLocked(t.key());
            }
            inFlightTasks.put(t.key(), t);
            if (!t.isBase()) {
                inFlightDeltaCountByRegion.merge(rk, 1, Integer::sum);
            }
            return t;
        }
        return null;
    }

    boolean isStillCurrentLockFree(FetchTask task) {
        return !closed.get() && dimEpoch == task.epoch() && !task.isCancelled();
    }

    synchronized boolean isStillCurrent(FetchTask task) {
        if (task.isCancelled() && hasPlayerPos && lastTickRadiusChunks > 0
                && outsideView(task, lastTickRadiusChunks + 64)) return false;
        if (!isLive(task.epoch()) || inFlightTasks.get(task.key()) != task) {
            task.markCancelled();
            return false;
        }
        V22ClientSyncState.RegionKey rk = task.regionKey();
        boolean current;
        if (task.isBase()) {
            current = isCurrentBaseTaskLocked(task)
                    && Objects.equals(pendingBases.get(rk), task.targetBase())
                    && !deferredBases.containsKey(rk);
        } else {
            TargetDelta rep = pendingReplacementDeltas.get(task.key());
            boolean supersededByReplacement = rep != null
                    && (!task.sameDeltaPayloadAs(rep) || rep.seq() != task.announceSeq());
            current = isCurrentDeltaTaskLocked(task)
                    && !supersededByReplacement
                    && !hasUnappliedBaseLocked(rk)
                    && (!task.isClearColumn()
                        || (syncState.getBaseHash(task.dimKey(), rk.regionX(), rk.regionZ()) == 0L
                            && syncState.hasDirtyOrAppliedDelta(task.dimKey(), task.x(), task.z())));
        }
        if (!current) {
            task.markCancelled();
            invalidatedInFlightTasks.add(task);
        }
        return current;
    }

    synchronized V22ClientSyncState.RegionStateSnapshot snapshotRegionBeforeSinkHandoff(FetchTask task) {
        V22ClientSyncState.RegionKey rk = task.regionKey();
        return syncState.snapshotRegionForRollback(rk.dimKey(), rk.regionX(), rk.regionZ());
    }

    synchronized void abortUnacceptedSinkHandoff(
            FetchTask task, V22ClientSyncState.RegionStateSnapshot snapshot) {
        tasksHandedToSink.remove(task);
        if (snapshot != null) {
            syncState.restoreRegionRollback(snapshot);
        }
    }

    synchronized boolean tryMarkHandedToSink(FetchTask task) {
        if (!isStillCurrent(task)) {
            return false;
        }
        tasksHandedToSink.add(task);
        boolean newlyDirtied = task.isBase()
                ? syncState.invalidateRegionForBaseSink(task.dimKey(), task.x(), task.z(), task.hash64())
                : syncState.invalidateDelta(task.dimKey(), task.x(), task.z());
        if (newlyDirtied || task.isClearColumn()) {
            syncState.requestAsyncFlush();
        }
        return true;
    }

    synchronized boolean tryCommitBaseApplied(FetchTask task) {
        if (!isStillCurrent(task)) {
            return false;
        }
        syncState.markBaseApplied(task.dimKey(), task.x(), task.z(), task.hash64());
        pendingBaseReplayRegions.remove(task.regionKey());
        return true;
    }

    synchronized boolean tryCommitDeltaApplied(FetchTask task) {
        if (task.isClearColumn() || !isStillCurrent(task)) {
            return false;
        }
        syncState.markDeltaApplied(task.dimKey(), task.x(), task.z(), task.hash64());
        return true;
    }

    synchronized boolean tryCommitDeltaCleared(FetchTask task) {
        if (!task.isClearColumn() || !isStillCurrent(task)) {
            return false;
        }
        syncState.markDeltaCleared(task.dimKey(), task.x(), task.z());
        return true;
    }

    synchronized Map<String, List<BridgeControlWire.RegionSnap>> exportAuthoritativeRegionSnaps() {
        Map<V22ClientSyncState.RegionKey, Long> baseHashes = new LinkedHashMap<>();
        Map<V22ClientSyncState.RegionKey, java.util.TreeMap<Integer, Long>> deltasByRegion = new LinkedHashMap<>();
        for (var be : latestBaseTargets.entrySet()) {
            V22ClientSyncState.RegionKey rk = be.getKey();
            long h = be.getValue().hash64();
            if (h == 0L) {
                h = syncState.getBaseHash(rk.dimKey(), rk.regionX(), rk.regionZ());
            }
            if (h != 0L) {
                baseHashes.put(rk, h);
            }
        }
        for (var de : latestDeltaTargets.entrySet()) {
            TaskKey tk = de.getKey();
            TargetDelta td = de.getValue();
            if (tk.isBase() || td.clearColumn() || td.hash64() == 0L) {
                continue;
            }
            V22ClientSyncState.RegionKey rk = regionKeyForDeltaTaskKey(tk);
            int slot = CdnUrlSchema.localChunkIndex(tk.x(), tk.z());
            deltasByRegion.computeIfAbsent(rk, ignored -> new java.util.TreeMap<>()).put(slot, td.hash64());
        }
        Set<V22ClientSyncState.RegionKey> allRegions = new LinkedHashSet<>(baseHashes.keySet());
        allRegions.addAll(deltasByRegion.keySet());
        Map<String, List<BridgeControlWire.RegionSnap>> out = new LinkedHashMap<>();
        for (V22ClientSyncState.RegionKey rk : allRegions) {
            long bh = baseHashes.getOrDefault(rk, syncState.getBaseHash(rk.dimKey(), rk.regionX(), rk.regionZ()));
            java.util.TreeMap<Integer, Long> dMap = deltasByRegion.get(rk);
            short[] idxArr;
            long[] hashArr;
            if (dMap == null || dMap.isEmpty()) {
                idxArr = new short[0];
                hashArr = new long[0];
            } else {
                idxArr = new short[dMap.size()];
                hashArr = new long[dMap.size()];
                int i = 0;
                for (var entry : dMap.entrySet()) {
                    idxArr[i] = (short) (entry.getKey() & 0xFF);
                    hashArr[i] = entry.getValue();
                    i++;
                }
            }
            if (bh != 0L || idxArr.length > 0) {
                out.computeIfAbsent(rk.dimKey(), ignored -> new ArrayList<>())
                        .add(new BridgeControlWire.RegionSnap(rk.regionX(), rk.regionZ(), bh, idxArr, hashArr));
            }
        }
        return out;
    }

    synchronized int quarantinedBaseCount() {
        return quarantinedBases.size();
    }

    synchronized int quarantinedDeltaCount() {
        return quarantinedDeltas.size();
    }

    synchronized int queueSize() {
        return queuedTasks.size();
    }

    synchronized int pendingBaseCount() {
        return pendingBases.size();
    }

    synchronized int overflowCount() {
        return overflowBases.size() + overflowDeltas.size();
    }

    synchronized int overflowBaseCount() {
        return overflowBases.size();
    }

    synchronized int stagedRetryBaseCount() {
        return stagedRetryBases.size();
    }

    synchronized int overflowDeltaCount() {
        return overflowDeltas.size();
    }

    synchronized int deferredDeltaTotalCount() {
        return deferredDeltaCount;
    }

    synchronized int waitingForEngineCount() {
        return waitingForEngineBases.size() + waitingForEngineDeltas.size();
    }

    synchronized int waitingForEngineBaseCount() {
        return waitingForEngineBases.size();
    }

    synchronized int waitingForEngineDeltaCount() {
        return waitingForEngineDeltas.size();
    }

    synchronized int inFlightDeltaCountForRegion(String dimKey, int rx, int rz) {
        return inFlightDeltaCountByRegion.getOrDefault(new V22ClientSyncState.RegionKey(dimKey, rx, rz), 0);
    }

    synchronized Long deferredBaseHash(String dimKey, int rx, int rz) {
        TargetBase tb = deferredBases.get(new V22ClientSyncState.RegionKey(dimKey, rx, rz));
        return tb == null ? null : tb.hash64();
    }

    synchronized Long deferredDeltaHash(String dimKey, int cx, int cz) {
        V22ClientSyncState.RegionKey rk = new V22ClientSyncState.RegionKey(
                dimKey, CdnUrlSchema.chunkToBaseCoord(cx), CdnUrlSchema.chunkToBaseCoord(cz));
        Map<Long, DeferredDelta> map = deferredDeltas.get(rk);
        if (map == null) return null;
        DeferredDelta dd = map.get(CdnUrlSchema.packCoords(cx, cz));
        return dd == null ? null : dd.target().hash64();
    }

    synchronized int trackedBaseTargetCount() {
        return latestBaseTargets.size();
    }

    synchronized int pendingBaseReplayRegionCount() {
        return pendingBaseReplayRegions.size();
    }

    synchronized int basePruneScanCount() {
        return basePruneScanCount;
    }

    synchronized int trackedDeltaTargetCount() {
        return latestDeltaTargets.size();
    }

    synchronized Long trackedDeltaTargetHash(String dimKey, int cx, int cz) {
        TargetDelta td = latestDeltaTargets.get(new TaskKey(false, dimKey, cx, cz));
        return td == null ? null : td.hash64();
    }

    synchronized int activeClearColumnKeysCount() {
        return activeClearColumnKeys.size();
    }

    synchronized long clearOnlyScanSteps() {
        return clearOnlyScanSteps;
    }

    synchronized void resetDimension(int nextEpoch, String nextDimKey) {
        for (FetchTask t : this.inFlightTasks.values()) {
            t.abandonTransfer();
        }
        for (FetchTask t : this.queuedTasks.values()) {
            t.markCancelled();
        }
        for (FetchTask t : this.tasksHandedToSink) {
            t.markCancelled();
            if (t.isBase()) {
                syncState.invalidateRegionForBaseSink(t.dimKey(), t.x(), t.z(), t.hash64());
                TargetBase curBase = latestBaseTargets.get(t.regionKey());
                if (curBase != null && curBase.hash64() != 0L) {
                    markPendingBaseReplayLocked(t.regionKey());
                }
            } else {
                syncState.invalidateDelta(t.dimKey(), t.x(), t.z());
            }
        }
        for (V22ClientSyncState.RegionKey rk : new ArrayList<>(this.latestBaseTargets.keySet())) {
            if (hasUnappliedTargetBaseLocked(rk)) {
                syncState.invalidateRegion(rk.dimKey(), rk.regionX(), rk.regionZ());
                markPendingBaseReplayLocked(rk);
            }
        }
        this.dimEpoch = Math.max(nextEpoch, this.dimEpoch + 1);
        this.activeDimKey = nextDimKey;
        this.queue.clear();
        this.queuedTasks.clear();
        this.inFlightTasks.clear();
        this.tasksHandedToSink.clear();
        this.invalidatedInFlightTasks.clear();
        this.inFlightDeltaCountByRegion.clear();
        this.pendingBases.clear();
        this.deferredBases.clear();
        // NEVER clear pendingBaseReplayRegions on dimension switch (and V22ClientSyncState.needsBaseReplay persists
        // across prunes/sessions/restarts): early Delta beats before RegionSnap remain 100% blocked per region!
        this.deferredDeltas.clear();
        this.regionsReadyToReleaseDeferred.clear();
        this.deferredDeltaCount = 0;
        this.pendingReplacementDeltas.clear();
        this.overflowBases.clear();
        this.stagedRetryBases.clear();
        this.overflowDeltas.clear();
        this.overflowDeltasByRegion.clear();
        this.waitingForEngineBases.clear();
        this.waitingForEngineDeltas.clear();
        this.waitingForEngineDeltasByRegion.clear();
        this.quarantinedBases.clear();
        this.quarantinedDeltas.clear();
        this.lastDelta404RevalidatedBase.clear();
        this.lastBase404RevalidatedHash.clear();
        this.lastDelta404RevalidatedHash.clear();
        this.activeClearColumnKeys.clear();
        this.hasEngineWaiters = false;
        this.latestBaseTargets.clear();
        this.latestDeltaTargets.clear();
        this.nextDeltaPruneThreshold = MAX_TRACKED_DELTA_TARGETS;
        this.nextBasePruneThreshold = MAX_TRACKED_BASE_TARGETS;
        this.nextReplayPruneThreshold = this.pendingBaseReplayRegions.size() <= MAX_TRACKED_BASE_TARGETS
                ? MAX_TRACKED_BASE_TARGETS
                : this.pendingBaseReplayRegions.size() + BASE_PRUNE_STEP;
        this.basePruneScanCount = 0;
        this.nextBaseSeq = 0L;
        this.nextDeltaSeq = 0L;
        this.lastSentViewDim = null;
        this.lastSentViewRadius = -1;
        this.minPrunedRadiusChunks = Integer.MAX_VALUE;
        this.delta404RevalidationPending = false;
        this.hasPlayerPos = false;
        this.rankedWithPlayerPos = false;
    }

    private static long regionCenter(int region) {
        return ((long) region << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
    }

    private long rankedDistance(long x, long z) {
        if (!hasPlayerPos) return 0L;
        long dx = x - (rankedWithPlayerPos ? rankedPlayerCx : playerCx);
        long dz = z - (rankedWithPlayerPos ? rankedPlayerCz : playerCz);
        return dx * dx + dz * dz;
    }

    private long rankedRegionDistance(int rx, int rz) {
        return rankedDistance(regionCenter(rx), regionCenter(rz));
    }

    private long chunkDistSq(int cx, int cz) {
        if (!hasPlayerPos) return 0L;
        long dx = (long) cx - playerCx;
        long dz = (long) cz - playerCz;
        return dx * dx + dz * dz;
    }

    private long regionDistSq(int rx16, int rz16) {
        if (!hasPlayerPos) return 0L;
        long cx = ((long) rx16 << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
        long cz = ((long) rz16 << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
        long dx = cx - playerCx;
        long dz = cz - playerCz;
        return dx * dx + dz * dz;
    }
}
