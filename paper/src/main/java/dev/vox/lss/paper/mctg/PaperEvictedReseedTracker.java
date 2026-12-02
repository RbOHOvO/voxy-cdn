package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22PublishPipeline;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Lossless 3-tier evicted-unload reseed tracker for {@link PaperYBandPublisher}:
 * <ul>
 *   <li>Tier 1: bounded per-column map ({@value #MAX_TIER1_ENTRIES} entries);</li>
 *   <li>Tier 2: bounded per-16×16-region 256-bit bitmap + per-slot min sequence ({@value #MAX_TIER2_REGIONS} regions);</li>
 *   <li>Tier 3: per-dimension recoverable overflow state when both Tier 1 &amp; Tier 2 saturate simultaneously.</li>
 * </ul>
 */
final class PaperEvictedReseedTracker {
    static final int MAX_TIER1_ENTRIES = 65_536;
    static final int MAX_TIER2_REGIONS = 4_096;

    private record RegionKey(String dimKey, int rx16, int rz16) {}

    private static final class RegionReseedState {
        private final AtomicLongArray bits = new AtomicLongArray(4);
        final long[] slotMinRequiredSeq = new long[256];

        boolean isDirty(int localIdx) {
            return (bits.get(localIdx >>> 6) & (1L << (localIdx & 63))) != 0L;
        }

        long slotMinRequiredSeq(int localIdx) {
            return isDirty(localIdx) ? slotMinRequiredSeq[localIdx] : 0L;
        }

        void setDirtyAndBumpSeq(int localIdx, long evictedCaptureSeq) {
            slotMinRequiredSeq[localIdx] = Math.max(slotMinRequiredSeq[localIdx], evictedCaptureSeq);
            int w = localIdx >>> 6;
            bits.set(w, bits.get(w) | (1L << (localIdx & 63)));
        }

        boolean onDiskCommitAndShouldRemoveRegion(int localIdx, long committedCaptureSeq) {
            if (isDirty(localIdx) && committedCaptureSeq >= slotMinRequiredSeq[localIdx]) {
                int w = localIdx >>> 6;
                bits.set(w, bits.get(w) & ~(1L << (localIdx & 63)));
                slotMinRequiredSeq[localIdx] = 0L;
            }
            return (bits.get(0) | bits.get(1) | bits.get(2) | bits.get(3)) == 0L;
        }
    }

    private static final class Tier3DimState {
        private static final int MAX_COORD_MIN_SEQS = 65_536;
        private static final int MAX_SATISFIED_COORDS = 65_536;

        volatile long overflowFloorMinSeq;
        final LinkedHashMap<Long, Long> coordMinRequiredSeq = new LinkedHashMap<>();
        final Set<Long> satisfiedPackedCoords = ConcurrentHashMap.newKeySet();

        private static long packChunk(int cx, int cz) {
            return CdnUrlSchema.packCoords(cx, cz);
        }

        boolean needsReseed(int cx, int cz) {
            return !satisfiedPackedCoords.contains(packChunk(cx, cz));
        }

        private long minRequiredSeqForLocked(long packed) {
            Long exact = coordMinRequiredSeq.get(packed);
            return exact != null ? exact : overflowFloorMinSeq;
        }

        synchronized long minRequiredSeqFor(int cx, int cz) {
            return minRequiredSeqForLocked(packChunk(cx, cz));
        }

        synchronized void recordEviction(int cx, int cz, long evictedCaptureSeq) {
            long packed = packChunk(cx, cz);
            satisfiedPackedCoords.remove(packed);
            long nextMin = Math.max(minRequiredSeqForLocked(packed), evictedCaptureSeq);
            if (!coordMinRequiredSeq.containsKey(packed) && coordMinRequiredSeq.size() >= MAX_COORD_MIN_SEQS) {
                var it = coordMinRequiredSeq.entrySet().iterator();
                if (it.hasNext()) {
                    long evictedSeq = it.next().getValue();
                    it.remove();
                    if (evictedSeq > overflowFloorMinSeq) {
                        overflowFloorMinSeq = evictedSeq;
                    }
                }
            }
            coordMinRequiredSeq.put(packed, nextMin);
        }

        synchronized void onDiskCommit(int cx, int cz, long committedCaptureSeq) {
            long packed = packChunk(cx, cz);
            if (committedCaptureSeq >= minRequiredSeqForLocked(packed)) {
                coordMinRequiredSeq.remove(packed);
                if (satisfiedPackedCoords.size() >= MAX_SATISFIED_COORDS
                        && !satisfiedPackedCoords.contains(packed)) {
                    var it = satisfiedPackedCoords.iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
                satisfiedPackedCoords.add(packed);
            }
        }
    }

    private final ConcurrentHashMap<V22PublishPipeline.ColumnKey, Long> tier1Chunks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionKey, RegionReseedState> tier2Regions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Tier3DimState> tier3Dims = new ConcurrentHashMap<>();
    private final Object placementLock = new Object();

    private static RegionKey regionKey(V22PublishPipeline.ColumnKey key) {
        return new RegionKey(
                key.dimKey(),
                CdnUrlSchema.chunkToBaseCoord(key.chunkX()),
                CdnUrlSchema.chunkToBaseCoord(key.chunkZ()));
    }

    boolean needsReseed(V22PublishPipeline.ColumnKey key) {
        if (key == null) return false;
        if (tier1Chunks.containsKey(key)) return true;
        RegionReseedState regionState = tier2Regions.get(regionKey(key));
        if (regionState != null
                && regionState.isDirty(CdnUrlSchema.localChunkIndex(key.chunkX(), key.chunkZ()))) {
            return true;
        }
        Tier3DimState t3 = tier3Dims.get(key.dimKey());
        return t3 != null && t3.needsReseed(key.chunkX(), key.chunkZ());
    }

    void satisfyOnDiskCommit(V22PublishPipeline.ColumnKey key, long committedCaptureSeq) {
        tier1Chunks.computeIfPresent(key, (k, minSeq) -> committedCaptureSeq >= minSeq ? null : minSeq);
        int localIdx = CdnUrlSchema.localChunkIndex(key.chunkX(), key.chunkZ());
        tier2Regions.computeIfPresent(regionKey(key), (k, state) ->
                state.onDiskCommitAndShouldRemoveRegion(localIdx, committedCaptureSeq) ? null : state);
        Tier3DimState t3 = tier3Dims.get(key.dimKey());
        if (t3 != null) {
            t3.onDiskCommit(key.chunkX(), key.chunkZ(), committedCaptureSeq);
        }
    }

    void recordEviction(
            V22PublishPipeline.ColumnKey key,
            long evictedCaptureSeq,
            ConcurrentHashMap<V22PublishPipeline.ColumnKey, AtomicLong> unloadCommitTrackers) {
        if (key == null) return;
        long requiredSeq = Math.max(1L, evictedCaptureSeq);

        // Phase 1: if a newer snapshot for this unloading column already committed to disk, skip marking.
        AtomicLong preTracker = unloadCommitTrackers.get(key);
        if (preTracker != null && preTracker.get() >= requiredSeq) {
            return;
        }

        // Phase 2: fast-path in-place updates in Tier 1 or Tier 2, else lossless placement under placementLock.
        boolean[] placed = {false};
        tier1Chunks.computeIfPresent(key, (k, existing) -> {
            placed[0] = true;
            return Math.max(existing, requiredSeq);
        });
        RegionKey rk = regionKey(key);
        int localIdx = CdnUrlSchema.localChunkIndex(key.chunkX(), key.chunkZ());
        if (!placed[0]) {
            tier2Regions.computeIfPresent(rk, (k, existing) -> {
                if (existing.isDirty(localIdx)) {
                    existing.setDirtyAndBumpSeq(localIdx, requiredSeq);
                    placed[0] = true;
                }
                return existing;
            });
        }
        if (!placed[0]) {
            synchronized (placementLock) {
                tier1Chunks.compute(key, (k, existing) -> {
                    if (existing != null) {
                        placed[0] = true;
                        return Math.max(existing, requiredSeq);
                    }
                    if (tier1Chunks.size() < MAX_TIER1_ENTRIES) {
                        placed[0] = true;
                        return requiredSeq;
                    }
                    return null;
                });
                if (!placed[0]) {
                    tier2Regions.compute(rk, (k, existing) -> {
                        if (existing != null) {
                            existing.setDirtyAndBumpSeq(localIdx, requiredSeq);
                            placed[0] = true;
                            return existing;
                        }
                        if (tier2Regions.size() < MAX_TIER2_REGIONS) {
                            RegionReseedState created = new RegionReseedState();
                            created.setDirtyAndBumpSeq(localIdx, requiredSeq);
                            placed[0] = true;
                            return created;
                        }
                        return null;
                    });
                    if (!placed[0]) {
                        tier3Dims.computeIfAbsent(key.dimKey(), d -> new Tier3DimState())
                                .recordEviction(key.chunkX(), key.chunkZ(), requiredSeq);
                    }
                }
            }
        }

        // Phase 3: bidirectional Store-Load fence if a qualifying commit landed concurrently during Phase 2.
        AtomicLong postTracker = unloadCommitTrackers.get(key);
        if (postTracker != null) {
            long committedSeq = postTracker.get();
            if (committedSeq >= requiredSeq) {
                satisfyOnDiskCommit(key, committedSeq);
            }
        }
    }

    long minCaptureSeqForTest(V22PublishPipeline.ColumnKey key) {
        long minSeq = 0L;
        Long t1 = tier1Chunks.get(key);
        if (t1 != null) minSeq = Math.max(minSeq, t1);
        long[] t2Seq = {0L};
        int localIdx = CdnUrlSchema.localChunkIndex(key.chunkX(), key.chunkZ());
        tier2Regions.computeIfPresent(regionKey(key), (rk, t2) -> {
            t2Seq[0] = t2.slotMinRequiredSeq(localIdx);
            return t2;
        });
        minSeq = Math.max(minSeq, t2Seq[0]);
        Tier3DimState t3 = tier3Dims.get(key.dimKey());
        if (t3 != null && t3.needsReseed(key.chunkX(), key.chunkZ())) {
            minSeq = Math.max(minSeq, t3.minRequiredSeqFor(key.chunkX(), key.chunkZ()));
        }
        return minSeq;
    }

    int tier1Size() { return tier1Chunks.size(); }
    int tier2RegionCount() { return tier2Regions.size(); }
    int tier3DimCount() { return tier3Dims.size(); }

    void clear() {
        tier1Chunks.clear();
        tier2Regions.clear();
        tier3Dims.clear();
    }
}
