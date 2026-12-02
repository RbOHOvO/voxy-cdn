package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * <b>v22 Chain [Stage 2&rarr;4 Handoff — Beat Stage Buffer]</b>: Package-private staging collaborator
 * between {@link V22PublishPipeline} commits/compactions and {@link V22ServerSyncHelper} 15s broadcasts.
 * <ul>
 *   <li><b>Lock-Order DAG</b>: owns leaf monitor {@code beatLock}; inside {@code beatLock} performs only
 *       lock-free volatile/CHM reads on {@link V22RegionStore} ({@code currentEpoch}, {@code getBaseHash},
 *       {@code getActiveDeltaHash}), and {@link V22PublishPipeline#flushReadyBeat()} invokes listeners outside {@code beatLock}.</li>
 *   <li><b>Invariants</b>: {@code expectedEpoch == store.currentEpoch()}; staged merges publish iff
 *       {@code newBaseHash64 == store.getBaseHash} (ABA-guarded), maintaining an exact 32-byte ({@code long[4]},
 *       256-bit) per-Region historical Delta slot bitmap across arbitrary beat intervals without 30s aging gaps,
 *       and coalescing multi-update / cold-Base revocations under {@code oldBaseHash64 == 0L}.</li>
 * </ul>
 */
final class V22BeatStageBuffer {
    /** Conservative wire byte ceiling per {@link BridgeControlWire.Beat15sUpdate} slice (&lt; 256 KiB cap). */
    static final int MAX_BEAT_SLICE_WIRE_BYTES = 192 * 1024;
    private static final int DELTA_ITEM_WIRE_BYTES = 16;

    record FlushedBeat(
            List<BridgeControlWire.Beat15sUpdate> updates,
            List<V22RegionStore.RegionKey> toCompact
    ) {}

    private final V22RegionStore store;
    private final Object beatLock = new Object();
    private final Map<String, LinkedHashMap<Long, Long>> readyDeltasByDim = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<Long, BridgeControlWire.BaseMergeItem>> readyMergesByDim =
            new LinkedHashMap<>();
    private final Set<V22RegionStore.RegionKey> compactionCandidates = new LinkedHashSet<>();
    private final Set<V22RegionStore.RegionKey> nonFastForwardMerges = new HashSet<>();
    /**
     * Exact 256-bit ({@code long[4]} = 32 bytes/Region) historical Delta slot bitmap tracking all
     * Delta slots (0..255) broadcast or compacted since the last full-revocation ({@code oldBaseHash64 == 0L})
     * Base merge for that region — eliminating any 2-beat (30s) window assumption!
     */
    private final Map<V22RegionStore.RegionKey, long[]> historicalDeltaBitmaps = new HashMap<>();
    /** Synthetic test-only coordinates staged via {@link #recordReadyDeltaForTest} when store has no RegionEntry. */
    private Map<String, Set<Long>> syntheticTestDeltasByDim;

    V22BeatStageBuffer(V22RegionStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    void clearAll() {
        synchronized (beatLock) {
            readyDeltasByDim.clear();
            readyMergesByDim.clear();
            compactionCandidates.clear();
            nonFastForwardMerges.clear();
            historicalDeltaBitmaps.clear();
            syntheticTestDeltasByDim = null;
        }
    }

    void stageCommittedDelta(
            long expectedEpoch,
            String normDim,
            int chunkX,
            int chunkZ,
            int rx16,
            int rz16,
            boolean hitCompactionThreshold) {
        synchronized (beatLock) {
            if (store.currentEpoch() == expectedEpoch) {
                LinkedHashMap<Long, Long> dMap = syncSlotWithStoreLocked(
                        normDim, readyDeltasByDim.get(normDim), chunkX, chunkZ);
                if (dMap != null && dMap.isEmpty()) {
                    readyDeltasByDim.remove(normDim);
                }
                if (hitCompactionThreshold) {
                    // Defer compaction until flushReadyBeat() broadcasts Beat N's Deltas first!
                    compactionCandidates.add(new V22RegionStore.RegionKey(normDim, rx16, rz16));
                }
            }
        }
    }

    void stageColdBaseBatch(
            long expectedEpoch,
            String normDim,
            BridgeControlWire.BaseMergeItem batchItem,
            List<BridgeControlWire.DeltaItem> retainedActiveDeltas) {
        synchronized (beatLock) {
            if (store.currentEpoch() == expectedEpoch) {
                stageBaseMergeIfCurrentLocked(normDim, batchItem, true);
                stageRetainedActiveDeltasLocked(normDim, retainedActiveDeltas);
            }
        }
    }

    void stageCompactedBase(
            long expectedEpoch,
            String normDim,
            V22BaseCompactor.CompactionOutcome outcome) {
        synchronized (beatLock) {
            if (store.currentEpoch() == expectedEpoch) {
                if (outcome.mergeItem() != null) {
                    V22RegionStore.RegionKey rk = new V22RegionStore.RegionKey(
                            normDim, outcome.mergeItem().regionX(), outcome.mergeItem().regionZ());
                    for (short rawIdx : outcome.mergeItem().absorbedIndices()) {
                        markHistoricalSlotLocked(rk, rawIdx & 0xFF);
                    }
                }
                reconcileAbsorbedSlotsInReadyDeltasLocked(normDim, outcome.mergeItem(), outcome.removedDeltas());
                stageBaseMergeIfCurrentLocked(normDim, outcome.mergeItem(), false);
                stageRetainedActiveDeltasLocked(normDim, outcome.retainedActiveDeltas());
            }
        }
    }

    void addCompactionCandidate(V22RegionStore.RegionKey rk) {
        synchronized (beatLock) {
            compactionCandidates.add(rk);
        }
    }

    void addCompactionCandidateIfEpochMatches(long expectedEpoch, boolean pipelineClosed, V22RegionStore.RegionKey rk) {
        synchronized (beatLock) {
            if (!pipelineClosed && store.currentEpoch() == expectedEpoch) {
                compactionCandidates.add(rk);
            }
        }
    }

    FlushedBeat flushAndNotify(Consumer<BridgeControlWire.Beat15sUpdate> listener) {
        final Map<String, LinkedHashMap<Long, Long>> swappedDeltas;
        final Map<String, LinkedHashMap<Long, BridgeControlWire.BaseMergeItem>> swappedMerges;
        final List<V22RegionStore.RegionKey> toCompact;

        synchronized (beatLock) {
            if (readyDeltasByDim.isEmpty() && readyMergesByDim.isEmpty() && compactionCandidates.isEmpty()) {
                return new FlushedBeat(List.of(), List.of());
            }
            if (!nonFastForwardMerges.isEmpty()) {
                for (V22RegionStore.RegionKey rk : nonFastForwardMerges) {
                    LinkedHashMap<Long, BridgeControlWire.BaseMergeItem> mMap = readyMergesByDim.get(rk.dimKey());
                    if (mMap == null) continue;
                    long packedReg = CdnUrlSchema.packCoords(rk.regionX(), rk.regionZ());
                    BridgeControlWire.BaseMergeItem cur = mMap.get(packedReg);
                    if (cur != null) {
                        mMap.put(packedReg, augmentAndConsumeInactiveHistoricalSlotsLocked(rk, cur));
                    }
                }
                nonFastForwardMerges.clear();
            }
            swappedDeltas = reconcileReadyDeltasOnFlushLocked();
            readyDeltasByDim.clear();
            syntheticTestDeltasByDim = null;
            swappedMerges = new LinkedHashMap<>(readyMergesByDim);
            readyMergesByDim.clear();
            toCompact = compactionCandidates.isEmpty() ? List.of() : new ArrayList<>(compactionCandidates);
            compactionCandidates.clear();

            if (!swappedDeltas.isEmpty()) {
                recordBroadcastSlotsInBitmapsLocked(swappedDeltas);
            }
        }

        Set<String> dims = new LinkedHashSet<>();
        dims.addAll(swappedDeltas.keySet());
        dims.addAll(swappedMerges.keySet());

        List<BridgeControlWire.Beat15sUpdate> updates = new ArrayList<>(dims.size());
        for (String dim : dims) {
            LinkedHashMap<Long, Long> deltaMap = swappedDeltas.get(dim);
            LinkedHashMap<Long, BridgeControlWire.BaseMergeItem> mergeMap = swappedMerges.get(dim);
            boolean hasDeltas = deltaMap != null && !deltaMap.isEmpty();
            boolean hasMerges = mergeMap != null && !mergeMap.isEmpty();
            if (!hasDeltas && !hasMerges) {
                continue;
            }

            List<BridgeControlWire.BaseMergeItem> merges = hasMerges
                    ? new ArrayList<>(mergeMap.values())
                    : List.of();

            List<BridgeControlWire.DeltaItem> deltas;
            if (!hasDeltas) {
                deltas = List.of();
            } else {
                deltas = new ArrayList<>(deltaMap.size());
                for (var e : deltaMap.entrySet()) {
                    deltas.add(new BridgeControlWire.DeltaItem(
                            CdnUrlSchema.unpackX(e.getKey()), CdnUrlSchema.unpackZ(e.getKey()), e.getValue()));
                }
            }

            List<BridgeControlWire.Beat15sUpdate> slices = sliceBeatUpdates(dim, deltas, merges);
            for (BridgeControlWire.Beat15sUpdate slice : slices) {
                updates.add(slice);
                if (listener != null) {
                    try {
                        listener.accept(slice);
                    } catch (Throwable t) {
                        LSSLogger.warn("[vss-mctg] Beat listener error: " + t.getMessage());
                    }
                }
            }
        }
        return new FlushedBeat(updates, toCompact);
    }

    private void markHistoricalSlotLocked(V22RegionStore.RegionKey rk, int localIdx) {
        if (localIdx < 0 || localIdx >= V22Codec.COLUMNS_PER_BASE) {
            return;
        }
        long[] bmp = historicalDeltaBitmaps.computeIfAbsent(rk, ignored -> new long[4]);
        bmp[localIdx >>> 6] |= (1L << (localIdx & 63));
    }

    private void recordBroadcastSlotsInBitmapsLocked(Map<String, LinkedHashMap<Long, Long>> swappedDeltas) {
        for (Map.Entry<String, LinkedHashMap<Long, Long>> dimEntry : swappedDeltas.entrySet()) {
            String dim = dimEntry.getKey();
            for (Long packedChunk : dimEntry.getValue().keySet()) {
                int cx = CdnUrlSchema.unpackX(packedChunk);
                int cz = CdnUrlSchema.unpackZ(packedChunk);
                int rx = CdnUrlSchema.chunkToBaseCoord(cx);
                int rz = CdnUrlSchema.chunkToBaseCoord(cz);
                int localIdx = CdnUrlSchema.localChunkIndex(cx, cz);
                markHistoricalSlotLocked(new V22RegionStore.RegionKey(dim, rx, rz), localIdx);
            }
        }
    }

    private Map<String, LinkedHashMap<Long, Long>> reconcileReadyDeltasOnFlushLocked() {
        if (readyDeltasByDim.isEmpty()) {
            return Map.of();
        }
        Map<String, LinkedHashMap<Long, Long>> out = new LinkedHashMap<>(readyDeltasByDim.size());
        for (Map.Entry<String, LinkedHashMap<Long, Long>> dimEntry : readyDeltasByDim.entrySet()) {
            String dim = dimEntry.getValue() == null ? null : dimEntry.getKey();
            LinkedHashMap<Long, Long> raw = dimEntry.getValue();
            if (dim == null || raw.isEmpty()) {
                continue;
            }
            Set<Long> synthetic = syntheticTestDeltasByDim == null ? null : syntheticTestDeltasByDim.get(dim);
            LinkedHashMap<Long, Long> verified = new LinkedHashMap<>(raw.size());
            for (Map.Entry<Long, Long> e : raw.entrySet()) {
                long packed = e.getKey();
                int cx = CdnUrlSchema.unpackX(packed);
                int cz = CdnUrlSchema.unpackZ(packed);
                long activeHash = store.getActiveDeltaHash(dim, cx, cz);
                if (activeHash != 0L) {
                    verified.put(packed, activeHash);
                } else if (synthetic != null && synthetic.contains(packed)
                        && store.getRegion(dim, CdnUrlSchema.chunkToBaseCoord(cx), CdnUrlSchema.chunkToBaseCoord(cz)) == null) {
                    verified.put(packed, e.getValue());
                }
            }
            if (!verified.isEmpty()) {
                out.put(dim, verified);
            }
        }
        return out;
    }

    private void reconcileAbsorbedSlotsInReadyDeltasLocked(
            String normDim,
            BridgeControlWire.BaseMergeItem mergeItem,
            List<BridgeControlWire.DeltaItem> removedDeltas) {
        LinkedHashMap<Long, Long> dMap = readyDeltasByDim.get(normDim);
        if (mergeItem != null) {
            int rx = mergeItem.regionX();
            int rz = mergeItem.regionZ();
            for (short rawIdx : mergeItem.absorbedIndices()) {
                int localIdx = rawIdx & 0xFF;
                int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
                int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
                dMap = syncSlotWithStoreLocked(normDim, dMap, cx, cz);
            }
        }
        if (removedDeltas != null) {
            for (BridgeControlWire.DeltaItem rem : removedDeltas) {
                dMap = syncSlotWithStoreLocked(normDim, dMap, rem.chunkX(), rem.chunkZ());
            }
        }
        if (dMap != null && dMap.isEmpty()) {
            readyDeltasByDim.remove(normDim);
        }
    }

    private LinkedHashMap<Long, Long> syncSlotWithStoreLocked(
            String normDim, LinkedHashMap<Long, Long> dMap, int cx, int cz) {
        long packed = CdnUrlSchema.packCoords(cx, cz);
        long liveHash = store.getActiveDeltaHash(normDim, cx, cz);
        if (liveHash == 0L) {
            if (dMap != null) {
                dMap.remove(packed);
            }
            if (syntheticTestDeltasByDim != null) {
                Set<Long> syn = syntheticTestDeltasByDim.get(normDim);
                if (syn != null) {
                    syn.remove(packed);
                }
            }
            return dMap;
        }
        if (dMap == null) {
            dMap = new LinkedHashMap<>();
            readyDeltasByDim.put(normDim, dMap);
        }
        dMap.put(packed, liveHash);
        return dMap;
    }

    private void stageBaseMergeIfCurrentLocked(
            String normDim, BridgeControlWire.BaseMergeItem next, boolean coldDirectBase) {
        long liveBaseHash = store.getBaseHash(normDim, next.regionX(), next.regionZ());
        if (liveBaseHash == 0L || next.newBaseHash64() != liveBaseHash) {
            // Stale out-of-order Base notification: store already holds a newer Base — never clobber!
            return;
        }
        LinkedHashMap<Long, BridgeControlWire.BaseMergeItem> mMap = readyMergesByDim.get(normDim);
        if (mMap != null) {
            BridgeControlWire.BaseMergeItem prev = mMap.get(CdnUrlSchema.packCoords(next.regionX(), next.regionZ()));
            if (prev != null && prev.newBaseHash64() == liveBaseHash && prev.newBaseHash64() != next.oldBaseHash64()) {
                // Stale ABA Base notification arriving after a newer transition already landed on liveBaseHash
                return;
            }
        }
        mergeReadyItemLocked(normDim, next, coldDirectBase);
    }

    private void mergeReadyItemLocked(
            String normDim, BridgeControlWire.BaseMergeItem next, boolean coldDirectBase) {
        V22RegionStore.RegionKey rk = new V22RegionStore.RegionKey(normDim, next.regionX(), next.regionZ());
        for (short idx : next.absorbedIndices()) {
            markHistoricalSlotLocked(rk, idx & 0xFF);
        }
        LinkedHashMap<Long, BridgeControlWire.BaseMergeItem> mMap =
                readyMergesByDim.computeIfAbsent(normDim, ignored -> new LinkedHashMap<>());
        long packedReg = CdnUrlSchema.packCoords(next.regionX(), next.regionZ());
        BridgeControlWire.BaseMergeItem prev = mMap.get(packedReg);

        boolean isColdOrDirect = coldDirectBase || next.absorbedIndices().length == 0;
        if (prev == null && !isColdOrDirect) {
            // Single pure compaction in this beat: keep exact oldBaseHash64 & absorbedHashes64 for 0-byte fast-forward!
            mMap.put(packedReg, next);
            return;
        }

        // Multiple Base updates in the same beat (e.g. 64-Delta compaction + cold Base batch) OR cold/direct Base:
        // preserve ALL absorbed slots from prev & next PLUS any inactive slots from the 256-bit historical bitmap,
        // force oldBaseHash64 = 0L, and mark REVOKED_SLOT_SENTINEL_HASH so clients revoke stale deltas & fetch Base!
        nonFastForwardMerges.add(rk);
        TreeMap<Integer, Long> revoked = new TreeMap<>();
        if (prev != null) {
            for (short idx : prev.absorbedIndices()) {
                revoked.put(idx & 0xFF, BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH);
            }
        }
        for (short idx : next.absorbedIndices()) {
            revoked.put(idx & 0xFF, BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH);
        }
        collectInactiveHistoricalSlotsLocked(rk, revoked, false);
        mMap.put(packedReg, buildRevocationMergeItem(next.regionX(), next.regionZ(), next.newBaseHash64(), revoked));
    }

    private BridgeControlWire.BaseMergeItem augmentAndConsumeInactiveHistoricalSlotsLocked(
            V22RegionStore.RegionKey rk, BridgeControlWire.BaseMergeItem cur) {
        TreeMap<Integer, Long> revoked = new TreeMap<>();
        for (short idx : cur.absorbedIndices()) {
            int localIdx = idx & 0xFF;
            revoked.put(localIdx, BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH);
        }
        collectInactiveHistoricalSlotsLocked(rk, revoked, true);
        // Also clear any explicitly revoked inactive slots from the bitmap now that oldBaseHash64 == 0L is flushing
        long[] bmp = historicalDeltaBitmaps.get(rk);
        if (bmp != null) {
            for (int localIdx : revoked.keySet()) {
                int cx = CdnUrlSchema.chunkXFromBase(rk.regionX(), localIdx);
                int cz = CdnUrlSchema.chunkZFromBase(rk.regionZ(), localIdx);
                if (store.getActiveDeltaHash(rk.dimKey(), cx, cz) == 0L) {
                    bmp[localIdx >>> 6] &= ~(1L << (localIdx & 63));
                }
            }
            if ((bmp[0] | bmp[1] | bmp[2] | bmp[3]) == 0L) {
                historicalDeltaBitmaps.remove(rk);
            }
        }
        return buildRevocationMergeItem(cur.regionX(), cur.regionZ(), cur.newBaseHash64(), revoked);
    }

    private void collectInactiveHistoricalSlotsLocked(
            V22RegionStore.RegionKey rk,
            TreeMap<Integer, Long> targetRevocations,
            boolean consumeInactiveBits) {
        long[] bmp = historicalDeltaBitmaps.get(rk);
        if (bmp == null) {
            return;
        }
        for (int word = 0; word < 4; word++) {
            long bits = bmp[word];
            while (bits != 0L) {
                int bitPos = Long.numberOfTrailingZeros(bits);
                long mask = 1L << bitPos;
                bits &= ~mask;
                int localIdx = (word << 6) | bitPos;
                int cx = CdnUrlSchema.chunkXFromBase(rk.regionX(), localIdx);
                int cz = CdnUrlSchema.chunkZFromBase(rk.regionZ(), localIdx);
                if (store.getActiveDeltaHash(rk.dimKey(), cx, cz) == 0L) {
                    targetRevocations.put(localIdx, BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH);
                    if (consumeInactiveBits) {
                        bmp[word] &= ~mask;
                    }
                }
            }
        }
        if (consumeInactiveBits && (bmp[0] | bmp[1] | bmp[2] | bmp[3]) == 0L) {
            historicalDeltaBitmaps.remove(rk);
        }
    }

    private static BridgeControlWire.BaseMergeItem buildRevocationMergeItem(
            int rx16, int rz16, long newBaseHash64, TreeMap<Integer, Long> revoked) {
        if (revoked.isEmpty()) {
            return new BridgeControlWire.BaseMergeItem(rx16, rz16, 0L, newBaseHash64, new short[0], new long[0]);
        }
        short[] outIdx = new short[revoked.size()];
        long[] outHashes = new long[revoked.size()];
        int k = 0;
        for (var e : revoked.entrySet()) {
            outIdx[k] = e.getKey().shortValue();
            outHashes[k] = e.getValue();
            k++;
        }
        return new BridgeControlWire.BaseMergeItem(rx16, rz16, 0L, newBaseHash64, outIdx, outHashes);
    }

    private void stageRetainedActiveDeltasLocked(
            String normDim, List<BridgeControlWire.DeltaItem> retainedActiveDeltas) {
        if (retainedActiveDeltas == null || retainedActiveDeltas.isEmpty()) {
            return;
        }
        LinkedHashMap<Long, Long> dMap = readyDeltasByDim.get(normDim);
        for (BridgeControlWire.DeltaItem retained : retainedActiveDeltas) {
            dMap = syncSlotWithStoreLocked(normDim, dMap, retained.chunkX(), retained.chunkZ());
        }
        if (dMap != null && dMap.isEmpty()) {
            readyDeltasByDim.remove(normDim);
        }
    }

    static List<BridgeControlWire.Beat15sUpdate> sliceBeatUpdates(
            String dim,
            List<BridgeControlWire.DeltaItem> allDeltas,
            List<BridgeControlWire.BaseMergeItem> allMerges) {
        if (allDeltas.isEmpty() && allMerges.isEmpty()) {
            return List.of();
        }
        int baseHeaderBytes = 64 + dim.length() * 3;
        List<BridgeControlWire.Beat15sUpdate> out = new ArrayList<>();

        int mIdx = 0;
        int dIdx = 0;
        while (mIdx < allMerges.size() || dIdx < allDeltas.size()) {
            int usedBytes = baseHeaderBytes;
            List<BridgeControlWire.BaseMergeItem> sliceMerges = List.of();
            if (mIdx < allMerges.size()) {
                sliceMerges = new ArrayList<>();
                while (mIdx < allMerges.size() && sliceMerges.size() < BridgeControlWire.MAX_MERGES_PER_BEAT) {
                    BridgeControlWire.BaseMergeItem m = allMerges.get(mIdx);
                    int mBytes = 32 + m.absorbedIndices().length * 10;
                    if (!sliceMerges.isEmpty() && usedBytes + mBytes > MAX_BEAT_SLICE_WIRE_BYTES) {
                        break;
                    }
                    sliceMerges.add(m);
                    usedBytes += mBytes;
                    mIdx++;
                }
            }

            List<BridgeControlWire.DeltaItem> sliceDeltas = List.of();
            if (mIdx >= allMerges.size() && dIdx < allDeltas.size()) {
                int remainingBudget = MAX_BEAT_SLICE_WIRE_BYTES - usedBytes;
                int maxDeltasByBytes = remainingBudget / DELTA_ITEM_WIRE_BYTES;
                if (maxDeltasByBytes > 0 || sliceMerges.isEmpty()) {
                    int take = Math.min(
                            allDeltas.size() - dIdx,
                            Math.min(BridgeControlWire.MAX_DELTAS_PER_BEAT, Math.max(1, maxDeltasByBytes)));
                    sliceDeltas = new ArrayList<>(allDeltas.subList(dIdx, dIdx + take));
                    dIdx += take;
                }
            }

            out.add(new BridgeControlWire.Beat15sUpdate(dim, sliceDeltas, sliceMerges));
        }
        return out;
    }

    long[] historicalDeltaBitmapForTest(String dimKey, int rx16, int rz16) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        synchronized (beatLock) {
            long[] bmp = historicalDeltaBitmaps.get(new V22RegionStore.RegionKey(normDim, rx16, rz16));
            return bmp == null ? new long[4] : bmp.clone();
        }
    }

    void recordReadyDeltaForTest(String dimKey, int chunkX, int chunkZ, long hash64) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        long packed = CdnUrlSchema.packCoords(chunkX, chunkZ);
        int rx = CdnUrlSchema.chunkToBaseCoord(chunkX);
        int rz = CdnUrlSchema.chunkToBaseCoord(chunkZ);
        synchronized (beatLock) {
            readyDeltasByDim.computeIfAbsent(normDim, ignored -> new LinkedHashMap<>())
                    .put(packed, hash64);
            if (store.getRegion(normDim, rx, rz) == null) {
                if (syntheticTestDeltasByDim == null) {
                    syntheticTestDeltasByDim = new HashMap<>();
                }
                syntheticTestDeltasByDim.computeIfAbsent(normDim, ignored -> new HashSet<>()).add(packed);
            }
        }
    }

    void recordReadyMergeForTest(String dimKey, BridgeControlWire.BaseMergeItem merge) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        synchronized (beatLock) {
            mergeReadyItemLocked(normDim, merge, false);
        }
    }

    void stageBaseMergeForTest(String dimKey, BridgeControlWire.BaseMergeItem merge) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        synchronized (beatLock) {
            stageBaseMergeIfCurrentLocked(normDim, merge, false);
        }
    }

    void stageRetainedActiveDeltasForTest(String dimKey, List<BridgeControlWire.DeltaItem> retainedActiveDeltas) {
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        synchronized (beatLock) {
            stageRetainedActiveDeltasLocked(normDim, retainedActiveDeltas);
        }
    }

    int compactionCandidateCountForTest() {
        synchronized (beatLock) {
            return compactionCandidates.size();
        }
    }
}
