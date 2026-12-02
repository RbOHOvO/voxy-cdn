package dev.vox.lss.common.cdn;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * <b>v22 Chain [Stage 4/7 — Spatial Sync &amp; Beat Broadcast]</b>: Upstream {@link V22RegionStore} baselines &amp;
 * {@link V22BeatStageBuffer} slices &rarr; downstream NeoForge/Paper per-player control-channel senders.
 * <ul>
 *   <li><b>Lock-Order DAG</b>: stateless spatial helpers acquire no locks (O(1) lock-free {@link V22RegionStore} reads);
 *       {@link BeatBroadcastPlan} uses an isolated leaf {@code synchronized (this)} monitor solely for lazy slice caching.</li>
 *   <li><b>Invariants</b>: O(1) {@code sentBaseRegions} pre-filter &amp; Chebyshev window eviction; {@code mergeLimit = deltaLimit + 8}
 *       prevents edge-region fast-forward misses; {@code BaseMergeItem}s precede {@code DeltaItem}s within {@code 192 KiB} slices.</li>
 * </ul>
 */
public final class V22ServerSyncHelper {
    /** Default conservative wire budget per control packet slice (&lt; 256 KiB {@link BridgeControlWire#MAX_CONTROL_BYTES}). */
    public static final int DEFAULT_MAX_WIRE_SLICE_BYTES = 192 * 1024;
    private static final int REGION_HALF_SPAN_CHUNKS = 8;

    private V22ServerSyncHelper() {}

    /**
     * Evicts tracked {@code sentBaseRegions} entries whose 16×16 region center {@code (rx*16+8, rz*16+8)}
     * has drifted outside {@code desiredRadiusChunks + retentionMarginChunks} (Chebyshev distance).
     */
    public static void pruneOutOfWindowSentRegions(
            Set<Long> sentBaseRegions,
            int playerCx,
            int playerCz,
            int desiredRadiusChunks,
            int retentionMarginChunks) {
        if (sentBaseRegions == null || sentBaseRegions.isEmpty()) {
            return;
        }
        long keepRadius = (long) Math.max(0, desiredRadiusChunks) + Math.max(0, retentionMarginChunks);
        sentBaseRegions.removeIf(packed -> {
            int rx = CdnUrlSchema.unpackX(packed);
            int rz = CdnUrlSchema.unpackZ(packed);
            long centerCx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + REGION_HALF_SPAN_CHUNKS;
            long centerCz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + REGION_HALF_SPAN_CHUNKS;
            return Math.max(Math.abs(centerCx - playerCx), Math.abs(centerCz - playerCz)) > keepRadius;
        });
    }

    /**
     * Scans 16×16 region coordinates intersecting {@code [playerCx ± desiredRadiusChunks, playerCz ± desiredRadiusChunks]},
     * skipping any region already present in {@code sentBaseRegions} in O(1) before querying {@code store}.
     */
    public static List<BridgeControlWire.RegionSnap> collectUnsentBaselineRegions(
            V22RegionStore store,
            String dimKey,
            int playerCx,
            int playerCz,
            int desiredRadiusChunks,
            Set<Long> sentBaseRegions) {
        if (store == null || dimKey == null || sentBaseRegions == null || desiredRadiusChunks <= 0) {
            return List.of();
        }
        int minRx = CdnUrlSchema.chunkToBaseCoord(playerCx - desiredRadiusChunks);
        int maxRx = CdnUrlSchema.chunkToBaseCoord(playerCx + desiredRadiusChunks);
        int minRz = CdnUrlSchema.chunkToBaseCoord(playerCz - desiredRadiusChunks);
        int maxRz = CdnUrlSchema.chunkToBaseCoord(playerCz + desiredRadiusChunks);
        List<BridgeControlWire.RegionSnap> unsent = null;
        for (int rz = minRz; rz <= maxRz; rz++) {
            for (int rx = minRx; rx <= maxRx; rx++) {
                long packedReg = CdnUrlSchema.packCoords(rx, rz);
                if (sentBaseRegions.contains(packedReg)) {
                    continue;
                }
                BridgeControlWire.RegionSnap snap = store.snapshotRegion(dimKey, rx, rz);
                if (snap != null) {
                    sentBaseRegions.add(packedReg);
                    if (unsent == null) {
                        unsent = new ArrayList<>();
                    }
                    unsent.add(snap);
                }
            }
        }
        return unsent == null ? List.of() : unsent;
    }

