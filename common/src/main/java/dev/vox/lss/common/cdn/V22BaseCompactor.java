package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.wire.IdentityDictionary;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Count-triggered v22 Base compactor: folds an optional existing {@code .v22r} 16×16 Base plus
 * active {@code .v22c} 1×1 Deltas into a new {@code .v22r} Base whenever
 * {@code activeDeltas.size() >= compactDeltaThreshold} (default {@code 64}).
 *
 * <p>Key invariants:
 * <ul>
 *   <li><b>Zero voxel-unpacking compaction</b>: merges up to 256 columns into a fresh shared
 *       {@link IdentityDictionary} via {@link V22Codec#remapSectionDictionary} in {@code O(paletteSize)}
 *       without unpacking any 4096-entry {@code long[]} bit arrays;</li>
 *   <li><b>Lossless concurrent edits &amp; zero client rollback</b>: removes ONLY
 *       {@code (localIdx, absorbedHash)} pairs still matching the compaction snapshot and reports
 *       both {@code removedDeltas} and {@code retainedActiveDeltas};</li>
 *   <li><b>Exponential failure backoff (30s → 60s → 300s)</b>: distinguishes compaction failure
 *       from below-threshold/concurrent-abort so broken regions never spin-loop background workers.</li>
 * </ul>
 */
public final class V22BaseCompactor {
    private static final long BACKOFF_1_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long BACKOFF_2_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final long BACKOFF_MAX_NANOS = TimeUnit.SECONDS.toNanos(300);

    public enum CompactionStatus {
        COMPACTED,
        BELOW_THRESHOLD_OR_BUSY,
        CONCURRENT_ABORT,
        FAILED
    }

    public record CompactionOutcome(
            CompactionStatus status,
            BridgeControlWire.BaseMergeItem mergeItem,
            List<BridgeControlWire.DeltaItem> retainedActiveDeltas,
            List<BridgeControlWire.DeltaItem> removedDeltas
    ) {
        static final CompactionOutcome SKIPPED =
                new CompactionOutcome(CompactionStatus.BELOW_THRESHOLD_OR_BUSY, null, List.of(), List.of());
        static final CompactionOutcome ABORTED =
                new CompactionOutcome(CompactionStatus.CONCURRENT_ABORT, null, List.of(), List.of());
        static final CompactionOutcome FAILED =
                new CompactionOutcome(CompactionStatus.FAILED, null, List.of(), List.of());
    }

    private record BackoffEntry(int failures, long retryAfterNanos) {}

    private final V22RegionStore store;
    private final int compactDeltaThreshold;
    private final int zstdLevel;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<V22RegionStore.RegionKey, BackoffEntry> failureBackoffs = new ConcurrentHashMap<>();

    public V22BaseCompactor(V22RegionStore store, int compactDeltaThreshold, int zstdLevel) {
        this(store, compactDeltaThreshold, zstdLevel, System::nanoTime);
    }

    public V22BaseCompactor(
            V22RegionStore store,
            int compactDeltaThreshold,
            int zstdLevel,
            LongSupplier nanoClock) {
        this.store = Objects.requireNonNull(store, "store");
        this.compactDeltaThreshold = Math.max(1, compactDeltaThreshold);
        this.zstdLevel = Math.clamp(zstdLevel, 1, 9);
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    public int compactDeltaThreshold() {
        return compactDeltaThreshold;
    }

    public void clearBackoffs() {
        failureBackoffs.clear();
    }

    public boolean shouldCompact(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        V22RegionStore.RegionEntry entry = store.getRegion(normDim, rx16, rz16);
        if (entry == null || entry.activeDeltas.size() < compactDeltaThreshold || entry.compacting.get()) {
            return false;
        }
        BackoffEntry bo = failureBackoffs.get(new V22RegionStore.RegionKey(normDim, rx16, rz16));
        return bo == null || (nanoClock.getAsLong() - bo.retryAfterNanos()) >= 0L;
    }

    /**
     * Returns {@code true} if {@code (dimKey, rx16, rz16)} still meets {@code compactDeltaThreshold}
     * and is currently either running compaction or waiting out a failure backoff window.
     */
    boolean isCoolingDownOrBusy(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        V22RegionStore.RegionEntry entry = store.getRegion(normDim, rx16, rz16);
        if (entry == null || entry.activeDeltas.size() < compactDeltaThreshold) {
            return false;
        }
        if (entry.compacting.get()) {
            return true;
        }
        BackoffEntry bo = failureBackoffs.get(new V22RegionStore.RegionKey(normDim, rx16, rz16));
        return bo != null && (nanoClock.getAsLong() - bo.retryAfterNanos()) < 0L;
    }

    /**
     * Compacts {@code (dimKey, rx16, rz16)} if eligible and not in failure backoff, returning a
     * typed {@link CompactionOutcome}.
     */
    public CompactionOutcome compactRegion(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        V22RegionStore.RegionKey rk = new V22RegionStore.RegionKey(normDim, rx16, rz16);
        BackoffEntry bo = failureBackoffs.get(rk);
        if (bo != null && (nanoClock.getAsLong() - bo.retryAfterNanos()) < 0L) {
            return CompactionOutcome.SKIPPED;
        }

        V22RegionStore.RegionEntry entry = store.getRegion(normDim, rx16, rz16);
        if (entry == null || entry.activeDeltas.size() < compactDeltaThreshold) {
            return CompactionOutcome.SKIPPED;
        }
        if (!entry.compacting.compareAndSet(false, true)) {
            return CompactionOutcome.SKIPPED;
        }
        try {
            synchronized (entry.mergeLock) {
                long capturedEpoch = store.currentEpoch();
                long oldBaseHash;
                long[] mergedColHashes;
                Map<Integer, Long> snapshotDeltas;
                synchronized (entry.lock) {
                    if (entry.activeDeltas.size() < compactDeltaThreshold) {
                        return CompactionOutcome.SKIPPED;
                    }
                    oldBaseHash = entry.baseHash64;
                    mergedColHashes = entry.baseColHashes64.clone();
                    snapshotDeltas = new TreeMap<>(entry.activeDeltas);
                }

                V22Codec.BasePayload existingBase = null;
                if (oldBaseHash != 0L) {
                    byte[] baseBytes = store.readBlobBytes(V22Codec.KIND_BASE, normDim, rx16, rz16, oldBaseHash);
                    if (baseBytes == null) {
                        LSSLogger.warn("[vss-mctg] Compaction failed for " + normDim + " r(" + rx16 + "," + rz16
                                + "): missing old Base " + Xxh3Hash64.toHex16(oldBaseHash));
                        recordFailureBackoff(rk);
                        return CompactionOutcome.FAILED;
                    }
                    existingBase = V22Codec.decodeBase(baseBytes, oldBaseHash);
                    boolean missingAnyOldHash = false;
                    for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                        if (existingBase.isColumnPresent(idx)
                                && !snapshotDeltas.containsKey(idx)
                                && mergedColHashes[idx] == 0L) {
                            missingAnyOldHash = true;
                            break;
                        }
                    }
                    if (missingAnyOldHash) {
                        long[] derivedOld = V22Codec.deriveBaseColumnHashes(existingBase);
                        for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                            if (mergedColHashes[idx] == 0L && derivedOld[idx] != 0L) {
                                mergedColHashes[idx] = derivedOld[idx];
                            }
                        }
                    }
                }

                Map<Integer, V22Codec.ColumnPayload> decodedDeltas = new TreeMap<>();
                Map<Integer, Long> verifiedAbsorbed = new TreeMap<>();
                for (Map.Entry<Integer, Long> de : snapshotDeltas.entrySet()) {
                    if (store.currentEpoch() != capturedEpoch) {
                        return CompactionOutcome.ABORTED;
                    }
                    int localIdx = de.getKey();
                    long dHash = de.getValue();
                    int cx = CdnUrlSchema.chunkXFromBase(rx16, localIdx);
                    int cz = CdnUrlSchema.chunkZFromBase(rz16, localIdx);
                    byte[] dBytes = store.readBlobBytes(V22Codec.KIND_DELTA, normDim, cx, cz, dHash);
                    if (dBytes == null) {
                        continue;
                    }
                    V22Codec.ColumnPayload col = V22Codec.decodeDelta(dBytes, dHash);
                    decodedDeltas.put(localIdx, col);
                    verifiedAbsorbed.put(localIdx, dHash);
                    mergedColHashes[localIdx] = dHash;
                }

                if (verifiedAbsorbed.isEmpty()) {
                    recordFailureBackoff(rk);
                    return CompactionOutcome.FAILED;
                }

                V22Codec.BasePayload mergedPayload = buildMergedBase(rx16, rz16, existingBase, decodedDeltas);
                V22Codec.EncodedBlob encodedBase = V22Codec.encodeBase(mergedPayload, zstdLevel);
                V22RegionStore.CompactionCommitOutcome committed = store.commitCompactedBase(
                        capturedEpoch,
                        normDim,
                        rx16,
                        rz16,
                        oldBaseHash,
                        encodedBase,
                        mergedPayload.presenceBitmap(),
                        verifiedAbsorbed,
                        mergedColHashes);
                if (committed == null) {
                    return CompactionOutcome.ABORTED;
                }
                failureBackoffs.remove(rk);
                return new CompactionOutcome(
                        CompactionStatus.COMPACTED,
                        committed.mergeItem(),
                        committed.retainedActiveDeltas(),
                        committed.removedDeltas());
            }
        } catch (IOException | RuntimeException e) {
            LSSLogger.warn("[vss-mctg] Compaction failed for " + normDim + " r(" + rx16 + "," + rz16
                    + ") (backing off): " + e.getMessage());
            recordFailureBackoff(rk);
            return CompactionOutcome.FAILED;
        } finally {
            entry.compacting.set(false);
        }
    }

    private void recordFailureBackoff(V22RegionStore.RegionKey rk) {
        long now = nanoClock.getAsLong();
        failureBackoffs.compute(rk, (k, prev) -> {
            int nextCount = prev == null ? 1 : prev.failures() + 1;
            long delay = switch (nextCount) {
                case 1 -> BACKOFF_1_NANOS;
                case 2 -> BACKOFF_2_NANOS;
                default -> BACKOFF_MAX_NANOS;
            };
            return new BackoffEntry(nextCount, now + delay);
        });
    }

    /** Pure in-memory merger building a compact shared-dictionary {@link V22Codec.BasePayload}. */
    public static V22Codec.BasePayload buildMergedBase(
            int rx16,
            int rz16,
            V22Codec.BasePayload existingBase,
            Map<Integer, V22Codec.ColumnPayload> overlayDeltas) {
        int minSy = existingBase != null ? existingBase.minSectionY() : Integer.MAX_VALUE;
        int maxSy = existingBase != null ? existingBase.maxSectionY() : Integer.MIN_VALUE;
        boolean hasSky = existingBase != null && existingBase.hasSkyLight();

        for (V22Codec.ColumnPayload col : overlayDeltas.values()) {
            minSy = Math.min(minSy, col.minSectionY());
            maxSy = Math.max(maxSy, col.maxSectionY());
            hasSky |= col.hasSkyLight();
        }
        if (minSy > maxSy) {
            minSy = -4;
            maxSy = 19;
        }

        IdentityDictionary sharedDict = new IdentityDictionary();
        long[] presence = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        V22Codec.BaseColumn[] outCols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];

        List<String> oldDict = existingBase != null ? existingBase.dictionary() : List.of();
        for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
            V22Codec.ColumnPayload delta = overlayDeltas.get(idx);
            if (delta != null) {
                presence[idx >>> 6] |= (1L << (idx & 63));
                if (delta.sections().isEmpty()) {
                    outCols[idx] = V22Codec.BaseColumn.ALL_AIR;
                } else {
                    List<V22Codec.EncodedSection> remapped = new ArrayList<>(delta.sections().size());
                    for (V22Codec.EncodedSection sec : delta.sections()) {
                        remapped.add(V22Codec.remapSectionDictionary(sec, delta.dictionary(), sharedDict));
                    }
                    outCols[idx] = new V22Codec.BaseColumn(remapped);
                }
            } else if (existingBase != null && existingBase.isColumnPresent(idx)) {
                presence[idx >>> 6] |= (1L << (idx & 63));
                V22Codec.BaseColumn prevCol = existingBase.columns()[idx];
                if (prevCol == null || prevCol.sections().isEmpty()) {
                    outCols[idx] = V22Codec.BaseColumn.ALL_AIR;
                } else {
                    List<V22Codec.EncodedSection> remapped = new ArrayList<>(prevCol.sections().size());
                    for (V22Codec.EncodedSection sec : prevCol.sections()) {
                        remapped.add(V22Codec.remapSectionDictionary(sec, oldDict, sharedDict));
                    }
                    outCols[idx] = new V22Codec.BaseColumn(remapped);
                }
            }
        }
        return new V22Codec.BasePayload(
                rx16, rz16, minSy, maxSy, hasSky, presence, sharedDict.entries(), outCols);
    }
}
