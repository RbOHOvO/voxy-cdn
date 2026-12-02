package dev.vox.lss.common.cdn;

import dev.vox.lss.common.store.ZstdRuntime;
import dev.vox.lss.common.wire.IdentityDictionary;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive regression suite for all Red-Team (#35/#36) and GPT Stage A hardening items:
 * <ol>
 *   <li>Identity-isolated subdirectories ({@code <baseRoot>/<identity.localStorageDirectoryName()>/})
 *       with strict zero-deletion of previous identity directories</li>
 *   <li>{@code index.bin} + append-only {@code commit.log} crash recovery preserving post-snapshot
 *       commits, plus pre-Base grace {@code .v22c} filtering on full directory rebuild</li>
 *   <li>Mutex between {@code switchIdentity} and concurrent {@code putDelta}/{@code putBaseDirect}</li>
 *   <li>Cold-region {@code encodeAndCommitBaseBatch} (sub-64 &amp; multi-tile) + live column monotonicity</li>
 *   <li>Zero-lost-write concurrency between writers and {@code flushReadyBeat()}</li>
 *   <li>Concurrent slot edit during Base compaction: exact {@code absorbedIndices} &amp; zero client rollback</li>
 *   <li>Compaction failure exponential backoff ({@code 30s -> 60s -> 300s}) without spin-loop</li>
 *   <li>{@code TokenBucketRateLimiter} single large-object debt overdraft</li>
 *   <li>{@code SubServerTunnelService} {@code dialInProgress} hot-rotation non-deadlock, 45s read
 *       watchdog, 64 MiB idle single-frame admission, exponential backoff &amp; config validation</li>
 * </ol>
 */
class V22StageARedTeamRegressionTest {

    private static final String DIM_OVERWORLD = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    @TempDir
    Path tmp;

    @BeforeAll
    static void initZstd() {
        ZstdRuntime.configure(ZstdRuntime.ProviderMode.AUTO);
    }

    private static V22Codec.ColumnPayload sampleColumn(int cx, int cz, String blockA, String blockB) {
        IdentityDictionary dict = new IdentityDictionary();
        String[] blocks = new String[4096];
        Arrays.fill(blocks, "minecraft:air");
        blocks[0] = blockA;
        blocks[4095] = blockB;
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] bl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
        byte[] sl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
        Arrays.fill(sl, (byte) 0xFF);
        V22Codec.EncodedSection sec = V22Codec.packSection(
                4, blocks, "minecraft:air"::equals, s -> s, biomes, bl, sl, dict);
        return new V22Codec.ColumnPayload(cx, cz, -4, 19, true, dict.entries(), List.of(sec));
    }

    private static final class TestSubConfig extends MctgSubServerConfig {
        static TestSubConfig parse(String yaml) {
            TestSubConfig c = new TestSubConfig();
            c.populateBaseFromYaml(SimpleYamlMap.parse(yaml));
            return c;
        }

        @Override
        public String toYaml() {
            StringBuilder sb = new StringBuilder();
            appendBaseYaml(sb);
            return sb.toString();
        }
    }

    // -------------------------------------------------------------------------
    // 1. Identity-Isolated Directories & Zero Deletion of Old Directories
    // -------------------------------------------------------------------------

    @Test
    void identityIsolatedSubdirectoriesNeverDeletePreviousPolicyCaches() throws Exception {
        Path baseRoot = tmp.resolve("v22-isolated-root");
        CdnIdentity idRaw = new CdnIdentity("mctg", "survival-1", "world-1", 1L, "0000000000000000");
        CdnIdentity idXray = new CdnIdentity("mctg", "survival-1", "world-1", 1L, "1111111111111111");
        CdnIdentity idNewSeason = new CdnIdentity("mctg", "survival-1", "world-1", 2L, "1111111111111111");

        V22Codec.EncodedBlob unmaskedBlob = V22Codec.encodeDelta(
                sampleColumn(1, 2, "minecraft:diamond_ore", "minecraft:stone"), 3);
        V22Codec.EncodedBlob maskedBlob = V22Codec.encodeDelta(
                sampleColumn(1, 2, "minecraft:stone", "minecraft:stone"), 3);

        Path rawDeltaPath;
        Path rawDir;
        Path xrayDir;

        try (V22RegionStore store = V22RegionStore.open(baseRoot, idRaw, 600L)) {
            rawDir = store.rootDir();
            assertEquals(baseRoot.resolve(idRaw.localStorageDirectoryName()), rawDir);
            store.putDelta(DIM_OVERWORLD, 1, 2, unmaskedBlob);
            rawDeltaPath = store.deltaFilePath(DIM_OVERWORLD, 1, 2, unmaskedBlob.hash64());
            assertTrue(Files.isRegularFile(rawDeltaPath));

            // Switch to Anti-Xray identity -> clean empty namespace, ZERO deletion in rawDir!
            long epoch2 = store.switchIdentity(idXray);
            assertEquals(2L, epoch2);
            xrayDir = store.rootDir();
            assertNotEquals(rawDir, xrayDir);
            assertEquals(0, store.publishedRegionCount(), "New Anti-Xray namespace must start completely empty");
            assertNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 1, 2, unmaskedBlob.hash64()),
                    "Unmasked ore blob from old identity must NOT be served in Anti-Xray namespace!");
            assertTrue(Files.isRegularFile(rawDeltaPath),
                    "Old identity directory file MUST NEVER be deleted on policy switch!");

            store.putDelta(DIM_OVERWORLD, 1, 2, maskedBlob);

            // Switch to incarnation=2 -> also clean empty directory, both prior dirs preserved!
            long epoch3 = store.switchIdentity(idNewSeason);
            assertEquals(3L, epoch3);
            assertEquals(0, store.publishedRegionCount());
            assertTrue(Files.isRegularFile(rawDeltaPath));
            assertTrue(Files.isRegularFile(xrayDir.resolve(DIM_OVERWORLD)
                    .resolve("c.1.2." + maskedBlob.hashHex16() + ".v22c")));
        }

        // Restart directly on idRaw -> previously generated cache in rawDir is still intact & loaded!
        try (V22RegionStore reopenedRaw = V22RegionStore.open(baseRoot, idRaw, 600L)) {
            assertNotNull(reopenedRaw.readBlobBytes(
                    V22Codec.KIND_DELTA, DIM_OVERWORLD, 1, 2, unmaskedBlob.hash64()));
        }
    }

    // -------------------------------------------------------------------------
    // 2. index.bin + commit.log Crash Recovery & Pre-Base Grace Filtering
    // -------------------------------------------------------------------------

    @Test
    void commitLogPreservesPostSnapshotColumnsAndFullRebuildFiltersAbsorbedGraceDeltas() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        CdnIdentity id = new CdnIdentity("mctg", "survival-1", "world-crash", 1L, "abcdef0123456789");
        Path baseRoot = tmp.resolve("crash-root");

        V22Codec.EncodedBlob colA = V22Codec.encodeDelta(sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"), 3);
        V22Codec.EncodedBlob colB = V22Codec.encodeDelta(sampleColumn(1, 0, "minecraft:oak_log", "minecraft:dirt"), 3);

        Path activeDir;
        // Simulate server writing Column A -> index.bin snapshot -> Column B (only in commit.log) -> torn tail -> CRASH!
        V22RegionStore unclosedBeforeCrash = V22RegionStore.open(
                baseRoot, id, TimeUnit.MINUTES.toNanos(10), clock::get);
        activeDir = unclosedBeforeCrash.rootDir();
        unclosedBeforeCrash.putDelta(DIM_OVERWORLD, 0, 0, colA);
        unclosedBeforeCrash.saveIndexIfDirty(); // writes index.bin (only colA) and truncates commit.log!

        // Commit Column B AFTER index.bin snapshot without calling saveIndexIfDirty() or close()!
        unclosedBeforeCrash.putDelta(DIM_OVERWORLD, 1, 0, colB);
        Path commitLog = activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME);
        assertTrue(Files.size(commitLog) > 0L);
        // Append torn garbage tail bytes simulating power loss mid-write
        Files.write(commitLog, new byte[]{0x56, 0x4C, 0x00, 0x00, 0x10}, StandardOpenOption.APPEND);

        try (V22RegionStore recovered = V22RegionStore.open(
                baseRoot, id, TimeUnit.MINUTES.toNanos(10), clock::get)) {
            assertNotNull(recovered.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 0, 0, colA.hash64()),
                    "Snapshot Column A must survive");
            assertNotNull(recovered.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 1, 0, colB.hash64()),
                    "Post-snapshot Column B from commit.log MUST remain active after crash!");
            var snap = recovered.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snap);
            assertEquals(2, snap.deltaHashes64().length);

            // Now compact into a Base (absorbing colA & colB), then write post-Base colC and a corrupt file
            V22BaseCompactor compactor = new V22BaseCompactor(recovered, 2, 3, clock::get);
            var outcome = compactor.compactRegion(DIM_OVERWORLD, 0, 0);
            assertEquals(V22BaseCompactor.CompactionStatus.COMPACTED, outcome.status());
            assertEquals(0, recovered.snapshotRegion(DIM_OVERWORLD, 0, 0).deltaHashes64().length);

            V22Codec.EncodedBlob colC = V22Codec.encodeDelta(
                    sampleColumn(2, 0, "minecraft:emerald_block", "minecraft:stone"), 3);
            recovered.putDelta(DIM_OVERWORLD, 2, 0, colC);

            // Write a corrupt .v22c header file in dim directory
            Files.write(activeDir.resolve(DIM_OVERWORLD).resolve("c.9.9.1122334455667788.v22c"),
                    new byte[]{1, 2, 3, 4, 5});
        }

        // Delete BOTH index.bin and commit.log to force full directory-scan rebuild!
        Files.deleteIfExists(activeDir.resolve(V22RegionStore.INDEX_FILE_NAME));
        Files.deleteIfExists(activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME));

        try (V22RegionStore fullRebuilt = V22RegionStore.open(
                baseRoot, id, TimeUnit.MINUTES.toNanos(10), clock::get)) {
            var snap = fullRebuilt.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snap);
            assertNotEquals(0L, snap.baseHash64());
            assertEquals(1, snap.deltaIndices().length,
                    "Pre-Base grace .v22c files (colA, colB) MUST NOT be resurrected into activeDeltas!");
            assertEquals(CdnUrlSchema.localChunkIndex(2, 0), snap.deltaIndices()[0]);
        }
    }

    // -------------------------------------------------------------------------
    // 3. Mutex Between Identity Switch & Concurrent Column/Base Commits
    // -------------------------------------------------------------------------

    @Test
    void concurrentSwitchIdentityAndWritersNeverLeakStaleCommitsIntoNewNamespace() throws Exception {
        Path baseRoot = tmp.resolve("mutex-root");
        CdnIdentity id0 = new CdnIdentity("mctg", "srv", "w", 1L, "0000000000000001");
        try (V22RegionStore store = V22RegionStore.open(baseRoot, id0, 60L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 4, "")) {

            AtomicBoolean stop = new AtomicBoolean(false);
            ExecutorService writers = Executors.newFixedThreadPool(4);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                final int tid = t;
                futures.add(writers.submit(() -> {
                    int seq = 0;
                    while (!stop.get()) {
                        long obsEpoch = store.currentEpoch();
                        if (obsEpoch < 10L) {
                            pipeline.encodeAndCommitDirect(
                                    obsEpoch, DIM_OVERWORLD,
                                    sampleColumn(tid, seq & 15, "minecraft:diamond_ore", "minecraft:stone"));
                        }
                        seq++;
                    }
                }));
            }

            long finalEpoch = 0L;
            CdnIdentity finalId = null;
            for (int i = 2; i <= 10; i++) {
                Thread.sleep(5L);
                finalId = new CdnIdentity("mctg", "srv", "w", 1L, String.format("%016x", i));
                finalEpoch = pipeline.switchIdentity(finalId);
            }
            // Once finalEpoch == 10, writers stop submitting new epochs; verify new namespace is 100% clean!
            stop.set(true);
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            writers.shutdownNow();

            assertEquals(10L, finalEpoch);
            assertEquals(finalId, store.activeIdentity());
            assertEquals(0, store.publishedRegionCount(),
                    "Stale-epoch concurrent writers must NEVER pollute the newly switched identity namespace!");
            assertTrue(pipeline.flushReadyBeat().isEmpty(),
                    "readyDeltasByDim/readyMergesByDim must have zero stale-epoch entries after switchIdentity");
        }
    }

    // -------------------------------------------------------------------------
    // 4. Cold-Region Direct .v22r Base Batch + Live Column Monotonicity
    // -------------------------------------------------------------------------

    @Test
    void coldBaseBatchEliminatesDeltaAmplificationAndNeverOverwritesLiveEdits() throws Exception {
        Path storeDir = tmp.resolve("cold-batch-store");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22ClientSyncState clientSync = new V22ClientSyncState()) {
            V22BaseCompactor compactor = new V22BaseCompactor(store, 64, 3);
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 2, "")) {
                long epoch = store.currentEpoch();

                // Live player edits chunk (2, 2) BEFORE slow cold .mca batch finishes!
                V22Codec.ColumnPayload liveCol = sampleColumn(2, 2, "minecraft:beacon", "minecraft:obsidian");
                long liveHash = V22Codec.encodeDelta(liveCol, 3).hash64();
                assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, liveCol));
                pipeline.flushReadyBeat();

                // Cold .mca reader submits 40 columns (< 64 threshold!) including stale (2, 2)
                List<V22Codec.ColumnPayload> cold40 = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    int cx = i & 15;
                    int cz = i >>> 4;
                    cold40.add(sampleColumn(cx, cz, "minecraft:dirt", "minecraft:stone"));
                }
                assertTrue(pipeline.encodeAndCommitBaseBatch(epoch, DIM_OVERWORLD, 0, 0, cold40));

                // Verify: 1 .v22r Base created directly (even for <64 chunks!), ONLY 1 .v22c file exists (the live edit!),
                // and live chunk (2, 2) stays active on top!
                var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snap);
                assertNotEquals(0L, snap.baseHash64());
                assertEquals(1, snap.deltaHashes64().length);
                assertEquals(liveHash, snap.deltaHashes64()[0]);

                // Verify a slow single-column cold call also refuses to overwrite live (2, 2)
                assertFalse(pipeline.encodeAndCommitColdColumn(
                        epoch, DIM_OVERWORLD, sampleColumn(2, 2, "minecraft:sand", "minecraft:sand"), 0L));

                // Beat emits BaseMergeItem(absorbed=[]) + retained live Delta (2, 2);
                // online client MUST return NEEDS_BASE_FETCH (never falsely 0-byte fast-forwarding empty absorbed!)
                List<BridgeControlWire.Beat15sUpdate> beat = pipeline.flushReadyBeat();
                assertEquals(1, beat.size());
                assertEquals(1, beat.get(0).merges().size());
                BridgeControlWire.BaseMergeItem coldMerge = beat.get(0).merges().get(0);
                assertEquals(0, coldMerge.absorbedIndices().length);
                assertEquals(
                        V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH,
                        clientSync.tryFastForwardBase(DIM_OVERWORLD, coldMerge),
                        "Cold direct Base batch (0 absorbed deltas) MUST trigger NEEDS_BASE_FETCH on online clients!");
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. Concurrent Writers vs flushReadyBeat() Zero Lost Writes
    // -------------------------------------------------------------------------

    @Test
    void concurrentWritersAndFlushReadyBeatLoseZeroReadyItems() throws Exception {
        Path storeDir = tmp.resolve("beat-race-store");
        try (V22RegionStore store = new V22RegionStore(storeDir, 60L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 256, 1), 1, 0, 4, "")) {

            int writerThreads = 6;
            int colsPerThread = 120;
            int totalExpected = writerThreads * colsPerThread;
            Set<Long> observedChunks = Collections.synchronizedSet(new HashSet<>());
            AtomicBoolean writersDone = new AtomicBoolean(false);

            Thread flusher = new Thread(() -> {
                while (!writersDone.get()) {
                    for (var u : pipeline.flushReadyBeat()) {
                        for (var d : u.deltas()) {
                            observedChunks.add((((long) d.chunkX()) << 32) | (d.chunkZ() & 0xFFFFFFFFL));
                        }
                    }
                    Thread.yield();
                }
            });
            flusher.start();

            ExecutorService pool = Executors.newFixedThreadPool(writerThreads);
            long epoch = store.currentEpoch();
            List<Future<?>> futs = new ArrayList<>();
            for (int t = 0; t < writerThreads; t++) {
                final int tid = t;
                futs.add(pool.submit(() -> {
                    for (int i = 0; i < colsPerThread; i++) {
                        int cx = tid * 1000 + i;
                        pipeline.encodeAndCommitDirect(
                                epoch, DIM_OVERWORLD, V22Codec.ColumnPayload.allAir(cx, 0, -4, 19, true));
                    }
                }));
            }
            for (Future<?> f : futs) f.get(15, TimeUnit.SECONDS);
            writersDone.set(true);
            flusher.join(5000L);
            for (var u : pipeline.flushReadyBeat()) {
                for (var d : u.deltas()) {
                    observedChunks.add((((long) d.chunkX()) << 32) | (d.chunkZ() & 0xFFFFFFFFL));
                }
            }
            pool.shutdownNow();
            assertEquals(totalExpected, observedChunks.size(),
                    "Synchronized beatLock swap must never lose concurrent readyDeltasByDim writes");
        }
    }

    // -------------------------------------------------------------------------
    // 6. Concurrent Edit During Compaction: Zero Double-Fetch & Zero Rollback
    // -------------------------------------------------------------------------

    @Test
    void concurrentSlotEditDuringCompactionPreservesBuildForBothFastForwardAndFallbackClients() throws Exception {
        Path storeDir = tmp.resolve("concurrent-compact-store");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22ClientSyncState syncedClient = new V22ClientSyncState();
             V22ClientSyncState laggingClient = new V22ClientSyncState()) {

            long epoch = store.currentEpoch();
            Map<Integer, V22Codec.ColumnPayload> snapshotCols = new TreeMap<>();
            Map<Integer, Long> candidateAbsorbed = new TreeMap<>();
            for (int i = 0; i < 64; i++) {
                int cx = i & 15;
                int cz = i >>> 4;
                V22Codec.ColumnPayload col = sampleColumn(cx, cz, "minecraft:stone", "minecraft:dirt");
                V22Codec.EncodedBlob blob = V22Codec.encodeDelta(col, 3);
                store.putDelta(epoch, DIM_OVERWORLD, cx, cz, blob);
                snapshotCols.put(i, col);
                candidateAbsorbed.put(i, blob.hash64());

                syncedClient.markDeltaApplied(DIM_OVERWORLD, cx, cz, blob.hash64());
                if (i != 12) {
                    // laggingClient missed slot 12!
                    laggingClient.markDeltaApplied(DIM_OVERWORLD, cx, cz, blob.hash64());
                }
            }

            // While compaction is building newBase from snapshotCols (with old slot 5),
            // a player places a diamond block in slot 5 (cx=5, cz=0) -> H_5_new!
            V22Codec.BasePayload mergedFromSnapshot = V22BaseCompactor.buildMergedBase(0, 0, null, snapshotCols);
            V22Codec.EncodedBlob newBaseBlob = V22Codec.encodeBase(mergedFromSnapshot, 3);

            V22Codec.EncodedBlob slot5New = V22Codec.encodeDelta(
                    sampleColumn(5, 0, "minecraft:diamond_block", "minecraft:obsidian"), 3);
            store.putDelta(epoch, DIM_OVERWORLD, 5, 0, slot5New);
            // Both clients already received & applied slot5New in Beat N!
            syncedClient.markDeltaApplied(DIM_OVERWORLD, 5, 0, slot5New.hash64());
            laggingClient.markDeltaApplied(DIM_OVERWORLD, 5, 0, slot5New.hash64());

            // Commit compacted Base: slot 5 was concurrently modified, so ONLY 63 slots are absorbed!
            V22RegionStore.CompactionCommitOutcome committed = store.commitCompactedBase(
                    epoch, DIM_OVERWORLD, 0, 0, 0L, newBaseBlob,
                    mergedFromSnapshot.presenceBitmap(), candidateAbsorbed);
            assertNotNull(committed);
            assertEquals(63, committed.mergeItem().absorbedIndices().length,
                    "absorbedIndices MUST exclude concurrently overwritten slot 5!");
            assertEquals(1, committed.retainedActiveDeltas().size());
            assertEquals(slot5New.hash64(), committed.retainedActiveDeltas().get(0).colHash64());

            // 1) Synced client: 0-byte fast-forwards AND keeps slot5New without extra fetches!
            assertEquals(
                    V22ClientSyncState.FastForwardResult.FAST_FORWARDED,
                    syncedClient.tryFastForwardBase(DIM_OVERWORLD, committed.mergeItem()));
            assertEquals(slot5New.hash64(), syncedClient.getAppliedDeltaHash(DIM_OVERWORLD, 5, 0));
            assertFalse(syncedClient.needsDelta(DIM_OVERWORLD, 5, 0, slot5New.hash64()),
                    "Synced fast-forwarded client already has slot5New and needs 0 HTTP fetches");

            // 2) Lagging client (missed slot 12): falls back to NEEDS_BASE_FETCH -> downloads newBase ->
            // markBaseApplied clears appliedDeltas -> retainedActiveDeltas[slot 5] triggers re-apply on top!
            assertEquals(
                    V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH,
                    laggingClient.tryFastForwardBase(DIM_OVERWORLD, committed.mergeItem()));
            laggingClient.markBaseApplied(DIM_OVERWORLD, 0, 0, newBaseBlob.hash64());
            for (BridgeControlWire.DeltaItem retained : committed.retainedActiveDeltas()) {
                assertTrue(laggingClient.needsDelta(
                        DIM_OVERWORLD, retained.chunkX(), retained.chunkZ(), retained.colHash64()));
                laggingClient.markDeltaApplied(
                        DIM_OVERWORLD, retained.chunkX(), retained.chunkZ(), retained.colHash64());
            }
            assertEquals(slot5New.hash64(), laggingClient.getAppliedDeltaHash(DIM_OVERWORLD, 5, 0),
                    "Fallback client MUST re-apply retained slot5New on top of newBase without rollback!");
        }
    }

    // -------------------------------------------------------------------------
    // 7. Compaction Failure Exponential Backoff (30s -> 60s -> 300s)
    // -------------------------------------------------------------------------

    @Test
    void compactionFailureBacksOffExponentiallyWithoutSpinLoop() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000_000L);
        Path storeDir = tmp.resolve("backoff-store");
        try (V22RegionStore store = new V22RegionStore(storeDir, TimeUnit.MINUTES.toNanos(10), fakeClock::get)) {
            V22Codec.EncodedBlob base = V22Codec.encodeBase(
                    V22BaseCompactor.buildMergedBase(0, 0, null, Map.of(0, sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"))), 3);
            store.putBaseDirect(DIM_OVERWORLD, 0, 0, base, new long[]{1L, 0L, 0L, 0L});
            for (int i = 0; i < 4; i++) {
                store.putDelta(DIM_OVERWORLD, i, 0,
                        V22Codec.encodeDelta(sampleColumn(i, 0, "minecraft:stone", "minecraft:gold_block"), 3));
            }
            // Corrupt/delete the underlying old Base file on disk so compaction fails!
            Files.delete(store.baseFilePath(DIM_OVERWORLD, 0, 0, base.hash64()));

            V22BaseCompactor compactor = new V22BaseCompactor(store, 4, 3, fakeClock::get);
            assertTrue(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));

            // Failure 1 -> 30s backoff
            assertEquals(V22BaseCompactor.CompactionStatus.FAILED, compactor.compactRegion(DIM_OVERWORLD, 0, 0).status());
            assertFalse(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));
            fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(29));
            assertFalse(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));
            fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(2)); // +31s
            assertTrue(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));

            // Failure 2 -> 60s backoff
            assertEquals(V22BaseCompactor.CompactionStatus.FAILED, compactor.compactRegion(DIM_OVERWORLD, 0, 0).status());
            fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(59));
            assertFalse(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));
            fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(2)); // +61s
            assertTrue(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));

            // Failure 3 -> 300s backoff
            assertEquals(V22BaseCompactor.CompactionStatus.FAILED, compactor.compactRegion(DIM_OVERWORLD, 0, 0).status());
            fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(299));
            assertFalse(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));
            fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(2)); // +301s
            assertTrue(compactor.shouldCompact(DIM_OVERWORLD, 0, 0));
        }
    }

    // -------------------------------------------------------------------------
    // 8. TokenBucketRateLimiter Bounded Single-Object Debt Overdraft
    // -------------------------------------------------------------------------

    @Test
    void tokenBucketAllowsSingleLargeObjectOverdraftAndRepaysDebtBeforeNextAdmission() {
        AtomicLong clock = new AtomicLong(0L);
        // 1 MB/s -> default burst = 500 KB
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1_000_000L, 500_000L, clock::get);

        // 2 MB .v22r Base (> 500 KB burst!) MUST succeed on non-indebted bucket (availableTokens = +500 KB -> -1.5 MB)
        assertTrue(limiter.tryAcquire(2_000_000),
                "Large .v22r Base exceeding burstBytes must overdraft once instead of permanent 503!");

        // While in negative debt (-1.5 MB), both small and large requests are rejected
        assertFalse(limiter.tryAcquire(1_024));
        assertFalse(limiter.tryAcquire(2_000_000));

        // +1.0s -> debt reduced from -1.5 MB to -0.5 MB -> still rejected
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertFalse(limiter.tryAcquire(1_024));

        // +0.55s (total 1.55s) -> availableTokens = +50 KB > 0 -> another 2 MB Base can pass again!
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(550));
        assertTrue(limiter.tryAcquire(2_000_000));
    }

    // -------------------------------------------------------------------------
    // 9. SubServerTunnelService Deadlock Fix, Watchdog, 64 MiB Frame & Config
    // -------------------------------------------------------------------------

    @Test
    void subServerTunnelHotIdentitySwitchWatchdog64MiBFrameAndConfigValidation() throws Exception {
        // 1. 64 MiB single-frame admission on idle queue + 32 MiB multi-frame cap
        assertTrue(SubServerTunnelService.ConnectionState.canAdmitPayloadBytes(0L, 50 * 1024 * 1024));
        assertTrue(SubServerTunnelService.ConnectionState.canAdmitPayloadBytes(0L, TunnelWireCodec.MAX_FRAME_BYTES));
        assertFalse(SubServerTunnelService.ConnectionState.canAdmitPayloadBytes(0L, TunnelWireCodec.MAX_FRAME_BYTES + 1));
        assertFalse(SubServerTunnelService.ConnectionState.canAdmitPayloadBytes(1024L, 33 * 1024 * 1024));

        // 2. Exponential reconnect backoff: 3s -> 6s -> 12s -> 24s -> 48s -> 60s
        assertEquals(3L, SubServerTunnelService.computeReconnectDelaySec(1));
        assertEquals(6L, SubServerTunnelService.computeReconnectDelaySec(2));
        assertEquals(12L, SubServerTunnelService.computeReconnectDelaySec(3));
        assertEquals(24L, SubServerTunnelService.computeReconnectDelaySec(4));
        assertEquals(48L, SubServerTunnelService.computeReconnectDelaySec(5));
        assertEquals(60L, SubServerTunnelService.computeReconnectDelaySec(6));
        assertEquals(60L, SubServerTunnelService.computeReconnectDelaySec(20));

        // 3. MctgSubServerConfig eager normalization/validation & legacy v21 tolerance
        TestSubConfig migrated = TestSubConfig.parse("""
                enabled: true
                cluster_id: "Prod-Cluster"
                server_id: "Survival-1"
                tunnel_mode: "SHARED_MC_PORT"
                bridge_tunnel_url: "ws://127.0.0.1:25580/v1/tunnel"
                persist_dynamic_lods: true
                """);
        assertEquals("prod-cluster", migrated.clusterId);
        assertEquals("survival-1", migrated.serverId);
        assertEquals(MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE, migrated.tunnelMode);
        assertThrows(IllegalArgumentException.class,
                () -> TestSubConfig.parse("cluster_id: \"bad/cluster\"\n"));

        // 4. Live tunnel: verify dialInProgress cleared -> hot rotateIdentityAndReconnect succeeds without deadlock
        //    AND preserves old identity directory, PLUS read watchdog reconnects silent half-open Bridge!
        String secretStr = "0123456789abcdef_watchdog_secret";
        byte[] secretBytes = secretStr.getBytes(StandardCharsets.UTF_8);
        CdnIdentity id1 = new CdnIdentity("mctg", "surv-1", "world-w", 1L, "0000000000000001");
        CdnIdentity id2 = new CdnIdentity("mctg", "surv-1", "world-w", 1L, "0000000000000002");

        Path storeBase = tmp.resolve("tunnel-rotate-root");
        AtomicLong nanoClock = new AtomicLong(System.nanoTime());

        try (V22RegionStore store = V22RegionStore.open(storeBase, id1, 600L);
             ServerSocket mockBridge = new ServerSocket()) {
            V22Codec.EncodedBlob blob1 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true));
            store.putDelta(DIM_OVERWORLD, 0, 0, blob1);
            Path id1File = store.deltaFilePath(DIM_OVERWORLD, 0, 0, blob1.hash64());
            assertTrue(Files.isRegularFile(id1File));

            mockBridge.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = mockBridge.getLocalPort();

            AtomicInteger acceptedConnections = new AtomicInteger(0);
            ConcurrentHashMap<Integer, CdnIdentity> handshakedIds = new ConcurrentHashMap<>();
            CountDownLatch conn1Auth = new CountDownLatch(1);
            CountDownLatch conn2Auth = new CountDownLatch(1);
            CountDownLatch conn3WatchdogReconnect = new CountDownLatch(1);
            List<Socket> openSockets = Collections.synchronizedList(new ArrayList<>());

            Thread bridgeThread = new Thread(() -> {
                try {
                    for (int c = 1; c <= 3; c++) {
                        Socket sock = mockBridge.accept();
                        openSockets.add(sock);
                        int idx = acceptedConnections.incrementAndGet();
                        InputStream in = sock.getInputStream();
                        OutputStream out = sock.getOutputStream();
                        performServerWsHandshake(in, out);
                        byte[] helloRaw = readMaskedWsBinaryFrame(in);
                        var hello = (TunnelWireCodec.HelloAuth) TunnelWireCodec.decode(helloRaw);
                        handshakedIds.put(idx, hello.identity());
                        String ackNonce = TunnelWireCodec.randomNonce(16);
                        String ackMac = TunnelWireCodec.computeHelloAckHmacHex(
                                secretBytes, hello.identity(), hello.nonce(), ackNonce, true, "http://cdn.local", true);
                        writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                                new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, "http://cdn.local", true)));
                    }
                } catch (Exception ignored) {
                }
            });
            bridgeThread.setDaemon(true);
            bridgeThread.start();

            TestSubConfig cfg = new TestSubConfig();
            cfg.enabled = true;
            cfg.clusterId = "mctg";
            cfg.serverId = "surv-1";
            cfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + SubServerTunnelService.TUNNEL_PATH;
            cfg.tunnelSharedSecret = secretStr;

            // Short 150ms watchdog period -> scheduler runs every 50ms
            try (SubServerTunnelService tunnel = new SubServerTunnelService(
                    cfg, id1, store, "test-tunnel", nanoClock::get, TimeUnit.MILLISECONDS.toNanos(150))) {
                tunnel.setOnAuthenticatedListener((url, req) -> {
                    int n = acceptedConnections.get();
                    if (n == 1) conn1Auth.countDown();
                    else if (n == 2) conn2Auth.countDown();
                    else if (n >= 3) conn3WatchdogReconnect.countDown();
                });
                tunnel.start();
                assertTrue(conn1Auth.await(5, TimeUnit.SECONDS), "Initial tunnel connection must authenticate");
                assertEquals(id1, handshakedIds.get(1));

                // Hot-rotate to id2 -> must NOT deadlock on dialInProgress and MUST preserve id1File!
                assertTrue(tunnel.rotateIdentityAndReconnect(id2));
                assertTrue(conn2Auth.await(5, TimeUnit.SECONDS),
                        "rotateIdentityAndReconnect must immediately dial & authenticate id2 without deadlocking!");
                assertEquals(id2, handshakedIds.get(2));
                assertTrue(Files.isRegularFile(id1File), "Old identity file must remain untouched on disk!");

                // Advance fake clock past 45s to trip the read-activity watchdog on silent conn2!
                nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(60));
                assertTrue(conn3WatchdogReconnect.await(8, TimeUnit.SECONDS),
                        "Read watchdog must detect silent half-open Bridge and reconnect automatically!");
            } finally {
                for (Socket s : openSockets) {
                    try { s.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    private static void performServerWsHandshake(InputStream in, OutputStream out) throws Exception {
        ByteArrayOutputStream reqBuf = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) throw new IllegalStateException("EOF in WS handshake");
            reqBuf.write(b);
            if ((state == 0 && b == '\r') || (state == 1 && b == '\n')
                    || (state == 2 && b == '\r') || (state == 3 && b == '\n')) {
                state++;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        String headers = reqBuf.toString(StandardCharsets.ISO_8859_1);
        String wsKey = null;
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                wsKey = line.substring(line.indexOf(':') + 1).trim();
            }
        }
        assertNotNull(wsKey);
        byte[] sha1 = MessageDigest.getInstance("SHA-1")
                .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
        String accept = Base64.getEncoder().encodeToString(sha1);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static byte[] readMaskedWsBinaryFrame(InputStream in) throws Exception {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) throw new IllegalStateException("EOF reading WS frame");
        int len = b1 & 0x7F;
        if (len == 126) {
            len = (in.read() << 8) | in.read();
        } else if (len == 127) {
            long l = 0;
            for (int i = 0; i < 8; i++) l = (l << 8) | in.read();
            len = (int) l;
        }
        byte[] mask = in.readNBytes(4);
        byte[] payload = in.readNBytes(len);
        for (int i = 0; i < payload.length; i++) {
            payload[i] ^= mask[i & 3];
        }
        return payload;
    }

    private static void writeUnmaskedWsBinaryFrame(OutputStream out, byte[] payload) throws Exception {
        out.write(0x82);
        if (payload.length <= 125) {
            out.write(payload.length);
        } else if (payload.length <= 65535) {
            out.write(126);
            out.write((payload.length >>> 8) & 0xFF);
            out.write(payload.length & 0xFF);
        } else {
            out.write(127);
            long l = payload.length;
            for (int i = 0; i < 8; i++) {
                out.write((int) ((l >>> (56 - i * 8)) & 0xFF));
            }
        }
        out.write(payload);
        out.flush();
    }

    // -------------------------------------------------------------------------
    // 10. GPT Follow-Up Probes (#54: 4 Common Timing & Recovery Edge Cases)
    // -------------------------------------------------------------------------

    @Test
    void gptProbe1_stageRetainedActiveDeltasNeverOverwritesNewerLiveDeltaInBeat() throws Exception {
        Path storeDir = tmp.resolve("gpt-probe-1");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();

            V22Codec.ColumnPayload v2Col = sampleColumn(5, 0, "minecraft:iron_block", "minecraft:stone");
            V22Codec.ColumnPayload v3Col = sampleColumn(5, 0, "minecraft:diamond_block", "minecraft:obsidian");
            long h2 = V22Codec.encodeDelta(v2Col, 3).hash64();
            long h3 = V22Codec.encodeDelta(v3Col, 3).hash64();
            assertNotEquals(h2, h3);

            // 1. v2 was active when compaction took its retainedActiveDeltas snapshot
            assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, v2Col));
            pipeline.flushReadyBeat();
            assertEquals(h2, store.getActiveDeltaHash(DIM_OVERWORLD, 5, 0));

            // 2. Before compaction worker enters beatLock, live player modifies (5, 0) -> v3!
            assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, v3Col));
            assertEquals(h3, store.getActiveDeltaHash(DIM_OVERWORLD, 5, 0));

            // 3. Compaction worker now stages its stale retained snapshot (5, 0 -> h2):
            //    MUST NOT overwrite h3 in readyDeltasByDim!
            pipeline.stageRetainedActiveDeltasForTest(
                    DIM_OVERWORLD, List.of(new BridgeControlWire.DeltaItem(5, 0, h2)));

            List<BridgeControlWire.Beat15sUpdate> beat = pipeline.flushReadyBeat();
            assertEquals(1, beat.size());
            assertEquals(1, beat.get(0).deltas().size());
            assertEquals(h3, beat.get(0).deltas().get(0).colHash64(),
                    "Broadcast delta hash MUST match latest store active hash h3, never regressing to stale h2!");

            // 4. Also verify that if (9, 0) has NO active delta in store (0L), stale retained item is ignored
            pipeline.stageRetainedActiveDeltasForTest(
                    DIM_OVERWORLD, List.of(new BridgeControlWire.DeltaItem(9, 0, 0x12345678L)));
            assertTrue(pipeline.flushReadyBeat().isEmpty(),
                    "Stale retained delta whose slot is no longer active in store MUST NOT be staged");
        }
    }

    @Test
    void gptProbe2_abandonedUnscheduledDirtyChunkUnblocksColdMcaBackfillWhileActiveProtects() throws Exception {
        Path storeDir = tmp.resolve("gpt-probe-2");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();

            // 1. Chunk (10, 10) is marked dirty, so genuinely active capture blocks cold backfill
            long seqBefore = pipeline.currentLiveColumnSeq(DIM_OVERWORLD, 10, 10);
            assertEquals(0L, seqBefore);
            pipeline.markDirty(DIM_OVERWORLD, 10, 10);
            assertTrue(pipeline.hasLiveColumnActivity(DIM_OVERWORLD, 10, 10));
            assertTrue(pipeline.currentLiveColumnSeq(DIM_OVERWORLD, 10, 10) > seqBefore);

            assertFalse(pipeline.encodeAndCommitColdColumn(
                    epoch, DIM_OVERWORLD, sampleColumn(10, 10, "minecraft:dirt", "minecraft:stone"), seqBefore),
                    "In-progress dirty chunk MUST block stale cold single-column commit");
            assertFalse(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 0, 0, List.of(sampleColumn(10, 10, "minecraft:dirt", "minecraft:stone"))),
                    "In-progress dirty chunk MUST be skipped by cold Base batch");

            // 2. Tick polls (10, 10), finds chunk already unloaded before capture, and calls releaseUnscheduled(false)
            List<V22PublishPipeline.ColumnKey> polled = pipeline.pollDirtyBatch(8, k -> true);
            assertEquals(1, polled.size());
            assertTrue(pipeline.hasLiveColumnActivity(DIM_OVERWORLD, 10, 10));

            pipeline.releaseUnscheduled(polled.get(0), false);
            assertEquals(0, pipeline.pendingDirtyCount());
            assertFalse(pipeline.hasLiveColumnActivity(DIM_OVERWORLD, 10, 10),
                    "Abandoned unscheduled capture MUST clear live activity blocker!");
            assertFalse(store.hasPublishedColumn(DIM_OVERWORLD, 10, 10));

            // 3. Subsequent cold .mca backfill for (10, 10) MUST now succeed!
            long seqAfterUnload = pipeline.currentLiveColumnSeq(DIM_OVERWORLD, 10, 10);
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 0, 0, List.of(sampleColumn(10, 10, "minecraft:oak_planks", "minecraft:stone"))),
                    "Cold Base batch MUST succeed once abandoned live capture exited without publishing!");
            assertTrue(store.hasPublishedColumn(DIM_OVERWORLD, 10, 10));

            // Also verify single-column cold backfill after abandoned markDirty on (11, 10)
            pipeline.markDirty(DIM_OVERWORLD, 11, 10);
            var polled2 = pipeline.pollDirtyBatch(8, k -> true);
            pipeline.releaseUnscheduled(polled2.get(0), false);
            long obs11 = pipeline.currentLiveColumnSeq(DIM_OVERWORLD, 11, 10);
            assertEquals(0L, obs11);
            assertTrue(pipeline.encodeAndCommitColdColumn(
                    epoch, DIM_OVERWORLD, sampleColumn(11, 10, "minecraft:sand", "minecraft:sandstone"), obs11),
                    "Cold single-column commit MUST also succeed after abandoned markDirty!");
        }
    }

    @Test
    void gptProbe3_compactionCandidateSurvives15sBeatDuring30sFailureBackoffAndCompactsAt31s() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000_000L);
        Path storeDir = tmp.resolve("gpt-probe-3");
        try (V22RegionStore store = new V22RegionStore(storeDir, TimeUnit.MINUTES.toNanos(10), fakeClock::get)) {
            V22BaseCompactor compactor = new V22BaseCompactor(store, 4, 3, fakeClock::get);
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 2, "")) {
                long epoch = store.currentEpoch();

                // Seed initial Base so we can trigger a recoverable missing-file compaction failure
                V22Codec.EncodedBlob initBase = V22Codec.encodeBase(
                        V22BaseCompactor.buildMergedBase(0, 0, null,
                                Map.of(0, sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"))), 3);
                Path initBasePath = store.baseFilePath(DIM_OVERWORLD, 0, 0, initBase.hash64());
                store.putBaseDirect(epoch, DIM_OVERWORLD, 0, 0, initBase, new long[]{1L, 0L, 0L, 0L});
                byte[] savedBaseBytes = Files.readAllBytes(initBasePath);

                for (int i = 0; i < 4; i++) {
                    assertTrue(pipeline.encodeAndCommitDirect(
                            epoch, DIM_OVERWORLD, sampleColumn(i, 0, "minecraft:gold_block", "minecraft:stone")));
                }

                // Temporarily remove initBase file so Beat 1's post-beat compaction fails into 30s backoff!
                Files.delete(initBasePath);
                pipeline.flushReadyBeat(); // t = 0s: flushes 4 deltas & schedules compaction -> FAILS (30s backoff)
                assertTrue(pipeline.awaitIdle(3_000L));
                assertEquals(4, store.activeDeltaCountTotal());
                assertEquals(1, pipeline.compactionCandidateCountForTest(),
                        "Failed compaction must re-queue region in compactionCandidates");

                // t = +15s (Beat 2, still inside 30s backoff!): flushReadyBeat MUST NOT lose compactionCandidates!
                fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(15));
                pipeline.flushReadyBeat();
                assertTrue(pipeline.awaitIdle(3_000L));
                assertEquals(1, pipeline.compactionCandidateCountForTest(),
                        "Cooling-down region MUST remain in compactionCandidates across the 15s beat!");

                // Restore underlying Base file, advance to t = +31s (> 30s backoff) with ZERO new deltas!
                Files.write(initBasePath, savedBaseBytes);
                fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(16)); // total +31s
                pipeline.flushReadyBeat(); // triggers delayed compaction now that 30s backoff expired!
                assertTrue(pipeline.awaitIdle(5_000L));

                assertEquals(0, store.activeDeltaCountTotal(),
                        "Retained candidate MUST automatically compact once 30s backoff expires!");
                List<BridgeControlWire.Beat15sUpdate> mergeBeat = pipeline.flushReadyBeat();
                assertEquals(1, mergeBeat.size());
                assertEquals(1, mergeBeat.get(0).merges().size());
                assertNotEquals(initBase.hash64(), mergeBeat.get(0).merges().get(0).newBaseHash64());
            }
        }
    }

    @Test
    void gptProbe4_deltaAndBaseABAReuseRefreshesMtimeSoIndexRebuildPicksTrueLatestA() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-aba", "world-aba", 1L, "0123456789abcdef");
        Path baseRoot = tmp.resolve("gpt-probe-4");

        V22Codec.EncodedBlob deltaA = V22Codec.encodeDelta(
                sampleColumn(3, 4, "minecraft:oak_planks", "minecraft:stone"), 3);
        V22Codec.EncodedBlob deltaB = V22Codec.encodeDelta(
                sampleColumn(3, 4, "minecraft:cobblestone", "minecraft:stone"), 3);
        assertNotEquals(deltaA.hash64(), deltaB.hash64());

        V22Codec.EncodedBlob base1 = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(1, 0, null,
                        Map.of(0, sampleColumn(16, 0, "minecraft:sand", "minecraft:stone"))), 3);
        V22Codec.EncodedBlob base2 = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(1, 0, null,
                        Map.of(0, sampleColumn(16, 0, "minecraft:red_sand", "minecraft:stone"))), 3);
        assertNotEquals(base1.hash64(), base2.hash64());

        Path activeDir;
        try (V22RegionStore store = V22RegionStore.open(baseRoot, id, 600L)) {
            activeDir = store.rootDir();

            // A -> B -> A on chunk (3, 4), where B even has a +5s higher mtime before A is re-applied!
            assertTrue(store.putDelta(DIM_OVERWORLD, 3, 4, deltaA).writtenOrChanged());
            Path pathA = store.deltaFilePath(DIM_OVERWORLD, 3, 4, deltaA.hash64());
            Path pathB = store.deltaFilePath(DIM_OVERWORLD, 3, 4, deltaB.hash64());

            assertTrue(store.putDelta(DIM_OVERWORLD, 3, 4, deltaB).writtenOrChanged());
            Files.setLastModifiedTime(pathB,
                    java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000L));

            // Re-commit deltaA while old pathA still sits on disk in 10-minute grace!
            assertTrue(store.putDelta(DIM_OVERWORLD, 3, 4, deltaA).writtenOrChanged());
            assertTrue(Files.getLastModifiedTime(pathA).toMillis() > Files.getLastModifiedTime(pathB).toMillis(),
                    "Reused file A MUST have its mtime bumped strictly above displaced file B!");

            // Same A -> B -> A sequence for Base1 -> Base2 -> Base1 in region (1, 0)
            store.putBaseDirect(DIM_OVERWORLD, 1, 0, base1, new long[]{1L, 0L, 0L, 0L});
            store.putBaseDirect(DIM_OVERWORLD, 1, 0, base2, new long[]{1L, 0L, 0L, 0L});
            Path b2Path = store.baseFilePath(DIM_OVERWORLD, 1, 0, base2.hash64());
            Files.setLastModifiedTime(b2Path,
                    java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000L));
            store.putBaseDirect(DIM_OVERWORLD, 1, 0, base1, new long[]{1L, 0L, 0L, 0L});
        }

        // Normal close wrote index.bin and truncated commit.log to 0 bytes;
        // now delete index.bin to force pure directory-scan rebuild!
        Files.delete(activeDir.resolve(V22RegionStore.INDEX_FILE_NAME));
        assertEquals(0L, Files.size(activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME)));

        try (V22RegionStore rebuilt = V22RegionStore.open(baseRoot, id, 600L)) {
            assertEquals(deltaA.hash64(), rebuilt.getActiveDeltaHash(DIM_OVERWORLD, 3, 4),
                    "Directory-scan rebuild after A->B->A MUST recover A, never obsolete B!");
            var reg10 = rebuilt.snapshotRegion(DIM_OVERWORLD, 1, 0);
            assertNotNull(reg10);
            assertEquals(base1.hash64(), reg10.baseHash64(),
                    "Directory-scan rebuild after Base1->Base2->Base1 MUST recover Base1, never obsolete Base2!");
        }
    }

    // -------------------------------------------------------------------------
    // 11. GPT 6.2 Astra Final 2 Probes (Out-of-Order Base Staging & Replay ABA Mtime)
    // -------------------------------------------------------------------------

    @Test
    void gptProbe5_outOfOrderBaseStagingNeverOverwritesNewerStoreBaseInReadyMerges() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-base-order", "world-order", 1L, "0123456789abcdef");
        Path baseRoot = tmp.resolve("gpt-probe-5");

        V22Codec.EncodedBlob base1 = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:iron_block", "minecraft:stone"))), 3);
        V22Codec.EncodedBlob base2 = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:diamond_block", "minecraft:stone"))), 3);
        assertNotEquals(base1.hash64(), base2.hash64());

        try (V22RegionStore store = V22RegionStore.open(baseRoot, id, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 4, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();

            // Sub-probe A: Task 1 commits 0 -> Base1, Task 2 commits Base1 -> Base2 & stages under beatLock FIRST;
            // then delayed Task 1 wakes up and tries to stage stale (0 -> Base1).
            assertTrue(store.putBaseDirect(epoch, DIM_OVERWORLD, 0, 0, base1, new long[]{1L, 0L, 0L, 0L}).committed());
            assertTrue(store.putBaseDirect(epoch, DIM_OVERWORLD, 0, 0, base2, new long[]{1L, 0L, 0L, 0L}).committed());
            assertEquals(base2.hash64(), store.getBaseHash(DIM_OVERWORLD, 0, 0));

            var task2Merge = new BridgeControlWire.BaseMergeItem(
                    0, 0, base1.hash64(), base2.hash64(), new short[]{0}, new long[]{111L});
            var delayedTask1Merge = new BridgeControlWire.BaseMergeItem(
                    0, 0, 0L, base1.hash64(), new short[0], new long[0]);

            pipeline.stageBaseMergeForTest(DIM_OVERWORLD, task2Merge);
            pipeline.stageBaseMergeForTest(DIM_OVERWORLD, delayedTask1Merge);

            List<BridgeControlWire.Beat15sUpdate> beatA = pipeline.flushReadyBeat();
            assertEquals(1, beatA.size());
            assertEquals(1, beatA.get(0).merges().size());
            assertEquals(base2.hash64(), beatA.get(0).merges().get(0).newBaseHash64(),
                    "Delayed Task 1 (0 -> Base1) MUST NOT overwrite Task 2's newer (Base1 -> Base2)!");
            assertEquals(base1.hash64(), beatA.get(0).merges().get(0).oldBaseHash64());

            // Sub-probe B: Both Task 1 and Task 2 committed to store (store == Base2),
            // delayed Task 1 acquires beatLock BEFORE Task 2 acquires beatLock.
            pipeline.stageBaseMergeForTest(DIM_OVERWORLD, delayedTask1Merge);
            assertTrue(pipeline.flushReadyBeat().isEmpty(),
                    "Stale Base notification whose newBaseHash != store.getBaseHash MUST be dropped!");
            pipeline.stageBaseMergeForTest(DIM_OVERWORLD, task2Merge);
            List<BridgeControlWire.Beat15sUpdate> beatB = pipeline.flushReadyBeat();
            assertEquals(1, beatB.size());
            assertEquals(base2.hash64(), beatB.get(0).merges().get(0).newBaseHash64());

            // Sub-probe C: ABA Base sequence (0 -> Base1 -> Base2 -> Base1) where Task 3 already staged
            // (Base2 -> Base1, absorbed=[1]), and delayed Task 1 (0 -> Base1) wakes up afterwards.
            assertTrue(store.putBaseDirect(epoch, DIM_OVERWORLD, 0, 0, base1, new long[]{1L, 0L, 0L, 0L}).committed());
            var task3AbaMerge = new BridgeControlWire.BaseMergeItem(
                    0, 0, base2.hash64(), base1.hash64(), new short[]{1}, new long[]{222L});
            pipeline.stageBaseMergeForTest(DIM_OVERWORLD, task3AbaMerge);
            pipeline.stageBaseMergeForTest(DIM_OVERWORLD, delayedTask1Merge);

            List<BridgeControlWire.Beat15sUpdate> beatC = pipeline.flushReadyBeat();
            assertEquals(1, beatC.size());
            assertEquals(base1.hash64(), beatC.get(0).merges().get(0).newBaseHash64());
            assertEquals(base2.hash64(), beatC.get(0).merges().get(0).oldBaseHash64(),
                    "Delayed Task 1 (0 -> Base1) MUST NOT clobber Task 3's newer ABA (Base2 -> Base1)!");
            assertArrayEquals(new short[]{1}, beatC.get(0).merges().get(0).absorbedIndices());

            // Sub-probe D: Live concurrent compaction + cold encodeAndCommitBaseBatch on region (2, 0)
            for (int i = 0; i < 4; i++) {
                assertTrue(pipeline.encodeAndCommitDirect(
                        epoch, DIM_OVERWORLD, sampleColumn(32 + i, 0, "minecraft:copper_block", "minecraft:stone")));
            }
            pipeline.flushReadyBeat(); // schedules background compaction on compactPool
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 2, 0,
                    List.of(sampleColumn(40, 0, "minecraft:amethyst_block", "minecraft:stone"))));
            assertTrue(pipeline.awaitIdle(5_000L));

            List<BridgeControlWire.Beat15sUpdate> beatD = pipeline.flushReadyBeat();
            assertEquals(1, beatD.size());
            assertEquals(1, beatD.get(0).merges().size());
            assertEquals(store.getBaseHash(DIM_OVERWORLD, 2, 0), beatD.get(0).merges().get(0).newBaseHash64(),
                    "Concurrent compaction + cold Base batch MUST broadcast the exact final Base in store!");
        }
    }

    @Test
    void gptProbe6_commitLogReplayOfBaseABAPreservesRetainedActiveDeltaAcrossSubsequentIndexLoss() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-replay-aba", "world-replay-aba", 1L, "fedcba9876543210");

        V22Codec.EncodedBlob baseA = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:sandstone", "minecraft:stone"))), 3);
        V22Codec.EncodedBlob baseB = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:red_sandstone", "minecraft:stone"))), 3);
        V22Codec.EncodedBlob retainedDeltaD = V22Codec.encodeDelta(
                sampleColumn(2, 3, "minecraft:SEA_LANTERN".toLowerCase(), "minecraft:stone"), 3);
        V22Codec.EncodedBlob absorbedD0 = V22Codec.encodeDelta(
                sampleColumn(0, 0, "minecraft:coal_block", "minecraft:stone"), 3);
        V22Codec.EncodedBlob absorbedD1 = V22Codec.encodeDelta(
                sampleColumn(1, 0, "minecraft:lapis_block", "minecraft:stone"), 3);

        // 1) Sub-probe A: LOG_OP_PUT_BASE_DIRECT replay of Base A -> Base B -> Base A with retained active Delta D
        Path rootDirect = tmp.resolve("gpt-probe-6-direct");
        Path activeDirDirect;
        {
            V22RegionStore unclosed = V22RegionStore.open(rootDirect, id, 600L);
            activeDirDirect = unclosed.rootDir();
            unclosed.putBaseDirect(DIM_OVERWORLD, 0, 0, baseA, new long[]{1L, 0L, 0L, 0L});
            unclosed.saveIndexIfDirty(); // writes index.bin (only Base A) and truncates commit.log

            // Post-snapshot mutations (only in commit.log before crash!): Delta D, then Base B, then Base A again!
            assertTrue(unclosed.putDelta(DIM_OVERWORLD, 2, 3, retainedDeltaD).writtenOrChanged());
            unclosed.putBaseDirect(DIM_OVERWORLD, 0, 0, baseB, new long[]{1L, 0L, 0L, 0L});
            unclosed.putBaseDirect(DIM_OVERWORLD, 0, 0, baseA, new long[]{1L, 0L, 0L, 0L});
            assertTrue(Files.size(activeDirDirect.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME)) > 0L);
        }

        Thread.sleep(15L); // advance wall-clock before Restart 1 replays commit.log

        try (V22RegionStore restart1 = V22RegionStore.open(rootDirect, id, 600L)) {
            assertEquals(baseA.hash64(), restart1.getBaseHash(DIM_OVERWORLD, 0, 0));
            assertEquals(retainedDeltaD.hash64(), restart1.getActiveDeltaHash(DIM_OVERWORLD, 2, 3));

            long mtimeBaseA = Files.getLastModifiedTime(
                    restart1.baseFilePath(DIM_OVERWORLD, 0, 0, baseA.hash64())).toMillis();
            long mtimeBaseB = Files.getLastModifiedTime(
                    restart1.baseFilePath(DIM_OVERWORLD, 0, 0, baseB.hash64())).toMillis();
            long mtimeDeltaD = Files.getLastModifiedTime(
                    restart1.deltaFilePath(DIM_OVERWORLD, 2, 3, retainedDeltaD.hash64())).toMillis();
            assertTrue(mtimeBaseA > mtimeBaseB, "Replayed Base A mtime must be strictly > displaced Base B mtime");
            assertTrue(mtimeDeltaD > mtimeBaseA,
                    "Retained active Delta D mtime MUST be bumped strictly > replayed Base A mtime!");
        }

        // Simulate Restart 2 with deleted index.bin (commit.log was already truncated to 0 bytes on Restart 1!)
        Files.delete(activeDirDirect.resolve(V22RegionStore.INDEX_FILE_NAME));
        assertEquals(0L, Files.size(activeDirDirect.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME)));

        try (V22RegionStore restart2 = V22RegionStore.open(rootDirect, id, 600L)) {
            assertEquals(baseA.hash64(), restart2.getBaseHash(DIM_OVERWORLD, 0, 0),
                    "Pure directory-scan rebuild MUST select Base A over displaced Base B!");
            assertEquals(retainedDeltaD.hash64(), restart2.getActiveDeltaHash(DIM_OVERWORLD, 2, 3),
                    "Pure directory-scan rebuild MUST preserve retained active Delta D after commit.log ABA replay!");
        }

        // 2) Sub-probe B: LOG_OP_COMMIT_COMPACTED replay of Base A -> Base B -> Base A with BOTH absorbed & retained Deltas
        Path rootCompacted = tmp.resolve("gpt-probe-6-compacted");
        Path activeDirCompacted;
        {
            V22RegionStore unclosed = V22RegionStore.open(rootCompacted, id, 600L);
            activeDirCompacted = unclosed.rootDir();
            long ep = unclosed.currentEpoch();
            unclosed.putBaseDirect(ep, DIM_OVERWORLD, 0, 0, baseA, new long[]{1L, 0L, 0L, 0L});
            unclosed.saveIndexIfDirty();

            // Post-snapshot in commit.log: retained Delta D at (2,3) + absorbed D0/D1 compacted through A -> B -> A!
            assertTrue(unclosed.putDelta(ep, DIM_OVERWORLD, 2, 3, retainedDeltaD).writtenOrChanged());
            assertTrue(unclosed.putDelta(ep, DIM_OVERWORLD, 0, 0, absorbedD0).writtenOrChanged());
            assertTrue(unclosed.putDelta(ep, DIM_OVERWORLD, 1, 0, absorbedD1).writtenOrChanged());
            assertNotNull(unclosed.commitCompactedBase(
                    ep, DIM_OVERWORLD, 0, 0, baseA.hash64(), baseB, new long[]{3L, 0L, 0L, 0L},
                    Map.of(0, absorbedD0.hash64())));
            assertNotNull(unclosed.commitCompactedBase(
                    ep, DIM_OVERWORLD, 0, 0, baseB.hash64(), baseA, new long[]{3L, 0L, 0L, 0L},
                    Map.of(1, absorbedD1.hash64())));
        }

        Thread.sleep(15L);

        try (V22RegionStore restart1 = V22RegionStore.open(rootCompacted, id, 600L)) {
            assertEquals(baseA.hash64(), restart1.getBaseHash(DIM_OVERWORLD, 0, 0));
            assertEquals(retainedDeltaD.hash64(), restart1.getActiveDeltaHash(DIM_OVERWORLD, 2, 3));
            assertEquals(0L, restart1.getActiveDeltaHash(DIM_OVERWORLD, 0, 0));
            assertEquals(0L, restart1.getActiveDeltaHash(DIM_OVERWORLD, 1, 0));
        }

        Files.delete(activeDirCompacted.resolve(V22RegionStore.INDEX_FILE_NAME));
        assertEquals(0L, Files.size(activeDirCompacted.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME)));

        try (V22RegionStore restart2 = V22RegionStore.open(rootCompacted, id, 600L)) {
            assertEquals(baseA.hash64(), restart2.getBaseHash(DIM_OVERWORLD, 0, 0));
            assertEquals(retainedDeltaD.hash64(), restart2.getActiveDeltaHash(DIM_OVERWORLD, 2, 3),
                    "Retained active Delta D MUST survive pure directory-scan rebuild after compacted ABA replay!");
            assertEquals(0L, restart2.getActiveDeltaHash(DIM_OVERWORLD, 0, 0),
                    "Absorbed Delta D0 MUST remain filtered out as a pre-Base grace file!");
            assertEquals(0L, restart2.getActiveDeltaHash(DIM_OVERWORLD, 1, 0),
                    "Absorbed Delta D1 MUST remain filtered out as a pre-Base grace file!");
        }
    }

    // -------------------------------------------------------------------------
    // 12. Dedicated 64 KiB Control-Frame Headroom Under 32 MiB+ Data Backpressure (#80)
    // -------------------------------------------------------------------------

    @Test
    void subServerTunnelReservesDedicatedHeadroomForControlFramesWhenDataQueueIsFull() throws Exception {
        // 1. Unit checks: control vs data classification & 64 KiB cap
        assertTrue(SubServerTunnelService.ConnectionState.isPriorityControlFrame(
                new TunnelWireCodec.Heartbeat(1L)));
        assertTrue(SubServerTunnelService.ConnectionState.isPriorityControlFrame(
                new TunnelWireCodec.BlobNotFound(1L, true)));
        assertFalse(SubServerTunnelService.ConnectionState.isPriorityControlFrame(
                new TunnelWireCodec.BlobResp(1L, 0x11L, new byte[V22Codec.HEADER_BYTES])));

        assertTrue(SubServerTunnelService.ConnectionState.canAdmitControlPayloadBytes(0L, 11));
        assertTrue(SubServerTunnelService.ConnectionState.canAdmitControlPayloadBytes(
                SubServerTunnelService.MAX_PENDING_CONTROL_BYTES - 11L, 11));
        assertFalse(SubServerTunnelService.ConnectionState.canAdmitControlPayloadBytes(
                SubServerTunnelService.MAX_PENDING_CONTROL_BYTES - 10L, 11));

        // 2. Live wire verification: when pendingBytes is at 32 MiB (or 50 MiB jumbo Base in flight),
        //    BlobResp is backpressured -> BlobNotFound(reqId, overloaded=true), BlobNotFound(reqId, false),
        //    and Heartbeat STILL transmit immediately so Bridge returns 503/404 in milliseconds instead of 10s!
        String secretStr = "0123456789abcdef_backpressure_ctrl";
        byte[] secretBytes = secretStr.getBytes(StandardCharsets.UTF_8);
        CdnIdentity id = new CdnIdentity("mctg", "surv-bp", "world-bp", 1L, "00000000000000aa");
        Path storeRoot = tmp.resolve("tunnel-ctrl-headroom");

        V22Codec.EncodedBlob baseBlob = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:gold_block", "minecraft:stone"))), 3);

        try (V22RegionStore store = V22RegionStore.open(storeRoot, id, 600L);
             ServerSocket mockBridge = new ServerSocket()) {
            store.putBaseDirect(DIM_OVERWORLD, 0, 0, baseBlob, new long[]{1L, 0L, 0L, 0L});

            mockBridge.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = mockBridge.getLocalPort();

            CountDownLatch authedLatch = new CountDownLatch(1);
            java.util.concurrent.CompletableFuture<Socket> acceptedSocketFuture =
                    new java.util.concurrent.CompletableFuture<>();

            Thread handshakeThread = new Thread(() -> {
                try {
                    Socket sock = mockBridge.accept();
                    sock.setSoTimeout(3_000);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();
                    performServerWsHandshake(in, out);
                    byte[] helloRaw = readMaskedWsBinaryFrame(in);
                    var hello = (TunnelWireCodec.HelloAuth) TunnelWireCodec.decode(helloRaw);
                    String ackNonce = TunnelWireCodec.randomNonce(16);
                    String ackMac = TunnelWireCodec.computeHelloAckHmacHex(
                            secretBytes, hello.identity(), hello.nonce(), ackNonce, true, "http://cdn.local", true);
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, "http://cdn.local", true)));
                    acceptedSocketFuture.complete(sock);
                } catch (Throwable t) {
                    acceptedSocketFuture.completeExceptionally(t);
                }
            });
            handshakeThread.setDaemon(true);
            handshakeThread.start();

            TestSubConfig cfg = new TestSubConfig();
            cfg.enabled = true;
            cfg.clusterId = "mctg";
            cfg.serverId = "surv-bp";
            cfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + SubServerTunnelService.TUNNEL_PATH;
            cfg.tunnelSharedSecret = secretStr;

            try (SubServerTunnelService tunnel = new SubServerTunnelService(
                    cfg, id, store, "test-bp", System::nanoTime, TimeUnit.SECONDS.toNanos(45))) {
                tunnel.setOnAuthenticatedListener((url, req) -> authedLatch.countDown());
                tunnel.start();
                assertTrue(authedLatch.await(5, TimeUnit.SECONDS));

                try (Socket bridgeSock = acceptedSocketFuture.get(5, TimeUnit.SECONDS)) {
                    InputStream in = bridgeSock.getInputStream();
                    OutputStream out = bridgeSock.getOutputStream();

                    SubServerTunnelService.ConnectionState conn = tunnel.activeConnectionForTest();
                    assertNotNull(conn);

                    // Simulate 32 MiB multi-frame saturation: existing Base pull MUST fast-fail with overloaded=true!
                    conn.pendingBytes.set(SubServerTunnelService.MAX_PENDING_OUTBOUND_BYTES);
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(701L, V22Codec.KIND_BASE, DIM_OVERWORLD, 0, 0, baseBlob.hash64())));

                    TunnelWireCodec.Frame f1 = nextNonHeartbeatOrMatchingFrame(in, 701L, -1L);
                    var nfOverloaded = assertInstanceOf(TunnelWireCodec.BlobNotFound.class, f1);
                    assertEquals(701L, nfOverloaded.requestId());
                    assertTrue(nfOverloaded.overloaded(),
                            "Backpressured BlobResp MUST immediately deliver BlobNotFound(overloaded=true)!");

                    // Simulate 50 MiB single jumbo .v22r in flight (> 32 MiB!): both missing-blob 404 and Heartbeat STILL pass!
                    conn.pendingBytes.set(50L * 1024L * 1024L);
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(702L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 9, 9, 0x123456789ABCDEF0L)));
                    TunnelWireCodec.Frame f2 = nextNonHeartbeatOrMatchingFrame(in, 702L, -1L);
                    var nfMissing = assertInstanceOf(TunnelWireCodec.BlobNotFound.class, f2);
                    assertEquals(702L, nfMissing.requestId());
                    assertFalse(nfMissing.overloaded());

                    assertTrue(conn.sendFrame(new TunnelWireCodec.Heartbeat(987654321L), null),
                            "Heartbeat MUST succeed via dedicated control headroom even with 50 MiB data pending!");
                    TunnelWireCodec.Frame f3 = nextNonHeartbeatOrMatchingFrame(in, -1L, 987654321L);
                    var hb = assertInstanceOf(TunnelWireCodec.Heartbeat.class, f3);
                    assertEquals(987654321L, hb.epochMillis());

                    // Clear simulated data backlog -> full BlobResp resumes immediately!
                    conn.pendingBytes.set(0L);
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(703L, V22Codec.KIND_BASE, DIM_OVERWORLD, 0, 0, baseBlob.hash64())));
                    TunnelWireCodec.Frame f4 = nextNonHeartbeatOrMatchingFrame(in, 703L, -1L);
                    var resp = assertInstanceOf(TunnelWireCodec.BlobResp.class, f4);
                    assertEquals(703L, resp.requestId());
                    assertEquals(baseBlob.hash64(), resp.hash64());
                }
            }
        }
    }

    private static TunnelWireCodec.Frame nextNonHeartbeatOrMatchingFrame(
            InputStream in, long expectedReqId, long expectedHeartbeatMs) throws Exception {
        for (int i = 0; i < 8; i++) {
            TunnelWireCodec.Frame f = TunnelWireCodec.decode(readMaskedWsBinaryFrame(in));
            if (expectedHeartbeatMs >= 0L) {
                if (f instanceof TunnelWireCodec.Heartbeat hb && hb.epochMillis() == expectedHeartbeatMs) {
                    return f;
                }
            } else if (!(f instanceof TunnelWireCodec.Heartbeat)) {
                return f;
            }
        }
        throw new AssertionError("Did not receive expected frame (reqId=" + expectedReqId + ")");
    }

    @Test
    void subServerTunnelPriorityControlQueueJumpsAheadOfBackloggedTerrainFrames() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "surv-prio", "world-prio", 1L, "00000000000000bb");
        byte[] dummyWire = V22Codec.encodeDelta(sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"), 3).wireBytes();

        var terrain1 = new TunnelWireCodec.BlobResp(1L, 0x101L, dummyWire);
        var terrain2 = new TunnelWireCodec.BlobResp(2L, 0x102L, dummyWire);
        var terrain3 = new TunnelWireCodec.BlobResp(3L, 0x103L, dummyWire);
        var heartbeat = new TunnelWireCodec.Heartbeat(777_000L);
        var notFoundOverloaded = new TunnelWireCodec.BlobNotFound(99L, true);

        // 1) Exact #91 probe: pause Terrain 1 in flight -> enqueue Terrain 2 then Heartbeat -> release Terrain 1
        //    -> wire send order MUST strictly be [Terrain 1, Heartbeat, Terrain 2]!
        List<TunnelWireCodec.Frame> sentOrder1 = Collections.synchronizedList(new ArrayList<>());
        var gate1 = new java.util.concurrent.CompletableFuture<java.net.http.WebSocket>();
        AtomicInteger callSeq1 = new AtomicInteger(0);
        java.net.http.WebSocket[] wsRef1 = new java.net.http.WebSocket[1];
        wsRef1[0] = (java.net.http.WebSocket) java.lang.reflect.Proxy.newProxyInstance(
                java.net.http.WebSocket.class.getClassLoader(),
                new Class<?>[]{java.net.http.WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOutputClosed", "isInputClosed" -> false;
                    case "abort" -> null;
                    case "sendBinary" -> {
                        java.nio.ByteBuffer buf = (java.nio.ByteBuffer) args[0];
                        byte[] copy = new byte[buf.remaining()];
                        buf.get(copy);
                        sentOrder1.add(TunnelWireCodec.decode(copy));
                        int idx = callSeq1.incrementAndGet();
                        yield idx == 1 ? gate1 : java.util.concurrent.CompletableFuture.completedFuture(wsRef1[0]);
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        var conn1 = new SubServerTunnelService.ConnectionState(wsRef1[0], null, "nonce", id, 1L, System.nanoTime());
        assertTrue(conn1.sendFrame(terrain1, null));
        assertEquals(1, sentOrder1.size(), "Terrain 1 must be in flight immediately");

        // Enqueue Terrain 2 FIRST, then Heartbeat SECOND while Terrain 1 is paused on gate1:
        assertTrue(conn1.sendFrame(terrain2, null));
        assertTrue(conn1.sendFrame(heartbeat, null));
        assertEquals(1, sentOrder1.size(), "Neither queued frame may transmit before Terrain 1 finishes");
        assertEquals(1, conn1.dataSendQueue.size());
        assertEquals(1, conn1.controlSendQueue.size());

        // Release Terrain 1 -> Heartbeat MUST preempt Terrain 2!
        gate1.complete(wsRef1[0]);

        assertEquals(3, sentOrder1.size());
        assertEquals(1L, assertInstanceOf(TunnelWireCodec.BlobResp.class, sentOrder1.get(0)).requestId());
        assertEquals(777_000L, assertInstanceOf(TunnelWireCodec.Heartbeat.class, sentOrder1.get(1)).epochMillis(),
                "Heartbeat MUST jump ahead of queued Terrain 2!");
        assertEquals(2L, assertInstanceOf(TunnelWireCodec.BlobResp.class, sentOrder1.get(2)).requestId());
        assertEquals(0L, conn1.pendingBytes.get());
        assertEquals(0L, conn1.pendingControlBytes.get());
        assertTrue(conn1.controlSendQueue.isEmpty());
        assertTrue(conn1.dataSendQueue.isEmpty());

        // 2) Step-by-step asynchronous NIO completion across 5 frames:
        //    pause Terrain 1 -> enqueue Terrain 2, Terrain 3, Heartbeat, BlobNotFound(overloaded=true)
        //    -> release each send future asynchronously -> order MUST be [Terrain 1, Heartbeat, BlobNotFound, Terrain 2, Terrain 3]!
        List<TunnelWireCodec.Frame> sentOrder2 = Collections.synchronizedList(new ArrayList<>());
        List<java.util.concurrent.CompletableFuture<java.net.http.WebSocket>> gates2 =
                Collections.synchronizedList(new ArrayList<>());
        java.net.http.WebSocket[] wsRef2 = new java.net.http.WebSocket[1];
        wsRef2[0] = (java.net.http.WebSocket) java.lang.reflect.Proxy.newProxyInstance(
                java.net.http.WebSocket.class.getClassLoader(),
                new Class<?>[]{java.net.http.WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOutputClosed", "isInputClosed" -> false;
                    case "abort" -> null;
                    case "sendBinary" -> {
                        java.nio.ByteBuffer buf = (java.nio.ByteBuffer) args[0];
                        byte[] copy = new byte[buf.remaining()];
                        buf.get(copy);
                        sentOrder2.add(TunnelWireCodec.decode(copy));
                        var g = new java.util.concurrent.CompletableFuture<java.net.http.WebSocket>();
                        gates2.add(g);
                        yield g;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        var conn2 = new SubServerTunnelService.ConnectionState(wsRef2[0], null, "nonce2", id, 1L, System.nanoTime());
        assertTrue(conn2.sendFrame(terrain1, null));
        assertTrue(conn2.sendFrame(terrain2, null));
        assertTrue(conn2.sendFrame(terrain3, null));
        assertTrue(conn2.sendFrame(heartbeat, null));
        assertTrue(conn2.sendFrame(notFoundOverloaded, null));

        ExecutorService nioSim = Executors.newSingleThreadExecutor();
        try {
            for (int step = 0; step < 5; step++) {
                final int idx = step;
                assertEquals(idx + 1, gates2.size());
                nioSim.submit(() -> gates2.get(idx).complete(wsRef2[0])).get(3, TimeUnit.SECONDS);
            }
        } finally {
            nioSim.shutdownNow();
        }

        assertEquals(5, sentOrder2.size());
        assertEquals(1L, assertInstanceOf(TunnelWireCodec.BlobResp.class, sentOrder2.get(0)).requestId());
        assertEquals(777_000L, assertInstanceOf(TunnelWireCodec.Heartbeat.class, sentOrder2.get(1)).epochMillis());
        var nf = assertInstanceOf(TunnelWireCodec.BlobNotFound.class, sentOrder2.get(2));
        assertEquals(99L, nf.requestId());
        assertTrue(nf.overloaded());
        assertEquals(2L, assertInstanceOf(TunnelWireCodec.BlobResp.class, sentOrder2.get(3)).requestId());
        assertEquals(3L, assertInstanceOf(TunnelWireCodec.BlobResp.class, sentOrder2.get(4)).requestId());
        assertEquals(0L, conn2.pendingBytes.get());
        assertEquals(0L, conn2.pendingControlBytes.get());
    }

    // -------------------------------------------------------------------------
    // 13. Phase 1 Logic Closure (#100: Cross-Channel CommitOrder, JMM Handoff, ABA SyncState)
    // -------------------------------------------------------------------------

    @Test
    void phase1Probe1_crossChannelDirectAndEncodePoolCommitOrderPreventsStaleOverwrite() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-order", "world-order", 1L, "1122334455667788");
        Path root = tmp.resolve("phase1-probe-1");

        V22Codec.ColumnPayload colV1 = sampleColumn(0, 0, "minecraft:oak_planks", "minecraft:stone");
        V22Codec.ColumnPayload colV2 = sampleColumn(0, 0, "minecraft:diamond_block", "minecraft:stone");
        V22Codec.ColumnPayload colV3 = sampleColumn(0, 0, "minecraft:emerald_block", "minecraft:stone");
        V22Codec.ColumnPayload colV4 = sampleColumn(0, 0, "minecraft:gold_block", "minecraft:stone");
        V22Codec.ColumnPayload colV5 = sampleColumn(0, 0, "minecraft:netherite_block", "minecraft:stone");

        long hashV1 = V22Codec.encodeDelta(colV1, 3).hash64();
        long hashV2 = V22Codec.encodeDelta(colV2, 3).hash64();
        long hashV3 = V22Codec.encodeDelta(colV3, 3).hash64();
        long hashV5 = V22Codec.encodeDelta(colV5, 3).hash64();

        try (V22RegionStore store = V22RegionStore.open(root, id, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();
            var key00 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 0, 0);

            // Sub-probe A: Slow overflow direct write (V1) paused after Zstd encode -> live encodePool (V2) commits first
            //              -> resumed direct write (V1) MUST return false and NEVER overwrite V2!
            long orderV1 = pipeline.reserveLiveCommitOrder(key00);
            long orderV2 = pipeline.reserveLiveCommitOrder(DIM_OVERWORLD, 0, 0);
            assertTrue(orderV2 > orderV1);

            CountDownLatch v1PausedBeforeCommit = new CountDownLatch(1);
            CountDownLatch releaseV1 = new CountDownLatch(1);
            pipeline.beforeColumnCommitHookForTest = (k, ord) -> {
                if (ord == orderV1) {
                    v1PausedBeforeCommit.countDown();
                    try {
                        releaseV1.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };

            ExecutorService directExec = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> v1Future = directExec.submit(
                        () -> pipeline.encodeAndCommitDirectWithOrder(epoch, DIM_OVERWORLD, colV1, orderV1));
                assertTrue(v1PausedBeforeCommit.await(5, TimeUnit.SECONDS));

                // Meanwhile player modifies (0, 0) to V2 and submits to encodePool with newer orderV2!
                assertTrue(pipeline.submitCapturedColumn(epoch, key00, colV2, orderV2));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertEquals(hashV2, store.getActiveDeltaHash(DIM_OVERWORLD, 0, 0));

                // Resume slow direct V1 -> must be rejected by monotonic commitOrder gate!
                releaseV1.countDown();
                assertFalse(v1Future.get(5, TimeUnit.SECONDS),
                        "Stale direct commit (orderV1 < committed orderV2) MUST abort and return false!");
                assertNotEquals(hashV1, store.getActiveDeltaHash(DIM_OVERWORLD, 0, 0));
                assertEquals(hashV2, store.getActiveDeltaHash(DIM_OVERWORLD, 0, 0));

                List<BridgeControlWire.Beat15sUpdate> beatA = pipeline.flushReadyBeat();
                assertEquals(1, beatA.size());
                assertEquals(hashV2, beatA.get(0).deltas().get(0).colHash64());
                assertFalse(pipeline.hasLiveColumnActivity(DIM_OVERWORLD, 0, 0));

                // Sub-probe B: Reverse direction — slow encodePool worker (orderB1) paused -> newer direct write (orderB2) wins!
                long orderB1 = pipeline.reserveLiveCommitOrder(key00);
                long orderB2 = pipeline.reserveLiveCommitOrder(key00);
                CountDownLatch b1Paused = new CountDownLatch(1);
                CountDownLatch releaseB1 = new CountDownLatch(1);
                pipeline.beforeColumnCommitHookForTest = (k, ord) -> {
                    if (ord == orderB1) {
                        b1Paused.countDown();
                        try {
                            releaseB1.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                };

                assertTrue(pipeline.submitCapturedColumn(epoch, key00, colV1, orderB1));
                assertTrue(b1Paused.await(5, TimeUnit.SECONDS));

                // Newer direct commit V3 lands while encodePool worker B1 is paused!
                assertTrue(pipeline.encodeAndCommitDirectWithOrder(epoch, DIM_OVERWORLD, colV3, orderB2));
                assertEquals(hashV3, store.getActiveDeltaHash(DIM_OVERWORLD, 0, 0));

                // Also test out-of-order stagedCaptures while B1 is still running: stage V5 (newer) then V4 (older)!
                long orderV4 = pipeline.reserveLiveCommitOrder(key00);
                long orderV5 = pipeline.reserveLiveCommitOrder(key00);
                assertTrue(pipeline.submitCapturedColumn(epoch, key00, colV5, orderV5));
                assertTrue(pipeline.submitCapturedColumn(epoch, key00, colV4, orderV4));

                releaseB1.countDown();
                assertTrue(pipeline.awaitIdle(5_000L));
                pipeline.beforeColumnCommitHookForTest = null;

                assertEquals(hashV5, store.getActiveDeltaHash(DIM_OVERWORLD, 0, 0),
                        "Highest commitOrder (V5) MUST win across encodePool, direct commits, and stagedCaptures!");
                List<BridgeControlWire.Beat15sUpdate> beatB = pipeline.flushReadyBeat();
                assertEquals(1, beatB.size());
                assertEquals(hashV5, beatB.get(0).deltas().get(0).colHash64());
                assertFalse(pipeline.hasLiveColumnActivity(DIM_OVERWORLD, 0, 0));
            } finally {
                pipeline.beforeColumnCommitHookForTest = null;
                directExec.shutdownNow();
            }
        }
    }

    @Test
    void phase1Probe2_tunnelDrainSendPumpConcurrentExceptionHandoffNeverDropsAbortAction() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-jmm", "world-jmm", 1L, "00000000000000cc");
        var hb = new TunnelWireCodec.Heartbeat(42L);
        ExecutorService ioRacer = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger abortCount = new AtomicInteger(0);
            int iterations = 400;
            for (int i = 0; i < iterations; i++) {
                var f = new java.util.concurrent.CompletableFuture<java.net.http.WebSocket>();
                java.net.http.WebSocket ws = (java.net.http.WebSocket) java.lang.reflect.Proxy.newProxyInstance(
                        java.net.http.WebSocket.class.getClassLoader(),
                        new Class<?>[]{java.net.http.WebSocket.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "isOutputClosed", "isInputClosed" -> false;
                            case "abort" -> null;
                            case "sendBinary" -> {
                                // Trigger concurrent exceptional completion right as sendBinary returns to drainSendPump!
                                ioRacer.execute(() -> f.completeExceptionally(new java.io.IOException("race-" + abortCount.get())));
                                yield f;
                            }
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
                var conn = new SubServerTunnelService.ConnectionState(ws, null, "n", id, 1L, System.nanoTime());
                CountDownLatch abortedLatch = new CountDownLatch(1);
                assertTrue(conn.sendFrame(hb, () -> {
                    abortCount.incrementAndGet();
                    abortedLatch.countDown();
                }));
                assertTrue(abortedLatch.await(3, TimeUnit.SECONDS),
                        "Iteration " + i + ": concurrent sendFuture failure MUST invoke abortAction (never read null inlineErr)!");
                assertEquals(0L, conn.pendingControlBytes.get());
            }
            assertEquals(iterations, abortCount.get());
        } finally {
            ioRacer.shutdownNow();
        }
    }

    @Test
    void phase1Probe3_clientSyncStateABABaseMergeWithAbsorbedAppliedDeltaForcesBaseFetch() {
        try (V22ClientSyncState syncState = new V22ClientSyncState()) {
            long baseA = 0xAAAA_0000_0000_0001L;
            long baseB = 0xBBBB_0000_0000_0002L;
            long dPillar = 0xDDDD_0000_0000_0010L;
            long dAir = 0xDDDD_0000_0000_0020L;
            long dRetainedUnabsorbed = 0xDDDD_0000_0000_0030L;

            // Client holds Base_A + applied D_pillar at slot 0 + unabsorbed delta at slot 255 (chunk 15, 15)
            syncState.markBaseApplied(DIM_OVERWORLD, 0, 0, baseA);
            syncState.markDeltaApplied(DIM_OVERWORLD, 0, 0, dPillar);
            syncState.markDeltaApplied(DIM_OVERWORLD, 15, 15, dRetainedUnabsorbed);

            // 1) Server compacted Base_A -> Base_B -> Base_A absorbing slot 0:
            //    even though entry.baseHash64 == baseA == newBaseHash64, slot 0 still holds ghost D_pillar -> MUST fetch Base_A!
            var abaAbsorbingSlot0 = new BridgeControlWire.BaseMergeItem(
                    0, 0, baseB, baseA, new short[]{0}, new long[]{dAir});
            assertEquals(V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH,
                    syncState.tryFastForwardBase(DIM_OVERWORLD, abaAbsorbingSlot0),
                    "ABA BaseMergeItem absorbing an already-applied Delta slot MUST force NEEDS_BASE_FETCH to clear ghost blocks!");

            // 2) Merge absorbing only slot 10 (untouched in appliedDeltas) can safely return ALREADY_ALIGNED
            var mergeUnrelatedSlot = new BridgeControlWire.BaseMergeItem(
                    0, 0, baseB, baseA, new short[]{10}, new long[]{0x999L});
            assertEquals(V22ClientSyncState.FastForwardResult.ALREADY_ALIGNED,
                    syncState.tryFastForwardBase(DIM_OVERWORLD, mergeUnrelatedSlot));

            // 3) Direct cold Base revert Base_B -> Base_A (absorbedIndices == empty) while appliedDeltas non-empty -> NEEDS_BASE_FETCH
            var coldRevertAba = new BridgeControlWire.BaseMergeItem(
                    0, 0, baseB, baseA, new short[0], new long[0]);
            assertEquals(V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH,
                    syncState.tryFastForwardBase(DIM_OVERWORLD, coldRevertAba));

            // Once clean Base_A is re-applied (clearing appliedDeltas), duplicate merge is ALREADY_ALIGNED
            syncState.markBaseApplied(DIM_OVERWORLD, 0, 0, baseA);
            assertEquals(V22ClientSyncState.FastForwardResult.ALREADY_ALIGNED,
                    syncState.tryFastForwardBase(DIM_OVERWORLD, abaAbsorbingSlot0));
        }
    }

    // -------------------------------------------------------------------------
    // 14. Phase 2 Performance Parity & Edge Verification (#111)
    // -------------------------------------------------------------------------

    @Test
    void phase2PerfParity_codecRawZeroCopyUniformFastPathXxh3LongAndTunnelSliceDecode() throws Exception {
        // 1) Uniform (bits=0) + multi-state/multi-biome packSection & CODEC_RAW zero-copy decode
        dev.vox.lss.common.wire.IdentityDictionary dict = new dev.vox.lss.common.wire.IdentityDictionary();
        String[] uniformBlocks = new String[4096];
        Arrays.fill(uniformBlocks, "minecraft:deepslate");
        String[] uniformBiomes = new String[64];
        Arrays.fill(uniformBiomes, "minecraft:deep_dark");
        V22Codec.EncodedSection uniformSec = V22Codec.packSection(-2, uniformBlocks, uniformBiomes, null, null, dict);
        assertEquals(0, uniformSec.blockBitsPerEntry());
        assertEquals(0, uniformSec.blockStorageLongs().length);
        assertEquals(4096, uniformSec.nonEmptyBlockCount());
        assertEquals(0, uniformSec.biomeBitsPerEntry());
        assertEquals(0, uniformSec.biomeStorageLongs().length);

        String[] mixedBlocks = new String[4096];
        Arrays.fill(mixedBlocks, "minecraft:stone");
        mixedBlocks[4095] = "minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]";
        String[] mixedBiomes = new String[64];
        Arrays.fill(mixedBiomes, "minecraft:plains");
        mixedBiomes[63] = "minecraft:forest";
        V22Codec.EncodedSection mixedSec = V22Codec.packSection(4, mixedBlocks, mixedBiomes, null, null, dict);
        assertEquals(1, mixedSec.blockBitsPerEntry());
        assertEquals(1, mixedSec.biomeBitsPerEntry());
        assertEquals(4096, mixedSec.nonEmptyBlockCount());

        // All-air (< 48B raw -> uses CODEC_RAW framing!) exercises CODEC_RAW zero-copy decode!
        V22Codec.EncodedBlob rawAirBlob = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(7, -9, -4, 19, true), 3);
        assertEquals(V22Codec.CODEC_RAW, rawAirBlob.codec());
        V22Codec.ColumnPayload decodedRawAir = V22Codec.decodeDelta(rawAirBlob.wireBytes(), rawAirBlob.hash64());
        assertEquals(7, decodedRawAir.chunkX());
        assertEquals(-9, decodedRawAir.chunkZ());
        assertTrue(decodedRawAir.sections().isEmpty());

        // Non-canonical dictionary entry MUST still throw IllegalArgumentException on writeCanonicalIdentity
        assertThrows(IllegalArgumentException.class, () -> V22Codec.encodeDelta(new V22Codec.ColumnPayload(
                0, 0, -4, 19, true,
                List.of("minecraft:oak_stairs[shape=straight,facing=north]"),
                List.of(new V22Codec.EncodedSection(0, 4096, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, null)))));

        // 2) XXH3-64 registerized hashLong slice alignment & multi-block parity (offset=0 vs offset=17)
        for (int len : new int[]{240, 241, 512, 1024, 1025, 2048, 8192}) {
            byte[] src = new byte[len];
            for (int i = 0; i < len; i++) src[i] = (byte) (i * 31 + 7);
            byte[] shifted = new byte[len + 29];
            System.arraycopy(src, 0, shifted, 17, len);
            assertEquals(Xxh3Hash64.rawHash(src), Xxh3Hash64.rawHash(shifted, 17, len),
                    "Registerized hashLong must match across arbitrary slice offsets for len=" + len);
        }

        // 3) AnvilRegionReader 4 KiB header cache: missing -> created -> expanded instant coherence
        Path mcaDir = tmp.resolve("phase2-mca");
        Files.createDirectories(mcaDir);
        Path mca = AnvilRegionReader.regionFilePath(mcaDir, 0, 0);
        assertEquals(0L, AnvilRegionReader.readTile8x8ExistenceMask(mca, 0, 0));
        byte[] mcaBytes = new byte[8192];
        java.nio.ByteBuffer.wrap(mcaBytes).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(0, (1 << 8) | 1); // invalid (< sector 2)
        java.nio.ByteBuffer.wrap(mcaBytes).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(4, (2 << 8) | 0); // invalid (count 0)
        // Wait — sector 2 doesn't fit in 8192? No: 2 * 4096 = 8192 -> valid chunk needs < fileSize, so 12288 bytes:
        byte[] validMca = new byte[12288];
        java.nio.ByteBuffer.wrap(validMca).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(0, (2 << 8) | 1);
        Files.write(mca, validMca);
        assertEquals(1L, AnvilRegionReader.readTile8x8ExistenceMask(mca, 0, 0),
                "Creating .mca after negative lookup MUST immediately reflect new header!");
        assertEquals(1L, AnvilRegionReader.readTile8x8ExistenceMask(mca, 0, 0)); // cached hit
        long[] qBmp = AnvilRegionReader.readBase16x16ExistenceBitmap(mcaDir, 0, 0);
        assertEquals(1L, qBmp[0]);
        qBmp[0] = 999L; // mutating returned array must not corrupt cache
        assertEquals(1L, AnvilRegionReader.readBase16x16ExistenceBitmap(mcaDir, 0, 0)[0]);

        // 4) TunnelWireCodec.decode(byte[], offset, length) non-zero slice decode
        byte[] encodedFrame = TunnelWireCodec.encode(new TunnelWireCodec.BlobResp(88L, rawAirBlob.hash64(), rawAirBlob.wireBytes()));
        byte[] padded = new byte[encodedFrame.length + 20];
        System.arraycopy(encodedFrame, 0, padded, 11, encodedFrame.length);
        var sliceDecoded = assertInstanceOf(
                TunnelWireCodec.BlobResp.class,
                TunnelWireCodec.decode(padded, 11, encodedFrame.length));
        assertEquals(88L, sliceDecoded.requestId());
        assertArrayEquals(rawAirBlob.wireBytes(), sliceDecoded.wireBytes());
    }

    // -------------------------------------------------------------------------
    // 15. Phase 3 Shared V22ServerSyncHelper, CdnUrlSchema & Out-of-Order Pack Guard (#121)
    // -------------------------------------------------------------------------

    @Test
    void phase3SharedSyncHelperAndOutOfOrderPackHardening() throws Exception {
        // 1) CdnUrlSchema.packCoords / unpackX / unpackZ & tryNormalizeDimKey
        long packedNeg = CdnUrlSchema.packCoords(-12345, -67890);
        assertEquals(-12345, CdnUrlSchema.unpackX(packedNeg));
        assertEquals(-67890, CdnUrlSchema.unpackZ(packedNeg));
        assertEquals("minecraft_coverworld", CdnUrlSchema.tryNormalizeDimKey("minecraft:overworld"));
        assertEquals("minecraft_coverworld", CdnUrlSchema.tryNormalizeDimKey("minecraft_coverworld"));
        assertNull(CdnUrlSchema.tryNormalizeDimKey(null));
        assertNull(CdnUrlSchema.tryNormalizeDimKey("   "));
        assertNull(CdnUrlSchema.tryNormalizeDimKey("../bad"));

        // 2) V22ServerSyncHelper: baseline windowing + BeatBroadcastPlan (disjoint / shared full / partial mergeLimit=+8)
        CdnIdentity id = new CdnIdentity("mctg", "srv-sync", "world-sync", 1L, "abcdef0123456789");
        try (V22RegionStore store = V22RegionStore.open(tmp.resolve("phase3-sync"), id, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();
            V22Codec.EncodedBlob d00 = V22Codec.encodeDelta(sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"), 3);
            V22Codec.EncodedBlob d50 = V22Codec.encodeDelta(sampleColumn(50, 0, "minecraft:stone", "minecraft:dirt"), 3);
            store.putDelta(epoch, DIM_OVERWORLD, 0, 0, d00);
            store.putDelta(epoch, DIM_OVERWORLD, 50, 0, d50);

            java.util.Set<Long> sent = new java.util.HashSet<>();
            sent.add(CdnUrlSchema.packCoords(100, 100)); // far region -> must be pruned!
            V22ServerSyncHelper.pruneOutOfWindowSentRegions(sent, 0, 0, 32, 32);
            assertTrue(sent.isEmpty(), "Out-of-window region (100,100) must be pruned");

            List<BridgeControlWire.RegionSnap> snaps =
                    V22ServerSyncHelper.collectUnsentBaselineRegions(store, DIM_OVERWORLD, 0, 0, 16, sent);
            assertEquals(1, snaps.size());
            assertTrue(sent.contains(CdnUrlSchema.packCoords(0, 0)));
            assertTrue(V22ServerSyncHelper.collectUnsentBaselineRegions(store, DIM_OVERWORLD, 0, 0, 16, sent).isEmpty(),
                    "Already-sent region MUST be skipped in O(1)");
            assertEquals(1, V22ServerSyncHelper.encodeBaselineBatches(DIM_OVERWORLD, snaps).size());

            // BeatBroadcastPlan: merge at region (3, 0) has center (56, 8); with radius=16, margin=32 -> deltaLimit=48, mergeLimit=56!
            var beat = new BridgeControlWire.Beat15sUpdate(
                    DIM_OVERWORLD,
                    List.of(new BridgeControlWire.DeltaItem(0, 0, 0x11L),
                            new BridgeControlWire.DeltaItem(100, 0, 0x22L)),
                    List.of(new BridgeControlWire.BaseMergeItem(3, 0, 0L, 0x33L, new short[0], new long[0])));
            V22ServerSyncHelper.BeatBroadcastPlan plan = V22ServerSyncHelper.BeatBroadcastPlan.create(beat);
            assertNotNull(plan);

            // Disjoint distant player at (1000, 1000) -> O(1) empty list
            assertTrue(plan.packetsForPlayer(1000, 1000, 32, 32).isEmpty());

            // Enclosing players at (40, 0) & (42, 0) with radius=128 -> share the EXACT same List<byte[]> instance!
            List<byte[]> enc1 = plan.packetsForPlayer(40, 0, 128, 32);
            List<byte[]> enc2 = plan.packetsForPlayer(42, 0, 128, 32);
            assertSame(enc1, enc2, "Fully enclosing players MUST share single lazily-encoded List<byte[]>");

            // Partial player at (0, 0) with radius=16, margin=32 (deltaLimit=48, mergeLimit=56):
            // sees Delta(0,0) and Merge(region 3,0 at center 56,8 <= 56!), excludes Delta(100,0)!
            List<byte[]> partial = plan.packetsForPlayer(0, 0, 16, 32);
            assertEquals(1, partial.size());
            var decodedPartial = assertInstanceOf(
                    BridgeControlWire.Beat15sUpdate.class, BridgeControlWire.decode(partial.get(0)));
            assertEquals(1, decodedPartial.deltas().size());
            assertEquals(0, decodedPartial.deltas().get(0).chunkX());
            assertEquals(1, decodedPartial.merges().size());
            assertEquals(3, decodedPartial.merges().get(0).regionX());

            // 3) Out-of-order async pack submission guard (effOrder < prevMaxIssued must NOT wipe fresh dirtyQueue todo!)
            var key = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 5, 5);
            long staleOrder = pipeline.reserveLiveCommitOrder(key);
            // Newer live block edit arrives BEFORE stale async pack task calls submitCapturedColumn:
            pipeline.markDirty(DIM_OVERWORLD, 5, 5);
            assertEquals(1, pipeline.pendingDirtyCount());

            assertTrue(pipeline.submitCapturedColumn(
                    epoch, key, sampleColumn(5, 5, "minecraft:cobblestone", "minecraft:stone"), staleOrder));
            assertTrue(pipeline.awaitIdle(5_000L));
            assertEquals(1, pipeline.pendingDirtyCount(),
                    "Late out-of-order submitCapturedColumn (effOrder < prevMaxIssued) MUST NOT erase newer dirtyQueue todo!");
        }
    }

    // -------------------------------------------------------------------------
    // 16. Astra 6.2 Post-Release Probes (#153: 3 P1 + 1 P2 in :common)
    // -------------------------------------------------------------------------

    @Test
    void astraProbe1_sameBeatMergePlusColdBaseAndTwoBeatDeltaHistoryRevokesStaleSlotsAndForcesFetch() throws Exception {
        Path storeDir = tmp.resolve("astra-probe-1");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 4, 3), 3, 0, 2, "");
             V22ClientSyncState clientSync = new V22ClientSyncState()) {
            long epoch = store.currentEpoch();

            // 1) Region (0, 0): NO initial Base (0L) -> 4 Deltas broadcast in Beat 1 -> client applies all 4 on base=0L
            for (int i = 0; i < 4; i++) {
                assertTrue(pipeline.encodeAndCommitDirect(
                        epoch, DIM_OVERWORLD, sampleColumn(i, 0, "minecraft:iron_block", "minecraft:stone")));
            }
            List<BridgeControlWire.Beat15sUpdate> beat1 = pipeline.flushReadyBeat();
            assertEquals(1, beat1.size());
            assertEquals(4, beat1.get(0).deltas().size());
            for (BridgeControlWire.DeltaItem d : beat1.get(0).deltas()) {
                clientSync.markDeltaApplied(DIM_OVERWORLD, d.chunkX(), d.chunkZ(), d.colHash64());
            }
            assertEquals(0L, clientSync.getBaseHash(DIM_OVERWORLD, 0, 0));

            // Wait for post-Beat-1 compaction (0 -> B1, absorbed=[0,1,2,3]), THEN in the SAME beat
            // run cold Base batch (B1 -> B2, adding cold chunk (8, 8) with empty absorbedIndices)!
            assertTrue(pipeline.awaitIdle(5_000L));
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 0, 0,
                    List.of(sampleColumn(8, 8, "minecraft:emerald_block", "minecraft:stone"))));

            List<BridgeControlWire.Beat15sUpdate> beat2 = pipeline.flushReadyBeat();
            assertEquals(1, beat2.size());
            assertEquals(1, beat2.get(0).merges().size());
            BridgeControlWire.BaseMergeItem coalesced = beat2.get(0).merges().get(0);
            assertEquals(0L, coalesced.oldBaseHash64(),
                    "Same-beat compaction + cold Base MUST force oldBaseHash64 == 0L!");
            assertEquals(store.getBaseHash(DIM_OVERWORLD, 0, 0), coalesced.newBaseHash64());
            assertArrayEquals(new short[]{0, 1, 2, 3}, coalesced.absorbedIndices(),
                    "Cold Base batch empty absorbedIndices MUST NEVER wipe prior compaction's absorbed slots!");
            for (long h : coalesced.absorbedHashes64()) {
                assertEquals(BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH, h);
            }
            // Even though client has baseHash == 0L == oldBaseHash64 and applied all 4 deltas,
            // sentinel hashes MUST prevent false 0-byte fast-forward so cold chunk (8, 8) is fetched!
            assertEquals(V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH,
                    clientSync.tryFastForwardBase(DIM_OVERWORLD, coalesced),
                    "Client at baseHash=0L MUST NOT false-fast-forward over cold Base columns!");
            // Wire round-trip check
            BridgeControlWire.decode(BridgeControlWire.encode(beat2.get(0)));

            // 2) Region (3, 0): 2-beat Delta slot history (recentSlotsPrev1 + recentSlotsPrev2)
            // Beat A (N-2): broadcast slots 0, 1, 2 (chunks 48, 49, 50)
            for (int i = 0; i < 3; i++) {
                assertTrue(pipeline.encodeAndCommitDirect(
                        epoch, DIM_OVERWORLD, sampleColumn(48 + i, 0, "minecraft:gold_block", "minecraft:stone")));
            }
            assertEquals(1, pipeline.flushReadyBeat().size()); // N-2

            // Beat B (N-1): broadcast slot 3 (chunk 51) -> triggers compaction of slots 0..3 into B1!
            assertTrue(pipeline.encodeAndCommitDirect(
                    epoch, DIM_OVERWORLD, sampleColumn(51, 0, "minecraft:lapis_block", "minecraft:stone")));
            assertEquals(1, pipeline.flushReadyBeat().size()); // N-1 (prev2={0,1,2}, prev1={3})
            assertTrue(pipeline.awaitIdle(5_000L));

            // Also write a NEW active live Delta at slot 5 (chunk 53) that stays active in store,
            // plus a cold Base batch (B1 -> B2) in the SAME beat!
            assertTrue(pipeline.encodeAndCommitDirect(
                    epoch, DIM_OVERWORLD, sampleColumn(53, 0, "minecraft:redstone_block", "minecraft:stone")));
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 3, 0,
                    List.of(sampleColumn(60, 0, "minecraft:diamond_block", "minecraft:stone"))));

            List<BridgeControlWire.Beat15sUpdate> beatC = pipeline.flushReadyBeat();
            assertEquals(1, beatC.size());
            BridgeControlWire.BaseMergeItem histMerge = beatC.get(0).merges().get(0);
            assertEquals(0L, histMerge.oldBaseHash64());
            assertArrayEquals(new short[]{0, 1, 2, 3}, histMerge.absorbedIndices(),
                    "Must retain inactive slots from prev2 {0,1,2} + prev1 {3} while excluding active slot 5!");
            assertEquals(1, beatC.get(0).deltas().size());
            assertEquals(53, beatC.get(0).deltas().get(0).chunkX());

            // Beat D: slots {0,1,2,3} were already authoritatively revoked by Beat C's oldBase=0L merge,
            // while slot 5 remains active in store -> absorbedIndices is empty (slot 5 still retained in 256-bit bitmap!)
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 3, 0,
                    List.of(sampleColumn(61, 0, "minecraft:moss_block", "minecraft:stone"))));
            List<BridgeControlWire.Beat15sUpdate> beatD = pipeline.flushReadyBeat();
            assertEquals(1, beatD.size());
            assertEquals(0, beatD.get(0).merges().get(0).absorbedIndices().length,
                    "Already-revoked {0..3} are consumed and still-active slot 5 MUST NOT be revoked!");

            // Now broadcast 3 more deltas {6, 7, 8} (joining active slot 5 = 4 total) -> pure fast-forward compaction,
            // then advance 6 empty beats (90s >> legacy 30s window!), and verify standalone cold Base STILL revokes {5,6,7,8}!
            for (int s = 6; s <= 8; s++) {
                assertTrue(pipeline.encodeAndCommitDirect(
                        epoch, DIM_OVERWORLD, sampleColumn(48 + s, 0, "minecraft:calcite", "minecraft:stone")));
            }
            assertEquals(1, pipeline.flushReadyBeat().size()); // broadcasts {6,7,8} & schedules compaction of {5,6,7,8}
            assertTrue(pipeline.awaitIdle(5_000L));
            List<BridgeControlWire.Beat15sUpdate> pureCompactBeat = pipeline.flushReadyBeat();
            assertEquals(1, pureCompactBeat.size());
            assertNotEquals(0L, pureCompactBeat.get(0).merges().get(0).oldBaseHash64(),
                    "Single normal compaction uses non-zero oldBaseHash64 fast-forward");

            for (int idleBeat = 0; idleBeat < 6; idleBeat++) {
                assertTrue(pipeline.flushReadyBeat().isEmpty());
            }
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 3, 0,
                    List.of(sampleColumn(62, 0, "minecraft:tuff", "minecraft:stone"))));
            List<BridgeControlWire.Beat15sUpdate> beatE = pipeline.flushReadyBeat();
            assertEquals(1, beatE.size());
            assertArrayEquals(new short[]{5, 6, 7, 8}, beatE.get(0).merges().get(0).absorbedIndices(),
                    "Exact 256-bit bitmap MUST retain compacted slots {5,6,7,8} even across 6+ empty beats (>90s)!");

            // 3) Single normal compaction (B0 != 0L -> B1, prev == null) MUST still preserve 0-byte fast-forward!
            long baseBeforeSingle = store.getBaseHash(DIM_OVERWORLD, 0, 0);
            assertNotEquals(0L, baseBeforeSingle);
            clientSync.markBaseApplied(DIM_OVERWORLD, 0, 0, baseBeforeSingle);
            for (int i = 4; i < 8; i++) {
                assertTrue(pipeline.encodeAndCommitDirect(
                        epoch, DIM_OVERWORLD, sampleColumn(i, 0, "minecraft:copper_block", "minecraft:stone")));
            }
            List<BridgeControlWire.Beat15sUpdate> preSingleBeat = pipeline.flushReadyBeat();
            for (BridgeControlWire.DeltaItem d : preSingleBeat.get(0).deltas()) {
                clientSync.markDeltaApplied(DIM_OVERWORLD, d.chunkX(), d.chunkZ(), d.colHash64());
            }
            assertTrue(pipeline.awaitIdle(5_000L));
            List<BridgeControlWire.Beat15sUpdate> singleMergeBeat = pipeline.flushReadyBeat();
            BridgeControlWire.BaseMergeItem singleMerge = singleMergeBeat.get(0).merges().get(0);
            assertEquals(baseBeforeSingle, singleMerge.oldBaseHash64());
            assertEquals(V22ClientSyncState.FastForwardResult.FAST_FORWARDED,
                    clientSync.tryFastForwardBase(DIM_OVERWORLD, singleMerge),
                    "Normal single compaction (prev == null, oldBase != 0L) MUST still 0-byte fast-forward!");
        }
    }

    @Test
    void astraProbe2_rejectedEncodePoolPreservesAcknowledgedNewerStagedCaptureAndCommitsToDisk() throws Exception {
        Path storeDir = tmp.resolve("astra-probe-2");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            long epoch = store.currentEpoch();

            CountDownLatch workerEntered = new CountDownLatch(1);
            CountDownLatch unblockWorker = new CountDownLatch(1);
            pipeline.beforeColumnCommitHookForTest = (colKey, order) -> {
                if (colKey.chunkX() == 100 && colKey.chunkZ() == 0) {
                    workerEntered.countDown();
                    try {
                        unblockWorker.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };

            // 1. Occupy the single encodePool worker on (100, 0) and fill all 512 queue slots with (101..612, 0)
            assertTrue(pipeline.submitCapturedColumn(
                    epoch,
                    new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 100, 0),
                    sampleColumn(100, 0, "minecraft:stone", "minecraft:dirt")));
            assertTrue(workerEntered.await(5, TimeUnit.SECONDS));

            for (int i = 1; i <= 512; i++) {
                assertTrue(pipeline.submitCapturedColumn(
                        epoch,
                        new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 100 + i, 0),
                        sampleColumn(100 + i, 0, "minecraft:stone", "minecraft:dirt")));
            }
            assertEquals(512, pipeline.encodePoolForTest().getQueue().size());

            // 2. Target column (7, 7): T1 registers running state, then BEFORE T1 hits RejectedExecutionException
            //    on encodePool.execute, T2 submits newer snapshot colNew and receives return == true!
            V22PublishPipeline.ColumnKey targetKey = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 7, 7);
            V22Codec.ColumnPayload colOld = sampleColumn(7, 7, "minecraft:cobblestone", "minecraft:stone");
            V22Codec.ColumnPayload colNew = sampleColumn(7, 7, "minecraft:diamond_block", "minecraft:obsidian");
            long expectedNewHash = V22Codec.encodeDelta(colNew, 3).hash64();

            long order1 = pipeline.reserveLiveCommitOrder(targetKey);
            long order2 = pipeline.reserveLiveCommitOrder(targetKey);
            AtomicBoolean t2Accepted = new AtomicBoolean(false);

            pipeline.beforeEncodePoolExecuteHookForTest = k -> {
                if (k.equals(targetKey)) {
                    pipeline.beforeEncodePoolExecuteHookForTest = null;
                    boolean ok = pipeline.submitCapturedColumn(epoch, targetKey, colNew, order2);
                    t2Accepted.set(ok);
                }
            };

            boolean t1Accepted = pipeline.submitCapturedColumn(epoch, targetKey, colOld, order1);
            assertFalse(t1Accepted, "Saturated 512-queue encodePool must reject T1's direct execute attempt");
            assertTrue(t2Accepted.get(), "Concurrent T2 staged submission returned true to its caller!");
            assertTrue(pipeline.pendingDirtyCount() >= 1,
                    "Rejection recovery MUST NOT delete T2's already-acknowledged staged snapshot!");

            // 3. Unblock encodePool and verify colNew is 100% drained & committed to V22RegionStore!
            pipeline.beforeColumnCommitHookForTest = null;
            unblockWorker.countDown();
            assertTrue(pipeline.awaitIdle(15_000L), "Pipeline must drain all 512 queued tasks + deferred staged capture");
            assertEquals(0, pipeline.pendingDirtyCount());
            assertEquals(expectedNewHash, store.getActiveDeltaHash(DIM_OVERWORLD, 7, 7),
                    "Acknowledged staged snapshot colNew MUST be encoded and committed to disk without loss!");
            assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 7, 7, expectedNewHash));
        }
    }

    @Test
    void astraProbe3_reapExpiredGraceFilesMutuallyExclusiveWithABAReactivationNeverDeletesActiveBlob() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000_000L);
        CdnIdentity id = new CdnIdentity("mctg", "srv-grace-aba", "world-grace-aba", 1L, "0123456789abcdef");
        Path rootDir = tmp.resolve("astra-probe-3");

        V22Codec.EncodedBlob deltaA = V22Codec.encodeDelta(
                sampleColumn(2, 3, "minecraft:oak_log", "minecraft:stone"), 3);
        V22Codec.EncodedBlob deltaB = V22Codec.encodeDelta(
                sampleColumn(2, 3, "minecraft:birch_log", "minecraft:stone"), 3);

        try (V22RegionStore store = V22RegionStore.open(
                rootDir, id, TimeUnit.MINUTES.toNanos(10), fakeClock::get)) {
            long epoch = store.currentEpoch();

            // 1. A -> B puts deltaA into 10-minute grace queue; advance clock past 10 minutes
            assertTrue(store.putDelta(epoch, DIM_OVERWORLD, 2, 3, deltaA).writtenOrChanged());
            assertTrue(store.putDelta(epoch, DIM_OVERWORLD, 2, 3, deltaB).writtenOrChanged());
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(11));

            // 2. Pause B -> A reactivation right AFTER targetExists == true (inside synchronized(entry.lock),
            //    BEFORE activeDeltas.put(A)), and run reapExpiredGraceFiles() concurrently!
            CountDownLatch writerAtWindow = new CountDownLatch(1);
            CountDownLatch reaperStarted = new CountDownLatch(1);
            CountDownLatch releaseWriter = new CountDownLatch(1);

            store.afterTargetExistsCheckHookForTest = () -> {
                store.afterTargetExistsCheckHookForTest = null;
                writerAtWindow.countDown();
                try {
                    releaseWriter.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };

            CompletableFuture<V22RegionStore.PutDeltaOutcome> writerFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return store.putDelta(epoch, DIM_OVERWORLD, 2, 3, deltaA);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertTrue(writerAtWindow.await(5, TimeUnit.SECONDS));

            CompletableFuture<Integer> reaperFuture = CompletableFuture.supplyAsync(() -> {
                reaperStarted.countDown();
                return store.reapExpiredGraceFiles();
            });
            assertTrue(reaperStarted.await(5, TimeUnit.SECONDS));
            // Give reaper 30ms to contend on entry.lock while writer is paused mid-reactivation
            Thread.sleep(30L);
            assertFalse(reaperFuture.isDone(),
                    "reapExpiredGraceFiles MUST block on entry.lock while putDelta holds entry.lock!");

            releaseWriter.countDown();
            assertTrue(writerFuture.get(5, TimeUnit.SECONDS).writtenOrChanged());
            assertEquals(0, reaperFuture.get(5, TimeUnit.SECONDS),
                    "Reactivated deltaA MUST NOT be deleted by concurrent reapExpiredGraceFiles!");
            assertEquals(deltaA.hash64(), store.getActiveDeltaHash(DIM_OVERWORLD, 2, 3));
            assertArrayEquals(deltaA.wireBytes(),
                    store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, deltaA.hash64()),
                    "Reactivated deltaA file on disk MUST remain 100% readable (zero 404)!");
        }
    }

    @Test
    void astraProbe4_snapshotRegionIsCompletelyLockFreeWhenEntryLockHeldByDiskWriter() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-lockfree-snap", "world-snap", 1L, "abcdef0123456789");
        Path rootDir = tmp.resolve("astra-probe-4");

        V22Codec.EncodedBlob base1 = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:stone", "minecraft:deepslate"))), 3);
        V22Codec.EncodedBlob delta1 = V22Codec.encodeDelta(
                sampleColumn(1, 2, "minecraft:gold_block", "minecraft:stone"), 3);
        V22Codec.EncodedBlob delta2 = V22Codec.encodeDelta(
                sampleColumn(3, 4, "minecraft:diamond_block", "minecraft:stone"), 3);

        try (V22RegionStore store = V22RegionStore.open(rootDir, id, 600L)) {
            long epoch = store.currentEpoch();
            assertNull(store.snapshotRegion(DIM_OVERWORLD, 0, 0));

            assertTrue(store.putBaseDirect(epoch, DIM_OVERWORLD, 0, 0, base1, new long[]{1L, 0L, 0L, 0L}).committed());
            assertTrue(store.putDelta(epoch, DIM_OVERWORLD, 1, 2, delta1).writtenOrChanged());

            BridgeControlWire.RegionSnap snapBefore = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snapBefore);
            assertEquals(base1.hash64(), snapBefore.baseHash64());
            assertEquals(1, snapBefore.deltaHashes64().length);
            assertSame(snapBefore, store.snapshotRegion(DIM_OVERWORLD, 0, 0),
                    "Unchanged region MUST serve pre-built immutable cachedSnap with zero allocation");

            // Hold entry.lock on a background writer and verify gameplay baseline sync is 100% non-blocking!
            CountDownLatch holdingEntryLock = new CountDownLatch(1);
            CountDownLatch releaseEntryLock = new CountDownLatch(1);
            store.afterTargetExistsCheckHookForTest = () -> {
                store.afterTargetExistsCheckHookForTest = null;
                holdingEntryLock.countDown();
                try {
                    releaseEntryLock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };

            CompletableFuture<V22RegionStore.PutDeltaOutcome> blockedWriter = CompletableFuture.supplyAsync(() -> {
                try {
                    return store.putDelta(epoch, DIM_OVERWORLD, 3, 4, delta2);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertTrue(holdingEntryLock.await(5, TimeUnit.SECONDS));

            long t0 = System.nanoTime();
            List<BridgeControlWire.RegionSnap> playerBaseline = CompletableFuture.supplyAsync(() ->
                    V22ServerSyncHelper.collectUnsentBaselineRegions(
                            store, DIM_OVERWORLD, 0, 0, 32, new java.util.HashSet<>()))
                    .get(200, TimeUnit.MILLISECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMillis < 100L, "Lock-free snapshotRegion must never block on entry.lock!");
            assertEquals(1, playerBaseline.size());
            assertEquals(base1.hash64(), playerBaseline.get(0).baseHash64());
            assertEquals(1, playerBaseline.get(0).deltaHashes64().length);

            releaseEntryLock.countDown();
            assertTrue(blockedWriter.get(5, TimeUnit.SECONDS).writtenOrChanged());

            BridgeControlWire.RegionSnap snapAfter = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snapAfter);
            assertEquals(2, snapAfter.deltaHashes64().length);
        }

        // Reopen store to verify cachedSnap is also populated immediately on startup recovery!
        try (V22RegionStore reopened = V22RegionStore.open(rootDir, id, 600L)) {
            BridgeControlWire.RegionSnap recoveredSnap = reopened.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(recoveredSnap, "Startup recovery MUST populate RegionEntry.cachedSnap!");
            assertEquals(base1.hash64(), recoveredSnap.baseHash64());
            assertEquals(2, recoveredSnap.deltaHashes64().length);
        }
    }

    // -------------------------------------------------------------------------
    // 17. Astra 6.2 Final Follow-Up Probes (#166: Beat V1->V2 Stale Purge & ColumnCommitListener)
    // -------------------------------------------------------------------------

    @Test
    void astraProbe5_interleavedV1ToV2UpdateWithCompactionNeverEmitsStaleV1AlongsideRevocation() throws Exception {
        Path storeDir = tmp.resolve("astra-probe-5");
        V22BaseCompactor compactor;
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L)) {
            compactor = new V22BaseCompactor(store, 64, 3);
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 2, "")) {
                long epoch = store.currentEpoch();

                // 1. Seed 64 active Deltas in region (0, 0) (chunks 0..15 x 0..3) and flush Beat 1 -> schedules compaction?
                //    Wait: we want V1 -> V2 interleaved BEFORE flush! So first commit 63 Deltas (slots 1..63) and flush Beat 1:
                for (int idx = 1; idx < 64; idx++) {
                    int cx = CdnUrlSchema.chunkXFromBase(0, idx);
                    int cz = CdnUrlSchema.chunkZFromBase(0, idx);
                    assertTrue(pipeline.encodeAndCommitDirect(
                            epoch, DIM_OVERWORLD, sampleColumn(cx, cz, "minecraft:stone", "minecraft:dirt")));
                }
                assertEquals(1, pipeline.flushReadyBeat().size());
                assertEquals(63, store.activeDeltaCountTotal());

                // 2. Column (0, 0) updates to V1 -> enters readyDeltasByDim with hash(V1)
                V22Codec.ColumnPayload colV1 = sampleColumn(0, 0, "minecraft:oak_planks", "minecraft:stone");
                V22Codec.ColumnPayload colV2 = sampleColumn(0, 0, "minecraft:diamond_block", "minecraft:obsidian");
                long hashV1 = V22Codec.encodeDelta(colV1, 3).hash64();
                V22Codec.EncodedBlob blobV2 = V22Codec.encodeDelta(colV2, 3);
                assertNotEquals(hashV1, blobV2.hash64());

                assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, colV1));
                assertEquals(64, store.activeDeltaCountTotal());

                // 3. Interleaved V2 lands in store BEFORE V2 enters beatLock, and 64-Delta compaction absorbs V2 + slots 1..63!
                //    (readyDeltasByDim STILL held (0, 0) -> hashV1 while outcome.removedDeltas() carries (0, 0, hashV2)!)
                assertTrue(store.putDelta(epoch, DIM_OVERWORLD, 0, 0, blobV2).writtenOrChanged());
                V22BaseCompactor.CompactionOutcome outcome = compactor.compactRegion(DIM_OVERWORLD, 0, 0);
                assertEquals(V22BaseCompactor.CompactionStatus.COMPACTED, outcome.status());
                assertEquals(0, store.activeDeltaCountTotal(), "All 64 active Deltas (with V2 at slot 0) are now absorbed");

                pipeline.beatBufferForTestStageCompacted(epoch, DIM_OVERWORLD, outcome);

                // Also inject stale V1 directly into readyDeltasByDim AFTER stageCompactedBase on a second check
                // to verify flushAndNotify's final activeHash == 0L filter independently!
                List<BridgeControlWire.Beat15sUpdate> beatA = pipeline.flushReadyBeat();
                assertEquals(1, beatA.size());
                assertEquals(1, beatA.get(0).merges().size());
                assertEquals(64, beatA.get(0).merges().get(0).absorbedIndices().length);
                assertTrue(beatA.get(0).deltas().isEmpty(),
                        "Beat carrying 64-slot compaction merge MUST emit ZERO stale V1 deltas when store activeDeltas == 0!");

                // 4. Independent check of flushAndNotify final consistency filter:
                //    (a) Stale staged entry where store activeHash == 0L -> MUST be dropped completely!
                pipeline.recordReadyDeltaForTest(DIM_OVERWORLD, 0, 0, hashV1);
                assertTrue(pipeline.flushReadyBeat().isEmpty(),
                        "flushAndNotify MUST filter out any staged delta whose current store activeHash == 0L!");

                //    (b) Stale staged V1 where store currently holds newer V3 -> MUST emit V3!
                V22Codec.EncodedBlob blobV3 = V22Codec.encodeDelta(
                        sampleColumn(0, 0, "minecraft:emerald_block", "minecraft:deepslate"), 3);
                assertTrue(store.putDelta(epoch, DIM_OVERWORLD, 0, 0, blobV3).writtenOrChanged());
                pipeline.recordReadyDeltaForTest(DIM_OVERWORLD, 0, 0, hashV1);
                List<BridgeControlWire.Beat15sUpdate> beatC = pipeline.flushReadyBeat();
                assertEquals(1, beatC.size());
                assertEquals(1, beatC.get(0).deltas().size());
                assertEquals(blobV3.hash64(), beatC.get(0).deltas().get(0).colHash64(),
                        "flushAndNotify MUST replace stale staged V1 with store's authoritative active hash V3!");
            }
        }
    }

    @Test
    void astraProbe6_columnCommitListenerFiresOnlyAfterTrueDiskSuccessAndRecoversAfterResume() throws Exception {
        Path storeDir = tmp.resolve("astra-probe-6");
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();

            record CommitEvent(String dimKey, int cx, int cz, long order) {}
            List<CommitEvent> events = Collections.synchronizedList(new ArrayList<>());
            pipeline.setColumnCommitListener((dim, cx, cz, order) -> events.add(new CommitEvent(dim, cx, cz, order)));

            // 1. Sabotage disk path: place a regular file at storeRoot/minecraft_coverworld so putDelta throws IOException!
            Path blockedDimPath = store.rootDir().resolve("minecraft_coverworld");
            Files.writeString(blockedDimPath, "sabotaged-not-a-directory");

            V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 4, 5);
            V22Codec.ColumnPayload payload = sampleColumn(4, 5, "minecraft:gold_block", "minecraft:stone");

            long failOrder1 = pipeline.reserveLiveCommitOrder(key);
            assertTrue(pipeline.submitCapturedColumn(epoch, key, payload, failOrder1));
            assertTrue(pipeline.awaitIdle(5_000L));
            assertTrue(pipeline.isStorageWriteHalted(), "Disk IOException must halt storage writes");
            assertTrue(events.isEmpty(), "ColumnCommitListener MUST NOT fire when disk write throws IOException!");

            long failOrder2 = pipeline.reserveLiveCommitOrder(key);
            assertFalse(pipeline.encodeAndCommitDirectWithOrder(epoch, DIM_OVERWORLD, payload, failOrder2));
            assertTrue(events.isEmpty(), "ColumnCommitListener MUST NOT fire while storage writes are halted!");

            // 2. Restore disk path & resume publishing -> next submission MUST succeed and fire listener!
            Files.deleteIfExists(blockedDimPath);
            assertTrue(pipeline.resumePublishing());

            // Stale epoch must still NOT fire listener
            long wrongEpochOrder = pipeline.reserveLiveCommitOrder(key);
            assertFalse(pipeline.encodeAndCommitDirectWithOrder(epoch + 99L, DIM_OVERWORLD, payload, wrongEpochOrder));
            assertTrue(events.isEmpty(), "Stale expectedEpoch MUST NOT fire ColumnCommitListener!");

            long okOrder = pipeline.reserveLiveCommitOrder(key);
            assertTrue(pipeline.submitCapturedColumn(epoch, key, payload, okOrder));
            assertTrue(pipeline.awaitIdle(5_000L));
            assertEquals(1, events.size(), "ColumnCommitListener MUST fire once after true disk commit!");
            assertEquals(new CommitEvent("minecraft_coverworld", 4, 5, okOrder), events.get(0));

            // Stale commitOrder (< okOrder) must NOT fire listener
            assertFalse(pipeline.encodeAndCommitDirectWithOrder(epoch, DIM_OVERWORLD, payload, failOrder1));
            assertEquals(1, events.size(), "Superseded stale commitOrder MUST NOT fire ColumnCommitListener!");

            // Identical payload with newer commitOrder (deduplicatedSkip with verified file on disk) MUST fire listener!
            long dedupOrder = pipeline.reserveLiveCommitOrder(key);
            pipeline.encodeAndCommitDirectWithOrder(epoch, DIM_OVERWORLD, payload, dedupOrder);
            assertEquals(2, events.size(),
                    "Verified on-disk deduplicated commit with newer commitOrder MUST also notify ColumnCommitListener!");
            assertEquals(dedupOrder, events.get(1).order());
        }
    }
}