    public static List<BridgeControlWire.RegionBaselineBatch> sliceBaselineBatches(
            String dimKey, List<BridgeControlWire.RegionSnap> snaps) {
        return sliceBaselineBatches(dimKey, snaps, DEFAULT_MAX_WIRE_SLICE_BYTES);
    }

    /**
     * Partitions {@code snaps} into bounded {@link BridgeControlWire.RegionBaselineBatch} messages
     * respecting both {@link BridgeControlWire#MAX_REGIONS_PER_BATCH} and {@code maxWireBytes}.
     */
    public static List<BridgeControlWire.RegionBaselineBatch> sliceBaselineBatches(
            String dimKey, List<BridgeControlWire.RegionSnap> snaps, int maxWireBytes) {
        if (dimKey == null || snaps == null || snaps.isEmpty()) {
            return List.of();
        }
        int budget = clampWireBudget(maxWireBytes);
        int overhead = 32 + dimKey.length();
        List<BridgeControlWire.RegionBaselineBatch> batches = new ArrayList<>();
        List<BridgeControlWire.RegionSnap> cur = new ArrayList<>();
        int curBytes = overhead;
        for (BridgeControlWire.RegionSnap snap : snaps) {
            int est = 20 + snap.deltaIndices().length * 10;
            if (!cur.isEmpty()
                    && (curBytes + est > budget || cur.size() >= BridgeControlWire.MAX_REGIONS_PER_BATCH)) {
                batches.add(new BridgeControlWire.RegionBaselineBatch(dimKey, cur));
                cur = new ArrayList<>();
                curBytes = overhead;
            }
            cur.add(snap);
            curBytes += est;
        }
        if (!cur.isEmpty()) {
            batches.add(new BridgeControlWire.RegionBaselineBatch(dimKey, cur));
        }
        return batches;
    }

    public static List<byte[]> encodeBaselineBatches(
            String dimKey, List<BridgeControlWire.RegionSnap> snaps) {
        return encodeBaselineBatches(dimKey, snaps, DEFAULT_MAX_WIRE_SLICE_BYTES);
    }

    public static List<byte[]> encodeBaselineBatches(
            String dimKey, List<BridgeControlWire.RegionSnap> snaps, int maxWireBytes) {
        List<BridgeControlWire.RegionBaselineBatch> batches = sliceBaselineBatches(dimKey, snaps, maxWireBytes);
        if (batches.isEmpty()) {
            return List.of();
        }
        List<byte[]> encoded = new ArrayList<>(batches.size());
        for (BridgeControlWire.RegionBaselineBatch b : batches) {
            encoded.add(BridgeControlWire.encode(b));
        }
        return encoded;
    }

    public static boolean isBeatDeltaInRange(
            int playerCx, int playerCz, int desiredRadiusChunks, int cullMarginChunks, int deltaCx, int deltaCz) {
        long limit = (long) Math.max(0, desiredRadiusChunks) + Math.max(0, cullMarginChunks);
        return Math.abs((long) deltaCx - playerCx) <= limit
                && Math.abs((long) deltaCz - playerCz) <= limit;
    }

    /**
     * Checks whether 16×16 Base region {@code (regionX, regionZ)} intersects the player's beat horizon
     * using {@code mergeLimit = deltaLimit + 8} so regions partially overlapping the horizon edge are included.
     */
    public static boolean isBeatMergeInRange(
            int playerCx, int playerCz, int desiredRadiusChunks, int cullMarginChunks, int regionX, int regionZ) {
        long mergeLimit = (long) Math.max(0, desiredRadiusChunks) + Math.max(0, cullMarginChunks) + REGION_HALF_SPAN_CHUNKS;
        long centerCx = ((long) regionX << CdnUrlSchema.BASE_REGION_SHIFT) + REGION_HALF_SPAN_CHUNKS;
        long centerCz = ((long) regionZ << CdnUrlSchema.BASE_REGION_SHIFT) + REGION_HALF_SPAN_CHUNKS;
        return Math.max(Math.abs(centerCx - playerCx), Math.abs(centerCz - playerCz)) <= mergeLimit;
    }

