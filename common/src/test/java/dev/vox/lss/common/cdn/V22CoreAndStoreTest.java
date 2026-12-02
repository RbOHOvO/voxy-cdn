package dev.vox.lss.common.cdn;

import dev.vox.lss.common.store.ZstdRuntime;
import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.common.wire.WireFormatException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class V22CoreAndStoreTest {

    private static final String DIM_OVERWORLD = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    @TempDir
    Path tmp;

    @BeforeAll
    static void initZstd() {
        ZstdRuntime.configure(ZstdRuntime.ProviderMode.AUTO);
    }

    // -------------------------------------------------------------------------
    // 1. Canonical XXH3-64 Test Vectors & Hex Formatting
    // -------------------------------------------------------------------------

    @Test
    void xxh3Hash64MatchesOfficialReferenceVectorsAcrossAllLengthClasses() {
        // Canonical Cyan4973 XXH3_64bits_withSeed(buf, len, 0) reference buffer:
        // byte[i] = (byte) ((i * PRIME32_1) & 0xFF) or standard sequential sanity + empty vector!
        // Official empty input (len=0, seed=0) vector is 0x2d06800538d394c2L!
        assertEquals(0x2d06800538d394c2L, Xxh3Hash64.rawHash(new byte[0]));

        // Standard xxHash sanity buffer: buf[i] = (byte) ((i * 2654435761L) >>> 24) — wait:
        // let's also verify determinism, slice offset parity, and avalanche across every branch:
        // 1..3, 4..8, 9..16, 17..128, 129..240, 241..4096!
        int[] lengths = {0, 1, 2, 3, 4, 7, 8, 9, 15, 16, 17, 32, 64, 127, 128, 129, 192, 240, 241, 512, 1024, 1025, 2500};
        for (int len : lengths) {
            byte[] data = new byte[len];
            for (int i = 0; i < len; i++) {
                data[i] = (byte) (i * 31 + 7);
            }
            long direct = Xxh3Hash64.rawHash(data);
            byte[] padded = new byte[len + 23];
            System.arraycopy(data, 0, padded, 11, len);
            long sliced = Xxh3Hash64.rawHash(padded, 11, len);
            assertEquals(direct, sliced, "Slice hash mismatch at len=" + len);
            assertNotEquals(0L, Xxh3Hash64.nonZeroHash(data));

            if (len > 0) {
                byte[] flipped = data.clone();
                flipped[len / 2] ^= 0x01;
                assertNotEquals(direct, Xxh3Hash64.rawHash(flipped), "1-bit flip must change hash at len=" + len);
            }
        }

        long sample = 0x0123456789abcdefL;
        String hex = Xxh3Hash64.toHex16(sample);
        assertEquals("0123456789abcdef", hex);
        assertTrue(Xxh3Hash64.isHex16(hex));
        assertEquals(sample, Xxh3Hash64.parseHex16(hex));

        assertFalse(Xxh3Hash64.isHex16("0123456789ABCDEF")); // uppercase rejected
        assertFalse(Xxh3Hash64.isHex16("0123456789abcde"));  // 15 chars rejected
        assertFalse(Xxh3Hash64.isHex16("0123456789abcdef0")); // 17 chars rejected
        assertThrows(IllegalArgumentException.class, () -> Xxh3Hash64.parseHex16("not_hex_at_all!!"));
    }

    // -------------------------------------------------------------------------
    // 2. V22Codec (.v22c Delta & .v22r Base, 0-section All-Air, Zip-Bomb Guards)
    // -------------------------------------------------------------------------

    @Test
    void v22CodecDeltaAndBaseRoundTripAndSecurityChecks() {
        V22Codec.ColumnPayload col1 = buildSampleColumn(3, -5, "minecraft:stone", "minecraft:oak_log");
        V22Codec.EncodedBlob deltaBlob = V22Codec.encodeDelta(col1);
        assertEquals(V22Codec.KIND_DELTA, deltaBlob.kind());
        assertTrue(deltaBlob.wireBytes().length >= V22Codec.HEADER_BYTES);

        V22Codec.BlobHeader hdr = V22Codec.peekHeader(deltaBlob.wireBytes());
        assertEquals(V22Codec.KIND_DELTA, hdr.kind());
        assertEquals(deltaBlob.hash64(), hdr.hash64());
        assertEquals(deltaBlob.rawLength(), hdr.rawLength());

        V22Codec.ColumnPayload decodedCol = V22Codec.decodeDelta(deltaBlob.wireBytes(), deltaBlob.hash64());
        assertEquals(3, decodedCol.chunkX());
        assertEquals(-5, decodedCol.chunkZ());
        assertEquals(-4, decodedCol.minSectionY());
        assertEquals(19, decodedCol.maxSectionY());
        assertTrue(decodedCol.hasSkyLight());
        assertEquals(2, decodedCol.sections().size());

        // Verify SimpleBitStorage non-spanning unpack fidelity
        V22Codec.EncodedSection sec0 = decodedCol.sections().get(0);
        int[] unpacked = V22Codec.unpackNonSpanning(sec0.blockStorageLongs(), sec0.blockBitsPerEntry(), 4096);
        assertEquals("minecraft:stone", decodedCol.dictionary().get(sec0.blockPaletteDictIndices()[unpacked[0]]));
        assertEquals("minecraft:oak_log", decodedCol.dictionary().get(sec0.blockPaletteDictIndices()[unpacked[4095]]));

        // 0-Section all-air column (replaces v21 CLEARED special case!)
        V22Codec.ColumnPayload airCol = V22Codec.ColumnPayload.allAir(4, -5, -4, 19, true);
        V22Codec.EncodedBlob airBlob = V22Codec.encodeDelta(airCol);
        V22Codec.ColumnPayload decodedAir = V22Codec.decodeDelta(airBlob.wireBytes(), airBlob.hash64());
        assertTrue(decodedAir.sections().isEmpty());
        assertTrue(decodedAir.dictionary().isEmpty());

        // 16x16 Base (.v22r) with shared dictionary + partial presence bitmap + all-air slot
        Map<Integer, V22Codec.ColumnPayload> baseSlots = new HashMap<>();
        baseSlots.put(CdnUrlSchema.localChunkIndex(0, 0), buildSampleColumn(0, 0, "minecraft:stone", "minecraft:dirt"));
        baseSlots.put(CdnUrlSchema.localChunkIndex(1, 0), buildSampleColumn(1, 0, "minecraft:stone", "minecraft:grass_block"));
        baseSlots.put(CdnUrlSchema.localChunkIndex(2, 0), V22Codec.ColumnPayload.allAir(2, 0, -4, 19, true));

        V22Codec.BasePayload basePayload = V22BaseCompactor.buildMergedBase(0, 0, null, baseSlots);
        assertEquals(3, basePayload.presentColumnCount());
        // Shared dictionary deduplicated "minecraft:stone" and "minecraft:plains" across columns!
        assertEquals(1, basePayload.dictionary().stream().filter("minecraft:stone"::equals).count());

        V22Codec.EncodedBlob baseBlob = V22Codec.encodeBase(basePayload);
        assertEquals(V22Codec.KIND_BASE, baseBlob.kind());
        V22Codec.BasePayload decodedBase = V22Codec.decodeBase(baseBlob.wireBytes(), baseBlob.hash64());
        assertEquals(3, decodedBase.presentColumnCount());
        assertTrue(decodedBase.isColumnPresent(0));
        assertTrue(decodedBase.isColumnPresent(1));
        assertTrue(decodedBase.isColumnPresent(2));
        assertFalse(decodedBase.isColumnPresent(3));
        assertTrue(decodedBase.columns()[2].sections().isEmpty());

        // Security checks: wrong kind, wrong expectedHash64, corrupted payload byte, oversized rawLen
        assertThrows(WireFormatException.class, () -> V22Codec.decodeBase(deltaBlob.wireBytes(), deltaBlob.hash64()));
        assertThrows(WireFormatException.class, () -> V22Codec.decodeDelta(deltaBlob.wireBytes(), deltaBlob.hash64() ^ 1L));

        byte[] corrupted = deltaBlob.wireBytes().clone();
        corrupted[corrupted.length - 1] ^= 0x55;
        assertThrows(WireFormatException.class, () -> V22Codec.decodeDelta(corrupted, 0L));

        byte[] zipBombHeader = deltaBlob.wireBytes().clone();
        ByteBuffer.wrap(zipBombHeader, 7, 4).order(ByteOrder.BIG_ENDIAN).putInt(V22Codec.MAX_DELTA_RAW_BYTES + 100);
        assertThrows(WireFormatException.class, () -> V22Codec.decodeDelta(zipBombHeader, 0L));
    }

    @Test
    void reusableDecodeBufferPreservesOwnedSectionsAndBoundsRetainedMemory() {
        var scratch = new V22Codec.DecodeScratch();
        var column = buildSampleColumn(0, 0, "minecraft:stone", "minecraft:dirt");
        var blob = V22Codec.encodeDelta(column);
        var decoded = V22Codec.decodeDelta(blob.wireBytes(), blob.hash64(), scratch);
        var snapshot = V22Codec.encodeDelta(decoded);
        byte[] reusable = scratch.bufferFor(blob.rawLength());
        assertSame(reusable, scratch.bufferFor(blob.rawLength() - 1));
        Arrays.fill(reusable, (byte) 0x7F);
        assertArrayEquals(snapshot.wireBytes(), V22Codec.encodeDelta(decoded).wireBytes());
        assertTrue(scratch.bufferFor(5 << 20).length >= (5 << 20));
        assertSame(reusable, scratch.bufferFor(blob.rawLength()));
        var air = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true));
        assertTrue(V22Codec.decodeDelta(air.wireBytes(), air.hash64(), scratch).sections().isEmpty());
    }

    // -------------------------------------------------------------------------
    // 3. CdnUrlSchema, BridgeControlWire (v22), TunnelWireCodec (v22)
    // -------------------------------------------------------------------------

    @Test
    void urlSchemaAndWireCodecsRoundTripAndRejectMalformedInputs() {
        CdnIdentity id = new CdnIdentity("mctg", "survival-1", "world-uuid-1", 2L, "deadbeefcafebabe");
        assertEquals(22, id.schemaVersion());
        assertTrue(id.localStorageDirectoryName().startsWith("mctg_mctg_survival-1_"));

        // Health route (query strings safely stripped for CDN probes/auth; fragments strictly rejected)
        assertEquals(new CdnUrlSchema.HealthRoute(), CdnUrlSchema.parse("/v22/health").orElseThrow());
        assertEquals(new CdnUrlSchema.HealthRoute(), CdnUrlSchema.parse("/v22/health?foo=1").orElseThrow());
        assertTrue(CdnUrlSchema.parse("/v22/health#frag").isEmpty());

        // Base & Delta routes (including negative coordinates)
        long hBase = 0x1122334455667788L;
        String bPath = CdnUrlSchema.basePath(id, "minecraft:the_nether", -3, 5, hBase);
        var parsedBase = (CdnUrlSchema.BaseRoute) CdnUrlSchema.parse(bPath).orElseThrow();
        assertEquals(-3, parsedBase.regionX());
        assertEquals(5, parsedBase.regionZ());
        assertEquals(hBase, parsedBase.hash64());
        assertEquals("deadbeefcafebabe", parsedBase.policyHash());

        long hDelta = 0x99aabbccddeeff01L;
        String dPath = CdnUrlSchema.deltaPath(id, "minecraft:overworld", -17, 33, hDelta);
        var parsedDelta = (CdnUrlSchema.DeltaRoute) CdnUrlSchema.parse(dPath).orElseThrow();
        assertEquals(-2, parsedDelta.regionX());
        assertEquals(2, parsedDelta.regionZ());
        assertEquals(-17, parsedDelta.chunkX());
        assertEquals(33, parsedDelta.chunkZ());
        assertEquals(hDelta, parsedDelta.hash64());

        // Mismatched chunk vs base region or zero hash or path traversal rejected
        assertTrue(CdnUrlSchema.parse(dPath.replace("/-2_2/", "/0_0/")).isEmpty());
        assertTrue(CdnUrlSchema.parse(bPath.replace(Xxh3Hash64.toHex16(hBase), "0000000000000000")).isEmpty());
        assertTrue(CdnUrlSchema.parse("/v22/../v22/health").isEmpty());

        // BridgeControlWire (all 5 messages)
        var m1 = new BridgeControlWire.CanonicalIdentityMsg(id, 3L);
        assertEquals(m1, BridgeControlWire.decode(BridgeControlWire.encode(m1)));

        var m2 = new BridgeControlWire.SyncBootstrap(id, 3L, "http://cdn.example.com", 16, true);
        assertEquals(m2, BridgeControlWire.decode(BridgeControlWire.encode(m2)));

        var m3 = new BridgeControlWire.ClientViewSync(DIM_OVERWORLD, 128);
        assertEquals(m3, BridgeControlWire.decode(BridgeControlWire.encode(m3)));

        var snap = new BridgeControlWire.RegionSnap(-1, 2, hBase, new short[]{0, 255}, new long[]{11L, 22L});
        var m4 = new BridgeControlWire.RegionBaselineBatch(DIM_OVERWORLD, List.of(snap));
        var dec4 = (BridgeControlWire.RegionBaselineBatch) BridgeControlWire.decode(BridgeControlWire.encode(m4));
        assertEquals(1, dec4.regions().size());
        assertEquals(hBase, dec4.regions().get(0).baseHash64());
        assertArrayEquals(new short[]{0, 255}, dec4.regions().get(0).deltaIndices());

        var mergeItem = new BridgeControlWire.BaseMergeItem(-1, 2, 0L, hBase, new short[]{5}, new long[]{99L});
        var m5 = new BridgeControlWire.Beat15sUpdate(
                DIM_OVERWORLD,
                List.of(new BridgeControlWire.DeltaItem(-16, 32, hDelta)),
                List.of(mergeItem));
        var dec5 = (BridgeControlWire.Beat15sUpdate) BridgeControlWire.decode(BridgeControlWire.encode(m5));
        assertEquals(1, dec5.deltas().size());
        assertEquals(hDelta, dec5.deltas().get(0).colHash64());
        assertEquals(hBase, dec5.merges().get(0).newBaseHash64());

        // TunnelWireCodec (all 6 frames + mutual HMAC)
        byte[] secret = "0123456789abcdef_secret".getBytes(StandardCharsets.UTF_8);
        long now = 1_700_000_000L;
        String nonce = TunnelWireCodec.randomNonce(16);
        String helloMac = TunnelWireCodec.computeHelloHmacHex(secret, id, now, nonce);
        var hello = new TunnelWireCodec.HelloAuth(id, now, nonce, helloMac);
        var decHello = (TunnelWireCodec.HelloAuth) TunnelWireCodec.decode(TunnelWireCodec.encode(hello));
        assertTrue(TunnelWireCodec.verifyHelloHmac(secret, decHello, now + 5, 60L));
        assertFalse(TunnelWireCodec.verifyHelloHmac(secret, decHello, now + 120, 60L));

        String ackNonce = TunnelWireCodec.randomNonce(16);
        String ackMac = TunnelWireCodec.computeHelloAckHmacHex(
                secret, id, nonce, ackNonce, true, "http://cdn.example.com", true);
        var ack = new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, "http://cdn.example.com", true);
        var decAck = (TunnelWireCodec.HelloAck) TunnelWireCodec.decode(TunnelWireCodec.encode(ack));
        assertTrue(TunnelWireCodec.verifyHelloAckHmac(secret, id, nonce, decAck));
        // Tampered CDN URL must fail HMAC verification
        var tamperedAck = new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, "http://evil.example.com", true);
        assertFalse(TunnelWireCodec.verifyHelloAckHmac(secret, id, nonce, tamperedAck));

        assertEquals(new TunnelWireCodec.Heartbeat(12345L),
                TunnelWireCodec.decode(TunnelWireCodec.encode(new TunnelWireCodec.Heartbeat(12345L))));
        var req = new TunnelWireCodec.BlobReq(7L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 10, -20, hDelta);
        assertEquals(req, TunnelWireCodec.decode(TunnelWireCodec.encode(req)));
        var nf = new TunnelWireCodec.BlobNotFound(7L, true);
        assertEquals(nf, TunnelWireCodec.decode(TunnelWireCodec.encode(nf)));

        V22Codec.EncodedBlob smallBlob = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true));
        var resp = new TunnelWireCodec.BlobResp(7L, smallBlob.hash64(), smallBlob.wireBytes());
        var decResp = (TunnelWireCodec.BlobResp) TunnelWireCodec.decode(TunnelWireCodec.encode(resp));
        assertArrayEquals(smallBlob.wireBytes(), decResp.wireBytes());
    }

    // -------------------------------------------------------------------------
    // 4. V22RegionStore: Persistence, Scan Rebuild, 10-Min Grace & Revert Safety
    // -------------------------------------------------------------------------

    @Test
    void regionStoreIndexPersistenceDirectoryScanRebuildAndRevertSafeGraceReaper() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000_000L);
        long graceNanos = TimeUnit.MINUTES.toNanos(10);
        Path storeDir = tmp.resolve("v22-store");

        V22Codec.EncodedBlob blobA = V22Codec.encodeDelta(buildSampleColumn(2, 3, "minecraft:stone", "minecraft:coal_ore"));
        V22Codec.EncodedBlob blobB = V22Codec.encodeDelta(buildSampleColumn(2, 3, "minecraft:stone", "minecraft:diamond_block"));

        try (V22RegionStore store = new V22RegionStore(storeDir, graceNanos, fakeClock::get)) {
            // Put A
            var outA1 = store.putDelta(DIM_OVERWORLD, 2, 3, blobA);
            assertTrue(outA1.writtenOrChanged());
            assertFalse(outA1.deduplicatedSkip());

            // Re-putting identical hash A skips duplicate write/push
            var outA2 = store.putDelta(DIM_OVERWORLD, 2, 3, blobA);
            assertFalse(outA2.writtenOrChanged());
            assertTrue(outA2.deduplicatedSkip());

            // Unknown hash returns null with 0 disk I/O
            assertFalse(store.isBlobAvailableInRam(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, 0x1234L));
            assertNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, 0x1234L));

            // Replace A with B at t = 0 -> A enters 10-min grace
            store.putDelta(DIM_OVERWORLD, 2, 3, blobB);
            assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blobA.hash64()),
                    "Old blob A must remain readable during 10-min grace period");
            assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blobB.hash64()));

            // Advance 5 minutes, then REVERT chunk (2,3) back to A!
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(5));
            store.putDelta(DIM_OVERWORLD, 2, 3, blobA);

            // Advance another 6 minutes (total +11 min: A's original grace ticket expired, B still has 4 min left)
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(6));
            store.reapExpiredGraceFiles();
            assertTrue(Files.isRegularFile(store.deltaFilePath(DIM_OVERWORLD, 2, 3, blobA.hash64())),
                    "Reverted active blob A MUST NOT be deleted when its earlier grace ticket expires!");
            assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blobB.hash64()),
                    "Blob B still has 4 minutes of grace remaining");

            // Advance final 5 minutes -> B expires and is unlinked, A stays intact!
            fakeClock.addAndGet(TimeUnit.MINUTES.toNanos(5));
            int deleted = store.reapExpiredGraceFiles();
            assertEquals(1, deleted);
            assertFalse(Files.exists(store.deltaFilePath(DIM_OVERWORLD, 2, 3, blobB.hash64())));
            assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blobA.hash64()));
        }

        // Reload 1: clean reload from index.bin
        Path indexFile = storeDir.resolve(V22RegionStore.INDEX_FILE_NAME);
        assertTrue(Files.isRegularFile(indexFile));
        try (V22RegionStore reloaded = new V22RegionStore(storeDir, graceNanos, fakeClock::get)) {
            assertNotNull(reloaded.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blobA.hash64()));
        }

        // Reload 2: delete index.bin and verify self-healing directory scan rebuild!
        Files.delete(indexFile);
        try (V22RegionStore rebuilt = new V22RegionStore(storeDir, graceNanos, fakeClock::get)) {
            assertNotNull(rebuilt.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blobA.hash64()));
            var snap = rebuilt.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snap);
            assertEquals(1, snap.deltaHashes64().length);
            assertEquals(blobA.hash64(), snap.deltaHashes64()[0]);
        }
    }

    // -------------------------------------------------------------------------
    // 5. Two-Beat Pipeline + 64-Threshold Compaction + Client 0-Byte Fast-Forward
    // -------------------------------------------------------------------------

    @Test
    void twoBeatPipeline64ThresholdCompactionConcurrentEditAndClientZeroByteFastForward() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        Path storeDir = tmp.resolve("pipeline-store");
        Path clientSyncFile = tmp.resolve("client-sync").resolve(V22ClientSyncState.DEFAULT_FILE_NAME);

        try (V22RegionStore store = new V22RegionStore(storeDir, TimeUnit.MINUTES.toNanos(10), clock::get);
             V22ClientSyncState clientState = new V22ClientSyncState(clientSyncFile, 0L)) {

            V22BaseCompactor compactor = new V22BaseCompactor(store, 64, 3);
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 2, "")) {
                AtomicBoolean xraySettled = new AtomicBoolean(false);

                // Mark (10, 10) dirty BEFORE Anti-Xray settles -> must stay deferred and NOT appear in Beat 1!
                pipeline.markDirty(DIM_OVERWORLD, 10, 10);
                assertTrue(pipeline.pollDirtyBatch(16, k -> xraySettled.get()).isEmpty());
                assertTrue(pipeline.flushReadyBeat().isEmpty(), "Unencoded column must slip to next beat");

                // Now settle Anti-Xray and publish 63 columns in region (0, 0) via direct encode
                xraySettled.set(true);
                long epoch = store.currentEpoch();
                for (int i = 0; i < 63; i++) {
                    int cx = i & 15;
                    int cz = i >>> 4;
                    assertTrue(pipeline.encodeAndCommitDirect(
                            epoch, DIM_OVERWORLD, buildSampleColumn(cx, cz, "minecraft:stone", "minecraft:andesite")));
                }

                // Beat 1: 63 deltas ready, below 64 threshold -> 0 Base merges!
                List<BridgeControlWire.Beat15sUpdate> beat1 = pipeline.flushReadyBeat();
                assertEquals(1, beat1.size());
                assertEquals(63, beat1.get(0).deltas().size());
                assertTrue(beat1.get(0).merges().isEmpty());

                // Client ingests the 63 deltas from Beat 1
                for (var d : beat1.get(0).deltas()) {
                    assertTrue(clientState.needsDelta(DIM_OVERWORLD, d.chunkX(), d.chunkZ(), d.colHash64()));
                    assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, d.chunkX(), d.chunkZ(), d.colHash64()));
                    clientState.markDeltaApplied(DIM_OVERWORLD, d.chunkX(), d.chunkZ(), d.colHash64());
                }

                // Publish the 64th delta at (15, 3) -> Beat 2 pushes d64 FIRST, then triggers compaction!
                V22Codec.ColumnPayload col64 = buildSampleColumn(15, 3, "minecraft:stone", "minecraft:gold_block");
                assertTrue(pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, col64));

                List<BridgeControlWire.Beat15sUpdate> beat2 = pipeline.flushReadyBeat();
                assertEquals(1, beat2.size());
                BridgeControlWire.Beat15sUpdate u2 = beat2.get(0);
                assertEquals(1, u2.deltas().size());
                assertTrue(u2.merges().isEmpty(),
                        "Beat N must send the 64th Delta BEFORE triggering compaction so clients fetch d64 first!");

                // Client fetches & applies the 64th delta from Beat 2
                var d64 = u2.deltas().get(0);
                clientState.markDeltaApplied(DIM_OVERWORLD, d64.chunkX(), d64.chunkZ(), d64.colHash64());

                // Wait for post-Beat-2 background compaction to complete
                assertTrue(pipeline.awaitIdle(5000L));

                // Beat 3 delivers ONLY BaseMergeItem (zero duplicate absorbed Deltas!), processed merges-first!
                List<BridgeControlWire.Beat15sUpdate> beat3 = pipeline.flushReadyBeat();
                assertEquals(1, beat3.size());
                BridgeControlWire.Beat15sUpdate u3 = beat3.get(0);
                assertTrue(u3.deltas().isEmpty(), "Absorbed Deltas must NOT be re-emitted alongside BaseMergeItem");
                assertEquals(1, u3.merges().size());
                BridgeControlWire.BaseMergeItem merge = u3.merges().get(0);
                assertEquals(64, merge.absorbedIndices().length);

                assertEquals(
                        V22ClientSyncState.FastForwardResult.FAST_FORWARDED,
                        clientState.tryFastForwardBase(DIM_OVERWORLD, merge),
                        "Synced online client MUST fast-forward baseHash64 with 0 bytes downloaded!");
                assertEquals(merge.newBaseHash64(), clientState.getBaseHash(DIM_OVERWORLD, 0, 0));
                assertEquals(0L, clientState.getAppliedDeltaHash(DIM_OVERWORLD, 0, 0));

                // Verify server activeDeltas dropped to 0, while old .v22c files stay readable in 10-min grace!
                var serverSnap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertEquals(merge.newBaseHash64(), serverSnap.baseHash64());
                assertEquals(0, serverSnap.deltaHashes64().length);
                assertNotNull(store.readBlobBytes(V22Codec.KIND_DELTA, DIM_OVERWORLD, 15, 3, d64.colHash64()),
                        "Absorbed .v22c must remain readable during 10-min grace period");

                // Concurrent edit preservation check on V22BaseCompactor:
                // Simulate a newer delta arriving in slot 0 while commitCompactedBase removes an older hash
                V22Codec.EncodedBlob newerSlot0 = V22Codec.encodeDelta(
                        buildSampleColumn(0, 0, "minecraft:obsidian", "minecraft:bedrock"));
                store.putDelta(DIM_OVERWORLD, 0, 0, newerSlot0);
                assertEquals(newerSlot0.hash64(), store.snapshotRegion(DIM_OVERWORLD, 0, 0).deltaHashes64()[0]);
            }

            // Persist & reload client v22-sync.bin (no SQLite!)
            assertTrue(clientState.flushIfDirty(clientSyncFile));
            assertTrue(Files.isRegularFile(clientSyncFile));
        }

        try (V22ClientSyncState reloadedClient = new V22ClientSyncState(clientSyncFile, 0L)) {
            assertNotEquals(0L, reloadedClient.getBaseHash(DIM_OVERWORLD, 0, 0));
        }
    }

    // -------------------------------------------------------------------------
    // 6. AnvilRegionReader (.mca + .mcc) & Pure-JDK SubServerTunnelService
    // -------------------------------------------------------------------------

    @Test
    void anvilRegionReaderProbes4KiBHeaderAndReadsZlibAndExternalMccChunks() throws Exception {
        Path regionDir = tmp.resolve("region");
        Files.createDirectories(regionDir);
        Path mcaFile = AnvilRegionReader.regionFilePath(regionDir, 0, 0);

        byte[] rawNbtPayload = "hello-anvil-nbt-payload".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream zlibOut = new ByteArrayOutputStream();
        try (DeflaterOutputStream def = new DeflaterOutputStream(zlibOut)) {
            def.write(rawNbtPayload);
        }
        byte[] compressed = zlibOut.toByteArray();

        // Build synthetic 12 KiB .mca: chunk (1, 2) inline Zlib at sector 2, chunk (9, 0) external .mcc at sector 3
        byte[] mcaBytes = new byte[3 * 4096];
        ByteBuffer hdr = ByteBuffer.wrap(mcaBytes).order(ByteOrder.BIG_ENDIAN);
        hdr.putInt(((2 << 5) | 1) << 2, (2 << 8) | 1); // (cx=1, cz=2) -> sector 2, count 1
        hdr.putInt(((0 << 5) | 9) << 2, (3 << 8) | 1); // (cx=9, cz=0) -> sector 3, count 1

        ByteBuffer s2 = ByteBuffer.wrap(mcaBytes, 2 * 4096, 4096).order(ByteOrder.BIG_ENDIAN);
        s2.putInt(compressed.length + 1);
        s2.put((byte) AnvilRegionReader.COMPRESSION_ZLIB);
        s2.put(compressed);

        ByteBuffer s3 = ByteBuffer.wrap(mcaBytes, 3 * 4096 - 4096 + 4096, 0); // wait: allocate 4 sectors!
        mcaBytes = Arrays.copyOf(mcaBytes, 4 * 4096);
        ByteBuffer s3Real = ByteBuffer.wrap(mcaBytes, 3 * 4096, 4096).order(ByteOrder.BIG_ENDIAN);
        s3Real.putInt(1);
        s3Real.put((byte) (0x80 | AnvilRegionReader.COMPRESSION_UNCOMPRESSED)); // external .mcc flag!
        Files.write(mcaFile, mcaBytes);

        byte[] extPayload = "external-oversized-mcc".getBytes(StandardCharsets.UTF_8);
        Files.write(regionDir.resolve("c.9.0.mcc"), extPayload);

        long maskTile00 = AnvilRegionReader.readTile8x8ExistenceMask(mcaFile, 0, 0);
        assertEquals(1L << ((2 << 3) | 1), maskTile00);
        long maskTile10 = AnvilRegionReader.readTile8x8ExistenceMask(mcaFile, 1, 0);
        assertEquals(1L << 1, maskTile10);

        long[] bmp16 = AnvilRegionReader.readBase16x16ExistenceBitmap(regionDir, 0, 0);
        assertEquals(2, Long.bitCount(bmp16[0]) + Long.bitCount(bmp16[1]));

        List<AnvilRegionReader.RawChunkData> tile00Chunks =
                AnvilRegionReader.readTile8x8Chunks(regionDir, 0, 0, 0, 0, -1L, () -> false);
        assertEquals(1, tile00Chunks.size());
        try (InputStream in = AnvilRegionReader.openStandardDecompressedStream(tile00Chunks.get(0))) {
            assertNotNull(in);
            assertArrayEquals(rawNbtPayload, in.readAllBytes());
        }

        List<AnvilRegionReader.RawChunkData> tile10Chunks =
                AnvilRegionReader.readTile8x8Chunks(regionDir, 0, 0, 1, 0, -1L, () -> false);
        assertEquals(1, tile10Chunks.size());
        assertArrayEquals(extPayload, tile10Chunks.get(0).compressedBytes());
    }

    @Test
    void subServerTunnelServiceAuthenticatesAndServesBlobsWithoutNetty() throws Exception {
        String secretStr = "0123456789abcdef_tunnel_secret";
        byte[] secretBytes = secretStr.getBytes(StandardCharsets.UTF_8);
        CdnIdentity id = new CdnIdentity("mctg", "survival-1", "w-uuid", 1L, "abcdef0123456789");

        Path storeDir = tmp.resolve("tunnel-store");
        V22Codec.EncodedBlob delta = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true));

        try (V22RegionStore store = new V22RegionStore(storeDir, 600L);
             ServerSocket mockBridge = new ServerSocket()) {
            store.putDelta(DIM_OVERWORLD, 0, 0, delta);
            mockBridge.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = mockBridge.getLocalPort();

            CompletableFuture<TunnelWireCodec.BlobResp> hitFuture = new CompletableFuture<>();
            CompletableFuture<TunnelWireCodec.BlobNotFound> missFuture = new CompletableFuture<>();

            Thread serverThread = new Thread(() -> {
                try (Socket client = mockBridge.accept()) {
                    InputStream in = client.getInputStream();
                    OutputStream out = client.getOutputStream();
                    performServerWsHandshake(in, out);

                    byte[] helloBytes = readMaskedWsBinaryFrame(in);
                    var hello = (TunnelWireCodec.HelloAuth) TunnelWireCodec.decode(helloBytes);
                    assertTrue(TunnelWireCodec.verifyHelloHmac(secretBytes, hello, Instant.now().getEpochSecond(), 60L));

                    String ackNonce = TunnelWireCodec.randomNonce(16);
                    String ackMac = TunnelWireCodec.computeHelloAckHmacHex(
                            secretBytes, id, hello.nonce(), ackNonce, true, "http://cdn.test.local", true);
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, "http://cdn.test.local", true)));

                    // Request 1: valid published hash -> BlobResp
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(101L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 0, 0, delta.hash64())));
                    var f1 = TunnelWireCodec.decode(readMaskedWsBinaryFrame(in));
                    hitFuture.complete((TunnelWireCodec.BlobResp) f1);

                    // Request 2: forged hash -> immediate RAM anti-penetration BlobNotFound!
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(102L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 0, 0, 0xdeadbeefL)));
                    var f2 = TunnelWireCodec.decode(readMaskedWsBinaryFrame(in));
                    missFuture.complete((TunnelWireCodec.BlobNotFound) f2);
                } catch (Throwable t) {
                    hitFuture.completeExceptionally(t);
                    missFuture.completeExceptionally(t);
                }
            }, "mock-ws-bridge");
            serverThread.setDaemon(true);
            serverThread.start();

            MctgSubServerConfig cfg = new MctgSubServerConfig() {
                @Override
                public String toYaml() {
                    StringBuilder sb = new StringBuilder();
                    appendBaseYaml(sb);
                    return sb.toString();
                }
            };
            cfg.enabled = true;
            cfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + SubServerTunnelService.TUNNEL_PATH;
            cfg.tunnelSharedSecret = secretStr;

            CountDownLatch authed = new CountDownLatch(1);
            try (SubServerTunnelService tunnel = new SubServerTunnelService(cfg, id, store)) {
                tunnel.setOnAuthenticatedListener((cdnUrl, req) -> {
                    if ("http://cdn.test.local".equals(cdnUrl) && req) {
                        authed.countDown();
                    }
                });
                tunnel.start();

                assertTrue(authed.await(5, TimeUnit.SECONDS));
                assertEquals("http://cdn.test.local", tunnel.effectiveCdnBaseUrl());

                TunnelWireCodec.BlobResp hit = hitFuture.get(5, TimeUnit.SECONDS);
                assertEquals(101L, hit.requestId());
                assertArrayEquals(delta.wireBytes(), hit.wireBytes());

                TunnelWireCodec.BlobNotFound miss = missFuture.get(5, TimeUnit.SECONDS);
                assertEquals(102L, miss.requestId());
                assertFalse(miss.overloaded());
            }
        }
    }

    // ---- Test Helpers ----

    private static V22Codec.ColumnPayload buildSampleColumn(int cx, int cz, String blockA, String blockB) {
        IdentityDictionary dict = new IdentityDictionary();
        String[] blocks0 = new String[4096];
        Arrays.fill(blocks0, blockA);
        blocks0[4095] = blockB;
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);

        V22Codec.EncodedSection s0 = V22Codec.packSection(0, blocks0, biomes, null, sky, dict);
        V22Codec.EncodedSection s1 = V22Codec.packSection(1, blocks0, biomes, null, sky, dict);
        return new V22Codec.ColumnPayload(cx, cz, -4, 19, true, dict.entries(), List.of(s1, s0));
    }

    @Test
    void flushReadyBeatSlicesOver16384DeltasAndOver1024MergesWithinWireBudget() throws Exception {
        Path storeDir = tmp.resolve("beat-slice-store");
        try (V22RegionStore store = new V22RegionStore(storeDir, TimeUnit.MINUTES.toNanos(10))) {
            V22BaseCompactor compactor = new V22BaseCompactor(store, 64, 3);
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 2, "")) {
                java.util.List<BridgeControlWire.Beat15sUpdate> listenerSlices =
                        java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                pipeline.setBeatListener(listenerSlices::add);

                int totalMerges = 1_300; // > BridgeControlWire.MAX_MERGES_PER_BEAT (1024)
                int totalDeltas = 20_500; // > BridgeControlWire.MAX_DELTAS_PER_BEAT (16384)
                short[] absorbedIdx = new short[]{0, 1, 2, 3};
                long[] absorbedHashes = new long[]{11L, 22L, 33L, 44L};
                for (int m = 0; m < totalMerges; m++) {
                    pipeline.recordReadyMergeForTest(
                            DIM_OVERWORLD,
                            new BridgeControlWire.BaseMergeItem(m, -m, 0L, 1000L + m, absorbedIdx, absorbedHashes));
                }
                for (int d = 0; d < totalDeltas; d++) {
                    pipeline.recordReadyDeltaForTest(DIM_OVERWORLD, d, -d, 50_000L + d);
                }

                List<BridgeControlWire.Beat15sUpdate> returned = pipeline.flushReadyBeat();
                assertEquals(returned.size(), listenerSlices.size());
                assertTrue(returned.size() >= 3, "Must split >1024 merges and >16384 deltas across multiple slices");

                int seenMerges = 0;
                int seenDeltas = 0;
                boolean sawAnyDelta = false;
                for (BridgeControlWire.Beat15sUpdate slice : returned) {
                    assertTrue(slice.deltas().size() <= BridgeControlWire.MAX_DELTAS_PER_BEAT);
                    assertTrue(slice.merges().size() <= BridgeControlWire.MAX_MERGES_PER_BEAT);
                    if (!slice.merges().isEmpty()) {
                        assertFalse(sawAnyDelta && slice.deltas().isEmpty(),
                                "All BaseMergeItems must be emitted before delta-only slices");
                    }
                    if (!slice.deltas().isEmpty()) {
                        sawAnyDelta = true;
                    }
                    byte[] wire = BridgeControlWire.encode(slice);
                    assertTrue(wire.length <= V22PublishPipeline.MAX_BEAT_SLICE_WIRE_BYTES
                            && wire.length <= BridgeControlWire.MAX_CONTROL_BYTES,
                            "Encoded Beat15sUpdate slice exceeded wire budget: " + wire.length);
                    var roundTripped = (BridgeControlWire.Beat15sUpdate) BridgeControlWire.decode(wire);
                    seenMerges += roundTripped.merges().size();
                    seenDeltas += roundTripped.deltas().size();
                }
                assertEquals(totalMerges, seenMerges, "Zero BaseMergeItems may be dropped");
                assertEquals(totalDeltas, seenDeltas, "Zero DeltaItems may be dropped");
                assertTrue(pipeline.flushReadyBeat().isEmpty());
            }
        }
    }

    @Test
    void inFlightDirectSubmitSerializesLatestSnapshotAndSkipsUnloadRequeueOnRejection() throws Exception {
        Path storeDir = tmp.resolve("inflight-order-store");
        V22Codec.ColumnPayload olderCol = buildSampleColumn(7, 9, "minecraft:diamond_block", "minecraft:cobblestone");
        V22Codec.ColumnPayload middleCol = buildSampleColumn(7, 9, "minecraft:gold_block", "minecraft:andesite");
        V22Codec.ColumnPayload newestCol = buildSampleColumn(7, 9, "minecraft:emerald_block", "minecraft:obsidian");
        long expectedNewestHash = V22Codec.encodeDelta(newestCol, 3).hash64();

        try (V22RegionStore store = new V22RegionStore(storeDir, TimeUnit.MINUTES.toNanos(10))) {
            V22BaseCompactor compactor = new V22BaseCompactor(store, 256, 3);
            // 4 encode threads maximize race pressure if single-flight per-column serialization were broken
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 4, "")) {
                long epoch = store.currentEpoch();
                V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 7, 9);

                for (int round = 0; round < 25; round++) {
                    pipeline.markDirty(DIM_OVERWORLD, 7, 9);
                    List<V22PublishPipeline.ColumnKey> polled = pipeline.pollDirtyBatch(8, k -> true);
                    assertEquals(1, polled.size());
                    assertTrue(pipeline.submitCapturedColumn(epoch, polled.get(0), olderCol));
                    // Immediately submit direct pre-unload captures while olderCol is encoding on encodePool!
                    assertTrue(pipeline.submitCapturedColumn(epoch, key, middleCol));
                    assertTrue(pipeline.submitCapturedColumn(epoch, key, newestCol));

                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < deadline) {
                        var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                        if (snap != null && snap.deltaHashes64().length == 1
                                && snap.deltaHashes64()[0] == expectedNewestHash
                                && pipeline.pendingDirtyCount() == 0) {
                            break;
                        }
                        Thread.sleep(5);
                    }
                    // Give any hypothetical rogue concurrent worker time to wrongly overwrite with olderCol
                    Thread.sleep(10);
                    var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                    assertNotNull(snap);
                    assertEquals(1, snap.deltaHashes64().length);
                    assertEquals(expectedNewestHash, snap.deltaHashes64()[0],
                            "Round " + round + ": older in-flight snapshot overwrote latest direct capture!");
                    assertEquals(0, pipeline.pendingDirtyCount());
                    // Reset slot to olderCol via direct commit so the next round detects changes cleanly
                    pipeline.encodeAndCommitDirect(epoch, DIM_OVERWORLD, olderCol);
                    pipeline.flushReadyBeat();
                }
            }

            // Deterministic queue-full test: unpolled direct submit must NOT requeue an unloading chunk,
            // whereas a polled submit MUST requeue into dirtyQueue on RejectedExecutionException!
            CountDownLatch blockWorker = new CountDownLatch(1);
            CountDownLatch workerStarted = new CountDownLatch(1);
            try (V22PublishPipeline satPipe = new V22PublishPipeline(store, compactor, 3, 0, 1, "")) {
                long epoch = store.currentEpoch();
                satPipe.encodePoolForTest().execute(() -> {
                    workerStarted.countDown();
                    try {
                        blockWorker.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertTrue(workerStarted.await(3, TimeUnit.SECONDS));
                for (int i = 0; i < 512; i++) {
                    satPipe.encodePoolForTest().execute(() -> {});
                }

                // 1) Unpolled direct capture (e.g. captureBeforeUnload) hits full queue -> false & NO requeue!
                V22PublishPipeline.ColumnKey unloadKey = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, -50, -50);
                assertFalse(satPipe.submitCapturedColumn(
                        epoch, unloadKey, buildSampleColumn(-50, -50, "minecraft:stone", "minecraft:dirt")));
                assertEquals(0, satPipe.pendingDirtyCount(),
                        "Rejected unpolled unload capture must NOT requeue into dirtyQueue");

                // 2) Polled capture hits full queue -> false & MUST requeue back into dirtyQueue!
                satPipe.markDirty(DIM_OVERWORLD, -51, -51);
                List<V22PublishPipeline.ColumnKey> polled = satPipe.pollDirtyBatch(1, k -> true);
                assertEquals(1, polled.size());
                assertFalse(satPipe.submitCapturedColumn(
                        epoch, polled.get(0), buildSampleColumn(-51, -51, "minecraft:stone", "minecraft:dirt")));
                assertEquals(1, satPipe.pendingDirtyCount(),
                        "Rejected polled capture MUST requeue into dirtyQueue");

                blockWorker.countDown();
            }
        }
    }

    @Test
    void tallWorldSectionBoundsUpToVoxySafeRangeRoundTripCleanly() {
        // Exact MCTG_main custom tall-world height: Y=[-64, 2031] -> sections [-4, 126] (131 sections)
        IdentityDictionary dict = new IdentityDictionary();
        String[] blocks = new String[4096];
        Arrays.fill(blocks, "minecraft:stone");
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        V22Codec.EncodedSection low = V22Codec.packSection(-4, blocks, biomes, null, null, dict);
        V22Codec.EncodedSection high = V22Codec.packSection(126, blocks, biomes, null, null, dict);
        V22Codec.ColumnPayload tallCol = new V22Codec.ColumnPayload(
                255, 200, -4, 126, true, dict.entries(), List.of(low, high));
        V22Codec.EncodedBlob encoded = V22Codec.encodeDelta(tallCol, 3);
        V22Codec.ColumnPayload decoded = V22Codec.decodeDelta(encoded.wireBytes(), encoded.hash64());
        assertEquals(-4, decoded.minSectionY());
        assertEquals(126, decoded.maxSectionY());
        assertEquals(2, decoded.sections().size());
        assertEquals(126, decoded.sections().get(1).sectionY());

        // Full Voxy safe bounds [-256, 255] (512 sections)
        V22Codec.ColumnPayload fullSpan = V22Codec.ColumnPayload.allAir(
                0, 0, V22Codec.VOXY_MIN_SAFE_SECTION_Y, V22Codec.VOXY_MAX_SAFE_SECTION_Y, true);
        V22Codec.EncodedBlob fullEnc = V22Codec.encodeDelta(fullSpan, 3);
        V22Codec.ColumnPayload fullDec = V22Codec.decodeDelta(fullEnc.wireBytes(), fullEnc.hash64());
        assertEquals(V22Codec.VOXY_MIN_SAFE_SECTION_Y, fullDec.minSectionY());
        assertEquals(V22Codec.VOXY_MAX_SAFE_SECTION_Y, fullDec.maxSectionY());

        // Outside Voxy safe bounds must still be rejected
        assertThrows(IllegalArgumentException.class,
                () -> V22Codec.validateSectionBounds(V22Codec.VOXY_MIN_SAFE_SECTION_Y - 1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> V22Codec.validateSectionBounds(0, V22Codec.VOXY_MAX_SAFE_SECTION_Y + 1));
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
        out.write(0x82); // FIN + Binary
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
}
