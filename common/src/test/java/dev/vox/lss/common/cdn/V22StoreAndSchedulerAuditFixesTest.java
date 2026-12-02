package dev.vox.lss.common.cdn;

import dev.vox.lss.common.store.ZstdRuntime;
import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering all Red-Team Audit Store / Persistence / Scheduler / Codec fixes:
 * <ul>
 *   <li><b>S-P0-2</b>: {@code baseColHashes64} Base deduplication breaking the 5-minute auto-save
 *       rewrite + compaction storm across cold Base batches, compaction, {@code index.bin} v24,
 *       {@code commit.log} replay, and legacy v23 {@code index.bin}/{@code commit.log} upgrades;</li>
 *   <li><b>S-P1-5</b>: {@code pending-dirty.bin} graceful drain &amp; restart replay, {@code fsync} +
 *       {@code clean.shutdown} fast restart, 0-byte / corrupt-header blob eviction, asynchronous
 *       historical {@code <identityDir>} LRU cleanup, and {@code GraceTicket} deduplication;</li>
 *   <li><b>S-P1-1</b>: {@link OnDemandLodScheduler#collectCandidateTilesAround} spiral/ring scan
 *       early exit + queued/in-flight tile skipping + {@link AnvilRegionReader.HeaderCache};</li>
 *   <li><b>S-P1-4</b>: {@link V22Codec} tall custom dimension safe section clamping ({@code [-256, 255]});</li>
 *   <li><b>S-P2-2</b>: {@link V22BeatStageBuffer} exact 256-bit ({@code long[4]}) historical Delta
 *       bitmap &amp; {@link MctgSubServerConfig} validation warnings.</li>
 * </ul>
 */
class V22StoreAndSchedulerAuditFixesTest {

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
    // 1. S-P0-2: baseColHashes64 Base Deduplication (Eliminating 5-Min Loop)
    // -------------------------------------------------------------------------

    @Test
    void sP0_2_baseColHashes64ShortCircuitsUnchangedAutoSavesAcrossColdBatchCompactionAndPersistence() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-dedup", "world-dedup", 1L, "0123456789abcdef");
        Path rootDir = tmp.resolve("sp0-2-dedup");

        List<V22Codec.ColumnPayload> initial64 = new ArrayList<>(64);
        for (int i = 0; i < 64; i++) {
            int cx = i & 15;
            int cz = i >>> 4;
            initial64.add(sampleColumn(cx, cz, "minecraft:stone", "minecraft:oak_planks"));
        }

        long initialBaseHash;
        try (V22RegionStore store = V22RegionStore.open(rootDir, id, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();

            // 1) Install 64 columns via cold Base batch (.v22r)
            assertTrue(pipeline.encodeAndCommitBaseBatch(epoch, DIM_OVERWORLD, 0, 0, initial64));
            assertEquals(1, pipeline.flushReadyBeat().size()); // initial cold Base announcement
            initialBaseHash = store.getBaseHash(DIM_OVERWORLD, 0, 0);
            assertNotEquals(0L, initialBaseHash);
            assertEquals(0, store.activeDeltaCountTotal());

            // 2) Simulate 5-minute auto-save re-submitting ALL 64 unchanged columns!
            //    Every single column MUST short-circuit as UNCHANGED: 0 .v22c files, 0 Beat updates, 0 compactions!
            AtomicInteger listenerNotifications = new AtomicInteger();
            pipeline.setColumnCommitListener((dim, cx, cz, ord) -> listenerNotifications.incrementAndGet());
            for (V22Codec.ColumnPayload unchangedCol : initial64) {
                assertFalse(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, unchangedCol),
                        "Unchanged column matching Base MUST return changed=false");
            }
            assertEquals(64, listenerNotifications.get(),
                    "ColumnCommitListener MUST still acknowledge disk parity on deduplicated skip");
            assertEquals(0, store.activeDeltaCountTotal(), "Zero .v22c activeDeltas may be created");
            assertTrue(pipeline.flushReadyBeat().isEmpty(), "Zero Beat15sUpdate items may be emitted");
            assertEquals(initialBaseHash, store.getBaseHash(DIM_OVERWORLD, 0, 0),
                    "Base hash MUST remain completely untouched (no pointless compaction!)");
            try (var dimFiles = Files.list(store.rootDir().resolve(DIM_OVERWORLD))) {
                long deltaFiles = dimFiles.filter(p -> p.getFileName().toString().endsWith(".v22c")).count();
                assertEquals(0L, deltaFiles, "Zero .v22c files may be written to disk for unchanged Base columns!");
            }

            // 3) Genuine block modification at (0, 0) -> writes .v22c; then player reverts (0, 0) back to Base state
            //    WHILE activeDeltas[(0,0)] holds modifiedHash -> MUST write revert .v22c so clients revert too!
            V22Codec.ColumnPayload modified00 = sampleColumn(0, 0, "minecraft:diamond_block", "minecraft:obsidian");
            assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, modified00));
            assertEquals(1, store.activeDeltaCountTotal());
            assertEquals(1, pipeline.flushReadyBeat().size());

            assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, initial64.get(0)),
                    "Reverting back to Base column while an activeDelta overrides slot MUST emit Delta to clients!");
            assertEquals(1, store.activeDeltaCountTotal());
            assertEquals(1, pipeline.flushReadyBeat().size());

            // 4) Compact 4 modified slots -> verify compacted Base updates baseColHashes64 and deduplicates post-compaction!
            V22BaseCompactor lowThreshCompactor = new V22BaseCompactor(store, 4, 3);
            List<V22Codec.ColumnPayload> edited4 = List.of(
                    sampleColumn(0, 0, "minecraft:emerald_block", "minecraft:stone"),
                    sampleColumn(1, 0, "minecraft:emerald_block", "minecraft:stone"),
                    sampleColumn(2, 0, "minecraft:emerald_block", "minecraft:stone"),
                    sampleColumn(3, 0, "minecraft:emerald_block", "minecraft:stone"));
            for (V22Codec.ColumnPayload c : edited4) {
                store.putDelta(epoch, DIM_OVERWORLD, c.chunkX(), c.chunkZ(), V22Codec.encodeDelta(c, 3));
            }
            assertEquals(V22BaseCompactor.CompactionStatus.COMPACTED,
                    lowThreshCompactor.compactRegion(DIM_OVERWORLD, 0, 0).status());
            assertEquals(0, store.activeDeltaCountTotal());

            for (V22Codec.ColumnPayload c : edited4) {
                V22RegionStore.PutDeltaOutcome out =
                        store.putDelta(epoch, DIM_OVERWORLD, c.chunkX(), c.chunkZ(), V22Codec.encodeDelta(c, 3));
                assertTrue(out.isUnchanged(), "Post-compaction Base MUST deduplicate compacted columns!");
            }
            // Unchanged slot 10 from original cold Base MUST also still deduplicate after compaction!
            V22RegionStore.PutDeltaOutcome slot10Out = store.putDelta(
                    epoch, DIM_OVERWORLD, 10, 0, V22Codec.encodeDelta(initial64.get(10), 3));
            assertTrue(slot10Out.isUnchanged());
        }

        // 5) Clean reopen from v24 index.bin -> baseColHashes64 persisted in index.bin!
        try (V22RegionStore reopened = V22RegionStore.open(rootDir, id, 600L)) {
            assertTrue(reopened.skippedStartupDiskScan(), "Clean close must hit fast startup without directory scan");
            V22Codec.EncodedBlob sameEdited0 = V22Codec.encodeDelta(
                    sampleColumn(0, 0, "minecraft:emerald_block", "minecraft:stone"), 3);
            V22RegionStore.PutDeltaOutcome out = reopened.putDelta(DIM_OVERWORLD, 0, 0, sameEdited0);
            assertTrue(out.isUnchanged(), "Reloaded v24 index.bin MUST preserve baseColHashes64 immediately!");
        }
    }

    // -------------------------------------------------------------------------
    // 2. Legacy index.bin (v23) & Legacy commit.log Backward Compatibility
    // -------------------------------------------------------------------------

    @Test
    void legacyV23IndexBinAndCommitLogLoadCleanlyAndLazyBackfillBaseColHashes() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-v23", "world-v23", 1L, "fedcba9876543210");
        Path rootDir = tmp.resolve("legacy-v23-root");
        Path activeDir = rootDir.resolve(id.localStorageDirectoryName());
        Files.createDirectories(activeDir.resolve(DIM_OVERWORLD));

        V22Codec.ColumnPayload baseCol0 = sampleColumn(0, 0, "minecraft:stone", "minecraft:coal_ore");
        V22Codec.ColumnPayload baseCol1 = sampleColumn(1, 0, "minecraft:stone", "minecraft:iron_ore");
        V22Codec.ColumnPayload liveDelta2 = sampleColumn(2, 0, "minecraft:gold_block", "minecraft:stone");

        V22Codec.BasePayload basePayload = V22BaseCompactor.buildMergedBase(
                0, 0, null, Map.of(0, baseCol0, 1, baseCol1));
        V22Codec.EncodedBlob baseBlob = V22Codec.encodeBase(basePayload, 3);
        V22Codec.EncodedBlob deltaBlob2 = V22Codec.encodeDelta(liveDelta2, 3);

        // Write actual .v22r and .v22c blobs on disk
        Path baseFile = activeDir.resolve(DIM_OVERWORLD)
                .resolve("r.0.0." + baseBlob.hashHex16() + ".v22r");
        Path deltaFile = activeDir.resolve(DIM_OVERWORLD)
                .resolve("c.2.0." + deltaBlob2.hashHex16() + ".v22c");
        Files.write(baseFile, baseBlob.wireBytes());
        Thread.sleep(10L);
        Files.write(deltaFile, deltaBlob2.wireBytes());

        // Hand-craft an authentic legacy v23 index.bin (NO baseColHashes64 field!)
        WireBytes.Writer w = new WireBytes.Writer(256);
        w.writeInt(V22StorePersistence.INDEX_MAGIC);
        w.writeByte(V22StorePersistence.INDEX_VERSION_LEGACY_V23); // version 23!
        w.writeUtf(id.canonicalSigningPayload(), 1024);
        w.writeVarInt(1); // 1 region
        w.writeUtf(DIM_OVERWORLD, 256);
        V22Codec.writeZigZag(w, 0);
        V22Codec.writeZigZag(w, 0);
        w.writeLong(baseBlob.hash64());
        for (int b = 0; b < 4; b++) {
            w.writeLong(basePayload.presenceBitmap()[b]);
        }
        w.writeVarInt(1); // 1 active delta at slot 2
        w.writeByte(2);
        w.writeLong(deltaBlob2.hash64());
        int bodyLen = w.size();
        w.writeLong(Xxh3Hash64.rawHash(w.internalArray(), 0, bodyLen));
        Files.write(activeDir.resolve(V22RegionStore.INDEX_FILE_NAME), w.toByteArray());

        // Also append a legacy v23 LOG_OP_PUT_BASE_DIRECT record (without trailing colHashes!) for region (1, 0)
        V22Codec.ColumnPayload reg1Col = sampleColumn(16, 0, "minecraft:sandstone", "minecraft:sand");
        V22Codec.BasePayload reg1Base = V22BaseCompactor.buildMergedBase(1, 0, null, Map.of(0, reg1Col));
        V22Codec.EncodedBlob reg1Blob = V22Codec.encodeBase(reg1Base, 3);
        Files.write(
                activeDir.resolve(DIM_OVERWORLD).resolve("r.1.0." + reg1Blob.hashHex16() + ".v22r"),
                reg1Blob.wireBytes());

        WireBytes.Writer logW = new WireBytes.Writer(128).reserveBytes(14);
        logW.writeByte((byte) 2); // LOG_OP_PUT_BASE_DIRECT
        logW.writeUtf(DIM_OVERWORLD, 256);
        V22Codec.writeZigZag(logW, 1);
        V22Codec.writeZigZag(logW, 0);
        logW.writeLong(reg1Blob.hash64());
        for (int b = 0; b < 4; b++) {
            logW.writeLong(reg1Base.presenceBitmap()[b]);
        }
        int logBodyLen = logW.size() - 14;
        long logChecksum = Xxh3Hash64.rawHash(logW.internalArray(), 14, logBodyLen);
        logW.setShortBE(0, (short) 0x564C);
        logW.setIntBE(2, logBodyLen);
        logW.setLongBE(6, logChecksum);
        Files.write(activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME), logW.toByteArray());

        try (V22RegionStore store = V22RegionStore.open(rootDir, id, 600L)) {
            assertEquals(23, store.lastLoadedIndexVersionForTest, "Must parse legacy v23 index.bin directly");
            assertEquals(baseBlob.hash64(), store.getBaseHash(DIM_OVERWORLD, 0, 0));
            assertEquals(deltaBlob2.hash64(), store.getActiveDeltaHash(DIM_OVERWORLD, 2, 0));
            assertEquals(reg1Blob.hash64(), store.getBaseHash(DIM_OVERWORLD, 1, 0));

            // Lazy backfill on first putDelta to v23-loaded Base regions (0,0) and (1,0):
            assertTrue(store.putDelta(DIM_OVERWORLD, 0, 0, V22Codec.encodeDelta(baseCol0, 3)).isUnchanged(),
                    "v23-loaded region MUST lazily backfill baseColHashes64 and deduplicate unchanged column!");
            assertTrue(store.putDelta(DIM_OVERWORLD, 16, 0, V22Codec.encodeDelta(reg1Col, 3)).isUnchanged(),
                    "Legacy commit.log Base region MUST also lazily backfill baseColHashes64 and deduplicate!");
        }
    }

    // -------------------------------------------------------------------------
    // 3. S-P1-5: 0-Byte / Corrupt-Header Blob Eviction & Clean-Shutdown Marker
    // -------------------------------------------------------------------------

    @Test
    void sP1_5_zeroByteAndCorruptHeaderBlobsAreEvictedOnIndexLoadAndCommitLogReplay() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-corrupt", "world-corrupt", 1L, "abcdef1234567890");
        Path rootDir = tmp.resolve("sp1-5-corrupt");

        V22Codec.EncodedBlob goodBase = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(0, 0, null,
                        Map.of(0, sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"))), 3);
        V22Codec.EncodedBlob truncatedIndexDelta = V22Codec.encodeDelta(
                sampleColumn(1, 0, "minecraft:gold_block", "minecraft:stone"), 3);
        V22Codec.EncodedBlob zeroByteLogDelta = V22Codec.encodeDelta(
                sampleColumn(2, 0, "minecraft:diamond_block", "minecraft:stone"), 3);
        V22Codec.EncodedBlob corruptHdrLogBase = V22Codec.encodeBase(
                V22BaseCompactor.buildMergedBase(1, 0, null,
                        Map.of(0, sampleColumn(16, 0, "minecraft:iron_block", "minecraft:stone"))), 3);

        Path activeDir;
        Path truncatedIndexDeltaPath;
        Path zeroByteLogDeltaPath;
        Path corruptHdrLogBasePath;
        {
            // Simulate unclosed crash after checkpointing index.bin + appending commit.log records
            // whose target files suffered power-loss 0-byte truncation / corrupt headers!
            V22RegionStore unclosed = V22RegionStore.open(rootDir, id, 600L);
            activeDir = unclosed.rootDir();
            unclosed.putBaseDirect(DIM_OVERWORLD, 0, 0, goodBase, new long[]{1L, 0L, 0L, 0L});
            unclosed.putDelta(DIM_OVERWORLD, 1, 0, truncatedIndexDelta);
            unclosed.saveIndexIfDirty();

            unclosed.putDelta(DIM_OVERWORLD, 2, 0, zeroByteLogDelta);
            unclosed.putBaseDirect(DIM_OVERWORLD, 1, 0, corruptHdrLogBase, new long[]{1L, 0L, 0L, 0L});

            truncatedIndexDeltaPath = unclosed.deltaFilePath(DIM_OVERWORLD, 1, 0, truncatedIndexDelta.hash64());
            zeroByteLogDeltaPath = unclosed.deltaFilePath(DIM_OVERWORLD, 2, 0, zeroByteLogDelta.hash64());
            corruptHdrLogBasePath = unclosed.baseFilePath(DIM_OVERWORLD, 1, 0, corruptHdrLogBase.hash64());

            // Truncate (1, 0) and (2, 0) to 0 bytes, and corrupt (1, 0) Base 19-byte header magic!
            Files.write(truncatedIndexDeltaPath, new byte[0], StandardOpenOption.TRUNCATE_EXISTING);
            Files.write(zeroByteLogDeltaPath, new byte[0], StandardOpenOption.TRUNCATE_EXISTING);
            byte[] badHdr = corruptHdrLogBase.wireBytes().clone();
            badHdr[0] = 0x00; // corrupt magic
            Files.write(corruptHdrLogBasePath, badHdr, StandardOpenOption.TRUNCATE_EXISTING);
        }

        assertFalse(Files.exists(activeDir.resolve(V22RegionStore.CLEAN_SHUTDOWN_MARKER_FILE_NAME)),
                "Crashed store must not have clean.shutdown marker");

        try (V22RegionStore recovered = V22RegionStore.open(rootDir, id, 600L)) {
            assertFalse(recovered.skippedStartupDiskScan(),
                    "Unclean crash with corrupt blobs MUST run full reconciliation");
            assertEquals(goodBase.hash64(), recovered.getBaseHash(DIM_OVERWORLD, 0, 0),
                    "Valid Base in region (0,0) must survive");
            assertEquals(0L, recovered.getActiveDeltaHash(DIM_OVERWORLD, 1, 0),
                    "0-byte indexed Delta MUST be evicted instead of kept as permanent 404!");
            assertEquals(0L, recovered.getActiveDeltaHash(DIM_OVERWORLD, 2, 0),
                    "0-byte commit.log Delta MUST be evicted instead of kept as permanent 404!");
            assertEquals(0L, recovered.getBaseHash(DIM_OVERWORLD, 1, 0),
                    "Corrupt-header commit.log Base MUST be evicted!");
            assertFalse(Files.exists(truncatedIndexDeltaPath));
            assertFalse(Files.exists(zeroByteLogDeltaPath));
            assertFalse(Files.exists(corruptHdrLogBasePath));
        }

        assertTrue(Files.isRegularFile(activeDir.resolve(V22RegionStore.CLEAN_SHUTDOWN_MARKER_FILE_NAME)),
                "Clean close() must write clean.shutdown marker");
        try (V22RegionStore fastRestart = V22RegionStore.open(rootDir, id, 600L)) {
            assertTrue(fastRestart.skippedStartupDiskScan(),
                    "Cleanly closed store MUST skip full directory scan on next startup!");
            assertFalse(Files.exists(activeDir.resolve(V22RegionStore.CLEAN_SHUTDOWN_MARKER_FILE_NAME)),
                    "clean.shutdown marker MUST be consumed immediately on open so later crashes are detected!");
            assertNotNull(fastRestart.snapshotRegion(DIM_OVERWORLD, 0, 0));
        }
    }

    // -------------------------------------------------------------------------
    // 4. S-P1-5: pending-dirty.bin Graceful Drain, Persistence & Startup Replay
    // -------------------------------------------------------------------------

    @Test
    void sP1_5_pipelineCloseDrainsSubmittedTasksAndPersistsUnencodedDirtyQueueToPendingDirtyBin() throws Exception {
        CdnIdentity id = new CdnIdentity("mctg", "srv-dirty", "world-dirty", 1L, "0011223344556677");
        Path rootDir = tmp.resolve("sp1-5-pending-dirty");

        V22Codec.ColumnPayload inFlightCol = sampleColumn(3, 3, "minecraft:gold_block", "minecraft:stone");
        long expectedInFlightHash = V22Codec.encodeDelta(inFlightCol, 3).hash64();
        V22Codec.ColumnPayload preExistingCol = sampleColumn(9, 10, "minecraft:dirt", "minecraft:stone");

        try (V22RegionStore store = V22RegionStore.open(rootDir, id, 600L)) {
            long epoch = store.currentEpoch();
            // Seed (9, 10) as previously published before the final pre-shutdown edit!
            store.putDelta(epoch, DIM_OVERWORLD, 9, 10, V22Codec.encodeDelta(preExistingCol, 3));
            assertTrue(store.hasPublishedColumn(DIM_OVERWORLD, 9, 10));

            CountDownLatch encodeEntered = new CountDownLatch(1);
            try (V22PublishPipeline p1 = new V22PublishPipeline(
                    store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
                assertEquals(0, p1.initialReplayedDirtyCount()); // no pending-dirty.bin initially

                p1.beforeColumnCommitHookForTest = (k, ord) -> {
                    if (k.chunkX() == 3 && k.chunkZ() == 3) {
                        encodeEntered.countDown();
                        try {
                            Thread.sleep(60L); // finishes well inside 5s graceful drain!
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                };
                assertTrue(p1.submitCapturedColumn(
                        epoch, new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 3, 3), inFlightCol));
                assertTrue(encodeEntered.await(3, TimeUnit.SECONDS));

                // Also mark (9, 10) and (-4, 12) dirty WITHOUT polling before /stop!
                p1.markDirty(DIM_OVERWORLD, 9, 10);
                p1.markDirty(DIM_OVERWORLD, -4, 12);
            }

            // 1) In-flight task (3, 3) MUST have drained and committed cleanly during p1.close()!
            assertEquals(expectedInFlightHash, store.getActiveDeltaHash(DIM_OVERWORLD, 3, 3),
                    "Already-submitted encodePool task MUST finish committing during graceful close()!");

            // 2) Unpolled (9, 10) and (-4, 12) MUST be persisted to pending-dirty.bin!
            Path pendingFile = store.rootDir().resolve(V22PublishPipeline.PENDING_DIRTY_FILE_NAME);
            assertTrue(Files.isRegularFile(pendingFile), "Unpolled dirtyQueue coordinates must be saved on close()");
        }

        // Restart store + pipeline -> pending-dirty.bin MUST auto-replay into dirtyQueue AND mark (9, 10) stale!
        try (V22RegionStore store2 = V22RegionStore.open(rootDir, id, 600L)) {
            try (V22PublishPipeline p2 = new V22PublishPipeline(
                    store2, new V22BaseCompactor(store2, 64, 3), 3, 0, 2, "")) {
                assertEquals(2, p2.initialReplayedDirtyCount());
                assertEquals(2, p2.pendingDirtyCount());
                assertFalse(store2.hasPublishedColumn(DIM_OVERWORLD, 9, 10),
                        "Replayed dirty column MUST report needs-refresh until re-committed!");

                // Simulate tick 1 polling when (9, 10) is unloaded (releaseUnscheduled(false))
                // and (-4, 12) is loaded & committed:
                List<V22PublishPipeline.ColumnKey> polled = p2.pollDirtyBatch(8, k -> true);
                assertEquals(2, polled.size());
                for (V22PublishPipeline.ColumnKey k : polled) {
                    if (k.chunkX() == 9 && k.chunkZ() == 10) {
                        p2.releaseUnscheduled(k, false);
                    } else {
                        assertTrue(p2.encodeAndCommitDirect(
                                store2.currentEpoch(), k.dimKey(), sampleColumn(k.chunkX(), k.chunkZ(), "minecraft:stone", "minecraft:sand")));
                    }
                }
                // Even after releaseUnscheduled(false), (9, 10) remains marked stale in store2 so OnDemand/load refreshes it!
                assertFalse(store2.hasPublishedColumn(DIM_OVERWORLD, 9, 10));
                assertEquals(0L, store2.getPublishedTile8x8Mask(DIM_OVERWORLD, 0, 0, 1, 1));

                // Now OnDemand .mca conversion refreshes (9, 10) -> clears stale marker!
                V22Codec.ColumnPayload updated910 = sampleColumn(9, 10, "minecraft:emerald_block", "minecraft:stone");
                assertTrue(p2.encodeAndCommitDirect(store2.currentEpoch(), DIM_OVERWORLD, updated910));
                assertTrue(store2.hasPublishedColumn(DIM_OVERWORLD, 9, 10));
            }
            assertFalse(Files.exists(store2.rootDir().resolve(V22PublishPipeline.PENDING_DIRTY_FILE_NAME)),
                    "pending-dirty.bin MUST be deleted once all replayed dirty columns are committed!");
        }
    }

    // -------------------------------------------------------------------------
    // 5. S-P1-5: Historical <identityDir> Asynchronous LRU Cleanup & GraceTicket Dedup
    // -------------------------------------------------------------------------

    @Test
    void sP1_5_historicalIdentityLruCleanupAndGraceTicketDeduplicationPreventUnboundedGrowth() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000_000L);
        long graceNanos = TimeUnit.MINUTES.toNanos(10);
        Path baseRoot = tmp.resolve("sp1-5-lru-and-grace");

        CdnIdentity id1 = new CdnIdentity("mctg", "survival-1", "w-1", 1L, "0000000000000001");
        CdnIdentity id2 = new CdnIdentity("mctg", "survival-1", "w-1", 1L, "0000000000000002");
        CdnIdentity id3 = new CdnIdentity("mctg", "survival-1", "w-1", 1L, "0000000000000003");
        CdnIdentity id4 = new CdnIdentity("mctg", "survival-1", "w-1", 1L, "0000000000000004");
        CdnIdentity id5 = new CdnIdentity("mctg", "survival-1", "w-1", 1L, "0000000000000005");
        CdnIdentity otherServerId = new CdnIdentity("mctg", "creative-2", "w-2", 1L, "0000000000000001");

        // Create an unrelated sibling server directory in the same baseRoot -> MUST NEVER be deleted!
        try (V22RegionStore otherStore = V22RegionStore.open(baseRoot, otherServerId, graceNanos, fakeClock::get)) {
            otherStore.putDelta(DIM_OVERWORLD, 0, 0,
                    V22Codec.encodeDelta(sampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"), 3));
        }
        Path otherDir = baseRoot.resolve(otherServerId.localStorageDirectoryName());

        try (V22RegionStore store = V22RegionStore.open(baseRoot, id1, graceNanos, fakeClock::get)) {
            V22Codec.EncodedBlob blobA = V22Codec.encodeDelta(
                    sampleColumn(4, 4, "minecraft:redstone_lamp", "minecraft:stone"), 3);
            V22Codec.EncodedBlob blobB = V22Codec.encodeDelta(
                    sampleColumn(4, 4, "minecraft:glowstone", "minecraft:stone"), 3);

            // 1) 500 high-frequency redstone toggles A <-> B on chunk (4, 4):
            //    graceQueue MUST hold at most 2 tickets (NOT 500!), while tracking extended expiration!
            for (int flip = 0; flip < 250; flip++) {
                store.putDelta(DIM_OVERWORLD, 4, 4, blobA);
                store.putDelta(DIM_OVERWORLD, 4, 4, blobB);
            }
            assertTrue(store.graceQueueSizeForTest() <= 2,
                    "GraceTicket deduplication failed: queue size was " + store.graceQueueSizeForTest());

            // Advance 5 minutes, reactivate A and re-retire A -> A's grace extends to t + 15m while ticket was at t + 10m!
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(5));
            store.putDelta(DIM_OVERWORLD, 4, 4, blobA);
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(1)); // t = +6m -> A's new expiration is +16m
            store.putDelta(DIM_OVERWORLD, 4, 4, blobB);
            assertTrue(store.graceQueueSizeForTest() <= 2);

            // At t = +11m (past original +10m ticket, before extended +16m!), A MUST NOT be deleted!
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(5)); // total +11m
            assertEquals(0, store.reapExpiredGraceFiles(),
                    "Deferred GraceTicket re-enqueue MUST protect blobA until extended +16m expiry!");
            assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 4, 4, blobA.hash64()));

            // At t = +17m -> extended grace expired -> blobA is cleanly deleted!
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(6)); // total +17m
            assertEquals(1, store.reapExpiredGraceFiles());
            assertNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 4, 4, blobA.hash64()));

            // 2) Rotate across id1 -> id2 -> id3 -> id4 -> id5 and run async LRU cleanup (keep = 2 historical)
            for (CdnIdentity next : List.of(id2, id3, id4, id5)) {
                store.switchIdentity(next);
                store.putDelta(DIM_OVERWORLD, 0, 0, blobA);
            }
            // Before async cleanup, all 5 dirs exist (switchIdentity has zero synchronous deletion)
            for (CdnIdentity cid : List.of(id1, id2, id3, id4, id5)) {
                assertTrue(Files.isDirectory(baseRoot.resolve(cid.localStorageDirectoryName())));
            }

            int reaped = store.reapHistoricalIdentityDirsAsync(2).get(5, TimeUnit.SECONDS);
            assertEquals(2, reaped, "Must reap oldest 2 excess identity directories (id1, id2)");

            assertFalse(Files.exists(baseRoot.resolve(id1.localStorageDirectoryName())));
            assertFalse(Files.exists(baseRoot.resolve(id2.localStorageDirectoryName())));
            assertTrue(Files.isDirectory(baseRoot.resolve(id3.localStorageDirectoryName())), "Recent historical id3 retained");
            assertTrue(Files.isDirectory(baseRoot.resolve(id4.localStorageDirectoryName())), "Recent historical id4 retained");
            assertTrue(Files.isDirectory(baseRoot.resolve(id5.localStorageDirectoryName())), "Active id5 retained");
            assertTrue(Files.isDirectory(otherDir), "Other serverId directory MUST NEVER be touched!");
        }
    }

    // -------------------------------------------------------------------------
    // 6. S-P1-1: OnDemandLodScheduler Spiral Scan Early Exit & Anvil HeaderCache
    // -------------------------------------------------------------------------

    @Test
    void sP1_1_spiralScanStopsEarlyMatchesExactEuclideanOrderSkipsInFlightAndCachesMcaHeader() throws Exception {
        CountDownLatch blockConvert = new CountDownLatch(1);
        CountDownLatch enteredConvert = new CountDownLatch(1);

        var cfg = new OnDemandLodScheduler.Config(
                true, 256,
                true, 256, 1, "",
                1, "",
                true, OnDemandLodScheduler.TerrainGenMode.FEATURES, 128, 1, "",
                false, 50.0, 256, 128);

        var backend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                return TileProbeResult.EXISTS_ON_DISK;
            }

            @Override
            public int convertTileFromDisk(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, Executor lodEncodeExecutor, BooleanSupplier cancelled) {
                enteredConvert.countDown();
                try {
                    blockConvert.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 64;
            }

            @Override
            public int generateTileTerrain(
                    String dimKey,
                    OnDemandLodScheduler.TileCoord tile,
                    OnDemandLodScheduler.TerrainGenMode mode,
                    Executor lodEncodeExecutor,
                    BooleanSupplier shouldYield,
                    BooleanSupplier cancelled) {
                return 64;
            }

            @Override
            public int activeNativeGenerationCount() {
                return 0;
            }

            @Override
            public double currentServerMspt() {
                return 5.0;
            }

            @Override
            public boolean isPlayerNearTile(UUID playerId, String dimKey, int centerCx, int centerCz, int maxDist) {
                return true;
            }
        };

        UUID player = UUID.randomUUID();
        try (OnDemandLodScheduler scheduler = new OnDemandLodScheduler(cfg, backend)) {
            int centerCx = 13;
            int centerCz = -19;
            int radius = 256; // 65 x 65 = 4,225 tiles in full square!
            AtomicInteger filterCalls = new AtomicInteger();

            List<OnDemandLodScheduler.TileCoord> batch1 = scheduler.collectCandidateTilesAround(
                    DIM_OVERWORLD, centerCx, centerCz, radius, 64, t -> {
                        filterCalls.incrementAndGet();
                        return true;
                    });
            assertEquals(64, batch1.size());
            assertTrue(scheduler.lastScanVisitedTilesForTest < 250,
                    "Spiral scan MUST stop early (<250 visited out of 4,225), got " + scheduler.lastScanVisitedTilesForTest);
            assertTrue(filterCalls.get() < 120,
                    "Distance bound MUST prune corner candidates before invoking needsWorkFilter!");

            // Verify exact Euclidean nearest-first parity against brute-force 4,225-tile sort!
            List<OnDemandLodScheduler.TileCoord> bruteForce = new ArrayList<>();
            for (int gtz = (centerCz - radius) >> 3; gtz <= (centerCz + radius) >> 3; gtz++) {
                for (int gtx = (centerCx - radius) >> 3; gtx <= (centerCx + radius) >> 3; gtx++) {
                    OnDemandLodScheduler.TileCoord tc =
                            new OnDemandLodScheduler.TileCoord(gtx >> 2, gtz >> 2, gtx & 3, gtz & 3);
                    if (Math.max(Math.abs(tc.centerChunkX() - centerCx), Math.abs(tc.centerChunkZ() - centerCz)) <= radius) {
                        bruteForce.add(tc);
                    }
                }
            }
            bruteForce.sort(Comparator.comparingLong((OnDemandLodScheduler.TileCoord t) -> {
                long dx = (long) t.centerChunkX() - centerCx;
                long dz = (long) t.centerChunkZ() - centerCz;
                return dx * dx + dz * dz;
            }).thenComparingInt(t -> (t.regionZ() << 2) | t.tileZ())
              .thenComparingInt(t -> (t.regionX() << 2) | t.tileX()));
            assertEquals(bruteForce.subList(0, 64), batch1,
                    "Spiral early-exit scan MUST produce exact Euclidean nearest-first ordering!");

            // Submit batch1 (1 in-flight + 63 pending in diskPending) -> next scan MUST skip all 64 and return 64..127!
            assertEquals(64, scheduler.submitPlayerTiles(player, DIM_OVERWORLD, centerCx, centerCz, batch1));
            assertTrue(enteredConvert.await(3, TimeUnit.SECONDS));
            assertTrue(scheduler.isTileQueuedOrInFlight(DIM_OVERWORLD, batch1.get(0)));

            List<OnDemandLodScheduler.TileCoord> batch2 = scheduler.collectCandidateTilesAround(
                    DIM_OVERWORLD, centerCx, centerCz, radius, 64, null);
            assertEquals(64, batch2.size());
            for (OnDemandLodScheduler.TileCoord t : batch1) {
                assertFalse(batch2.contains(t), "Queued/in-flight tile MUST be skipped by subsequent scan!");
            }
            assertEquals(bruteForce.subList(64, 128), batch2);
            blockConvert.countDown();
        }

        // Also verify AnvilRegionReader.HeaderCache & pure-RAM peekCachedHeaderSnapshot!
        Path mcaDir = tmp.resolve("mca-cache-test");
        Files.createDirectories(mcaDir);
        Path mcaFile = AnvilRegionReader.regionFilePath(mcaDir, 0, 0);
        AnvilRegionReader.clearHeaderCache();
        assertNull(AnvilRegionReader.peekCachedHeaderSnapshot(mcaFile));

        byte[] mcaBytes = new byte[12288];
        ByteBuffer.wrap(mcaBytes).order(ByteOrder.BIG_ENDIAN).putInt(0, (2 << 8) | 1);
        try (var out = new java.io.ByteArrayOutputStream(); var def = new DeflaterOutputStream(out)) {
            def.write(new byte[]{10, 0, 0});
        }
        Files.write(mcaFile, mcaBytes);

        AnvilRegionReader.McaHeaderSnapshot snap = AnvilRegionReader.readHeaderSnapshot(mcaFile);
        assertTrue(snap.exists());
        assertEquals(1L, snap.tile8x8ExistenceMask(0, 0));
        assertSame(snap, AnvilRegionReader.peekCachedHeaderSnapshot(mcaFile),
                "peekCachedHeaderSnapshot MUST return cached snapshot in pure RAM with 0 disk I/O");

        AnvilRegionReader.HeaderCache customCache =
                new AnvilRegionReader.HeaderCache(64, TimeUnit.SECONDS.toNanos(5));
        assertEquals(1L, customCache.readTile8x8ExistenceMask(mcaFile, 0, 0));
        assertNotNull(customCache.peekSnapshot(mcaFile));
    }

    // -------------------------------------------------------------------------
    // 7. S-P1-4: V22Codec Tall Custom Dimension Safe Section Clamping
    // -------------------------------------------------------------------------

    @Test
    void sP1_4_v22CodecClampsOutOfRangeCustomDimensionSectionsWhileKeepingDecodeValidationStrict() {
        IdentityDictionary dict = new IdentityDictionary();
        String[] stoneBlocks = new String[4096];
        Arrays.fill(stoneBlocks, "minecraft:stone");
        String[] skyBarrierBlocks = new String[4096];
        Arrays.fill(skyBarrierBlocks, "minecraft:barrier");
        String[] voidBedrockBlocks = new String[4096];
        Arrays.fill(voidBedrockBlocks, "minecraft:bedrock");
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");

        V22Codec.EncodedSection tooLow = V22Codec.packSection(-280, voidBedrockBlocks, biomes, null, null, dict);
        V22Codec.EncodedSection validBottom = V22Codec.packSection(-256, stoneBlocks, biomes, null, null, dict);
        V22Codec.EncodedSection validTop = V22Codec.packSection(255, stoneBlocks, biomes, null, null, dict);
        V22Codec.EncodedSection tooHigh = V22Codec.packSection(290, skyBarrierBlocks, biomes, null, null, dict);

        // 1) ColumnPayload from custom [-300, 320] dimension clamps cleanly to [-256, 255] & strips OOB sections + orphan dict!
        V22Codec.ColumnPayload clampedCol = new V22Codec.ColumnPayload(
                5, -7, -300, 320, true, dict.entries(),
                List.of(tooLow, validBottom, validTop, tooHigh));
        assertEquals(V22Codec.VOXY_MIN_SAFE_SECTION_Y, clampedCol.minSectionY());
        assertEquals(V22Codec.VOXY_MAX_SAFE_SECTION_Y, clampedCol.maxSectionY());
        assertEquals(2, clampedCol.sections().size());
        assertEquals(-256, clampedCol.sections().get(0).sectionY());
        assertEquals(255, clampedCol.sections().get(1).sectionY());
        assertFalse(clampedCol.dictionary().contains("minecraft:barrier"),
                "Orphan dictionary entry from stripped OOB section MUST be compacted out!");

        V22Codec.EncodedBlob deltaBlob = V22Codec.encodeDelta(clampedCol, 3);
        V22Codec.ColumnPayload decodedDelta = V22Codec.decodeDelta(deltaBlob.wireBytes(), deltaBlob.hash64());
        assertEquals(-256, decodedDelta.minSectionY());
        assertEquals(255, decodedDelta.maxSectionY());
        assertEquals(2, decodedDelta.sections().size());

        // 2) Entirely out-of-range dimension [260, 300] clamps cleanly to empty 0-section column without throwing!
        V22Codec.ColumnPayload allAbove = new V22Codec.ColumnPayload(
                0, 0, 260, 300, true, dict.entries(), List.of(tooHigh));
        assertTrue(allAbove.sections().isEmpty());
        assertEquals(255, allAbove.minSectionY());
        assertEquals(255, allAbove.maxSectionY());
        assertNotNull(V22Codec.encodeDelta(allAbove, 3));

        // 3) BasePayload also clamps bounds & strips OOB sections cleanly
        V22Codec.BasePayload mergedBase = V22BaseCompactor.buildMergedBase(0, 0, null, Map.of(0, clampedCol));
        V22Codec.EncodedBlob baseBlob = V22Codec.encodeBase(mergedBase, 3);
        assertEquals(1, V22Codec.decodeBase(baseBlob.wireBytes(), baseBlob.hash64()).presentColumnCount());

        // 4) Strict decode & validateSectionBounds MUST STILL reject out-of-bounds wire payloads!
        assertThrows(IllegalArgumentException.class, () -> V22Codec.validateSectionBounds(-257, 0));
        assertThrows(IllegalArgumentException.class, () -> V22Codec.validateSectionBounds(0, 256));
        assertThrows(IllegalArgumentException.class, () -> V22Codec.clampSectionBounds(10, 5));

        // Craft raw uncompressed KIND_DELTA wire frame with minSectionY = -257 -> decodeDelta MUST throw WireFormatException!
        WireBytes.Writer rawW = new WireBytes.Writer(64);
        rawW.writeByte(V22Codec.KIND_DELTA);
        V22Codec.writeZigZag(rawW, 0);
        V22Codec.writeZigZag(rawW, 0);
        V22Codec.writeZigZag(rawW, -257); // illegal wire minSectionY!
        V22Codec.writeZigZag(rawW, 19);
        rawW.writeByte(1);
        rawW.writeVarInt(0);
        rawW.writeVarInt(0);
        byte[] rawPayload = rawW.toByteArray();
        long rawHash = Xxh3Hash64.nonZeroHash(rawPayload);
        byte[] framedBadBounds = new byte[V22Codec.HEADER_BYTES + rawPayload.length];
        ByteBuffer hb = ByteBuffer.wrap(framedBadBounds, 0, V22Codec.HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        hb.putInt(V22Codec.MAGIC);
        hb.put((byte) V22Codec.FORMAT_VERSION);
        hb.put(V22Codec.KIND_DELTA);
        hb.put(V22Codec.CODEC_RAW);
        hb.putInt(rawPayload.length);
        hb.putLong(rawHash);
        System.arraycopy(rawPayload, 0, framedBadBounds, V22Codec.HEADER_BYTES, rawPayload.length);
        assertThrows(WireFormatException.class, () -> V22Codec.decodeDelta(framedBadBounds, rawHash),
                "Wire decoder MUST remain strictly bounded against out-of-range minSectionY/maxSectionY!");
    }

    // -------------------------------------------------------------------------
    // 8. S-P2-2: Exact 256-Bit Beat Bitmap & MctgSubServerConfig Validation Warnings
    // -------------------------------------------------------------------------

    @Test
    void sP2_2_exact256BitBeatBitmapAcrossAllWordsAndSubServerConfigWarnings() throws Exception {
        // 1) Verify all 4 64-bit words (slots 0, 63, 64, 127, 128, 191, 255) across 12 empty beats (> 180s)!
        Path storeDir = tmp.resolve("sp2-2-bitmap");
        int[] boundarySlots = {0, 63, 64, 127, 128, 191, 255};
        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             V22PublishPipeline pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 7, 3), 3, 0, 2, "")) {
            long epoch = store.currentEpoch();

            // Seed initial Base so compaction uses non-zero oldBaseHash64 fast-forward
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 0, 0,
                    List.of(sampleColumn(5, 5, "minecraft:stone", "minecraft:dirt"))));
            pipeline.flushReadyBeat();

            for (int slot : boundarySlots) {
                int cx = CdnUrlSchema.chunkXFromBase(0, slot);
                int cz = CdnUrlSchema.chunkZFromBase(0, slot);
                assertTrue(pipeline.encodeAndCommitDirect(
                        epoch, DIM_OVERWORLD, sampleColumn(cx, cz, "minecraft:gold_block", "minecraft:stone")));
            }
            assertEquals(1, pipeline.flushReadyBeat().size()); // broadcasts all 7 boundary slots & compacts!
            assertTrue(pipeline.awaitIdle(5_000L));

            long[] bmpBefore = pipeline.historicalDeltaBitmapForTest(DIM_OVERWORLD, 0, 0);
            for (int slot : boundarySlots) {
                assertNotEquals(0L, bmpBefore[slot >>> 6] & (1L << (slot & 63)),
                        "Bit " + slot + " MUST be set in 256-bit historical bitmap");
            }

            // Emit pure fast-forward compaction beat + 12 completely empty beats (180 seconds!)
            assertEquals(1, pipeline.flushReadyBeat().size());
            for (int i = 0; i < 12; i++) {
                assertTrue(pipeline.flushReadyBeat().isEmpty());
            }

            // Standalone cold Base batch 180s later MUST still revoke all 7 boundary slots!
            assertTrue(pipeline.encodeAndCommitBaseBatch(
                    epoch, DIM_OVERWORLD, 0, 0,
                    List.of(sampleColumn(6, 6, "minecraft:moss_block", "minecraft:stone"))));
            List<BridgeControlWire.Beat15sUpdate> coldBeat = pipeline.flushReadyBeat();
            assertEquals(1, coldBeat.size());
            short[] expectedShortSlots = {0, 63, 64, 127, 128, 191, 255};
            assertArrayEquals(expectedShortSlots, coldBeat.get(0).merges().get(0).absorbedIndices());
            assertArrayEquals(new long[4], pipeline.historicalDeltaBitmapForTest(DIM_OVERWORLD, 0, 0),
                    "Consumed inactive historical bitmap entries MUST be cleaned up to zero!");
        }

        // 2) MctgSubServerConfig warnings for grace_period_sec < 300 and disk_convert < max_client_requested
        TestSubConfig cleanCfg = TestSubConfig.parse(new TestSubConfig().toYaml());
        assertTrue(cleanCfg.configWarnings().isEmpty(), "Default config must produce 0 warnings");

        TestSubConfig warnCfg = TestSubConfig.parse("""
                enabled: true
                grace_period_sec: 10
                on_demand_lod:
                  enabled: true
                  max_client_requested_distance_chunks: 256
                  disk_convert_enabled: true
                  disk_convert_max_distance_chunks: 192
                """);
        assertEquals(10, warnCfg.gracePeriodSec,
                "Low grace_period_sec MUST preserve configured value for test compatibility while warning!");
        assertEquals(2, warnCfg.configWarnings().size());
        assertTrue(warnCfg.configWarnings().get(0).contains("grace_period_sec=10"));
        assertTrue(warnCfg.configWarnings().get(1).contains("disk_convert_max_distance_chunks (192)"));
    }

    @Test
    void pendingDirtyReplayResolvedByColdBaseBatchAcrossUnchangedBaseAndPreShutdownActiveDelta() throws Exception {
        Path storeDir = tmp.resolve("store-replay-cold-batch");
        var id = new CdnIdentity("mctg", "replay-batch", "world-rb", 1L, "policy0001");

        List<V22Codec.ColumnPayload> tile00 = new ArrayList<>(64);
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                tile00.add(sampleColumn(dx, dz, "minecraft:stone", "minecraft:dirt"));
            }
        }
        V22Codec.ColumnPayload preStopDeltaCol = sampleColumn(1, 0, "minecraft:cobblestone", "minecraft:dirt");
        V22Codec.ColumnPayload newerMcaCol = sampleColumn(1, 0, "minecraft:diamond_block", "minecraft:gold_block");

        // Session 1: publish Base for tile (0,0), publish pre-stop activeDelta on (1,0), then mark (0,0) & (1,0) dirty before /stop
        try (var store1 = V22RegionStore.open(storeDir, id, 600L);
             var pipe1 = new V22PublishPipeline(store1, new V22BaseCompactor(store1, 64, 3), 3, 0, 2, "")) {
            assertTrue(pipe1.encodeAndCommitBaseBatch(store1.currentEpoch(), DIM_OVERWORLD, 0, 0, tile00));
            assertTrue(pipe1.encodeAndCommitDirect(store1.currentEpoch(), DIM_OVERWORLD, preStopDeltaCol));
            assertEquals(-1L, store1.getPublishedTile8x8Mask(DIM_OVERWORLD, 0, 0, 0, 0));

            // Queue (0,0) [Branch A: no activeDelta, .mca unchanged from Base] and (1,0) [Branch B: has old activeDelta, .mca newer]
            pipe1.markDirty(DIM_OVERWORLD, 0, 0);
            pipe1.markDirty(DIM_OVERWORLD, 1, 0);
        }
        assertTrue(Files.isRegularFile(storeDir.resolve(id.localStorageDirectoryName())
                .resolve(V22PublishPipeline.PENDING_DIRTY_FILE_NAME)));

        // Session 2: restart -> replayPendingDirtyFromDisk marks (0,0) & (1,0) stale; unloaded spawn tick releases them unscheduled
        try (var store2 = V22RegionStore.open(storeDir, id, 600L);
             var pipe2 = new V22PublishPipeline(store2, new V22BaseCompactor(store2, 64, 3), 3, 0, 2, "")) {
            assertEquals(2, pipe2.initialReplayedDirtyCount());
            List<V22PublishPipeline.ColumnKey> polled = pipe2.pollDirtyBatch(16, k -> true);
            assertEquals(2, polled.size());
            for (var k : polled) {
                pipe2.releaseUnscheduled(k, false);
            }
            // Both (0,0) [bit 0] and (1,0) [bit 1] MUST report unpublished (0) in getPublishedTile8x8Mask until refreshed!
            long maskBefore = store2.getPublishedTile8x8Mask(DIM_OVERWORLD, 0, 0, 0, 0);
            assertEquals(-1L & ~0b11L, maskBefore);

            // Branch A: OnDemandLodService converts (0,0) whose .mca content still equals existing Base (hash unchanged)
            assertTrue(pipe2.encodeAndCommitBaseBatch(
                    store2.currentEpoch(), DIM_OVERWORLD, 0, 0, List.of(tile00.get(0))),
                    "Branch A: cold Base batch resolving stale replay slot with unchanged Base hash MUST return true");
            assertTrue(store2.hasPublishedColumn(DIM_OVERWORLD, 0, 0),
                    "Branch A: staleReplayColumns MUST be cleared so (0,0) does not loop 30s .mca re-reads");
            assertEquals(-1L & ~0b10L, store2.getPublishedTile8x8Mask(DIM_OVERWORLD, 0, 0, 0, 0));

            // Branch B: OnDemandLodService converts (1,0) which had pre-shutdown activeDelta, updating it to newerMcaCol!
            assertTrue(pipe2.encodeAndCommitBaseBatch(
                    store2.currentEpoch(), DIM_OVERWORLD, 0, 0, List.of(newerMcaCol)),
                    "Branch B: cold Base batch MUST refresh stale replay activeDelta from .mca");
            assertEquals(-1L, store2.getPublishedTile8x8Mask(DIM_OVERWORLD, 0, 0, 0, 0),
                    "All 64 bits MUST now be published — zero 30s .mca re-read loop!");

            long expectedNewHash = V22Codec.computeDeltaHash64(newerMcaCol);
            var snap = store2.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snap);
            assertEquals(1, snap.deltaHashes64().length);
            assertEquals(expectedNewHash, snap.deltaHashes64()[0],
                    "Branch B: pre-shutdown stale activeDelta MUST be updated to newer .mca column hash");

            List<BridgeControlWire.Beat15sUpdate> beat = pipe2.flushReadyBeat();
            assertEquals(1, beat.size());
            assertEquals(1, beat.get(0).deltas().size());
            assertEquals(expectedNewHash, beat.get(0).deltas().get(0).colHash64());
        }
    }
}