    public static List<BridgeControlWire.Beat15sUpdate> sliceBeatUpdates(
            String dimKey,
            List<BridgeControlWire.DeltaItem> deltas,
            List<BridgeControlWire.BaseMergeItem> merges) {
        return sliceBeatUpdates(dimKey, deltas, merges, DEFAULT_MAX_WIRE_SLICE_BYTES);
    }

    /**
     * Packs {@code BaseMergeItem}s first and {@code DeltaItem}s second into bounded
     * {@link BridgeControlWire.Beat15sUpdate} slices so multi-packet beats always deliver Base merges before Deltas.
     */
    public static List<BridgeControlWire.Beat15sUpdate> sliceBeatUpdates(
            String dimKey,
            List<BridgeControlWire.DeltaItem> deltas,
            List<BridgeControlWire.BaseMergeItem> merges,
            int maxWireBytes) {
        boolean hasDeltas = deltas != null && !deltas.isEmpty();
        boolean hasMerges = merges != null && !merges.isEmpty();
        if (dimKey == null || (!hasDeltas && !hasMerges)) {
            return List.of();
        }
        int budget = clampWireBudget(maxWireBytes);
        int overhead = 48 + dimKey.length();
        List<BridgeControlWire.Beat15sUpdate> slices = new ArrayList<>();
        int dSize = hasDeltas ? deltas.size() : 0;
        int mSize = hasMerges ? merges.size() : 0;
        int dIdx = 0;
        int mIdx = 0;

        while (mIdx < mSize || dIdx < dSize) {
            List<BridgeControlWire.BaseMergeItem> mBatch = new ArrayList<>();
            List<BridgeControlWire.DeltaItem> dBatch = new ArrayList<>();
            int est = overhead;

            while (mIdx < mSize && mBatch.size() < BridgeControlWire.MAX_MERGES_PER_BEAT) {
                BridgeControlWire.BaseMergeItem bm = merges.get(mIdx);
                int bmEst = 28 + bm.absorbedIndices().length * 10;
                if (!mBatch.isEmpty() && est + bmEst > budget) {
                    break;
                }
                mBatch.add(bm);
                est += bmEst;
                mIdx++;
            }
            while (dIdx < dSize && dBatch.size() < BridgeControlWire.MAX_DELTAS_PER_BEAT) {
                if ((!mBatch.isEmpty() || !dBatch.isEmpty()) && est + 18 > budget) {
                    break;
                }
                dBatch.add(deltas.get(dIdx++));
                est += 18;
            }
            slices.add(new BridgeControlWire.Beat15sUpdate(dimKey, dBatch, mBatch));
        }
        return slices;
    }

    public static List<byte[]> encodeBeatSlices(
            String dimKey,
            List<BridgeControlWire.DeltaItem> deltas,
            List<BridgeControlWire.BaseMergeItem> merges) {
        return encodeBeatSlices(dimKey, deltas, merges, DEFAULT_MAX_WIRE_SLICE_BYTES);
    }

    public static List<byte[]> encodeBeatSlices(
            String dimKey,
            List<BridgeControlWire.DeltaItem> deltas,
            List<BridgeControlWire.BaseMergeItem> merges,
            int maxWireBytes) {
        List<BridgeControlWire.Beat15sUpdate> slices = sliceBeatUpdates(dimKey, deltas, merges, maxWireBytes);
        if (slices.isEmpty()) {
            return List.of();
        }
        List<byte[]> encoded = new ArrayList<>(slices.size());
        for (BridgeControlWire.Beat15sUpdate pkt : slices) {
            encoded.add(BridgeControlWire.encode(pkt));
        }
        return List.copyOf(encoded);
    }

    public static List<BridgeControlWire.Beat15sUpdate> cullAndSliceBeat(
            BridgeControlWire.Beat15sUpdate beat,
            int playerCx,
            int playerCz,
            int desiredRadiusChunks,
            int cullMarginChunks) {
        return cullAndSliceBeat(beat, playerCx, playerCz, desiredRadiusChunks, cullMarginChunks, DEFAULT_MAX_WIRE_SLICE_BYTES);
    }

