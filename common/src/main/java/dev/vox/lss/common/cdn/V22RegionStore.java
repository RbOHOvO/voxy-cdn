package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;

/**
 * <b>v22 Chain [Stage 3/7 — Content-Addressed Store]</b>: Upstream {@link V22PublishPipeline}/{@link V22BaseCompactor}
 * &rarr; downstream {@link V22ServerSyncHelper} &amp; {@link SubServerTunnelService} ({@code .v22r} Base + {@code .v22c} Delta).
 * <ul>
 *   <li><b>Lock-Order DAG</b>: {@code RegionEntry.mergeLock} (compaction/cold-base) &rarr;
 *       {@code namespaceLock (read/write) -> RegionEntry.lock -> commitLogLock (leaf)} (shared by
 *       {@link #reapExpiredGraceFiles()}, {@link #switchIdentity}, and {@link #reapHistoricalIdentityDirs});
 *       {@link #snapshotRegion} is lock-free O(1).</li>
 *   <li><b>Invariants</b>: per-{@link CdnIdentity} isolated directories with asynchronous LRU retention of
 *       historical identities; {@code baseColHashes64} short-circuits unchanged auto-save/unload Deltas;
 *       {@code expectedEpoch == currentEpoch()} fences stale workers; deduplicated {@link GraceTicket} queue
 *       retains superseded blobs without memory bloat; delegates WAL/index/clean-shutdown to {@link V22StorePersistence}.</li>
 * </ul>
 */
public final class V22RegionStore implements AutoCloseable {
    public static final String INDEX_FILE_NAME = "index.bin";
    public static final String COMMIT_LOG_FILE_NAME = "commit.log";
    public static final String CLEAN_SHUTDOWN_MARKER_FILE_NAME = "clean.shutdown";
    public static final int DEFAULT_RETAINED_HISTORICAL_IDENTITIES = 2;

