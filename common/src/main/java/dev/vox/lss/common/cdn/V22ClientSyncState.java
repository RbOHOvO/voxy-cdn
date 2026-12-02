package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.wire.WireBytes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * <b>v22 Chain [Stage 7/7 — Client SyncState &amp; Fast-Forward]</b>: Upstream control packets ({@code RegionSnap},
 * {@code Beat15sUpdate}) &amp; {@code CdnLodFetcher} &rarr; local Voxy ingest &amp; 10s dirty-flagged {@code v22-sync.bin}.
 * <ul>
 *   <li><b>Lock-Order DAG</b>: hot-path region ops lock only leaf {@code ClientRegionEntry}; periodic
 *       {@link #flushIfDirty} strictly follows {@code synchronized (this) -> synchronized (ClientRegionEntry)}
 *       for in-memory copy, releasing {@code ClientRegionEntry} before atomic disk write under {@code synchronized (this)}.</li>
 *   <li><b>Invariants</b>: {@link #tryFastForwardBase} advances {@code baseHash64} in 0 bytes iff {@code oldBaseHash64}
 *       and every absorbed hash match, while rejecting any unabsorbed ghost {@code appliedDeltas} entry at an absorbed
 *       slot ({@code A -> B -> A} ABA safety) via {@link FastForwardResult#NEEDS_BASE_FETCH}.</li>
 * </ul>
 */
public final class V22ClientSyncState implements AutoCloseable {
    private static final int SYNC_MAGIC = 0x56323253; // "V22S"
    private static final int SYNC_VERSION_LEGACY = 22;
    private static final int SYNC_VERSION = 23;
    private static final int FLAGS_TRAILER_MAGIC = 0x52504C59; // "RPLY"
    private static final int YBOUNDS_TRAILER_MAGIC = 0x59424E44; // "YBND"
    private static final int FLAG_NEEDS_BASE_REPLAY = 1;
    private static final int FLAG_CLEAR_ALL_ABSENT_NEXT_BASE = 2;
    private static final int FLAG_HAS_PRIOR_BASE_HASH = 4;
    private static final int KNOWN_TRAILER_FLAGS_MASK =
            FLAG_NEEDS_BASE_REPLAY | FLAG_CLEAR_ALL_ABSENT_NEXT_BASE | FLAG_HAS_PRIOR_BASE_HASH;
    private static final int MIN_BYTES_PER_REGION_RECORD = 12;
    private static final int MIN_BYTES_PER_YBOUND_RECORD = 9;
    public static final int MAX_WRITTEN_SECTION_BOUNDS_DIMS = 4_096;
    public static final int MAX_TRACKED_REGIONS = 65_536;
    private static final long FLUSH_COALESCE_MS = 250L;
    private static final int REGION_PRUNE_STEP = 4_096;
    public static final String DEFAULT_FILE_NAME = "v22-sync.bin";

    private static final ExecutorService ASYNC_CLOSE_FLUSH_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "vss-mctg-v22-sync-close-io");
                t.setDaemon(true);
                return t;
            });
    private static final ConcurrentHashMap<Path, CompletableFuture<Void>> PENDING_CLOSE_FLUSHES =
            new ConcurrentHashMap<>();

    public record RegionKey(String dimKey, int regionX, int regionZ) {
        public RegionKey {
            Objects.requireNonNull(dimKey, "dimKey");
        }
    }

    public record DeltaTarget(int chunkX, int chunkZ, long colHash64) {}

    public record BaselineDiff(
            boolean needBaseFetch,
            long targetBaseHash64,
            List<DeltaTarget> missingDeltas
    ) {}

    public enum FastForwardResult {
        /** Local baseHash64 was advanced in-place with 0 bytes downloaded! */
        FAST_FORWARDED,
        /** Already at {@code newBaseHash64}. */
        ALREADY_ALIGNED,
        /** Missing oldBase or one or more absorbed deltas — caller should fetch {@code newBaseHash64.v22r}. */
        NEEDS_BASE_FETCH
    }

    public record RegionStateSnapshot(
            RegionKey key,
            boolean existed,
            long baseHash64,
            long priorBaseHash64,
            boolean needsBaseReplay,
            boolean clearAllAbsentColumnsOnNextBase,
            Map<Integer, Long> appliedDeltas,
            Set<Integer> dirtyDeltaSlots,
            boolean wasDirty
    ) {}

    private static final class ClientRegionEntry {
        long baseHash64;
        long priorBaseHash64;
        final Map<Integer, Long> appliedDeltas = new HashMap<>();
        final Set<Integer> dirtyDeltaSlots = new HashSet<>();
        boolean needsBaseReplay;
        boolean clearAllAbsentColumnsOnNextBase;
        volatile long touchSeq;
    }

    private final ConcurrentHashMap<RegionKey, ClientRegionEntry> regions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, int[]> writtenSectionBoundsByDim = new ConcurrentHashMap<>();
    private volatile int[] overflowWrittenSectionBounds;
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicBoolean asyncFlushScheduled = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong touchClock = new AtomicLong(0L);
    private final Object regionPruneLock = new Object();
    private volatile int nextRegionPruneThreshold = MAX_TRACKED_REGIONS;
    private final Path syncFile;
    private final ScheduledExecutorService flushScheduler;
    private final long expectedRegistryFingerprint;
    private final boolean forceRequireSiblingStorage;
    private volatile long clientRegistryFingerprint;
    private volatile long loadedFileRegistryFingerprint;
    private volatile boolean invalidatedByRegistryMismatch;
    private volatile boolean invalidatedByMissingStorage;

    public V22ClientSyncState() {
        this(null, 0L, 0L, false);
    }

    public V22ClientSyncState(Path syncFile, long flushIntervalMillis) {
        this(syncFile, flushIntervalMillis, 0L, false);
    }

    public V22ClientSyncState(Path syncFile, long flushIntervalMillis, long expectedRegistryFingerprint) {
        this(syncFile, flushIntervalMillis, expectedRegistryFingerprint, false);
    }

    public V22ClientSyncState(
            Path syncFile,
            long flushIntervalMillis,
            long expectedRegistryFingerprint,
            boolean forceRequireSiblingStorage) {
        this.syncFile = syncFile;
        this.expectedRegistryFingerprint = expectedRegistryFingerprint;
        this.forceRequireSiblingStorage = forceRequireSiblingStorage;
        this.clientRegistryFingerprint = expectedRegistryFingerprint;
        if (syncFile != null) {
            loadFromDisk(syncFile);
        }
        if (syncFile != null && flushIntervalMillis > 0L) {
            this.flushScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "vss-mctg-v22-sync-save");
                t.setDaemon(true);
                return t;
            });
            this.flushScheduler.scheduleWithFixedDelay(
                    () -> flushIfDirty(syncFile),
                    flushIntervalMillis,
                    flushIntervalMillis,
                    TimeUnit.MILLISECONDS);
        } else {
            this.flushScheduler = null;
        }
    }

    public long clientRegistryFingerprint() {
        return clientRegistryFingerprint;
    }

    /**
     * Binds or verifies the runtime registry fingerprint once client registries are fully ready.
     * Returns {@code false} and invalidates in-memory/on-disk sync state if a previously loaded
     * {@code v22-sync.bin} carried a different non-zero fingerprint.
     */
    public synchronized boolean bindOrVerifyRegistryFingerprint(long fingerprint) {
        if (fingerprint == 0L) {
            return true;
        }
        long prevFileFp = this.loadedFileRegistryFingerprint;
        if (prevFileFp != 0L && prevFileFp != fingerprint) {
            LSSLogger.warn("[vss-mctg] Invalidating v22-sync state after late registry bind: saved="
                    + Long.toHexString(prevFileFp) + ", current=" + Long.toHexString(fingerprint));
            this.invalidatedByRegistryMismatch = true;
            this.loadedFileRegistryFingerprint = fingerprint;
            this.clientRegistryFingerprint = fingerprint;
            if (this.syncFile != null) {
                deleteQuietly(this.syncFile);
            }
            clearMemory();
            this.dirty.set(true);
            requestAsyncFlush();
            return false;
        }
        if (this.clientRegistryFingerprint != fingerprint) {
            this.clientRegistryFingerprint = fingerprint;
            this.dirty.set(true);
            requestAsyncFlush();
        }
        return true;
    }

    public boolean wasInvalidatedByRegistryMismatch() {
        return invalidatedByRegistryMismatch;
    }

    public boolean wasInvalidatedByMissingStorage() {
        return invalidatedByMissingStorage;
    }

    public boolean isDirty() {
        return dirty.get();
    }

    public int trackedRegionCount() {
        return regions.size();
    }

    public long getBaseHash(String dimKey, int rx16, int rz16) {
        ClientRegionEntry e = regions.get(new RegionKey(CdnUrlSchema.normalizeDimSegment(dimKey), rx16, rz16));
        if (e == null) return 0L;
        synchronized (e) {
            return e.baseHash64;
        }
    }

    public long getAppliedDeltaHash(String dimKey, int chunkX, int chunkZ) {
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);
        ClientRegionEntry e = regions.get(new RegionKey(CdnUrlSchema.normalizeDimSegment(dimKey), rx, rz));
        if (e == null) return 0L;
        synchronized (e) {
            return e.appliedDeltas.getOrDefault(localIdx, 0L);
        }
    }

    /** Computes what Base and/or Deltas need to be fetched for a server {@link BridgeControlWire.RegionSnap}. */
    public BaselineDiff diffBaseline(String dimKey, BridgeControlWire.RegionSnap snap) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        int rx = snap.regionX();
        int rz = snap.regionZ();
        ClientRegionEntry e = regions.get(new RegionKey(normDim, rx, rz));

        long localBase = 0L;
        Map<Integer, Long> localDeltas = Map.of();
        if (e != null) {
            synchronized (e) {
                localBase = e.baseHash64;
                if (!e.appliedDeltas.isEmpty()) {
                    localDeltas = new HashMap<>(e.appliedDeltas);
                }
            }
        }

        boolean needBase = snap.baseHash64() != 0L && localBase != snap.baseHash64();
        short[] idxArr = snap.deltaIndices();
        long[] hashArr = snap.deltaHashes64();
        List<DeltaTarget> missing = new ArrayList<>(idxArr.length);
        for (int i = 0; i < idxArr.length; i++) {
            int localIdx = idxArr[i] & 0xFF;
            long targetHash = hashArr[i];
            if (needBase || localDeltas.getOrDefault(localIdx, 0L) != targetHash) {
                missing.add(new DeltaTarget(
                        CdnUrlSchema.chunkXFromBase(rx, localIdx),
                        CdnUrlSchema.chunkZFromBase(rz, localIdx),
                        targetHash));
            }
        }
        return new BaselineDiff(needBase, needBase ? snap.baseHash64() : 0L, missing);
    }

    /** Returns {@code true} iff {@code (chunkX, chunkZ)} does not already have {@code colHash64} applied. */
    public boolean needsDelta(String dimKey, int chunkX, int chunkZ, long colHash64) {
        if (colHash64 == 0L) return false;
        return getAppliedDeltaHash(dimKey, chunkX, chunkZ) != colHash64;
    }

    /**
     * Attempts a <b>0-byte Base fast-forward</b> when the server compacts {@code >= 64} active Deltas
     * into {@code newBaseHash64}. Succeeds iff local state has {@code oldBaseHash64} AND every
     * absorbed slot's exact {@code colHash64}.
     */
    public FastForwardResult tryFastForwardBase(String dimKey, BridgeControlWire.BaseMergeItem merge) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        RegionKey rk = new RegionKey(normDim, merge.regionX(), merge.regionZ());
        ClientRegionEntry entry = regions.computeIfAbsent(rk, ignored -> new ClientRegionEntry());
        synchronized (entry) {
            if (entry.needsBaseReplay
                    || entry.clearAllAbsentColumnsOnNextBase
                    || !entry.dirtyDeltaSlots.isEmpty()) {
                return FastForwardResult.NEEDS_BASE_FETCH;
            }
            if (entry.baseHash64 == merge.newBaseHash64()) {
                short[] absorbed = merge.absorbedIndices();
                for (short idx : absorbed) {
                    int localIdx = idx & 0xFF;
                    if (entry.appliedDeltas.containsKey(localIdx)
                            || entry.dirtyDeltaSlots.contains(localIdx)) {
                        return FastForwardResult.NEEDS_BASE_FETCH;
                    }
                }
                if (absorbed.length == 0
                        && merge.oldBaseHash64() != 0L
                        && merge.oldBaseHash64() != entry.baseHash64
                        && (!entry.appliedDeltas.isEmpty() || !entry.dirtyDeltaSlots.isEmpty())) {
                    return FastForwardResult.NEEDS_BASE_FETCH;
                }
                return FastForwardResult.ALREADY_ALIGNED;
            }
            if (entry.baseHash64 != merge.oldBaseHash64()) {
                return FastForwardResult.NEEDS_BASE_FETCH;
            }
            short[] indices = merge.absorbedIndices();
            long[] hashes = merge.absorbedHashes64();
            if (indices.length == 0) {
                // Direct cold/batch Base publication (zero absorbed Deltas in local Voxy): must fetch .v22r!
                return FastForwardResult.NEEDS_BASE_FETCH;
            }
            for (int i = 0; i < indices.length; i++) {
                int localIdx = indices[i] & 0xFF;
                if (hashes[i] == BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH
                        || entry.dirtyDeltaSlots.contains(localIdx)
                        || entry.appliedDeltas.getOrDefault(localIdx, 0L) != hashes[i]) {
                    return FastForwardResult.NEEDS_BASE_FETCH;
                }
            }
            entry.baseHash64 = merge.newBaseHash64();
            entry.priorBaseHash64 = merge.newBaseHash64();
            for (int i = 0; i < indices.length; i++) {
                int localIdx = indices[i] & 0xFF;
                entry.appliedDeltas.remove(localIdx, hashes[i]);
                entry.dirtyDeltaSlots.remove(localIdx);
            }
            dirty.set(true);
            return FastForwardResult.FAST_FORWARDED;
        }
    }

    /** Returns {@code true} iff {@code (chunkX, chunkZ)} has an applied Delta OR a dirty partial-write Delta marker. */
    public boolean hasDirtyOrAppliedDelta(String dimKey, int chunkX, int chunkZ) {
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);
        ClientRegionEntry e = regions.get(new RegionKey(CdnUrlSchema.normalizeDimSegment(dimKey), rx, rz));
        if (e == null) return false;
        synchronized (e) {
            return e.appliedDeltas.getOrDefault(localIdx, 0L) != 0L
                    || e.dirtyDeltaSlots.contains(localIdx);
        }
    }

    /** Returns {@code true} iff {@code (dimKey, rx16, rz16)} requires a Base fetch/replay before Deltas may run. */
    public boolean needsBaseReplay(String dimKey, int rx16, int rz16) {
        ClientRegionEntry e = regions.get(new RegionKey(CdnUrlSchema.normalizeDimSegment(dimKey), rx16, rz16));
        if (e == null) return false;
        synchronized (e) {
            return e.needsBaseReplay;
        }
    }

    /** Clears {@code needsBaseReplay} when an authoritative {@code RegionSnap(baseHash64 == 0L)} confirms zero Base. */
    public void confirmZeroBase(String dimKey, int rx16, int rz16) {
        confirmZeroBase(dimKey, rx16, rz16, false);
    }

    /**
     * Transitions {@code (dimKey, rx16, rz16)} to an authoritative {@code 0L} Base: if Voxy previously held any
     * non-zero Base (or partial Base write) in this region, marks all 256 slots into {@code dirtyDeltaSlots} so
     * absent columns dispatch {@code clearColumn} air wipes immediately and persist across crashes.
     */
    public void confirmZeroBase(String dimKey, int rx16, int rz16, boolean forceAllSlotsDirty) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        RegionKey rk = new RegionKey(normDim, rx16, rz16);
        ClientRegionEntry entry = forceAllSlotsDirty
                ? regions.computeIfAbsent(rk, ignored -> new ClientRegionEntry())
                : regions.get(rk);
        if (entry == null) {
            return;
        }
        boolean dirtied = false;
        synchronized (entry) {
            boolean hadBaseInVoxy = forceAllSlotsDirty
                    || entry.baseHash64 != 0L
                    || entry.priorBaseHash64 != 0L
                    || entry.clearAllAbsentColumnsOnNextBase;
            if (hadBaseInVoxy) {
                entry.baseHash64 = 0L;
                entry.priorBaseHash64 = 0L;
                entry.clearAllAbsentColumnsOnNextBase = false;
                entry.needsBaseReplay = false;
                entry.appliedDeltas.clear();
                for (int idx = 0; idx < CdnUrlSchema.COLUMNS_PER_BASE; idx++) {
                    entry.dirtyDeltaSlots.add(idx);
                }
                dirty.set(true);
                dirtied = true;
            } else if (entry.needsBaseReplay) {
                entry.needsBaseReplay = false;
                dirty.set(true);
                dirtied = true;
            }
            entry.touchSeq = touchClock.incrementAndGet();
        }
        pruneEntryIfCompletelyEmpty(rk);
        if (dirtied) {
            requestAsyncFlush();
        }
    }

    /**
     * Records that sections in {@code [minSy, maxSy]} were written for {@code dimKey}, expanding and
     * persisting historical vertical bounds so future world-height shrink still clears upper/lower sections.
     */
    public void recordWrittenSectionRange(String dimKey, int minSy, int maxSy) {
        if (dimKey == null || dimKey.isEmpty() || minSy > maxSy) {
            return;
        }
        int clampedMin = Math.max(minSy, V22Codec.VOXY_MIN_SAFE_SECTION_Y);
        int clampedMax = Math.min(maxSy, V22Codec.VOXY_MAX_SAFE_SECTION_Y);
        if (clampedMin > clampedMax) {
            return;
        }
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        AtomicBoolean expanded = new AtomicBoolean(false);
        synchronized (writtenSectionBoundsByDim) {
            if (writtenSectionBoundsByDim.containsKey(normDim)
                    || writtenSectionBoundsByDim.size() < MAX_WRITTEN_SECTION_BOUNDS_DIMS) {
                int[] ov = this.overflowWrittenSectionBounds;
                writtenSectionBoundsByDim.compute(normDim, (k, prev) -> {
                    if (prev == null) {
                        expanded.set(true);
                        if (ov != null) {
                            return new int[]{Math.min(clampedMin, ov[0]), Math.max(clampedMax, ov[1])};
                        }
                        return new int[]{clampedMin, clampedMax};
                    }
                    if (clampedMin >= prev[0] && clampedMax <= prev[1]) {
                        return prev;
                    }
                    expanded.set(true);
                    return new int[]{Math.min(prev[0], clampedMin), Math.max(prev[1], clampedMax)};
                });
            } else {
                int[] prevOv = this.overflowWrittenSectionBounds;
                if (prevOv == null) {
                    this.overflowWrittenSectionBounds = new int[]{clampedMin, clampedMax};
                    expanded.set(true);
                } else if (clampedMin < prevOv[0] || clampedMax > prevOv[1]) {
                    this.overflowWrittenSectionBounds = new int[]{
                            Math.min(prevOv[0], clampedMin), Math.max(prevOv[1], clampedMax)};
                    expanded.set(true);
                }
            }
        }
        if (expanded.get()) {
            dirty.set(true);
            requestAsyncFlush();
        }
    }

    /** Returns a copy of persisted historical {@code [minSectionY, maxSectionY]} written for {@code dimKey}, or {@code null}. */
    public int[] getWrittenSectionRange(String dimKey) {
        if (dimKey == null || dimKey.isEmpty()) {
            return null;
        }
        int[] bounds = writtenSectionBoundsByDim.get(CdnUrlSchema.normalizeDimSegment(dimKey));
        if (bounds != null) {
            return new int[]{bounds[0], bounds[1]};
        }
        int[] ov = this.overflowWrittenSectionBounds;
        return ov == null ? null : new int[]{ov[0], ov[1]};
    }

    public Path syncFile() {
        return syncFile;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Returns a fresh 256-bit ({@code long[4]}) slot mask of all columns in {@code (dimKey, rx16, rz16)} that
     * currently have an applied Delta or a dirty Delta marker in local Voxy storage, or {@code null} (zero
     * allocation) if neither set has any entries.
     */
    public long[] copyDirtyOrAppliedSlotMask(String dimKey, int rx16, int rz16) {
        return copyDirtyOrAppliedSlotMask(dimKey, rx16, rz16, 0L);
    }

    /**
     * Returns the 256-bit ({@code long[4]}) absent-column clear mask when ingesting {@code incomingBaseHash}:
     * <ul>
     *   <li>{@code null} on cold first-time Base fetches (zero allocation, skipping empty columns);</li>
     *   <li>Full {@code {-1L, -1L, -1L, -1L}} mask when transitioning from a different prior Base
     *       ({@code effectiveBase != incomingBaseHash}) or after an aborted partial Base write
     *       ({@code clearAllAbsentColumnsOnNextBase}), ensuring columns unique to old Base {@code B} are cleared;</li>
     *   <li>Exact {@code appliedDeltas union dirtyDeltaSlots} mask on same-hash Base replay or {@code 0L -> Base}
     *       initial compaction.</li>
     * </ul>
     */
    public long[] copyDirtyOrAppliedSlotMask(String dimKey, int rx16, int rz16, long incomingBaseHash) {
        ClientRegionEntry e = regions.get(new RegionKey(CdnUrlSchema.normalizeDimSegment(dimKey), rx16, rz16));
        if (e == null) {
            return null;
        }
        synchronized (e) {
            long effectiveBase = e.baseHash64 != 0L ? e.baseHash64 : e.priorBaseHash64;
            if (e.clearAllAbsentColumnsOnNextBase
                    || (effectiveBase != 0L && incomingBaseHash != 0L && effectiveBase != incomingBaseHash)) {
                return new long[]{-1L, -1L, -1L, -1L};
            }
            if (e.appliedDeltas.isEmpty() && e.dirtyDeltaSlots.isEmpty()) {
                return null;
            }
            long[] mask = new long[V22Codec.PRESENCE_BITMAP_LONGS];
            for (Integer idx : e.appliedDeltas.keySet()) {
                int slot = idx & 0xFF;
                mask[slot >>> 6] |= 1L << (slot & 63);
            }
            for (Integer idx : e.dirtyDeltaSlots) {
                int slot = idx & 0xFF;
                mask[slot >>> 6] |= 1L << (slot & 63);
            }
            return mask;
        }
    }

    /** Records that {@code baseHash64} (`.v22r`) has been fully ingested into local Voxy storage. */
    public void markBaseApplied(String dimKey, int rx16, int rz16, long baseHash64) {
        if (baseHash64 == 0L) return;
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        RegionKey rk = new RegionKey(normDim, rx16, rz16);
        ClientRegionEntry entry = regions.computeIfAbsent(rk, ignored -> new ClientRegionEntry());
        synchronized (entry) {
            entry.baseHash64 = baseHash64;
            entry.priorBaseHash64 = baseHash64;
            entry.needsBaseReplay = false;
            entry.clearAllAbsentColumnsOnNextBase = false;
            entry.appliedDeltas.clear();
            entry.dirtyDeltaSlots.clear();
            entry.touchSeq = touchClock.incrementAndGet();
            dirty.set(true);
        }
        pruneRegionsIfOversized(rk);
    }

    /** Records that {@code colHash64} (`.v22c`) has been ingested into local Voxy storage. */
    public void markDeltaApplied(String dimKey, int chunkX, int chunkZ, long colHash64) {
        if (colHash64 == 0L) return;
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);
        RegionKey rk = new RegionKey(normDim, rx, rz);
        ClientRegionEntry entry = regions.computeIfAbsent(rk, ignored -> new ClientRegionEntry());
        synchronized (entry) {
            Long prev = entry.appliedDeltas.put(localIdx, colHash64);
            boolean clearedDirty = entry.dirtyDeltaSlots.remove(localIdx);
            entry.touchSeq = touchClock.incrementAndGet();
            if (prev == null || prev != colHash64 || clearedDirty) {
                dirty.set(true);
            }
        }
        pruneRegionsIfOversized(rk);
    }

    /** Records that a revoked pure-Delta column {@code (chunkX, chunkZ)} has been cleared to air in Voxy. */
    public void markDeltaCleared(String dimKey, int chunkX, int chunkZ) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);
        RegionKey rk = new RegionKey(normDim, rx, rz);
        ClientRegionEntry entry = regions.get(rk);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            boolean changed = entry.appliedDeltas.remove(localIdx) != null;
            if (entry.dirtyDeltaSlots.remove(localIdx)) {
                changed = true;
            }
            entry.touchSeq = touchClock.incrementAndGet();
            if (changed) {
                dirty.set(true);
            }
        }
        pruneEntryIfCompletelyEmpty(rk);
    }

    /** Captures a rollback snapshot of {@code (dimKey, rx16, rz16)} before attempting local sink submission. */
    public RegionStateSnapshot snapshotRegionForRollback(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        RegionKey rk = new RegionKey(normDim, rx16, rz16);
        boolean wasDirty = dirty.get();
        ClientRegionEntry e = regions.get(rk);
        if (e == null) {
            return new RegionStateSnapshot(rk, false, 0L, 0L, false, false, Map.of(), Set.of(), wasDirty);
        }
        synchronized (e) {
            return new RegionStateSnapshot(
                    rk,
                    true,
                    e.baseHash64,
                    e.priorBaseHash64,
                    e.needsBaseReplay,
                    e.clearAllAbsentColumnsOnNextBase,
                    e.appliedDeltas.isEmpty() ? Map.of() : new HashMap<>(e.appliedDeltas),
                    e.dirtyDeltaSlots.isEmpty() ? Set.of() : new HashSet<>(e.dirtyDeltaSlots),
                    wasDirty);
        }
    }

    /** Restores a pre-submission snapshot when local decode backpressure rejected handoff before touching Voxy. */
    public void restoreRegionRollback(RegionStateSnapshot snap) {
        if (snap == null) return;
        if (!snap.existed()) {
            regions.computeIfPresent(snap.key(), (k, ce) -> {
                synchronized (ce) {
                    if (ce.baseHash64 == 0L && ce.appliedDeltas.isEmpty()) {
                        return null;
                    }
                    return ce;
                }
            });
        } else {
            ClientRegionEntry ce = regions.computeIfAbsent(snap.key(), ignored -> new ClientRegionEntry());
            synchronized (ce) {
                ce.baseHash64 = snap.baseHash64();
                ce.priorBaseHash64 = snap.priorBaseHash64();
                ce.needsBaseReplay = snap.needsBaseReplay();
                ce.clearAllAbsentColumnsOnNextBase = snap.clearAllAbsentColumnsOnNextBase();
                ce.appliedDeltas.clear();
                ce.appliedDeltas.putAll(snap.appliedDeltas());
                ce.dirtyDeltaSlots.clear();
                ce.dirtyDeltaSlots.addAll(snap.dirtyDeltaSlots());
            }
        }
        if (!snap.wasDirty()) {
            dirty.set(false);
        }
    }

    /** Removes a region entry iff it holds neither synced hashes nor any Voxy-dirty/prior-Base state. */
    public boolean pruneCleanInvalidatedRegion(String dimKey, int rx16, int rz16) {
        RegionKey rk = new RegionKey(CdnUrlSchema.normalizeDimSegment(dimKey), rx16, rz16);
        AtomicBoolean removed = new AtomicBoolean(false);
        regions.computeIfPresent(rk, (k, ce) -> {
            synchronized (ce) {
                if (isCleanInvalidatedOrEmptyLocked(ce)) {
                    removed.set(true);
                    return null;
                }
                return ce;
            }
        });
        return removed.get();
    }

    private static boolean isCompletelyEmptyLocked(ClientRegionEntry ce) {
        return ce.baseHash64 == 0L
                && ce.priorBaseHash64 == 0L
                && !ce.needsBaseReplay
                && !ce.clearAllAbsentColumnsOnNextBase
                && ce.appliedDeltas.isEmpty()
                && ce.dirtyDeltaSlots.isEmpty();
    }

    private static boolean isCleanInvalidatedOrEmptyLocked(ClientRegionEntry ce) {
        return ce.baseHash64 == 0L
                && ce.priorBaseHash64 == 0L
                && !ce.clearAllAbsentColumnsOnNextBase
                && ce.appliedDeltas.isEmpty()
                && ce.dirtyDeltaSlots.isEmpty();
    }

    private void pruneEntryIfCompletelyEmpty(RegionKey rk) {
        regions.computeIfPresent(rk, (k, ce) -> {
            synchronized (ce) {
                return isCompletelyEmptyLocked(ce) ? null : ce;
            }
        });
    }

    private void pruneRegionsIfOversized(RegionKey protectedKey) {
        if (regions.size() <= nextRegionPruneThreshold) {
            return;
        }
        synchronized (regionPruneLock) {
            int size = regions.size();
            if (size <= nextRegionPruneThreshold) {
                return;
            }
            int targetCap = MAX_TRACKED_REGIONS - REGION_PRUNE_STEP;
            boolean modified = false;

            // Pass 1: prune completely empty or clean-invalidated-only entries (never touched Voxy)
            for (RegionKey rk : regions.keySet()) {
                if (rk.equals(protectedKey)) continue;
                AtomicBoolean dropped = new AtomicBoolean(false);
                regions.computeIfPresent(rk, (k, ce) -> {
                    synchronized (ce) {
                        if (isCleanInvalidatedOrEmptyLocked(ce)) {
                            dropped.set(true);
                            return null;
                        }
                        return ce;
                    }
                });
                if (dropped.get()) {
                    modified = true;
                }
            }

            // Pass 2: if still above MAX_TRACKED_REGIONS, evict oldest clean-synced entries first, then oldest overall
            if (regions.size() > MAX_TRACKED_REGIONS) {
                record EvictCandidate(RegionKey rk, boolean hasDirtyBarrier, long seq) {}
                List<EvictCandidate> cands = new ArrayList<>(regions.size());
                for (var e : regions.entrySet()) {
                    if (e.getKey().equals(protectedKey)) continue;
                    ClientRegionEntry ce = e.getValue();
                    boolean barrier;
                    long seq;
                    synchronized (ce) {
                        barrier = ce.needsBaseReplay
                                || ce.clearAllAbsentColumnsOnNextBase
                                || !ce.dirtyDeltaSlots.isEmpty();
                        seq = ce.touchSeq;
                    }
                    cands.add(new EvictCandidate(e.getKey(), barrier, seq));
                }
                cands.sort(Comparator.comparing(EvictCandidate::hasDirtyBarrier)
                        .thenComparingLong(EvictCandidate::seq));
                int need = regions.size() - targetCap;
                for (int i = 0; i < cands.size() && need > 0; i++) {
                    if (regions.remove(cands.get(i).rk()) != null) {
                        need--;
                        modified = true;
                    }
                }
            }

            if (modified) {
                dirty.set(true);
            }
            int after = regions.size();
            nextRegionPruneThreshold = after <= MAX_TRACKED_REGIONS
                    ? MAX_TRACKED_REGIONS
                    : after + REGION_PRUNE_STEP;
        }
    }

    /**
     * Invalidates {@code (dimKey, rx16, rz16)} by clearing {@code baseHash64}, setting {@code needsBaseReplay = true},
     * preserving {@code priorBaseHash64}, and moving any {@code appliedDeltas} keys into {@code dirtyDeltaSlots}.
     */
    public void invalidateRegion(String dimKey, int rx16, int rz16) {
        invalidateRegionInternal(dimKey, rx16, rz16, false, 0L);
    }

    /**
     * Invalidates {@code (dimKey, rx16, rz16)} right as a {@code .v22r} Base task enters Voxy sink: if {@code taskHash}
     * differs from {@code priorBaseHash64}, marks {@code clearAllAbsentColumnsOnNextBase = true} so aborting mid-write
     * forces full absent-column clearing on any subsequent sparse Base.
     */
    public boolean invalidateRegionForBaseSink(String dimKey, int rx16, int rz16, long taskHash) {
        return invalidateRegionInternal(dimKey, rx16, rz16, true, taskHash);
    }

    private boolean invalidateRegionInternal(
            String dimKey, int rx16, int rz16, boolean enteringBaseSink, long sinkTaskHash) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        RegionKey rk = new RegionKey(normDim, rx16, rz16);
        ClientRegionEntry entry = regions.computeIfAbsent(rk, ignored -> new ClientRegionEntry());
        boolean changed = false;
        synchronized (entry) {
            long prevEffective = entry.baseHash64 != 0L ? entry.baseHash64 : entry.priorBaseHash64;
            if (entry.baseHash64 != 0L) {
                entry.priorBaseHash64 = entry.baseHash64;
                entry.baseHash64 = 0L;
                changed = true;
            }
            if (!entry.needsBaseReplay) {
                entry.needsBaseReplay = true;
                changed = true;
            }
            if (enteringBaseSink && sinkTaskHash != 0L) {
                if (prevEffective == 0L) {
                    entry.priorBaseHash64 = sinkTaskHash;
                    changed = true;
                } else if (prevEffective != sinkTaskHash && !entry.clearAllAbsentColumnsOnNextBase) {
                    entry.clearAllAbsentColumnsOnNextBase = true;
                    changed = true;
                }
            }
            if (!entry.appliedDeltas.isEmpty()) {
                entry.dirtyDeltaSlots.addAll(entry.appliedDeltas.keySet());
                entry.appliedDeltas.clear();
                changed = true;
            }
            entry.touchSeq = touchClock.incrementAndGet();
            if (changed) {
                dirty.set(true);
            }
        }
        pruneRegionsIfOversized(rk);
        if (changed) {
            requestAsyncFlush();
        }
        return changed;
    }

    /**
     * Invalidates {@code appliedDeltas} at {@code (dimKey, chunkX, chunkZ)} and records a dirty slot marker
     * so reverting to an earlier Delta re-fetches cleanly AND revoking the slot forces a Base replay.
     */
    public boolean invalidateDelta(String dimKey, int chunkX, int chunkZ) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);
        RegionKey rk = new RegionKey(normDim, rx, rz);
        ClientRegionEntry entry = regions.computeIfAbsent(rk, ignored -> new ClientRegionEntry());
        boolean changed;
        synchronized (entry) {
            changed = entry.appliedDeltas.remove(localIdx) != null;
            if (entry.dirtyDeltaSlots.add(localIdx)) {
                changed = true;
            }
            entry.touchSeq = touchClock.incrementAndGet();
            if (changed) {
                dirty.set(true);
            }
        }
        pruneRegionsIfOversized(rk);
        if (changed) {
            requestAsyncFlush();
        }
        return changed;
    }

    private enum FlushResult {
        FLUSHED,
        CLEAN_NOOP,
        IO_FAILED
    }

    /**
     * Requests a non-blocking, coalesced background flush of {@code v22-sync.bin} on {@code flushScheduler}
     * so newly dirtied regions/columns persist within milliseconds rather than waiting up to 10s.
     */
    public void requestAsyncFlush() {
        if (closed.get() || flushScheduler == null || syncFile == null || !dirty.get()) {
            return;
        }
        scheduleCoalescedFlushIfIdle();
    }

    private void scheduleCoalescedFlushIfIdle() {
        if (!asyncFlushScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            flushScheduler.schedule(() -> {
                FlushResult res = FlushResult.CLEAN_NOOP;
                try {
                    if (!closed.get()) {
                        res = flushIfDirtyResult(syncFile);
                    }
                } finally {
                    asyncFlushScheduled.set(false);
                    if (res != FlushResult.IO_FAILED && !closed.get() && dirty.get()) {
                        scheduleCoalescedFlushIfIdle();
                    }
                }
            }, FLUSH_COALESCE_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            asyncFlushScheduled.set(false);
        }
    }

    public void clearMemory() {
        regions.clear();
        writtenSectionBoundsByDim.clear();
        overflowWrittenSectionBounds = null;
        dirty.set(false);
    }

    /** Atomically writes {@code v22-sync.bin} if modified since the last flush. */
    public synchronized boolean flushIfDirty(Path targetFile) {
        return flushIfDirtyResult(targetFile) == FlushResult.FLUSHED;
    }

    private synchronized FlushResult flushIfDirtyResult(Path targetFile) {
        if (targetFile == null || !dirty.compareAndSet(true, false)) {
            return FlushResult.CLEAN_NOOP;
        }
        try {
            saveToDiskAtomically(targetFile);
            return FlushResult.FLUSHED;
        } catch (IOException e) {
            dirty.set(true);
            LSSLogger.warn("[vss-mctg] Failed writing " + targetFile.getFileName() + ": " + e.getMessage());
            return FlushResult.IO_FAILED;
        }
    }

    public void saveToDiskAtomically(Path targetFile) throws IOException {
        WireBytes.Writer w = new WireBytes.Writer(Math.max(128, regions.size() * 48));
        w.writeInt(SYNC_MAGIC);
        w.writeByte(SYNC_VERSION);
        w.writeLong(this.clientRegistryFingerprint);

        record FlaggedTrailerItem(int regionIndex, int flags, long priorBaseHash64) {}
        List<FlaggedTrailerItem> trailerItems = new ArrayList<>();
        List<Map.Entry<RegionKey, ClientRegionEntry>> entries = new ArrayList<>(regions.entrySet());
        w.writeVarInt(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            var e = entries.get(i);
            RegionKey rk = e.getKey();
            ClientRegionEntry ce = e.getValue();
            long baseHash;
            long priorBaseHash;
            int flags = 0;
            TreeMap<Integer, Long> deltas;
            synchronized (ce) {
                baseHash = ce.baseHash64;
                priorBaseHash = ce.priorBaseHash64;
                if (ce.needsBaseReplay) {
                    flags |= FLAG_NEEDS_BASE_REPLAY;
                }
                if (ce.clearAllAbsentColumnsOnNextBase) {
                    flags |= FLAG_CLEAR_ALL_ABSENT_NEXT_BASE;
                }
                if (baseHash == 0L && priorBaseHash != 0L) {
                    flags |= FLAG_HAS_PRIOR_BASE_HASH;
                }
                deltas = new TreeMap<>(ce.appliedDeltas);
                for (Integer dirtySlot : ce.dirtyDeltaSlots) {
                    deltas.putIfAbsent(dirtySlot, 0L);
                }
            }
            if (flags != 0) {
                trailerItems.add(new FlaggedTrailerItem(i, flags, priorBaseHash));
            }
            w.writeUtf(rk.dimKey(), 256);
            V22Codec.writeZigZag(w, rk.regionX());
            V22Codec.writeZigZag(w, rk.regionZ());
            w.writeLong(baseHash);
            w.writeVarInt(deltas.size());
            for (var de : deltas.entrySet()) {
                w.writeByte(de.getKey() & 0xFF);
                w.writeLong(de.getValue());
            }
        }
        if (!trailerItems.isEmpty()) {
            w.writeInt(FLAGS_TRAILER_MAGIC);
            w.writeVarInt(trailerItems.size());
            for (FlaggedTrailerItem ti : trailerItems) {
                w.writeVarInt(ti.regionIndex());
                w.writeByte(ti.flags());
                if ((ti.flags() & FLAG_HAS_PRIOR_BASE_HASH) != 0) {
                    w.writeLong(ti.priorBaseHash64());
                }
            }
        }
        TreeMap<String, int[]> yBoundsSnapshot = new TreeMap<>();
        for (var ybe : writtenSectionBoundsByDim.entrySet()) {
            String key = ybe.getKey();
            int[] v = ybe.getValue();
            if (key != null && !key.isEmpty() && v != null && v.length >= 2 && v[0] <= v[1]) {
                yBoundsSnapshot.put(key, new int[]{v[0], v[1]});
            }
        }
        while (yBoundsSnapshot.size() > MAX_WRITTEN_SECTION_BOUNDS_DIMS) {
            yBoundsSnapshot.pollLastEntry();
        }
        int[] ovBounds = this.overflowWrittenSectionBounds;
        if (ovBounds != null && ovBounds.length >= 2 && ovBounds[0] <= ovBounds[1]) {
            yBoundsSnapshot.put("", new int[]{ovBounds[0], ovBounds[1]});
        }
        if (!yBoundsSnapshot.isEmpty()) {
            w.writeInt(YBOUNDS_TRAILER_MAGIC);
            w.writeVarInt(yBoundsSnapshot.size());
            for (var ybe : yBoundsSnapshot.entrySet()) {
                w.writeUtf(ybe.getKey(), 256);
                w.writeInt(ybe.getValue()[0]);
                w.writeInt(ybe.getValue()[1]);
            }
        }
        byte[] body = w.toByteArray();
        long checksum = Xxh3Hash64.rawHash(body);
        byte[] full = new byte[body.length + 8];
        System.arraycopy(body, 0, full, 0, body.length);
        ByteBuffer.wrap(full, body.length, 8).order(ByteOrder.BIG_ENDIAN).putLong(checksum);

        if (targetFile.getParent() != null) {
            Files.createDirectories(targetFile.getParent());
        }
        Path tmp = targetFile.resolveSibling(targetFile.getFileName().toString() + ".tmp");
        Files.write(tmp, full);
        try {
            Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public final boolean loadFromDisk(Path sourceFile) {
        if (sourceFile == null) {
            return false;
        }
        Path normSource = sourceFile.toAbsolutePath().normalize();
        awaitPendingCloseFlush(sourceFile, 2_000L);
        if (!Files.isRegularFile(sourceFile)) {
            return false;
        }
        try {
            byte[] full = Files.readAllBytes(sourceFile);
            if (full.length < 14) {
                return false;
            }
            int bodyLen = full.length - 8;
            long expectedChecksum = ByteBuffer.wrap(full, bodyLen, 8).order(ByteOrder.BIG_ENDIAN).getLong();
            if (Xxh3Hash64.rawHash(full, 0, bodyLen) != expectedChecksum) {
                LSSLogger.warn("[vss-mctg] Ignoring corrupt " + sourceFile.getFileName() + " (checksum mismatch)");
                return false;
            }
            WireBytes.Reader r = new WireBytes.Reader(full, 0, bodyLen);
            if (r.readInt() != SYNC_MAGIC) {
                return false;
            }
            int ver = r.readUnsignedByte();
            long fileFingerprint = 0L;
            if (ver == SYNC_VERSION_LEGACY) {
                fileFingerprint = 0L;
            } else if (ver == SYNC_VERSION) {
                if (r.remaining() < 8) {
                    return false;
                }
                fileFingerprint = r.readLong();
            } else {
                return false;
            }
            int count = r.readVarIntCount("regionCount");
            if (count < 0 || count > r.remaining() / MIN_BYTES_PER_REGION_RECORD) {
                return false;
            }
            int initCap = Math.min(count, 1024);
            List<RegionKey> loadedKeys = new ArrayList<>(initCap);
            List<ClientRegionEntry> loadedEntries = new ArrayList<>(initCap);
            Set<RegionKey> seenRegionKeys = new HashSet<>(initCap);
            for (int i = 0; i < count; i++) {
                String dim = CdnUrlSchema.normalizeDimSegment(r.readUtf(256));
                int rx = V22Codec.readZigZag(r);
                int rz = V22Codec.readZigZag(r);
                RegionKey rk = new RegionKey(dim, rx, rz);
                if (!seenRegionKeys.add(rk)) {
                    return false;
                }
                long baseHash = r.readLong();
                int dCount = r.readVarIntCount("deltaCount");
                if (dCount > CdnUrlSchema.COLUMNS_PER_BASE || dCount > r.remaining() / 9) {
                    return false;
                }
                ClientRegionEntry ce = new ClientRegionEntry();
                ce.baseHash64 = baseHash;
                ce.priorBaseHash64 = baseHash;
                BitSet seenSlots = dCount > 0 ? new BitSet(CdnUrlSchema.COLUMNS_PER_BASE) : null;
                for (int d = 0; d < dCount; d++) {
                    int idx = r.readUnsignedByte();
                    if (seenSlots.get(idx)) {
                        return false;
                    }
                    seenSlots.set(idx);
                    long dh = r.readLong();
                    if (dh != 0L) {
                        ce.appliedDeltas.put(idx, dh);
                    } else {
                        ce.dirtyDeltaSlots.add(idx);
                    }
                }
                loadedKeys.add(rk);
                loadedEntries.add(ce);
            }
            Map<String, int[]> parsedYBounds = new HashMap<>();
            int[] parsedOverflowYBounds = null;
            boolean seenOverflowYBounds = false;
            if (r.remaining() > 0) {
                if (r.remaining() < 4) {
                    return false;
                }
                int trailerMagic = r.readInt();
                if (trailerMagic == FLAGS_TRAILER_MAGIC) {
                    int flaggedCount = r.readVarIntCount("flaggedCount");
                    if (flaggedCount < 0 || flaggedCount > count || flaggedCount > r.remaining() / 2) {
                        return false;
                    }
                    BitSet seenTrailerIndices = new BitSet(count);
                    for (int f = 0; f < flaggedCount; f++) {
                        int regIdx = r.readVarIntCount("regionIndex");
                        if (regIdx < 0 || regIdx >= count || seenTrailerIndices.get(regIdx)) {
                            return false;
                        }
                        seenTrailerIndices.set(regIdx);
                        int flags = r.readUnsignedByte();
                        if ((flags & ~KNOWN_TRAILER_FLAGS_MASK) != 0) {
                            return false;
                        }
                        ClientRegionEntry ce = loadedEntries.get(regIdx);
                        ce.needsBaseReplay = (flags & FLAG_NEEDS_BASE_REPLAY) != 0;
                        ce.clearAllAbsentColumnsOnNextBase = (flags & FLAG_CLEAR_ALL_ABSENT_NEXT_BASE) != 0;
                        if ((flags & FLAG_HAS_PRIOR_BASE_HASH) != 0) {
                            ce.priorBaseHash64 = r.readLong();
                        }
                    }
                    if (r.remaining() > 0) {
                        if (r.remaining() < 4) {
                            return false;
                        }
                        trailerMagic = r.readInt();
                        if (trailerMagic != YBOUNDS_TRAILER_MAGIC) {
                            return false;
                        }
                    } else {
                        trailerMagic = 0;
                    }
                } else if (trailerMagic != YBOUNDS_TRAILER_MAGIC) {
                    return false;
                }
                if (trailerMagic == YBOUNDS_TRAILER_MAGIC) {
                    int dimCount = r.readVarIntCount("yBoundsDimCount");
                    if (dimCount <= 0
                            || dimCount > MAX_WRITTEN_SECTION_BOUNDS_DIMS + 1
                            || dimCount > r.remaining() / MIN_BYTES_PER_YBOUND_RECORD) {
                        return false;
                    }
                    for (int d = 0; d < dimCount; d++) {
                        String rawDim = r.readUtf(256);
                        int minSy = r.readInt();
                        int maxSy = r.readInt();
                        if (minSy > maxSy
                                || minSy < V22Codec.VOXY_MIN_SAFE_SECTION_Y
                                || maxSy > V22Codec.VOXY_MAX_SAFE_SECTION_Y) {
                            return false;
                        }
                        if (rawDim.isEmpty()) {
                            if (seenOverflowYBounds) {
                                return false;
                            }
                            seenOverflowYBounds = true;
                            parsedOverflowYBounds = new int[]{minSy, maxSy};
                        } else {
                            if (parsedYBounds.size() >= MAX_WRITTEN_SECTION_BOUNDS_DIMS) {
                                return false;
                            }
                            String normDim = CdnUrlSchema.normalizeDimSegment(rawDim);
                            if (parsedYBounds.put(normDim, new int[]{minSy, maxSy}) != null) {
                                return false;
                            }
                        }
                    }
                }
            }
            if (r.remaining() != 0) {
                return false;
            }
            Map<RegionKey, ClientRegionEntry> committed = new HashMap<>(initCap);
            for (int i = 0; i < count; i++) {
                ClientRegionEntry ce = loadedEntries.get(i);
                if (ce.baseHash64 != 0L
                        || ce.priorBaseHash64 != 0L
                        || ce.needsBaseReplay
                        || ce.clearAllAbsentColumnsOnNextBase
                        || !ce.appliedDeltas.isEmpty()
                        || !ce.dirtyDeltaSlots.isEmpty()) {
                    ce.touchSeq = touchClock.incrementAndGet();
                    committed.put(loadedKeys.get(i), ce);
                }
            }

            if (this.expectedRegistryFingerprint != 0L
                    && fileFingerprint != 0L
                    && fileFingerprint != this.expectedRegistryFingerprint) {
                LSSLogger.warn("[vss-mctg] Invalidating " + sourceFile.getFileName()
                        + ": client registry fingerprint mismatch (saved="
                        + Long.toHexString(fileFingerprint)
                        + ", current=" + Long.toHexString(this.expectedRegistryFingerprint) + ")");
                this.invalidatedByRegistryMismatch = true;
                this.loadedFileRegistryFingerprint = this.expectedRegistryFingerprint;
                this.clientRegistryFingerprint = this.expectedRegistryFingerprint;
                deleteQuietly(sourceFile);
                clearMemory();
                this.dirty.set(true);
                return false;
            }

            boolean hasPersistedWorldState = !committed.isEmpty()
                    || !parsedYBounds.isEmpty()
                    || parsedOverflowYBounds != null;
            if (hasPersistedWorldState && shouldValidateSiblingVoxyStorage(normSource)) {
                Path parentDir = normSource.getParent();
                if (!hasNonEmptyVoxyStorage(parentDir)) {
                    LSSLogger.warn("[vss-mctg] Invalidating " + sourceFile.getFileName()
                            + ": sibling Voxy storage/ is missing or empty under " + parentDir);
                    this.invalidatedByMissingStorage = true;
                    deleteQuietly(sourceFile);
                    clearMemory();
                    return false;
                }
            }

            this.loadedFileRegistryFingerprint = fileFingerprint;
            if (this.expectedRegistryFingerprint != 0L) {
                this.clientRegistryFingerprint = this.expectedRegistryFingerprint;
            } else if (fileFingerprint != 0L) {
                this.clientRegistryFingerprint = fileFingerprint;
            }
            regions.clear();
            regions.putAll(committed);
            writtenSectionBoundsByDim.clear();
            writtenSectionBoundsByDim.putAll(parsedYBounds);
            overflowWrittenSectionBounds = parsedOverflowYBounds;
            boolean needsUpgradeSave =
                    (ver == SYNC_VERSION_LEGACY)
                            || (this.expectedRegistryFingerprint != 0L && fileFingerprint == 0L);
            dirty.set(needsUpgradeSave);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean shouldValidateSiblingVoxyStorage(Path normSourceFile) {
        if (this.forceRequireSiblingStorage) {
            return true;
        }
        Path parent = normSourceFile.getParent();
        if (parent == null) {
            return false;
        }
        if (Files.exists(parent.resolve("storage"))) {
            return true;
        }
        Path parentName = parent.getFileName();
        if (parentName != null && parentName.toString().startsWith("mctg_")) {
            return true;
        }
        for (Path cur = parent; cur != null; cur = cur.getParent()) {
            Path fn = cur.getFileName();
            if (fn != null && ".voxy".equals(fn.toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} iff {@code voxyBaseDir/storage} exists as a directory and contains at least one
     * non-empty Voxy / RocksDB / LMDB / SQLite data file (ignoring empty RocksDB bootstrap metadata files).
     */
    public static boolean hasNonEmptyVoxyStorage(Path voxyBaseDir) {
        if (voxyBaseDir == null) {
            return false;
        }
        Path storageDir = voxyBaseDir.resolve("storage");
        if (!Files.isDirectory(storageDir)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(storageDir, 5)) {
            return walk.anyMatch(V22ClientSyncState::isNonEmptyVoxyDataFile);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean isNonEmptyVoxyDataFile(Path p) {
        if (!Files.isRegularFile(p)) {
            return false;
        }
        Path fnPath = p.getFileName();
        if (fnPath == null) {
            return false;
        }
        String name = fnPath.toString();
        if ("LOCK".equals(name)
                || "IDENTITY".equals(name)
                || "CURRENT".equals(name)
                || "LOG".equals(name)
                || name.startsWith("LOG.old")
                || name.startsWith("MANIFEST-")
                || name.startsWith("OPTIONS-")) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (!(lower.endsWith(".sst")
                || lower.endsWith(".ldb")
                || lower.endsWith(".log")
                || lower.endsWith(".mdb")
                || lower.endsWith(".db")
                || lower.endsWith(".sqlite")
                || lower.endsWith(".voxy")
                || lower.endsWith(".zst")
                || lower.endsWith(".dat"))) {
            return false;
        }
        try {
            return Files.size(p) > 0L;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    /**
     * Closes the periodic scheduler immediately and dispatches any final dirty {@code v22-sync.bin} flush
     * onto a background single-thread I/O queue so client render/network threads never stall on disk I/O
     * during disconnect or backend switch.
     */
    public CompletableFuture<Void> closeAsync() {
        if (!closed.compareAndSet(false, true)) {
            if (syncFile != null) {
                CompletableFuture<Void> existing =
                        PENDING_CLOSE_FLUSHES.get(syncFile.toAbsolutePath().normalize());
                if (existing != null) {
                    return existing;
                }
            }
            return CompletableFuture.completedFuture(null);
        }
        if (flushScheduler != null) {
            flushScheduler.shutdownNow();
        }
        if (syncFile == null) return CompletableFuture.completedFuture(null);
        Path target = syncFile.toAbsolutePath().normalize();
        // Even a clean dirty flag can mean a periodic writer already claimed the snapshot.
        // Taking its flush lock on the I/O thread fences that writer before a reload or reset.
        CompletableFuture<Void> next = PENDING_CLOSE_FLUSHES.compute(target, (path, previous) -> {
            CompletableFuture<Void> ready = previous == null
                    ? CompletableFuture.completedFuture(null) : previous.handle((ok, failure) -> null);
            return ready.thenRunAsync(() -> flushIfDirty(syncFile), ASYNC_CLOSE_FLUSH_EXECUTOR);
        });
        next.whenComplete((ok, failure) -> PENDING_CLOSE_FLUSHES.remove(target, next));
        return next;
    }

    public static void awaitPendingCloseFlush(Path file, long timeoutMillis) {
        if (file == null) return;
        var pending = PENDING_CLOSE_FLUSHES.get(file.toAbsolutePath().normalize());
        if (pending == null) return;
        try {
            pending.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ignored) {
        }
    }

    public static void awaitPendingCloseFlushes(long timeoutMillis) {
        List<CompletableFuture<Void>> pending = new ArrayList<>(PENDING_CLOSE_FLUSHES.values());
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
        for (CompletableFuture<Void> f : pending) {
            long remNs = deadlineNs - System.nanoTime();
            if (remNs <= 0L) {
                break;
            }
            try {
                f.get(remNs, TimeUnit.NANOSECONDS);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (flushScheduler != null) {
            flushScheduler.shutdownNow();
        }
        if (syncFile != null) {
            flushIfDirty(syncFile);
        }
    }
}