    public static List<BridgeControlWire.Beat15sUpdate> cullAndSliceBeat(
            BridgeControlWire.Beat15sUpdate beat,
            int playerCx,
            int playerCz,
            int desiredRadiusChunks,
            int cullMarginChunks,
            int maxWireBytes) {
        if (beat == null || desiredRadiusChunks <= 0) {
            return List.of();
        }
        List<BridgeControlWire.DeltaItem> visibleDeltas = null;
        for (BridgeControlWire.DeltaItem d : beat.deltas()) {
            if (isBeatDeltaInRange(playerCx, playerCz, desiredRadiusChunks, cullMarginChunks, d.chunkX(), d.chunkZ())) {
                if (visibleDeltas == null) visibleDeltas = new ArrayList<>();
                visibleDeltas.add(d);
            }
        }
        List<BridgeControlWire.BaseMergeItem> visibleMerges = null;
        for (BridgeControlWire.BaseMergeItem m : beat.merges()) {
            if (isBeatMergeInRange(playerCx, playerCz, desiredRadiusChunks, cullMarginChunks, m.regionX(), m.regionZ())) {
                if (visibleMerges == null) visibleMerges = new ArrayList<>();
                visibleMerges.add(m);
            }
        }
        if (visibleDeltas == null && visibleMerges == null) {
            return List.of();
        }
        return sliceBeatUpdates(
                beat.dimKey(),
                visibleDeltas == null ? List.of() : visibleDeltas,
                visibleMerges == null ? List.of() : visibleMerges,
                maxWireBytes);
    }

    private static int clampWireBudget(int maxWireBytes) {
        int hardCap = BridgeControlWire.MAX_CONTROL_BYTES - 1024;
        return maxWireBytes <= 0 ? DEFAULT_MAX_WIRE_SLICE_BYTES : Math.clamp(maxWireBytes, 1024, hardCap);
    }

    /**
     * Per-beat spatial bounding-box accelerator and lazy single-encode packet sharer:
     * <ul>
     *   <li>Disjoint players are skipped in {@code O(1)} with zero allocations;</li>
     *   <li>Players whose horizon fully encloses the beat bounding box share one lazily encoded
     *       immutable {@code List<byte[]>} instance ({@code 1/N} hub serialization cost);</li>
     *   <li>Boundary-overlapping players fall back to exact per-item culling ({@code mergeLimit = deltaLimit + 8}).</li>
     * </ul>
     */
    public static final class BeatBroadcastPlan {
        private final BridgeControlWire.Beat15sUpdate beat;
        private final int maxWireBytes;
        private final boolean hasDeltas;
        private final long dMinX, dMaxX, dMinZ, dMaxZ;
        private final boolean hasMerges;
        private final long mMinX, mMaxX, mMinZ, mMaxZ;
        private volatile List<byte[]> sharedFullPackets;

        public BeatBroadcastPlan(BridgeControlWire.Beat15sUpdate beat) {
            this(beat, DEFAULT_MAX_WIRE_SLICE_BYTES);
        }

        public BeatBroadcastPlan(BridgeControlWire.Beat15sUpdate beat, int maxWireBytes) {
            this.beat = Objects.requireNonNull(beat, "beat");
            this.maxWireBytes = clampWireBudget(maxWireBytes);

            List<BridgeControlWire.DeltaItem> deltas = beat.deltas();
            this.hasDeltas = deltas != null && !deltas.isEmpty();
            long dxMin = Long.MAX_VALUE, dxMax = Long.MIN_VALUE;
            long dzMin = Long.MAX_VALUE, dzMax = Long.MIN_VALUE;
            if (this.hasDeltas) {
                for (int i = 0, n = deltas.size(); i < n; i++) {
                    BridgeControlWire.DeltaItem d = deltas.get(i);
                    long cx = d.chunkX();
                    long cz = d.chunkZ();
                    if (cx < dxMin) dxMin = cx;
                    if (cx > dxMax) dxMax = cx;
                    if (cz < dzMin) dzMin = cz;
                    if (cz > dzMax) dzMax = cz;
                }
            }
            this.dMinX = dxMin;
            this.dMaxX = dxMax;
            this.dMinZ = dzMin;
            this.dMaxZ = dzMax;

            List<BridgeControlWire.BaseMergeItem> merges = beat.merges();
            this.hasMerges = merges != null && !merges.isEmpty();
            long mxMin = Long.MAX_VALUE, mxMax = Long.MIN_VALUE;
            long mzMin = Long.MAX_VALUE, mzMax = Long.MIN_VALUE;
            if (this.hasMerges) {
                for (int i = 0, n = merges.size(); i < n; i++) {
                    BridgeControlWire.BaseMergeItem m = merges.get(i);
                    long cCx = ((long) m.regionX() << CdnUrlSchema.BASE_REGION_SHIFT) + REGION_HALF_SPAN_CHUNKS;
                    long cCz = ((long) m.regionZ() << CdnUrlSchema.BASE_REGION_SHIFT) + REGION_HALF_SPAN_CHUNKS;
                    if (cCx < mxMin) mxMin = cCx;
                    if (cCx > mxMax) mxMax = cCx;
                    if (cCz < mzMin) mzMin = cCz;
                    if (cCz > mzMax) mzMax = cCz;
                }
            }
            this.mMinX = mxMin;
            this.mMaxX = mxMax;
            this.mMinZ = mzMin;
            this.mMaxZ = mzMax;
        }