    private static final AtomicLong IDENTITY_TOUCH_SEQ = new AtomicLong(0L);
    private static final ExecutorService HISTORICAL_CLEANUP_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "vss-mctg-v22-identity-gc");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });

    public record RegionKey(String dimKey, int regionX, int regionZ) {
        public RegionKey {
            Objects.requireNonNull(dimKey, "dimKey");
            CdnUrlSchema.validateBaseRegion(regionX, regionZ);
        }
    }

    public record BlobKey(byte kind, String dimKey, int x, int z, long hash64) {
        public BlobKey {
            Objects.requireNonNull(dimKey, "dimKey");
        }
    }

    public record PutDeltaOutcome(
            boolean writtenOrChanged,
            boolean deduplicatedSkip,
            long hash64,
            int activeDeltaCount
    ) {
        public static PutDeltaOutcome unchanged(long hash64, int activeDeltaCount) {
            return new PutDeltaOutcome(false, true, hash64, activeDeltaCount);
        }

        public boolean isUnchanged() {
            return !writtenOrChanged && deduplicatedSkip;
        }
    }

    public record PutBaseOutcome(
            boolean committed,
            long oldBaseHash64,
            long newBaseHash64,
            List<BridgeControlWire.DeltaItem> retainedActiveDeltas
    ) {
        public static final PutBaseOutcome REJECTED = new PutBaseOutcome(false, 0L, 0L, List.of());
    }

    public record CompactionCommitOutcome(
            BridgeControlWire.BaseMergeItem mergeItem,
            List<BridgeControlWire.DeltaItem> retainedActiveDeltas,
            List<BridgeControlWire.DeltaItem> removedDeltas
    ) {}

    static final class RegionEntry {
        /** Outermost per-region serialization monitor shared by Base compaction &amp; cold Base batching. */
        final Object mergeLock = new Object();
        final Object lock = new Object();
        volatile long baseHash64;
        volatile long baseFileMtimeMillis = Long.MIN_VALUE;
        long maxBaseMtimeMillis = Long.MIN_VALUE;
        /** Present column bitmap (256 bits) of the current active Base (for O(1) OnDemand probes). */
        final long[] basePresenceBitmap = new long[4];
        /** Per-slot canonical 1×1 Delta XXH3-64 hashes of columns stored in the active Base (for 0-I/O Base dedup). */
        final long[] baseColHashes64 = new long[V22Codec.COLUMNS_PER_BASE];
        final ConcurrentHashMap<Integer, Long> activeDeltas = new ConcurrentHashMap<>();
        final Map<Integer, Long> activeDeltaMtimeBySlot = new HashMap<>();
        final Map<Integer, Long> maxDeltaMtimeBySlot = new HashMap<>();
        final AtomicBoolean compacting = new AtomicBoolean(false);
        volatile BridgeControlWire.RegionSnap cachedSnap;

        void refreshCachedSnapLocked(int rx16, int rz16) {
            long bh = this.baseHash64;
            if (bh == 0L && this.activeDeltas.isEmpty()) {
                this.cachedSnap = null;
                return;
            }
            TreeMap<Integer, Long> sorted = new TreeMap<>(this.activeDeltas);
            short[] idxArr = new short[sorted.size()];
            long[] hashArr = new long[sorted.size()];
            int i = 0;
            for (Map.Entry<Integer, Long> e : sorted.entrySet()) {
                idxArr[i] = e.getKey().shortValue();
                hashArr[i] = e.getValue();
                i++;
            }
            this.cachedSnap = new BridgeControlWire.RegionSnap(rx16, rz16, bh, idxArr, hashArr);
        }

        void observeBaseMtimeLocked(long mtime) {
            if (mtime > maxBaseMtimeMillis) {
                maxBaseMtimeMillis = mtime;
            }
        }

        void observeDeltaMtimeLocked(int localIdx, long mtime) {
            maxDeltaMtimeBySlot.merge(localIdx, mtime, Math::max);
        }

        void recordActiveDeltaMtimeLocked(int localIdx, long mtime) {
            activeDeltaMtimeBySlot.put(localIdx, mtime);
            maxDeltaMtimeBySlot.merge(localIdx, mtime, Math::max);
        }
    }

    private static final class GraceTicket implements Delayed {
        final BlobKey key;
        final long expireAtNanos;
        final LongSupplier clock;

        GraceTicket(BlobKey key, long expireAtNanos, LongSupplier clock) {
            this.key = key;
            this.expireAtNanos = expireAtNanos;
            this.clock = clock;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(expireAtNanos - clock.getAsLong(), TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            if (other == this) return 0;
            GraceTicket o = (GraceTicket) other;
            return Long.compare(this.expireAtNanos - o.expireAtNanos, 0L);
        }
    }

    private final Path baseRootDir;
    private final long gracePeriodNanos;
    private final LongSupplier nanoClock;
    private final ReentrantReadWriteLock namespaceLock = new ReentrantReadWriteLock();
    final Object commitLogLock = new Object();

    private volatile CdnIdentity activeIdentity;
    volatile String identityKey;
    volatile Path activeDir;
    FileChannel commitLogChannel;
    long lastWrittenIndexChecksum;
    volatile boolean lastStartupSkippedDiskScan;
    volatile int lastLoadedIndexVersionForTest;
    private volatile int maxRetainedHistoricalIdentities = DEFAULT_RETAINED_HISTORICAL_IDENTITIES;

    private static final int MAX_CACHED_PARENT_DIRS = 8_192;

    private final AtomicLong epoch = new AtomicLong(1L);
    final ConcurrentHashMap<RegionKey, RegionEntry> regions = new ConcurrentHashMap<>();
    private final Set<Path> createdParentDirs = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<BlobKey, Long> graceExpirations = new ConcurrentHashMap<>();
    private final Set<BlobKey> queuedGraceKeys = ConcurrentHashMap.newKeySet();
    private final DelayQueue<GraceTicket> graceQueue = new DelayQueue<>();
    final Set<V22PublishPipeline.ColumnKey> staleReplayColumns = ConcurrentHashMap.newKeySet();
    final AtomicBoolean indexDirty = new AtomicBoolean(false);
    final AtomicBoolean closed = new AtomicBoolean(false);
    volatile Runnable afterTargetExistsCheckHookForTest;

    public static V22RegionStore open(Path baseRootDir, CdnIdentity identity, long gracePeriodSeconds) {
        return open(baseRootDir, identity, TimeUnit.SECONDS.toNanos(Math.max(0L, gracePeriodSeconds)), System::nanoTime);
    }

    public static V22RegionStore open(
            Path baseRootDir,
            CdnIdentity identity,
            long gracePeriodNanos,
            LongSupplier nanoClock) {
        Objects.requireNonNull(identity, "identity");
        return new V22RegionStore(baseRootDir, identity, gracePeriodNanos, nanoClock);
    }

    public V22RegionStore(Path rootDir, long gracePeriodSeconds) {
        this(rootDir, null, TimeUnit.SECONDS.toNanos(Math.max(0L, gracePeriodSeconds)), System::nanoTime);
    }

    public V22RegionStore(Path rootDir, long gracePeriodNanos, LongSupplier nanoClock) {
        this(rootDir, null, gracePeriodNanos, nanoClock);
    }

    private V22RegionStore(
            Path baseRootDir,
            CdnIdentity initialIdentity,
            long gracePeriodNanos,
            LongSupplier nanoClock) {
        this.baseRootDir = Objects.requireNonNull(baseRootDir, "baseRootDir");
        this.gracePeriodNanos = Math.max(0L, gracePeriodNanos);
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.activeIdentity = initialIdentity;
        this.identityKey = initialIdentity == null ? "" : initialIdentity.canonicalSigningPayload();
        this.activeDir = initialIdentity == null
                ? baseRootDir
                : baseRootDir.resolve(initialIdentity.localStorageDirectoryName());

        namespaceLock.writeLock().lock();
        try {
            Files.createDirectories(this.activeDir);
            touchActiveIdentityDirLocked();
            V22StorePersistence.loadOrRebuildIndexLocked(this);
            V22StorePersistence.openCommitLogLocked(this);
        } catch (IOException e) {
            LSSLogger.warn("[vss-mctg] Failed initializing V22RegionStore at " + this.activeDir + ": " + e.getMessage());
        } finally {
            namespaceLock.writeLock().unlock();
        }
    }

    /** Parent root directory holding per-identity subdirectories (or equal to {@link #rootDir()} if standalone). */
    public Path baseRootDir() {
        return baseRootDir;
    }

    /** Currently active storage directory (isolated per {@link CdnIdentity} when opened with one). */
    public Path rootDir() {
        return activeDir;
    }

    public CdnIdentity activeIdentity() {
        return activeIdentity;
    }

    public long currentEpoch() {
        return epoch.get();
    }

    /** Returns {@code true} if the latest startup/switch hit the clean-shutdown fast path and skipped directory scan. */
    public boolean skippedStartupDiskScan() {
        return lastStartupSkippedDiskScan;
    }

    public int maxRetainedHistoricalIdentities() {
        return maxRetainedHistoricalIdentities;
    }

    public int publishedRegionCount() {
        int count = 0;
        for (RegionEntry e : regions.values()) {
            if (e.baseHash64 != 0L || !e.activeDeltas.isEmpty()) {
                count++;
            }
        }
        return count;
    }

    public int activeDeltaCountTotal() {
        int total = 0;
        for (RegionEntry e : regions.values()) {
            total += e.activeDeltas.size();
        }
        return total;
    }

    public int graceFileCount() {
        return graceExpirations.size();
    }

    int graceQueueSizeForTest() {
        return graceQueue.size();
    }

    public boolean hasActiveDelta(String dimKey, int chunkX, int chunkZ) {
        RegionEntry e = getRegion(dimKey, CdnUrlSchema.chunkToBaseCoord(chunkX), CdnUrlSchema.chunkToBaseCoord(chunkZ));
        return e != null && e.activeDeltas.containsKey(CdnUrlSchema.localChunkIndex(chunkX, chunkZ));
    }

    /** Returns the currently active {@code .v22r} Base hash at {@code (dimKey, rx16, rz16)}, or {@code 0L} if none. */
    public long getBaseHash(String dimKey, int rx16, int rz16) {
        RegionEntry e = getRegion(dimKey, rx16, rz16);
        return e == null ? 0L : e.baseHash64;
    }

    /** Returns the currently active {@code .v22c} Delta hash at {@code (dimKey, chunkX, chunkZ)}, or {@code 0L} if none. */
    public long getActiveDeltaHash(String dimKey, int chunkX, int chunkZ) {
        RegionEntry e = getRegion(dimKey, CdnUrlSchema.chunkToBaseCoord(chunkX), CdnUrlSchema.chunkToBaseCoord(chunkZ));
        if (e == null) {
            return 0L;
        }
        Long h = e.activeDeltas.get(CdnUrlSchema.localChunkIndex(chunkX, chunkZ));
        return h == null ? 0L : h;
    }

    public boolean hasPublishedColumn(String dimKey, int chunkX, int chunkZ) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        if (!staleReplayColumns.isEmpty()
                && staleReplayColumns.contains(new V22PublishPipeline.ColumnKey(normDim, chunkX, chunkZ))) {
            return false;
        }
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        RegionEntry e = regions.get(new RegionKey(normDim, rx, rz));
        if (e == null) return false;
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);
        boolean inBase = (e.basePresenceBitmap[localIdx >>> 6] & (1L << (localIdx & 63))) != 0L;
        return inBase || e.activeDeltas.containsKey(localIdx);
    }

    RegionEntry getOrCreateRegion(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        return regions.computeIfAbsent(new RegionKey(normDim, rx16, rz16), ignored -> new RegionEntry());
    }

    RegionEntry getRegion(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        return regions.get(new RegionKey(normDim, rx16, rz16));
    }

    /**
     * Atomically switches this store to a new isolated {@link CdnIdentity} subdirectory
     * ({@code <baseRootDir>/<newIdentity.localStorageDirectoryName()>/}) and increments {@link #currentEpoch()}.
     *
     * <p><b>Zero synchronous deletion guarantee</b>: flushes the outgoing directory's {@code index.bin}
     * and clean-shutdown marker cleanly without deleting any prior identity files during the switch!
     */
    public long switchIdentity(CdnIdentity newIdentity) throws IOException {
        Objects.requireNonNull(newIdentity, "newIdentity");
        namespaceLock.writeLock().lock();
        try {
            if (closed.get()) {
                throw new IOException("V22RegionStore is closed");
            }
            if (newIdentity.equals(this.activeIdentity)) {
                return epoch.get();
            }
            try {
                touchActiveIdentityDirLocked();
                V22StorePersistence.writeCleanShutdownLocked(this);
            } catch (IOException e) {
                LSSLogger.warn("[vss-mctg] Failed flushing outgoing index.bin before identity switch: " + e.getMessage());
                V22StorePersistence.closeCommitLogLocked(this);
            }

            long nextEpoch = epoch.incrementAndGet();
            regions.clear();
            createdParentDirs.clear();
            graceExpirations.clear();
            queuedGraceKeys.clear();
            graceQueue.clear();
            staleReplayColumns.clear();
            lastWrittenIndexChecksum = 0L;
            indexDirty.set(false);

            this.activeIdentity = newIdentity;
            this.identityKey = newIdentity.canonicalSigningPayload();
            this.activeDir = baseRootDir.resolve(newIdentity.localStorageDirectoryName());
            Files.createDirectories(this.activeDir);
            touchActiveIdentityDirLocked();
            V22StorePersistence.loadOrRebuildIndexLocked(this);
            V22StorePersistence.openCommitLogLocked(this);
            return nextEpoch;
        } finally {
            namespaceLock.writeLock().unlock();
        }
    }

    public PutDeltaOutcome putDelta(String dimKey, int chunkX, int chunkZ, V22Codec.EncodedBlob blob) throws IOException {
        return putDelta(epoch.get(), dimKey, chunkX, chunkZ, blob);
    }

    /**
     * Epoch-guarded atomic {@code .v22c} Delta commit. Immediately rejects without touching disk or
     * memory if {@code expectedEpoch != currentEpoch()}, and short-circuits with {@code UNCHANGED}
     * ({@code writtenOrChanged=false, deduplicatedSkip=true}) when {@code activeDeltas} has no entry
     * for {@code localIdx} and {@code baseColHashes64[localIdx] == blob.hash64()}.
     */
    public PutDeltaOutcome putDelta(
            long expectedEpoch,
            String dimKey,
            int chunkX,
            int chunkZ,
            V22Codec.EncodedBlob blob) throws IOException {
        Objects.requireNonNull(blob, "blob");
        if (blob.kind() != V22Codec.KIND_DELTA) {
            throw new IllegalArgumentException("Expected KIND_DELTA blob");
        }
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        int localIdx = CdnUrlSchema.localChunkIndex(chunkX, chunkZ);

        namespaceLock.readLock().lock();
        try {
            if (closed.get() || epoch.get() != expectedEpoch) {
                return new PutDeltaOutcome(false, false, blob.hash64(), 0);
            }
            Path target = deltaFilePath(normDim, chunkX, chunkZ, blob.hash64());
            RegionEntry entry = getOrCreateRegion(normDim, rx, rz);
            synchronized (entry.lock) {
                if (epoch.get() != expectedEpoch) {
                    return new PutDeltaOutcome(false, false, blob.hash64(), 0);
                }
                Long prevHash = entry.activeDeltas.get(localIdx);
                boolean targetExists = V22StorePersistence.isValidBlobSizeOnDisk(target);
                Runnable existsHook = afterTargetExistsCheckHookForTest;
                if (existsHook != null) {
                    existsHook.run();
                }
                if (prevHash != null && prevHash == blob.hash64() && targetExists) {
                    clearStaleReplaySlot(normDim, chunkX, chunkZ);
                    return PutDeltaOutcome.unchanged(blob.hash64(), entry.activeDeltas.size());
                }
                // S-P0-2: Base column deduplication when no active Delta currently overrides this slot!
                if (prevHash == null
                        && entry.baseHash64 != 0L
                        && (entry.basePresenceBitmap[localIdx >>> 6] & (1L << (localIdx & 63))) != 0L) {
                    Path activeBasePath = baseFilePath(normDim, rx, rz, entry.baseHash64);
                    if (V22StorePersistence.isValidBlobSizeOnDisk(activeBasePath)) {
                        if (entry.baseColHashes64[localIdx] == 0L) {
                            V22StorePersistence.tryBackfillBaseColHashesFromDiskLocked(this, normDim, rx, rz, entry);
                        }
                        if (entry.baseColHashes64[localIdx] == blob.hash64()) {
                            clearStaleReplaySlot(normDim, chunkX, chunkZ);
                            return PutDeltaOutcome.unchanged(blob.hash64(), entry.activeDeltas.size());
                        }
                    }
                }
                if (!targetExists) {
                    writeNewBlobAtomically(target, blob.wireBytes());
                }
                // Strictly advance target mtime past any prior version of this slot (e.g. A -> B -> A reusing grace A)
                // AND past the active Base mtime so full directory-scan rebuilds always pick the true latest winner!
                long floorMtime = entry.maxDeltaMtimeBySlot.getOrDefault(localIdx, Long.MIN_VALUE);
                long baseMtime = entry.baseFileMtimeMillis;
                if (entry.baseHash64 != 0L && baseMtime > Long.MIN_VALUE) {
                    floorMtime = Math.max(floorMtime, baseMtime);
                }
                if (prevHash != null && prevHash != 0L && prevHash != blob.hash64()) {
                    Path prevPath = deltaFilePath(normDim, chunkX, chunkZ, prevHash);
                    if (V22StorePersistence.isValidBlobSizeOnDisk(prevPath)) {
                        floorMtime = Math.max(floorMtime, V22StorePersistence.safeGetMtimeMillis(prevPath));
                    }
                }
                long finalDeltaMtime = (targetExists || floorMtime > Long.MIN_VALUE)
                        ? V22StorePersistence.stampExistingFileMtimeStrictlyAfter(target, floorMtime)
                        : V22StorePersistence.safeGetMtimeMillis(target);
                entry.recordActiveDeltaMtimeLocked(localIdx, finalDeltaMtime);

                V22StorePersistence.appendLogPutDelta(this, normDim, chunkX, chunkZ, blob.hash64());
                entry.activeDeltas.put(localIdx, blob.hash64());
                entry.refreshCachedSnapLocked(rx, rz);
                graceExpirations.remove(new BlobKey(V22Codec.KIND_DELTA, normDim, chunkX, chunkZ, blob.hash64()));
                if (prevHash != null && prevHash != 0L && prevHash != blob.hash64()) {
                    scheduleGraceRetirement(new BlobKey(V22Codec.KIND_DELTA, normDim, chunkX, chunkZ, prevHash));
                }
                clearStaleReplaySlot(normDim, chunkX, chunkZ);
                indexDirty.set(true);
                return new PutDeltaOutcome(true, false, blob.hash64(), entry.activeDeltas.size());
            }
        } finally {
            namespaceLock.readLock().unlock();
        }
    }

    public void putBaseDirect(
            String dimKey,
            int rx16,
            int rz16,
            V22Codec.EncodedBlob baseBlob,
            long[] presenceBitmap256) throws IOException {
        putBaseDirect(epoch.get(), dimKey, rx16, rz16, baseBlob, presenceBitmap256, null);
    }

    public PutBaseOutcome putBaseDirect(
            long expectedEpoch,
            String dimKey,
            int rx16,
            int rz16,
            V22Codec.EncodedBlob baseBlob,
            long[] presenceBitmap256) throws IOException {
        return putBaseDirect(expectedEpoch, dimKey, rx16, rz16, baseBlob, presenceBitmap256, null);
    }

    /**
     * Epoch-guarded atomic {@code .v22r} Base installation (used by cold-region bulk conversion),
     * preserving any concurrent live {@code activeDeltas} sitting on top of the Base and updating
     * {@code baseColHashes64} for zero-rewrite Base deduplication.
     */
    public PutBaseOutcome putBaseDirect(
            long expectedEpoch,
            String dimKey,
            int rx16,
            int rz16,
            V22Codec.EncodedBlob baseBlob,
            long[] presenceBitmap256,
            long[] baseColHashes256) throws IOException {
        Objects.requireNonNull(baseBlob, "baseBlob");
        if (baseBlob.kind() != V22Codec.KIND_BASE) {
            throw new IllegalArgumentException("Expected KIND_BASE blob");
        }
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        long[] resolvedColHashes = (baseColHashes256 != null && baseColHashes256.length == V22Codec.COLUMNS_PER_BASE)
                ? baseColHashes256
                : V22Codec.tryDeriveBaseColumnHashes(baseBlob.wireBytes(), baseBlob.hash64());

        namespaceLock.readLock().lock();
        try {
            if (closed.get() || epoch.get() != expectedEpoch) {
                return PutBaseOutcome.REJECTED;
            }
            Path target = baseFilePath(normDim, rx16, rz16, baseBlob.hash64());
            RegionEntry entry = getOrCreateRegion(normDim, rx16, rz16);
            synchronized (entry.lock) {
                if (epoch.get() != expectedEpoch) {
                    return PutBaseOutcome.REJECTED;
                }
                long oldBase = entry.baseHash64;
                boolean reusedExistingBase = V22StorePersistence.isValidBlobSizeOnDisk(target);
                if (!reusedExistingBase) {
                    writeNewBlobAtomically(target, baseBlob.wireBytes());
                }
                long floorBaseMtime = entry.maxBaseMtimeMillis;
                if (oldBase != 0L && oldBase != baseBlob.hash64()) {
                    Path oldBasePath = baseFilePath(normDim, rx16, rz16, oldBase);
                    if (V22StorePersistence.isValidBlobSizeOnDisk(oldBasePath)) {
                        floorBaseMtime = Math.max(floorBaseMtime, V22StorePersistence.safeGetMtimeMillis(oldBasePath));
                    }
                }
                long baseMtime = (oldBase != baseBlob.hash64() && (reusedExistingBase || floorBaseMtime > Long.MIN_VALUE))
                        ? V22StorePersistence.stampExistingFileMtimeStrictlyAfter(target, floorBaseMtime)
                        : V22StorePersistence.safeGetMtimeMillis(target);
                entry.baseHash64 = baseBlob.hash64();
                entry.baseFileMtimeMillis = baseMtime;
                entry.observeBaseMtimeLocked(baseMtime);
                long[] bmpCopy = new long[4];
                if (presenceBitmap256 != null && presenceBitmap256.length == 4) {
                    System.arraycopy(presenceBitmap256, 0, entry.basePresenceBitmap, 0, 4);
                    System.arraycopy(presenceBitmap256, 0, bmpCopy, 0, 4);
                } else {
                    System.arraycopy(entry.basePresenceBitmap, 0, bmpCopy, 0, 4);
                }
                long[] hashesCopy = new long[V22Codec.COLUMNS_PER_BASE];
                for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                    boolean present = (bmpCopy[idx >>> 6] & (1L << (idx & 63))) != 0L;
                    if (!present) {
                        entry.baseColHashes64[idx] = 0L;
                    } else if (resolvedColHashes != null && resolvedColHashes[idx] != 0L) {
                        entry.baseColHashes64[idx] = resolvedColHashes[idx];
                    }
                    hashesCopy[idx] = entry.baseColHashes64[idx];
                    if (present && !staleReplayColumns.isEmpty() && !entry.activeDeltas.containsKey(idx)) {
                        clearStaleReplaySlot(
                                normDim,
                                CdnUrlSchema.chunkXFromBase(rx16, idx),
                                CdnUrlSchema.chunkZFromBase(rz16, idx));
                    }
                }
                V22StorePersistence.appendLogPutBaseDirect(
                        this, normDim, rx16, rz16, baseBlob.hash64(), bmpCopy, hashesCopy);
                entry.refreshCachedSnapLocked(rx16, rz16);
                graceExpirations.remove(new BlobKey(V22Codec.KIND_BASE, normDim, rx16, rz16, baseBlob.hash64()));
                if (oldBase != 0L && oldBase != baseBlob.hash64()) {
                    scheduleGraceRetirement(new BlobKey(V22Codec.KIND_BASE, normDim, rx16, rz16, oldBase));
                }
                List<BridgeControlWire.DeltaItem> retained = snapshotActiveDeltaItemsLocked(entry, normDim, rx16, rz16, baseMtime);
                indexDirty.set(true);
                return new PutBaseOutcome(true, oldBase, baseBlob.hash64(), retained);
            }
        } finally {
            namespaceLock.readLock().unlock();
        }
    }

    CompactionCommitOutcome commitCompactedBase(
            long expectedEpoch,
            String dimKey,
            int rx16,
            int rz16,
            long expectedOldBaseHash,
            V22Codec.EncodedBlob newBaseBlob,
            long[] newPresenceBitmap256,
            Map<Integer, Long> candidateAbsorbedDeltas) throws IOException {
        return commitCompactedBase(
                expectedEpoch,
                dimKey,
                rx16,
                rz16,
                expectedOldBaseHash,
                newBaseBlob,
                newPresenceBitmap256,
                candidateAbsorbedDeltas,
                null);
    }

    /**
     * Commits a background-compacted {@code .v22r} Base while preserving any Delta slots modified
     * concurrently during compaction ({@code activeDeltas.remove(localIdx, absorbedHash)}) and
     * synchronizing {@code baseColHashes64}.
     */
    CompactionCommitOutcome commitCompactedBase(
            long expectedEpoch,
            String dimKey,
            int rx16,
            int rz16,
            long expectedOldBaseHash,
            V22Codec.EncodedBlob newBaseBlob,
            long[] newPresenceBitmap256,
            Map<Integer, Long> candidateAbsorbedDeltas,
            long[] mergedBaseColHashes256) throws IOException {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        long[] derivedFallbackHashes = (mergedBaseColHashes256 != null
                && mergedBaseColHashes256.length == V22Codec.COLUMNS_PER_BASE)
                ? mergedBaseColHashes256
                : V22Codec.tryDeriveBaseColumnHashes(newBaseBlob.wireBytes(), newBaseBlob.hash64());

        namespaceLock.readLock().lock();
        try {
            if (closed.get() || epoch.get() != expectedEpoch) {
                return null;
            }
            Path target = baseFilePath(normDim, rx16, rz16, newBaseBlob.hash64());
            RegionEntry entry = getOrCreateRegion(normDim, rx16, rz16);
            synchronized (entry.lock) {
                if (epoch.get() != expectedEpoch || entry.baseHash64 != expectedOldBaseHash) {
                    return null;
                }
                boolean reusedExistingBase = V22StorePersistence.isValidBlobSizeOnDisk(target);
                if (!reusedExistingBase) {
                    writeNewBlobAtomically(target, newBaseBlob.wireBytes());
                }
                long maxAbsorbedMtime = V22StorePersistence.safeGetMtimeMillis(target);
                long floorStrictBaseMtime = entry.maxBaseMtimeMillis;
                if (expectedOldBaseHash != 0L && expectedOldBaseHash != newBaseBlob.hash64()) {
                    Path oldBasePath = baseFilePath(normDim, rx16, rz16, expectedOldBaseHash);
                    if (V22StorePersistence.isValidBlobSizeOnDisk(oldBasePath)) {
                        floorStrictBaseMtime = Math.max(floorStrictBaseMtime, V22StorePersistence.safeGetMtimeMillis(oldBasePath));
                    }
                }

                List<Integer> removedIdxList = new ArrayList<>(candidateAbsorbedDeltas.size());
                List<Long> removedHashList = new ArrayList<>(candidateAbsorbedDeltas.size());
                List<BridgeControlWire.DeltaItem> removedItems = new ArrayList<>(candidateAbsorbedDeltas.size());

                for (Map.Entry<Integer, Long> e : candidateAbsorbedDeltas.entrySet()) {
                    int localIdx = e.getKey();
                    long absorbedHash = e.getValue();
                    if (entry.activeDeltas.remove(localIdx, absorbedHash)) {
                        int cx = CdnUrlSchema.chunkXFromBase(rx16, localIdx);
                        int cz = CdnUrlSchema.chunkZFromBase(rz16, localIdx);
                        Long cachedAbsMtime = entry.activeDeltaMtimeBySlot.remove(localIdx);
                        long absMtime = cachedAbsMtime != null
                                ? cachedAbsMtime
                                : V22StorePersistence.safeGetMtimeMillis(deltaFilePath(normDim, cx, cz, absorbedHash));
                        maxAbsorbedMtime = Math.max(maxAbsorbedMtime, absMtime);
                        entry.observeDeltaMtimeLocked(localIdx, absMtime);
                        removedIdxList.add(localIdx);
                        removedHashList.add(absorbedHash);
                        removedItems.add(new BridgeControlWire.DeltaItem(cx, cz, absorbedHash));
                        scheduleGraceRetirement(new BlobKey(V22Codec.KIND_DELTA, normDim, cx, cz, absorbedHash));
                    }
                }

                // Stamp Base mtime >= all absorbed Delta mtimes AND strictly > any displaced Base mtime!
                V22StorePersistence.ensureFileMtimeAtLeast(target, maxAbsorbedMtime);
                if (expectedOldBaseHash != newBaseBlob.hash64()
                        && (reusedExistingBase || floorStrictBaseMtime > Long.MIN_VALUE)) {
                    V22StorePersistence.stampFileMtimeStrictlyAfter(target, Math.max(floorStrictBaseMtime, maxAbsorbedMtime - 1L));
                }
                long finalBaseMtime = V22StorePersistence.safeGetMtimeMillis(target);

                entry.baseHash64 = newBaseBlob.hash64();
                entry.baseFileMtimeMillis = finalBaseMtime;
                entry.observeBaseMtimeLocked(finalBaseMtime);
                long[] bmpCopy = new long[4];
                if (newPresenceBitmap256 != null && newPresenceBitmap256.length == 4) {
                    System.arraycopy(newPresenceBitmap256, 0, entry.basePresenceBitmap, 0, 4);
                    System.arraycopy(newPresenceBitmap256, 0, bmpCopy, 0, 4);
                } else {
                    System.arraycopy(entry.basePresenceBitmap, 0, bmpCopy, 0, 4);
                }

                long[] hashesCopy = new long[V22Codec.COLUMNS_PER_BASE];
                for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                    boolean present = (bmpCopy[idx >>> 6] & (1L << (idx & 63))) != 0L;
                    if (!present) {
                        entry.baseColHashes64[idx] = 0L;
                    } else {
                        Long cand = candidateAbsorbedDeltas.get(idx);
                        if (cand != null && cand != 0L) {
                            entry.baseColHashes64[idx] = cand;
                        } else if (derivedFallbackHashes != null && derivedFallbackHashes[idx] != 0L) {
                            entry.baseColHashes64[idx] = derivedFallbackHashes[idx];
                        }
                    }
                    hashesCopy[idx] = entry.baseColHashes64[idx];
                }

                short[] absorbedIdxArr = new short[removedIdxList.size()];
                long[] absorbedHashArr = new long[removedHashList.size()];
                for (int i = 0; i < removedIdxList.size(); i++) {
                    absorbedIdxArr[i] = removedIdxList.get(i).shortValue();
                    absorbedHashArr[i] = removedHashList.get(i);
                }

                V22StorePersistence.appendLogCommitCompacted(
                        this, normDim, rx16, rz16, newBaseBlob.hash64(), bmpCopy,
                        absorbedIdxArr, absorbedHashArr, hashesCopy);
                entry.refreshCachedSnapLocked(rx16, rz16);

                graceExpirations.remove(new BlobKey(V22Codec.KIND_BASE, normDim, rx16, rz16, newBaseBlob.hash64()));
                if (expectedOldBaseHash != 0L && expectedOldBaseHash != newBaseBlob.hash64()) {
                    scheduleGraceRetirement(new BlobKey(V22Codec.KIND_BASE, normDim, rx16, rz16, expectedOldBaseHash));
                }

                List<BridgeControlWire.DeltaItem> retained =
                        snapshotActiveDeltaItemsLocked(entry, normDim, rx16, rz16, finalBaseMtime);
                indexDirty.set(true);

                BridgeControlWire.BaseMergeItem mergeItem = new BridgeControlWire.BaseMergeItem(
                        rx16, rz16, expectedOldBaseHash, newBaseBlob.hash64(), absorbedIdxArr, absorbedHashArr);
                return new CompactionCommitOutcome(mergeItem, retained, removedItems);
            }
        } finally {
            namespaceLock.readLock().unlock();
        }
    }

    private List<BridgeControlWire.DeltaItem> snapshotActiveDeltaItemsLocked(
            RegionEntry entry, String normDim, int rx16, int rz16, long baseMtimeMillis) {
        if (entry.activeDeltas.isEmpty()) {
            return List.of();
        }
        enforceActiveDeltasNewerThanBaseLocked(normDim, rx16, rz16, entry, baseMtimeMillis, false);
        List<BridgeControlWire.DeltaItem> retained = new ArrayList<>(entry.activeDeltas.size());
        for (Map.Entry<Integer, Long> de : entry.activeDeltas.entrySet()) {
            int localIdx = de.getKey();
            long dh = de.getValue();
            int cx = CdnUrlSchema.chunkXFromBase(rx16, localIdx);
            int cz = CdnUrlSchema.chunkZFromBase(rz16, localIdx);
            retained.add(new BridgeControlWire.DeltaItem(cx, cz, dh));
        }
        return retained;
    }

    void enforceActiveDeltasNewerThanBaseLocked(
            String normDim, int rx16, int rz16, RegionEntry entry, long baseMtimeMillis, boolean verifyOnDisk) {
        if (entry.activeDeltas.isEmpty()) {
            return;
        }
        for (Map.Entry<Integer, Long> de : entry.activeDeltas.entrySet()) {
            int localIdx = de.getKey();
            long dh = de.getValue();
            long slotMax = entry.maxDeltaMtimeBySlot.getOrDefault(localIdx, Long.MIN_VALUE);
            if (!verifyOnDisk) {
                Long cachedCur = entry.activeDeltaMtimeBySlot.get(localIdx);
                if (cachedCur != null
                        && (baseMtimeMillis == Long.MIN_VALUE || cachedCur > baseMtimeMillis)
                        && cachedCur >= slotMax) {
                    continue;
                }
            }
            int cx = CdnUrlSchema.chunkXFromBase(rx16, localIdx);
            int cz = CdnUrlSchema.chunkZFromBase(rz16, localIdx);
            Path dPath = deltaFilePath(normDim, cx, cz, dh);
            if (!V22StorePersistence.isValidBlobSizeOnDisk(dPath)) {
                continue;
            }
            long cur = V22StorePersistence.safeGetMtimeMillis(dPath);
            if ((baseMtimeMillis > Long.MIN_VALUE && cur <= baseMtimeMillis) || cur < slotMax) {
                long floor = Math.max(baseMtimeMillis, slotMax);
                cur = V22StorePersistence.stampExistingFileMtimeStrictlyAfter(dPath, floor);
            }
            entry.recordActiveDeltaMtimeLocked(localIdx, cur);
        }
    }

    /**
     * O(1) RAM check (zero disk I/O) verifying whether {@code hash64} is currently active OR within
     * the grace window at {@code (dimKey, x, z)}.
     */
    public boolean isBlobAvailableInRam(byte kind, String dimKey, int x, int z, long hash64) {
        if (hash64 == 0L || dimKey == null) {
            return false;
        }
        String normDim;
        try {
            normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        } catch (IllegalArgumentException badDim) {
            return false;
        }
        if (isCurrentlyActiveNormalized(kind, normDim, x, z, hash64)) {
            return true;
        }
        Long exp = graceExpirations.get(new BlobKey(kind, normDim, x, z, hash64));
        return exp != null && (exp - nanoClock.getAsLong()) > 0L;
    }

    /**
     * Reads immutable framed {@code .v22r} / {@code .v22c} bytes if and only if {@code hash64} is
     * active or within its grace window; returns {@code null} with 0 disk I/O otherwise.
     */
    public byte[] readBlobBytes(byte kind, String dimKey, int x, int z, long hash64) {
        namespaceLock.readLock().lock();
        try {
            if (!isBlobAvailableInRam(kind, dimKey, x, z, hash64)) {
                return null;
            }
            String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
            Path p = (kind == V22Codec.KIND_BASE)
                    ? baseFilePath(normDim, x, z, hash64)
                    : deltaFilePath(normDim, x, z, hash64);
            try {
                byte[] bytes = Files.readAllBytes(p);
                if (bytes.length < V22Codec.HEADER_BYTES) {
                    return null;
                }
                return bytes;
            } catch (NoSuchFileException missing) {
                return null;
            } catch (IOException ioe) {
                LSSLogger.warn("[vss-mctg] Failed reading v22 blob " + p.getFileName() + ": " + ioe.getMessage());
                return null;
            }
        } finally {
            namespaceLock.readLock().unlock();
        }
    }

    /**
     * Lock-free O(1) read of the region's immutable {@link BridgeControlWire.RegionSnap} for baseline
     * pushes (or {@code null} if empty), never blocking gameplay/sync threads on disk or WAL locks.
     */
    public BridgeControlWire.RegionSnap snapshotRegion(String dimKey, int rx16, int rz16) {
        RegionEntry entry = getRegion(dimKey, rx16, rz16);
        return entry == null ? null : entry.cachedSnap;
    }

    /**
     * Returns a 64-bit published-column mask for an {@code 8×8} sub-tile inside MCA region
     * {@code (mcaRx32, mcaRz32)} so {@code OnDemandLodService} probes published columns in O(1) RAM!
     */
    public long getPublishedTile8x8Mask(String dimKey, int mcaRx32, int mcaRz32, int tileX0_3, int tileZ0_3) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        int minCx = (mcaRx32 << 5) + (tileX0_3 << 3);
        int minCz = (mcaRz32 << 5) + (tileZ0_3 << 3);
        int rx16 = CdnUrlSchema.chunkToBaseCoord(minCx);
        int rz16 = CdnUrlSchema.chunkToBaseCoord(minCz);
        RegionEntry entry = regions.get(new RegionKey(normDim, rx16, rz16));
        if (entry == null) {
            return 0L;
        }
        boolean checkStale = !staleReplayColumns.isEmpty();
        long mask = 0L;
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                int cx = minCx + dx;
                int cz = minCz + dz;
                int localIdx = CdnUrlSchema.localChunkIndex(cx, cz);
                boolean inBase = (entry.basePresenceBitmap[localIdx >>> 6] & (1L << (localIdx & 63))) != 0L;
                if ((inBase || entry.activeDeltas.containsKey(localIdx))
                        && (!checkStale || !staleReplayColumns.contains(
                                new V22PublishPipeline.ColumnKey(normDim, cx, cz)))) {
                    mask |= (1L << ((dz << 3) | dx));
                }
            }
        }
        return mask;
    }

    void markStaleReplayColumn(V22PublishPipeline.ColumnKey key) {
        if (key != null) {
            staleReplayColumns.add(key);
        }
    }

    boolean isStaleReplayColumn(V22PublishPipeline.ColumnKey key) {
        return key != null && !staleReplayColumns.isEmpty() && staleReplayColumns.contains(key);
    }

    boolean clearStaleReplaySlot(String normDim, int chunkX, int chunkZ) {
        if (staleReplayColumns.isEmpty()) {
            return false;
        }
        return staleReplayColumns.remove(new V22PublishPipeline.ColumnKey(normDim, chunkX, chunkZ));
    }

    /**
     * Reaps all expired grace files in the current active directory under
     * {@code namespaceLock.readLock() -> synchronized (entry.lock)}, guaranteeing strict mutual
     * exclusion against {@code A -> B -> A} file reactivation, extending deferred expirations cleanly,
     * and verifying {@code entry.baseHash64 != hash && !entry.activeDeltas.containsValue(hash)} before deletion.
     */
    public int reapExpiredGraceFiles() {
        namespaceLock.readLock().lock();
        try {
            int deleted = 0;
            GraceTicket ticket;
            while ((ticket = graceQueue.poll()) != null) {
                BlobKey k = ticket.key;
                int rx = (k.kind() == V22Codec.KIND_BASE) ? k.x() : CdnUrlSchema.chunkToBaseCoord(k.x());
                int rz = (k.kind() == V22Codec.KIND_BASE) ? k.z() : CdnUrlSchema.chunkToBaseCoord(k.z());
                RegionEntry entry = getOrCreateRegion(k.dimKey(), rx, rz);
                synchronized (entry.lock) {
                    queuedGraceKeys.remove(k);
                    long now = nanoClock.getAsLong();
                    Long latestExp = graceExpirations.get(k);
                    if (latestExp == null) {
                        continue;
                    }
                    if ((latestExp - now) > 0L) {
                        // Expiration was extended by subsequent flips; enqueue a single deferred ticket!
                        if (queuedGraceKeys.add(k)) {
                            graceQueue.offer(new GraceTicket(k, latestExp, nanoClock));
                        }
                        continue;
                    }
                    graceExpirations.remove(k, latestExp);
                    if (entry.baseHash64 == k.hash64() || entry.activeDeltas.containsValue(k.hash64())) {
                        continue;
                    }
                    Path file = (k.kind() == V22Codec.KIND_BASE)
                            ? baseFilePath(k.dimKey(), k.x(), k.z(), k.hash64())
                            : deltaFilePath(k.dimKey(), k.x(), k.z(), k.hash64());
                    try {
                        if (Files.deleteIfExists(file)) {
                            deleted++;
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
            return deleted;
        } finally {
            namespaceLock.readLock().unlock();
        }
    }

    /**
     * Asynchronously reaps superseded historical {@code <identityDir>} directories belonging to the
     * same {@code (clusterId, serverId)}, retaining the {@link #maxRetainedHistoricalIdentities()}
     * most recently used historical directories (plus the active directory).
     */
    public CompletableFuture<Integer> reapHistoricalIdentityDirsAsync() {
        return reapHistoricalIdentityDirsAsync(maxRetainedHistoricalIdentities);
    }

    public CompletableFuture<Integer> reapHistoricalIdentityDirsAsync(int maxHistoricalToKeep) {
        int keep = Math.max(0, maxHistoricalToKeep);
        return CompletableFuture.supplyAsync(
                () -> reapHistoricalIdentityDirs(keep), HISTORICAL_CLEANUP_EXECUTOR);
    }

    /**
     * Reaps superseded historical {@code <identityDir>} directories belonging to the same
     * {@code (clusterId, serverId)}, retaining {@code maxHistoricalToKeep} most recent historical
     * generations alongside the currently active directory.
     */
    public int reapHistoricalIdentityDirs() {
        return reapHistoricalIdentityDirs(maxRetainedHistoricalIdentities);
    }

    public int reapHistoricalIdentityDirs(int maxHistoricalToKeep) {
        int keep = Math.max(0, maxHistoricalToKeep);
        CdnIdentity curId = this.activeIdentity;
        if (curId == null || !Files.isDirectory(baseRootDir)) {
            return 0;
        }
        String familyPrefix = identityFamilyDirPrefix(curId);
        record DirEntry(Path dir, long mtimeMillis) {}

        List<DirEntry> historical = new ArrayList<>();
        List<Path> reapingLeftovers = new ArrayList<>();

        Path currentActiveSnapshot = this.activeDir;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(baseRootDir)) {
            for (Path child : ds) {
                if (!Files.isDirectory(child) || child.equals(currentActiveSnapshot)) {
                    continue;
                }
                String name = child.getFileName().toString();
                if (name.startsWith(familyPrefix) && name.contains(".reaping.")) {
                    reapingLeftovers.add(child);
                    continue;
                }
                if (isMatchingIdentitySiblingName(name, familyPrefix)) {
                    long mtime = V22StorePersistence.safeGetMtimeMillis(child);
                    historical.add(new DirEntry(child, mtime));
                }
            }
        } catch (IOException e) {
            return 0;
        }

        int reapedDirs = 0;
        for (Path leftover : reapingLeftovers) {
            if (deleteDirectoryTreeQuietly(leftover)) {
                reapedDirs++;
            }
        }

        if (historical.size() <= keep) {
            return reapedDirs;
        }

        historical.sort(Comparator.comparingLong(DirEntry::mtimeMillis).reversed()
                .thenComparing(d -> d.dir().getFileName().toString()));
        List<Path> stagedToDelete = new ArrayList<>(historical.size() - keep);

        namespaceLock.writeLock().lock();
        try {
            if (closed.get() || this.activeIdentity == null) {
                return reapedDirs;
            }
            for (int i = keep; i < historical.size(); i++) {
                Path victim = historical.get(i).dir();
                if (victim.equals(this.activeDir) || !Files.isDirectory(victim)) {
                    continue;
                }
                Path tombstone = victim.resolveSibling(
                        victim.getFileName().toString() + ".reaping." + System.nanoTime());
                try {
                    try {
                        Files.move(victim, tombstone, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException fallback) {
                        Files.move(victim, tombstone);
                    }
                    stagedToDelete.add(tombstone);
                } catch (IOException ignored) {
                }
            }
        } finally {
            namespaceLock.writeLock().unlock();
        }

        for (Path tombstone : stagedToDelete) {
            if (deleteDirectoryTreeQuietly(tombstone)) {
                reapedDirs++;
            }
        }
        return reapedDirs;
    }

    private static String identityFamilyDirPrefix(CdnIdentity id) {
        String sample = id.localStorageDirectoryName();
        int lastUnderscore = sample.lastIndexOf('_');
        return lastUnderscore > 0 ? sample.substring(0, lastUnderscore + 1) : "mctg_";
    }

    private static boolean isMatchingIdentitySiblingName(String name, String familyPrefix) {
        if (!name.startsWith(familyPrefix) || name.length() != familyPrefix.length() + 24) {
            return false;
        }
        for (int i = familyPrefix.length(); i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean deleteDirectoryTreeQuietly(Path root) {
        if (!Files.exists(root)) {
            return false;
        }
        try (var walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private void touchActiveIdentityDirLocked() {
        if (activeIdentity == null || activeDir.equals(baseRootDir)) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            long monotonic = IDENTITY_TOUCH_SEQ.updateAndGet(prev -> Math.max(now, prev + 1L));
            Files.setLastModifiedTime(activeDir, FileTime.fromMillis(monotonic));
        } catch (IOException ignored) {
        }
    }

    /** Atomically writes {@code index.bin} and truncates {@code commit.log} if modified since the last save. */
    public void saveIndexIfDirty() {
        if (!indexDirty.get()) {
            return;
        }
        namespaceLock.writeLock().lock();
        try {
            if (!indexDirty.compareAndSet(true, false)) {
                return;
            }
            V22StorePersistence.writeIndexAndTruncateLogLocked(this);
        } catch (IOException e) {
            indexDirty.set(true);
            LSSLogger.warn("[vss-mctg] Failed writing index.bin: " + e.getMessage());
        } finally {
            namespaceLock.writeLock().unlock();
        }
    }

    /**
     * Resets only the currently active directory and bumps {@code epoch} (for standalone non-identity
     * test resets). Production policy rotations MUST use {@link #switchIdentity(CdnIdentity)} so
     * previous identity directories are preserved untouched on disk.
     */
    public void clearAndBumpEpoch() throws IOException {
        namespaceLock.writeLock().lock();
        try {
            V22StorePersistence.closeCommitLogLocked(this);
            epoch.incrementAndGet();
            regions.clear();
            createdParentDirs.clear();
            graceExpirations.clear();
            queuedGraceKeys.clear();
            graceQueue.clear();
            staleReplayColumns.clear();
            lastWrittenIndexChecksum = 0L;
            indexDirty.set(false);
            if (Files.isDirectory(activeDir)) {
                try (var walk = Files.walk(activeDir)) {
                    List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                    for (Path p : paths) {
                        if (!p.equals(activeDir)) {
                            Files.deleteIfExists(p);
                        }
                    }
                }
            }
            Files.createDirectories(activeDir);
            V22StorePersistence.openCommitLogLocked(this);
        } finally {
            namespaceLock.writeLock().unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        namespaceLock.writeLock().lock();
        try {
            touchActiveIdentityDirLocked();
            try {
                V22StorePersistence.writeCleanShutdownLocked(this);
            } catch (IOException e) {
                LSSLogger.warn("[vss-mctg] Failed writing index.bin/clean-shutdown marker on close: " + e.getMessage());
                V22StorePersistence.closeCommitLogLocked(this);
            }
        } finally {
            namespaceLock.writeLock().unlock();
        }
    }

    public Path baseFilePath(String normDimKey, int rx16, int rz16, long hash64) {
        return activeDir.resolve(normDimKey)
                .resolve("r." + rx16 + "." + rz16 + "." + Xxh3Hash64.toHex16(hash64) + ".v22r");
    }

    public Path deltaFilePath(String normDimKey, int chunkX, int chunkZ, long hash64) {
        return activeDir.resolve(normDimKey)
                .resolve("c." + chunkX + "." + chunkZ + "." + Xxh3Hash64.toHex16(hash64) + ".v22c");
    }

    boolean isCurrentlyActiveNormalized(byte kind, String normDim, int x, int z, long hash64) {
        if (kind == V22Codec.KIND_BASE) {
            RegionEntry e = regions.get(new RegionKey(normDim, x, z));
            return e != null && e.baseHash64 == hash64;
        }
        if (kind == V22Codec.KIND_DELTA) {
            int rx = CdnUrlSchema.chunkToBaseCoord(x);
            int rz = CdnUrlSchema.chunkToBaseCoord(z);
            RegionEntry e = regions.get(new RegionKey(normDim, rx, rz));
            if (e == null) return false;
            Long cur = e.activeDeltas.get(CdnUrlSchema.localChunkIndex(x, z));
            return cur != null && cur == hash64;
        }
        return false;
    }

    void scheduleGraceRetirement(BlobKey key) {
        if (gracePeriodNanos <= 0L) {
            if (!isCurrentlyActiveNormalized(key.kind(), key.dimKey(), key.x(), key.z(), key.hash64())) {
                Path p = (key.kind() == V22Codec.KIND_BASE)
                        ? baseFilePath(key.dimKey(), key.x(), key.z(), key.hash64())
                        : deltaFilePath(key.dimKey(), key.x(), key.z(), key.hash64());
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            }
            return;
        }
        long exp = nanoClock.getAsLong() + gracePeriodNanos;
        graceExpirations.merge(key, exp, (oldExp, newExp) -> (newExp - oldExp) > 0L ? newExp : oldExp);
        if (queuedGraceKeys.add(key)) {
            graceQueue.offer(new GraceTicket(key, exp, nanoClock));
        }
    }

    private void writeNewBlobAtomically(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            if (createdParentDirs.size() >= MAX_CACHED_PARENT_DIRS) {
                createdParentDirs.clear();
            }
            if (createdParentDirs.add(parent)) {
                Files.createDirectories(parent);
            }
        }
        Path tmp = target.resolveSibling(
                target.getFileName().toString() + "." + Thread.currentThread().threadId() + ".tmp");
        try {
            Files.write(tmp, bytes);
        } catch (NoSuchFileException missingDir) {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(tmp, bytes);
        }
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
