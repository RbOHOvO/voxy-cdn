package dev.vox.lss.common.cdn;

import dev.vox.lss.common.wire.WireBytes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests covering client sync state audit fixes:
 * C-P0-3 (sibling Voxy RocksDB storage validation), C-P1-1 (region pre-sink rollback),
 * C-P1-6 (v23 client registry fingerprint persistence &amp; legacy v22 compatibility),
 * and C-P2-3(1) (oversized region table pruning &amp; non-blocking closeAsync coordination).
 */
class V22ClientSyncStateAuditFixTest {

    private static final String DIM = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    @Test
    void batchedReceiptWritesPersistTheLastUpdateAndCloseFencesAnActiveWriter(@TempDir Path dir)
            throws Exception {
        Path file = dir.resolve("receipts.bin");
        var state = new V22ClientSyncState(file, 60_000L);
        try {
            synchronized (state) {
                for (int i = 0; i < 64; i++) {
                    state.markBaseApplied("overworld", i, 0, i + 1L);
                    state.requestAsyncFlush();
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!Files.exists(file) && System.nanoTime() < deadline) Thread.sleep(5L);
            assertTrue(Files.exists(file));
            try (var restored = new V22ClientSyncState(file, 0)) {
                assertEquals(64L, restored.getBaseHash("overworld", 63, 0));
            }
            java.util.concurrent.CompletableFuture<Void> close;
            synchronized (state) { // Same monitor as the disk writer, including when dirty is already false.
                close = state.closeAsync();
                assertFalse(close.isDone());
                V22ClientSyncState.awaitPendingCloseFlush(dir.resolve("other.bin"), 1000);
                assertFalse(close.isDone());
            }
            close.get(2, TimeUnit.SECONDS);
        } finally {
            state.close();
        }
    }

    @Test
    void legacyVersion22FileUpgradesCleanlyToVersion23WithRegistryFingerprint(@TempDir Path dir) throws Exception {
        Path syncFile = dir.resolve("v22-sync.bin");

        // Hand-craft a genuine legacy version-22 file (no 8-byte fingerprint field in header)
        WireBytes.Writer w = new WireBytes.Writer(128);
        w.writeInt(0x56323253); // SYNC_MAGIC ("V22S")
        w.writeByte(22);        // SYNC_VERSION_LEGACY
        w.writeVarInt(1);       // 1 region
        w.writeUtf(DIM, 256);
        V22Codec.writeZigZag(w, 3);
        V22Codec.writeZigZag(w, -5);
        w.writeLong(0xCAFE_BABE_1234_5678L);
        w.writeVarInt(1);       // 1 applied delta
        w.writeByte(42);
        w.writeLong(0x1111_2222_3333_4444L);
        byte[] body = w.toByteArray();
        byte[] full = new byte[body.length + 8];
        System.arraycopy(body, 0, full, 0, body.length);
        ByteBuffer.wrap(full, body.length, 8).order(ByteOrder.BIG_ENDIAN).putLong(Xxh3Hash64.rawHash(body));
        Files.write(syncFile, full);

        long runtimeFp = 0x7788_99AA_BBCC_DDEEL;
        try (V22ClientSyncState loaded = new V22ClientSyncState(syncFile, 0L, runtimeFp)) {
            assertFalse(loaded.wasInvalidatedByRegistryMismatch(),
                    "Legacy v22 sync file with 0L stored fingerprint MUST upgrade without invalidation");
            assertEquals(runtimeFp, loaded.clientRegistryFingerprint());
            assertEquals(0xCAFE_BABE_1234_5678L, loaded.getBaseHash(DIM, 3, -5));
            assertEquals(0x1111_2222_3333_4444L, loaded.getAppliedDeltaHash(DIM, (3 << 4) + 10, (-5 << 4) + 2));
        }

        // Reloading with the same runtime fingerprint succeeds from the upgraded v23 file
        try (V22ClientSyncState reloaded = new V22ClientSyncState(syncFile, 0L, runtimeFp)) {
            assertFalse(reloaded.wasInvalidatedByRegistryMismatch());
            assertEquals(runtimeFp, reloaded.clientRegistryFingerprint());
            assertEquals(0xCAFE_BABE_1234_5678L, reloaded.getBaseHash(DIM, 3, -5));
        }
    }

    @Test
    void registryFingerprintMismatchOnLoadAndLateBindInvalidatesStaleSyncState(@TempDir Path dir) {
        Path syncFile = dir.resolve("v22-sync.bin");
        long fpBeforeModInstall = 0x1000_0000_0000_0001L;
        long fpAfterModInstall = 0x2000_0000_0000_0002L;

        try (V22ClientSyncState initial = new V22ClientSyncState(syncFile, 0L, fpBeforeModInstall)) {
            initial.markBaseApplied(DIM, 0, 0, 0xABCD_EF01L);
            initial.markDeltaApplied(DIM, 1, 1, 0x9988_7766L);
        }

        // 1. Mismatch known immediately at loadFromDisk
        try (V22ClientSyncState mismatched = new V22ClientSyncState(syncFile, 0L, fpAfterModInstall)) {
            assertTrue(mismatched.wasInvalidatedByRegistryMismatch(),
                    "Changed BLOCK+BIOME fingerprint MUST invalidate stale stone-fallback sync state");
            assertEquals(0L, mismatched.getBaseHash(DIM, 0, 0));
            assertEquals(0, mismatched.trackedRegionCount());
            mismatched.markBaseApplied(DIM, 2, 2, 0x5555_6666L);
        }

        // 2. Late bind when initial fingerprint at bootstrap is 0L (level not yet attached)
        try (V22ClientSyncState lateBound = new V22ClientSyncState(syncFile, 0L, 0L)) {
            assertEquals(0x5555_6666L, lateBound.getBaseHash(DIM, 2, 2));
            assertTrue(lateBound.bindOrVerifyRegistryFingerprint(fpAfterModInstall),
                    "Matching late-bound fingerprint must preserve state");
            assertEquals(0x5555_6666L, lateBound.getBaseHash(DIM, 2, 2));

            long fpAfterModRemoval = 0x3000_0000_0000_0003L;
            assertFalse(lateBound.bindOrVerifyRegistryFingerprint(fpAfterModRemoval),
                    "Mismatched late-bound fingerprint MUST return false and clear sync state");
            assertTrue(lateBound.wasInvalidatedByRegistryMismatch());
            assertEquals(0L, lateBound.getBaseHash(DIM, 2, 2));
            assertEquals(0, lateBound.trackedRegionCount());
        }
    }

    @Test
    void missingOrBootstrapOnlySiblingVoxyStorageInvalidatesStaleSyncFileWhileSstPreservesIt(@TempDir Path dir)
            throws Exception {
        // Canonical layout: <gameDir>/.voxy/saves/mctg_test/v22-sync.bin + sibling storage/
        Path canonicalDir = dir.resolve(".voxy").resolve("saves").resolve("mctg_survival_deadbeef");
        Path storageDir = canonicalDir.resolve("storage");
        Path syncFile = canonicalDir.resolve("v22-sync.bin");
        Files.createDirectories(storageDir);
        Files.write(storageDir.resolve("000012.sst"), "non-empty-rocksdb-sst".getBytes(StandardCharsets.UTF_8));

        try (V22ClientSyncState writer = new V22ClientSyncState(syncFile, 0L)) {
            writer.markBaseApplied(DIM, 4, 7, 0x4444_7777L);
        }

        // With non-empty .sst present -> v22-sync.bin is honored
        try (V22ClientSyncState valid = new V22ClientSyncState(syncFile, 0L)) {
            assertFalse(valid.wasInvalidatedByMissingStorage());
            assertEquals(0x4444_7777L, valid.getBaseHash(DIM, 4, 7));
        }

        // User deletes .sst leaving only RocksDB bootstrap metadata (LOCK, CURRENT, IDENTITY, MANIFEST-*, 0-byte .log)
        Files.delete(storageDir.resolve("000012.sst"));
        Files.writeString(storageDir.resolve("CURRENT"), "MANIFEST-000001\n");
        Files.writeString(storageDir.resolve("IDENTITY"), "uuid");
        Files.writeString(storageDir.resolve("LOCK"), "");
        Files.writeString(storageDir.resolve("MANIFEST-000001"), "header");
        Files.writeString(storageDir.resolve("OPTIONS-000005"), "opts");
        Files.write(storageDir.resolve("000003.log"), new byte[0]);

        try (V22ClientSyncState emptyDb = new V22ClientSyncState(syncFile, 0L)) {
            assertTrue(emptyDb.wasInvalidatedByMissingStorage(),
                    "Bootstrap-only empty RocksDB storage/ MUST invalidate stale v22-sync.bin");
            assertEquals(0L, emptyDb.getBaseHash(DIM, 4, 7));
            assertEquals(0, emptyDb.trackedRegionCount());
        }

        // Rewrite sync state + non-empty WAL .log, then delete storage/ directory completely
        Files.write(storageDir.resolve("000004.log"), "rocksdb-wal-records".getBytes(StandardCharsets.UTF_8));
        try (V22ClientSyncState writer2 = new V22ClientSyncState(syncFile, 0L)) {
            writer2.markBaseApplied(DIM, 9, 9, 0x9999_AAAAL);
        }
        try (var stream = Files.list(storageDir)) {
            for (Path p : stream.toList()) {
                Files.deleteIfExists(p);
            }
        }
        Files.deleteIfExists(storageDir);

        try (V22ClientSyncState missingDir = new V22ClientSyncState(syncFile, 0L)) {
            assertTrue(missingDir.wasInvalidatedByMissingStorage(),
                    "Deleted storage/ directory MUST invalidate stale v22-sync.bin");
            assertEquals(0L, missingDir.getBaseHash(DIM, 9, 9));
        }
    }

    @Test
    void oversizedTrackedRegionsPrunesCleanInvalidatedEntriesWhilePreservingDirtyBarriers() {
        try (V22ClientSyncState state = new V22ClientSyncState()) {
            // Register a dirty barrier region that touched Voxy and MUST be preserved
            state.markBaseApplied(DIM, -1, -1, 0x1111L);
            state.invalidateRegionForBaseSink(DIM, -1, -1, 0x2222L);
            assertArrayEquals(new long[]{-1L, -1L, -1L, -1L},
                    state.copyDirtyOrAppliedSlotMask(DIM, -1, -1, 0x2222L));

            // Flood > MAX_TRACKED_REGIONS + REGION_PRUNE_STEP clean-invalidated regions (never touched Voxy)
            int total = V22ClientSyncState.MAX_TRACKED_REGIONS + 5_000;
            for (int i = 0; i < total; i++) {
                state.invalidateRegion(DIM, i, 0);
            }

            assertTrue(state.trackedRegionCount() <= V22ClientSyncState.MAX_TRACKED_REGIONS,
                    "Tracked regions should be bounded at <= MAX_TRACKED_REGIONS, got: " + state.trackedRegionCount());
            assertArrayEquals(new long[]{-1L, -1L, -1L, -1L},
                    state.copyDirtyOrAppliedSlotMask(DIM, -1, -1, 0x2222L),
                    "Dirty Voxy clearAllAbsentColumns barrier MUST survive oversized region pruning");
            assertTrue(state.needsBaseReplay(DIM, -1, -1));
        }
    }

    @Test
    void closeAsyncFlushesOffCallerThreadAndCoordinatesWithSubsequentReload(@TempDir Path dir) {
        Path syncFile = dir.resolve("async-sync.bin");
        V22ClientSyncState state = new V22ClientSyncState(syncFile, 60_000L, 0x4242L);
        for (int i = 0; i < 256; i++) {
            state.markBaseApplied(DIM, i, -i, 0x9000_0000L + i);
        }
        state.closeAsync();
        assertTrue(state.isClosed());

        // Immediate reload on the same path MUST await the in-flight closeAsync flush and read all 256 regions!
        try (V22ClientSyncState reloaded = new V22ClientSyncState(syncFile, 0L, 0x4242L)) {
            assertEquals(256, reloaded.trackedRegionCount());
            assertEquals(0x9000_0000L + 127, reloaded.getBaseHash(DIM, 127, -127));
        }
        V22ClientSyncState.awaitPendingCloseFlushes(2_000L);
    }

    @Test
    void regionRollbackSnapshotRestoresExactPreSinkStateOnBackpressureReject() {
        try (V22ClientSyncState state = new V22ClientSyncState()) {
            state.markBaseApplied(DIM, 5, 6, 0xAAAA_BBBBL);
            state.markDeltaApplied(DIM, (5 << 4) + 2, (6 << 4) + 3, 0xDDD1L);

            V22ClientSyncState.RegionStateSnapshot snap = state.snapshotRegionForRollback(DIM, 5, 6);
            state.invalidateRegionForBaseSink(DIM, 5, 6, 0xCCCC_DDDDL);
            assertEquals(0L, state.getBaseHash(DIM, 5, 6));
            assertArrayEquals(new long[]{-1L, -1L, -1L, -1L},
                    state.copyDirtyOrAppliedSlotMask(DIM, 5, 6, 0xAAAA_BBBBL));

            // Roll back after local queue rejection (zero Voxy mutation occurred)
            state.restoreRegionRollback(snap);
            assertEquals(0xAAAA_BBBBL, state.getBaseHash(DIM, 5, 6));
            assertEquals(0xDDD1L, state.getAppliedDeltaHash(DIM, (5 << 4) + 2, (6 << 4) + 3));
            long[] restoredMask = state.copyDirtyOrAppliedSlotMask(DIM, 5, 6, 0xAAAA_BBBBL);
            assertNotNull(restoredMask);
            assertNotEquals(-1L, restoredMask[0]);
            assertFalse(state.needsBaseReplay(DIM, 5, 6));
        }
    }
}