        public static BeatBroadcastPlan create(BridgeControlWire.Beat15sUpdate beat) {
            return create(beat, DEFAULT_MAX_WIRE_SLICE_BYTES);
        }

        public static BeatBroadcastPlan create(BridgeControlWire.Beat15sUpdate beat, int maxWireBytes) {
            if (beat == null || (beat.deltas().isEmpty() && beat.merges().isEmpty())) {
                return null;
            }
            return new BeatBroadcastPlan(beat, maxWireBytes);
        }

        public String dimKey() {
            return beat.dimKey();
        }

        public List<byte[]> packetsForPlayer(
                int playerCx, int playerCz, int desiredRadiusChunks, int cullMarginChunks) {
            if (desiredRadiusChunks <= 0 || (!hasDeltas && !hasMerges)) {
                return List.of();
            }
            long deltaLimit = (long) desiredRadiusChunks + Math.max(0, cullMarginChunks);
            long mergeLimit = deltaLimit + REGION_HALF_SPAN_CHUNKS;

            boolean deltasDisjoint = !hasDeltas
                    || dMaxX < playerCx - deltaLimit || dMinX > playerCx + deltaLimit
                    || dMaxZ < playerCz - deltaLimit || dMinZ > playerCz + deltaLimit;
            boolean mergesDisjoint = !hasMerges
                    || mMaxX < playerCx - mergeLimit || mMinX > playerCx + mergeLimit
                    || mMaxZ < playerCz - mergeLimit || mMinZ > playerCz + mergeLimit;
            if (deltasDisjoint && mergesDisjoint) {
                return List.of();
            }

            boolean deltasInside = !hasDeltas
                    || (dMinX >= playerCx - deltaLimit && dMaxX <= playerCx + deltaLimit
                        && dMinZ >= playerCz - deltaLimit && dMaxZ <= playerCz + deltaLimit);
            boolean mergesInside = !hasMerges
                    || (mMinX >= playerCx - mergeLimit && mMaxX <= playerCx + mergeLimit
                        && mMinZ >= playerCz - mergeLimit && mMaxZ <= playerCz + mergeLimit);
            if (deltasInside && mergesInside) {
                List<byte[]> cached = sharedFullPackets;
                if (cached == null) {
                    synchronized (this) {
                        cached = sharedFullPackets;
                        if (cached == null) {
                            cached = encodeBeatSlices(beat.dimKey(), beat.deltas(), beat.merges(), maxWireBytes);
                            sharedFullPackets = cached;
                        }
                    }
                }
                return cached;
            }

            List<BridgeControlWire.Beat15sUpdate> culled = cullAndSliceBeat(
                    beat, playerCx, playerCz, desiredRadiusChunks, cullMarginChunks, maxWireBytes);
            if (culled.isEmpty()) {
                return List.of();
            }
            List<byte[]> encoded = new ArrayList<>(culled.size());
            for (BridgeControlWire.Beat15sUpdate pkt : culled) {
                encoded.add(BridgeControlWire.encode(pkt));
            }
            return List.copyOf(encoded);
        }
    }
}
