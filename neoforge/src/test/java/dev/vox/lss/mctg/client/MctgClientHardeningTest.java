package dev.vox.lss.mctg.client;

import com.sun.net.httpserver.HttpServer;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.cdn.Xxh3Hash64;
import dev.vox.lss.common.wire.WireBytes;
import net.minecraft.core.IdMapper;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused v22 client hardening tests covering plain-HTTP Base/Delta delivery, Base-before-Delta
 * serialization, 0-byte Base fast-forward, inline outage backoff, dimension epoch isolation,
 * atomic {@code v22-sync.bin} persistence, and ingester backpressure.
 */
class MctgClientHardeningTest {

    private static final String DIM = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    private static CdnIdentity sampleId(String srv) {
        return new CdnIdentity("cluster-test", srv, "world-01", 1L, "policy-v22", CdnIdentity.CURRENT_SCHEMA_VERSION);
    }

    private static V22Codec.EncodedBlob makeDelta(int cx, int cz) {
        return V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, cz, -4, 19, true), 3);
    }

    private static V22Codec.EncodedBlob makeBase(int rx, int rz, int colCx, int colCz) {
        int localIdx = CdnUrlSchema.localChunkIndex(colCx, colCz);
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        bitmap[localIdx >>> 6] |= 1L << (localIdx & 63);
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        cols[localIdx] = V22Codec.BaseColumn.ALL_AIR;
        return V22Codec.encodeBase(new V22Codec.BasePayload(rx, rz, -4, 19, true, bitmap, List.of(), cols), 3);
    }

    @Test
    void baseBeforeDeltaSerializationDefersDeltasUntilBaseCompletes(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("order-srv");
        var base = makeBase(0, 0, 0, 0);
        var delta = makeDelta(3, 4);
        String basePath = CdnUrlSchema.basePath(id, DIM, 0, 0, base.hash64());
        String deltaPath = CdnUrlSchema.deltaPath(id, DIM, 3, 4, delta.hash64());

        CountDownLatch baseEntered = new CountDownLatch(1);
        CountDownLatch releaseBase = new CountDownLatch(1);
        List<String> order = new CopyOnWriteArrayList<>();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                if (p.equals(basePath)) {
                    baseEntered.countDown();
                    try {
                        releaseBase.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    ex.sendResponseHeaders(200, base.wireBytes().length);
                    ex.getResponseBody().write(base.wireBytes());
                } else if (p.equals(deltaPath)) {
                    ex.sendResponseHeaders(200, delta.wireBytes().length);
                    ex.getResponseBody().write(delta.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    order.add("BASE");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    order.add("DELTA");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return order.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("v22-sync.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 8, true));
                short deltaIdx = (short) CdnUrlSchema.localChunkIndex(3, 4);
                var snap = new BridgeControlWire.RegionSnap(
                        0, 0, base.hash64(), new short[]{deltaIdx}, new long[]{delta.hash64()});
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(snap)));

                fetcher.tick(DIM, 0, 0, 64);
                assertTrue(baseEntered.await(3, TimeUnit.SECONDS), "Base fetch should start immediately");
                fetcher.tick(DIM, 0, 0, 64);
                Thread.sleep(60);
                assertTrue(order.isEmpty(), "Delta MUST NOT be dispatched while same region's Base is still pending");

                releaseBase.countDown();
                long dl = System.currentTimeMillis() + 5_000L;
                while (order.size() < 2 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertEquals(List.of("BASE", "DELTA"), order,
                        "Base MUST complete and apply strictly before deferred Delta in same region");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void onlineSyncedClientFastForwardsBaseMergeWithZeroHttpBytesAndOutOfSyncFetchesBase(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("ff-srv");
        var deltaA = makeDelta(0, 0);
        var deltaB = makeDelta(1, 0);
        var mergedBase1 = makeBase(0, 0, 0, 0);
        var mergedBase2 = makeBase(1, 0, 16, 0);
        String base2Path = CdnUrlSchema.basePath(id, DIM, 1, 0, mergedBase2.hash64());
        String deltaAPath = CdnUrlSchema.deltaPath(id, DIM, 0, 0, deltaA.hash64());
        String deltaBPath = CdnUrlSchema.deltaPath(id, DIM, 1, 0, deltaB.hash64());

        AtomicInteger httpHitsForBase1 = new AtomicInteger();
        AtomicInteger httpHitsForBase2 = new AtomicInteger();
        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                if (p.equals(deltaAPath)) {
                    ex.sendResponseHeaders(200, deltaA.wireBytes().length);
                    ex.getResponseBody().write(deltaA.wireBytes());
                } else if (p.equals(deltaBPath)) {
                    ex.sendResponseHeaders(200, deltaB.wireBytes().length);
                    ex.getResponseBody().write(deltaB.wireBytes());
                } else if (p.equals(base2Path)) {
                    httpHitsForBase2.incrementAndGet();
                    ex.sendResponseHeaders(200, mergedBase2.wireBytes().length);
                    ex.getResponseBody().write(mergedBase2.wireBytes());
                } else {
                    httpHitsForBase1.incrementAndGet();
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            AtomicInteger appliedCols = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) {
                    appliedCols.incrementAndGet(); a.run(); c.run(); return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    appliedCols.incrementAndGet(); a.run(); c.run(); return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedCols.get(); }
            };

            Path syncFile = dir.resolve("v22-sync.bin");
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> syncFile)) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));

                // 1. Apply deltaA & deltaB in region (0, 0)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(0, 0, deltaA.hash64()),
                        new BridgeControlWire.DeltaItem(1, 0, deltaB.hash64())), List.of()));
                long dl = System.currentTimeMillis() + 3_000L;
                while (fetcher.deltasFetched() < 2 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertEquals(2L, fetcher.deltasFetched());

                // 2. Server announces BaseMerge for region (0, 0) covering deltaA + deltaB -> MUST fast-forward 0-byte!
                short idxA = (short) CdnUrlSchema.localChunkIndex(0, 0);
                short idxB = (short) CdnUrlSchema.localChunkIndex(1, 0);
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(), List.of(
                        new BridgeControlWire.BaseMergeItem(0, 0, 0L, mergedBase1.hash64(),
                                new short[]{idxA, idxB}, new long[]{deltaA.hash64(), deltaB.hash64()}))));
                fetcher.tick(DIM, 0, 0, 64);
                assertEquals(1L, fetcher.fastForwardedBases(), "Synced client MUST fast-forward baseHash64 in 0 bytes");
                assertEquals(0, httpHitsForBase1.get(), "Fast-forwarded Base MUST NOT issue any HTTP request");

                // 3. Server announces BaseMerge for region (1, 0) whose deltas client never received -> MUST fetch Base!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(), List.of(
                        new BridgeControlWire.BaseMergeItem(1, 0, 0L, mergedBase2.hash64(),
                                new short[]{0}, new long[]{0x9999L}))));
                long dl2 = System.currentTimeMillis() + 3_000L;
                while (fetcher.basesFetched() < 1 && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertEquals(1, httpHitsForBase2.get(), "Out-of-sync client MUST fall back to HTTP Base fetch");
                assertEquals(1L, fetcher.basesFetched());
            }

            // 4. Verify v22-sync.bin persisted atomically on close and reloads both fast-forwarded & fetched bases
            assertTrue(Files.exists(syncFile));
            try (V22ClientSyncState reloaded = new V22ClientSyncState(syncFile, 0L)) {
                var diff0 = reloaded.diffBaseline(DIM, new BridgeControlWire.RegionSnap(
                        0, 0, mergedBase1.hash64(), new short[0], new long[0]));
                assertFalse(diff0.needBaseFetch(), "Fast-forwarded baseHash64 MUST persist across restart");
                var diff1 = reloaded.diffBaseline(DIM, new BridgeControlWire.RegionSnap(
                        1, 0, mergedBase2.hash64(), new short[0], new long[0]));
                assertFalse(diff1.needBaseFetch(), "Fetched baseHash64 MUST persist across restart");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void http404DoesNotTripOutageWhileFiveConsecutive500sTripExponentialBackoff(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("outage-srv");
        AtomicInteger statusToReturn = new AtomicInteger(404);
        AtomicInteger requests = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                requests.incrementAndGet();
                ex.sendResponseHeaders(statusToReturn.get(), -1);
                ex.close();
            });
            server.start();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return 0; }
            };

            AtomicLong fakeClock = new AtomicLong(10_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-outage.bin"))) {
                fetcher.millisClock = fakeClock::get;
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, false));

                List<BridgeControlWire.DeltaItem> batch404 = new ArrayList<>();
                for (int i = 0; i < 6; i++) batch404.add(new BridgeControlWire.DeltaItem(i, 0, 0x10L + i));
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, batch404, List.of()));
                long dl = System.currentTimeMillis() + 3_000L;
                while (requests.get() < 6 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                Thread.sleep(50);
                assertFalse(fetcher.isPausedByOutage(), "HTTP 404 MUST NOT trip outage backoff");
                assertTrue(fetcher.shouldBlockLegacyTerrain());

                statusToReturn.set(500);
                List<BridgeControlWire.DeltaItem> batch500 = new ArrayList<>();
                for (int i = 0; i < 5; i++) batch500.add(new BridgeControlWire.DeltaItem(20 + i, 0, 0x200L + i));
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, batch500, List.of()));
                long dl2 = System.currentTimeMillis() + 3_000L;
                while (!fetcher.isPausedByOutage() && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertTrue(fetcher.isPausedByOutage(), "5 consecutive HTTP 500s MUST pause fetcher");
                assertFalse(fetcher.shouldBlockLegacyTerrain(),
                        "cdnRequired=false MUST permit legacy fallback while paused by outage");

                fakeClock.addAndGet(5_001L);
                assertFalse(fetcher.isPausedByOutage(), "First 5s outage window must expire cleanly");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dimensionChangeResetsEpochAndEmitsThrottledClientViewSync(@TempDir Path dir) {
        CdnIdentity id = sampleId("dim-srv");
        var sink = new CdnLodFetcher.V22Sink() {
            @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean hasDecodeCapacity() { return true; }
            @Override public long ingestedColumns() { return 0; }
        };

        List<BridgeControlWire.ClientViewSync> sentViews = new ArrayList<>();
        AtomicLong fakeClock = new AtomicLong(50_000L);

        try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-dim.bin"))) {
            fetcher.millisClock = fakeClock::get;
            fetcher.setControlSender(bytes -> {
                var msg = BridgeControlWire.decode(bytes);
                if (msg instanceof BridgeControlWire.ClientViewSync vs) {
                    sentViews.add(vs);
                }
                return true;
            });

            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                    id, 1L, "http://127.0.0.1:9", 4, true));
            int epoch1 = fetcher.currentEpoch();

            fetcher.tick(DIM, 0, 0, 512);
            assertEquals(1, sentViews.size());
            assertEquals(DIM, sentViews.getFirst().dimKey());
            assertEquals(512, sentViews.getFirst().desiredRadiusChunks());

            fetcher.tick(DIM, 1, 1, 512);
            assertEquals(1, sentViews.size());

            String nether = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");
            fakeClock.addAndGet(2_000L);
            fetcher.tick(nether, 0, 0, 64);
            assertTrue(fetcher.currentEpoch() > epoch1, "Switching dimension MUST advance fetcher epoch");
            assertEquals(2, sentViews.size());
            assertEquals(nether, sentViews.get(1).dimKey());
            assertEquals(64, sentViews.get(1).desiredRadiusChunks());
        }
    }

    @Test
    void bandAwareVoxyIngesterRejectsCorruptBlobsAndRestoresQueuedBytes() throws Exception {
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.bindEpochSupplier(() -> 1);
            CdnIdentity id = sampleId("ingest-srv");
            CountDownLatch completed = new CountDownLatch(2);
            AtomicInteger applied = new AtomicInteger();

            byte[] garbage = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
            assertTrue(ingester.submitDelta(1, id, DIM, 0, 0, 0xDEADL, garbage, applied::incrementAndGet, completed::countDown));
            assertTrue(ingester.submitBase(1, id, DIM, 0, 0, 0xBEEFL, garbage, applied::incrementAndGet, completed::countDown));

            assertTrue(completed.await(3, TimeUnit.SECONDS), "Corrupt submissions must invoke onComplete cleanly");
            assertEquals(0, applied.get(), "Corrupt blobs must never invoke onApplied");
            assertEquals(2L, ingester.decodeRejected(), "Both corrupt blobs must be counted as rejected");
            assertEquals(0L, ingester.queuedDecodeBytes(), "queuedDecodeBytes MUST return to 0 after failure");

            assertFalse(ingester.submitDelta(999, id, DIM, 0, 0, 0x1234L, garbage, () -> {}, () -> {}));
            assertEquals(0L, ingester.queuedDecodeBytes());
        }
    }

    @Test
    void codecUnavailableCallbackLatchesOutageUntilReset(@TempDir Path dir) {
        CdnIdentity id = sampleId("codec-srv");
        var capturedCb = new Consumer[1];
        var sink = new CdnLodFetcher.V22Sink() {
            @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean hasDecodeCapacity() { return true; }
            @Override public long ingestedColumns() { return 0; }
            @Override public void bindEpochSupplier(IntSupplier epochSupplier) {}
            @Override public void bindCodecUnavailableCallback(Consumer<String> onCodecUnavailable) {
                capturedCb[0] = onCodecUnavailable;
            }
        };

        try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-codec.bin"))) {
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                    id, 1L, "http://127.0.0.1:9", 4, true));
            assertFalse(fetcher.isPausedByOutage());
            assertNotNull(capturedCb[0]);

            @SuppressWarnings("unchecked")
            Consumer<String> cb = (Consumer<String>) capturedCb[0];
            cb.accept("zstd-jni missing");

            assertTrue(fetcher.isPausedByOutage(), "Local Zstd unavailability MUST pause fetcher immediately");
            assertTrue(fetcher.statusSummary().contains("PAUSED"), "Status line should surface paused state");
        }
    }

    @Test
    void velocityBackendSwitchResetsSwitchGenerationAndSyncBootstrapAcceptsPolicyRotation(@TempDir Path dir) {
        VoxyVelocityLifecycleBridge.onDisconnect();
        try {
            CdnIdentity srvA = sampleId("srv-a");
            CdnIdentity srvB = sampleId("srv-b");
            CdnIdentity srvBRotated = new CdnIdentity(
                    "cluster-test", "srv-b", "world-01", 1L, "policy-v22-rotated", CdnIdentity.CURRENT_SCHEMA_VERSION);
            CdnIdentity srvBSpoof = new CdnIdentity(
                    "cluster-test", "srv-b", "world-01", 1L, "policy-v22-spoof", CdnIdentity.CURRENT_SCHEMA_VERSION);

            var sink = new CdnLodFetcher.V22Sink() {
                @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return 0; }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-rot.bin"))) {
                // 1. Sub-server A advances to switchGeneration=3
                assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(srvA, 3L));
                assertEquals(3L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());

                // 2. Velocity switches player to Sub-server B (triggers onConfigurationStart): MUST reset switchGeneration!
                VoxyVelocityLifecycleBridge.onConfigurationStart();
                assertNull(VoxyVelocityLifecycleBridge.activeIdentity());
                assertEquals(0L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());

                // 3. Sub-server B starts at switchGeneration=1 -> MUST be accepted!
                byte[] bootB1 = BridgeControlWire.encode(new BridgeControlWire.SyncBootstrap(
                        srvB, 1L, "http://127.0.0.1:9", 4, true));
                MctgClientNetBridge.routeBridgeControl(fetcher, bootB1);
                assertEquals(srvB, VoxyVelocityLifecycleBridge.activeIdentity());
                assertEquals(1L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());
                assertTrue(fetcher.hasActiveSession());

                // 4. Online Anti-Xray rotation pushes SyncBootstrap with srvBRotated at gen=2 without prior CanonicalIdentityMsg
                byte[] bootB2 = BridgeControlWire.encode(new BridgeControlWire.SyncBootstrap(
                        srvBRotated, 2L, "http://127.0.0.1:9", 4, true));
                MctgClientNetBridge.routeBridgeControl(fetcher, bootB2);
                assertEquals(srvBRotated, VoxyVelocityLifecycleBridge.activeIdentity(),
                        "SyncBootstrap with higher switchGeneration MUST accept valid online identity rotation");
                assertEquals(2L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());

                // 5. Same-generation swap (gen=2, different identity) MUST still be rejected
                byte[] spoofB2 = BridgeControlWire.encode(new BridgeControlWire.SyncBootstrap(
                        srvBSpoof, 2L, "http://127.0.0.1:9", 4, true));
                MctgClientNetBridge.routeBridgeControl(fetcher, spoofB2);
                assertEquals(srvBRotated, VoxyVelocityLifecycleBridge.activeIdentity());
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void inFlightDeltaSerializedAgainstNewerDeltaAndFailedBaseHoldsDeferredDeltasUntilRetry(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("serial-srv");
        var d1 = makeDelta(5, 5);
        // Distinct payload for D2 (different minSectionY so hash differs!)
        var d2 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(5, 5, 0, 15, true), 3);
        assertNotEquals(d1.hash64(), d2.hash64());

        var baseR2 = makeBase(2, 0, 32, 0);
        var deltaR2 = makeDelta(33, 0);

        String d1Path = CdnUrlSchema.deltaPath(id, DIM, 5, 5, d1.hash64());
        String d2Path = CdnUrlSchema.deltaPath(id, DIM, 5, 5, d2.hash64());
        String baseR2Path = CdnUrlSchema.basePath(id, DIM, 2, 0, baseR2.hash64());
        String deltaR2Path = CdnUrlSchema.deltaPath(id, DIM, 33, 0, deltaR2.hash64());

        CountDownLatch d1Entered = new CountDownLatch(1);
        CountDownLatch releaseD1 = new CountDownLatch(1);
        AtomicInteger d2HttpHits = new AtomicInteger();
        AtomicInteger baseAttempts = new AtomicInteger();
        AtomicInteger deltaR2Hits = new AtomicInteger();
        List<Long> appliedDeltaHashes = new CopyOnWriteArrayList<>();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                if (p.equals(d1Path)) {
                    d1Entered.countDown();
                    try { releaseD1.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    ex.sendResponseHeaders(200, d1.wireBytes().length);
                    ex.getResponseBody().write(d1.wireBytes());
                } else if (p.equals(d2Path)) {
                    d2HttpHits.incrementAndGet();
                    ex.sendResponseHeaders(200, d2.wireBytes().length);
                    ex.getResponseBody().write(d2.wireBytes());
                } else if (p.equals(baseR2Path)) {
                    int attempt = baseAttempts.incrementAndGet();
                    if (attempt == 1) {
                        ex.sendResponseHeaders(503, -1);
                    } else {
                        ex.sendResponseHeaders(200, baseR2.wireBytes().length);
                        ex.getResponseBody().write(baseR2.wireBytes());
                    }
                } else if (p.equals(deltaR2Path)) {
                    deltaR2Hits.incrementAndGet();
                    ex.sendResponseHeaders(200, deltaR2.wireBytes().length);
                    ex.getResponseBody().write(deltaR2.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    if (cx == 5 && cz == 5) {
                        appliedDeltaHashes.add(h);
                    }
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedDeltaHashes.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-serial.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 8, true));

                // Part A: D1 enters HTTP; while in-flight, D2 arrives for same (5,5)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(5, 5, d1.hash64())), List.of()));
                fetcher.tick(DIM, 0, 0, 64);
                assertTrue(d1Entered.await(3, TimeUnit.SECONDS));

                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(5, 5, d2.hash64())), List.of()));
                fetcher.tick(DIM, 0, 0, 64);
                Thread.sleep(60);
                assertEquals(0, d2HttpHits.get(), "D2 MUST NOT dispatch concurrently while D1 for same coord is in-flight");

                releaseD1.countDown();
                long dl = System.currentTimeMillis() + 5_000L;
                while (fetcher.deltasFetched() < 1 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertEquals(1, d2HttpHits.get(), "D2 MUST dispatch once D1 completes");
                assertEquals(List.of(d2.hash64()), appliedDeltaHashes,
                        "Superseded D1 MUST NOT apply or regress syncState; only D2 may apply");
                assertFalse(fetcher.activeSyncState().needsDelta(DIM, 5, 5, d2.hash64()));

                // Part B: Base for region (2, 0) fails first with 503 -> deferred Delta MUST wait until Base retry succeeds
                short idx33 = (short) CdnUrlSchema.localChunkIndex(33, 0);
                var snap2 = new BridgeControlWire.RegionSnap(
                        2, 0, baseR2.hash64(), new short[]{idx33}, new long[]{deltaR2.hash64()});
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(snap2)));

                long dl2 = System.currentTimeMillis() + 5_000L;
                while (deltaR2Hits.get() == 0 && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertTrue(baseAttempts.get() >= 2, "Failed 503 Base MUST retry instead of dropping");
                assertEquals(1, deltaR2Hits.get(), "Deferred Delta MUST execute only after Base retry succeeds");
                assertEquals(1L, fetcher.basesFetched());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void chebyshevBoundsKeepSquareCornersWhilePrioritizingNearestFirst(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("cheb-srv");
        var near = makeDelta(1, 0);
        var corner = makeDelta(256, 256); // Euclidean ~362 > 304, but Chebyshev = 256 <= 256+48
        String nearPath = CdnUrlSchema.deltaPath(id, DIM, 1, 0, near.hash64());
        String cornerPath = CdnUrlSchema.deltaPath(id, DIM, 256, 256, corner.hash64());

        List<String> fetchOrder = new CopyOnWriteArrayList<>();
        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                if (p.equals(nearPath)) {
                    fetchOrder.add("NEAR");
                    ex.sendResponseHeaders(200, near.wireBytes().length);
                    ex.getResponseBody().write(near.wireBytes());
                } else if (p.equals(cornerPath)) {
                    fetchOrder.add("CORNER");
                    ex.sendResponseHeaders(200, corner.wireBytes().length);
                    ex.getResponseBody().write(corner.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { a.run(); c.run(); return true; }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { a.run(); c.run(); return true; }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return fetchOrder.size(); }
            };

            // Use maxConcurrentStreams=1 so fetchOrder strictly reflects PriorityQueue ordering
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-cheb.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 1, true));
                // Seed player pos at (0,0) first
                fetcher.tick(DIM, 0, 0, 256);
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(256, 256, corner.hash64()),
                        new BridgeControlWire.DeltaItem(1, 0, near.hash64())), List.of()));

                long dl = System.currentTimeMillis() + 5_000L;
                while (fetcher.deltasFetched() < 2 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(20);
                }
                assertEquals(List.of("NEAR", "CORNER"), fetchOrder,
                        "Chebyshev square corner (256,256) MUST NOT be dropped and MUST download after nearer chunk (1,0)");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void queueFullEvictsFarthestNeverLeavesZombiePendingBasesAndRecoversEvictedRegion(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("evict-srv");
        var nearBase = makeBase(0, 0, 0, 0);
        var nearDelta = makeDelta(1, 1);
        var farBase = makeBase(10, 0, 160, 0);       // center (168, 8) — within radius 256, farther than filler (50..149)
        var farDeferredDelta = makeDelta(161, 0);    // inside farBase region (10, 0)
        var fillerBlob = makeDelta(50, 0);

        String nearBasePath = CdnUrlSchema.basePath(id, DIM, 0, 0, nearBase.hash64());
        String nearDeltaPath = CdnUrlSchema.deltaPath(id, DIM, 1, 1, nearDelta.hash64());
        String farBasePath = CdnUrlSchema.basePath(id, DIM, 10, 0, farBase.hash64());
        String farDeltaPath = CdnUrlSchema.deltaPath(id, DIM, 161, 0, farDeferredDelta.hash64());

        List<String> importantOrder = new CopyOnWriteArrayList<>();
        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out;
                if (p.equals(nearBasePath)) {
                    out = nearBase.wireBytes();
                } else if (p.equals(nearDeltaPath)) {
                    out = nearDelta.wireBytes();
                } else if (p.equals(farBasePath)) {
                    out = farBase.wireBytes();
                } else if (p.equals(farDeltaPath)) {
                    out = farDeferredDelta.wireBytes();
                } else {
                    out = fillerBlob.wireBytes();
                }
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable a, Runnable c) {
                    if (rx == 0 && rz == 0) importantOrder.add("NEAR_BASE");
                    if (rx == 10 && rz == 0) importantOrder.add("FAR_BASE");
                    a.run();
                    c.run();
                    return true;
                }
                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable a, Runnable c) {
                    if (cx == 1 && cz == 1) importantOrder.add("NEAR_DELTA");
                    if (cx == 161 && cz == 0) importantOrder.add("FAR_DELTA");
                    a.run();
                    c.run();
                    return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return importantOrder.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-evict.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 16, true));
                // Seed player at (0, 0)
                fetcher.tick(DIM, 0, 0, 256);

                // 1. Enqueue farBase(10,0) + its deferred delta(161,0) FIRST
                short idx161 = (short) CdnUrlSchema.localChunkIndex(161, 0);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(10, 0, farBase.hash64(),
                                new short[]{idx161}, new long[]{farDeferredDelta.hash64()}))));
                assertEquals(1, fetcher.pendingBaseCountForTest());

                // 2. Flood 4,095 closer filler deltas at distance [20..83] so queue reaches 4,096 capacity
                List<BridgeControlWire.DeltaItem> fillers = new ArrayList<>(4095);
                for (int i = 0; i < 4095; i++) {
                    int cx = 20 + (i % 64);
                    int cz = 20 + (i / 64);
                    fillers.add(new BridgeControlWire.DeltaItem(cx, cz, 0x70000L + i));
                }
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, fillers, List.of()));

                // 3. Now enqueue nearBase(0,0) + nearDelta(1,1) when queue is ALREADY at 4,096!
                //    This MUST evict farBase(10,0) cleanly (cleaning pendingBases so zero zombie remains!)
                //    while parking farBase + farDeferredDelta in overflow for recovery!
                short idxNear = (short) CdnUrlSchema.localChunkIndex(1, 1);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, nearBase.hash64(),
                                new short[]{idxNear}, new long[]{nearDelta.hash64()}))));
                assertEquals(1, fetcher.pendingBaseCountForTest(),
                        "Evicted farBase MUST remove its pendingBases lock so only nearBase remains pending!");
                assertTrue(fetcher.overflowBaseCountForTest() >= 1,
                        "Evicted farBase MUST be retained in overflowBases for recovery");
                assertEquals(farDeferredDelta.hash64(), fetcher.deferredDeltaHashForTest(DIM, 161, 0),
                        "Dependent Delta of evicted farBase MUST stay safely bucketed in deferredDeltas!");

                // 4. Also reject an ultra-far Base(25, 25) while queue is full: MUST NOT leave zombie pendingBases!
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(25, 25, 0xABCDEF12L, new short[0], new long[0]))));
                assertEquals(1, fetcher.pendingBaseCountForTest(),
                        "Rejected far Base MUST NEVER leave a zombie pendingBases entry!");

                // 5. Pump ticks: nearBase + nearDelta MUST complete first, and as fillers drain,
                //    evicted farBase(10,0) + farDelta(161,0) MUST recover and complete Base-before-Delta!
                long dl = System.currentTimeMillis() + 15_000L;
                while (!importantOrder.contains("FAR_DELTA") && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(15);
                }
                assertEquals(List.of("NEAR_BASE", "NEAR_DELTA", "FAR_BASE", "FAR_DELTA"), importantOrder,
                        "Near region must preempt far queue AND evicted far region must recover Base-before-Delta");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deltaRetriesTransient503AndDecodeBackpressureAndHttp403RecordsAuthFailure(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("retry-delta-srv");
        var delta = makeDelta(4, 4);
        String deltaPath = CdnUrlSchema.deltaPath(id, DIM, 4, 4, delta.hash64());

        AtomicInteger httpAttempts = new AtomicInteger();
        AtomicInteger returnForbidden = new AtomicInteger(0);
        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                if (returnForbidden.get() != 0) {
                    ex.sendResponseHeaders(403, -1);
                    ex.close();
                    return;
                }
                if (ex.getRequestURI().getPath().equals(deltaPath)) {
                    int n = httpAttempts.incrementAndGet();
                    if (n <= 2) {
                        ex.sendResponseHeaders(503, -1);
                    } else {
                        ex.sendResponseHeaders(200, delta.wireBytes().length);
                        ex.getResponseBody().write(delta.wireBytes());
                    }
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            AtomicInteger sinkAttempts = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) {
                    a.run(); c.run(); return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    // Simulate decode queue full on first HTTP 200 delivery!
                    if (sinkAttempts.incrementAndGet() == 1) {
                        return false;
                    }
                    a.run();
                    c.run();
                    return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return sinkAttempts.get(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-dretry.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, false));

                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(4, 4, delta.hash64())), List.of()));

                long dl = System.currentTimeMillis() + 6_000L;
                while (fetcher.deltasFetched() < 1 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(30);
                }
                assertEquals(1L, fetcher.deltasFetched(),
                        "Delta MUST recover after two HTTP 503s and one decode-queue-full rejection");
                assertTrue(httpAttempts.get() >= 4);
                assertTrue(fetcher.deltaRetriesEnqueuedForTest() >= 3);

                // Now switch server to HTTP 403 (e.g. misconfigured origin_secret): MUST count auth failure & trip outage!
                returnForbidden.set(1);
                List<BridgeControlWire.DeltaItem> forbiddenBatch = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    forbiddenBatch.add(new BridgeControlWire.DeltaItem(10 + i, 0, 0x5500L + i));
                }
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, forbiddenBatch, List.of()));
                long dl403 = System.currentTimeMillis() + 5_000L;
                while (!fetcher.isPausedByOutage() && System.currentTimeMillis() < dl403) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(25);
                }
                assertTrue(fetcher.authRejectedCountForTest() >= 5, "HTTP 403 MUST be tracked as auth rejection");
                assertTrue(fetcher.isPausedByOutage(), "5 consecutive HTTP 403s MUST trip outage pause");
                assertFalse(fetcher.shouldBlockLegacyTerrain(),
                        "cdnRequired=false MUST fall back to legacy terrain during HTTP 403 outage");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void voxyIngesterSkyLitAirClassificationAndShutdownBarrierRecovery() throws Exception {
        byte[] fullSky = new byte[2048];
        java.util.Arrays.fill(fullSky, (byte) 0xFF);
        byte[] partialSky = new byte[2048];
        partialSky[0] = (byte) 0x0C;
        byte[] torchLight = new byte[2048];
        torchLight[0] = (byte) 0x0E;

        var boundaryFullSky = new V22Codec.EncodedSection(
                5, 0, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, fullSky);
        var overhangPartialSky = new V22Codec.EncodedSection(
                5, 0, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, partialSky);
        var litAirWithTorch = new V22Codec.EncodedSection(
                5, 0, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, torchLight, fullSky);
        var stoneSection = new V22Codec.EncodedSection(
                4, 0, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 4096, null, null);

        // 1. Overworld (hasSkyLight = true): high-altitude air (sy > maxNonAirSy=4) -> sky=15 air!
        assertTrue(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 6, 4, null));
        assertTrue(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 19, 4, null));
        // 2. Overworld 0-section cleared column (maxNonAirSy = Integer.MIN_VALUE) -> sky=15 air!
        assertTrue(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 0, Integer.MIN_VALUE, null));
        // 3. Explicit topNonAir+1 boundary section with uniform 0xFF sky & no blockLight -> zero-alloc sky=15!
        assertTrue(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 5, 4, boundaryFullSky));
        // 4. Dark underground cave air (sy <= maxNonAirSy, enc == null) -> sky=0!
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, -2, 4, null));
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 4, 4, null));
        // 5. Partial overhang shadow or torchlight or solid blocks -> full convert!
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 5, 4, overhangPartialSky));
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 5, 4, litAirWithTorch));
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(true, 4, 4, stoneSection));
        // 6. Nether / End (hasSkyLight = false) -> sky=0 for omitted air!
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(false, 10, 4, null));
        assertFalse(BandAwareVoxyIngester.shouldWriteSkyLitAir(false, 0, Integer.MIN_VALUE, null));

        long[] voxyArr = new long[4681];
        BandAwareVoxyIngester.fillSkyLitAirSectionArray(voxyArr);
        assertEquals(0x0F00_0000_0000_0000L, voxyArr[0]);
        assertEquals(0x0F00_0000_0000_0000L, voxyArr[4680]);

        // 7. VoxyVelocityLifecycleBridge shutdown exception MUST ALWAYS reset shutdownInProgress in finally!
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(Path.of("/tmp/.voxy/saves/mctg_test"));
        assertFalse(VoxyVelocityLifecycleBridge.runShutdownBounded(
                () -> { throw new IllegalStateException("simulated Voxy shutdown crash"); },
                null,
                2_000L));
        assertFalse(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest(),
                "shutdownInProgress MUST reset to false even when Voxy shutdown throws!");
        assertNull(VoxyVelocityLifecycleBridge.openedVoxyDirName());

        // Subsequent shutdown MUST succeed rather than being permanently locked out!
        assertTrue(VoxyVelocityLifecycleBridge.runShutdownBounded(() -> {}, null, 2_000L));
        assertFalse(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest());

        // Slow shutdown exceeding deadline MUST NOT interrupt worker and MUST reset barrier once worker exits
        CountDownLatch allowSlowExit = new CountDownLatch(1);
        AtomicInteger interruptedOnWorker = new AtomicInteger(0);
        assertFalse(VoxyVelocityLifecycleBridge.runShutdownBounded(() -> {
            try {
                allowSlowExit.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                interruptedOnWorker.incrementAndGet();
            }
        }, null, 25L));
        assertTrue(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest(),
                "Barrier must hold while background Voxy shutdown is still draining");
        allowSlowExit.countDown();
        long dl = System.currentTimeMillis() + 2_000L;
        while (VoxyVelocityLifecycleBridge.isShutdownInProgressForTest() && System.currentTimeMillis() < dl) {
            Thread.sleep(10);
        }
        assertEquals(0, interruptedOnWorker.get(), "Timed-out Voxy shutdown worker MUST NOT be interrupted mid-lock");
        assertFalse(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest(),
                "Barrier MUST clear once slow background shutdown finishes");
    }

    @Test
    void previouslyAppliedDeltaIsReplayedAfterNewBaseFetchCompletesWithoutSkippingAgainstOldBaseState(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("replay-delta-after-base-srv");
        // Region (0, 0), column (2, 3): player builds Delta A first, then server sends a new Base lacking A + active A
        var deltaA = makeDelta(2, 3);
        var newBase0 = makeBase(0, 0, 2, 3);
        // Region (10, 0), column (161, 1): same scenario under queue overflow (overflowBases + overflowDeltas)
        var deltaFar = makeDelta(161, 1);
        var farNewBase = makeBase(10, 0, 161, 1);
        var fillerBlob = makeDelta(30, 30);

        String deltaAPath = CdnUrlSchema.deltaPath(id, DIM, 2, 3, deltaA.hash64());
        String newBase0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, newBase0.hash64());
        String deltaFarPath = CdnUrlSchema.deltaPath(id, DIM, 161, 1, deltaFar.hash64());
        String farNewBasePath = CdnUrlSchema.basePath(id, DIM, 10, 0, farNewBase.hash64());

        CountDownLatch base0Entered = new CountDownLatch(1);
        CountDownLatch releaseBase0 = new CountDownLatch(1);
        AtomicInteger deltaAHttpHits = new AtomicInteger();
        AtomicInteger deltaFarHttpHits = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out;
                if (p.equals(deltaAPath)) {
                    deltaAHttpHits.incrementAndGet();
                    out = deltaA.wireBytes();
                } else if (p.equals(newBase0Path)) {
                    base0Entered.countDown();
                    try {
                        releaseBase0.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    out = newBase0.wireBytes();
                } else if (p.equals(deltaFarPath)) {
                    deltaFarHttpHits.incrementAndGet();
                    out = deltaFar.wireBytes();
                } else if (p.equals(farNewBasePath)) {
                    out = farNewBase.wireBytes();
                } else {
                    out = fillerBlob.wireBytes();
                }
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();

            var worldColumns = new java.util.concurrent.ConcurrentHashMap<String, String>();
            List<String> region0Events = new CopyOnWriteArrayList<>();
            List<String> region10Events = new CopyOnWriteArrayList<>();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                    return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                }

                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    if (rx == 0 && rz == 0) {
                        // New Base lacks Delta A: overwrites column (2, 3) with pre-building terrain!
                        worldColumns.put("2,3", "NEW_BASE_WITHOUT_A");
                        region0Events.add("NEW_BASE_WIPE");
                    } else if (rx == 10 && rz == 0) {
                        worldColumns.put("161,1", "FAR_BASE_WITHOUT_DELTA");
                        region10Events.add("FAR_BASE_WIPE");
                    }
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    if (cx == 2 && cz == 3 && h == deltaA.hash64()) {
                        worldColumns.put("2,3", "BUILDING_DELTA_A");
                        region0Events.add("DELTA_A");
                    } else if (cx == 161 && cz == 1 && h == deltaFar.hash64()) {
                        worldColumns.put("161,1", "BUILDING_DELTA_FAR");
                        region10Events.add("DELTA_FAR");
                    }
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return region0Events.size() + region10Events.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-replay-after-base.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 16, true));
                fetcher.tick(DIM, 0, 0, 256);

                // Part A: 1. Client first receives and applies Delta A (2, 3) & Delta Far (161, 1)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(2, 3, deltaA.hash64()),
                        new BridgeControlWire.DeltaItem(161, 1, deltaFar.hash64())), List.of()));
                long dl1 = System.currentTimeMillis() + 5_000L;
                while (fetcher.deltasFetched() < 2 && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(15);
                }
                assertEquals(2L, fetcher.deltasFetched());
                assertEquals("BUILDING_DELTA_A", worldColumns.get("2,3"));
                assertFalse(fetcher.activeSyncState().needsDelta(DIM, 2, 3, deltaA.hash64()),
                        "Delta A is already applied on the old Base state");

                // Part A: 2. Server sends Beat15sUpdate with newBase0 (not fast-forwardable, lacks Delta A)
                //            + still-active Delta A (2, 3)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM,
                        List.of(new BridgeControlWire.DeltaItem(2, 3, deltaA.hash64())),
                        List.of(new BridgeControlWire.BaseMergeItem(
                                0, 0, 0x9999L, newBase0.hash64(), new short[]{0}, new long[]{0x8888L}))));

                // Probe while newBase0 is in-flight (before markBaseApplied clears old syncState!):
                fetcher.tick(DIM, 0, 0, 256);
                assertTrue(base0Entered.await(3, TimeUnit.SECONDS), "newBase0 HTTP fetch should begin");
                assertFalse(fetcher.activeSyncState().needsDelta(DIM, 2, 3, deltaA.hash64()),
                        "Old syncState still reports Delta A applied until newBase0 finishes");
                assertEquals(deltaA.hash64(), fetcher.deferredDeltaHashForTest(DIM, 2, 3),
                        "Delta A MUST NOT be skipped against old Base state while newBase0 is pending!");

                // Release newBase0: it wipes (2, 3) and clears appliedDeltas, then Delta A MUST replay!
                releaseBase0.countDown();
                long dl2 = System.currentTimeMillis() + 5_000L;
                while (region0Events.size() < 3 && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(15);
                }
                assertEquals(List.of("DELTA_A", "NEW_BASE_WIPE", "DELTA_A"), region0Events,
                        "Delta A MUST be re-fetched and re-applied strictly after newBase0 overwrites the region");
                assertEquals("BUILDING_DELTA_A", worldColumns.get("2,3"),
                        "Player's building in (2,3) MUST NOT disappear after newBase0 finishes!");
                assertEquals(2, deltaAHttpHits.get());
                assertFalse(fetcher.activeSyncState().needsDelta(DIM, 2, 3, deltaA.hash64()));

                // Part B: Same hazard when newBase + already-applied deltaFar spill into overflowBases/overflowDeltas
                List<BridgeControlWire.DeltaItem> fillers = new ArrayList<>(4096);
                for (int i = 0; i < 4096; i++) {
                    int cx = 20 + (i % 64);
                    int cz = 20 + (i / 64);
                    fillers.add(new BridgeControlWire.DeltaItem(cx, cz, 0x90000L + i));
                }
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, fillers, List.of()));
                assertEquals(CdnLodFetcher.MAX_QUEUED_TASKS, fetcher.queueSizeForTest());

                // Queue is full of nearer tasks -> farNewBase(10,0) + deltaFar(161,1) enter overflow tables!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM,
                        List.of(new BridgeControlWire.DeltaItem(161, 1, deltaFar.hash64())),
                        List.of(new BridgeControlWire.BaseMergeItem(
                                10, 0, 0x7777L, farNewBase.hash64(), new short[]{0}, new long[]{0x6666L}))));
                assertTrue(fetcher.overflowBaseCountForTest() >= 1,
                        "farNewBase MUST be retained in overflowBases");
                assertEquals(deltaFar.hash64(), fetcher.deferredDeltaHashForTest(DIM, 161, 1),
                        "Already-applied deltaFar MUST be retained in deferredDeltas behind overflowed farNewBase");

                long dl3 = System.currentTimeMillis() + 15_000L;
                while (region10Events.size() < 3 && System.currentTimeMillis() < dl3) {
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(15);
                }
                assertEquals(List.of("DELTA_FAR", "FAR_BASE_WIPE", "DELTA_FAR"), region10Events,
                        "Overflowed already-applied deltaFar MUST NOT be pruned before farNewBase applies and MUST replay after it");
                assertEquals("BUILDING_DELTA_FAR", worldColumns.get("161,1"));
                assertEquals(2, deltaFarHttpHits.get());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void queuedStaleDeltaTaskIsRevokedAndNeverClobbersNewerDeferredDeltaWhenNewBaseAndDeltaArrive(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("stale-queued-delta-srv");

        // Blocker stream at (-1, 0) in region (-1, 0) (distSq=1 < 13) to hold the single stream permit
        var blocker = makeDelta(-1, 0);
        // Column (2, 3) in region (0, 0): old queued version v20 vs newer version v30 with newBase0
        var deltaV20 = makeDelta(2, 3);
        var deltaV30 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(2, 3, 0, 15, true), 3);
        assertNotEquals(deltaV20.hash64(), deltaV30.hash64());
        var newBase0 = makeBase(0, 0, 0, 0);

        // Column (18, 2) in region (1, 0): retry-queued (cooling-down) old version v20Retry vs newBase1 + v30Retry
        var deltaV20Retry = makeDelta(18, 2);
        var deltaV30Retry = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(18, 2, 0, 15, true), 3);
        assertNotEquals(deltaV20Retry.hash64(), deltaV30Retry.hash64());
        var newBase1 = makeBase(1, 0, 16, 0);

        String blockerPath = CdnUrlSchema.deltaPath(id, DIM, -1, 0, blocker.hash64());
        String v20Path = CdnUrlSchema.deltaPath(id, DIM, 2, 3, deltaV20.hash64());
        String v30Path = CdnUrlSchema.deltaPath(id, DIM, 2, 3, deltaV30.hash64());
        String newBase0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, newBase0.hash64());

        String v20RetryPath = CdnUrlSchema.deltaPath(id, DIM, 18, 2, deltaV20Retry.hash64());
        String v30RetryPath = CdnUrlSchema.deltaPath(id, DIM, 18, 2, deltaV30Retry.hash64());
        String newBase1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, newBase1.hash64());

        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        AtomicInteger v20HttpHits = new AtomicInteger();
        AtomicInteger v30HttpHits = new AtomicInteger();
        AtomicInteger v20RetryHttpHits = new AtomicInteger();
        AtomicInteger v30RetryHttpHits = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                if (p.equals(blockerPath)) {
                    blockerEntered.countDown();
                    try {
                        releaseBlocker.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    ex.sendResponseHeaders(200, blocker.wireBytes().length);
                    ex.getResponseBody().write(blocker.wireBytes());
                } else if (p.equals(v20Path)) {
                    v20HttpHits.incrementAndGet();
                    ex.sendResponseHeaders(200, deltaV20.wireBytes().length);
                    ex.getResponseBody().write(deltaV20.wireBytes());
                } else if (p.equals(v30Path)) {
                    v30HttpHits.incrementAndGet();
                    ex.sendResponseHeaders(200, deltaV30.wireBytes().length);
                    ex.getResponseBody().write(deltaV30.wireBytes());
                } else if (p.equals(newBase0Path)) {
                    ex.sendResponseHeaders(200, newBase0.wireBytes().length);
                    ex.getResponseBody().write(newBase0.wireBytes());
                } else if (p.equals(v20RetryPath)) {
                    int attempt = v20RetryHttpHits.incrementAndGet();
                    if (attempt == 1) {
                        ex.sendResponseHeaders(503, -1);
                    } else {
                        ex.sendResponseHeaders(200, deltaV20Retry.wireBytes().length);
                        ex.getResponseBody().write(deltaV20Retry.wireBytes());
                    }
                } else if (p.equals(v30RetryPath)) {
                    v30RetryHttpHits.incrementAndGet();
                    ex.sendResponseHeaders(200, deltaV30Retry.wireBytes().length);
                    ex.getResponseBody().write(deltaV30Retry.wireBytes());
                } else if (p.equals(newBase1Path)) {
                    ex.sendResponseHeaders(200, newBase1.wireBytes().length);
                    ex.getResponseBody().write(newBase1.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            List<String> region0Applied = new CopyOnWriteArrayList<>();
            List<String> region1Applied = new CopyOnWriteArrayList<>();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                    return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                }

                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    if (rx == 0 && rz == 0) region0Applied.add("NEW_BASE_0");
                    if (rx == 1 && rz == 0) region1Applied.add("NEW_BASE_1");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    if (cx == 2 && cz == 3) {
                        region0Applied.add(h == deltaV30.hash64() ? "V30" : "STALE_V20");
                    } else if (cx == 18 && cz == 2) {
                        region1Applied.add(h == deltaV30Retry.hash64() ? "V30_RETRY" : "STALE_V20_RETRY");
                    }
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return region0Applied.size() + region1Applied.size(); }
            };

            AtomicLong fakeClock = new AtomicLong(100_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-stale-queue.bin"))) {
                fetcher.millisClock = fakeClock::get;
                // Single concurrent stream so queued tasks sit deterministically in queue
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 1, true));
                fetcher.tick(DIM, 0, 0, 64);

                // Part A: 1. Occupy the single stream permit with blocker(-1,0), while old v20(2,3) sits in queue
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(-1, 0, blocker.hash64()),
                        new BridgeControlWire.DeltaItem(2, 3, deltaV20.hash64())), List.of()));
                fetcher.tick(DIM, 0, 0, 64);
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS), "Blocker stream should hold the single permit");
                assertEquals(1, fetcher.queueSizeForTest(), "Old delta v20 must be sitting in download queue");

                // Part A: 2. While v20 is still in queue, server sends newBase0 + newer delta v30 for (2, 3)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM,
                        List.of(new BridgeControlWire.DeltaItem(2, 3, deltaV30.hash64())),
                        List.of(new BridgeControlWire.BaseMergeItem(
                                0, 0, 0xAAAA_0001L, newBase0.hash64(), new short[]{0}, new long[]{0xBBBB_0001L}))));
                assertEquals(deltaV30.hash64(), fetcher.deferredDeltaHashForTest(DIM, 2, 3),
                        "Waiting table deferredDeltas must hold latest version v30");
                assertEquals(1, fetcher.queueSizeForTest(),
                        "Stale queued v20 MUST be revoked immediately so only newBase0 remains queued");

                // Part A: 3. Release blocker and drain: v20 MUST NEVER overwrite v30 in deferredDeltas or apply!
                releaseBlocker.countDown();
                long dl1 = System.currentTimeMillis() + 5_000L;
                while (region0Applied.size() < 2 && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(List.of("NEW_BASE_0", "V30"), region0Applied,
                        "Stale queued v20 MUST NEVER clobber v30 in deferredDeltas; only NEW_BASE_0 -> V30 may apply");
                assertEquals(0, v20HttpHits.get(), "Revoked v20 MUST NOT even issue an HTTP request");
                assertEquals(1, v30HttpHits.get());
                assertEquals(deltaV30.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 2, 3));

                // Part B: v20Retry fails HTTP 503 and enters retry backoff in queue; before backoff expires,
                //         server sends RegionBaselineBatch with newBase1 + v30Retry!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(18, 2, deltaV20Retry.hash64())), List.of()));
                long dl503 = System.currentTimeMillis() + 3_000L;
                while (fetcher.deltaRetriesEnqueuedForTest() < 1 && System.currentTimeMillis() < dl503) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(1, fetcher.queueSizeForTest(), "Retrying v20Retry is now cooling down in queue");

                short idx18_2 = (short) CdnUrlSchema.localChunkIndex(18, 2);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                1, 0, newBase1.hash64(),
                                new short[]{idx18_2}, new long[]{deltaV30Retry.hash64()}))));
                assertEquals(deltaV30Retry.hash64(), fetcher.deferredDeltaHashForTest(DIM, 18, 2));

                // Advance clock past retry backoff and drain
                fakeClock.addAndGet(5_000L);
                long dl2 = System.currentTimeMillis() + 5_000L;
                while (region1Applied.size() < 2 && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(List.of("NEW_BASE_1", "V30_RETRY"), region1Applied,
                        "Cooling-down retry task v20Retry MUST be discarded and NEVER overwrite v30Retry");
                assertEquals(1, v20RetryHttpHits.get(), "Revoked retry task MUST NOT fire a second HTTP request");
                assertEquals(1, v30RetryHttpHits.get());
                assertEquals(deltaV30Retry.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 18, 2));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void regionBaselineSnapRevokesDisappearedQueuedDeferredAndInFlightDeltasWithTombstone(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("snap-revoke-absent-srv");

        var blocker = makeDelta(-1, 0);            // region (-1, 0), holds single permit in Part A
        var staleQueued = makeDelta(2, 3);         // region (0, 0), queued then absent from RegionSnap
        var newBase0 = makeBase(0, 0, 0, 0);

        var oldBase1 = makeBase(1, 0, 16, 0);
        var newBase1 = makeBase(1, 0, 17, 1);
        assertNotEquals(oldBase1.hash64(), newBase1.hash64());
        var staleDeferred = makeDelta(18, 5);      // region (1, 0), deferred then absent from RegionSnap
        var keptDelta = makeDelta(17, 1);          // region (1, 0), present in RegionSnap

        var staleInFlight = makeDelta(34, 2);      // region (2, 0), mid-HTTP when RegionSnap omits it
        var newBase2 = makeBase(2, 0, 32, 0);

        String blockerPath = CdnUrlSchema.deltaPath(id, DIM, -1, 0, blocker.hash64());
        String staleQueuedPath = CdnUrlSchema.deltaPath(id, DIM, 2, 3, staleQueued.hash64());
        String newBase0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, newBase0.hash64());
        String oldBase1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, oldBase1.hash64());
        String newBase1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, newBase1.hash64());
        String staleDeferredPath = CdnUrlSchema.deltaPath(id, DIM, 18, 5, staleDeferred.hash64());
        String keptDeltaPath = CdnUrlSchema.deltaPath(id, DIM, 17, 1, keptDelta.hash64());
        String staleInFlightPath = CdnUrlSchema.deltaPath(id, DIM, 34, 2, staleInFlight.hash64());
        String newBase2Path = CdnUrlSchema.basePath(id, DIM, 2, 0, newBase2.hash64());

        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CountDownLatch staleInFlightEntered = new CountDownLatch(1);
        CountDownLatch releaseStaleInFlight = new CountDownLatch(1);

        AtomicInteger staleQueuedHttpHits = new AtomicInteger();
        AtomicInteger staleDeferredHttpHits = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(blockerPath)) {
                    blockerEntered.countDown();
                    try { releaseBlocker.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = blocker.wireBytes();
                } else if (p.equals(staleQueuedPath)) {
                    staleQueuedHttpHits.incrementAndGet();
                    out = staleQueued.wireBytes();
                } else if (p.equals(newBase0Path)) {
                    out = newBase0.wireBytes();
                } else if (p.equals(oldBase1Path)) {
                    out = oldBase1.wireBytes();
                } else if (p.equals(newBase1Path)) {
                    out = newBase1.wireBytes();
                } else if (p.equals(staleDeferredPath)) {
                    staleDeferredHttpHits.incrementAndGet();
                    out = staleDeferred.wireBytes();
                } else if (p.equals(keptDeltaPath)) {
                    out = keptDelta.wireBytes();
                } else if (p.equals(staleInFlightPath)) {
                    staleInFlightEntered.countDown();
                    try { releaseStaleInFlight.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = staleInFlight.wireBytes();
                } else if (p.equals(newBase2Path)) {
                    out = newBase2.wireBytes();
                }
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            List<String> r0Events = new CopyOnWriteArrayList<>();
            List<String> r1Events = new CopyOnWriteArrayList<>();
            List<String> r2Events = new CopyOnWriteArrayList<>();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                    return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                }

                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    if (rx == 0 && rz == 0) r0Events.add("NEW_BASE_0");
                    if (rx == 1 && rz == 0) r1Events.add(h == newBase1.hash64() ? "NEW_BASE_1" : "OLD_BASE_1");
                    if (rx == 2 && rz == 0) r2Events.add("NEW_BASE_2");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    if (cx == 2 && cz == 3) r0Events.add("STALE_QUEUED_DELTA");
                    if (cx == 18 && cz == 5) r1Events.add("STALE_DEFERRED_DELTA");
                    if (cx == 17 && cz == 1) r1Events.add("KEPT_DELTA");
                    if (cx == 34 && cz == 2) r2Events.add("STALE_INFLIGHT_DELTA");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return r0Events.size() + r1Events.size() + r2Events.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-snap-revoke.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 1, true));
                fetcher.tick(DIM, 0, 0, 128);

                // Part A: blocker(-1,0) holds the single stream; staleQueued(2,3) sits in queue;
                //         oldBase1 + staleDeferred(18,5) sit in pendingBases/deferredDeltas
                short idx18_5 = (short) CdnUrlSchema.localChunkIndex(18, 5);
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(-1, 0, blocker.hash64()),
                        new BridgeControlWire.DeltaItem(2, 3, staleQueued.hash64())), List.of()));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                1, 0, oldBase1.hash64(), new short[]{idx18_5}, new long[]{staleDeferred.hash64()}))));
                fetcher.tick(DIM, 0, 0, 128);
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS));
                assertEquals(staleDeferred.hash64(), fetcher.deferredDeltaHashForTest(DIM, 18, 5));

                // Authoritative RegionBaselineBatch arrives WITHOUT (2,3) in r(0,0) and WITHOUT (18,5) in r(1,0)!
                short idx17_1 = (short) CdnUrlSchema.localChunkIndex(17, 1);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, newBase0.hash64(), new short[0], new long[0]),
                        new BridgeControlWire.RegionSnap(1, 0, newBase1.hash64(),
                                new short[]{idx17_1}, new long[]{keptDelta.hash64()}))));

                assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 2, 3),
                        "Disappeared queued delta (2,3) MUST be replaced with invalidation tombstone 0L");
                assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 18, 5),
                        "Disappeared deferred delta (18,5) MUST be replaced with invalidation tombstone 0L");
                assertNull(fetcher.deferredDeltaHashForTest(DIM, 18, 5));
                assertEquals(keptDelta.hash64(), fetcher.deferredDeltaHashForTest(DIM, 17, 1));

                releaseBlocker.countDown();
                long dl1 = System.currentTimeMillis() + 5_000L;
                while ((r0Events.size() < 1 || r1Events.size() < 2) && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                Thread.sleep(60);
                fetcher.tick(DIM, 0, 0, 128);

                assertEquals(List.of("NEW_BASE_0"), r0Events,
                        "Disappeared queued delta MUST NEVER apply after newBase0");
                assertEquals(List.of("NEW_BASE_1", "KEPT_DELTA"), r1Events,
                        "Disappeared deferred delta and superseded oldBase1 MUST NEVER apply");
                assertEquals(0, staleQueuedHttpHits.get());
                assertEquals(0, staleDeferredHttpHits.get());

                // Part B: staleInFlight(34,2) is mid-HTTP when RegionSnap(2,0) omits it (base-only!)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(34, 2, staleInFlight.hash64())), List.of()));
                fetcher.tick(DIM, 0, 0, 128);
                assertTrue(staleInFlightEntered.await(3, TimeUnit.SECONDS));

                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(2, 0, newBase2.hash64(), new short[0], new long[0]))));
                assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 34, 2),
                        "In-flight delta omitted by RegionSnap MUST receive invalidation tombstone 0L");

                releaseStaleInFlight.countDown();
                long dl2 = System.currentTimeMillis() + 5_000L;
                while (r2Events.isEmpty() && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                Thread.sleep(60);
                fetcher.tick(DIM, 0, 0, 128);

                assertEquals(List.of("NEW_BASE_2"), r2Events,
                        "In-flight delta omitted from RegionSnap MUST be discarded and NEVER overwrite newBase2");
                assertEquals(0L, fetcher.activeSyncState().getAppliedDeltaHash(DIM, 34, 2));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void baseRevertABARevokesQueuedAndInFlightBaseBEvenWhenLocalSyncStateAlreadyHasBaseA(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("base-aba-revert-srv");

        var baseA0 = makeBase(0, 0, 0, 0);
        var baseB0 = makeBase(0, 0, 1, 1);
        assertNotEquals(baseA0.hash64(), baseB0.hash64());

        var baseA1 = makeBase(1, 0, 16, 0);
        var baseB1 = makeBase(1, 0, 17, 1);
        assertNotEquals(baseA1.hash64(), baseB1.hash64());
        var deltaOnA1 = makeDelta(18, 1);

        String baseA0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, baseA0.hash64());
        String baseB0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, baseB0.hash64());
        String baseA1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, baseA1.hash64());
        String baseB1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, baseB1.hash64());
        String deltaOnA1Path = CdnUrlSchema.deltaPath(id, DIM, 18, 1, deltaOnA1.hash64());

        CountDownLatch b1Entered = new CountDownLatch(1);
        CountDownLatch releaseB1 = new CountDownLatch(1);
        AtomicInteger baseA0HttpHits = new AtomicInteger();
        AtomicInteger baseB0HttpHits = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(baseA0Path)) {
                    baseA0HttpHits.incrementAndGet();
                    out = baseA0.wireBytes();
                } else if (p.equals(baseB0Path)) {
                    baseB0HttpHits.incrementAndGet();
                    out = baseB0.wireBytes();
                } else if (p.equals(baseA1Path)) {
                    out = baseA1.wireBytes();
                } else if (p.equals(baseB1Path)) {
                    b1Entered.countDown();
                    try { releaseB1.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = baseB1.wireBytes();
                } else if (p.equals(deltaOnA1Path)) {
                    out = deltaOnA1.wireBytes();
                }
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            List<String> r0Applied = new CopyOnWriteArrayList<>();
            List<String> r1Applied = new CopyOnWriteArrayList<>();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                    return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                }

                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    if (rx == 0 && rz == 0) {
                        r0Applied.add(h == baseA0.hash64() ? "BASE_A0" : "STALE_BASE_B0");
                    } else if (rx == 1 && rz == 0) {
                        r1Applied.add(h == baseA1.hash64() ? "BASE_A1" : "STALE_BASE_B1");
                    }
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    if (cx == 18 && cz == 1) r1Applied.add("DELTA_ON_A1");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return r0Applied.size() + r1Applied.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-base-aba.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));

                // 1. Seed initial Bases A0 & A1 on client
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, baseA0.hash64(), new short[0], new long[0]),
                        new BridgeControlWire.RegionSnap(1, 0, baseA1.hash64(), new short[0], new long[0]))));
                long dlInit = System.currentTimeMillis() + 5_000L;
                while (fetcher.basesFetched() < 2 && System.currentTimeMillis() < dlInit) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                assertEquals(baseA0.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
                assertEquals(baseA1.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 1, 0));

                // Part A: Queued B0 reverted A0 -> B0 -> A0 via Beat15sUpdate (local syncState already has A0!)
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(), List.of(
                        new BridgeControlWire.BaseMergeItem(
                                0, 0, baseA0.hash64(), baseB0.hash64(), new short[0], new long[0]))));
                assertEquals(1, fetcher.pendingBaseCountForTest(), "baseB0 should now be queued/pending");

                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(), List.of(
                        new BridgeControlWire.BaseMergeItem(
                                0, 0, baseB0.hash64(), baseA0.hash64(), new short[0], new long[0]))));
                assertEquals(0, fetcher.pendingBaseCountForTest(),
                        "Reverting back to already-applied baseA0 MUST immediately revoke queued baseB0!");
                assertEquals(0, fetcher.queueSizeForTest());

                for (int i = 0; i < 5; i++) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                assertEquals(0, baseB0HttpHits.get(), "Revoked baseB0 MUST NOT issue any HTTP request");
                assertEquals(1, baseA0HttpHits.get(), "Already-aligned baseA0 need not re-download");
                assertEquals(List.of("BASE_A0"), r0Applied, "Stale baseB0 MUST NEVER overwrite baseA0");
                assertEquals(baseA0.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));

                // Part B: In-flight B1 reverted A1 -> B1 -> A1 (+ deltaOnA1) via RegionBaselineBatch!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(), List.of(
                        new BridgeControlWire.BaseMergeItem(
                                1, 0, baseA1.hash64(), baseB1.hash64(), new short[0], new long[0]))));
                fetcher.tick(DIM, 0, 0, 128);
                assertTrue(b1Entered.await(3, TimeUnit.SECONDS), "baseB1 HTTP fetch should be in-flight");

                short idx18_1 = (short) CdnUrlSchema.localChunkIndex(18, 1);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                1, 0, baseA1.hash64(), new short[]{idx18_1}, new long[]{deltaOnA1.hash64()}))));

                releaseB1.countDown();
                long dlB = System.currentTimeMillis() + 5_000L;
                while (fetcher.deltasFetched() < 1 && System.currentTimeMillis() < dlB) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                Thread.sleep(60);
                fetcher.tick(DIM, 0, 0, 128);

                assertEquals(List.of("BASE_A1", "DELTA_ON_A1"), r1Applied,
                        "In-flight baseB1 MUST be discarded when reverted to baseA1, and deltaOnA1 MUST apply cleanly");
                assertEquals(baseA1.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 1, 0));
                assertEquals(deltaOnA1.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 18, 1));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pruningOversizedDeltaTargetTableNeverDeletesNewlyRegisteredTargetBeforeOrDuringEnqueue(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("prune-protect-srv");
        var nearBlob = makeDelta(0, 0);

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                // Re-encode matching (cx, cz) dynamically or verify via sink
                ex.sendResponseHeaders(200, nearBlob.wireBytes().length);
                ex.getResponseBody().write(nearBlob.wireBytes());
                ex.close();
            });
            server.start();

            AtomicInteger appliedNearCount = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    appliedNearCount.incrementAndGet();
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedNearCount.get(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-prune-protect.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 16, true));
                // Seed player at (0, 0) with radius 32 -> maxDist = 96
                fetcher.tick(DIM, 0, 0, 32);

                int rounds = 16;
                List<int[]> protectedNearCoords = new ArrayList<>(rounds);
                List<Long> protectedNearHashes = new ArrayList<>(rounds);

                int farCursor = 0;
                for (int r = 0; r < rounds; r++) {
                    // Fill latestDeltaTargets right up to exact capacity (65,536) with out-of-range idle coordinates
                    int needed = 65_536 - fetcher.trackedDeltaTargetCountForTest();
                    int idx = 0;
                    while (idx < needed) {
                        int batchSize = Math.min(2048, needed - idx);
                        List<BridgeControlWire.DeltaItem> farBatch = new ArrayList<>(batchSize);
                        for (int j = 0; j < batchSize; j++) {
                            int n = farCursor++;
                            int farCx = 500 + (n & 511);
                            int farCz = 500 + (n >>> 9);
                            farBatch.add(new BridgeControlWire.DeltaItem(farCx, farCz, 0x1000_0000L + n));
                        }
                        fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, farBatch, List.of()));
                        idx += batchSize;
                    }
                    // Tick 1 drains out-of-range queuedTasks; Tick 2 sees queue < 4096 and prunes out-of-range overflow!
                    fetcher.tick(DIM, 0, 0, 32);
                    fetcher.tick(DIM, 0, 0, 32);
                    assertEquals(0, fetcher.queueSizeForTest());
                    assertEquals(0, fetcher.overflowCountForTest());
                    assertEquals(65_536, fetcher.trackedDeltaTargetCountForTest());

                    // The 65,537th registration triggers pruneLatestDeltaTargetsIfOversizedLocked!
                    // Test diverse near coordinates across HashMap bucket space so unprotected pruning would fail.
                    int nearCx = (r * 7) - 24;
                    int nearCz = ((r * 13) % 31) - 15;
                    long nearHash = 0x55AA_0000L + r;
                    protectedNearCoords.add(new int[]{nearCx, nearCz});
                    protectedNearHashes.add(nearHash);

                    fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                            DIM, List.of(new BridgeControlWire.DeltaItem(nearCx, nearCz, nearHash)), List.of()));

                    assertTrue(fetcher.trackedDeltaTargetCountForTest() <= 32_769,
                            "Oversized latestDeltaTargets should prune idle historical entries");
                    assertEquals(nearHash, fetcher.trackedDeltaTargetHashForTest(DIM, nearCx, nearCz),
                            "Newly registered target at (" + nearCx + "," + nearCz + ") MUST NEVER be pruned!");
                    assertEquals(1, fetcher.queueSizeForTest(),
                            "Newly registered near target MUST enter download queue cleanly");

                    long dlRound = System.currentTimeMillis() + 3_000L;
                    while (fetcher.deltasFetched() < r + 1 && System.currentTimeMillis() < dlRound) {
                        fetcher.tick(DIM, 0, 0, 32);
                        Thread.sleep(5);
                    }
                    assertEquals(r + 1, fetcher.deltasFetched());
                }

                for (int r = 0; r < rounds; r++) {
                    int[] c = protectedNearCoords.get(r);
                    assertEquals(protectedNearHashes.get(r),
                            fetcher.activeSyncState().getAppliedDeltaHash(DIM, c[0], c[1]));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void baseMergeItemRevokesAbsorbedQueuedDeferredAndInFlightDeltasWhilePreservingSameBeatNewerDelta(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("merge-absorb-revoke-srv");

        var blocker = makeDelta(-1, 0);                // region (-1, 0), holds stream 1
        var inFlightOld = makeDelta(3, 4);             // region (0, 0), mid-HTTP on stream 2 when absorbed
        var queuedOld = makeDelta(2, 3);               // region (0, 0), queued when absorbed
        var slot56Old = makeDelta(5, 6);               // region (0, 0), queued when absorbed, then updated in same beat!
        var slot56PostMerge = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(5, 6, 0, 15, true), 3);
        assertNotEquals(slot56Old.hash64(), slot56PostMerge.hash64());
        var mergedBase0 = makeBase(0, 0, 0, 0);

        var alignedBase1 = makeBase(1, 0, 16, 0);
        var staleOnAligned = makeDelta(18, 2);         // region (1, 0), queued when ALREADY_ALIGNED merge absorbs it

        String blockerPath = CdnUrlSchema.deltaPath(id, DIM, -1, 0, blocker.hash64());
        String inFlightOldPath = CdnUrlSchema.deltaPath(id, DIM, 3, 4, inFlightOld.hash64());
        String queuedOldPath = CdnUrlSchema.deltaPath(id, DIM, 2, 3, queuedOld.hash64());
        String slot56OldPath = CdnUrlSchema.deltaPath(id, DIM, 5, 6, slot56Old.hash64());
        String slot56PostMergePath = CdnUrlSchema.deltaPath(id, DIM, 5, 6, slot56PostMerge.hash64());
        String mergedBase0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, mergedBase0.hash64());
        String alignedBase1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, alignedBase1.hash64());
        String staleOnAlignedPath = CdnUrlSchema.deltaPath(id, DIM, 18, 2, staleOnAligned.hash64());

        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CountDownLatch inFlightOldEntered = new CountDownLatch(1);
        CountDownLatch releaseInFlightOld = new CountDownLatch(1);

        AtomicInteger queuedOldHttpHits = new AtomicInteger();
        AtomicInteger slot56OldHttpHits = new AtomicInteger();
        AtomicInteger staleOnAlignedHttpHits = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(blockerPath)) {
                    blockerEntered.countDown();
                    try { releaseBlocker.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = blocker.wireBytes();
                } else if (p.equals(inFlightOldPath)) {
                    inFlightOldEntered.countDown();
                    try { releaseInFlightOld.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = inFlightOld.wireBytes();
                } else if (p.equals(queuedOldPath)) {
                    queuedOldHttpHits.incrementAndGet();
                    out = queuedOld.wireBytes();
                } else if (p.equals(slot56OldPath)) {
                    slot56OldHttpHits.incrementAndGet();
                    out = slot56Old.wireBytes();
                } else if (p.equals(slot56PostMergePath)) {
                    out = slot56PostMerge.wireBytes();
                } else if (p.equals(mergedBase0Path)) {
                    out = mergedBase0.wireBytes();
                } else if (p.equals(alignedBase1Path)) {
                    out = alignedBase1.wireBytes();
                } else if (p.equals(staleOnAlignedPath)) {
                    staleOnAlignedHttpHits.incrementAndGet();
                    out = staleOnAligned.wireBytes();
                }
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            List<String> r0Events = new CopyOnWriteArrayList<>();
            List<String> r1Events = new CopyOnWriteArrayList<>();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                    return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                }

                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    if (rx == 0 && rz == 0) r0Events.add("MERGED_BASE_0");
                    if (rx == 1 && rz == 0) r1Events.add("ALIGNED_BASE_1");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    if (cx == 2 && cz == 3) r0Events.add("STALE_QUEUED_2_3");
                    if (cx == 3 && cz == 4) r0Events.add("STALE_INFLIGHT_3_4");
                    if (cx == 5 && cz == 6) {
                        r0Events.add(h == slot56PostMerge.hash64() ? "POST_MERGE_5_6" : "STALE_5_6");
                    }
                    if (cx == 18 && cz == 2) r1Events.add("STALE_ON_ALIGNED_18_2");
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return r0Events.size() + r1Events.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-merge-absorb.bin"))) {
                // 2 concurrent streams: stream 1 = blocker(-1,0), stream 2 = inFlightOld(3,4)
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 2, true));
                fetcher.tick(DIM, 0, 0, 128);

                // Seed alignedBase1 on region (1, 0) first for ALREADY_ALIGNED sub-probe
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(1, 0, alignedBase1.hash64(), new short[0], new long[0]))));
                long dlSeed = System.currentTimeMillis() + 5_000L;
                while (fetcher.basesFetched() < 1 && System.currentTimeMillis() < dlSeed) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                assertEquals(alignedBase1.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 1, 0));

                // Beat 1: (-1,0) & (3,4) enter HTTP streams; (2,3), (5,6), and (18,2) sit in queue!
                // Note: distSq(-1,0)=1, distSq(3,4)=25? Wait: distSq(2,3)=13 < distSq(3,4)=25, so send (-1,0) + (3,4)
                // first and tick once so they occupy both streams, then send (2,3), (5,6), (18,2)!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(-1, 0, blocker.hash64()),
                        new BridgeControlWire.DeltaItem(3, 4, inFlightOld.hash64())), List.of()));
                fetcher.tick(DIM, 0, 0, 128);
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS));
                assertTrue(inFlightOldEntered.await(3, TimeUnit.SECONDS));

                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(2, 3, queuedOld.hash64()),
                        new BridgeControlWire.DeltaItem(5, 6, slot56Old.hash64()),
                        new BridgeControlWire.DeltaItem(18, 2, staleOnAligned.hash64())), List.of()));
                assertEquals(3, fetcher.queueSizeForTest());

                // Beat 2: Server compacted newer versions of (2,3), (3,4), (5,6) into mergedBase0 AND emitted
                //         a post-merge DeltaItem(5, 6, slot56PostMerge); also ALREADY_ALIGNED merge for (1,0)!
                short idx23 = (short) CdnUrlSchema.localChunkIndex(2, 3);
                short idx34 = (short) CdnUrlSchema.localChunkIndex(3, 4);
                short idx56 = (short) CdnUrlSchema.localChunkIndex(5, 6);
                short idx18_2 = (short) CdnUrlSchema.localChunkIndex(18, 2);

                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM,
                        List.of(new BridgeControlWire.DeltaItem(5, 6, slot56PostMerge.hash64())),
                        List.of(
                                new BridgeControlWire.BaseMergeItem(
                                        0, 0, 0L, mergedBase0.hash64(),
                                        new short[]{idx23, idx34, idx56},
                                        new long[]{0xAA01L, 0xAA02L, 0xAA03L}),
                                new BridgeControlWire.BaseMergeItem(
                                        1, 0, 0L, alignedBase1.hash64(),
                                        new short[]{idx18_2},
                                        new long[]{0xBB01L}))));

                // Immediate tombstone & override assertions
                assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 2, 3),
                        "Absorbed queued slot (2,3) MUST receive 0L invalidation tombstone");
                assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 3, 4),
                        "Absorbed in-flight slot (3,4) MUST receive 0L invalidation tombstone");
                assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 18, 2),
                        "Absorbed slot (18,2) under ALREADY_ALIGNED merge MUST also receive 0L tombstone");
                assertEquals(slot56PostMerge.hash64(), fetcher.trackedDeltaTargetHashForTest(DIM, 5, 6),
                        "Same-beat post-merge DeltaItem(5,6) MUST override the absorbed tombstone");
                assertEquals(slot56PostMerge.hash64(), fetcher.deferredDeltaHashForTest(DIM, 5, 6));

                releaseBlocker.countDown();
                releaseInFlightOld.countDown();

                long dl = System.currentTimeMillis() + 5_000L;
                while (r0Events.size() < 2 && System.currentTimeMillis() < dl) {
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                Thread.sleep(60);
                fetcher.tick(DIM, 0, 0, 128);

                assertEquals(List.of("MERGED_BASE_0", "POST_MERGE_5_6"), r0Events,
                        "Absorbed old deltas (2,3), (3,4), and old (5,6) MUST NEVER overwrite mergedBase0!");
                assertEquals(List.of("ALIGNED_BASE_1"), r1Events,
                        "Absorbed old delta (18,2) MUST NEVER apply onto alignedBase1!");
                assertEquals(0, queuedOldHttpHits.get());
                assertEquals(0, slot56OldHttpHits.get());
                assertEquals(0, staleOnAlignedHttpHits.get());
            }
        } finally {
            server.stop(0);
            httpPool.shutdownNow();
        }
    }

    @Test
    void voxyIngesterNotReadyDuringWorldDirectorySwitchRetriesAcrossFourSecondWindowWithoutBlankHorizon(@TempDir Path dir)
            throws Exception {
        VoxyVelocityLifecycleBridge.onDisconnect();
        CdnIdentity oldSubServerId = sampleId("lobby-old");
        CdnIdentity targetSubServerId = sampleId("survival-new");

        var base0 = makeBase(0, 0, 0, 0);
        var deferredDelta = makeDelta(2, 3);      // inside region (0, 0) -> held behind base0
        var standaloneDelta = makeDelta(20, 0);   // inside region (1, 0) -> direct delta

        String base0Path = CdnUrlSchema.basePath(targetSubServerId, DIM, 0, 0, base0.hash64());
        String deferredDeltaPath = CdnUrlSchema.deltaPath(targetSubServerId, DIM, 2, 3, deferredDelta.hash64());
        String standaloneDeltaPath = CdnUrlSchema.deltaPath(targetSubServerId, DIM, 20, 0, standaloneDelta.hash64());

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(base0Path)) out = base0.wireBytes();
                else if (p.equals(deferredDeltaPath)) out = deferredDelta.wireBytes();
                else if (p.equals(standaloneDeltaPath)) out = standaloneDelta.wireBytes();
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            // Simulate Velocity backend switch in progress: canonical identity is survival-new,
            // while Voxy's opened directory is still lobby-old for 4.5 seconds!
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(targetSubServerId, 2L));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, oldSubServerId));
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(targetSubServerId));

            AtomicLong fakeClock = new AtomicLong(200_000L);
            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
                 CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve("sync-voxy-switch.bin"))) {
                ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                fetcher.millisClock = fakeClock::get;

                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        targetSubServerId, 2L, "http://127.0.0.1:" + port, 4, true));
                short idx23 = (short) CdnUrlSchema.localChunkIndex(2, 3);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                0, 0, base0.hash64(), new short[]{idx23}, new long[]{deferredDelta.hash64()}))));
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(20, 0, standaloneDelta.hash64())), List.of()));

                // Step across a 4.5-second world-switch window (0ms -> 300ms -> 900ms -> 2000ms -> 4500ms)
                // while Voxy directory is STILL unaligned!
                long[] switchStepsMs = {0L, 300L, 600L, 1_100L, 2_500L};
                for (long deltaMs : switchStepsMs) {
                    fakeClock.addAndGet(deltaMs);
                    long prevRetries = fetcher.sinkNotReadyRetriesForTest();
                    fetcher.tick(DIM, 0, 0, 64);
                    long waitAttempt = System.currentTimeMillis() + 2_000L;
                    while (fetcher.sinkNotReadyRetriesForTest() <= prevRetries
                            && System.currentTimeMillis() < waitAttempt) {
                        Thread.sleep(10);
                    }
                }

                assertEquals(0L, fetcher.basesFetched(), "Nothing may mark applied before Voxy aligns");
                assertEquals(0L, fetcher.deltasFetched());
                assertFalse(fetcher.isPausedByOutage(),
                        "RETRYABLE_NOT_READY is local Voxy state and MUST NOT trip CDN outage circuit breaker!");
                assertTrue(fetcher.sinkNotReadyRetriesForTest() >= 6,
                        "Both base0 and standaloneDelta must retry with backoff across the >4s switch window");
                assertEquals(1, fetcher.pendingBaseCountForTest(),
                        "base0 MUST remain pending (never silently dropped) after >4s of Voxy directory switch!");
                assertEquals(deferredDelta.hash64(), fetcher.deferredDeltaHashForTest(DIM, 2, 3),
                        "Deferred delta (2,3) MUST remain held behind base0!");

                // Now Voxy finishes opening survival-new's world directory on the game thread!
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, targetSubServerId));
                assertTrue(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(targetSubServerId));

                // Advance clock past 2s max not-ready backoff and drain Base -> Deferred Delta + Standalone Delta!
                fakeClock.addAndGet(2_500L);
                long dlRecover = System.currentTimeMillis() + 5_000L;
                while ((fetcher.basesFetched() < 1 || fetcher.deltasFetched() < 2)
                        && System.currentTimeMillis() < dlRecover) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }

                assertEquals(1L, fetcher.basesFetched(), "base0 MUST recover and apply once Voxy aligns");
                assertEquals(2L, fetcher.deltasFetched(),
                        "Both deferredDelta(2,3) and standaloneDelta(20,0) MUST recover and apply");
                assertEquals(3L, ingester.ingestedColumns());
                assertEquals(base0.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
                assertEquals(deferredDelta.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 2, 3));
                assertEquals(standaloneDelta.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 20, 0));
            }
        } finally {
            server.stop(0);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void zeroDoubleCopyReadAllBoundedHandlesExactFragmentedShortAndOverflowBodies() throws Exception {
        byte[] payload = new byte[100_003];
        new Random(0x5EED_2201L).nextBytes(payload);

        // 1. Exact Content-Length delivered in irregular small fragments (137 bytes per read)
        InputStream fragmented = new InputStream() {
            int pos = 0;

            @Override
            public int read() {
                return pos < payload.length ? (payload[pos++] & 0xFF) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= payload.length) return -1;
                int step = Math.min(Math.min(len, 137), payload.length - pos);
                System.arraycopy(payload, pos, b, off, step);
                pos += step;
                return step;
            }
        };
        assertArrayEquals(payload, CdnLodFetcher.readAllBounded(fragmented, payload.length, payload.length));

        // 2. Zero-byte exact Content-Length
        byte[] empty = CdnLodFetcher.readAllBounded(new ByteArrayInputStream(new byte[0]), 0L, 1024);
        assertNotNull(empty);
        assertEquals(0, empty.length);

        // 3. Premature EOF (< Content-Length) throws EOFException so fetcher marks retryable
        assertThrows(EOFException.class, () -> CdnLodFetcher.readAllBounded(
                new ByteArrayInputStream(Arrays.copyOf(payload, 512)), 1024L, 4096));

        // 4. Trailing byte past declared Content-Length returns null (malformed response)
        assertNull(CdnLodFetcher.readAllBounded(new ByteArrayInputStream(new byte[65]), 64L, 4096));

        // 5. Declared Content-Length > maxBytes rejects immediately without reading stream
        AtomicInteger reads = new AtomicInteger();
        InputStream untouched = new InputStream() {
            @Override
            public int read() {
                reads.incrementAndGet();
                return 0;
            }
        };
        assertNull(CdnLodFetcher.readAllBounded(untouched, 4097L, 4096));
        assertEquals(0, reads.get(), "Oversized Content-Length must reject before reading stream");

        // 6. Unknown Content-Length (-1L) succeeds within maxBytes and returns null if > maxBytes
        assertArrayEquals(payload, CdnLodFetcher.readAllBounded(
                new ByteArrayInputStream(payload), -1L, payload.length));
        assertNull(CdnLodFetcher.readAllBounded(
                new ByteArrayInputStream(payload), -1L, payload.length - 1));
    }

    @Test
    void zeroBitAndDivisionFreeMultiBitPalettedContainerDecodingMatchesSimpleBitStorage() {
        int vocabSize = 4096;
        IdMapper<String> stateIds = new IdMapper<>(vocabSize);
        String[] dict = new String[vocabSize];
        dict[0] = "minecraft:air";
        dict[1] = "minecraft:cave_air";
        dict[2] = "minecraft:stone";
        for (int i = 0; i < vocabSize; i++) {
            if (dict[i] == null) {
                dict[i] = "minecraft:block_" + i;
            }
            stateIds.add(dict[i]);
        }

        // 1. 0-bit uniform non-air section stays a native 0-bit SingleValuePalette (never expanded to 4-bit!)
        PalettedContainer<String> uniformStone = BandAwareVoxyIngester.buildPalettedContainer(
                stateIds,
                PalettedContainer.Strategy.SECTION_STATES,
                "minecraft:air",
                "minecraft:stone",
                0,
                new int[]{2},
                new long[0],
                dict,
                s -> "minecraft:air".equals(s) || "minecraft:cave_air".equals(s));
        assertTrue(uniformStone.getSerializedSize() < 16,
                "0-bit uniform section MUST stay SingleValuePalette (<16B serialized), got "
                        + uniformStone.getSerializedSize());
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals("minecraft:stone", uniformStone.get(x, y, z));
                }
            }
        }

        // 2. Multi-bit SECTION_STATES parity across aligned & unaligned bit widths (including 3, 5, 12, 15!)
        Random rng = new Random(0xC0DEC_2026L);
        for (int bits : new int[]{1, 2, 3, 4, 5, 8, 12, 15}) {
            int palLen = Math.min(vocabSize, Math.min(1 << Math.min(bits, 12), 300));
            int[] palDictIdx = new int[palLen];
            for (int i = 0; i < palLen; i++) {
                palDictIdx[i] = i;
            }
            SimpleBitStorage ref = new SimpleBitStorage(bits, 4096);
            int maxSlot = Math.min((1 << Math.min(bits, 16)) - 1, palLen); // includes 1 out-of-palette fallback slot!
            for (int idx = 0; idx < 4096; idx++) {
                ref.set(idx, rng.nextInt(maxSlot + 1));
            }
            PalettedContainer<String> actual = BandAwareVoxyIngester.buildPalettedContainer(
                    stateIds,
                    PalettedContainer.Strategy.SECTION_STATES,
                    "minecraft:air",
                    "minecraft:stone",
                    bits,
                    palDictIdx,
                    ref.getRaw().clone(),
                    dict,
                    s -> "minecraft:air".equals(s) || "minecraft:cave_air".equals(s));
            for (int idx = 0; idx < 4096; idx++) {
                int pIdx = ref.get(idx);
                String rawExpected = (pIdx >= 0 && pIdx < palDictIdx.length)
                        ? dict[palDictIdx[pIdx]]
                        : "minecraft:stone";
                String expected = "minecraft:cave_air".equals(rawExpected) ? "minecraft:air" : rawExpected;
                assertEquals(expected, actual.get(idx & 15, (idx >> 8) & 15, (idx >> 4) & 15),
                        "Mismatch at bits=" + bits + ", idx=" + idx);
            }
        }

        // 3. 0-bit and multi-bit SECTION_BIOMES (64 cells) parity
        IdMapper<String> biomeIds = new IdMapper<>(16);
        String[] bioDict = {"minecraft:plains", "minecraft:cherry_grove", "minecraft:deep_dark", "minecraft:lush_caves"};
        for (String b : bioDict) {
            biomeIds.add(b);
        }
        PalettedContainer<String> uniformCherry = BandAwareVoxyIngester.buildPalettedContainer(
                biomeIds, PalettedContainer.Strategy.SECTION_BIOMES,
                "minecraft:plains", "minecraft:plains", 0, new int[]{1}, new long[0], bioDict,
                "minecraft:plains"::equals);
        assertTrue(uniformCherry.getSerializedSize() < 12);
        assertEquals("minecraft:cherry_grove", uniformCherry.get(3, 3, 3));

        for (int bits : new int[]{1, 2, 3, 6}) {
            SimpleBitStorage bioRef = new SimpleBitStorage(bits, 64);
            int maxBioSlots = Math.min(bioDict.length, 1 << bits);
            for (int idx = 0; idx < 64; idx++) {
                bioRef.set(idx, rng.nextInt(maxBioSlots));
            }
            PalettedContainer<String> bioActual = BandAwareVoxyIngester.buildPalettedContainer(
                    biomeIds, PalettedContainer.Strategy.SECTION_BIOMES,
                    "minecraft:plains", "minecraft:plains", bits, new int[]{0, 1, 2, 3},
                    bioRef.getRaw().clone(), bioDict, "minecraft:plains"::equals);
            for (int idx = 0; idx < 64; idx++) {
                assertEquals(bioDict[bioRef.get(idx)],
                        bioActual.get(idx & 3, (idx >> 4) & 3, (idx >> 2) & 3),
                        "Biome mismatch at bits=" + bits + ", idx=" + idx);
            }
        }

        // 4. Truncated storageLongs rejected cleanly; LightHelper reuse clears DataLayer references
        assertThrows(IllegalArgumentException.class, () -> BandAwareVoxyIngester.buildPalettedContainer(
                stateIds, PalettedContainer.Strategy.SECTION_STATES,
                "minecraft:air", "minecraft:stone", 4, new int[]{0, 2}, new long[10], dict, "minecraft:air"::equals));

        BandAwareVoxyIngester.LightHelper helper = new BandAwareVoxyIngester.LightHelper();
        DataLayer bl = new DataLayer();
        bl.set(1, 2, 3, 11);
        DataLayer sl = new DataLayer();
        sl.set(1, 2, 3, 14);
        helper.set(bl, sl);
        assertEquals((byte) (14 | (11 << 4)), helper.supply(1, 2, 3));
        helper.clear();
        assertNull(helper.blockLightForTest());
        assertNull(helper.skyLightForTest());
        assertEquals((byte) 0, helper.supply(1, 2, 3));

        // 5. Descending findMaxNonAirSectionY finds highest non-empty section from strictly ascending list
        var emptyTop = new V22Codec.EncodedSection(8, 0, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        var nonAirMid = new V22Codec.EncodedSection(4, 128, new int[]{2}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        var nonAirLow = new V22Codec.EncodedSection(-2, 4096, new int[]{2}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        assertEquals(4, BandAwareVoxyIngester.findMaxNonAirSectionY(List.of(nonAirLow, nonAirMid, emptyTop)));
        assertEquals(Integer.MIN_VALUE, BandAwareVoxyIngester.findMaxNonAirSectionY(List.of(emptyTop)));
    }

    @Test
    void nineConsecutiveRetryableNotReadyParksInWaitingForEngineAndRecoversImmediatelyWhenVoxyAligns(@TempDir Path dir)
            throws Exception {
        VoxyVelocityLifecycleBridge.onDisconnect();
        CdnIdentity oldLobbyId = sampleId("lobby-slow-close");
        CdnIdentity survivalId = sampleId("survival-slow-open");

        var base0 = makeBase(0, 0, 0, 0);
        var deferredDelta = makeDelta(2, 3);      // inside region (0, 0) -> held behind base0
        var standaloneDelta = makeDelta(20, 0);   // inside region (1, 0) -> standalone delta

        String base0Path = CdnUrlSchema.basePath(survivalId, DIM, 0, 0, base0.hash64());
        String deferredDeltaPath = CdnUrlSchema.deltaPath(survivalId, DIM, 2, 3, deferredDelta.hash64());
        String standaloneDeltaPath = CdnUrlSchema.deltaPath(survivalId, DIM, 20, 0, standaloneDelta.hash64());

        AtomicInteger totalHttpHits = new AtomicInteger();
        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                totalHttpHits.incrementAndGet();
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(base0Path)) out = base0.wireBytes();
                else if (p.equals(deferredDeltaPath)) out = deferredDelta.wireBytes();
                else if (p.equals(standaloneDeltaPath)) out = standaloneDelta.wireBytes();
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            // Canonical identity switched to survivalId, while Voxy's opened directory remains stuck on oldLobbyId
            // across >20s (9+ RETRYABLE_NOT_READY rounds, exceeding MAX_SINK_NOT_READY_RETRIES = 8!)
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(survivalId, 7L));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, oldLobbyId));
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(survivalId));

            List<String> applyOrder = new CopyOnWriteArrayList<>();
            AtomicLong fakeClock = new AtomicLong(500_000L);
            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
                 CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve("sync-9x-not-ready.bin"))) {
                ingester.voxyWriteOverrideForTest = eid -> {
                    applyOrder.add(eid.serverId());
                    return CdnLodFetcher.IngestOutcome.APPLIED;
                };
                fetcher.millisClock = fakeClock::get;

                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        survivalId, 7L, "http://127.0.0.1:" + port, 4, true));
                short idx23 = (short) CdnUrlSchema.localChunkIndex(2, 3);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                0, 0, base0.hash64(), new short[]{idx23}, new long[]{deferredDelta.hash64()}))));
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(20, 0, standaloneDelta.hash64())), List.of()));

                // Drive 9 full RETRYABLE_NOT_READY rounds (sinkWaitAttempt 0..8 -> 18 total retries across base0 + standaloneDelta)
                for (int round = 0; round < 9; round++) {
                    if (round > 0) {
                        fakeClock.addAndGet(2_500L);
                    }
                    long targetRetries = (round + 1) * 2L;
                    fetcher.tick(DIM, 0, 0, 64);
                    long waitDl = System.currentTimeMillis() + 3_000L;
                    while (fetcher.sinkNotReadyRetriesForTest() < targetRetries
                            && System.currentTimeMillis() < waitDl) {
                        Thread.sleep(10);
                    }
                }

                assertEquals(18L, fetcher.sinkNotReadyRetriesForTest(),
                        "Both base0 and standaloneDelta must complete 9 RETRYABLE_NOT_READY attempts");
                assertEquals(0L, fetcher.basesFetched());
                assertEquals(0L, fetcher.deltasFetched());
                assertEquals(0, fetcher.queueSizeForTest(),
                        "After 9th RETRYABLE_NOT_READY, tasks must park out of active queue instead of spinning");
                assertEquals(2, fetcher.waitingForEngineCountForTest(),
                        "base0 and standaloneDelta MUST park in waitingForEngine tables instead of dropping!");
                assertEquals(1, fetcher.pendingBaseCountForTest(),
                        "Parked base0 MUST retain pendingBases so deferredDelta never runs early or drops!");
                assertEquals(deferredDelta.hash64(), fetcher.deferredDeltaHashForTest(DIM, 2, 3),
                        "deferredDelta (2,3) MUST remain intact behind parked base0!");

                // While Voxy remains unaligned, advancing 30s and ticking MUST NOT issue redundant HTTP downloads!
                int hitsWhileParked = totalHttpHits.get();
                fakeClock.addAndGet(30_000L);
                fetcher.tick(DIM, 0, 0, 64);
                Thread.sleep(40);
                assertEquals(hitsWhileParked, totalHttpHits.get(),
                        "Parked tasks MUST NOT re-download over HTTP while sink.isReadyForSession remains false");
                assertEquals(2, fetcher.waitingForEngineCountForTest());

                // Now Voxy aligns on the game thread: wake MUST happen immediately on the very next tick (0ms clock advance!)
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, survivalId));
                assertTrue(ingester.isReadyForSession(survivalId));

                long dlRecover = System.currentTimeMillis() + 5_000L;
                while ((fetcher.basesFetched() < 1 || fetcher.deltasFetched() < 2)
                        && System.currentTimeMillis() < dlRecover) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }

                assertEquals(1L, fetcher.basesFetched(), "Parked base0 MUST wake, download, and apply once Voxy aligns");
                assertEquals(2L, fetcher.deltasFetched(), "Both deferredDelta and standaloneDelta MUST apply after wake");
                assertEquals(0, fetcher.waitingForEngineCountForTest());
                assertEquals(0, fetcher.pendingBaseCountForTest());
                assertEquals(base0.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
                assertEquals(deferredDelta.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 2, 3));
                assertEquals(standaloneDelta.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 20, 0));
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
            server.stop(0);
            httpPool.shutdownNow();
        }
    }

    @Test
    void rapidDimensionSwitchABALateFirstVisitCallbacksNeverPolluteSecondVisitRegionCountersOrDeferredBase(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("aba-dim-switch-srv");
        String netherDim = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");

        // Visit #1 to Overworld (DIM): deltaOld(2,2) in region (0,0) + baseOld(1,0) in region (1,0)
        var deltaOld = makeDelta(2, 2);
        var baseOldR1 = makeBase(1, 0, 16, 0);

        // Visit #2 to Overworld (DIM): deltaNew(2,2) + deferred baseNew(0,0) + in-flight baseNewR1(1,0)
        var deltaNew = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(2, 2, 0, 15, true), 3);
        assertNotEquals(deltaOld.hash64(), deltaNew.hash64());
        var baseNewR0 = makeBase(0, 0, 0, 0);
        var baseNewR1 = makeBase(1, 0, 17, 1);
        assertNotEquals(baseOldR1.hash64(), baseNewR1.hash64());

        String deltaOldPath = CdnUrlSchema.deltaPath(id, DIM, 2, 2, deltaOld.hash64());
        String baseOldR1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, baseOldR1.hash64());
        String deltaNewPath = CdnUrlSchema.deltaPath(id, DIM, 2, 2, deltaNew.hash64());
        String baseNewR0Path = CdnUrlSchema.basePath(id, DIM, 0, 0, baseNewR0.hash64());
        String baseNewR1Path = CdnUrlSchema.basePath(id, DIM, 1, 0, baseNewR1.hash64());

        CountDownLatch visit1Entered = new CountDownLatch(2);
        CountDownLatch releaseVisit1 = new CountDownLatch(1);
        CountDownLatch visit2Entered = new CountDownLatch(2);
        CountDownLatch releaseVisit2 = new CountDownLatch(1);
        AtomicInteger baseNewR0HttpHits = new AtomicInteger();

        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(deltaOldPath)) {
                    visit1Entered.countDown();
                    try { releaseVisit1.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = deltaOld.wireBytes();
                } else if (p.equals(baseOldR1Path)) {
                    visit1Entered.countDown();
                    try { releaseVisit1.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = baseOldR1.wireBytes();
                } else if (p.equals(deltaNewPath)) {
                    visit2Entered.countDown();
                    try { releaseVisit2.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = deltaNew.wireBytes();
                } else if (p.equals(baseNewR1Path)) {
                    visit2Entered.countDown();
                    try { releaseVisit2.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    out = baseNewR1.wireBytes();
                } else if (p.equals(baseNewR0Path)) {
                    baseNewR0HttpHits.incrementAndGet();
                    out = baseNewR0.wireBytes();
                }
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            List<String> sinkEvents = new CopyOnWriteArrayList<>();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                    return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                }

                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    sinkEvents.add("BASE_" + rx + "_" + rz + "_" + Long.toHexString(h));
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                           Runnable onApplied, Runnable onComplete) {
                    sinkEvents.add("DELTA_" + cx + "_" + cz + "_" + Long.toHexString(h));
                    onApplied.run();
                    onComplete.run();
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return sinkEvents.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-aba-dim.bin"))) {
                // 4 stream permits: 2 held by Visit #1 (Overworld) + 2 held by Visit #2 (Overworld)
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                int epochVisit1 = fetcher.currentEpoch();

                // 1. Visit #1 (Overworld): dispatch deltaOld(2,2) and baseOldR1(1,0) into in-flight HTTP
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(2, 2, deltaOld.hash64())), List.of()));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(1, 0, baseOldR1.hash64(), new short[0], new long[0]))));
                fetcher.tick(DIM, 0, 0, 64);
                assertTrue(visit1Entered.await(3, TimeUnit.SECONDS));
                assertEquals(2, fetcher.availableStreamPermits());

                // 2. Rapid A -> B -> A dimension switch: Overworld -> Nether -> Overworld
                fetcher.tick(netherDim, 0, 0, 64);
                int epochNether = fetcher.currentEpoch();
                assertTrue(epochNether > epochVisit1, "Switching A -> B must advance dimEpoch");

                fetcher.tick(DIM, 0, 0, 64);
                int epochVisit2 = fetcher.currentEpoch();
                assertTrue(epochVisit2 > epochNether, "Switching B -> A must advance dimEpoch again");
                assertEquals(0, fetcher.inFlightDeltaCountForRegionForTest(DIM, 0, 0));

                // 3. Visit #2 (Overworld): dispatch deltaNew(2,2) + baseNewR1(1,0), then defer baseNewR0(0,0) behind deltaNew!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(2, 2, deltaNew.hash64())), List.of()));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(1, 0, baseNewR1.hash64(), new short[0], new long[0]))));
                fetcher.tick(DIM, 0, 0, 64);
                assertTrue(visit2Entered.await(3, TimeUnit.SECONDS));
                // Visit #1's abandoned Overworld transfers may already have been cancelled and released
                // their 2 stream permits on the A->B switch; Visit #2 must hold at least its own 2 permits.
                assertTrue(fetcher.availableStreamPermits() <= 2,
                        "Visit #2's 2 in-flight streams must hold at least 2 of the 4 permits, available="
                                + fetcher.availableStreamPermits());
                assertEquals(1, fetcher.inFlightDeltaCountForRegionForTest(DIM, 0, 0));

                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, baseNewR0.hash64(), new short[0], new long[0]))));
                assertEquals(baseNewR0.hash64(), fetcher.deferredBaseHashForTest(DIM, 0, 0),
                        "Visit #2 baseNewR0(0,0) must wait in deferredBases while deltaNew(2,2) is in flight");
                assertEquals(2, fetcher.pendingBaseCountForTest());

                // 4. Release Visit #1's late HTTP callbacks while Visit #2's tasks are still in flight!
                releaseVisit1.countDown();
                long waitPermits = System.currentTimeMillis() + 3_000L;
                while (fetcher.availableStreamPermits() < 2 && System.currentTimeMillis() < waitPermits) {
                    Thread.sleep(10);
                }
                assertEquals(2, fetcher.availableStreamPermits(), "Visit #1 late callbacks must release their 2 stream permits");

                // CRITICAL ASSERTIONS: Visit #1's late onDeltaFinished / onBaseFinished MUST NOT touch Visit #2's state!
                assertEquals(1, fetcher.inFlightDeltaCountForRegionForTest(DIM, 0, 0),
                        "Late Visit #1 onDeltaFinished MUST NOT decrement Visit #2's inFlightDeltaCountByRegion!");
                assertEquals(baseNewR0.hash64(), fetcher.deferredBaseHashForTest(DIM, 0, 0),
                        "Late Visit #1 onDeltaFinished MUST NOT pop Visit #2's deferredBases entry!");
                assertEquals(2, fetcher.pendingBaseCountForTest(),
                        "Late Visit #1 onBaseFinished MUST NOT clobber Visit #2's pendingBases!");
                fetcher.tick(DIM, 0, 0, 64);
                Thread.sleep(40);
                assertEquals(0, baseNewR0HttpHits.get(),
                        "baseNewR0 MUST NOT dispatch concurrently while Visit #2's deltaNew(2,2) is still in flight!");

                // 5. Release Visit #2's tasks: deltaNew finishes -> baseNewR0 promotes from deferredBases and applies!
                releaseVisit2.countDown();
                long dlDone = System.currentTimeMillis() + 5_000L;
                while (fetcher.basesFetched() < 2 && System.currentTimeMillis() < dlDone) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }

                assertEquals(2L, fetcher.basesFetched());
                assertEquals(0, fetcher.inFlightDeltaCountForRegionForTest(DIM, 0, 0));
                assertNull(fetcher.deferredBaseHashForTest(DIM, 0, 0));
                assertEquals(0, fetcher.pendingBaseCountForTest());
                assertEquals(baseNewR0.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
                assertEquals(baseNewR1.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 1, 0));
            }
        } finally {
            server.stop(0);
            httpPool.shutdownNow();
        }
    }

    @Test
    void sixtyFiveThousandProtectedDeltaTargetsAccept256MoreWithoutFullTableScanStallAndReclaimWhenUnprotected(@TempDir Path dir) {
        CdnIdentity id = sampleId("protected-65k-prune-srv");
        var sink = new CdnLodFetcher.V22Sink() {
            @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { a.run(); c.run(); return true; }
            @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { a.run(); c.run(); return true; }
            @Override public boolean hasDecodeCapacity() { return true; }
            @Override public long ingestedColumns() { return 0L; }
        };

        try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-65k-protected.bin"))) {
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                    id, 1L, "http://127.0.0.1:9", 16, true));

            // 1. Register 257 pending Bases (regions rx=0..256, rz=0; 257 <= 4,096 queue capacity) without ticking HTTP,
            //    populating 256 * 256 = 65,536 deferred (protected!) delta targets across rx=0..255.
            short[] all256Slots = new short[256];
            for (int s = 0; s < 256; s++) {
                all256Slots[s] = (short) s;
            }
            List<BridgeControlWire.RegionSnap> snaps = new ArrayList<>(257);
            for (int rx = 0; rx < 256; rx++) {
                long[] hashes = new long[256];
                long basePrefix = 0x2000_0000L + ((long) rx << 8);
                for (int s = 0; s < 256; s++) {
                    hashes[s] = basePrefix + s + 1L;
                }
                snaps.add(new BridgeControlWire.RegionSnap(rx, 0, 0x7000_0000L + rx + 1L, all256Slots, hashes));
            }
            // Region rx=256 also has an unapplied pending Base, ready to receive 256 incremental Beat15sUpdate deltas
            snaps.add(new BridgeControlWire.RegionSnap(256, 0, 0x7000_9999L, new short[0], new long[0]));
            fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, snaps));

            assertEquals(257, fetcher.pendingBaseCountForTest());
            assertEquals(65_536, fetcher.trackedDeltaTargetCountForTest());

            // Pre-build the 256 single-delta Beat15sUpdate messages so timing measures pure session target insertion/pruning
            List<BridgeControlWire.Beat15sUpdate> incremental256 = new ArrayList<>(256);
            for (int i = 0; i < 256; i++) {
                int cx = (256 << 4) + (i & 15);
                int cz = (i >>> 4);
                incremental256.add(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(cx, cz, 0x9000_0000L + i + 1L)), List.of()));
            }

            // 2. Insert 256 additional protected delta targets above 65,536: MUST skip O(N) scan in O(1) (< 20ms total)!
            long t0 = System.nanoTime();
            for (int i = 0; i < 256; i++) {
                fetcher.onBeat15sUpdate(incremental256.get(i));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertEquals(65_792, fetcher.trackedDeltaTargetCountForTest(),
                    "All 65,536 + 256 protected deferred delta targets must be retained without loss");
            assertTrue(elapsedMs < 20L,
                    "256 announcements above 65,536 protected targets must skip futile full-table scans (<20ms, actual="
                            + elapsedMs + "ms)");

            // 3. Unprotect all 257 regions via empty 0L RegionSnaps -> oversized latestDeltaTargets MUST reclaim <= 65,536,
            //    and crossing 65,536 while unprotected MUST compact down to <= 32,769!
            List<BridgeControlWire.RegionSnap> clearSnaps = new ArrayList<>(257);
            for (int rx = 0; rx <= 256; rx++) {
                clearSnaps.add(new BridgeControlWire.RegionSnap(rx, 0, 0L, new short[0], new long[0]));
            }
            fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, clearSnaps));
            assertEquals(0, fetcher.pendingBaseCountForTest());
            assertTrue(fetcher.trackedDeltaTargetCountForTest() <= 65_536,
                    "Once deferred deltas become unprotected, oversized entries above 65,536 must reclaim immediately (actual="
                            + fetcher.trackedDeltaTargetCountForTest() + ")");

            int toCrossCap = (65_536 - fetcher.trackedDeltaTargetCountForTest()) + 1;
            List<BridgeControlWire.DeltaItem> triggerPruneBatch = new ArrayList<>(toCrossCap);
            for (int i = 0; i < toCrossCap; i++) {
                triggerPruneBatch.add(new BridgeControlWire.DeltaItem(9_000 + i, 9_000, 0xA000_0000L + i + 1L));
            }
            fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, triggerPruneBatch, List.of()));
            fetcher.tick(DIM, 0, 0, 32);
            fetcher.tick(DIM, 0, 0, 32);
            fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                    DIM, List.of(new BridgeControlWire.DeltaItem(9_999, 9_999, 0xB000_0001L)), List.of()));
            fetcher.tick(DIM, 0, 0, 32);
            assertTrue(fetcher.trackedDeltaTargetCountForTest() <= 32_769,
                    "Crossing 65,536 while unprotected must compact latestDeltaTargets down <= 32,769 (actual="
                            + fetcher.trackedDeltaTargetCountForTest() + ")");
        }
    }

    @Test
    void sameBeatCompactionPlusColdBaseUpdateRevokesQueuedDeferredInFlightAndAppliedDeltasAndForcesBaseFetch(@TempDir Path dir)
            throws Exception {
        CdnIdentity id = sampleId("same-beat-compact-cold-srv");
        Path storeRoot = dir.resolve("server-v22-store");

        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CountDownLatch inFlightStaleEntered = new CountDownLatch(1);
        CountDownLatch releaseInFlightStale = new CountDownLatch(1);
        AtomicInteger queuedStaleHttpHits = new AtomicInteger();

        try (V22RegionStore store = V22RegionStore.open(storeRoot, id, 60L)) {
            V22BaseCompactor compactor = new V22BaseCompactor(store, 4, 3);
            try (V22PublishPipeline pipeline = new V22PublishPipeline(store, compactor, 3, 0, 2, "")) {
                long serverEpoch = store.currentEpoch();

                // 4 live columns in region (0, 0) + 1 blocker column in region (-1, 0)
                var col00Applied = V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true);
                var col10Queued = V22Codec.ColumnPayload.allAir(1, 0, -4, 19, true);
                var col20Queued = V22Codec.ColumnPayload.allAir(2, 0, -4, 19, true);
                var col30InFlight = V22Codec.ColumnPayload.allAir(3, 0, -4, 19, true);
                var colBlocker = V22Codec.ColumnPayload.allAir(-1, 0, -4, 19, true);

                assertTrue(pipeline.encodeAndCommitDirect(serverEpoch, DIM, col00Applied));
                assertTrue(pipeline.encodeAndCommitDirect(serverEpoch, DIM, col10Queued));
                assertTrue(pipeline.encodeAndCommitDirect(serverEpoch, DIM, col20Queued));
                assertTrue(pipeline.encodeAndCommitDirect(serverEpoch, DIM, col30InFlight));
                assertTrue(pipeline.encodeAndCommitDirect(serverEpoch, DIM, colBlocker));

                // Beat 1 flushes the 5 Deltas AND schedules background compaction of region (0, 0) (>= 4 threshold)
                List<BridgeControlWire.Beat15sUpdate> beat1 = pipeline.flushReadyBeat();
                assertFalse(beat1.isEmpty());
                assertTrue(pipeline.awaitIdle(5_000L), "Background compaction of (0,0) must finish into Beat 2 buffer");

                BridgeControlWire.DeltaItem d00 = null, d10 = null, d20 = null, d30 = null, dBlocker = null;
                for (var u : beat1) {
                    for (var d : u.deltas()) {
                        if (d.chunkX() == 0 && d.chunkZ() == 0) d00 = d;
                        else if (d.chunkX() == 1 && d.chunkZ() == 0) d10 = d;
                        else if (d.chunkX() == 2 && d.chunkZ() == 0) d20 = d;
                        else if (d.chunkX() == 3 && d.chunkZ() == 0) d30 = d;
                        else if (d.chunkX() == -1 && d.chunkZ() == 0) dBlocker = d;
                    }
                }
                assertNotNull(d00);
                assertNotNull(d10);
                assertNotNull(d20);
                assertNotNull(d30);
                assertNotNull(dBlocker);

                String blockerPath = CdnUrlSchema.deltaPath(id, DIM, -1, 0, dBlocker.colHash64());
                String inFlight30Path = CdnUrlSchema.deltaPath(id, DIM, 3, 0, d30.colHash64());
                String queued10Path = CdnUrlSchema.deltaPath(id, DIM, 1, 0, d10.colHash64());
                String queued20Path = CdnUrlSchema.deltaPath(id, DIM, 2, 0, d20.colHash64());

                var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.setExecutor(httpPool);
                try {
                    int port = server.getAddress().getPort();
                    server.createContext("/", ex -> {
                        String p = ex.getRequestURI().getPath();
                        if (p.equals(blockerPath)) {
                            blockerEntered.countDown();
                            try { releaseBlocker.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        } else if (p.equals(inFlight30Path)) {
                            inFlightStaleEntered.countDown();
                            try { releaseInFlightStale.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        } else if (p.equals(queued10Path) || p.equals(queued20Path)) {
                            queuedStaleHttpHits.incrementAndGet();
                        }
                        byte[] out = CdnUrlSchema.parse(p).map(route -> switch (route) {
                            case CdnUrlSchema.BaseRoute br -> store.readBlobBytes(
                                    V22Codec.KIND_BASE, br.dimKey(), br.regionX(), br.regionZ(), br.hash64());
                            case CdnUrlSchema.DeltaRoute dr -> store.readBlobBytes(
                                    V22Codec.KIND_DELTA, dr.dimKey(), dr.chunkX(), dr.chunkZ(), dr.hash64());
                            case CdnUrlSchema.HealthRoute ignored -> new byte[0];
                        }).orElse(null);
                        if (out != null) {
                            ex.sendResponseHeaders(200, out.length);
                            ex.getResponseBody().write(out);
                        } else {
                            ex.sendResponseHeaders(404, -1);
                        }
                        ex.close();
                    });
                    server.start();

                    List<String> r0Events = new CopyOnWriteArrayList<>();
                    var sink = new CdnLodFetcher.V22Sink() {
                        @Override
                        public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                                  long[] mask, BooleanSupplier cur, Consumer<CdnLodFetcher.IngestOutcome> out) {
                            return submitBase(e, eid, d, rx, rz, h, b, cur, out);
                        }

                        @Override
                        public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                                  Runnable onApplied, Runnable onComplete) {
                            if (rx == 0 && rz == 0) {
                                V22Codec.BasePayload decoded = V22Codec.decodeBase(b, h);
                                int coldIdx88 = CdnUrlSchema.localChunkIndex(8, 8);
                                assertTrue((decoded.presenceBitmap()[coldIdx88 >>> 6] & (1L << (coldIdx88 & 63))) != 0L,
                                        "Fetched coalesced Base MUST contain cold-backfilled column (8,8)!");
                                r0Events.add("COALESCED_BASE_0");
                            }
                            onApplied.run();
                            onComplete.run();
                            return true;
                        }

                        @Override
                        public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                                   Runnable onApplied, Runnable onComplete) {
                            if (CdnUrlSchema.chunkToBaseCoord(cx) == 0 && CdnUrlSchema.chunkToBaseCoord(cz) == 0) {
                                r0Events.add("DELTA_" + cx + "_" + cz);
                            }
                            onApplied.run();
                            onComplete.run();
                            return true;
                        }

                        @Override public boolean hasDecodeCapacity() { return true; }
                        @Override public long ingestedColumns() { return r0Events.size(); }
                    };

                    try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-same-beat-cold.bin"))) {
                        fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                                id, 1L, "http://127.0.0.1:" + port, 2, true));
                        fetcher.tick(DIM, 0, 0, 128);

                        // Client state before Beat 2:
                        // - (0,0) is ALREADY applied on localBase == 0L!
                        // - (-1,0) & (3,0) occupy the 2 HTTP streams (in-flight stale!)
                        // - (1,0) & (2,0) sit in queuedTasks (queued stale!)
                        fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(d00), List.of()));
                        long dl00 = System.currentTimeMillis() + 3_000L;
                        while (fetcher.deltasFetched() < 1 && System.currentTimeMillis() < dl00) {
                            fetcher.tick(DIM, 0, 0, 128);
                            Thread.sleep(10);
                        }
                        assertEquals(d00.colHash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 0, 0));
                        assertEquals(0L, fetcher.activeSyncState().getBaseHash(DIM, 0, 0));

                        fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(dBlocker, d30), List.of()));
                        fetcher.tick(DIM, 0, 0, 128);
                        assertTrue(blockerEntered.await(3, TimeUnit.SECONDS));
                        assertTrue(inFlightStaleEntered.await(3, TimeUnit.SECONDS));

                        fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(d10, d20), List.of()));
                        assertEquals(2, fetcher.queueSizeForTest());

                        // Same Beat 2 on server: cold .mca Base batch adds (8, 8) to region (0, 0) AFTER compaction staged,
                        // plus a post-Base live Delta at (4, 0)!
                        var coldCol88 = V22Codec.ColumnPayload.allAir(8, 8, 0, 15, true);
                        assertTrue(pipeline.encodeAndCommitBaseBatch(serverEpoch, DIM, 0, 0, List.of(coldCol88)));
                        var livePost40 = V22Codec.ColumnPayload.allAir(4, 0, 0, 15, true);
                        assertTrue(pipeline.encodeAndCommitDirect(serverEpoch, DIM, livePost40));

                        List<BridgeControlWire.Beat15sUpdate> beat2 = pipeline.flushReadyBeat();
                        assertFalse(beat2.isEmpty());

                        // Wire-roundtrip every Beat 2 slice through BridgeControlWire and deliver to client
                        long expectedNewBaseHash = 0L;
                        for (var slice : beat2) {
                            byte[] wire = BridgeControlWire.encode(slice);
                            var decoded = (BridgeControlWire.Beat15sUpdate) BridgeControlWire.decode(wire);
                            for (var m : decoded.merges()) {
                                if (m.regionX() == 0 && m.regionZ() == 0) {
                                    expectedNewBaseHash = m.newBaseHash64();
                                    assertEquals(0L, m.oldBaseHash64());
                                    assertTrue(m.absorbedIndices().length >= 4,
                                            "Coalesced BaseMergeItem must carry revoked slots from same-beat compaction");
                                    for (long h : m.absorbedHashes64()) {
                                        assertEquals(BridgeControlWire.REVOKED_SLOT_SENTINEL_HASH, h);
                                    }
                                }
                            }
                            fetcher.onBeat15sUpdate(decoded);
                        }
                        assertNotEquals(0L, expectedNewBaseHash);

                        // Immediate client state probes BEFORE releasing in-flight HTTP:
                        assertEquals(0L, fetcher.fastForwardedBases(),
                                "Client MUST NOT 0-byte fast-forward over cold-backfilled Base even with localBase == 0L!");
                        assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 1, 0),
                                "Queued stale delta (1,0) MUST be revoked with 0L tombstone");
                        assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 2, 0),
                                "Queued stale delta (2,0) MUST be revoked with 0L tombstone");
                        assertEquals(0L, fetcher.trackedDeltaTargetHashForTest(DIM, 3, 0),
                                "In-flight stale delta (3,0) MUST be revoked with 0L tombstone");
                        assertEquals(expectedNewBaseHash, fetcher.deferredBaseHashForTest(DIM, 0, 0),
                                "Coalesced Base MUST wait in deferredBases while revoked (3,0) finishes HTTP");
                        assertNotNull(fetcher.deferredDeltaHashForTest(DIM, 4, 0),
                                "Same-beat post-Base live delta (4,0) MUST wait behind coalesced Base");

                        releaseBlocker.countDown();
                        releaseInFlightStale.countDown();

                        long dlDone = System.currentTimeMillis() + 5_000L;
                        while ((fetcher.basesFetched() < 1 || r0Events.size() < 3) && System.currentTimeMillis() < dlDone) {
                            fetcher.tick(DIM, 0, 0, 128);
                            Thread.sleep(15);
                        }

                        assertEquals(0, queuedStaleHttpHits.get(), "Revoked queued deltas (1,0) and (2,0) MUST NOT be fetched");
                        assertEquals(List.of("DELTA_0_0", "COALESCED_BASE_0", "DELTA_4_0"), r0Events,
                                "Stale queued/in-flight deltas MUST NEVER apply; Coalesced Base applies before post-Base (4,0)!");
                        assertEquals(expectedNewBaseHash, fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
                        assertEquals(0L, fetcher.activeSyncState().getAppliedDeltaHash(DIM, 0, 0),
                                "Previously applied delta (0,0) MUST be cleared once coalesced Base applies");
                        assertNotEquals(0L, fetcher.activeSyncState().getAppliedDeltaHash(DIM, 4, 0));
                    }
                } finally {
                    server.stop(0);
                    httpPool.shutdownNow();
                }
            }
        }
    }

    @Test
    void duplicateSameHashDeltaBroadcastWhileParkedInWaitingForEngineNeverWakesOrReEnqueuesUntilNewHashOrReady(
            @TempDir Path dir) throws Exception {
        VoxyVelocityLifecycleBridge.onDisconnect();
        CdnIdentity oldLobbyId = sampleId("lobby-dup-wait");
        CdnIdentity survivalId = sampleId("survival-dup-wait");

        var delta20 = makeDelta(20, 0);
        var delta21V1 = makeDelta(21, 0);
        var delta21V2 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(21, 0, 0, 15, true), 3);
        assertNotEquals(delta21V1.hash64(), delta21V2.hash64());

        String p20 = CdnUrlSchema.deltaPath(survivalId, DIM, 20, 0, delta20.hash64());
        String p21V1 = CdnUrlSchema.deltaPath(survivalId, DIM, 21, 0, delta21V1.hash64());
        String p21V2 = CdnUrlSchema.deltaPath(survivalId, DIM, 21, 0, delta21V2.hash64());

        AtomicInteger hits20 = new AtomicInteger();
        var httpPool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpPool);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                byte[] out = null;
                if (p.equals(p20)) {
                    hits20.incrementAndGet();
                    out = delta20.wireBytes();
                } else if (p.equals(p21V1)) {
                    out = delta21V1.wireBytes();
                } else if (p.equals(p21V2)) {
                    out = delta21V2.wireBytes();
                }
                if (out != null) {
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(survivalId, 9L));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, oldLobbyId));

            AtomicLong fakeClock = new AtomicLong(700_000L);
            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
                 CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve("sync-dup-wait.bin"))) {
                ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                fetcher.millisClock = fakeClock::get;

                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        survivalId, 9L, "http://127.0.0.1:" + port, 4, true));
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(
                        new BridgeControlWire.DeltaItem(20, 0, delta20.hash64()),
                        new BridgeControlWire.DeltaItem(21, 0, delta21V1.hash64())), List.of()));

                // Drive 9 RETRYABLE_NOT_READY rounds so both (20,0) and (21,0) park in waitingForEngineDeltas
                for (int round = 0; round < 9; round++) {
                    if (round > 0) fakeClock.addAndGet(2_500L);
                    long targetRetries = (round + 1) * 2L;
                    fetcher.tick(DIM, 0, 0, 64);
                    long waitDl = System.currentTimeMillis() + 3_000L;
                    while (fetcher.sinkNotReadyRetriesForTest() < targetRetries
                            && System.currentTimeMillis() < waitDl) {
                        Thread.sleep(10);
                    }
                }

                assertEquals(2, fetcher.waitingForEngineDeltaCountForTest());
                assertEquals(0, fetcher.queueSizeForTest());
                int hitsAfterPark = hits20.get();

                // 1. Duplicate Beat15sUpdate for same (20,0) + same hash while Voxy is STILL not ready:
                //    waiting count MUST remain 2 and queue MUST remain 0 (zero re-download)!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(20, 0, delta20.hash64())), List.of()));
                assertEquals(2, fetcher.waitingForEngineDeltaCountForTest(),
                        "Same-coord same-hash Beat15sUpdate MUST keep task parked in waitingForEngineDeltas!");
                assertEquals(0, fetcher.queueSizeForTest(),
                        "Same-coord same-hash Beat15sUpdate MUST NOT re-enqueue parked delta!");

                // 2. Duplicate RegionBaselineBatch (RegionSnap) for same (20,0)/(21,0) + same hashes while unready:
                short idx20 = (short) CdnUrlSchema.localChunkIndex(20, 0);
                short idx21 = (short) CdnUrlSchema.localChunkIndex(21, 0);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                1, 0, 0L, new short[]{idx20, idx21}, new long[]{delta20.hash64(), delta21V1.hash64()}))));
                assertEquals(2, fetcher.waitingForEngineDeltaCountForTest(),
                        "Same-coord same-hash RegionSnap MUST keep tasks parked in waitingForEngineDeltas!");
                assertEquals(0, fetcher.queueSizeForTest());

                fakeClock.addAndGet(10_000L);
                fetcher.tick(DIM, 0, 0, 64);
                Thread.sleep(40);
                assertEquals(hitsAfterPark, hits20.get(),
                        "Duplicate same-hash broadcasts while unready MUST issue 0 new HTTP downloads!");
                assertEquals(2, fetcher.waitingForEngineDeltaCountForTest());
                assertEquals(0, fetcher.queueSizeForTest());

                // 3. Announcing a NEW hash delta21V2 on (21,0) MUST replace the parked V1 waiter and enqueue V2,
                //    while (20,0) remains quietly parked!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(21, 0, delta21V2.hash64())), List.of()));
                assertEquals(1, fetcher.waitingForEngineDeltaCountForTest(),
                        "New hash on (21,0) must wake/replace (21,0) while leaving (20,0) parked");
                assertEquals(1, fetcher.queueSizeForTest());

                // 4. Align Voxy -> both (20,0) and updated (21,0)=V2 wake and apply cleanly!
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, survivalId));
                long dlRecover = System.currentTimeMillis() + 5_000L;
                while (fetcher.deltasFetched() < 2 && System.currentTimeMillis() < dlRecover) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(0, fetcher.waitingForEngineDeltaCountForTest());
                assertEquals(delta20.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 20, 0));
                assertEquals(delta21V2.hash64(), fetcher.activeSyncState().getAppliedDeltaHash(DIM, 21, 0));
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
            server.stop(0);
            httpPool.shutdownNow();
        }
    }

    @Test
    void waitingForEngineBasesStrictlyCappedAt8192SpillsEvictedFarBaseToOverflowAndRecoversAllOnEngineReady(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("cap-8192-engine-bases-srv");

        // Build 8,225 distinct in-view 16x16 regions around player (0, 0) within radius 2048 chunks,
        // sorted strictly from nearest to farthest!
        record RegionSpec(int rx, int rz, long distSq, long baseHash) {}
        List<RegionSpec> allRegions = new ArrayList<>(93 * 93);
        long seqHash = 0x5000_0000L;
        for (int rx = -46; rx <= 46; rx++) {
            for (int rz = -46; rz <= 46; rz++) {
                long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long d2 = cx * cx + cz * cz;
                allRegions.add(new RegionSpec(rx, rz, d2, ++seqHash));
            }
        }
        allRegions.sort(java.util.Comparator.comparingLong(RegionSpec::distSq)
                .thenComparingInt(RegionSpec::rx)
                .thenComparingInt(RegionSpec::rz));

        // Reserve index 0 (the single nearest region) to trigger nearest-preempts-farthest eviction!
        RegionSpec nearestPreemptor = allRegions.get(0);
        List<RegionSpec> initial8224 = allRegions.subList(1, 8_225); // 8,224 regions ordered nearest -> farthest
        RegionSpec border8192nd = initial8224.get(8_191);            // farthest of the first 8,192 regions

        // Part A: Park 8,224 Bases ordered nearest -> farthest: waitingForEngineBases MUST NEVER exceed 8,192!
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);
        try (V22ClientSyncState syncA = new V22ClientSyncState(dir.resolve("sync-8224-cap.bin"), 0L)) {
            CdnClientSessionState stateA = new CdnClientSessionState(boot, syncA, 1);
            long nowMs = 100_000L;
            stateA.onTick(0, 0, 2048, false, nowMs);

            for (RegionSpec rs : initial8224) {
                stateA.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rs.rx(), rs.rz(), rs.baseHash(), new short[0], new long[0])));
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = stateA.pollNextLive(2048, nowMs);
                    assertNotNull(t);
                    stateA.onBaseFinished(t, false, true, false, nowMs);
                }
                assertTrue(stateA.waitingForEngineBaseCount() <= CdnClientSessionState.MAX_WAITING_FOR_ENGINE_BASES,
                        "waitingForEngineBases MUST NEVER exceed 8,192 (actual=" + stateA.waitingForEngineBaseCount() + ")");
            }

            assertEquals(8_192, stateA.waitingForEngineBaseCount(),
                    "Parking 8,224 nearest-to-farthest Bases must cap waitingForEngineBases at exactly 8,192 (never 8,224!)");
            assertEquals(8_192, stateA.pendingBaseCount());
            assertEquals(32, stateA.overflowBaseCount(),
                    "The 32 farther Bases beyond 8,192 MUST spill into overflowBases instead of disappearing!");
        }

        // Part B: Exact 8,192 full waiting table + 1 nearer Base preempts border8192nd -> overflowBases,
        //         then engine aligns and ALL 8,193 Bases + border8192nd's deferred Delta recover and apply!
        try (V22ClientSyncState syncB = new V22ClientSyncState(dir.resolve("sync-8192-evict-recover.bin"), 0L)) {
            CdnClientSessionState stateB = new CdnClientSessionState(boot, syncB, 1);
            long nowMs = 500_000L;
            stateB.onTick(0, 0, 2048, false, nowMs);

            int borderDeltaCx = (border8192nd.rx() << CdnUrlSchema.BASE_REGION_SHIFT) + 3;
            int borderDeltaCz = (border8192nd.rz() << CdnUrlSchema.BASE_REGION_SHIFT) + 5;
            short borderDeltaSlot = (short) CdnUrlSchema.localChunkIndex(borderDeltaCx, borderDeltaCz);
            long borderDeltaHash = 0xDEAD_BEEF_1234L;

            // 1. Fill waitingForEngineBases to exact 8,192 capacity (attaching a deferred Delta to border8192nd)
            for (int i = 0; i < 8_192; i++) {
                RegionSpec rs = initial8224.get(i);
                BridgeControlWire.RegionSnap snap = (i == 8_191)
                        ? new BridgeControlWire.RegionSnap(
                                rs.rx(), rs.rz(), rs.baseHash(), new short[]{borderDeltaSlot}, new long[]{borderDeltaHash})
                        : new BridgeControlWire.RegionSnap(rs.rx(), rs.rz(), rs.baseHash(), new short[0], new long[0]);
                stateB.onRegionBaselineBatch(DIM, List.of(snap));
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = stateB.pollNextLive(2048, nowMs);
                    assertNotNull(t);
                    stateB.onBaseFinished(t, false, true, false, nowMs);
                }
            }
            assertEquals(8_192, stateB.waitingForEngineBaseCount());
            assertEquals(0, stateB.overflowBaseCount());
            assertEquals(borderDeltaHash, stateB.deferredDeltaHash(DIM, borderDeltaCx, borderDeltaCz));

            // 2. Now announce & park nearestPreemptor: MUST evict border8192nd into overflowBases while keeping size == 8,192!
            stateB.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    nearestPreemptor.rx(), nearestPreemptor.rz(), nearestPreemptor.baseHash(), new short[0], new long[0])));
            for (int attempt = 0; attempt <= 8; attempt++) {
                nowMs += 2_500L;
                CdnClientSessionState.FetchTask t = stateB.pollNextLive(2048, nowMs);
                assertNotNull(t);
                stateB.onBaseFinished(t, false, true, false, nowMs);
            }

            assertEquals(8_192, stateB.waitingForEngineBaseCount(),
                    "Preempting full waiting table with nearer Base must keep waitingForEngineBases == 8,192");
            assertEquals(8_192, stateB.pendingBaseCount());
            assertEquals(1, stateB.overflowBaseCount(),
                    "Evicted border8192nd Base MUST transfer to overflowBases instead of being dropped!");
            assertEquals(borderDeltaHash, stateB.deferredDeltaHash(DIM, borderDeltaCx, borderDeltaCz),
                    "Evicted border8192nd's dependent Delta MUST stay safely in deferredDeltas (never crowding overflowDeltas)!");

            // Ticking while engine is still NOT ready MUST keep border8192nd in overflowBases (queue == 0)
            nowMs += 15_000L;
            stateB.onTick(0, 0, 2048, false, nowMs);
            assertEquals(8_192, stateB.waitingForEngineBaseCount());
            assertEquals(1, stateB.overflowBaseCount());
            assertEquals(0, stateB.queueSize());

            // 3. Engine becomes ready (sinkReady = true): wake and drain ALL 8,193 Bases + border8192nd's Delta!
            List<String> borderRegionEvents = new ArrayList<>(2);
            int basesApplied = 0;
            int deltasApplied = 0;
            nowMs += 100L;
            stateB.onTick(0, 0, 2048, true, nowMs);
            assertEquals(CdnClientSessionState.MAX_QUEUED_TASKS, stateB.queueSize(),
                    "First batched wake fills queue to 4,096 without bouncing extra waiting Bases into overflowBases");
            assertEquals(8_192 - CdnClientSessionState.MAX_QUEUED_TASKS, stateB.waitingForEngineBaseCount());
            assertEquals(1, stateB.overflowBaseCount());

            int guard = 0;
            while (guard++ < 20_000) {
                CdnClientSessionState.FetchTask t = stateB.pollNextLive(2048, nowMs);
                if (t == null) {
                    stateB.onTick(0, 0, 2048, true, nowMs);
                    t = stateB.pollNextLive(2048, nowMs);
                    if (t == null) {
                        break;
                    }
                }
                if (t.isBase()) {
                    if (t.x() == border8192nd.rx() && t.z() == border8192nd.rz()) {
                        borderRegionEvents.add("EVICTED_BASE");
                    }
                    assertTrue(stateB.tryCommitBaseApplied(t));
                    stateB.onBaseFinished(t, true, false, false, nowMs);
                    basesApplied++;
                } else {
                    if (t.x() == borderDeltaCx && t.z() == borderDeltaCz) {
                        borderRegionEvents.add("EVICTED_DEFERRED_DELTA");
                    }
                    assertTrue(stateB.tryCommitDeltaApplied(t));
                    stateB.onDeltaFinished(t, true, false, false, nowMs);
                    deltasApplied++;
                }
            }

            assertEquals(8_193, basesApplied,
                    "ALL 8,193 in-view Bases (8,192 waiting + 1 evicted into overflowBases) MUST recover and apply!");
            assertEquals(1, deltasApplied);
            assertEquals(List.of("EVICTED_BASE", "EVICTED_DEFERRED_DELTA"), borderRegionEvents,
                    "Evicted region's Base MUST apply strictly before its spilled deferred Delta!");
            assertEquals(nearestPreemptor.baseHash(),
                    syncB.getBaseHash(DIM, nearestPreemptor.rx(), nearestPreemptor.rz()));
            assertEquals(border8192nd.baseHash(),
                    syncB.getBaseHash(DIM, border8192nd.rx(), border8192nd.rz()));
            assertEquals(borderDeltaHash,
                    syncB.getAppliedDeltaHash(DIM, borderDeltaCx, borderDeltaCz));
            assertEquals(0, stateB.waitingForEngineBaseCount());
            assertEquals(0, stateB.overflowCount());
            assertEquals(0, stateB.pendingBaseCount());
        }
    }

    @Test
    void twelveThousandTwoHundredEightyNineBasesWithDependentDeltaRecoverLosslesslyViaBatchedEngineWake(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("batched-12289-bases-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // Build 12,289 distinct in-view 16x16 regions within radiusChunks=1024 ([-56..56]x[-56..56] = 12,769 regions,
        // max Chebyshev chunk distance = 56*16 + 8 = 904 <= 1024 + 80), sorted nearest -> farthest!
        record RegionSpec(int rx, int rz, long distSq, long baseHash) {}
        List<RegionSpec> allRegions = new ArrayList<>(113 * 113);
        long seqHash = 0x6000_0000L;
        for (int rx = -56; rx <= 56; rx++) {
            for (int rz = -56; rz <= 56; rz++) {
                long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                allRegions.add(new RegionSpec(rx, rz, cx * cx + cz * cz, ++seqHash));
            }
        }
        allRegions.sort(java.util.Comparator.comparingLong(RegionSpec::distSq)
                .thenComparingInt(RegionSpec::rx)
                .thenComparingInt(RegionSpec::rz));

        List<RegionSpec> target12289 = allRegions.subList(0, 12_289);
        List<RegionSpec> nearest4097 = target12289.subList(0, 4_097);
        List<RegionSpec> farther8192 = target12289.subList(4_097, 12_289);
        RegionSpec farthestRegion = target12289.get(12_288);

        int depDeltaCx = (farthestRegion.rx() << CdnUrlSchema.BASE_REGION_SHIFT) + 7;
        int depDeltaCz = (farthestRegion.rz() << CdnUrlSchema.BASE_REGION_SHIFT) + 9;
        short depDeltaSlot = (short) CdnUrlSchema.localChunkIndex(depDeltaCx, depDeltaCz);
        long depDeltaHash = 0xCAFE_BABE_9999L;

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-12289.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 200_000L;
            state.onTick(0, 0, 1024, false, nowMs);

            // 1. First park the farther 8,192 Bases into waitingForEngineBases (attaching dependent Delta to farthest!)
            for (int i = 0; i < farther8192.size(); i++) {
                RegionSpec rs = farther8192.get(i);
                BridgeControlWire.RegionSnap snap = (rs == farthestRegion)
                        ? new BridgeControlWire.RegionSnap(
                                rs.rx(), rs.rz(), rs.baseHash(), new short[]{depDeltaSlot}, new long[]{depDeltaHash})
                        : new BridgeControlWire.RegionSnap(
                                rs.rx(), rs.rz(), rs.baseHash(), new short[0], new long[0]);
                state.onRegionBaselineBatch(DIM, List.of(snap));
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = state.pollNextLive(1024, nowMs);
                    assertNotNull(t);
                    state.onBaseFinished(t, false, true, false, nowMs);
                }
            }
            assertEquals(8_192, state.waitingForEngineBaseCount());
            assertEquals(0, state.overflowBaseCount());

            // 2. Now park the nearer 4,097 Bases -> evicts 4,097 farthest Bases into overflowBases:
            //    exact configuration: 8,192 waiting + 4,097 overflow = 12,289 Bases!
            for (RegionSpec rs : nearest4097) {
                state.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rs.rx(), rs.rz(), rs.baseHash(), new short[0], new long[0])));
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = state.pollNextLive(1024, nowMs);
                    assertNotNull(t);
                    state.onBaseFinished(t, false, true, false, nowMs);
                }
            }
            assertEquals(8_192, state.waitingForEngineBaseCount());
            assertEquals(4_097, state.overflowBaseCount());
            assertEquals(0, state.overflowDeltaCount());
            assertEquals(depDeltaHash, state.deferredDeltaHash(DIM, depDeltaCx, depDeltaCz));
            assertEquals(0, state.queueSize());

            // Duplicate same-hash broadcast on the overflowed farthest Base + its Delta while unready MUST stay at queue=0
            state.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    farthestRegion.rx(), farthestRegion.rz(), farthestRegion.baseHash(),
                    new short[]{depDeltaSlot}, new long[]{depDeltaHash})));
            nowMs += 5_000L;
            state.onTick(0, 0, 1024, false, nowMs);
            assertEquals(0, state.queueSize(),
                    "Duplicate broadcast on engine-waiting overflow Base/Delta MUST NOT enqueue while unready!");

            // 3. Engine becomes ready: batched wake MUST NOT overflow overflowBases (4,097 stays 4,097!),
            //    and draining pollNextLive MUST apply ALL 12,289 Bases + dependent Delta in strict Base-before-Delta order!
            nowMs += 100L;
            state.onTick(0, 0, 1024, true, nowMs);
            assertEquals(4_096, state.queueSize());
            assertEquals(4_096, state.waitingForEngineBaseCount(),
                    "Remaining 4,096 waiting Bases must stay in waitingForEngineBases instead of overflowing overflowBases!");
            assertEquals(4_097, state.overflowBaseCount(),
                    "overflowBases must remain 4,097 (never exceeding 8,192 or dropping the 12,289th Base!)");

            List<String> farthestOrder = new ArrayList<>(2);
            int basesApplied = 0;
            int deltasApplied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = state.pollNextLive(1024, nowMs)) != null) {
                if (t.isBase()) {
                    if (t.x() == farthestRegion.rx() && t.z() == farthestRegion.rz()) {
                        farthestOrder.add("FARTHEST_BASE");
                    }
                    assertTrue(state.tryCommitBaseApplied(t));
                    state.onBaseFinished(t, true, false, false, nowMs);
                    basesApplied++;
                } else {
                    int rx = CdnUrlSchema.chunkToBaseCoord(t.x());
                    int rz = CdnUrlSchema.chunkToBaseCoord(t.z());
                    assertNotEquals(0L, sync.getBaseHash(DIM, rx, rz),
                            "Delta MUST NEVER be polled or applied while its region Base is still unapplied (baseHash==0)!");
                    if (t.x() == depDeltaCx && t.z() == depDeltaCz) {
                        assertEquals(farthestRegion.baseHash(), sync.getBaseHash(DIM, rx, rz));
                        farthestOrder.add("FARTHEST_DEPENDENT_DELTA");
                    }
                    assertTrue(state.tryCommitDeltaApplied(t));
                    state.onDeltaFinished(t, true, false, false, nowMs);
                    deltasApplied++;
                }
            }

            assertEquals(12_289, basesApplied,
                    "ALL 12,289 Bases (8,192 waiting + 4,097 overflow) MUST recover and apply with 0 loss!");
            assertEquals(1, deltasApplied);
            assertEquals(List.of("FARTHEST_BASE", "FARTHEST_DEPENDENT_DELTA"), farthestOrder,
                    "Dependent Delta on the 12,289th region MUST apply strictly after its Base!");
            assertEquals(farthestRegion.baseHash(),
                    sync.getBaseHash(DIM, farthestRegion.rx(), farthestRegion.rz()));
            assertEquals(depDeltaHash, sync.getAppliedDeltaHash(DIM, depDeltaCx, depDeltaCz));
            assertEquals(0, state.waitingForEngineCount());
            assertEquals(0, state.overflowCount());
            assertEquals(0, state.pendingBaseCount());
        }
    }

    @Test
    void sixteenThousandThreeHundredEightyFiveWaitingDeltasPreserveOverflowEngineWaitOnDuplicateAnnounceAndRecover(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("overflow-16385-deltas-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // Build 16,385 distinct in-view chunk coordinates within [-65..65]x[-65..65] (131*131 = 17,161 >= 16,385),
        // sorted strictly nearest -> farthest around (0, 0) so the 16,385th spills into overflowDeltas!
        record DeltaSpec(int cx, int cz, long distSq, long hash) {}
        List<DeltaSpec> allDeltas = new ArrayList<>(131 * 131);
        long seqHash = 0x8000_0000L;
        for (int cx = -65; cx <= 65; cx++) {
            for (int cz = -65; cz <= 65; cz++) {
                allDeltas.add(new DeltaSpec(cx, cz, (long) cx * cx + (long) cz * cz, ++seqHash));
            }
        }
        allDeltas.sort(java.util.Comparator.comparingLong(DeltaSpec::distSq)
                .thenComparingInt(DeltaSpec::cx)
                .thenComparingInt(DeltaSpec::cz));

        List<DeltaSpec> target16385 = allDeltas.subList(0, 16_385);
        DeltaSpec spilled16385th = target16385.get(16_384);

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-16385-deltas.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 300_000L;
            state.onTick(0, 0, 512, false, nowMs);

            for (DeltaSpec ds : target16385) {
                state.announceDelta(state.dimEpoch, DIM, ds.cx(), ds.cz(), ds.hash());
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = state.pollNextLive(512, nowMs);
                    assertNotNull(t);
                    state.onDeltaFinished(t, false, true, false, nowMs);
                }
            }

            assertEquals(16_384, state.waitingForEngineDeltaCount(),
                    "First 16,384 deltas must occupy waitingForEngineDeltas");
            assertEquals(1, state.overflowDeltaCount(),
                    "16,385th delta must spill into overflowDeltas with waitingForEngine=true");
            assertEquals(0, state.queueSize());

            // Keep engine NOT ready and re-announce the 16,385th overflowed delta with the SAME coord & hash
            // (both via direct announceDelta and onBeat15sUpdate + onTick(..., sinkReady=false, ...))!
            state.announceDelta(state.dimEpoch, DIM, spilled16385th.cx(), spilled16385th.cz(), spilled16385th.hash());
            assertEquals(0, state.queueSize(),
                    "Same-hash announceDelta on overflowed engine-waiting delta MUST NOT enqueue a new download task!");

            state.onBeat15sUpdate(
                    DIM,
                    List.of(),
                    List.of(new BridgeControlWire.DeltaItem(
                            spilled16385th.cx(), spilled16385th.cz(), spilled16385th.hash())));
            assertEquals(0, state.queueSize());

            nowMs += 10_000L;
            state.onTick(0, 0, 512, false, nowMs);
            assertEquals(0, state.queueSize(),
                    "onTick(..., sinkReady=false, ...) MUST keep waitingForEngine overflow delta out of queue!");
            assertNull(state.pollNextLive(512, nowMs));
            assertEquals(16_384, state.waitingForEngineDeltaCount());
            assertEquals(1, state.overflowDeltaCount());

            // Flip engine ready (sinkReady = true) and drain ALL 16,385 deltas!
            nowMs += 100L;
            state.onTick(0, 0, 512, true, nowMs);
            assertEquals(4_096, state.queueSize());

            int applied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = state.pollNextLive(512, nowMs)) != null) {
                assertFalse(t.isBase());
                assertTrue(state.tryCommitDeltaApplied(t));
                state.onDeltaFinished(t, true, false, false, nowMs);
                applied++;
            }

            assertEquals(16_385, applied,
                    "ALL 16,385 deltas (16,384 waiting + 16,385th overflowed) MUST recover and apply once engine is ready!");
            assertEquals(spilled16385th.hash(),
                    sync.getAppliedDeltaHash(DIM, spilled16385th.cx(), spilled16385th.cz()));
            assertEquals(0, state.waitingForEngineDeltaCount());
            assertEquals(0, state.overflowDeltaCount());
            assertEquals(0, state.queueSize());
        }
    }

    @Test
    void twelveThousandTwoHundredEightyNineBasesAllRemaining4096WaitersReplacedWhileQueueFullRecoverZeroLoss(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("replace-4096-waiters-24k-ov-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        record RegionSpec(int rx, int rz, long distSq, long v1Hash, long v2Hash) {}
        List<RegionSpec> allRegions = new ArrayList<>(113 * 113);
        long seqHash = 0x1000_0000L;
        for (int rx = -56; rx <= 56; rx++) {
            for (int rz = -56; rz <= 56; rz++) {
                long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long h1 = ++seqHash;
                long h2 = h1 + 0x4000_0000L;
                allRegions.add(new RegionSpec(rx, rz, cx * cx + cz * cz, h1, h2));
            }
        }
        allRegions.sort(java.util.Comparator.comparingLong(RegionSpec::distSq)
                .thenComparingInt(RegionSpec::rx)
                .thenComparingInt(RegionSpec::rz));

        List<RegionSpec> target12289 = allRegions.subList(0, 12_289);
        List<RegionSpec> mid4096Waiters = target12289.subList(4_096, 8_192);

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-12289-replace.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 100_000L;
            state.onTick(0, 0, 1024, false, nowMs);

            // Park 12,289 Bases ordered nearest -> farthest: 8,192 in waitingForEngineBases + 4,097 in overflowBases
            for (RegionSpec rs : target12289) {
                state.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rs.rx(), rs.rz(), rs.v1Hash(), new short[0], new long[0])));
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = state.pollNextLive(1024, nowMs);
                    assertNotNull(t);
                    state.onBaseFinished(t, false, true, false, nowMs);
                }
            }
            assertEquals(8_192, state.waitingForEngineBaseCount());
            assertEquals(4_097, state.overflowBaseCount());

            // First batched wake fills queue to 4,096 (nearest 0..4095); 4,096..8,191 remain in waitingForEngineBases!
            nowMs += 100L;
            state.onTick(0, 0, 1024, true, nowMs);
            assertEquals(4_096, state.queueSize());
            assertEquals(4_096, state.waitingForEngineBaseCount());
            assertEquals(4_097, state.overflowBaseCount());

            // Now ALL 4,096 remaining waiters receive brand-new v2Hash while queue is STILL full at 4,096!
            // They spill into overflowBases (4,097 + 4,096 = 8,193 <= MAX_OVERFLOW_BASES 24,576) -> ZERO loss!
            List<BridgeControlWire.RegionSnap> replaceSnaps = new ArrayList<>(4_096);
            for (RegionSpec rs : mid4096Waiters) {
                replaceSnaps.add(new BridgeControlWire.RegionSnap(
                        rs.rx(), rs.rz(), rs.v2Hash(), new short[0], new long[0]));
            }
            state.onRegionBaselineBatch(DIM, replaceSnaps);
            assertEquals(0, state.waitingForEngineBaseCount());
            assertEquals(8_193, state.overflowBaseCount(),
                    "All 4,097 original overflow Bases + 4,096 hash-updated waiters (=8,193) MUST fit in overflowBases!");

            int basesApplied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = state.pollNextLive(1024, nowMs)) != null) {
                assertTrue(t.isBase());
                assertTrue(state.tryCommitBaseApplied(t));
                state.onBaseFinished(t, true, false, false, nowMs);
                basesApplied++;
            }
            assertEquals(12_289, basesApplied, "ALL 12,289 Bases MUST apply with 0 loss!");
            for (int i = 0; i < 12_289; i++) {
                RegionSpec rs = target12289.get(i);
                long expected = (i >= 4_096 && i < 8_192) ? rs.v2Hash() : rs.v1Hash();
                assertEquals(expected, sync.getBaseHash(DIM, rs.rx(), rs.rz()));
            }
        }
    }

    @Test
    void fourThousandNinetySevenOverflowBasesWithFourDependentDeltasEach16388TotalApplyLosslesslyAfterBases(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("overflow-4097x4-16388-deltas-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // 4,096 nearest Bases fill queue + 4,097 farther Bases spill to overflowBases, each carrying 4 dependent Deltas
        // (= 16,388 dependent Deltas > MAX_OVERFLOW_DELTAS 16,384!)
        record RegionSpec(int rx, int rz, long distSq, long baseHash) {}
        List<RegionSpec> allRegions = new ArrayList<>(95 * 95);
        long seqHash = 0x2000_0000L;
        for (int rx = -47; rx <= 47; rx++) {
            for (int rz = -47; rz <= 47; rz++) {
                long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                allRegions.add(new RegionSpec(rx, rz, cx * cx + cz * cz, ++seqHash));
            }
        }
        allRegions.sort(java.util.Comparator.comparingLong(RegionSpec::distSq)
                .thenComparingInt(RegionSpec::rx)
                .thenComparingInt(RegionSpec::rz));

        List<RegionSpec> nearest4096 = allRegions.subList(0, 4_096);
        List<RegionSpec> overflow4097 = allRegions.subList(4_096, 8_193);
        short[] fourSlots = {0, 1, 2, 3};

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-16388-dep-deltas.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 200_000L;
            state.onTick(0, 0, 1024, true, nowMs);

            List<BridgeControlWire.RegionSnap> nearSnaps = new ArrayList<>(4_096);
            for (RegionSpec rs : nearest4096) {
                nearSnaps.add(new BridgeControlWire.RegionSnap(
                        rs.rx(), rs.rz(), rs.baseHash(), new short[0], new long[0]));
            }
            state.onRegionBaselineBatch(DIM, nearSnaps);
            assertEquals(4_096, state.queueSize());

            long deltaHashSeq = 0x7000_0000L;
            List<BridgeControlWire.RegionSnap> ovSnaps = new ArrayList<>(4_097);
            for (RegionSpec rs : overflow4097) {
                long[] dHashes = {++deltaHashSeq, ++deltaHashSeq, ++deltaHashSeq, ++deltaHashSeq};
                ovSnaps.add(new BridgeControlWire.RegionSnap(
                        rs.rx(), rs.rz(), rs.baseHash(), fourSlots, dHashes));
            }
            state.onRegionBaselineBatch(DIM, ovSnaps);

            assertEquals(4_097, state.overflowBaseCount());
            assertEquals(0, state.overflowDeltaCount(),
                    "Dependent Deltas of overflowBases MUST stay in deferredDeltas, NEVER crowding overflowDeltas!");
            assertEquals(16_388, state.deferredDeltaTotalCount(),
                    "All 4,097 * 4 = 16,388 dependent Deltas (>16,384) MUST be retained losslessly in deferredDeltas!");

            int basesApplied = 0;
            int deltasApplied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = state.pollNextLive(1024, nowMs)) != null) {
                if (t.isBase()) {
                    assertTrue(state.tryCommitBaseApplied(t));
                    state.onBaseFinished(t, true, false, false, nowMs);
                    basesApplied++;
                } else {
                    int rx = CdnUrlSchema.chunkToBaseCoord(t.x());
                    int rz = CdnUrlSchema.chunkToBaseCoord(t.z());
                    assertNotEquals(0L, sync.getBaseHash(DIM, rx, rz),
                            "Dependent Delta MUST apply strictly AFTER its overflowed Base!");
                    assertTrue(state.tryCommitDeltaApplied(t));
                    state.onDeltaFinished(t, true, false, false, nowMs);
                    deltasApplied++;
                }
            }

            assertEquals(8_193, basesApplied);
            assertEquals(16_388, deltasApplied,
                    "ALL 16,388 dependent Deltas MUST apply losslessly after their respective Bases!");
            assertEquals(0, state.deferredDeltaTotalCount());
            assertEquals(0, state.overflowCount());
        }
    }

    @Test
    void sameHashForcedBaseReplayFailureAndBaseTargetPruningNeverLiftBaseBeforeDeltaBarrier(@TempDir Path dir) {
        CdnIdentity id = sampleId("replay-barrier-and-prune-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-replay-barrier.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 400_000L;
            state.onTick(0, 0, 1024, true, nowMs);

            // Part A: Local syncState ALREADY has baseA + an old applied delta at (2, 3)
            long baseAHash = 0xAAAA_1111L;
            sync.markBaseApplied(DIM, 0, 0, baseAHash);
            sync.markDeltaApplied(DIM, 2, 3, 0xDDDD_0001L);

            // Server sends RegionSnap(0, 0, baseAHash, empty deltas) -> forces same-hash Base A replay to wipe (2, 3)!
            state.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseAHash, new short[0], new long[0])));
            assertEquals(1, state.pendingBaseCount());

            // Simulate permanent HTTP 404 failure on that forced Base A replay!
            CdnClientSessionState.FetchTask replayTask = state.pollNextLive(1024, nowMs);
            assertNotNull(replayTask);
            assertTrue(replayTask.isBase());
            state.onBaseFinished(replayTask, false, false, false, nowMs);
            assertEquals(0, state.pendingBaseCount());

            // Even though sync.getBaseHash(DIM, 0, 0) == baseAHash, pendingBaseReplayRegions MUST block any new Delta
            // from applying onto the dirty/unwiped region state!
            state.onBeat15sUpdate(
                    DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(2, 4, 0xDDDD_0002L)));
            assertEquals(0, state.queueSize(),
                    "pendingBaseReplayRegions barrier MUST block Deltas after failed same-hash Base replay!");
            assertNull(state.pollNextLive(1024, nowMs));

            // Re-announcing RegionSnap(0, 0, baseAHash, [2,4]) retries Base A replay; once Base A commits, (2,4) runs!
            short idx24 = (short) CdnUrlSchema.localChunkIndex(2, 4);
            state.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseAHash, new short[]{idx24}, new long[]{0xDDDD_0002L})));
            CdnClientSessionState.FetchTask retryReplay = state.pollNextLive(1024, nowMs);
            assertNotNull(retryReplay);
            assertTrue(retryReplay.isBase());
            assertTrue(state.tryCommitBaseApplied(retryReplay));
            state.onBaseFinished(retryReplay, true, false, false, nowMs);
            assertEquals(0L, sync.getAppliedDeltaHash(DIM, 2, 3), "Replayed Base A wiped old delta (2,3)");

            CdnClientSessionState.FetchTask unblockedDelta = state.pollNextLive(1024, nowMs);
            assertNotNull(unblockedDelta);
            assertFalse(unblockedDelta.isBase());
            assertTrue(state.tryCommitDeltaApplied(unblockedDelta));
            state.onDeltaFinished(unblockedDelta, true, false, false, nowMs);
            assertEquals(0xDDDD_0002L, sync.getAppliedDeltaHash(DIM, 2, 4));

            // Part B: Failed/dropped unapplied Base at (5, 5) MUST NOT have its latestBaseTargets barrier pruned
            //         even when >32,768 other applied Base regions trigger pruneLatestBaseTargetsIfOversizedLocked!
            state.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(5, 5, 0xBBBB_5555L, new short[0], new long[0])));
            CdnClientSessionState.FetchTask base55 = state.pollNextLive(1024, nowMs);
            assertNotNull(base55);
            state.onBaseFinished(base55, false, false, false, nowMs); // permanent 404 drop -> baseHash stays 0L!

            List<BridgeControlWire.RegionSnap> manyApplied = new ArrayList<>(1024);
            for (int i = 0; i < 50_000; i++) {
                int rx = 200 + (i % 250);
                int rz = 200 + (i / 250);
                long h = 0x3000_0000L + i + 1L;
                sync.markBaseApplied(DIM, rx, rz, h);
                manyApplied.add(new BridgeControlWire.RegionSnap(rx, rz, h, new short[0], new long[0]));
                if (manyApplied.size() == 1024) {
                    state.onRegionBaselineBatch(DIM, manyApplied);
                    manyApplied.clear();
                }
            }
            if (!manyApplied.isEmpty()) {
                state.onRegionBaselineBatch(DIM, manyApplied);
            }

            // Announce Delta inside (5, 5) ((5<<4)+1 = 81, 81): barrier MUST still hold because (5,5) is unapplied!
            state.onBeat15sUpdate(
                    DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(81, 81, 0xEEEE_8181L)));
            assertEquals(0, state.queueSize(),
                    "latestBaseTargets pruning MUST NEVER delete an unapplied Base target barrier!");
            assertNull(state.pollNextLive(1024, nowMs));
        }
    }

    @Test
    void fullQueueAllowsMovedPlayerNearestWaiterToPreemptFarthestQueueTailIntoOverflowWithoutLoss(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("waiter-preempts-full-queue-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-waiter-preempt.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 600_000L;
            state.onTick(0, 0, 1024, false, nowMs);

            // Park Base at region (30, 0) (chunk center 488, 8) into waitingForEngineBases while at (0, 0)
            long waiterBaseHash = 0xABCD_3000L;
            state.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(30, 0, waiterBaseHash, new short[0], new long[0])));
            for (int attempt = 0; attempt <= 8; attempt++) {
                nowMs += 2_500L;
                CdnClientSessionState.FetchTask t = state.pollNextLive(1024, nowMs);
                assertNotNull(t);
                state.onBaseFinished(t, false, true, false, nowMs);
            }
            assertEquals(1, state.waitingForEngineBaseCount());

            // Fill all 4,096 queue slots with Bases near (0, 0) (rx = -32..31, rz = -32..31 -> 64x64 = 4,096, excluding 30,0)
            List<BridgeControlWire.RegionSnap> fill4096 = new ArrayList<>(4_096);
            long hSeq = 0x4000_0000L;
            for (int rx = -32; rx < 32; rx++) {
                for (int rz = -32; rz < 32; rz++) {
                    int useRx = (rx == 30 && rz == 0) ? 32 : rx;
                    fill4096.add(new BridgeControlWire.RegionSnap(useRx, rz, ++hSeq, new short[0], new long[0]));
                }
            }
            state.onRegionBaselineBatch(DIM, fill4096);
            assertEquals(4_096, state.queueSize());
            assertEquals(0, state.overflowBaseCount());

            // Player flies directly to region (30, 0) (chunk 488, 8) as engine becomes ready!
            // Waiter (30, 0) now has distSq == 0 and MUST preempt the farthest queue tail into overflowBases!
            nowMs += 100L;
            state.onTick(488, 8, 1024, true, nowMs);
            assertEquals(0, state.waitingForEngineBaseCount(),
                    "Newly-nearest waiter (30,0) MUST preempt full queue instead of starving behind 4,096 farther tasks!");
            assertEquals(4_096, state.queueSize());
            assertEquals(1, state.overflowBaseCount(),
                    "Preempted farthest queue tail MUST spill losslessly into overflowBases!");

            CdnClientSessionState.FetchTask firstPolled = state.pollNextLive(1024, nowMs);
            assertNotNull(firstPolled);
            assertTrue(firstPolled.isBase());
            assertEquals(30, firstPolled.x());
            assertEquals(0, firstPolled.z());
            assertTrue(state.tryCommitBaseApplied(firstPolled));
            state.onBaseFinished(firstPolled, true, false, false, nowMs);

            int totalApplied = 1;
            CdnClientSessionState.FetchTask t;
            while ((t = state.pollNextLive(1024, nowMs)) != null) {
                assertTrue(state.tryCommitBaseApplied(t));
                state.onBaseFinished(t, true, false, false, nowMs);
                totalApplied++;
            }
            assertEquals(4_097, totalApplied, "Preempting waiter + all 4,096 queued/overflowed Bases MUST apply!");
        }
    }

    @Test
    void engineReadyFlickerFalseTrueFalseAndRevokedAbsorbingBaseKeepWaitingDeltasParkedWithoutNewDownloads(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("flicker-and-revoked-base-absorb-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // Part A: 16,384 waiting deltas + 16,385th overflow delta across false -> true -> false engine flicker!
        record DeltaSpec(int cx, int cz, long distSq, long hash) {}
        List<DeltaSpec> allDeltas = new ArrayList<>(131 * 131);
        long seqHash = 0x9000_0000L;
        for (int cx = -65; cx <= 65; cx++) {
            for (int cz = -65; cz <= 65; cz++) {
                allDeltas.add(new DeltaSpec(cx, cz, (long) cx * cx + (long) cz * cz, ++seqHash));
            }
        }
        allDeltas.sort(java.util.Comparator.comparingLong(DeltaSpec::distSq)
                .thenComparingInt(DeltaSpec::cx)
                .thenComparingInt(DeltaSpec::cz));
        List<DeltaSpec> target16385 = allDeltas.subList(0, 16_385);
        DeltaSpec spilled16385th = target16385.get(16_384);

        try (V22ClientSyncState syncA = new V22ClientSyncState(dir.resolve("sync-flicker.bin"), 0L)) {
            CdnClientSessionState stateA = new CdnClientSessionState(boot, syncA, 1);
            long nowMs = 800_000L;
            stateA.onTick(0, 0, 512, false, nowMs);

            for (DeltaSpec ds : target16385) {
                stateA.announceDelta(stateA.dimEpoch, DIM, ds.cx(), ds.cz(), ds.hash());
                for (int attempt = 0; attempt <= 8; attempt++) {
                    nowMs += 2_500L;
                    CdnClientSessionState.FetchTask t = stateA.pollNextLive(512, nowMs);
                    assertNotNull(t);
                    stateA.onDeltaFinished(t, false, true, false, nowMs);
                }
            }
            assertEquals(16_384, stateA.waitingForEngineDeltaCount());
            assertEquals(1, stateA.overflowDeltaCount());

            // 1. Flicker false -> true: wakes nearest 4,096 into queue; 12,288 stay in waiting & 16,385th stays in overflow!
            nowMs += 50L;
            stateA.onTick(0, 0, 512, true, nowMs);
            assertEquals(4_096, stateA.queueSize());
            assertEquals(12_288, stateA.waitingForEngineDeltaCount());
            assertEquals(1, stateA.overflowDeltaCount());

            // 2. Flicker back true -> false BEFORE 16,385th is scheduled, and drain the 4,096 queued tasks as sinkNotReady!
            nowMs += 50L;
            stateA.onTick(0, 0, 512, false, nowMs);
            for (int i = 0; i < 4_096; i++) {
                CdnClientSessionState.FetchTask qt = stateA.pollNextLive(512, nowMs);
                assertNotNull(qt);
                for (int attempt = 0; attempt <= 8; attempt++) {
                    if (attempt > 0) {
                        nowMs += 2_500L;
                        qt = stateA.pollNextLive(512, nowMs);
                        assertNotNull(qt);
                    }
                    stateA.onDeltaFinished(qt, false, true, false, nowMs);
                }
            }
            assertEquals(0, stateA.queueSize());
            assertEquals(16_384, stateA.waitingForEngineDeltaCount());
            assertEquals(1, stateA.overflowDeltaCount());

            // Duplicate same-hash broadcast + onTick(..., false, ...) on 16,385th MUST STILL create 0 tasks!
            stateA.announceDelta(stateA.dimEpoch, DIM, spilled16385th.cx(), spilled16385th.cz(), spilled16385th.hash());
            nowMs += 5_000L;
            stateA.onTick(0, 0, 512, false, nowMs);
            assertEquals(0, stateA.queueSize(),
                    "Unscheduled overflowDelta MUST retain waitingForEngine=true across false->true->false flicker!");
            assertNull(stateA.pollNextLive(512, nowMs));

            // 3. Final false -> true: all 16,385 deltas wake and apply!
            nowMs += 100L;
            stateA.onTick(0, 0, 512, true, nowMs);
            int applied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = stateA.pollNextLive(512, nowMs)) != null) {
                assertTrue(stateA.tryCommitDeltaApplied(t));
                stateA.onDeltaFinished(t, true, false, false, nowMs);
                applied++;
            }
            assertEquals(16_385, applied);
        }

        // Part B: waitingForEngineDelta absorbed into deferredDeltas by Base B (on region with Base A applied),
        //         then Base B is revoked back to Base A while sinkReady == false -> 0 new queue tasks!
        try (V22ClientSyncState syncB = new V22ClientSyncState(dir.resolve("sync-absorb-revoke.bin"), 0L)) {
            CdnClientSessionState stateB = new CdnClientSessionState(boot, syncB, 1);
            long nowMs = 900_000L;
            long baseA = 0xAAAA_0001L;
            long baseB = 0xBBBB_0002L;
            long deltaHash = 0xDDDD_0033L;
            short slot33 = (short) CdnUrlSchema.localChunkIndex(3, 3);
            syncB.markBaseApplied(DIM, 0, 0, baseA);

            stateB.onTick(0, 0, 256, false, nowMs);
            stateB.announceDelta(stateB.dimEpoch, DIM, 3, 3, deltaHash);
            for (int attempt = 0; attempt <= 8; attempt++) {
                nowMs += 2_500L;
                CdnClientSessionState.FetchTask t = stateB.pollNextLive(256, nowMs);
                assertNotNull(t);
                stateB.onDeltaFinished(t, false, true, false, nowMs);
            }
            assertEquals(1, stateB.waitingForEngineDeltaCount());
            assertEquals(0, stateB.queueSize());

            // Base B arrives -> absorbs parked delta (3,3) into deferredDeltas (preserving waitingForEngine=true!)
            stateB.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseB, new short[]{slot33}, new long[]{deltaHash})));
            assertEquals(0, stateB.waitingForEngineDeltaCount());
            assertEquals(deltaHash, stateB.deferredDeltaHash(DIM, 3, 3));
            assertEquals(1, stateB.queueSize()); // Base B in queue

            // Server reverts region (0, 0) back to already-applied Base A while sinkReady == false!
            // Base B is cancelled, and released delta (3,3) MUST return to waitingForEngineDeltas with queue == 0!
            stateB.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseA, new short[]{slot33}, new long[]{deltaHash})));
            nowMs += 5_000L;
            stateB.onTick(0, 0, 256, false, nowMs);
            assertEquals(0, stateB.queueSize(),
                    "Released DeferredDelta with waitingForEngine=true MUST return to waitingForEngineDeltas when sinkReady==false!");
            assertEquals(1, stateB.waitingForEngineDeltaCount());
            assertNull(stateB.pollNextLive(256, nowMs));

            // Once engine aligns, delta (3,3) wakes and applies cleanly onto Base A!
            nowMs += 100L;
            stateB.onTick(0, 0, 256, true, nowMs);
            CdnClientSessionState.FetchTask woken = stateB.pollNextLive(256, nowMs);
            assertNotNull(woken);
            assertFalse(woken.isBase());
            assertTrue(stateB.tryCommitDeltaApplied(woken));
            stateB.onDeltaFinished(woken, true, false, false, nowMs);
            assertEquals(deltaHash, syncB.getAppliedDeltaHash(DIM, 3, 3));
        }
    }

    @Test
    void batchBaseRevertReleases16388DeferredDeltasIntoOverflowDeltasWithZeroLossAndCrossTypePreemptionRespectsFullOverflow(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("revert-16388-and-cross-preempt-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        record RegionSpec(int rx, int rz, long distSq, long baseA, long baseB) {}
        List<RegionSpec> allRegions = new ArrayList<>(95 * 95);
        long seqHash = 0x1100_0000L;
        for (int rx = -47; rx <= 47; rx++) {
            for (int rz = -47; rz <= 47; rz++) {
                long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long a = ++seqHash;
                long b = a + 0x4000_0000L;
                allRegions.add(new RegionSpec(rx, rz, cx * cx + cz * cz, a, b));
            }
        }
        allRegions.sort(java.util.Comparator.comparingLong(RegionSpec::distSq)
                .thenComparingInt(RegionSpec::rx)
                .thenComparingInt(RegionSpec::rz));

        // Part A ([P1 #1]): 4,097 Bases revert B -> already-applied A while queue is full of 4,096 nearer Deltas,
        // releasing 4,097 * 4 = 16,388 dependent Deltas (> old 16,384 cap!) into overflowDeltas with ZERO loss!
        List<RegionSpec> far4097 = new ArrayList<>(4_097);
        long baseSeq = 0x1100_0000L;
        outerFar:
        for (int rx = 10; rx < 80; rx++) {
            for (int rz = 10; rz < 80; rz++) {
                long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                long a = ++baseSeq;
                far4097.add(new RegionSpec(rx, rz, cx * cx + cz * cz, a, a + 0x4000_0000L));
                if (far4097.size() == 4_097) {
                    break outerFar;
                }
            }
        }
        short[] fourSlots = {0, 1, 2, 3};

        try (V22ClientSyncState sync = new V22ClientSyncState(dir.resolve("sync-revert-16388.bin"), 0L)) {
            CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
            long nowMs = 100_000L;
            state.onTick(0, 0, 2048, true, nowMs);

            for (RegionSpec rs : far4097) {
                sync.markBaseApplied(DIM, rs.rx(), rs.rz(), rs.baseA());
            }

            // Fill all 4,096 queue slots with near Deltas at [-32..31, -32..31] (distSq <= 2,048 << far4097 >= 51,200)
            long nearDeltaSeq = 0x2200_0000L;
            for (int i = 0; i < 4_096; i++) {
                state.announceDelta(state.dimEpoch, DIM, (i % 64) - 32, (i / 64) - 32, ++nearDeltaSeq);
            }
            assertEquals(4_096, state.queueSize());

            long dSeq = 0x5500_0000L;
            List<BridgeControlWire.RegionSnap> baseBSnaps = new ArrayList<>(4_097);
            List<BridgeControlWire.RegionSnap> revertASnaps = new ArrayList<>(4_097);
            for (RegionSpec rs : far4097) {
                long[] dHashes = {++dSeq, ++dSeq, ++dSeq, ++dSeq};
                baseBSnaps.add(new BridgeControlWire.RegionSnap(rs.rx(), rs.rz(), rs.baseB(), fourSlots, dHashes));
                revertASnaps.add(new BridgeControlWire.RegionSnap(rs.rx(), rs.rz(), rs.baseA(), fourSlots, dHashes));
            }
            state.onRegionBaselineBatch(DIM, baseBSnaps);
            assertEquals(4_097, state.overflowBaseCount());
            assertEquals(16_388, state.deferredDeltaTotalCount());

            // Batch revert all 4,097 regions back to already-applied Base A while queue is STILL full at 4,096!
            state.onRegionBaselineBatch(DIM, revertASnaps);
            assertEquals(0, state.overflowBaseCount());
            assertEquals(0, state.deferredDeltaTotalCount());
            assertEquals(16_388, state.overflowDeltaCount(),
                    "All 16,388 released Deltas MUST fit in overflowDeltas (MAX_OVERFLOW_DELTAS = 65,536) with 0 loss!");

            int deltasApplied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = state.pollNextLive(2048, nowMs)) != null) {
                assertFalse(t.isBase());
                assertTrue(state.tryCommitDeltaApplied(t));
                state.onDeltaFinished(t, true, false, false, nowMs);
                deltasApplied++;
            }
            assertEquals(4_096 + 16_388, deltasApplied,
                    "All 4,096 near Deltas + all 16,388 released Deltas MUST apply with 0 Base re-downloads!");
        }

        // Part B ([P1 #2]): Cross-type preemption in refillOverflowLocked MUST NOT evict into an already-full overflow table!
        try (V22ClientSyncState syncCross = new V22ClientSyncState(dir.resolve("sync-cross-preempt.bin"), 0L)) {
            CdnClientSessionState stateCross = new CdnClientSessionState(boot, syncCross, 1);
            long nowMs = 200_000L;
            stateCross.onTick(0, 0, 2048, true, nowMs);

            // Fill queue (4,096 Deltas) + overflowDeltas (65,536 Deltas == MAX_OVERFLOW_DELTAS) across x=-135..136, z=-135..120
            int totalDeltas = CdnClientSessionState.MAX_QUEUED_TASKS + CdnClientSessionState.MAX_OVERFLOW_DELTAS;
            long hGen = 0x6000_0000L;
            int count = 0;
            outer:
            for (int r = 0; r <= 300; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                        stateCross.announceDelta(stateCross.dimEpoch, DIM, dx, dz, ++hGen);
                        if (++count == totalDeltas) {
                            break outer;
                        }
                    }
                }
            }
            assertEquals(4_096, stateCross.queueSize());
            assertEquals(65_536, stateCross.overflowDeltaCount());

            // Add 1 far Base at region (60, 0) (chunk center 968, 8) -> lands in overflowBases
            long farBaseHash = 0xBBBB_6000L;
            stateCross.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(60, 0, farBaseHash, new short[0], new long[0])));
            assertEquals(1, stateCross.overflowBaseCount());
            assertEquals(65_536, stateCross.overflowDeltaCount());

            // Player teleports to (968, 8) so overflowBase (60, 0) has distSq == 0 while queue tail is a Delta AND
            // overflowDeltas is ALREADY full at 65,536 -> MUST NOT preempt and drop a Delta!
            nowMs += 100L;
            stateCross.onTick(968, 8, 2048, true, nowMs);
            assertEquals(1, stateCross.overflowBaseCount(),
                    "overflowBase MUST wait in overflowBases instead of evicting a Delta into full overflowDeltas!");
            assertEquals(65_536, stateCross.overflowDeltaCount());

            // Polling 1 task frees 1 queue slot -> next poll promotes overflowBase (60, 0) with 0 Delta loss!
            CdnClientSessionState.FetchTask first = stateCross.pollNextLive(2048, nowMs);
            assertNotNull(first);
            assertFalse(first.isBase());
            assertTrue(stateCross.tryCommitDeltaApplied(first));
            stateCross.onDeltaFinished(first, true, false, false, nowMs);

            stateCross.onTick(968, 8, 2048, true, nowMs);
            assertEquals(0, stateCross.overflowBaseCount(),
                    "Once 1 slot freed, near overflowBase promotes cleanly into queue!");
            assertEquals(65_536, stateCross.overflowDeltaCount(),
                    "All 65,536 overflow Deltas remain 100% intact!");
        }
    }

    @Test
    void zeroHashBaseRevocationAndDimensionSwitchForcedReplayAndInFlightAbaDeltaNeverDeadlockSkipOrDrop(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("zero-hash-dim-replay-aba-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);
        String netherDim = CdnLodFetcher.encodeClientDimension("minecraft:the_nether");

        // Part A ([P1 #3]): targetBaseHash == 0L MUST unconditionally clear pendingBaseReplayRegions AND invalidate syncState
        // even if an old Base was handed to sink!
        try (V22ClientSyncState syncA = new V22ClientSyncState(dir.resolve("sync-zero-hash.bin"), 0L)) {
            CdnClientSessionState stateA = new CdnClientSessionState(boot, syncA, 1);
            long nowMs = 300_000L;
            stateA.onTick(0, 0, 256, true, nowMs);

            syncA.markBaseApplied(DIM, 0, 0, 0xAAAA_0001L);
            syncA.markDeltaApplied(DIM, 1, 1, 0xDDDD_0001L);

            // Force replay on (0,0) and hand Base B to sink
            stateA.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0xBBBB_0002L, new short[0], new long[0])));
            CdnClientSessionState.FetchTask taskB = stateA.pollNextLive(256, nowMs);
            assertNotNull(taskB);
            assertTrue(stateA.tryMarkHandedToSink(taskB));

            // Authoritative RegionSnap declares targetBaseHash == 0L with Delta (1, 1) (same old hash!) + Delta (2, 2)!
            short idx11 = (short) CdnUrlSchema.localChunkIndex(1, 1);
            short idx22 = (short) CdnUrlSchema.localChunkIndex(2, 2);
            stateA.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, 0L, new short[]{idx11, idx22}, new long[]{0xDDDD_0001L, 0xDDDD_0002L})));

            assertEquals(0L, syncA.getBaseHash(DIM, 0, 0),
                    "targetBaseHash == 0L MUST invalidate syncState baseHash64!");
            assertEquals(0L, syncA.getAppliedDeltaHash(DIM, 1, 1),
                    "targetBaseHash == 0L MUST clear stale appliedDeltas so (1,1) is re-fetched cleanly!");
            assertFalse(stateA.tryCommitBaseApplied(taskB));
            stateA.onBaseFinished(taskB, false, false, false, nowMs);

            // Both (1,1) and (2,2) plus subsequent Beat15sUpdate (3,3) MUST flow without pendingBaseReplayRegions deadlock!
            stateA.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(3, 3, 0xDDDD_0003L)));
            int applied = 0;
            int cleared = 0;
            CdnClientSessionState.FetchTask dt;
            while ((dt = stateA.pollNextLive(256, nowMs)) != null) {
                assertFalse(dt.isBase());
                if (dt.isClearColumn()) {
                    assertTrue(stateA.tryCommitDeltaCleared(dt));
                    stateA.onDeltaFinished(dt, true, false, false, nowMs);
                    cleared++;
                } else {
                    assertTrue(stateA.tryCommitDeltaApplied(dt));
                    stateA.onDeltaFinished(dt, true, false, false, nowMs);
                    applied++;
                }
            }
            assertEquals(3, applied, "All 3 Deltas after targetBaseHash==0L revocation MUST apply without deadlock!");
            assertEquals(253, cleared, "All 253 absent old-Base columns MUST clear to air via 0-HTTP clearColumn!");
        }

        // Part B ([P1 #4]): Forced same-hash Base replay (onRegionSnap & onBaseMerge) invalidates syncState immediately,
        // so switching Overworld -> Nether -> Overworld NEVER lifts the Base-before-Delta repair barrier!
        try (V22ClientSyncState syncB = new V22ClientSyncState(dir.resolve("sync-dim-replay.bin"), 0L)) {
            CdnClientSessionState stateB = new CdnClientSessionState(boot, syncB, 1);
            long nowMs = 400_000L;
            stateB.onTick(0, 0, 256, true, nowMs);

            long baseA = 0xAAAA_7777L;
            syncB.markBaseApplied(DIM, 0, 0, baseA);
            syncB.markDeltaApplied(DIM, 2, 3, 0xDDDD_0203L); // region (0, 0): revoked delta in snap
            syncB.markBaseApplied(DIM, 1, 0, baseA);
            syncB.markDeltaApplied(DIM, 16, 0, 0xDDDD_1600L); // region (1, 0): ghost delta in BaseMergeItem

            // Trigger forced replay in (0, 0) via RegionSnap and in (1, 0) via BaseMergeItem
            stateB.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseA, new short[0], new long[0])));
            stateB.onBeat15sUpdate(DIM, List.of(
                    new BridgeControlWire.BaseMergeItem(1, 0, 0xBBBB_8888L, baseA, new short[]{0}, new long[]{0xEEEE_9999L})),
                    List.of());

            assertEquals(0L, syncB.getBaseHash(DIM, 0, 0),
                    "Forced RegionSnap replay MUST immediately invalidate syncState baseHash64!");
            assertEquals(0L, syncB.getBaseHash(DIM, 1, 0),
                    "Same-hash NEEDS_BASE_FETCH BaseMergeItem MUST immediately invalidate syncState baseHash64!");

            // Switch Overworld -> Nether -> Overworld BEFORE either Base replay finishes!
            stateB.resetDimension(2, netherDim);
            stateB.resetDimension(3, DIM);
            stateB.onTick(0, 0, 256, true, nowMs);

            // Return to Overworld: server sends RegionSnap(baseA, [new deltas]) for both (0,0) and (1,0)!
            short slot44 = (short) CdnUrlSchema.localChunkIndex(4, 4);
            short slot17 = (short) CdnUrlSchema.localChunkIndex(17, 1);
            stateB.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseA, new short[]{slot44}, new long[]{0xDDDD_0404L}),
                    new BridgeControlWire.RegionSnap(1, 0, baseA, new short[]{slot17}, new long[]{0xDDDD_1701L})));

            assertEquals(2, stateB.pendingBaseCount(),
                    "Both regions MUST re-fetch Base A after returning from Nether instead of skipping repair!");
            assertEquals(0xDDDD_0404L, stateB.deferredDeltaHash(DIM, 4, 4));
            assertEquals(0xDDDD_1701L, stateB.deferredDeltaHash(DIM, 17, 1));
        }

        // Part C ([P1 #5]): Base A -> B -> A while Delta D1 is in-flight MUST NOT swallow D1 on DROPPED_STALE,
        // AND MUST NOT double-download D1 if inFlight actually commits APPLIED!
        try (V22ClientSyncState syncC = new V22ClientSyncState(dir.resolve("sync-aba-inflight.bin"), 0L)) {
            CdnClientSessionState stateC = new CdnClientSessionState(boot, syncC, 1);
            long nowMs = 500_000L;
            stateC.onTick(0, 0, 256, true, nowMs);

            long baseA = 0xAAAA_3333L;
            long baseB = 0xBBBB_4444L;
            long dHash1 = 0xDDDD_2222L;
            long dHash2 = 0xDDDD_3333L;
            short slot22 = (short) CdnUrlSchema.localChunkIndex(2, 2);
            short slot33 = (short) CdnUrlSchema.localChunkIndex(3, 3);
            syncC.markBaseApplied(DIM, 0, 0, baseA);

            // Poll (2,2) and (3,3) into inFlightTasks
            stateC.announceDelta(stateC.dimEpoch, DIM, 2, 2, dHash1);
            stateC.announceDelta(stateC.dimEpoch, DIM, 3, 3, dHash2);
            CdnClientSessionState.FetchTask inFlight22 = stateC.pollNextLive(256, nowMs);
            CdnClientSessionState.FetchTask inFlight33 = stateC.pollNextLive(256, nowMs);
            assertNotNull(inFlight22);
            assertNotNull(inFlight33);

            // Base B arrives -> inFlight22 probes isStillCurrent during B (false -> aborts toward DROPPED_STALE),
            // while inFlight33 is still mid-HTTP and hasn't probed yet!
            stateC.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, baseB, new short[]{slot22, slot33}, new long[]{dHash1, dHash2})));
            assertFalse(stateC.isStillCurrent(inFlight22));

            // Server reverts B -> A BEFORE onDeltaFinished runs!
            stateC.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, baseA, new short[]{slot22, slot33}, new long[]{dHash1, dHash2})));

            // 1. inFlight22 finishes as DROPPED_STALE (applied=false, sinkNotReady=false, retryable=false):
            //    MUST immediately re-dispatch (2, 2) instead of swallowing it!
            stateC.onDeltaFinished(inFlight22, false, false, false, nowMs);
            assertEquals(1, stateC.queueSize(),
                    "In-flight Delta (2,2) aborted during A->B->A MUST be immediately re-queued on DROPPED_STALE!");

            // 2. inFlight33 never aborted during B: finishes HTTP after B->A, commits APPLIED, and queues 0 duplicates!
            assertTrue(stateC.isStillCurrent(inFlight33));
            assertTrue(stateC.tryCommitDeltaApplied(inFlight33));
            stateC.onDeltaFinished(inFlight33, true, false, false, nowMs);
            assertEquals(dHash2, syncC.getAppliedDeltaHash(DIM, 3, 3));
            assertEquals(1, stateC.queueSize(),
                    "Already-applied inFlight33 MUST NOT enqueue a duplicate download!");

            // Drain re-dispatched (2, 2) -> applies cleanly!
            CdnClientSessionState.FetchTask replay22 = stateC.pollNextLive(256, nowMs);
            assertNotNull(replay22);
            assertEquals(2, replay22.x());
            assertEquals(2, replay22.z());
            assertTrue(stateC.tryCommitDeltaApplied(replay22));
            stateC.onDeltaFinished(replay22, true, false, false, nowMs);
            assertEquals(dHash1, syncC.getAppliedDeltaHash(DIM, 2, 2));
            assertEquals(0, stateC.queueSize());
        }
    }

    @Test
    void stationaryReadyTransitionAndRevokedDeferredWaiterAndEvictedRetryMetadataAndPermanentFailedBasePruning(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("p2-four-edge-cases-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // 1. [P2 #1]: Full queue + player moves while !sinkReady, then stands STILL on false -> true:
        //    near overflow waiter MUST preempt queue tail immediately!
        try (V22ClientSyncState sync1 = new V22ClientSyncState(dir.resolve("sync-p2-1.bin"), 0L)) {
            CdnClientSessionState s1 = new CdnClientSessionState(boot, sync1, 1);
            long nowMs = 100_000L;
            s1.onTick(0, 0, 2048, false, nowMs);

            // Build 8,192 regions sorted nearest -> farthest around (0,0) (max |cx| <= 744), then park 8,193rd at (60, 0) (cx = 968)
            record WaitRegion(int rx, int rz, long distSq) {}
            List<WaitRegion> near8192 = new ArrayList<>(93 * 93);
            for (int rx = -46; rx <= 46; rx++) {
                for (int rz = -46; rz <= 46; rz++) {
                    long cx = ((long) rx << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                    long cz = ((long) rz << CdnUrlSchema.BASE_REGION_SHIFT) + 8L;
                    near8192.add(new WaitRegion(rx, rz, cx * cx + cz * cz));
                }
            }
            near8192.sort(java.util.Comparator.comparingLong(WaitRegion::distSq)
                    .thenComparingInt(WaitRegion::rx)
                    .thenComparingInt(WaitRegion::rz));

            long hSeq = 0x7100_0000L;
            for (int i = 0; i < 8_192; i++) {
                WaitRegion wr = near8192.get(i);
                s1.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(wr.rx(), wr.rz(), ++hSeq, new short[0], new long[0])));
                for (int a = 0; a <= 8; a++) {
                    nowMs += 2_500L;
                    var t = s1.pollNextLive(2048, nowMs);
                    assertNotNull(t);
                    s1.onBaseFinished(t, false, true, false, nowMs);
                }
            }
            long target60Hash = 0xABCD_6000L;
            s1.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(60, 0, target60Hash, new short[0], new long[0])));
            for (int a = 0; a <= 8; a++) {
                nowMs += 2_500L;
                var t = s1.pollNextLive(2048, nowMs);
                assertNotNull(t);
                s1.onBaseFinished(t, false, true, false, nowMs);
            }
            assertEquals(1, s1.overflowBaseCount());

            // Player moves to (968, 8) (center of region 60,0) WHILE sinkReady == false (movedSignificantly == true)
            nowMs += 100L;
            s1.onTick(968, 8, 2048, false, nowMs);
            assertEquals(1, s1.overflowBaseCount());

            // Next tick: player stands STILL at (968, 8) (movedSignificantly == false) as sinkReady flips false -> true!
            nowMs += 50L;
            s1.onTick(968, 8, 2048, true, nowMs);
            CdnClientSessionState.FetchTask first = s1.pollNextLive(2048, nowMs);
            assertNotNull(first);
            assertTrue(first.isBase());
            assertEquals(60, first.x());
            assertEquals(0, first.z(),
                    "Stationary false->true onTick MUST trigger refillOverflowLocked so nearest overflow waiter (60,0) runs first!");
        }

        // 2. [P2 #2]: Revoking absorbing Base during ready window when queue is full MUST preserve waitingForEngine=true
        //    on the spilled OverflowDelta (both via onBaseMerge -> releaseDeferredDeltasWithoutPendingBaseLocked AND via onRegionSnap)!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-p2-2.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 200_000L;
            long baseA = 0xAAAA_2020L;
            long baseB = 0xBBBB_2020L;
            long farDeltaHash1 = 0xDDDD_3210L;
            long farDeltaHash2 = 0xDDDD_3370L;
            short slot11 = (short) CdnUrlSchema.localChunkIndex(321, 321); // region (20, 20)
            short slot21 = (short) CdnUrlSchema.localChunkIndex(337, 321); // region (21, 20)
            sync2.markBaseApplied(DIM, 20, 20, baseA);
            sync2.markBaseApplied(DIM, 21, 20, baseA);

            s2.onTick(0, 0, 1024, false, nowMs);
            s2.announceDelta(s2.dimEpoch, DIM, 321, 321, farDeltaHash1);
            s2.announceDelta(s2.dimEpoch, DIM, 337, 321, farDeltaHash2);
            for (int a = 0; a <= 8; a++) {
                nowMs += 2_500L;
                for (int k = 0; k < 2; k++) {
                    var t = s2.pollNextLive(1024, nowMs);
                    assertNotNull(t);
                    s2.onDeltaFinished(t, false, true, false, nowMs);
                }
            }
            assertEquals(2, s2.waitingForEngineDeltaCount());

            // Base B absorbs (321, 321) and (337, 321) into deferredDeltas(waitingForEngine=true)
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(20, 20, baseB, new short[]{slot11}, new long[]{farDeltaHash1}),
                    new BridgeControlWire.RegionSnap(21, 20, baseB, new short[]{slot21}, new long[]{farDeltaHash2})));
            assertEquals(farDeltaHash1, s2.deferredDeltaHash(DIM, 321, 321));
            assertEquals(farDeltaHash2, s2.deferredDeltaHash(DIM, 337, 321));

            // Fill queue with 4,096 nearer Deltas around (0, 0)
            long hFill = 0x8100_0000L;
            for (int i = 0; i < 4_096; i++) {
                s2.announceDelta(s2.dimEpoch, DIM, (i % 64) - 32, (i / 64) - 32, ++hFill);
            }
            assertEquals(4_096, s2.queueSize());

            // Engine flickers false -> true; during ready window, revert (20,20) via onBaseMerge AND (21,20) via onRegionSnap!
            nowMs += 100L;
            s2.onTick(0, 0, 1024, true, nowMs);
            s2.onBeat15sUpdate(DIM, List.of(
                    new BridgeControlWire.BaseMergeItem(20, 20, baseB, baseA, new short[0], new long[0])), List.of());
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(21, 20, baseA, new short[]{slot21}, new long[]{farDeltaHash2})));
            assertEquals(2, s2.overflowDeltaCount());

            // Engine flickers true -> false, and all 4,096 nearer Deltas get revoked so queue drops to 0!
            nowMs += 50L;
            s2.onTick(0, 0, 1024, false, nowMs);
            List<BridgeControlWire.RegionSnap> clearNear = new ArrayList<>();
            for (int rx = -2; rx <= 2; rx++) {
                for (int rz = -2; rz <= 2; rz++) {
                    clearNear.add(new BridgeControlWire.RegionSnap(rx, rz, 0L, new short[0], new long[0]));
                }
            }
            s2.onRegionBaselineBatch(DIM, clearNear);
            assertEquals(0, s2.queueSize());

            // Duplicate broadcast + tick while !sinkReady MUST keep both (321,321) and (337,321) parked (0 queue tasks)!
            s2.announceDelta(s2.dimEpoch, DIM, 321, 321, farDeltaHash1);
            s2.announceDelta(s2.dimEpoch, DIM, 337, 321, farDeltaHash2);
            nowMs += 5_000L;
            s2.onTick(0, 0, 1024, false, nowMs);
            assertEquals(0, s2.queueSize(),
                    "Spilled DeferredDelta MUST retain waitingForEngine=true in overflowDeltas across ready-window revert!");
            assertNull(s2.pollNextLive(1024, nowMs));
        }

        // 3. [P2 #3]: Preempting a retrying task into overflow MUST preserve attempt / sinkWaitAttempt / readyAtMs
        //    (and cooling-down overflow retries MUST NOT preempt ready queue tasks, while new hash resets to 0)!
        try (V22ClientSyncState sync3 = new V22ClientSyncState(dir.resolve("sync-p2-3.bin"), 0L)) {
            CdnClientSessionState s3 = new CdnClientSessionState(boot, sync3, 1);
            long nowMs = 300_000L;
            s3.onTick(0, 0, 1024, true, nowMs);

            long hRetry1 = 0xDDDD_9090L;
            s3.announceDelta(s3.dimEpoch, DIM, 90, 90, hRetry1);
            var try0 = s3.pollNextLive(1024, nowMs);
            assertNotNull(try0);
            s3.onDeltaFinished(try0, false, false, true, nowMs); // attempt -> 1, readyAt = nowMs + 100
            nowMs += 100L;
            var try1 = s3.pollNextLive(1024, nowMs);
            assertNotNull(try1);
            assertEquals(1, try1.attempt());
            s3.onDeltaFinished(try1, false, false, true, nowMs); // attempt -> 2, readyAt = nowMs + 200
            long expectedReadyAt = nowMs + 200L;

            // Fill 4,096 nearer Deltas -> evicts retrying (90, 90) (attempt=2, readyAt=expectedReadyAt) into overflowDeltas!
            long hFill = 0x8200_0000L;
            for (int i = 0; i < 4_096; i++) {
                s3.announceDelta(s3.dimEpoch, DIM, (i % 64) - 32, (i / 64) - 32, ++hFill);
            }
            assertEquals(1, s3.overflowDeltaCount());

            // Player moves onto (90, 90) BEFORE expectedReadyAt (nowMs + 50 < expectedReadyAt):
            // cooling-down retry MUST NOT preempt an immediately executable task in the full queue!
            s3.onTick(90, 90, 1024, true, nowMs + 50L);
            assertEquals(1, s3.overflowDeltaCount(),
                    "Cooling-down overflow retry (readyAtMs > nowMs) MUST NOT preempt ready queue tasks!");

            // Poll 1 ready task so queue has 1 free slot -> refill promotes (90, 90) WITH attempt=2 & expectedReadyAt intact!
            var readyTask = s3.pollNextLive(1024, nowMs + 50L);
            assertNotNull(readyTask);
            assertFalse(readyTask.x() == 90 && readyTask.z() == 90);
            assertTrue(s3.tryCommitDeltaApplied(readyTask));
            s3.onDeltaFinished(readyTask, true, false, false, nowMs + 50L);

            s3.onTick(90, 90, 1024, true, nowMs + 50L);
            assertEquals(0, s3.overflowDeltaCount());

            // Poll at expectedReadyAt -> MUST return (90, 90) with attempt == 2 and readyAtMs == expectedReadyAt!
            var promoted = s3.pollNextLive(1024, expectedReadyAt);
            assertNotNull(promoted);
            assertEquals(90, promoted.x());
            assertEquals(90, promoted.z());
            assertEquals(2, promoted.attempt(), "Evicted & promoted retry task MUST retain attempt == 2!");
            assertEquals(expectedReadyAt, promoted.readyAtMs(), "Evicted & promoted retry task MUST retain readyAtMs!");
            s3.onDeltaFinished(promoted, false, false, true, expectedReadyAt); // attempt -> 3

            // Announcing a brand-new hash resets attempt & readyAtMs to 0!
            long hRetry2 = 0xDDDD_9091L;
            s3.announceDelta(s3.dimEpoch, DIM, 90, 90, hRetry2);
            var fresh = s3.pollNextLive(1024, expectedReadyAt + 1L);
            assertNotNull(fresh);
            assertEquals(90, fresh.x());
            assertEquals(0, fresh.attempt(), "New hash announcement MUST reset attempt to 0!");
            assertEquals(0L, fresh.readyAtMs(), "New hash announcement MUST reset readyAtMs to 0!");
        }

        // 4. [P2 #4]: 33,000 permanently failed (404) Bases MUST stay strictly <= 32,768 with step-throttled pruning
        //    (1 scan, never scanning on every failed Base!) while preserving near failed Base barriers!
        try (V22ClientSyncState sync4 = new V22ClientSyncState(dir.resolve("sync-p2-4.bin"), 0L)) {
            CdnClientSessionState s4 = new CdnClientSessionState(boot, sync4, 1);
            long nowMs = 400_000L;
            s4.onTick(0, 0, 2048, true, nowMs);

            // Fail near region (1, 1) permanently (404)
            s4.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(1, 1, 0xBBBB_0101L, new short[0], new long[0])));
            var nearFail = s4.pollNextLive(2048, nowMs);
            assertNotNull(nearFail);
            s4.onBaseFinished(nearFail, false, false, false, nowMs);

            // Fail 50,000 farther regions permanently (404) one by one (maxProtected == 0 on every finish!)
            long failHash = 0x9900_0000L;
            for (int i = 0; i < 50_000; i++) {
                int rx = 10 + (i % 225);
                int rz = 10 + (i / 225);
                s4.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rx, rz, ++failHash, new short[0], new long[0])));
                var ft = s4.pollNextLive(4096, nowMs);
                assertNotNull(ft);
                s4.onBaseFinished(ft, false, false, false, nowMs);
                assertTrue(s4.trackedBaseTargetCount() <= CdnClientSessionState.MAX_TRACKED_BASE_TARGETS,
                        "latestBaseTargets MUST NEVER exceed 49,152 across permanent Base failures!");
            }

            assertEquals(1, s4.basePruneScanCount(),
                    "50,001 permanent Base failures MUST trigger exactly 1 step-throttled prune scan!");

            // Near failed region (1, 1) (chunk 17, 17) MUST STILL enforce its Base-before-Delta barrier!
            s4.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(17, 17, 0xEEEE_1717L)));
            assertEquals(0, s4.queueSize(),
                    "In-view failed Base (1,1) MUST retain its latestBaseTargets barrier after farthest-first Pass 2 prune!");
        }
    }

    @Test
    void partialSinkDeltaAndBaseRevertRepairAndCrossDimEarlyDeltaBeatBarrier(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("partial-sink-revert-and-dim-beat-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);
        String netherDim = CdnLodFetcher.encodeClientDimension("minecraft:the_nether");

        // 1. [P1 #1]: Delta B handed to sink (partial write) + revert to Delta A -> MUST invalidate syncState & fetch A!
        try (V22ClientSyncState sync1 = new V22ClientSyncState(dir.resolve("sync-r10-p1-1.bin"), 0L)) {
            CdnClientSessionState s1 = new CdnClientSessionState(boot, sync1, 1);
            long nowMs = 100_000L;
            s1.onTick(0, 0, 256, true, nowMs);

            long baseHash = 0xAAAA_0001L;
            long deltaA = 0xDDDD_1111L;
            long deltaB = 0xDDDD_2222L;
            sync1.markBaseApplied(DIM, 0, 0, baseHash);
            sync1.markDeltaApplied(DIM, 2, 2, deltaA);

            // Sub-case 1a: Revert to A arrives WHILE Delta B is still in flight (already handed to sink)
            s1.announceDelta(s1.dimEpoch, DIM, 2, 2, deltaB);
            var inFlightB = s1.pollNextLive(256, nowMs);
            assertNotNull(inFlightB);
            assertTrue(s1.tryMarkHandedToSink(inFlightB));

            s1.announceDelta(s1.dimEpoch, DIM, 2, 2, deltaA);
            assertEquals(0L, sync1.getAppliedDeltaHash(DIM, 2, 2),
                    "Delta B touching sink MUST invalidate syncState Delta A so revert never skips A!");
            assertFalse(s1.tryCommitDeltaApplied(inFlightB));
            s1.onDeltaFinished(inFlightB, false, false, false, nowMs);

            var repairA = s1.pollNextLive(256, nowMs);
            assertNotNull(repairA, "Replacement Delta A MUST be scheduled to overwrite partially-written Delta B!");
            assertEquals(deltaA, repairA.hash64());
            assertTrue(s1.tryCommitDeltaApplied(repairA));
            s1.onDeltaFinished(repairA, true, false, false, nowMs);
            assertEquals(deltaA, sync1.getAppliedDeltaHash(DIM, 2, 2));

            // Sub-case 1b: Delta B finishes with RETRYABLE_NOT_READY after touching sink, THEN server reverts to Delta A!
            s1.announceDelta(s1.dimEpoch, DIM, 2, 2, deltaB);
            var inFlightB2 = s1.pollNextLive(256, nowMs);
            assertNotNull(inFlightB2);
            assertTrue(s1.tryMarkHandedToSink(inFlightB2));
            s1.onDeltaFinished(inFlightB2, false, true, false, nowMs);
            assertEquals(0L, sync1.getAppliedDeltaHash(DIM, 2, 2));

            s1.announceDelta(s1.dimEpoch, DIM, 2, 2, deltaA);
            var repairA2 = s1.pollNextLive(256, nowMs);
            assertNotNull(repairA2, "Post-callback revert to Delta A MUST re-fetch A after B touched sink!");
            assertEquals(deltaA, repairA2.hash64());
            assertTrue(s1.tryCommitDeltaApplied(repairA2));
            s1.onDeltaFinished(repairA2, true, false, false, nowMs);
            assertEquals(deltaA, sync1.getAppliedDeltaHash(DIM, 2, 2));
        }

        // 2. [P1 #2]: Base B handed to sink returns RETRYABLE_NOT_READY, then server reverts to Base A -> MUST re-fetch Base A!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-r10-p1-2.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 200_000L;
            s2.onTick(0, 0, 256, true, nowMs);

            long baseA = 0xAAAA_5555L;
            long baseB = 0xBBBB_6666L;
            sync2.markBaseApplied(DIM, 0, 0, baseA);

            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseB, new short[0], new long[0])));
            var taskB = s2.pollNextLive(256, nowMs);
            assertNotNull(taskB);
            assertTrue(s2.tryMarkHandedToSink(taskB));
            s2.onBaseFinished(taskB, false, true, false, nowMs); // RETRYABLE_NOT_READY after partial sink write!
            assertEquals(0L, sync2.getBaseHash(DIM, 0, 0),
                    "Aborted Base B that touched sink MUST invalidate syncState baseHash64!");

            // Server reverts region (0, 0) back to Base A + Delta (3, 3): Base A MUST be fetched before Delta (3, 3)!
            short slot33 = (short) CdnUrlSchema.localChunkIndex(3, 3);
            s2.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, baseA, new short[]{slot33}, new long[]{0xDDDD_0303L})));
            assertEquals(1, s2.pendingBaseCount(),
                    "Revert to Base A after partial Base B write MUST re-fetch Base A to repair mixed terrain!");
            assertEquals(0xDDDD_0303L, s2.deferredDeltaHash(DIM, 3, 3));

            var repairBaseA = s2.pollNextLive(256, nowMs);
            assertNotNull(repairBaseA);
            assertTrue(repairBaseA.isBase());
            assertEquals(baseA, repairBaseA.hash64());
            assertTrue(s2.tryCommitBaseApplied(repairBaseA));
            s2.onBaseFinished(repairBaseA, true, false, false, nowMs);

            var afterDelta = s2.pollNextLive(256, nowMs);
            assertNotNull(afterDelta);
            assertFalse(afterDelta.isBase());
            assertTrue(s2.tryCommitDeltaApplied(afterDelta));
            s2.onDeltaFinished(afterDelta, true, false, false, nowMs);
            assertEquals(baseA, sync2.getBaseHash(DIM, 0, 0));
            assertEquals(0xDDDD_0303L, sync2.getAppliedDeltaHash(DIM, 3, 3));
        }

        // 3. [P1 #3]: Switching Overworld -> Nether -> Overworld MUST preserve pendingBaseReplayRegions so a Delta beat
        //    arriving BEFORE RegionSnap is blocked from writing onto the dirty Base!
        try (V22ClientSyncState sync3 = new V22ClientSyncState(dir.resolve("sync-r10-p1-3.bin"), 0L)) {
            CdnClientSessionState s3 = new CdnClientSessionState(boot, sync3, 1);
            long nowMs = 300_000L;
            s3.onTick(0, 0, 256, true, nowMs);

            long baseA = 0xAAAA_9999L;
            sync3.markBaseApplied(DIM, 0, 0, baseA);
            sync3.markDeltaApplied(DIM, 2, 3, 0xDDDD_0203L);

            // Force replay on (0, 0)
            s3.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseA, new short[0], new long[0])));
            assertEquals(1, s3.pendingBaseReplayRegionCount());

            // Switch Overworld -> Nether -> Overworld BEFORE Base A replay finishes!
            s3.resetDimension(2, netherDim);
            s3.resetDimension(3, DIM);
            s3.onTick(0, 0, 256, true, nowMs);
            assertEquals(1, s3.pendingBaseReplayRegionCount(),
                    "resetDimension MUST retain pendingBaseReplayRegions across dimension switches!");

            // Early Beat15sUpdate Delta arrives BEFORE RegionSnap -> MUST be blocked by pendingBaseReplayRegions!
            s3.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(2, 4, 0xDDDD_0204L)));
            assertEquals(0, s3.queueSize(),
                    "Early post-return Delta beat arriving before RegionSnap MUST NOT bypass pendingBaseReplayRegions!");
            assertNull(s3.pollNextLive(256, nowMs));

            // Now RegionSnap arrives -> Base A repairs Voxy, clears pendingBaseReplayRegions, and releases (2, 4)!
            short slot24 = (short) CdnUrlSchema.localChunkIndex(2, 4);
            s3.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, baseA, new short[]{slot24}, new long[]{0xDDDD_0204L})));
            var replayBase = s3.pollNextLive(256, nowMs);
            assertNotNull(replayBase);
            assertTrue(replayBase.isBase());
            assertTrue(s3.tryCommitBaseApplied(replayBase));
            s3.onBaseFinished(replayBase, true, false, false, nowMs);
            assertEquals(0, s3.pendingBaseReplayRegionCount());

            var cleanDelta = s3.pollNextLive(256, nowMs);
            assertNotNull(cleanDelta);
            assertFalse(cleanDelta.isBase());
            assertTrue(s3.tryCommitDeltaApplied(cleanDelta));
            s3.onDeltaFinished(cleanDelta, true, false, false, nowMs);
            assertEquals(0xDDDD_0204L, sync3.getAppliedDeltaHash(DIM, 2, 4));
        }
    }

    @Test
    void batchRelease69632DeferredDeltasStagedLosslesslyAndDirectCrossTypeEnqueueAndZeroBaseDedupeAndQueuedRetryAndReplayCap(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("r10-69632-direct-enqueue-dedupe-cap-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // 1. [P1 #4]: 4,096 Bases × 17 dependent Deltas = 69,632 (> MAX_OVERFLOW_DELTAS 65,536!) released while queue
        //    is full (4,096) MUST stage excess 4,096 in deferredDeltas with ZERO loss and drain all 73,728 Deltas!
        try (V22ClientSyncState sync1 = new V22ClientSyncState(dir.resolve("sync-r10-69632.bin"), 0L)) {
            CdnClientSessionState s1 = new CdnClientSessionState(boot, sync1, 1);
            long nowMs = 100_000L;
            s1.onTick(0, 0, 2048, true, nowMs);

            short[] slots17 = new short[17];
            for (int k = 0; k < 17; k++) slots17[k] = (short) k;

            long nearHash = 0x1000_0000L;
            for (int i = 0; i < 4_096; i++) {
                s1.announceDelta(s1.dimEpoch, DIM, (i % 64) - 32, (i / 64) - 32, ++nearHash);
            }
            assertEquals(4_096, s1.queueSize());

            long baseSeq = 0x3000_0000L;
            long deltaSeq = 0x5000_0000L;
            List<BridgeControlWire.RegionSnap> snapsB = new ArrayList<>(4_096);
            List<BridgeControlWire.RegionSnap> snapsRevertA = new ArrayList<>(4_096);
            for (int i = 0; i < 4_096; i++) {
                int rx = 10 + (i % 64);
                int rz = 10 + (i / 64);
                long baseA = ++baseSeq;
                long baseB = baseA + 0x1000_0000L;
                sync1.markBaseApplied(DIM, rx, rz, baseA);
                long[] dHashes = new long[17];
                for (int k = 0; k < 17; k++) dHashes[k] = ++deltaSeq;
                snapsB.add(new BridgeControlWire.RegionSnap(rx, rz, baseB, slots17, dHashes));
                snapsRevertA.add(new BridgeControlWire.RegionSnap(rx, rz, baseA, slots17, dHashes));
            }

            s1.onRegionBaselineBatch(DIM, snapsB);
            assertEquals(4_096, s1.overflowBaseCount());
            assertEquals(69_632, s1.deferredDeltaTotalCount());

            // Batch revert all 4,096 regions B -> A while queue is STILL full at 4,096!
            s1.onRegionBaselineBatch(DIM, snapsRevertA);
            assertEquals(0, s1.overflowBaseCount());
            assertEquals(65_536, s1.overflowDeltaCount(),
                    "First 65,536 released Deltas fill overflowDeltas to exact capacity");
            assertEquals(4_096, s1.deferredDeltaTotalCount(),
                    "Remaining 4,096 Deltas (65,537..69,632) MUST stay staged in deferredDeltas with 0 loss!");

            int totalApplied = 0;
            CdnClientSessionState.FetchTask t;
            while ((t = s1.pollNextLive(2048, nowMs)) != null) {
                assertFalse(t.isBase());
                assertTrue(s1.tryCommitDeltaApplied(t));
                s1.onDeltaFinished(t, true, false, false, nowMs);
                totalApplied++;
            }
            assertEquals(4_096 + 69_632, totalApplied,
                    "ALL 4,096 near Deltas + ALL 69,632 batch-released Deltas (= 73,728) MUST apply with 0 loss!");
            assertEquals(0, s1.deferredDeltaTotalCount());
            assertEquals(0, s1.overflowDeltaCount());
        }

        // 2. [P1 #5]: Direct announceBase (enqueueLocked) when queue is full of Deltas AND overflowDeltas is full (65,536)
        //    MUST divert incoming Base to overflowBases instead of evicting queue.last() into full overflowDeltas!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-r10-direct-enqueue.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 200_000L;
            s2.onTick(8, 8, 2048, true, nowMs); // player at center of region (0, 0)

            // Fill queue (4,096) + overflowDeltas (65,536) with Deltas outside region (0, 0) (cx >= 16)
            int totalDeltas = CdnClientSessionState.MAX_QUEUED_TASKS + CdnClientSessionState.MAX_OVERFLOW_DELTAS;
            long hSeq = 0x6000_0000L;
            for (int i = 0; i < totalDeltas; i++) {
                int cx = 16 + (i % 270);
                int cz = -135 + (i / 270);
                s2.announceDelta(s2.dimEpoch, DIM, cx, cz, ++hSeq);
            }
            assertEquals(4_096, s2.queueSize());
            assertEquals(65_536, s2.overflowDeltaCount());

            // Directly announce Base (0, 0) right at player's feet (distSq == 0 < queue.last().distSq()!):
            // MUST NOT evict queue.last() (a Delta) into full overflowDeltas!
            long base00 = 0xBBBB_0001L;
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, base00, new short[0], new long[0])));
            assertEquals(1, s2.overflowBaseCount(),
                    "Direct enqueueLocked MUST divert Base to overflowBases when farthest is a Delta and overflowDeltas is full!");
            assertEquals(65_536, s2.overflowDeltaCount(),
                    "All 65,536 overflowDeltas MUST remain untouched!");

            // Poll 1 Delta -> frees 1 queue slot -> onTick promotes Base (0, 0) to queue head!
            var d0 = s2.pollNextLive(2048, nowMs);
            assertNotNull(d0);
            assertFalse(d0.isBase());
            assertTrue(s2.tryCommitDeltaApplied(d0));
            s2.onDeltaFinished(d0, true, false, false, nowMs);

            s2.onTick(8, 8, 2048, true, nowMs);
            var promotedBase = s2.pollNextLive(2048, nowMs);
            assertNotNull(promotedBase);
            assertTrue(promotedBase.isBase());
            assertEquals(0, promotedBase.x());
            assertEquals(0, promotedBase.z());
        }

        // 3. [P2 #1] & [P2 #2]: Pure-Delta (targetBaseHash == 0L) duplicate RegionSnap causes 0 duplicate downloads,
        //    AND duplicate same-hash announceDelta on a queued retrying Delta preserves attempt & readyAtMs!
        try (V22ClientSyncState sync3 = new V22ClientSyncState(dir.resolve("sync-r10-p2-12.bin"), 0L)) {
            CdnClientSessionState s3 = new CdnClientSessionState(boot, sync3, 1);
            long nowMs = 300_000L;
            s3.onTick(0, 0, 256, true, nowMs);

            // [P2 #1]: Pure-Delta region (5, 5) already has 2 applied Deltas and baseHash == 0L
            long h80 = 0xDDDD_8080L;
            long h81 = 0xDDDD_8180L;
            sync3.markDeltaApplied(DIM, 80, 80, h80);
            sync3.markDeltaApplied(DIM, 81, 80, h81);
            short idx80 = (short) CdnUrlSchema.localChunkIndex(80, 80);
            short idx81 = (short) CdnUrlSchema.localChunkIndex(81, 80);

            s3.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    5, 5, 0L, new short[]{idx80, idx81}, new long[]{h80, h81})));
            assertEquals(h80, sync3.getAppliedDeltaHash(DIM, 80, 80),
                    "Pure-Delta (baseHash==0L) RegionSnap MUST NOT wipe already-applied Deltas!");
            assertEquals(h81, sync3.getAppliedDeltaHash(DIM, 81, 80));
            assertEquals(0, s3.queueSize(), "Duplicate pure-Delta RegionSnap MUST schedule 0 duplicate downloads!");

            // [P2 #2]: Queued retrying Delta (12, 12) receiving duplicate same-hash announce MUST keep attempt & readyAtMs!
            long h12 = 0xDDDD_1212L;
            s3.announceDelta(s3.dimEpoch, DIM, 12, 12, h12);
            var try0 = s3.pollNextLive(256, nowMs);
            assertNotNull(try0);
            s3.onDeltaFinished(try0, false, false, true, nowMs); // attempt -> 1, readyAtMs -> nowMs + 100
            long expectedReadyAt = nowMs + 100L;

            // Duplicate Beat15sUpdate + RegionSnap BEFORE expectedReadyAt
            short idx12 = (short) CdnUrlSchema.localChunkIndex(12, 12);
            s3.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(12, 12, h12)));
            s3.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, 0L, new short[]{idx12}, new long[]{h12})));

            assertNull(s3.pollNextLive(256, nowMs + 50L),
                    "Duplicate same-hash announce MUST NOT reset readyAtMs cooldown of queued retry task!");
            var retry1 = s3.pollNextLive(256, expectedReadyAt);
            assertNotNull(retry1);
            assertEquals(1, retry1.attempt(),
                    "Duplicate same-hash announce MUST NOT reset attempt counter of queued retry task!");
            assertEquals(expectedReadyAt, retry1.readyAtMs());
        }

        // 4. [P2 #3]: 33,000 permanent 404 forced Base replays MUST cap BOTH pendingBaseReplayRegions AND
        //    latestBaseTargets at <= 32,768 while preserving near replay barriers!
        try (V22ClientSyncState sync4 = new V22ClientSyncState(dir.resolve("sync-r10-p2-3.bin"), 0L)) {
            CdnClientSessionState s4 = new CdnClientSessionState(boot, sync4, 1);
            long nowMs = 400_000L;
            s4.onTick(0, 0, 2048, true, nowMs);

            // Force replay on near region (1, 1) and fail 404
            sync4.markBaseApplied(DIM, 1, 1, 0xAAAA_0101L);
            sync4.markDeltaApplied(DIM, 16, 16, 0xDDDD_1616L);
            s4.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(1, 1, 0xAAAA_0101L, new short[0], new long[0])));
            var nearReplay = s4.pollNextLive(2048, nowMs);
            assertNotNull(nearReplay);
            s4.onBaseFinished(nearReplay, false, false, false, nowMs);

            // Force replay on 50,000 farther regions and fail 404 on every one
            long replayHash = 0x7700_0000L;
            for (int i = 0; i < 50_000; i++) {
                int rx = 10 + (i % 225);
                int rz = 10 + (i / 225);
                long bh = ++replayHash;
                sync4.markBaseApplied(DIM, rx, rz, bh);
                sync4.markDeltaApplied(DIM, rx << 4, rz << 4, bh ^ 0x55AA_55AAL);
                s4.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rx, rz, bh, new short[0], new long[0])));
                var rt = s4.pollNextLive(4096, nowMs);
                assertNotNull(rt);
                s4.onBaseFinished(rt, false, false, false, nowMs);
                assertTrue(s4.pendingBaseReplayRegionCount() <= CdnClientSessionState.MAX_TRACKED_BASE_TARGETS,
                        "pendingBaseReplayRegions MUST NEVER exceed 49,152!");
                assertTrue(s4.trackedBaseTargetCount() <= CdnClientSessionState.MAX_TRACKED_BASE_TARGETS,
                        "latestBaseTargets MUST NEVER exceed 49,152!");
            }

            assertEquals(1, s4.basePruneScanCount(),
                    "50,001 forced-replay 404s MUST trigger exactly 1 step-throttled prune scan!");

            // Near forced-replay region (1, 1) MUST STILL block Deltas!
            s4.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(17, 17, 0xEEEE_1717L)));
            assertEquals(0, s4.queueSize(),
                    "Near forced-replay region (1,1) MUST retain its pendingBaseReplayRegions barrier!");
        }
    }

    @Test
    void dirtyDeltaSlotRevokeReplayAndFullOverflowRetryStagingAndSelfPromotionConservationAndPrunedDimBarrierAndZeroBaseSinkSerialize(
            @TempDir Path dir) {
        CdnIdentity id = sampleId("r11-final-six-edge-cases-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);
        String netherDim = CdnLodFetcher.encodeClientDimension("minecraft:the_nether");

        // 1. [P1 #1]: Partial Delta write (tryMarkHandedToSink + !applied -> dirtyDeltaSlots, persisted in v22-sync.bin)
        //    followed by same-Base RegionSnap revoking that slot MUST force Base replay & block BaseMerge fast-forward!
        Path dirtySyncPath = dir.resolve("sync-r11-dirty-slot.bin");
        long baseH = 0xAAAA_1111L;
        long deltaB = 0xDDDD_2222L;
        short slot22 = (short) CdnUrlSchema.localChunkIndex(2, 2);
        try (V22ClientSyncState sync1 = new V22ClientSyncState(dirtySyncPath, 0L)) {
            CdnClientSessionState s1 = new CdnClientSessionState(boot, sync1, 1);
            long nowMs = 100_000L;
            s1.onTick(0, 0, 256, true, nowMs);

            sync1.markBaseApplied(DIM, 0, 0, baseH);
            assertEquals(0L, sync1.getAppliedDeltaHash(DIM, 2, 2));
            assertFalse(sync1.hasDirtyOrAppliedDelta(DIM, 2, 2));

            // Delta B on previously clean slot (2, 2) touches Voxy sink and aborts (!applied)
            s1.announceDelta(s1.dimEpoch, DIM, 2, 2, deltaB);
            var inFlightB = s1.pollNextLive(256, nowMs);
            assertNotNull(inFlightB);
            assertTrue(s1.tryMarkHandedToSink(inFlightB));
            s1.onDeltaFinished(inFlightB, false, true, false, nowMs);

            assertEquals(0L, sync1.getAppliedDeltaHash(DIM, 2, 2));
            assertTrue(sync1.hasDirtyOrAppliedDelta(DIM, 2, 2),
                    "invalidateDelta MUST leave dirtyDeltaSlots marker even when slot had 0L applied hash before!");
            sync1.flushIfDirty(dirtySyncPath);
        }

        // Reload v22-sync.bin from disk: dirtyDeltaSlots MUST survive disk round-trip, reject BaseMerge fast-forward,
        // and trigger forced Base H replay when same-Base RegionSnap omits (2, 2)!
        try (V22ClientSyncState sync1Reloaded = new V22ClientSyncState(dirtySyncPath, 0L)) {
            assertTrue(sync1Reloaded.hasDirtyOrAppliedDelta(DIM, 2, 2),
                    "dirtyDeltaSlots MUST persist across v22-sync.bin reload!");
            assertEquals(
                    V22ClientSyncState.FastForwardResult.NEEDS_BASE_FETCH,
                    sync1Reloaded.tryFastForwardBase(
                            DIM,
                            new BridgeControlWire.BaseMergeItem(
                                    0, 0, baseH, 0xBBBB_2222L, new short[]{slot22}, new long[]{deltaB})),
                    "tryFastForwardBase MUST reject dirtyDeltaSlots with NEEDS_BASE_FETCH!");

            CdnClientSessionState s1b = new CdnClientSessionState(boot, sync1Reloaded, 1);
            long nowMs = 105_000L;
            s1b.onTick(0, 0, 256, true, nowMs);

            // Same-Base RegionSnap with (2, 2) absent (revoked back to Base H!)
            s1b.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseH, new short[0], new long[0])));
            assertEquals(1, s1b.pendingBaseCount(),
                    "Revoking a dirty partially-written Delta slot under same Base MUST force Base replay!");
            var replayBase = s1b.pollNextLive(256, nowMs);
            assertNotNull(replayBase);
            assertTrue(replayBase.isBase());
            assertEquals(baseH, replayBase.hash64());
            assertTrue(s1b.tryCommitBaseApplied(replayBase));
            s1b.onBaseFinished(replayBase, true, false, false, nowMs);
            assertFalse(sync1Reloaded.hasDirtyOrAppliedDelta(DIM, 2, 2),
                    "markBaseApplied MUST clear dirtyDeltaSlots!");
        }

        // 2. [P1 #2]: In-flight Delta failing with HTTP 503 (retryableFailure=true) while BOTH queue (4,096) AND
        //    overflowDeltas (65,536) are 100% full MUST stage into deferredDeltas with 0 loss & preserve attempt/readyAtMs!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-r11-full-retry.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 200_000L;
            s2.onTick(0, 0, 2048, true, nowMs);

            // Poll 1 near Delta (0, 0) into inFlightTasks BEFORE filling queue (4,096) + overflowDeltas (65,536) + deferred (4,096)!
            long retryHash = 0xEEEE_0001L;
            s2.announceDelta(s2.dimEpoch, DIM, 0, 0, retryHash);
            var inFlight00 = s2.pollNextLive(2048, nowMs);
            assertNotNull(inFlight00);

            short[] slots17 = new short[17];
            for (int k = 0; k < 17; k++) slots17[k] = (short) k;

            long nearSeq = 0x1000_0000L;
            for (int i = 0; i < 4_096; i++) {
                int cx = (i % 64) - 32;
                int cz = (i / 64) - 32;
                if (cx == 0 && cz == 0) cx = 32;
                s2.announceDelta(s2.dimEpoch, DIM, cx, cz, ++nearSeq);
            }
            assertEquals(4_096, s2.queueSize());

            long baseSeq = 0x3000_0000L;
            long deltaSeq = 0x5000_0000L;
            List<BridgeControlWire.RegionSnap> snapsB = new ArrayList<>(4_096);
            List<BridgeControlWire.RegionSnap> snapsA = new ArrayList<>(4_096);
            for (int i = 0; i < 4_096; i++) {
                int rx = 10 + (i % 64);
                int rz = 10 + (i / 64);
                long bA = ++baseSeq;
                long bB = bA + 0x1000_0000L;
                sync2.markBaseApplied(DIM, rx, rz, bA);
                long[] dHashes = new long[17];
                for (int k = 0; k < 17; k++) dHashes[k] = ++deltaSeq;
                snapsB.add(new BridgeControlWire.RegionSnap(rx, rz, bB, slots17, dHashes));
                snapsA.add(new BridgeControlWire.RegionSnap(rx, rz, bA, slots17, dHashes));
            }
            s2.onRegionBaselineBatch(DIM, snapsB);
            s2.onRegionBaselineBatch(DIM, snapsA);
            assertEquals(4_096, s2.queueSize());
            assertEquals(65_536, s2.overflowDeltaCount());
            assertEquals(4_096, s2.deferredDeltaTotalCount());

            // Now inFlight00 (at distSq == 0 < queue.last().distSq()!) fails with HTTP 503 (retryableFailure = true):
            // MUST NOT evict queue.last() into full overflowDeltas or prune overflowDeltas!
            s2.onDeltaFinished(inFlight00, false, false, true, nowMs);
            long expectedReadyAt = nowMs + 100L;
            assertEquals(4_096, s2.queueSize());
            assertEquals(65_536, s2.overflowDeltaCount());
            assertEquals(4_097, s2.deferredDeltaTotalCount(),
                    "HTTP 503 retry under full queue + full overflowDeltas MUST stage into deferredDeltas with 0 loss!");

            int totalApplied = 0;
            boolean sawRetried00WithMetadata = false;
            nowMs = expectedReadyAt;
            CdnClientSessionState.FetchTask t;
            while ((t = s2.pollNextLive(2048, nowMs)) != null) {
                if (t.x() == 0 && t.z() == 0) {
                    assertEquals(1, t.attempt(), "Staged retry in deferredDeltas MUST preserve attempt == 1!");
                    assertEquals(expectedReadyAt, t.readyAtMs(), "Staged retry in deferredDeltas MUST preserve readyAtMs!");
                    sawRetried00WithMetadata = true;
                }
                assertTrue(s2.tryCommitDeltaApplied(t));
                s2.onDeltaFinished(t, true, false, false, nowMs);
                totalApplied++;
            }
            assertTrue(sawRetried00WithMetadata, "Retried (0,0) task MUST be re-polled and applied!");
            assertEquals(1 + 4_096 + 69_632, totalApplied,
                    "ALL 73,729 Deltas (including staged 503 retry) MUST apply with 0 dropped tasks!");
        }

        // 3. [P1 #3]: Duplicate announcement promoting an item ALREADY inside full overflowDeltas (65,536) or full
        //    overflowBases (24,576) into full queue (4,096) MUST conserve N -> N-1 -> N with 0 pruned tasks!
        try (V22ClientSyncState sync3 = new V22ClientSyncState(dir.resolve("sync-r11-self-promote.bin"), 0L)) {
            CdnClientSessionState s3 = new CdnClientSessionState(boot, sync3, 1);
            long nowMs = 300_000L;
            s3.onTick(0, 0, 4096, true, nowMs);

            // Sub-case 3a: Full overflowDeltas (65,536) + full queue (4,096) = 69,632 Deltas
            long targetOvDeltaHash = 0xDDDD_9999L;
            s3.announceDelta(s3.dimEpoch, DIM, 300, 0, targetOvDeltaHash);
            var d300 = s3.pollNextLive(4096, nowMs);
            assertNotNull(d300);
            s3.onDeltaFinished(d300, false, false, true, nowMs); // attempt=1, readyAtMs = nowMs + 100

            long hFill = 0x6100_0000L;
            for (int i = 0; i < 4_096 + 65_535; i++) {
                int cx = (i % 270) - 135;
                int cz = (i / 270) - 135;
                s3.announceDelta(s3.dimEpoch, DIM, cx, cz, ++hFill);
            }
            assertEquals(4_096, s3.queueSize());
            assertEquals(65_536, s3.overflowDeltaCount());

            // Move player onto (300, 0) BEFORE readyAtMs: queue re-ranks around (300,0) while cooling-down (300,0) stays in overflowDeltas!
            s3.onTick(300, 0, 4096, true, nowMs + 50L);
            assertEquals(4_096, s3.queueSize());
            assertEquals(65_536, s3.overflowDeltaCount());

            // Duplicate announce of (300, 0) promotes it from full overflowDeltas into full queue -> MUST keep 65,536 overflow!
            s3.announceDelta(s3.dimEpoch, DIM, 300, 0, targetOvDeltaHash);
            assertEquals(4_096, s3.queueSize());
            assertEquals(65_536, s3.overflowDeltaCount(),
                    "Promoting self from full overflowDeltas (65,536) into full queue MUST conserve all 65,536 overflow Deltas!");
        }

        try (V22ClientSyncState sync3b = new V22ClientSyncState(dir.resolve("sync-r11-self-promote-base.bin"), 0L)) {
            CdnClientSessionState s3b = new CdnClientSessionState(boot, sync3b, 1);
            long nowMs = 350_000L;
            s3b.onTick(0, 0, 4096, true, nowMs);

            // Sub-case 3b: Full overflowBases (24,576) + full queue (4,096) = 28,672 Bases
            long targetOvBaseHash = 0xBBBB_9999L;
            s3b.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(200, 0, targetOvBaseHash, new short[0], new long[0])));
            var b200Try0 = s3b.pollNextLive(4096, nowMs);
            assertNotNull(b200Try0);
            s3b.onBaseFinished(b200Try0, false, false, true, nowMs); // attempt=1, readyAt=0
            var b200Try1 = s3b.pollNextLive(4096, nowMs);
            assertNotNull(b200Try1);
            s3b.onBaseFinished(b200Try1, false, false, true, nowMs); // attempt=2, readyAt = nowMs + 200

            List<BridgeControlWire.RegionSnap> fillBases = new ArrayList<>(1024);
            long bSeq = 0x7100_0000L;
            for (int i = 0; i < 4_096 + 24_575; i++) {
                int rx = (i % 170) - 85;
                int rz = (i / 170) - 85;
                fillBases.add(new BridgeControlWire.RegionSnap(rx, rz, ++bSeq, new short[0], new long[0]));
                if (fillBases.size() == 1024) {
                    s3b.onRegionBaselineBatch(DIM, fillBases);
                    fillBases.clear();
                }
            }
            if (!fillBases.isEmpty()) {
                s3b.onRegionBaselineBatch(DIM, fillBases);
            }
            assertEquals(4_096, s3b.queueSize());
            assertEquals(24_576, s3b.overflowBaseCount());

            // Move player onto region (200, 0) (chunk 3208, 8) during cooldown -> stays in overflowBases at 24,576
            s3b.onTick(3208, 8, 8192, true, nowMs + 50L);
            assertEquals(4_096, s3b.queueSize());
            assertEquals(24_576, s3b.overflowBaseCount());

            // Duplicate RegionSnap(200, 0) promotes it into full queue -> MUST keep 24,576 overflowBases!
            s3b.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(200, 0, targetOvBaseHash, new short[0], new long[0])));
            assertEquals(4_096, s3b.queueSize());
            assertEquals(24_576, s3b.overflowBaseCount(),
                    "Promoting self from full overflowBases (24,576) into full queue MUST conserve all 24,576 overflow Bases!");
        }

        // 4. [P1 #4] + [P2 #1]: Pruned pendingBaseReplayRegions sets dimsWithPrunedReplayRegions so after
        //    Overworld -> Nether -> Overworld an early Beat15sUpdate Delta in a pruned region is STILL blocked,
        //    AND 36,864 active Bases (4,096 queue + 8,192 waiting + 24,576 overflow) trigger 0 prune scans!
        try (V22ClientSyncState sync4 = new V22ClientSyncState(dir.resolve("sync-r11-pruned-dim.bin"), 0L)) {
            CdnClientSessionState s4 = new CdnClientSessionState(boot, sync4, 1);
            long nowMs = 400_000L;
            s4.onTick(0, 0, 4096, true, nowMs);

            // Force replay on 50,000 regions (rx = 10..234, rz = 10..234); farthest regions (e.g. 234, 222) get pruned!
            int farRx = 10 + (49_999 % 225);
            int farRz = 10 + (49_999 / 225);
            // Put targetVictim first at farthest coordinate (240, 240) so it is guaranteed pruned by farthest-first eviction!
            sync4.markBaseApplied(DIM, 240, 240, 0xAAAA_2400L);
            sync4.markDeltaApplied(DIM, 240 << 4, 240 << 4, 0xDDDD_2400L);
            s4.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(240, 240, 0xAAAA_2400L, new short[0], new long[0])));
            var vt = s4.pollNextLive(8192, nowMs);
            assertNotNull(vt);
            s4.onBaseFinished(vt, false, false, false, nowMs);

            long rSeq = 0x8800_0000L;
            for (int i = 0; i < 50_000; i++) {
                int rx = 10 + (i % 225);
                int rz = 10 + (i / 225);
                long bh = ++rSeq;
                sync4.markBaseApplied(DIM, rx, rz, bh);
                sync4.markDeltaApplied(DIM, rx << 4, rz << 4, bh ^ 0x1234L);
                s4.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rx, rz, bh, new short[0], new long[0])));
                var rt = s4.pollNextLive(8192, nowMs);
                assertNotNull(rt);
                s4.onBaseFinished(rt, false, false, false, nowMs);
            }
            assertEquals(1, s4.basePruneScanCount(),
                    "markPendingBaseReplayLocked MUST be step-throttled (1 scan across 50,001 forced replays)!");
            assertTrue(farRx >= 10 && farRz >= 10);

            // Switch Overworld -> Nether -> Overworld!
            s4.resetDimension(2, netherDim);
            s4.resetDimension(3, DIM);
            s4.onTick(240 << 4, 240 << 4, 8192, true, nowMs);

            // Early Beat15sUpdate Delta in pruned region (240, 240) BEFORE RegionSnap -> MUST BE BLOCKED!
            int victimCx = (240 << 4) + 1;
            int victimCz = (240 << 4) + 1;
            s4.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(victimCx, victimCz, 0xEEEE_2401L)));
            assertEquals(0, s4.queueSize(),
                    "syncState.needsBaseReplay MUST block pre-RegionSnap Delta beat on pruned region (240,240) after dim switch!");
            assertNull(s4.pollNextLive(8192, nowMs));

            // Brand-new unrelated pure-Delta region (6, 6) WITHOUT any prior RegionSnap MUST accept Beat15sUpdate Deltas!
            s4.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(97, 97, 0xDDDD_9797L)));
            var unannouncedPure = s4.pollNextLive(8192, nowMs);
            assertNotNull(unannouncedPure,
                    "Stationary player in pruned dimension MUST receive Beat15sUpdate Deltas for brand-new pure-Delta regions!");
            assertTrue(s4.tryCommitDeltaApplied(unannouncedPure));
            s4.onDeltaFinished(unannouncedPure, true, false, false, nowMs);

            // Pure-Delta RegionSnap(5, 5, 0L, [idx], [hash]) in same pruned dimension MUST also work normally!
            short slot80 = (short) CdnUrlSchema.localChunkIndex(80, 80);
            s4.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    5, 5, 0L, new short[]{slot80}, new long[]{0xDDDD_8080L})));
            var pureDelta = s4.pollNextLive(8192, nowMs);
            assertNotNull(pureDelta, "Confirmed 0L-Base RegionSnap MUST allow Deltas in pruned dimension!");
            assertTrue(s4.tryCommitDeltaApplied(pureDelta));
            s4.onDeltaFinished(pureDelta, true, false, false, nowMs);

            // And once RegionSnap(240, 240, base, [slot], [dHash]) arrives, Base repairs Voxy & unblocks Delta!
            short victimSlot = (short) CdnUrlSchema.localChunkIndex(victimCx, victimCz);
            s4.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    240, 240, 0xAAAA_2400L, new short[]{victimSlot}, new long[]{0xEEEE_2401L})));
            var repair240 = s4.pollNextLive(8192, nowMs);
            assertNotNull(repair240);
            assertTrue(repair240.isBase());
            assertTrue(s4.tryCommitBaseApplied(repair240));
            s4.onBaseFinished(repair240, true, false, false, nowMs);

            var unblocked240 = s4.pollNextLive(8192, nowMs);
            assertNotNull(unblocked240);
            assertFalse(unblocked240.isBase());
            assertTrue(s4.tryCommitDeltaApplied(unblocked240));
            s4.onDeltaFinished(unblocked240, true, false, false, nowMs);
            assertEquals(0xEEEE_2401L, sync4.getAppliedDeltaHash(DIM, victimCx, victimCz));
        }

        // [P2 #1]: 36,864 simultaneously active Bases (4,096 queue + 8,192 waitingForEngine + 24,576 overflow)
        //          MUST stay strictly below MAX_TRACKED_BASE_TARGETS (49,152) with 0 prune scans!
        try (V22ClientSyncState sync4b = new V22ClientSyncState(dir.resolve("sync-r11-36864-active.bin"), 0L)) {
            CdnClientSessionState s4b = new CdnClientSessionState(boot, sync4b, 1);
            long nowMs = 450_000L;
            s4b.onTick(0, 0, 8192, false, nowMs);

            long hAct = 0x9100_0000L;
            for (int i = 0; i < 8_192; i++) {
                int rx = (i % 128) - 64;
                int rz = (i / 128) - 64;
                s4b.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rx, rz, ++hAct, new short[0], new long[0])));
                for (int a = 0; a <= 8; a++) {
                    nowMs += 2_500L;
                    var wt = s4b.pollNextLive(8192, nowMs);
                    assertNotNull(wt);
                    s4b.onBaseFinished(wt, false, true, false, nowMs);
                }
            }
            assertEquals(8_192, s4b.waitingForEngineBaseCount());

            List<BridgeControlWire.RegionSnap> activeBatch = new ArrayList<>(1024);
            for (int i = 0; i < 4_096 + 24_576; i++) {
                int rx = 100 + (i % 200);
                int rz = 100 + (i / 200);
                activeBatch.add(new BridgeControlWire.RegionSnap(rx, rz, ++hAct, new short[0], new long[0]));
                if (activeBatch.size() == 1024) {
                    s4b.onRegionBaselineBatch(DIM, activeBatch);
                    activeBatch.clear();
                }
            }
            if (!activeBatch.isEmpty()) {
                s4b.onRegionBaselineBatch(DIM, activeBatch);
            }
            assertEquals(4_096, s4b.queueSize());
            assertEquals(8_192, s4b.waitingForEngineBaseCount());
            assertEquals(24_576, s4b.overflowBaseCount());
            assertEquals(36_864, s4b.trackedBaseTargetCount());
            assertEquals(0, s4b.basePruneScanCount(),
                    "36,864 active Bases MUST sit cleanly below MAX_TRACKED_BASE_TARGETS (49,152) with 0 prune scans!");
        }

        // 5. [P2 #2]: Old in-flight Base handed to sink + RegionSnap(targetBaseHash == 0L, [Delta D]) MUST hold
        //    Delta D in deferredDeltas until late onBaseFinished(!applied) exits sink, then apply Delta D cleanly
        //    with 0 duplicate downloads on subsequent RegionSnap(0L)!
        try (V22ClientSyncState sync5 = new V22ClientSyncState(dir.resolve("sync-r11-zero-base-sink.bin"), 0L)) {
            CdnClientSessionState s5 = new CdnClientSessionState(boot, sync5, 1);
            long nowMs = 500_000L;
            s5.onTick(0, 0, 256, true, nowMs);

            s5.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0xAAAA_0001L, new short[0], new long[0])));
            var oldBaseTask = s5.pollNextLive(256, nowMs);
            assertNotNull(oldBaseTask);
            assertTrue(s5.tryMarkHandedToSink(oldBaseTask));

            // RegionSnap(0L, [slot11 -> hashD]) arrives WHILE oldBaseTask is still writing in Voxy sink!
            short slot11 = (short) CdnUrlSchema.localChunkIndex(1, 1);
            long hashD = 0xDDDD_0101L;
            s5.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, 0L, new short[]{slot11}, new long[]{hashD})));

            assertEquals(0, s5.queueSize(),
                    "0L-snap Delta MUST wait in deferredDeltas while old in-flight Base is still in tasksHandedToSink!");
            assertEquals(hashD, s5.deferredDeltaHash(DIM, 1, 1));
            assertNull(s5.pollNextLive(256, nowMs));

            // Worker aborts oldBaseTask and calls onBaseFinished(!applied) -> releases Delta D + 255 clearColumns cleanly!
            assertFalse(s5.tryCommitBaseApplied(oldBaseTask));
            s5.onBaseFinished(oldBaseTask, false, false, false, nowMs);
            assertEquals(256, s5.queueSize());

            int realApplied = 0;
            int clearsApplied = 0;
            CdnClientSessionState.FetchTask released;
            while ((released = s5.pollNextLive(256, nowMs)) != null) {
                assertFalse(released.isBase());
                assertTrue(s5.tryMarkHandedToSink(released));
                if (released.isClearColumn()) {
                    assertTrue(s5.tryCommitDeltaCleared(released));
                    s5.onDeltaFinished(released, true, false, false, nowMs);
                    clearsApplied++;
                } else {
                    assertEquals(hashD, released.hash64());
                    assertTrue(s5.tryCommitDeltaApplied(released));
                    s5.onDeltaFinished(released, true, false, false, nowMs);
                    realApplied++;
                }
            }
            assertEquals(1, realApplied);
            assertEquals(255, clearsApplied);
            assertEquals(hashD, sync5.getAppliedDeltaHash(DIM, 1, 1));

            // Subsequent duplicate RegionSnap(0L, [slot11 -> hashD]) MUST schedule 0 duplicate downloads/clears!
            s5.onRegionBaselineBatch(DIM, List.of(new BridgeControlWire.RegionSnap(
                    0, 0, 0L, new short[]{slot11}, new long[]{hashD})));
            assertEquals(0, s5.queueSize(),
                    "Committed 0L-snap Delta MUST NOT be wiped by late oldBase callback or re-downloaded on duplicate snap!");
        }
    }

    @Test
    void sparseBaseReplayClearsDirtyAbsentSlotsAndOldBase404OrDimSwitchBarrierAndFullOverflowBaseDeltaStagingAndZeroBaseFarthestPruneAndDeferredRetryMeta(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r12-final-five-edge-cases-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);
        String netherDim = CdnLodFetcher.encodeClientDimension("minecraft:the_nether");

        // 1. [P1 #1]: End-to-end sparse Base replay MUST clear absent columns in copyDirtyOrAppliedSlotMask
        //    (writing empty 0-section List.of() to Voxy) while skipping all 253 clean absent columns!
        int presentSlot00 = CdnUrlSchema.localChunkIndex(0, 0);
        int dirtyAppliedSlot23 = CdnUrlSchema.localChunkIndex(2, 3);
        int dirtyPartialSlot45 = CdnUrlSchema.localChunkIndex(4, 5);
        long[] sparseBitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        sparseBitmap[presentSlot00 >>> 6] |= 1L << (presentSlot00 & 63);
        V22Codec.BaseColumn[] sparseCols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        sparseCols[presentSlot00] = new V22Codec.BaseColumn(List.of(
                new V22Codec.EncodedSection(
                        0, 4096, new int[]{1}, new long[0], 0, new int[]{0}, new long[0], 0, null, null)));
        V22Codec.EncodedBlob sparseBase = V22Codec.encodeBase(
                new V22Codec.BasePayload(
                        0, 0, -4, 19, true, sparseBitmap,
                        List.of("minecraft:plains", "minecraft:stone"), sparseCols),
                3);
        String sparseBasePath = CdnUrlSchema.basePath(id, DIM, 0, 0, sparseBase.hash64());

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext(sparseBasePath, ex -> {
            byte[] b = sparseBase.wireBytes();
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) {
                os.write(b);
            }
            ex.close();
        });
        server.start();
        try {
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));

            Path syncPath1 = dir.resolve("sync-r12-sparse-clear.bin");
            try (V22ClientSyncState preSync = new V22ClientSyncState(syncPath1, 0L)) {
                assertNull(preSync.copyDirtyOrAppliedSlotMask(DIM, 0, 0),
                        "Clean region MUST return null mask with zero allocation!");
                preSync.markBaseApplied(DIM, 0, 0, sparseBase.hash64());
                assertNull(preSync.copyDirtyOrAppliedSlotMask(DIM, 0, 0));

                preSync.markDeltaApplied(DIM, 2, 3, 0xDDDD_0203L);
                preSync.invalidateDelta(DIM, 4, 5);
                long[] maskBefore = preSync.copyDirtyOrAppliedSlotMask(DIM, 0, 0);
                assertNotNull(maskBefore);
                assertTrue((maskBefore[dirtyAppliedSlot23 >>> 6] & (1L << (dirtyAppliedSlot23 & 63))) != 0L);
                assertTrue((maskBefore[dirtyPartialSlot45 >>> 6] & (1L << (dirtyPartialSlot45 & 63))) != 0L);
                assertEquals(0L, maskBefore[presentSlot00 >>> 6] & (1L << (presentSlot00 & 63)));
                preSync.flushIfDirty(syncPath1);
            }

            java.util.concurrent.ConcurrentHashMap<Long, Integer> writtenSectionCounts =
                    new java.util.concurrent.ConcurrentHashMap<>();
            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
                 CdnLodFetcher fetcher = new CdnLodFetcher(ingester, ignored -> syncPath1)) {
                ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ingester.columnWriteObserverForTest = (cx, cz, sections) ->
                        writtenSectionCounts.put(CdnUrlSchema.packCoords(cx, cz), sections.size());

                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                // Same-Base RegionSnap with NO deltas revokes both (2, 3) and (4, 5) -> forces sparse Base replay!
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, sparseBase.hash64(), new short[0], new long[0]))));

                long deadline = System.currentTimeMillis() + 5_000L;
                while (fetcher.basesFetched() < 1L && System.currentTimeMillis() < deadline) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(10);
                }
                assertEquals(1L, fetcher.basesFetched());
                assertEquals(3L, ingester.ingestedColumns(),
                        "Sparse Base replay MUST write 1 present column + 2 dirty absent columns (skipping 253 clean absent columns)!");
                assertEquals(1, writtenSectionCounts.get(CdnUrlSchema.packCoords(0, 0)),
                        "Present column (0,0) MUST write its 1 non-air section!");
                assertEquals(0, writtenSectionCounts.get(CdnUrlSchema.packCoords(2, 3)),
                        "Absent applied-Delta column (2,3) MUST be cleared with 0 sections!");
                assertEquals(0, writtenSectionCounts.get(CdnUrlSchema.packCoords(4, 5)),
                        "Absent dirty-Delta column (4,5) MUST be cleared with 0 sections!");
                assertNull(fetcher.activeSyncState().copyDirtyOrAppliedSlotMask(DIM, 0, 0),
                        "markBaseApplied MUST clear all dirtyDeltaSlots so subsequent mask is null!");
            }
        } finally {
            server.stop(0);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }

        // 2. [P1 #2]: Local non-zero Base A + target Base B != A that 404s before sink OR switches dimensions
        //    MUST invalidate Base A & mark pendingBaseReplayRegions so early Beat Deltas NEVER write onto stale A
        //    (while in-epoch Base A -> B -> A revert still requires 0 Base re-downloads)!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-r12-old-base-a.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 200_000L;
            s2.onTick(0, 0, 256, true, nowMs);

            long baseA = 0xAAAA_1001L;
            long baseB = 0xBBBB_2002L;
            sync2.markBaseApplied(DIM, 0, 0, baseA);
            sync2.markBaseApplied(DIM, 1, 0, baseA);
            sync2.markBaseApplied(DIM, 2, 0, baseA);

            // In-epoch A -> B -> A revert on (2, 0) MUST still need 0 Base fetches!
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(2, 0, baseB, new short[0], new long[0])));
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(2, 0, baseA, new short[0], new long[0])));
            assertEquals(0, s2.queueSize(), "In-epoch A -> B -> A revert MUST still skip re-downloading A!");

            // Sub-case 2a: (0, 0) target B 404s before touching sink; Sub-case 2b: (1, 0) target B sits queued across dim switch!
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseB, new short[0], new long[0]),
                    new BridgeControlWire.RegionSnap(1, 0, baseB, new short[0], new long[0])));
            var task00 = s2.pollNextLive(256, nowMs);
            assertNotNull(task00);
            assertEquals(0, task00.x());
            s2.onBaseFinished(task00, false, false, false, nowMs); // 404 permanent drop!
            assertEquals(0L, sync2.getBaseHash(DIM, 0, 0),
                    "404 on Base B MUST invalidate stale non-zero Base A in syncState!");

            // Switch Overworld -> Nether -> Overworld while (1, 0) still had unapplied Base B queued!
            s2.resetDimension(2, netherDim);
            s2.resetDimension(3, DIM);
            s2.onTick(0, 0, 256, true, nowMs);
            assertEquals(0L, sync2.getBaseHash(DIM, 1, 0),
                    "resetDimension MUST invalidate stale non-zero Base A when unapplied Base B was pending!");

            // Early Beat15sUpdate Deltas for (0, 0) and (1, 0) arriving BEFORE RegionSnap MUST BE BLOCKED!
            s2.onBeat15sUpdate(DIM, List.of(), List.of(
                    new BridgeControlWire.DeltaItem(1, 1, 0xDDDD_0101L),
                    new BridgeControlWire.DeltaItem(17, 1, 0xDDDD_1701L)));
            assertEquals(0, s2.queueSize(),
                    "Early Beat Deltas after 404 / dim-switch MUST NOT bypass barrier onto stale Base A!");
            assertNull(s2.pollNextLive(256, nowMs));
        }

        // 3. [P1 #3]: Full queue (4,096) + full overflowBases (24,576) 503 Base retry (stagedRetryBases) keeps 0 loss
        //    & intact deferredDeltas; AND full queue (4,096) + full overflowDeltas (65,536) waitingForEngineDelta new-hash keeps 0 loss!
        try (V22ClientSyncState sync3a = new V22ClientSyncState(dir.resolve("sync-r12-staged-base.bin"), 0L)) {
            CdnClientSessionState s3a = new CdnClientSessionState(boot, sync3a, 1);
            long nowMs = 300_000L;
            s3a.onTick(0, 0, 8192, true, nowMs);

            short[] depSlots = {1, 2};
            long[] depHashes = {0xDDDD_0001L, 0xDDDD_0002L};
            s3a.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0xBBBB_0001L, depSlots, depHashes)));
            var inFlightBase00 = s3a.pollNextLive(8192, nowMs);
            assertNotNull(inFlightBase00);
            assertTrue(inFlightBase00.isBase());

            // Fill ALL 4,096 queue slots + ALL 24,576 overflowBases slots = 28,672 other Bases!
            List<BridgeControlWire.RegionSnap> fill28672 = new ArrayList<>(1024);
            long bSeq = 0x4100_0000L;
            for (int i = 0; i < 4_096 + 24_576; i++) {
                int rx = 5 + (i % 180);
                int rz = 5 + (i / 180);
                fill28672.add(new BridgeControlWire.RegionSnap(rx, rz, ++bSeq, new short[0], new long[0]));
                if (fill28672.size() == 1024) {
                    s3a.onRegionBaselineBatch(DIM, fill28672);
                    fill28672.clear();
                }
            }
            if (!fill28672.isEmpty()) {
                s3a.onRegionBaselineBatch(DIM, fill28672);
            }
            assertEquals(4_096, s3a.queueSize());
            assertEquals(24_576, s3a.overflowBaseCount());

            // In-flight Base (0, 0) fails with HTTP 503 (retryableFailure = true) under double-full Base capacity!
            s3a.onBaseFinished(inFlightBase00, false, false, true, nowMs);
            assertEquals(4_096, s3a.queueSize());
            assertEquals(24_576, s3a.overflowBaseCount(), "overflowBases MUST NOT be pruned on 503 Base retry!");
            assertEquals(1, s3a.stagedRetryBaseCount(), "Retrying Base MUST stage losslessly into stagedRetryBases!");
            assertEquals(2, s3a.deferredDeltaTotalCount(),
                    "Dependent deferredDeltas of staged retry Base MUST remain 100% intact!");

            int basesApplied = 0;
            int deltasApplied = 0;
            nowMs += 2_500L;
            CdnClientSessionState.FetchTask t;
            while ((t = s3a.pollNextLive(8192, nowMs)) != null) {
                if (t.isBase()) {
                    assertTrue(s3a.tryCommitBaseApplied(t));
                    s3a.onBaseFinished(t, true, false, false, nowMs);
                    basesApplied++;
                } else {
                    assertTrue(s3a.tryCommitDeltaApplied(t));
                    s3a.onDeltaFinished(t, true, false, false, nowMs);
                    deltasApplied++;
                }
            }
            assertEquals(1 + 4_096 + 24_576, basesApplied,
                    "ALL 28,673 Bases (including staged 503 retry) MUST apply with 0 dropped Bases!");
            assertEquals(2, deltasApplied,
                    "Both dependent deferredDeltas of Base (0,0) MUST release and apply after Base (0,0) commits!");
        }

        try (V22ClientSyncState sync3b = new V22ClientSyncState(dir.resolve("sync-r12-accepted-delta.bin"), 0L)) {
            CdnClientSessionState s3b = new CdnClientSessionState(boot, sync3b, 1);
            long nowMs = 350_000L;
            s3b.onTick(0, 0, 4096, false, nowMs);

            // Park Delta (0, 0) in waitingForEngineDeltas
            s3b.announceDelta(s3b.dimEpoch, DIM, 0, 0, 0xDDDD_0001L);
            for (int a = 0; a <= 8; a++) {
                nowMs += 2_500L;
                var wt = s3b.pollNextLive(4096, nowMs);
                assertNotNull(wt);
                s3b.onDeltaFinished(wt, false, true, false, nowMs);
            }
            assertEquals(1, s3b.waitingForEngineDeltaCount());

            // Fill ALL 4,096 queue slots + ALL 65,536 overflowDeltas slots = 69,632 other Deltas!
            long dSeq = 0x5100_0000L;
            for (int i = 0; i < 4_096 + 65_536; i++) {
                int cx = 5 + (i % 270);
                int cz = -135 + (i / 270);
                s3b.announceDelta(s3b.dimEpoch, DIM, cx, cz, ++dSeq);
            }
            assertEquals(4_096, s3b.queueSize());
            assertEquals(65_536, s3b.overflowDeltaCount());

            // Already-accepted waitingForEngineDelta (0, 0) receives NEW hash -> MUST stage into deferredDeltas with 0 loss!
            long newHash00 = 0xDDDD_0002L;
            s3b.announceDelta(s3b.dimEpoch, DIM, 0, 0, newHash00);
            assertEquals(0, s3b.waitingForEngineDeltaCount());
            assertEquals(4_096, s3b.queueSize());
            assertEquals(65_536, s3b.overflowDeltaCount(),
                    "New hash on accepted waitingForEngineDelta MUST NOT evict/prune full overflowDeltas!");
            assertEquals(1, s3b.deferredDeltaTotalCount());

            nowMs += 100L;
            s3b.onTick(0, 0, 4096, true, nowMs);
            int applied = 0;
            CdnClientSessionState.FetchTask dt;
            while ((dt = s3b.pollNextLive(4096, nowMs)) != null) {
                assertTrue(s3b.tryCommitDeltaApplied(dt));
                s3b.onDeltaFinished(dt, true, false, false, nowMs);
                applied++;
            }
            assertEquals(1 + 4_096 + 65_536, applied,
                    "ALL 69,633 Deltas (including updated waitingForEngineDelta) MUST apply with 0 loss!");
            assertEquals(newHash00, sync3b.getAppliedDeltaHash(DIM, 0, 0));
        }

        // 4. [P2 #1]: confirmedZeroBaseRegions exceeding 49,152 MUST evict farthest-first so the earliest-confirmed
        //    in-view pure-Delta region (0, 0) is NEVER evicted and continues accepting Beat15sUpdate Deltas!
        try (V22ClientSyncState sync4 = new V22ClientSyncState(dir.resolve("sync-r12-zero-prune.bin"), 0L)) {
            CdnClientSessionState s4 = new CdnClientSessionState(boot, sync4, 1);
            long nowMs = 400_000L;
            s4.onTick(8, 8, 2048, true, nowMs);

            // Trigger dimsWithPrunedReplayRegions on DIM via >49,152 failed Bases, then resetDimension back to DIM
            long fSeq = 0x6100_0000L;
            for (int i = 0; i < 50_000; i++) {
                int rx = 20 + (i % 225);
                int rz = 20 + (i / 225);
                s4.onRegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(rx, rz, ++fSeq, new short[0], new long[0])));
                var ft = s4.pollNextLive(8192, nowMs);
                assertNotNull(ft);
                s4.onBaseFinished(ft, false, false, false, nowMs);
            }
            s4.resetDimension(2, netherDim);
            s4.resetDimension(3, DIM);
            s4.onTick(8, 8, 2048, true, nowMs);

            // Confirm in-view pure-Delta region (0, 0) FIRST, then 50,000 far pure-Delta regions!
            s4.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0])));
            List<BridgeControlWire.RegionSnap> farZeroSnaps = new ArrayList<>(1024);
            for (int i = 0; i < 50_000; i++) {
                int rx = 20 + (i % 225);
                int rz = 20 + (i / 225);
                farZeroSnaps.add(new BridgeControlWire.RegionSnap(rx, rz, 0L, new short[0], new long[0]));
                if (farZeroSnaps.size() == 1024) {
                    s4.onRegionBaselineBatch(DIM, farZeroSnaps);
                    farZeroSnaps.clear();
                }
            }
            if (!farZeroSnaps.isEmpty()) {
                s4.onRegionBaselineBatch(DIM, farZeroSnaps);
            }

            // Earliest-confirmed in-view pure-Delta region (0, 0) MUST still accept Beat15sUpdate Deltas!
            s4.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(2, 2, 0xDDDD_0202L)));
            assertEquals(1, s4.queueSize(),
                    "Farthest-first confirmedZeroBaseRegions pruning MUST preserve in-view pure-Delta region (0,0)!");
            var nearPure = s4.pollNextLive(2048, nowMs);
            assertNotNull(nearPure);
            assertEquals(2, nearPure.x());
            assertEquals(2, nearPure.z());
        }

        // 5. [P2 #2]: Queued 503-retrying Delta absorbed into deferredDeltas by RegionSnap(B) and released when B
        //    reverts to already-applied A MUST retain its original attempt > 0 and readyAtMs backoff!
        try (V22ClientSyncState sync5 = new V22ClientSyncState(dir.resolve("sync-r12-queued-def-meta.bin"), 0L)) {
            CdnClientSessionState s5 = new CdnClientSessionState(boot, sync5, 1);
            long nowMs = 500_000L;
            s5.onTick(0, 0, 256, true, nowMs);

            long baseA = 0xAAAA_5001L;
            long baseB = 0xBBBB_5002L;
            long hashD = 0xDDDD_5022L;
            short slot22 = (short) CdnUrlSchema.localChunkIndex(2, 2);
            sync5.markBaseApplied(DIM, 0, 0, baseA);

            s5.announceDelta(s5.dimEpoch, DIM, 2, 2, hashD);
            var try0 = s5.pollNextLive(256, nowMs);
            assertNotNull(try0);
            s5.onDeltaFinished(try0, false, false, true, nowMs); // attempt -> 1, readyAtMs -> nowMs + 100
            long expectedReadyAt = nowMs + 100L;
            assertEquals(1, s5.queueSize());

            // RegionSnap(B) absorbs cooling-down queued Delta (2, 2) into deferredDeltas, then reverts B -> A!
            s5.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseB, new short[]{slot22}, new long[]{hashD})));
            assertEquals(hashD, s5.deferredDeltaHash(DIM, 2, 2));
            s5.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseA, new short[]{slot22}, new long[]{hashD})));

            assertNull(s5.pollNextLive(256, nowMs + 50L),
                    "Delta released from deferredDeltas on B->A revert MUST retain its readyAtMs cooldown!");
            var retry1 = s5.pollNextLive(256, expectedReadyAt);
            assertNotNull(retry1);
            assertFalse(retry1.isBase());
            assertEquals(1, retry1.attempt(),
                    "Delta absorbed from queue into deferredDeltas and released on B->A revert MUST retain attempt == 1!");
            assertEquals(expectedReadyAt, retry1.readyAtMs());
        }
    }

    @Test
    void sparseBaseRevertClearsOldBaseColumnAndPureDeltaZeroHttpClearAndSessionRebuildBarrierAndStagedBaseNewHashAndSatisfiedWaiterDedupeAndAppliedBaseKeepsDeltaBackoff(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r13-final-six-edge-cases-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 16, true);

        // 1. [P1 #1] & 2. [P1 #2]:
        //    - Base B writes unique column (7, 9), then reverts to sparse Base A (absent at (7, 9), 0 Deltas) ->
        //      copyDirtyOrAppliedSlotMask(..., A) returns all-1s mask and clears (7, 9) to 0 sections!
        //    - Pure-Delta region (1, 0) (baseHash64 == 0L) applies column (18, 2), then receives RegionSnap(0L, []) ->
        //      dispatches 0-HTTP clearColumn task (with RETRYABLE_NOT_READY retry) and clears (18, 2) + syncState!
        int slot00 = CdnUrlSchema.localChunkIndex(0, 0);
        int slot79 = CdnUrlSchema.localChunkIndex(7, 9);
        var stoneSec = new V22Codec.EncodedSection(
                0, 4096, new int[]{1}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        List<String> dict = List.of("minecraft:plains", "minecraft:stone");

        long[] bitmapB = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        bitmapB[slot00 >>> 6] |= 1L << (slot00 & 63);
        bitmapB[slot79 >>> 6] |= 1L << (slot79 & 63);
        V22Codec.BaseColumn[] colsB = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        colsB[slot00] = new V22Codec.BaseColumn(List.of(stoneSec));
        colsB[slot79] = new V22Codec.BaseColumn(List.of(stoneSec));
        V22Codec.EncodedBlob baseB = V22Codec.encodeBase(
                new V22Codec.BasePayload(0, 0, -4, 19, true, bitmapB, dict, colsB), 3);

        long[] bitmapA = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        bitmapA[slot00 >>> 6] |= 1L << (slot00 & 63);
        V22Codec.BaseColumn[] colsA = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        colsA[slot00] = new V22Codec.BaseColumn(List.of(stoneSec));
        V22Codec.EncodedBlob sparseBaseA = V22Codec.encodeBase(
                new V22Codec.BasePayload(0, 0, -4, 19, true, bitmapA, dict, colsA), 3);

        V22Codec.EncodedBlob pureDelta182 = V22Codec.encodeDelta(
                new V22Codec.ColumnPayload(18, 2, -4, 19, true, dict, List.of(stoneSec)), 3);

        AtomicInteger httpHits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext(CdnUrlSchema.basePath(id, DIM, 0, 0, baseB.hash64()), ex -> {
            httpHits.incrementAndGet();
            byte[] b = baseB.wireBytes();
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) {
                os.write(b);
            }
            ex.close();
        });
        server.createContext(CdnUrlSchema.basePath(id, DIM, 0, 0, sparseBaseA.hash64()), ex -> {
            httpHits.incrementAndGet();
            byte[] b = sparseBaseA.wireBytes();
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) {
                os.write(b);
            }
            ex.close();
        });
        server.createContext(CdnUrlSchema.deltaPath(id, DIM, 18, 2, pureDelta182.hash64()), ex -> {
            httpHits.incrementAndGet();
            byte[] b = pureDelta182.wireBytes();
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) {
                os.write(b);
            }
            ex.close();
        });
        server.start();
        try {
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));

            AtomicLong fakeClock = new AtomicLong(100_000L);
            java.util.concurrent.ConcurrentHashMap<Long, Integer> lastSectionCountByCol =
                    new java.util.concurrent.ConcurrentHashMap<>();
            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
                 CdnLodFetcher fetcher = new CdnLodFetcher(ingester, ignored -> dir.resolve("sync-r13-e2e.bin"))) {
                fetcher.millisClock = fakeClock::get;
                ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ingester.columnWriteObserverForTest = (cx, cz, sections) ->
                        lastSectionCountByCol.put(CdnUrlSchema.packCoords(cx, cz), sections.size());

                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));

                // Step 1a: Ingest Base B (writes (0,0) and (7,9) with 1 section each)
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, baseB.hash64(), new short[0], new long[0]))));
                long dl1 = System.currentTimeMillis() + 5_000L;
                while (fetcher.basesFetched() < 1L && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(10);
                }
                assertEquals(1L, fetcher.basesFetched());
                assertEquals(1, lastSectionCountByCol.get(CdnUrlSchema.packCoords(7, 9)));
                assertArrayEquals(
                        new long[]{-1L, -1L, -1L, -1L},
                        fetcher.activeSyncState().copyDirtyOrAppliedSlotMask(DIM, 0, 0, sparseBaseA.hash64()),
                        "Transitioning from non-zero Base B to different Base A MUST return all-1s clear mask!");

                // Step 1b: Revert region (0, 0) to sparse Base A (where (7, 9) is absent and had 0 Deltas!)
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(0, 0, sparseBaseA.hash64(), new short[0], new long[0]))));
                long dl2 = System.currentTimeMillis() + 5_000L;
                while (fetcher.basesFetched() < 2L && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(10);
                }
                assertEquals(2L, fetcher.basesFetched());
                assertEquals(0, lastSectionCountByCol.get(CdnUrlSchema.packCoords(7, 9)),
                        "Sparse Base A MUST clear column (7,9) left behind by prior Base B!");

                // Step 2a: Pure-Delta region (1, 0) applies column (18, 2)
                short slot182 = (short) CdnUrlSchema.localChunkIndex(18, 2);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(
                                1, 0, 0L, new short[]{slot182}, new long[]{pureDelta182.hash64()}))));
                long dl3 = System.currentTimeMillis() + 5_000L;
                while (fetcher.deltasFetched() < 1L && System.currentTimeMillis() < dl3) {
                    fetcher.tick(DIM, 18, 2, 64);
                    Thread.sleep(10);
                }
                assertEquals(1L, fetcher.deltasFetched());
                assertEquals(1, lastSectionCountByCol.get(CdnUrlSchema.packCoords(18, 2)));
                int hitsBeforeClear = httpHits.get();

                // Step 2b: Revoke (18, 2) via RegionSnap(1, 0, 0L, [], []): first clear attempt returns RETRYABLE_NOT_READY,
                // second attempt succeeds with 0 HTTP requests!
                var failFirstClear = new java.util.concurrent.atomic.AtomicBoolean(true);
                ingester.voxyWriteOverrideForTest = eid ->
                        failFirstClear.compareAndSet(true, false)
                                ? CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY
                                : CdnLodFetcher.IngestOutcome.APPLIED;

                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(1, 0, 0L, new short[0], new long[0]))));
                long dl4 = System.currentTimeMillis() + 5_000L;
                while (fetcher.activeSyncState().hasDirtyOrAppliedDelta(DIM, 18, 2)
                        && System.currentTimeMillis() < dl4) {
                    fakeClock.addAndGet(300L);
                    fetcher.tick(DIM, 18, 2, 64);
                    Thread.sleep(10);
                }
                assertEquals(hitsBeforeClear, httpHits.get(),
                        "Pure-Delta clearColumn task MUST execute locally with 0 HTTP requests!");
                assertTrue(fetcher.sinkNotReadyRetriesForTest() >= 1L,
                        "clearColumn task MUST retry cleanly on RETRYABLE_NOT_READY!");
                assertEquals(0, lastSectionCountByCol.get(CdnUrlSchema.packCoords(18, 2)),
                        "Revoked pure-Delta column (18,2) MUST be cleared to 0 sections in Voxy!");
                assertFalse(fetcher.activeSyncState().hasDirtyOrAppliedDelta(DIM, 18, 2),
                        "markDeltaCleared MUST remove both appliedDeltas and dirtyDeltaSlots!");
            }
        } finally {
            server.stop(0);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }

        // 3. [P1 #3]: Session rebuild (brand-new CdnClientSessionState + v22-sync.bin reload!) after Base B 404
        //    MUST preserve syncState.needsBaseReplay barrier against early Beat15sUpdate Deltas!
        Path sessionSyncPath = dir.resolve("sync-r13-session-rebuild.bin");
        long bOld = 0xAAAA_3001L;
        long bNew = 0xBBBB_3002L;
        try (V22ClientSyncState sync3a = new V22ClientSyncState(sessionSyncPath, 0L)) {
            CdnClientSessionState s3a = new CdnClientSessionState(boot, sync3a, 1);
            long nowMs = 300_000L;
            s3a.onTick(0, 0, 256, true, nowMs);
            sync3a.markBaseApplied(DIM, 0, 0, bOld);

            s3a.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, bNew, new short[0], new long[0])));
            var tB = s3a.pollNextLive(256, nowMs);
            assertNotNull(tB);
            s3a.onBaseFinished(tB, false, false, false, nowMs); // 404 drop!
            assertTrue(sync3a.needsBaseReplay(DIM, 0, 0));
            sync3a.flushIfDirty(sessionSyncPath);
        }

        try (V22ClientSyncState sync3b = new V22ClientSyncState(sessionSyncPath, 0L)) {
            assertTrue(sync3b.needsBaseReplay(DIM, 0, 0),
                    "needsBaseReplay MUST survive v22-sync.bin disk reload across reconnects!");
            // Brand-new CdnClientSessionState (empty pendingBaseReplayRegions!) sharing sync3b
            CdnClientSessionState s3b = new CdnClientSessionState(boot, sync3b, 10);
            long nowMs = 305_000L;
            s3b.onTick(0, 0, 256, true, nowMs);

            // Early Beat15sUpdate Delta BEFORE RegionSnap -> MUST BE BLOCKED by sync3b.needsBaseReplay!
            s3b.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(1, 1, 0xDDDD_0101L)));
            assertEquals(0, s3b.queueSize(),
                    "Rebuilt CdnClientSessionState MUST block pre-RegionSnap Delta via syncState.needsBaseReplay!");

            // RegionSnap arrives -> Base commits -> clears needsBaseReplay -> Delta unblocks!
            short slot11 = (short) CdnUrlSchema.localChunkIndex(1, 1);
            s3b.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, bNew, new short[]{slot11}, new long[]{0xDDDD_0101L})));
            var bt = s3b.pollNextLive(256, nowMs);
            assertNotNull(bt);
            assertTrue(bt.isBase());
            assertTrue(s3b.tryCommitBaseApplied(bt));
            s3b.onBaseFinished(bt, true, false, false, nowMs);
            assertFalse(sync3b.needsBaseReplay(DIM, 0, 0));

            var dt = s3b.pollNextLive(256, nowMs);
            assertNotNull(dt);
            assertFalse(dt.isBase());
            assertTrue(s3b.tryCommitDeltaApplied(dt));
            s3b.onDeltaFinished(dt, true, false, false, nowMs);
            assertEquals(0xDDDD_0101L, sync3b.getAppliedDeltaHash(DIM, 1, 1));
        }

        // 4. [P1 #4]: Double-full Base capacity (queue 4,096 + overflowBases 24,576) + Base in stagedRetryBases
        //    receiving NEW hash B1 -> B2 MUST conserve all 28,673 Bases & dependent deferredDeltas!
        try (V22ClientSyncState sync4 = new V22ClientSyncState(dir.resolve("sync-r13-staged-new-hash.bin"), 0L)) {
            CdnClientSessionState s4 = new CdnClientSessionState(boot, sync4, 1);
            long nowMs = 400_000L;
            s4.onTick(0, 0, 8192, true, nowMs);

            short[] slots = {1, 2};
            long[] dHashes = {0xDDDD_4001L, 0xDDDD_4002L};
            s4.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0xBBBB_4001L, slots, dHashes)));
            var inFlightB1 = s4.pollNextLive(8192, nowMs);
            assertNotNull(inFlightB1);

            List<BridgeControlWire.RegionSnap> fillBases = new ArrayList<>(1024);
            long bSeq = 0x4200_0000L;
            for (int i = 0; i < 4_096 + 24_576; i++) {
                int rx = 5 + (i % 180);
                int rz = 5 + (i / 180);
                fillBases.add(new BridgeControlWire.RegionSnap(rx, rz, ++bSeq, new short[0], new long[0]));
                if (fillBases.size() == 1024) {
                    s4.onRegionBaselineBatch(DIM, fillBases);
                    fillBases.clear();
                }
            }
            if (!fillBases.isEmpty()) {
                s4.onRegionBaselineBatch(DIM, fillBases);
            }
            s4.onBaseFinished(inFlightB1, false, false, true, nowMs);
            assertEquals(1, s4.stagedRetryBaseCount());
            assertEquals(24_576, s4.overflowBaseCount());

            // Staged Base (0, 0) receives NEW hash B2 while queue + overflowBases are STILL double-full!
            long baseB2 = 0xBBBB_4002L;
            s4.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, baseB2, slots, dHashes)));
            assertEquals(4_096, s4.queueSize());
            assertEquals(24_576, s4.overflowBaseCount(),
                    "Replacing stagedRetryBase hash MUST NOT evict or prune full overflowBases!");
            assertEquals(1, s4.stagedRetryBaseCount());
            assertEquals(2, s4.deferredDeltaTotalCount());

            int basesApplied = 0;
            int deltasApplied = 0;
            nowMs += 2_500L;
            CdnClientSessionState.FetchTask t;
            while ((t = s4.pollNextLive(8192, nowMs)) != null) {
                if (t.isBase()) {
                    assertTrue(s4.tryCommitBaseApplied(t));
                    s4.onBaseFinished(t, true, false, false, nowMs);
                    basesApplied++;
                } else {
                    assertTrue(s4.tryCommitDeltaApplied(t));
                    s4.onDeltaFinished(t, true, false, false, nowMs);
                    deltasApplied++;
                }
            }
            assertEquals(1 + 4_096 + 24_576, basesApplied);
            assertEquals(2, deltasApplied);
            assertEquals(baseB2, sync4.getBaseHash(DIM, 0, 0));
        }

        // 5. [P1 #5]: Double-full Delta capacity (queue 4,096 + overflowDeltas 65,536) + engine ready + duplicate
        //    same-hash announceDelta on satisfied waitingForEngineDeltas entry MUST conserve all 69,633 Deltas!
        try (V22ClientSyncState sync5 = new V22ClientSyncState(dir.resolve("sync-r13-waiter-dedupe.bin"), 0L)) {
            CdnClientSessionState s5 = new CdnClientSessionState(boot, sync5, 1);
            long nowMs = 500_000L;
            s5.onTick(0, 0, 4096, false, nowMs);

            // Park far Delta (300, 300) in waitingForEngineDeltas
            long waitHash = 0xDDDD_9300L;
            s5.announceDelta(s5.dimEpoch, DIM, 300, 300, waitHash);
            for (int a = 0; a <= 8; a++) {
                nowMs += 2_500L;
                var wt = s5.pollNextLive(4096, nowMs);
                assertNotNull(wt);
                s5.onDeltaFinished(wt, false, true, false, nowMs);
            }
            assertEquals(1, s5.waitingForEngineDeltaCount());

            // Fill queue (4,096) + overflowDeltas (65,536) with nearer Deltas in [-135..134, -135..123]
            long dSeq = 0x6200_0000L;
            for (int i = 0; i < 4_096 + 65_536; i++) {
                int cx = (i % 270) - 135;
                int cz = (i / 270) - 135;
                s5.announceDelta(s5.dimEpoch, DIM, cx, cz, ++dSeq);
            }
            assertEquals(4_096, s5.queueSize());
            assertEquals(65_536, s5.overflowDeltaCount());

            // Engine becomes ready: far (300, 300) cannot preempt nearer queue, so it stays in waitingForEngineDeltas
            // with isEngineWaitSatisfiedLocked == true!
            nowMs += 100L;
            s5.onTick(0, 0, 4096, true, nowMs);
            assertEquals(1, s5.waitingForEngineDeltaCount());

            // Duplicate same-hash announceDelta on (300, 300) -> MUST stage into deferredDeltas with 0 pruned Deltas!
            s5.announceDelta(s5.dimEpoch, DIM, 300, 300, waitHash);
            assertEquals(0, s5.waitingForEngineDeltaCount());
            assertEquals(4_096, s5.queueSize());
            assertEquals(65_536, s5.overflowDeltaCount(),
                    "Duplicate same-hash announce on satisfied waitingForEngineDelta MUST NOT prune overflowDeltas!");
            assertEquals(1, s5.deferredDeltaTotalCount());

            int applied = 0;
            CdnClientSessionState.FetchTask dt;
            while ((dt = s5.pollNextLive(4096, nowMs)) != null) {
                assertTrue(s5.tryCommitDeltaApplied(dt));
                s5.onDeltaFinished(dt, true, false, false, nowMs);
                applied++;
            }
            assertEquals(1 + 4_096 + 65_536, applied);
            assertEquals(waitHash, sync5.getAppliedDeltaHash(DIM, 300, 300));
        }

        // 6. [P2 #1]: Queued 503-retrying Delta absorbed into deferredDeltas by Base B MUST retain attempt > 0
        //    and readyAtMs cooldown even when Base B SUCCEEDS (baseJustAppliedToEngine == true)!
        try (V22ClientSyncState sync6 = new V22ClientSyncState(dir.resolve("sync-r13-base-applied-backoff.bin"), 0L)) {
            CdnClientSessionState s6 = new CdnClientSessionState(boot, sync6, 1);
            long nowMs = 600_000L;
            s6.onTick(0, 0, 256, true, nowMs);

            long hashD = 0xDDDD_6022L;
            short slot22 = (short) CdnUrlSchema.localChunkIndex(2, 2);
            sync6.markBaseApplied(DIM, 0, 0, 0xAAAA_6001L);

            s6.announceDelta(s6.dimEpoch, DIM, 2, 2, hashD);
            var try0 = s6.pollNextLive(256, nowMs);
            assertNotNull(try0);
            s6.onDeltaFinished(try0, false, false, true, nowMs); // attempt -> 1, readyAtMs -> nowMs + 100
            long expectedReadyAt = nowMs + 100L;

            // Base B absorbs cooling-down Delta (2, 2), then Base B SUCCEEDS and commits at nowMs + 20!
            s6.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0xBBBB_6002L, new short[]{slot22}, new long[]{hashD})));
            var baseTask = s6.pollNextLive(256, nowMs + 20L);
            assertNotNull(baseTask);
            assertTrue(baseTask.isBase());
            assertTrue(s6.tryCommitBaseApplied(baseTask));
            s6.onBaseFinished(baseTask, true, false, false, nowMs + 20L);

            assertNull(s6.pollNextLive(256, nowMs + 50L),
                    "Base B APPLIED release MUST NOT clear HTTP 503 readyAtMs cooldown of unchanged Delta!");
            var retry1 = s6.pollNextLive(256, expectedReadyAt);
            assertNotNull(retry1);
            assertFalse(retry1.isBase());
            assertEquals(1, retry1.attempt(),
                    "Base B APPLIED release MUST preserve HTTP 503 attempt == 1 of unchanged Delta!");
            assertEquals(expectedReadyAt, retry1.readyAtMs());
        }
    }

    @Test
    void nonZeroBaseToZeroSnapClearsAll256AndNewBaseRevokesClearColumnAndDoubleFullClearWaiterAndFullHeightClearAndSameIdentityBootstrapReuseAndCorruptSyncFileAndFailClosedDefaultSink(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r14-final-closure-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 4, true);

        // 1. [P1 #1]: Non-zero Base B (only Base written, zero Deltas) -> RegionSnap(0L, []) MUST mark all 256
        //    slots dirty and dispatch 256 0-HTTP clearColumn tasks that wipe Voxy completely to air!
        var baseB = makeBase(0, 0, 5, 6);
        AtomicInteger httpHits1 = new AtomicInteger();
        var server1 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String pathB = CdnUrlSchema.basePath(id, DIM, 0, 0, baseB.hash64());
            server1.createContext("/", ex -> {
                httpHits1.incrementAndGet();
                String p = ex.getRequestURI().getPath();
                if (p.equals(pathB)) {
                    byte[] body = baseB.wireBytes();
                    ex.sendResponseHeaders(200, body.length);
                    try (var os = ex.getResponseBody()) {
                        os.write(body);
                    }
                } else {
                    ex.sendResponseHeaders(404, -1);
                    ex.close();
                }
            });
            server1.start();
            int port = server1.getAddress().getPort();
            VoxyVelocityLifecycleBridge.onDisconnect();
            VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L);
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));

            var clearedCoords = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
                ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ingester.sessionReadyOverrideForTest = eid -> true;
                ingester.columnWriteObserverForTest = (cx, cz, sections) -> {
                    if (sections.isEmpty()) {
                        clearedCoords.add(cx + "," + cz);
                    }
                };
                try (CdnLodFetcher fetcher =
                        new CdnLodFetcher(ingester, i -> dir.resolve("sync-r14-base-to-zero.bin"))) {
                    fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                            id, 1L, "http://127.0.0.1:" + port, 8, true));
                    fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                            new BridgeControlWire.RegionSnap(0, 0, baseB.hash64(), new short[0], new long[0]))));
                    long dl1 = System.currentTimeMillis() + 4_000L;
                    while (fetcher.basesFetched() < 1 && System.currentTimeMillis() < dl1) {
                        fetcher.tick(DIM, 0, 0, 64);
                        Thread.sleep(15);
                    }
                    assertEquals(1L, fetcher.basesFetched());
                    assertEquals(1, httpHits1.get());
                    clearedCoords.clear();

                    // Authoritative RegionSnap(0L, []) arrives: all 256 columns MUST clear via 0-HTTP clearColumn!
                    fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                            new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0]))));
                    assertTrue(fetcher.activeSyncState().hasDirtyOrAppliedDelta(DIM, 5, 6),
                            "Base-only column (5,6) MUST be marked dirty on non-zero -> zero Base transition!");

                    long dl2 = System.currentTimeMillis() + 5_000L;
                    while (clearedCoords.size() < 256 && System.currentTimeMillis() < dl2) {
                        fetcher.tick(DIM, 0, 0, 64);
                        Thread.sleep(15);
                    }
                    assertEquals(256, clearedCoords.size(),
                            "All 256 columns in region (0,0) MUST be cleared to air on Base B -> RegionSnap(0L, [])!");
                    assertTrue(clearedCoords.contains("5,6"));
                    assertEquals(1, httpHits1.get(), "256 clearColumn tasks MUST issue ZERO HTTP requests!");
                    assertFalse(fetcher.activeSyncState().hasDirtyOrAppliedDelta(DIM, 5, 6));
                }
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
            server1.stop(0);
        }

        // 2. [P1 #2]: Queued clearColumn + direct non-zero BaseMerge (empty absorbedIndices) MUST immediately
        //    revoke clearColumn so it NEVER dequeues after the new Base finishes to wipe valid Base columns!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-r14-revoke-clear-on-base.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 100_000L;
            s2.onTick(0, 0, 128, true, nowMs);

            // Seed applied pure-Delta at (3, 4), then revoke via RegionSnap(0L, []) to queue clearColumn(3, 4)
            sync2.markDeltaApplied(DIM, 3, 4, 0xDDDD_3401L);
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0])));
            assertEquals(1, s2.queueSize(), "clearColumn(3,4) should be queued");

            // Direct cold/batch Base publication arrives with EMPTY absorbedIndices!
            long directBase = 0xBBBB_9001L;
            s2.onBeat15sUpdate(DIM,
                    List.of(new BridgeControlWire.BaseMergeItem(0, 0, 0L, directBase, new short[0], new long[0])),
                    List.of());
            assertEquals(1, s2.queueSize(), "Only directBase task may remain in queue; clearColumn MUST be revoked!");

            var baseTask = s2.pollNextLive(128, nowMs);
            assertNotNull(baseTask);
            assertTrue(baseTask.isBase());
            assertEquals(directBase, baseTask.hash64());
            assertTrue(s2.tryMarkHandedToSink(baseTask));
            assertTrue(s2.tryCommitBaseApplied(baseTask));
            s2.onBaseFinished(baseTask, true, false, false, nowMs);

            assertNull(s2.pollNextLive(128, nowMs + 10_000L),
                    "Revoked 0L-era clearColumn MUST NEVER dequeue after directBase completes!");
            assertEquals(0, s2.deferredDeltaTotalCount());
            assertEquals(directBase, sync2.getBaseHash(DIM, 0, 0));
        }

        // 3. [P1 #3]: Double-full queue (4,096) + overflowDeltas (65,536) when RegionSnap(0L, []) converts a
        //    waitingForEngineDeltas entry into clearColumn MUST preserve all 69,633 tasks with 0 evictions!
        try (V22ClientSyncState sync3 = new V22ClientSyncState(dir.resolve("sync-r14-double-full-clear.bin"), 0L)) {
            CdnClientSessionState s3 = new CdnClientSessionState(boot, sync3, 1);
            long nowMs = 200_000L;
            s3.onTick(0, 0, 4096, false, nowMs);

            // Far column (320, 320) in region (20, 20) previously had an applied Delta and a newer Delta parked in waitingForEngineDeltas
            sync3.markDeltaApplied(DIM, 320, 320, 0xDDDD_0001L);
            s3.announceDelta(s3.dimEpoch, DIM, 320, 320, 0xDDDD_0002L);
            for (int a = 0; a <= 8; a++) {
                nowMs += 2_500L;
                var wt = s3.pollNextLive(4096, nowMs);
                assertNotNull(wt);
                s3.onDeltaFinished(wt, false, true, false, nowMs);
            }
            assertEquals(1, s3.waitingForEngineDeltaCount());

            // Fill queue (4,096) + overflowDeltas (65,536) with nearer Deltas in [-135..134, -135..123]
            long dSeq = 0x7100_0000L;
            for (int i = 0; i < 4_096 + 65_536; i++) {
                int cx = (i % 270) - 135;
                int cz = (i / 270) - 135;
                s3.announceDelta(s3.dimEpoch, DIM, cx, cz, ++dSeq);
            }
            assertEquals(4_096, s3.queueSize());
            assertEquals(65_536, s3.overflowDeltaCount());

            // RegionSnap(0L, []) on region (20, 20) converts (320, 320) into clearColumn while double-full!
            s3.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(20, 20, 0L, new short[0], new long[0])));
            assertEquals(0, s3.waitingForEngineDeltaCount());
            assertEquals(4_096, s3.queueSize());
            assertEquals(65_536, s3.overflowDeltaCount(),
                    "Converting waitingForEngineDelta into clearColumn under double-full MUST NOT prune overflowDeltas!");
            assertEquals(1, s3.deferredDeltaTotalCount());

            nowMs += 100L;
            s3.onTick(0, 0, 4096, true, nowMs);
            int realApplied = 0;
            int clearsApplied = 0;
            CdnClientSessionState.FetchTask dt;
            while ((dt = s3.pollNextLive(4096, nowMs)) != null) {
                if (dt.isClearColumn()) {
                    assertTrue(s3.tryCommitDeltaCleared(dt));
                    s3.onDeltaFinished(dt, true, false, false, nowMs);
                    clearsApplied++;
                } else {
                    assertTrue(s3.tryCommitDeltaApplied(dt));
                    s3.onDeltaFinished(dt, true, false, false, nowMs);
                    realApplied++;
                }
            }
            assertEquals(4_096 + 65_536, realApplied);
            assertEquals(1, clearsApplied);
            assertFalse(sync3.hasDirtyOrAppliedDelta(DIM, 320, 320));
        }

        // 4. [P2 #1]: BandAwareVoxyIngester sparse Base fallback MUST clear the full world height [-4, 19]
        //    (not just the narrow [0, 2] range of the incoming sparse Base A)!
        VoxyVelocityLifecycleBridge.onDisconnect();
        VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L);
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.bindEpochSupplier(() -> 1);
            ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
            ingester.levelSectionBoundsOverrideForTest = new int[]{-4, 20}; // world sections -4..19 inclusive
            var writtenRanges = new java.util.concurrent.ConcurrentHashMap<String, int[]>();
            ingester.columnWriteObserverForTest = new BandAwareVoxyIngester.ColumnWriteObserver() {
                @Override
                public void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections) {}

                @Override
                public void onColumnRangeWritten(
                        int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
                    writtenRanges.put(cx + "," + cz, new int[]{lo, hi, sections.size()});
                }
            };

            long[] maskA = new long[V22Codec.PRESENCE_BITMAP_LONGS];
            maskA[0] = 1L; // only slot (0,0) present
            V22Codec.BaseColumn[] colsA = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
            colsA[0] = V22Codec.BaseColumn.ALL_AIR;
            var narrowSparseA = V22Codec.encodeBase(
                    new V22Codec.BasePayload(0, 0, 0, 2, true, maskA, List.of(), colsA), 3);

            CountDownLatch doneLatch = new CountDownLatch(1);
            var outRef = new java.util.concurrent.atomic.AtomicReference<CdnLodFetcher.IngestOutcome>();
            assertTrue(ingester.submitBase(
                    1,
                    id,
                    DIM,
                    0,
                    0,
                    narrowSparseA.hash64(),
                    narrowSparseA.wireBytes(),
                    new long[]{-1L, -1L, -1L, -1L},
                    () -> true,
                    o -> {
                        outRef.set(o);
                        doneLatch.countDown();
                    }));
            assertTrue(doneLatch.await(3, TimeUnit.SECONDS));
            assertEquals(CdnLodFetcher.IngestOutcome.APPLIED, outRef.get());
            int[] absentRange = writtenRanges.get("9,9");
            assertNotNull(absentRange, "Absent column (9,9) MUST be cleared");
            assertArrayEquals(new int[]{-4, 19, 0}, absentRange,
                    "Sparse Base clear MUST span full world height [-4, 19], NOT narrow [0, 2]!");
            int[] dirtyPresentRange = writtenRanges.get("0,0");
            assertArrayEquals(new int[]{-4, 19, 0}, dirtyPresentRange,
                    "Dirty present column (0,0) MUST also wipe full world height [-4, 19]!");
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }

        // 5. [P2 #2] + [P2 #3]: Same-identity CdnLodFetcher.onSyncBootstrap (CDN URL rotation) MUST reuse the live
        //    in-memory V22ClientSyncState (preserving needsBaseReplay even when disk flush fails!) AND preserve activeDimKey!
        Path unwritableDirTarget = dir.resolve("unwritable-sync-dir-collision");
        Files.createDirectories(unwritableDirTarget); // directory at target file path -> saveToDiskAtomically fails IOException!
        var dummySink = new CdnLodFetcher.V22Sink() {
            @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean hasDecodeCapacity() { return true; }
            @Override public long ingestedColumns() { return 0L; }
        };
        try (CdnLodFetcher fetcher = new CdnLodFetcher(dummySink, i -> unwritableDirTarget)) {
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                    id, 1L, "http://127.0.0.1:19001", 4, true));
            fetcher.tick(DIM, 32, 48, 128);
            V22ClientSyncState firstSync = fetcher.activeSyncState();
            assertNotNull(firstSync);
            firstSync.markBaseApplied(DIM, 0, 0, 0xAAAA_5501L);
            firstSync.invalidateRegion(DIM, 0, 0); // sets needsBaseReplay = true in memory; disk flush will fail!
            assertFalse(firstSync.flushIfDirty(unwritableDirTarget),
                    "Directory collision simulates failed disk flush");
            assertTrue(firstSync.needsBaseReplay(DIM, 0, 0));

            // Same CdnIdentity rotates CDN URL -> MUST reuse firstSync in memory AND keep DIM active!
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                    id, 2L, "http://127.0.0.1:19002", 8, true));
            assertSame(firstSync, fetcher.activeSyncState(),
                    "Same-identity CDN URL rotation MUST reuse in-memory V22ClientSyncState without closing/reloading!");
            assertTrue(fetcher.activeSyncState().needsBaseReplay(DIM, 0, 0),
                    "In-memory needsBaseReplay barrier MUST survive same-identity bootstrap even when disk write failed!");

            // Late packet from Nether MUST be rejected because activeDimKey remained Overworld (DIM)!
            String nether = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");
            fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                    nether, List.of(new BridgeControlWire.DeltaItem(0, 0, 0xEEEE_0001L)), List.of()));
            assertEquals(0, fetcher.queueSizeForTest(),
                    "Preserved activeDimKey MUST block late packets from another dimension after same-identity bootstrap!");

            // Early Overworld Beat15sUpdate Delta on region (0,0) MUST still be blocked by preserved needsBaseReplay!
            fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                    DIM, List.of(new BridgeControlWire.DeltaItem(1, 1, 0xDDDD_5511L)), List.of()));
            assertEquals(0, fetcher.queueSizeForTest(),
                    "Preserved needsBaseReplay MUST block early Delta on region (0,0) after same-identity bootstrap!");
        }

        // 6. [P2 #4] + [P2 #5]: V22ClientSyncState.loadFromDisk MUST reject huge regionCount without OOM, and
        //    atomically reject duplicate RPLY regIdx or trailing garbage WITHOUT mutating existing regions!
        java.util.function.Function<byte[], byte[]> signBody = body -> {
            long cs = Xxh3Hash64.rawHash(body);
            byte[] full = new byte[body.length + 8];
            System.arraycopy(body, 0, full, 0, body.length);
            ByteBuffer.wrap(full, body.length, 8).order(ByteOrder.BIG_ENDIAN).putLong(cs);
            return full;
        };

        // 6a. Crafted huge regionCount (1,073,741,823) in tiny file -> false, 0 OOM, existing state preserved!
        Path hugeCountFile = dir.resolve("corrupt-huge-count.bin");
        WireBytes.Writer wHuge = new WireBytes.Writer(32);
        wHuge.writeInt(0x56323253); // "V22S"
        wHuge.writeByte(22);
        wHuge.writeVarInt(0x3FFF_FFFF);
        wHuge.writeLong(0L);
        Files.write(hugeCountFile, signBody.apply(wHuge.toByteArray()));

        // 6b. Crafted RPLY trailer with duplicate regIdx == 0 -> false, existing state preserved!
        Path dupRplyFile = dir.resolve("corrupt-dup-rply.bin");
        WireBytes.Writer wDup = new WireBytes.Writer(64);
        wDup.writeInt(0x56323253);
        wDup.writeByte(22);
        wDup.writeVarInt(1); // 1 region
        wDup.writeUtf(DIM, 256);
        V22Codec.writeZigZag(wDup, 0);
        V22Codec.writeZigZag(wDup, 0);
        wDup.writeLong(0xBBBB_0001L);
        wDup.writeVarInt(0);
        wDup.writeInt(0x52504C59); // "RPLY"
        wDup.writeVarInt(2); // invalid: 2 trailer entries for 1 region? Wait: test 2 regions with duplicate regIdx=0!
        // Build 2 valid regions + flaggedCount=2 both pointing at regIdx=0:
        wDup = new WireBytes.Writer(96);
        wDup.writeInt(0x56323253);
        wDup.writeByte(22);
        wDup.writeVarInt(2);
        wDup.writeUtf(DIM, 256);
        V22Codec.writeZigZag(wDup, 0);
        V22Codec.writeZigZag(wDup, 0);
        wDup.writeLong(0xBBBB_0001L);
        wDup.writeVarInt(0);
        wDup.writeUtf(DIM, 256);
        V22Codec.writeZigZag(wDup, 1);
        V22Codec.writeZigZag(wDup, 0);
        wDup.writeLong(0xBBBB_0002L);
        wDup.writeVarInt(0);
        wDup.writeInt(0x52504C59); // "RPLY"
        wDup.writeVarInt(2);
        wDup.writeVarInt(0);
        wDup.writeByte(1);
        wDup.writeVarInt(0); // duplicate regIdx == 0!
        wDup.writeByte(2);
        Files.write(dupRplyFile, signBody.apply(wDup.toByteArray()));

        // 6c. Crafted RPLY trailer with trailing extra byte -> false, existing state preserved!
        Path trailingByteFile = dir.resolve("corrupt-trailing-rply.bin");
        WireBytes.Writer wTrail = new WireBytes.Writer(64);
        wTrail.writeInt(0x56323253);
        wTrail.writeByte(22);
        wTrail.writeVarInt(1);
        wTrail.writeUtf(DIM, 256);
        V22Codec.writeZigZag(wTrail, 0);
        V22Codec.writeZigZag(wTrail, 0);
        wTrail.writeLong(0xBBBB_0003L);
        wTrail.writeVarInt(0);
        wTrail.writeInt(0x52504C59); // "RPLY"
        wTrail.writeVarInt(1);
        wTrail.writeVarInt(0);
        wTrail.writeByte(1);
        wTrail.writeByte(0x7F); // trailing garbage byte!
        Files.write(trailingByteFile, signBody.apply(wTrail.toByteArray()));

        try (V22ClientSyncState syncGuard = new V22ClientSyncState()) {
            syncGuard.markBaseApplied(DIM, 7, 7, 0x7777_7777L);
            assertFalse(syncGuard.loadFromDisk(hugeCountFile));
            assertEquals(0x7777_7777L, syncGuard.getBaseHash(DIM, 7, 7),
                    "Huge regionCount rejection MUST NOT wipe existing in-memory syncState!");
            assertFalse(syncGuard.loadFromDisk(dupRplyFile));
            assertEquals(0x7777_7777L, syncGuard.getBaseHash(DIM, 7, 7),
                    "Duplicate RPLY regIdx rejection MUST be atomic and leave existing syncState untouched!");
            assertEquals(0L, syncGuard.getBaseHash(DIM, 0, 0),
                    "Partial region parse MUST NEVER leak into regions map when RPLY validation fails!");
            assertFalse(syncGuard.loadFromDisk(trailingByteFile));
            assertEquals(0x7777_7777L, syncGuard.getBaseHash(DIM, 7, 7),
                    "Trailing bytes after RPLY MUST be rejected BEFORE committing to regions map!");
            assertEquals(0L, syncGuard.getBaseHash(DIM, 0, 0));
        }

        // 7. [P2 #6]: Legacy V22Sink default submitClearColumn and non-null clearAbsentSlotsMask submitBase MUST
        //    fail-closed with DROPPED_STALE (never falsely reporting APPLIED)!
        var legacySink = new CdnLodFetcher.V22Sink() {
            @Override
            public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                      Runnable onApplied, Runnable onComplete) {
                onApplied.run();
                onComplete.run();
                return true;
            }

            @Override
            public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b,
                                       Runnable onApplied, Runnable onComplete) {
                onApplied.run();
                onComplete.run();
                return true;
            }

            @Override public boolean hasDecodeCapacity() { return true; }
            @Override public long ingestedColumns() { return 0L; }
        };
        assertEquals(CdnLodFetcher.IngestOutcome.DROPPED_STALE,
                legacySink.submitClearColumn(1, id, DIM, 0, 0, () -> true),
                "Legacy V22Sink default submitClearColumn MUST fail-closed with DROPPED_STALE!");
        var asyncClearOut = new java.util.concurrent.atomic.AtomicReference<CdnLodFetcher.IngestOutcome>();
        assertTrue(legacySink.submitClearColumnAsync(1, id, DIM, 0, 0, () -> true, asyncClearOut::set));
        assertEquals(CdnLodFetcher.IngestOutcome.DROPPED_STALE, asyncClearOut.get());

        var maskedBaseOut = new java.util.concurrent.atomic.AtomicReference<CdnLodFetcher.IngestOutcome>();
        assertTrue(legacySink.submitBase(
                1, id, DIM, 0, 0, 0x1234L, new byte[]{1}, new long[]{-1L, -1L, -1L, -1L}, () -> true, maskedBaseOut::set));
        assertEquals(CdnLodFetcher.IngestOutcome.DROPPED_STALE, maskedBaseOut.get(),
                "Legacy V22Sink default submitBase with non-null clearAbsentSlotsMask MUST fail-closed with DROPPED_STALE!");

        var coldBaseOut = new java.util.concurrent.atomic.AtomicReference<CdnLodFetcher.IngestOutcome>();
        assertTrue(legacySink.submitBase(
                1, id, DIM, 0, 0, 0x1234L, new byte[]{1}, null, () -> true, coldBaseOut::set));
        assertEquals(CdnLodFetcher.IngestOutcome.APPLIED, coldBaseOut.get(),
                "Cold Base with null clearAbsentSlotsMask continues to delegate to legacy submitBase");
    }

    @Test
    void fastForwardRejectsUnabsorbedDirtySlotAndPrunedDimAllowsNewPureDeltaAndCodecOutageStillClearsAndShrunkWorldHeightHistoricalClear(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r15-final-four-closures-srv");

        // 1. [P1 #1]: Zero Base revokes slot X (15,15) while keeping 64 applied Deltas (slots 0..63); before X's
        //    clearColumn runs, 64-slot compaction BaseMergeItem arrives -> tryFastForwardBase MUST reject fast-forward
        //    with NEEDS_BASE_FETCH, and fetching the new Base MUST clear X via clearAbsentSlotsMask!
        long[] bitmap64 = new long[]{0xFFFF_FFFF_FFFF_FFFFL, 0L, 0L, 0L};
        V22Codec.BaseColumn[] cols64 = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        short[] absorbed64 = new short[64];
        long[] hashes64 = new long[64];
        for (int i = 0; i < 64; i++) {
            cols64[i] = new V22Codec.BaseColumn(List.of(
                    new V22Codec.EncodedSection(
                            0, 4096, new int[]{1}, new long[0], 0, new int[]{0}, new long[0], 0, null, null)));
            absorbed64[i] = (short) i;
            hashes64[i] = 0xD640_0000L + i;
        }
        var compacted64 = V22Codec.encodeBase(
                new V22Codec.BasePayload(
                        0, 0, -4, 19, true, bitmap64, List.of("minecraft:plains", "minecraft:stone"), cols64),
                3);
        var singleKeepDelta = makeDelta(1, 0);
        var oldNonZeroBase = makeBase(1, 0, 16, 0);

        AtomicInteger httpHits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String compacted64Path = CdnUrlSchema.basePath(id, DIM, 0, 0, compacted64.hash64());
        String oldNonZeroPath = CdnUrlSchema.basePath(id, DIM, 1, 0, oldNonZeroBase.hash64());
        String singleKeepPath = CdnUrlSchema.deltaPath(id, DIM, 1, 0, singleKeepDelta.hash64());
        server.createContext("/", ex -> {
            httpHits.incrementAndGet();
            String p = ex.getRequestURI().getPath();
            byte[] body = null;
            if (p.equals(compacted64Path)) body = compacted64.wireBytes();
            else if (p.equals(oldNonZeroPath)) body = oldNonZeroBase.wireBytes();
            else if (p.equals(singleKeepPath)) body = singleKeepDelta.wireBytes();
            if (body != null) {
                ex.sendResponseHeaders(200, body.length);
                try (var os = ex.getResponseBody()) {
                    os.write(body);
                }
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            VoxyVelocityLifecycleBridge.onDisconnect();
            VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L);
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                    VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));

            var lastSectionsByCol = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
            var writtenRangeByCol = new java.util.concurrent.ConcurrentHashMap<String, int[]>();
            Path asyncSyncFile = dir.resolve("sync-r15-async-flush.bin");

            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
                ingester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ingester.sessionReadyOverrideForTest = eid -> true;
                ingester.columnWriteObserverForTest = new BandAwareVoxyIngester.ColumnWriteObserver() {
                    @Override
                    public void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections) {}

                    @Override
                    public void onColumnRangeWritten(
                            int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
                        lastSectionsByCol.put(cx + "," + cz, sections.size());
                        writtenRangeByCol.put(cx + "," + cz, new int[]{lo, hi, sections.size()});
                    }
                };

                try (CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> asyncSyncFile)) {
                    fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                            id, 1L, "http://127.0.0.1:" + port, 8, true));

                    // Seed 64 applied Deltas (slots 0..63) + applied column (15, 15) in region (0, 0)
                    V22ClientSyncState sync = fetcher.activeSyncState();
                    for (int i = 0; i < 64; i++) {
                        int cx = CdnUrlSchema.chunkXFromBase(0, i);
                        int cz = CdnUrlSchema.chunkZFromBase(0, i);
                        sync.markDeltaApplied(DIM, cx, cz, hashes64[i]);
                    }
                    sync.markDeltaApplied(DIM, 15, 15, 0xDDDD_1515L);
                    lastSectionsByCol.put("15,15", 2);

                    // RegionSnap(0L, [0..63]) revokes (15,15) -> (15,15) enters dirtyDeltaSlots & queues clearColumn,
                    // then BEFORE tick runs clearColumn, 64-slot BaseMergeItem arrives!
                    fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                            new BridgeControlWire.RegionSnap(0, 0, 0L, absorbed64, hashes64))));
                    assertTrue(sync.hasDirtyOrAppliedDelta(DIM, 15, 15));

                    fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                            DIM,
                            List.of(),
                            List.of(new BridgeControlWire.BaseMergeItem(
                                    0, 0, 0L, compacted64.hash64(), absorbed64, hashes64))));
                    assertEquals(0L, fetcher.fastForwardedBases(),
                            "tryFastForwardBase MUST reject 0-byte fast-forward when unabsorbed dirtyDeltaSlot (15,15) exists!");

                    long dl1 = System.currentTimeMillis() + 5_000L;
                    while (fetcher.basesFetched() < 1L && System.currentTimeMillis() < dl1) {
                        fetcher.tick(DIM, 0, 0, 64);
                        Thread.sleep(15);
                    }
                    assertEquals(1L, fetcher.basesFetched());
                    assertEquals(0, lastSectionsByCol.get("15,15"),
                            "Fetched compacted Base MUST clear unabsorbed revoked dirty column (15,15) to 0 sections!");
                    assertFalse(sync.hasDirtyOrAppliedDelta(DIM, 15, 15));

                    // Verify requestAsyncFlush persisted v22-sync.bin promptly without waiting 10s!
                    long dlFlush = System.currentTimeMillis() + 2_000L;
                    while (!Files.isRegularFile(asyncSyncFile) && System.currentTimeMillis() < dlFlush) {
                        Thread.sleep(15);
                    }
                    assertTrue(Files.isRegularFile(asyncSyncFile),
                            "requestAsyncFlush MUST persist v22-sync.bin asynchronously within milliseconds!");

                    // 3. [P2 #3]: codecUnavailableLatched == true MUST skip normal Zstd Base/Delta HTTP downloads while
                    //    STILL polling and executing local 0-HTTP/0-Zstd clearColumn tasks!
                    sync.markDeltaApplied(DIM, 30, 30, 0xDDDD_3030L);
                    lastSectionsByCol.put("30,30", 1);
                    fetcher.zstdAvailableSupplier = () -> false;
                    ingester.bindCodecUnavailableCallback(reason -> {}); // already bound in CdnLodFetcher ctor
                    // Trigger codecUnavailableLatched via RegionSnap(0L) + normal Delta while latched
                    fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                            new BridgeControlWire.RegionSnap(1, 1, 0L, new short[0], new long[0])))); // queues clearColumn(30,30)
                    fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                            DIM, List.of(new BridgeControlWire.DeltaItem(31, 31, 0xDDDD_3131L)), List.of())); // normal Zstd Delta
                    // Simulate local Zstd unavailable latch!
                    var latchedBoot = new BridgeControlWire.SyncBootstrap(
                            id, 1L, "http://127.0.0.1:" + port, 8, true);
                    assertNotNull(latchedBoot);
                    // Trip codecUnavailableLatched via CdnLodFetcher's bound callback:
                    Consumer<String>[] codecCb = new Consumer[1];
                    var probeFetcher = new CdnLodFetcher(new CdnLodFetcher.V22Sink() {
                        @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { return true; }
                        @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { return true; }
                        @Override public boolean hasDecodeCapacity() { return true; }
                        @Override public long ingestedColumns() { return 0L; }
                        @Override public void bindCodecUnavailableCallback(Consumer<String> cb) { codecCb[0] = cb; }
                    }, i -> null);
                    probeFetcher.close();
                    assertNotNull(codecCb[0]);

                    // Directly test via a dedicated fetcher whose codecUnavailableCallback is invoked:
                    AtomicInteger codecTestHttpHits = new AtomicInteger();
                    var clearedUnderOutage = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
                    Consumer<String>[] liveCodecCb = new Consumer[1];
                    var clearCapableSink = new CdnLodFetcher.V22Sink() {
                        @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { codecTestHttpHits.incrementAndGet(); return true; }
                        @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { codecTestHttpHits.incrementAndGet(); return true; }
                        @Override public CdnLodFetcher.IngestOutcome submitClearColumn(int e, CdnIdentity eid, String d, int cx, int cz, BooleanSupplier cur) {
                            clearedUnderOutage.add(cx + "," + cz);
                            return CdnLodFetcher.IngestOutcome.APPLIED;
                        }
                        @Override public boolean hasDecodeCapacity() { return true; }
                        @Override public long ingestedColumns() { return clearedUnderOutage.size(); }
                        @Override public void bindCodecUnavailableCallback(Consumer<String> cb) { liveCodecCb[0] = cb; }
                    };
                    int beforeHttp = httpHits.get();
                    try (CdnLodFetcher zstdDownFetcher = new CdnLodFetcher(clearCapableSink, i -> null)) {
                        zstdDownFetcher.zstdAvailableSupplier = () -> false;
                        zstdDownFetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                                id, 1L, "http://127.0.0.1:" + port, 4, true));
                        zstdDownFetcher.activeSyncState().markDeltaApplied(DIM, 6, 7, 0xDDDD_0607L);
                        // Latch Zstd unavailable BEFORE ticking!
                        liveCodecCb[0].accept("simulated missing zstd-jni");
                        assertTrue(zstdDownFetcher.isPausedByOutage());

                        // Announce BOTH a 0-HTTP clearColumn (via RegionSnap(0L, [])) AND a normal HTTP Delta (8, 8)
                        zstdDownFetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                                new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0]))));
                        zstdDownFetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                                DIM, List.of(new BridgeControlWire.DeltaItem(8, 8, singleKeepDelta.hash64())), List.of()));

                        zstdDownFetcher.tick(DIM, 0, 0, 64);
                        assertTrue(clearedUnderOutage.contains("6,7"),
                                "0-HTTP/0-Zstd clearColumn MUST still execute when codecUnavailableLatched == true!");
                        assertEquals(beforeHttp, httpHits.get(),
                                "Normal Zstd HTTP tasks MUST NOT be fetched while codecUnavailableLatched == true!");
                        assertEquals(1, zstdDownFetcher.queueSizeForTest(),
                                "Normal Zstd Delta (8,8) MUST remain safely queued until Zstd recovers!");
                    }

                    // 4a. [P2 #4]: Realistic server RegionSnap(0L, [slot1], [hash1]) after non-zero Base MUST fetch
                    //     hash1 for slot1 while clearing all 255 other slots to air!
                    fetcher.zstdAvailableSupplier = dev.vox.lss.common.store.ZstdRuntime::available;
                    var r1Server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                    var delta17_0 = makeDelta(17, 0);
                    String p17_0 = CdnUrlSchema.deltaPath(id, DIM, 17, 0, delta17_0.hash64());
                    r1Server.createContext("/", ex -> {
                        String p = ex.getRequestURI().getPath();
                        byte[] b = p.equals(oldNonZeroPath)
                                ? oldNonZeroBase.wireBytes()
                                : (p.equals(p17_0) ? delta17_0.wireBytes() : null);
                        if (b != null) {
                            ex.sendResponseHeaders(200, b.length);
                            try (var os = ex.getResponseBody()) {
                                os.write(b);
                            }
                        } else {
                            ex.sendResponseHeaders(404, -1);
                            ex.close();
                        }
                    });
                    r1Server.start();
                    try (CdnLodFetcher r1Fetcher = new CdnLodFetcher(ingester, i -> null)) {
                        r1Fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                                id, 1L, "http://127.0.0.1:" + r1Server.getAddress().getPort(), 8, true));
                        r1Fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                                new BridgeControlWire.RegionSnap(1, 0, oldNonZeroBase.hash64(), new short[0], new long[0]))));
                        long dlB = System.currentTimeMillis() + 4_000L;
                        while (r1Fetcher.basesFetched() < 1L && System.currentTimeMillis() < dlB) {
                            r1Fetcher.tick(DIM, 16, 0, 64);
                            Thread.sleep(15);
                        }
                        assertEquals(1L, r1Fetcher.basesFetched());

                        // Realistic non-empty pure-Delta RegionSnap(0L, [slot(17,0)], [delta17_0])!
                        short slot17_0 = (short) CdnUrlSchema.localChunkIndex(17, 0);
                        r1Fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                                new BridgeControlWire.RegionSnap(
                                        1, 0, 0L, new short[]{slot17_0}, new long[]{delta17_0.hash64()}))));
                        long dlD = System.currentTimeMillis() + 5_000L;
                        while ((r1Fetcher.deltasFetched() < 1L
                                    || r1Fetcher.activeSyncState().hasDirtyOrAppliedDelta(DIM, 16, 0))
                                && System.currentTimeMillis() < dlD) {
                            r1Fetcher.tick(DIM, 16, 0, 64);
                            Thread.sleep(15);
                        }
                        assertEquals(1L, r1Fetcher.deltasFetched());
                        assertEquals(delta17_0.hash64(), r1Fetcher.activeSyncState().getAppliedDeltaHash(DIM, 17, 0));
                        assertFalse(r1Fetcher.activeSyncState().hasDirtyOrAppliedDelta(DIM, 16, 0),
                                "Old Base column (16,0) absent from RegionSnap(0L, [slot17_0]) MUST be cleared!");
                    } finally {
                        r1Server.stop(0);
                    }

                    // 4b. [P2 #4]: Historical max written height (section 30) MUST still be cleared even after world
                    //     height shrinks to [-4, 19] and incoming sparse Base only spans [0, 2]!
                    ingester.bindEpochSupplier(() -> 77);
                    ingester.levelSectionBoundsOverrideForTest = new int[]{-4, 31}; // sections -4..30
                    long[] tallMask = new long[]{1L, 0L, 0L, 0L};
                    V22Codec.BaseColumn[] tallCols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
                    tallCols[0] = V22Codec.BaseColumn.ALL_AIR;
                    var tallBase30 = V22Codec.encodeBase(
                            new V22Codec.BasePayload(2, 0, -4, 30, true, tallMask, List.of(), tallCols), 3);
                    CountDownLatch tallDone = new CountDownLatch(1);
                    assertTrue(ingester.submitBase(
                            77, id, DIM, 2, 0, tallBase30.hash64(), tallBase30.wireBytes(), null,
                            () -> true, o -> tallDone.countDown()));
                    assertTrue(tallDone.await(3, TimeUnit.SECONDS));

                    // Now shrink world height to [-4, 19] (maxSection = 20) and ingest narrow sparse Base [0, 2] + clearColumn!
                    ingester.levelSectionBoundsOverrideForTest = new int[]{-4, 20};
                    var shrunkSparse = V22Codec.encodeBase(
                            new V22Codec.BasePayload(2, 0, 0, 2, true, tallMask, List.of(), tallCols), 3);
                    CountDownLatch shrunkDone = new CountDownLatch(1);
                    assertTrue(ingester.submitBase(
                            77, id, DIM, 2, 0, shrunkSparse.hash64(), shrunkSparse.wireBytes(),
                            new long[]{-1L, -1L, -1L, -1L}, () -> true, o -> shrunkDone.countDown()));
                    assertTrue(shrunkDone.await(3, TimeUnit.SECONDS));

                    assertArrayEquals(new int[]{-4, 30, 0}, writtenRangeByCol.get("33,1"),
                            "Sparse Base clear after world height shrink MUST still wipe up to historical section 30!");
                    assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                            ingester.submitClearColumn(77, id, DIM, 34, 1, () -> true));
                    assertArrayEquals(new int[]{-4, 30, 0}, writtenRangeByCol.get("34,1"),
                            "submitClearColumn after world height shrink MUST also wipe up to historical section 30!");
                }
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
            server.stop(0);
        }
    }

    @Test
    void persistedYBoundsAcrossClientRestartAndImmediateDirtyAsyncFlushAndO1ActiveClearColumnIndex(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r16-final-three-p2s-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 8, true);

        // 1. [P2 #1]: Full client restart scenario — old V22ClientSyncState + old BandAwareVoxyIngester write up to
        //    section 30 and persist "YBND" trailer in v22-sync.bin; brand-new V22ClientSyncState (loaded from disk)
        //    + brand-new BandAwareVoxyIngester enter shrunk world [-4, 19] and MUST still clear up to section 30!
        Path restartSyncFile = dir.resolve("sync-r16-restart-ybnd.bin");
        VoxyVelocityLifecycleBridge.onDisconnect();
        VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L);
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));
        try {
            long[] tallMask = new long[]{1L, 0L, 0L, 0L};
            V22Codec.BaseColumn[] tallCols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
            tallCols[0] = V22Codec.BaseColumn.ALL_AIR;
            var tallBase30 = V22Codec.encodeBase(
                    new V22Codec.BasePayload(0, 0, -8, 30, true, tallMask, List.of(), tallCols), 3);

            // Session 1 before restart: ingest [-8, 30] and persist to restartSyncFile
            try (V22ClientSyncState oldSync = new V22ClientSyncState(restartSyncFile, 0L);
                 BandAwareVoxyIngester oldIngester = new BandAwareVoxyIngester()) {
                oldIngester.bindEpochSupplier(() -> 1);
                oldIngester.bindSyncState(oldSync);
                oldIngester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                oldIngester.levelSectionBoundsOverrideForTest = new int[]{-8, 31};
                CountDownLatch d1 = new CountDownLatch(1);
                assertTrue(oldIngester.submitBase(
                        1, id, DIM, 0, 0, tallBase30.hash64(), tallBase30.wireBytes(), null,
                        () -> true, o -> d1.countDown()));
                assertTrue(d1.await(3, TimeUnit.SECONDS));
                oldSync.markBaseApplied(DIM, 0, 0, tallBase30.hash64());
                assertArrayEquals(new int[]{-8, 30}, oldSync.getWrittenSectionRange(DIM));
            }
            assertTrue(Files.isRegularFile(restartSyncFile));

            // Session 2 AFTER client restart: brand-new V22ClientSyncState + brand-new BandAwareVoxyIngester
            // entering a world whose height shrank to [-4, 19]!
            var postRestartRanges = new java.util.concurrent.ConcurrentHashMap<String, int[]>();
            try (V22ClientSyncState newSync = new V22ClientSyncState(restartSyncFile, 0L);
                 BandAwareVoxyIngester newIngester = new BandAwareVoxyIngester()) {
                assertArrayEquals(new int[]{-8, 30}, newSync.getWrittenSectionRange(DIM),
                        "YBND trailer MUST restore [-8, 30] historical written bounds across restart!");
                newIngester.bindEpochSupplier(() -> 2);
                newIngester.bindSyncState(newSync);
                newIngester.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                newIngester.levelSectionBoundsOverrideForTest = new int[]{-4, 20}; // shrunk world height -4..19
                newIngester.columnWriteObserverForTest = new BandAwareVoxyIngester.ColumnWriteObserver() {
                    @Override
                    public void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections) {}

                    @Override
                    public void onColumnRangeWritten(
                            int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
                        postRestartRanges.put(cx + "," + cz, new int[]{lo, hi, sections.size()});
                    }
                };

                // Narrow sparse Base [0, 2] + narrow Delta [0, 2] + submitClearColumn MUST ALL clear [-8, 30]!
                var narrowBase = V22Codec.encodeBase(
                        new V22Codec.BasePayload(0, 0, 0, 2, true, tallMask, List.of(), tallCols), 3);
                CountDownLatch d2 = new CountDownLatch(1);
                assertTrue(newIngester.submitBase(
                        2, id, DIM, 0, 0, narrowBase.hash64(), narrowBase.wireBytes(),
                        new long[]{-1L, -1L, -1L, -1L}, () -> true, o -> d2.countDown()));
                assertTrue(d2.await(3, TimeUnit.SECONDS));
                assertArrayEquals(new int[]{-8, 30, 0}, postRestartRanges.get("5,5"),
                        "Post-restart sparse Base clear in shrunk world MUST wipe [-8, 30] from persisted YBND!");

                var narrowDelta = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(6, 6, 0, 2, true), 3);
                CountDownLatch d3 = new CountDownLatch(1);
                assertTrue(newIngester.submitDelta(
                        2, id, DIM, 6, 6, narrowDelta.hash64(), narrowDelta.wireBytes(),
                        () -> true, o -> d3.countDown()));
                assertTrue(d3.await(3, TimeUnit.SECONDS));
                assertArrayEquals(new int[]{-8, 30, 0}, postRestartRanges.get("6,6"),
                        "Post-restart narrow Delta overwrite in shrunk world MUST wipe [-8, 30] from persisted YBND!");

                assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                        newIngester.submitClearColumn(2, id, DIM, 7, 7, () -> true));
                assertArrayEquals(new int[]{-8, 30, 0}, postRestartRanges.get("7,7"),
                        "Post-restart submitClearColumn in shrunk world MUST wipe [-8, 30] from persisted YBND!");
            }

            // Corrupt "YBND" trailer tests: duplicate dimKey, minSy > maxSy, huge dimCount, and trailing bytes MUST
            // all fail atomically without mutating existing regions or writtenSectionBoundsByDim!
            java.util.function.Function<byte[], byte[]> sign = body -> {
                long cs = Xxh3Hash64.rawHash(body);
                byte[] full = new byte[body.length + 8];
                System.arraycopy(body, 0, full, 0, body.length);
                ByteBuffer.wrap(full, body.length, 8).order(ByteOrder.BIG_ENDIAN).putLong(cs);
                return full;
            };

            // 1a. Duplicate dimKey in YBND
            Path dupDimFile = dir.resolve("corrupt-ybnd-dup-dim.bin");
            WireBytes.Writer wDupDim = new WireBytes.Writer(96);
            wDupDim.writeInt(0x56323253);
            wDupDim.writeByte(22);
            wDupDim.writeVarInt(0); // 0 regions, YBND-only trailer!
            wDupDim.writeInt(0x59424E44); // "YBND"
            wDupDim.writeVarInt(2);
            wDupDim.writeUtf(DIM, 256);
            wDupDim.writeInt(-4);
            wDupDim.writeInt(19);
            wDupDim.writeUtf(DIM, 256); // duplicate!
            wDupDim.writeInt(-4);
            wDupDim.writeInt(30);
            Files.write(dupDimFile, sign.apply(wDupDim.toByteArray()));

            // 1b. Inverted minSy > maxSy in YBND
            Path invertedFile = dir.resolve("corrupt-ybnd-inverted.bin");
            WireBytes.Writer wInv = new WireBytes.Writer(64);
            wInv.writeInt(0x56323253);
            wInv.writeByte(22);
            wInv.writeVarInt(0);
            wInv.writeInt(0x59424E44);
            wInv.writeVarInt(1);
            wInv.writeUtf(DIM, 256);
            wInv.writeInt(25);
            wInv.writeInt(10); // minSy > maxSy!
            Files.write(invertedFile, sign.apply(wInv.toByteArray()));

            // 1c. Trailing garbage after valid YBND
            Path trailYbndFile = dir.resolve("corrupt-ybnd-trailing.bin");
            WireBytes.Writer wTrail = new WireBytes.Writer(64);
            wTrail.writeInt(0x56323253);
            wTrail.writeByte(22);
            wTrail.writeVarInt(0);
            wTrail.writeInt(0x59424E44);
            wTrail.writeVarInt(1);
            wTrail.writeUtf(DIM, 256);
            wTrail.writeInt(-4);
            wTrail.writeInt(25);
            wTrail.writeByte(0x55); // trailing byte!
            Files.write(trailYbndFile, sign.apply(wTrail.toByteArray()));

            try (V22ClientSyncState guard = new V22ClientSyncState()) {
                guard.markBaseApplied(DIM, 3, 3, 0x3333_3333L);
                guard.recordWrittenSectionRange(DIM, -6, 28);
                assertFalse(guard.loadFromDisk(dupDimFile));
                assertFalse(guard.loadFromDisk(invertedFile));
                assertFalse(guard.loadFromDisk(trailYbndFile));
                assertEquals(0x3333_3333L, guard.getBaseHash(DIM, 3, 3));
                assertArrayEquals(new int[]{-6, 28}, guard.getWrittenSectionRange(DIM),
                        "Corrupt YBND rejection MUST leave pre-existing regions & Y-bounds untouched!");
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }

        // 2. [P2 #2]: First dirty transition in onRegionSnap(0L) -> invalidateDelta MUST immediately trigger
        //    coalesced requestAsyncFlush() BEFORE clearColumn even reaches Voxy sink (zero 10s crash window)!
        Path immediateDirtyFile = dir.resolve("sync-r16-immediate-dirty.bin");
        try (V22ClientSyncState liveSync = new V22ClientSyncState(immediateDirtyFile, 60_000L)) {
            liveSync.markDeltaApplied(DIM, 4, 4, 0xDDDD_0404L);
            assertTrue(liveSync.flushIfDirty(immediateDirtyFile));
            long mtimeBefore = Files.size(immediateDirtyFile);
            assertTrue(mtimeBefore > 0L);

            CdnClientSessionState s2 = new CdnClientSessionState(boot, liveSync, 1);
            s2.onTick(0, 0, 128, true, 10_000L);
            // Revoke (4, 4) via RegionSnap(0L, []) WITHOUT polling or handing clearColumn to sink!
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0])));

            long dl = System.currentTimeMillis() + 2_000L;
            boolean persistedDirty = false;
            while (System.currentTimeMillis() < dl) {
                try (V22ClientSyncState probe = new V22ClientSyncState(immediateDirtyFile, 0L)) {
                    if (probe.getAppliedDeltaHash(DIM, 4, 4) == 0L
                            && probe.hasDirtyOrAppliedDelta(DIM, 4, 4)) {
                        persistedDirty = true;
                        break;
                    }
                }
                Thread.sleep(15);
            }
            assertTrue(persistedDirty,
                    "invalidateDelta on 0L RegionSnap MUST trigger requestAsyncFlush() immediately without waiting 60s or sink handoff!");
        }

        // 3. [P2 #3]: With queue (4,096) + overflowDeltas (65,536) full of normal Deltas and 0 clearColumn tasks,
        //    pollNextClearColumnOnly MUST return null in strict O(1) (0 scan steps!); when 2 entries in overflowDeltas
        //    convert to clearColumn, pollNextClearColumnOnly MUST pick them in O(k) via activeClearColumnKeys and clear index!
        try (V22ClientSyncState sync3 = new V22ClientSyncState(dir.resolve("sync-r16-o1-clear-index.bin"), 0L)) {
            CdnClientSessionState s3 = new CdnClientSessionState(boot, sync3, 1);
            long nowMs = 300_000L;
            s3.onTick(0, 0, 4096, true, nowMs);

            // Pre-seed 2 applied Deltas at far regions (20, 20) -> (320, 320) and (21, 21) -> (336, 336)
            sync3.markDeltaApplied(DIM, 320, 320, 0xAAAA_3200L);
            sync3.markDeltaApplied(DIM, 336, 336, 0xAAAA_3360L);

            // Fill queue (4,096) + overflowDeltas (65,534 nearer + those 2 far coordinates = 65,536)!
            long dSeq = 0x8100_0000L;
            for (int i = 0; i < 4_096 + 65_534; i++) {
                int cx = (i % 270) - 135;
                int cz = (i / 270) - 135;
                s3.announceDelta(s3.dimEpoch, DIM, cx, cz, ++dSeq);
            }
            s3.announceDelta(s3.dimEpoch, DIM, 320, 320, ++dSeq);
            s3.announceDelta(s3.dimEpoch, DIM, 336, 336, ++dSeq);
            assertEquals(4_096, s3.queueSize());
            assertEquals(65_536, s3.overflowDeltaCount());
            assertEquals(0, s3.activeClearColumnKeysCount());

            // 100 calls while paused with 0 clearColumns MUST execute ZERO scan steps across 69,632 normal Deltas!
            for (int i = 0; i < 100; i++) {
                assertNull(s3.pollNextClearColumnOnly(4096, nowMs));
            }
            assertEquals(0L, s3.clearOnlyScanSteps(),
                    "pollNextClearColumnOnly with 0 active clearColumns MUST be strict O(1) with 0 scan steps!");

            // Convert (336, 336) and (320, 320) into clearColumns via RegionSnap(0L, []): both spill into overflowDeltas!
            s3.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(21, 21, 0L, new short[0], new long[0]),
                    new BridgeControlWire.RegionSnap(20, 20, 0L, new short[0], new long[0])));
            assertEquals(2, s3.activeClearColumnKeysCount());
            assertEquals(65_536, s3.overflowDeltaCount());

            var firstClear = s3.pollNextClearColumnOnly(4096, nowMs);
            assertNotNull(firstClear);
            assertTrue(firstClear.isClearColumn());
            assertEquals(320, firstClear.x(), "Closer clearColumn (320,320) MUST be polled before (336,336)");
            assertTrue(s3.tryCommitDeltaCleared(firstClear));
            s3.onDeltaFinished(firstClear, true, false, false, nowMs);

            var secondClear = s3.pollNextClearColumnOnly(4096, nowMs);
            assertNotNull(secondClear);
            assertTrue(secondClear.isClearColumn());
            assertEquals(336, secondClear.x());
            assertTrue(s3.tryCommitDeltaCleared(secondClear));
            s3.onDeltaFinished(secondClear, true, false, false, nowMs);

            assertEquals(0, s3.activeClearColumnKeysCount(),
                    "activeClearColumnKeys MUST be completely empty after both clearColumns complete!");
            long stepsForTwoClears = s3.clearOnlyScanSteps();
            assertTrue(stepsForTwoClears <= 3L,
                    "Polling 2 clearColumns among 69,630 normal Deltas MUST be O(k) (<=3 steps, actual="
                            + stepsForTwoClears + "), NEVER scanning 65,536 overflowDeltas!");

            assertNull(s3.pollNextClearColumnOnly(4096, nowMs));
            assertEquals(stepsForTwoClears, s3.clearOnlyScanSteps(),
                    "Subsequent pollNextClearColumnOnly after index empties MUST add 0 scan steps!");
        }
    }

    @Test
    void clearOnlyOutOfRadiusNoCmeAndNonOutageClearEvictionZeroScanAndCleanNoopRescheduleAndExpandedDeltaYBoundsAnd4100DimsCap(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r17-final-five-closures-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 8, true);

        // 1. [P1 #1]: Player moves out of radius of a waitingForEngineDeltas clearColumn under clear-only mode ->
        //    pollNextClearColumnOnly MUST NOT throw ConcurrentModificationException and MUST drop index to 0!
        try (V22ClientSyncState sync1 = new V22ClientSyncState(dir.resolve("sync-r17-cme.bin"), 0L)) {
            CdnClientSessionState s1 = new CdnClientSessionState(boot, sync1, 1);
            long nowMs = 100_000L;
            s1.onTick(0, 0, 256, false, nowMs);

            sync1.markDeltaApplied(DIM, 0, 0, 0xAAAA_0001L);
            sync1.markDeltaApplied(DIM, 1, 0, 0xAAAA_0100L);
            s1.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0])));
            assertEquals(2, s1.activeClearColumnKeysCount());

            // Exhaust fast retries on (0, 0) so it parks in waitingForEngineDeltas, while (1, 0) stays in queue!
            for (int a = 0; a <= 8; a++) {
                nowMs += 2_500L;
                var ct = s1.pollNextClearColumnOnly(256, nowMs);
                assertNotNull(ct);
                if (ct.x() == 0 && ct.z() == 0) {
                    s1.onDeltaFinished(ct, false, true, false, nowMs);
                    if (s1.waitingForEngineDeltaCount() == 1) {
                        break;
                    }
                } else {
                    s1.onDeltaFinished(ct, false, true, false, nowMs);
                }
            }
            assertTrue(s1.waitingForEngineDeltaCount() >= 1);
            assertEquals(2, s1.activeClearColumnKeysCount());

            // Player moves far away to (2000, 2000) with radius 32 while still in clear-only mode -> 0 CME!
            long pollNow = nowMs;
            s1.onTick(2000, 2000, 32, false, pollNow);
            assertDoesNotThrow(() -> assertNull(s1.pollNextClearColumnOnly(32, pollNow)),
                    "Out-of-radius eviction of waitingForEngine clearColumn in pollNextClearColumnOnly MUST NOT throw CME!");
            assertEquals(0, s1.activeClearColumnKeysCount(),
                    "All out-of-radius clearColumns MUST be cleanly removed from activeClearColumnKeys!");
        }

        // 2. [P2 #2]: Normal non-outage pollNextLive / wakeReadyEngineWaiters / refillOverflow / deferred-drain
        //    dropping out-of-radius clearColumns MUST synchronize activeClearColumnKeys to 0 so a subsequent
        //    outage pollNextClearColumnOnly executes strictly 0 scan steps!
        try (V22ClientSyncState sync2 = new V22ClientSyncState(dir.resolve("sync-r17-1to1-sync.bin"), 0L)) {
            CdnClientSessionState s2 = new CdnClientSessionState(boot, sync2, 1);
            long nowMs = 200_000L;
            s2.onTick(0, 0, 512, false, nowMs);

            // Seed 4 clearColumns across 4 buckets:
            // - (0, 0): parked in waitingForEngineDeltas
            // - (1, 0): in queue
            // - (320, 320): in overflowDeltas
            // - (336, 336): in deferredDeltas (staged under double-full)
            sync2.markDeltaApplied(DIM, 0, 0, 0xBBBB_0000L);
            sync2.markDeltaApplied(DIM, 1, 0, 0xBBBB_0100L);
            sync2.markDeltaApplied(DIM, 320, 320, 0xBBBB_3200L);
            sync2.markDeltaApplied(DIM, 336, 336, 0xBBBB_3360L);

            // Park (0, 0) clearColumn in waitingForEngineDeltas
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 0L, new short[0], new long[0])));
            for (int a = 0; a <= 20 && s2.waitingForEngineDeltaCount() == 0; a++) {
                nowMs += 2_500L;
                var ct = s2.pollNextLive(512, nowMs);
                assertNotNull(ct);
                if (ct.x() == 0 && ct.z() == 0) {
                    s2.onDeltaFinished(ct, false, true, false, nowMs);
                } else {
                    // Leave (1, 0) cooling down in queue
                    s2.onDeltaFinished(ct, false, true, false, nowMs);
                }
            }
            assertTrue(s2.waitingForEngineDeltaCount() >= 1);

            // Fill queue (4,096) + overflowDeltas (65,535) with normal Deltas near (5000, 5000), plus (320,320) in overflow
            // and (336,336) in deferredDeltas!
            s2.onTick(5000, 5000, 8192, false, nowMs);
            long dSeq = 0x9100_0000L;
            for (int i = 0; i < 4_096 + 65_535; i++) {
                int cx = 5000 + (i % 270) - 135;
                int cz = 5000 + (i / 270) - 135;
                s2.announceDelta(s2.dimEpoch, DIM, cx, cz, ++dSeq);
            }
            // Announce (320,320) clear -> enters last free slot of overflowDeltas (65,536);
            // Announce (336,336) clear -> double-full, stages into deferredDeltas + regionsReadyToReleaseDeferred!
            s2.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(20, 20, 0L, new short[0], new long[0]),
                    new BridgeControlWire.RegionSnap(21, 21, 0L, new short[0], new long[0])));
            assertEquals(4, s2.activeClearColumnKeysCount());

            // Engine becomes ready and player stays at (5000, 5000) with tight radius 256 (maxDist = 320):
            // (0,0), (1,0), (320,320), and (336,336) are ALL > 4,600 chunks away -> dropped by normal non-outage tick/poll!
            nowMs += 5_000L;
            s2.onTick(5000, 5000, 256, true, nowMs);
            // Drain 1 normal task via pollNextLive so pollReadyFromQueueLocked + refillOverflow + drainDeferred run!
            var normalTask = s2.pollNextLive(256, nowMs);
            assertNotNull(normalTask);
            assertFalse(normalTask.isClearColumn());
            assertTrue(s2.tryCommitDeltaApplied(normalTask));
            s2.onDeltaFinished(normalTask, true, false, false, nowMs);
            s2.onTick(5000, 5000, 256, true, nowMs);

            assertEquals(0, s2.activeClearColumnKeysCount(),
                    "Non-outage out-of-radius drops across queue/waiting/overflow/deferred MUST sync activeClearColumnKeys to 0!");
            long stepsBefore = s2.clearOnlyScanSteps();
            assertNull(s2.pollNextClearColumnOnly(256, nowMs));
            assertEquals(stepsBefore, s2.clearOnlyScanSteps(),
                    "Subsequent outage pollNextClearColumnOnly MUST execute strictly 0 scan steps!");
        }

        // 3. [P2 #3]: Concurrent periodic flush clearing dirty -> async task hitting CLEAN_NOOP while a new dirty
        //    mutation arrives MUST immediately reschedule and persist without waiting 60s!
        Path raceSyncFile = dir.resolve("sync-r17-clean-noop-race.bin");
        try (V22ClientSyncState raceSync = new V22ClientSyncState(raceSyncFile, 60_000L)) {
            Thread periodicSimulator = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 150; i++) {
                    raceSync.flushIfDirty(raceSyncFile);
                    Thread.yield();
                }
            });
            for (int i = 0; i < 150; i++) {
                raceSync.invalidateDelta(DIM, i, 0);
                Thread.yield();
            }
            periodicSimulator.join(3_000L);
            // Final dirty mutation right after periodic flush burst finishes: MUST persist via async flush < 2s!
            raceSync.invalidateDelta(DIM, 255, 0);

            long dl = System.currentTimeMillis() + 2_000L;
            boolean finalSlotPersisted = false;
            while (System.currentTimeMillis() < dl) {
                try (V22ClientSyncState probe = new V22ClientSyncState(raceSyncFile, 0L)) {
                    if (probe.hasDirtyOrAppliedDelta(DIM, 255, 0)) {
                        finalSlotPersisted = true;
                        break;
                    }
                }
                Thread.sleep(15);
            }
            assertTrue(finalSlotPersisted,
                    "requestAsyncFlush MUST reschedule across CLEAN_NOOP races and persist slot (255,0) immediately!");
        }

        // 4. [P2 #4]: Narrow all-air Delta [0, 2] ingested into tall world [-8, 30] MUST record [-8, 30] (actual
        //    written range, NOT narrow [0, 2]), so after restart + world shrink to [-4, 19] it still clears [-8, 30]!
        Path deltaExpandSyncFile = dir.resolve("sync-r17-delta-expanded-ybnd.bin");
        VoxyVelocityLifecycleBridge.onDisconnect();
        VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L);
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));
        try {
            var narrowAirDelta = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(2, 2, 0, 2, true), 3);
            try (V22ClientSyncState sBefore = new V22ClientSyncState(deltaExpandSyncFile, 0L);
                 BandAwareVoxyIngester ingBefore = new BandAwareVoxyIngester()) {
                ingBefore.bindEpochSupplier(() -> 1);
                ingBefore.bindSyncState(sBefore);
                ingBefore.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ingBefore.levelSectionBoundsOverrideForTest = new int[]{-8, 31}; // world sections -8..30
                CountDownLatch done = new CountDownLatch(1);
                assertTrue(ingBefore.submitDelta(
                        1, id, DIM, 2, 2, narrowAirDelta.hash64(), narrowAirDelta.wireBytes(),
                        () -> true, o -> done.countDown()));
                assertTrue(done.await(3, TimeUnit.SECONDS));
                assertArrayEquals(new int[]{-8, 30}, sBefore.getWrittenSectionRange(DIM),
                        "ingestDecodedDelta MUST record actual written [-8, 30] bounds rather than narrow payload [0, 2]!");
            }

            // Restart into shrunk world [-4, 19] and run submitClearColumn -> MUST clear [-8, 30]!
            var clearRangeObserved = new java.util.concurrent.atomic.AtomicReference<int[]>();
            try (V22ClientSyncState sAfter = new V22ClientSyncState(deltaExpandSyncFile, 0L);
                 BandAwareVoxyIngester ingAfter = new BandAwareVoxyIngester()) {
                ingAfter.bindEpochSupplier(() -> 2);
                ingAfter.bindSyncState(sAfter);
                ingAfter.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ingAfter.levelSectionBoundsOverrideForTest = new int[]{-4, 20};
                ingAfter.columnWriteObserverForTest = new BandAwareVoxyIngester.ColumnWriteObserver() {
                    @Override
                    public void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections) {}

                    @Override
                    public void onColumnRangeWritten(
                            int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
                        clearRangeObserved.set(new int[]{lo, hi});
                    }
                };
                assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                        ingAfter.submitClearColumn(2, id, DIM, 2, 2, () -> true));
                assertArrayEquals(new int[]{-8, 30}, clearRangeObserved.get(),
                        "Post-restart clear after narrow-payload Delta in tall world MUST still clear [-8, 30]!");
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }

        // 5. [P2 #5]: Recording 4,100 distinct dimensions into V22ClientSyncState MUST cap exact entries at 4,096,
        //    route overflow dimensions into overflowWrittenSectionBounds, and save a 100% reloadable v22-sync.bin!
        Path manyDimsFile = dir.resolve("sync-r17-4100-dims.bin");
        try (V22ClientSyncState writer = new V22ClientSyncState(manyDimsFile, 0L)) {
            writer.markBaseApplied(DIM, 9, 9, 0x9999_8888L);
            for (int d = 0; d < 4_096; d++) {
                writer.recordWrittenSectionRange("instanced_dim_" + d, -4, 24);
            }
            assertNull(writer.getWrittenSectionRange("never_seen_dim"),
                    "Unseen dimension MUST remain null before any >4,096 overflow dimension is recorded!");
            for (int d = 4_096; d < 4_100; d++) {
                writer.recordWrittenSectionRange("instanced_dim_" + d, -4, 24);
            }
            // Existing entry #0 can still expand even when at 4,096 cap!
            writer.recordWrittenSectionRange("instanced_dim_0", -8, 35);
        }
        assertTrue(Files.isRegularFile(manyDimsFile));
        try (V22ClientSyncState reader = new V22ClientSyncState()) {
            assertTrue(reader.loadFromDisk(manyDimsFile),
                    "v22-sync.bin after 4,100 recordWrittenSectionRange calls MUST remain 100% loadable!");
            assertEquals(0x9999_8888L, reader.getBaseHash(DIM, 9, 9),
                    "Region sync data MUST survive 4,100-dimension YBND cap intact!");
            assertArrayEquals(new int[]{-8, 35}, reader.getWrittenSectionRange("instanced_dim_0"),
                    "Existing dimension within 4,096 cap MUST still expand its Y-bounds!");
            assertArrayEquals(new int[]{-4, 24}, reader.getWrittenSectionRange("instanced_dim_4099"),
                    "Dimensions beyond MAX_WRITTEN_SECTION_BOUNDS_DIMS (4,096) MUST fall back to overflowWrittenSectionBounds!");
        }
    }

    @Test
    void overflowTieUsesInsertionOrderUntilSignificantMovementAndRadiusUsesLivePosition(@TempDir Path dir) {
        var boot = new BridgeControlWire.SyncBootstrap(sampleId("overflow-rank"), 1L, "http://127.0.0.1:9", 8, true);
        try (var sync = new V22ClientSyncState(dir.resolve("rank.bin"), 0L)) {
            var state = new CdnClientSessionState(boot, sync, 1);
            for (int playerX : new int[]{-1, -16}) {
                state.resetDimension(state.dimEpoch + 1, DIM);
                state.onTick(0, 0, 512, true, 1000L);
                for (int i = 0; i < 4096; i++) {
                    state.announceDelta(state.dimEpoch, DIM, i % 64 - 32, i / 64 - 32, i + 1);
                }
                state.announceDelta(state.dimEpoch, DIM, 300, 0, 4097);
                state.announceDelta(state.dimEpoch, DIM, -300, 0, 4098);
                // Within radius + 64 at admission, outside after even a one-chunk move.
                state.announceDelta(state.dimEpoch, DIM, 576, 0, 4099);
                assertEquals(3, state.overflowDeltaCount());

                assertNotNull(state.pollNextLive(512, 1000L));
                state.onTick(playerX, 0, 512, true, 1000L);
                assertEquals(4096, state.queueSize());
                assertEquals(1, state.overflowDeltaCount());
                for (int i = 0; i < 4095; i++) assertNotNull(state.pollNextLive(512, 1000L));
                var promoted = state.pollNextLive(512, 1000L);
                assertNotNull(promoted);
                assertEquals(playerX == -1 ? 300 : -300, promoted.x());
            }
        }
    }

    @Test
    void overflowDeltaPrunePreservesClearColumnAndPreWriteYBoundsRecordAndOverflowYBoundsFallback(
            @TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("r18-final-three-closures-srv");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:9", 8, true);

        // 1. [P2 #1]: rememberOverflowDeltaLocked pruning worstKey from a full 65,536 overflowDeltas when worstKey
        //    is an active clearColumn MUST stage it into deferredDeltas + regionsReadyToReleaseDeferred (NEVER drop)!
        try (V22ClientSyncState sync1 = new V22ClientSyncState(dir.resolve("sync-r18-ov-prune-clear.bin"), 0L)) {
            CdnClientSessionState s1 = new CdnClientSessionState(boot, sync1, 1);
            long nowMs = 500_000L;
            s1.onTick(0, 0, 4096, true, nowMs);

            // Seed applied Delta at far chunk (320, 320) -> region (20, 20)
            sync1.markDeltaApplied(DIM, 320, 320, 0xCC00_3200L);

            // Fill queue (4,096) + 65,535 nearer normal Deltas (within [-135..135])
            long dSeq = 0xA100_0000L;
            for (int i = 0; i < 4_096 + 65_535; i++) {
                int cx = (i % 270) - 135;
                int cz = (i / 270) - 135;
                s1.announceDelta(s1.dimEpoch, DIM, cx, cz, ++dSeq);
            }
            assertEquals(4_096, s1.queueSize());
            assertEquals(65_535, s1.overflowDeltaCount());

            // RegionSnap(0L) on region (20, 20) converts (320, 320) into an active clearColumn in the 65,536th
            // (farthest) slot of overflowDeltas!
            s1.onRegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(20, 20, 0L, new short[0], new long[0])));
            assertEquals(65_536, s1.overflowDeltaCount());
            assertEquals(0, s1.deferredDeltaTotalCount());
            assertEquals(1, s1.activeClearColumnKeysCount());

            // Announce ONE nearer normal Delta at (200, 0) (distSq = 40,000 < 320^2+320^2 = 204,800):
            // overflowDeltas hits 65,537 and prunes worstKey = (320, 320)!
            // MUST stage (320, 320) into deferredDeltas + regionsReadyToReleaseDeferred instead of dropping it!
            s1.announceDelta(s1.dimEpoch, DIM, 200, 0, ++dSeq);
            assertEquals(65_536, s1.overflowDeltaCount());
            assertEquals(1, s1.deferredDeltaTotalCount(),
                    "Evicted active clearColumn from overflowDeltas MUST be staged into deferredDeltas!");
            assertEquals(0L, s1.deferredDeltaHash(DIM, 320, 320));
            assertEquals(1, s1.activeClearColumnKeysCount(),
                    "activeClearColumnKeys MUST retain the deferred-staged clearColumn!");

            // Drain 2 normal tasks via pollNextLive, then run onTick -> refillOverflowLocked promotes 2 items
            // from overflowDeltas into queue (dropping overflowDeltas below 65,536) and
            // drainPendingDeferredReleasesLocked promotes (320, 320) back out of deferredDeltas!
            for (int k = 0; k < 2; k++) {
                var nt = s1.pollNextLive(4096, nowMs);
                assertNotNull(nt);
                assertFalse(nt.isClearColumn());
                assertTrue(s1.tryCommitDeltaApplied(nt));
                s1.onDeltaFinished(nt, true, false, false, nowMs);
            }
            s1.onTick(0, 0, 4096, true, nowMs);
            assertEquals(0, s1.deferredDeltaTotalCount(),
                    "Once overflowDeltas frees a slot on tick refill, regionsReadyToReleaseDeferred MUST release the clearColumn!");
            assertEquals(65_535, s1.overflowDeltaCount());
            assertEquals(1, s1.activeClearColumnKeysCount());

            // Poll and execute the preserved clearColumn via O(1) pollNextClearColumnOnly!
            var preservedClear = s1.pollNextClearColumnOnly(4096, nowMs);
            assertNotNull(preservedClear, "Preserved clearColumn MUST be pollable and NEVER lost!");
            assertTrue(preservedClear.isClearColumn());
            assertEquals(320, preservedClear.x());
            assertEquals(320, preservedClear.z());
            assertTrue(s1.tryCommitDeltaCleared(preservedClear));
            s1.onDeltaFinished(preservedClear, true, false, false, nowMs);
            assertEquals(0, s1.activeClearColumnKeysCount());
        }

        // 2. [P2 #2]: BandAwareVoxyIngester MUST record actual written [colLo, colHi] BEFORE writing across
        //    submitBase (recording [clearLo, clearHi] when dirty/absent mask is present), submitDelta, and
        //    submitClearColumn — already visible inside the write callback BEFORE returning DROPPED_STALE!
        Path preWriteSyncFile = dir.resolve("sync-r18-prewrite-ybnd.bin");
        VoxyVelocityLifecycleBridge.onDisconnect();
        VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1L);
        try {
            String netherDim = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");
            String endDim = CdnUrlSchema.encodeDimensionKey("minecraft:the_end");
            var narrowBase = makeBase(0, 0, 0, 0); // payload sections -4..19, plus dirty slot mask
            var narrowDelta = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(3, 3, 0, 2, true), 3);

            try (V22ClientSyncState s2 = new V22ClientSyncState(preWriteSyncFile, 0L);
                 BandAwareVoxyIngester ing2 = new BandAwareVoxyIngester()) {
                ing2.bindEpochSupplier(() -> 1);
                ing2.bindSyncState(s2);

                // 2a. Pre-write RETRYABLE_NOT_READY (Voxy still on unaligned lobby directory) MUST NOT record Y-bounds!
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, sampleId("r18-unaligned-lobby")));
                ing2.levelSectionBoundsOverrideForTest = new int[]{-12, 40};
                assertEquals(CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY,
                        ing2.submitClearColumn(1, id, endDim, 0, 0, () -> true));
                assertNull(s2.getWrittenSectionRange(endDim),
                        "RETRYABLE_NOT_READY before Voxy target alignment MUST NOT record Y-bounds!");

                // Align Voxy directory to id
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));

                // 2b. submitBase with dirty mask in tall world [-10, 34]: bounds MUST ALREADY be visible inside
                //     the write callback BEFORE returning DROPPED_STALE!
                var observedDuringBaseWrite = new java.util.concurrent.atomic.AtomicReference<int[]>();
                ing2.voxyWriteOverrideForTest = eid -> {
                    observedDuringBaseWrite.set(s2.getWrittenSectionRange(DIM));
                    return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
                };
                ing2.levelSectionBoundsOverrideForTest = new int[]{-10, 35};
                long[] dirtyMask = new long[V22Codec.PRESENCE_BITMAP_LONGS];
                dirtyMask[0] = 0b10L; // slot 1 dirty-absent -> triggers clearLo..clearHi [-10, 34]
                CountDownLatch baseLatch = new CountDownLatch(1);
                assertTrue(ing2.submitBase(
                        1, id, DIM, 0, 0, narrowBase.hash64(), narrowBase.wireBytes(),
                        dirtyMask, () -> true, o -> baseLatch.countDown()));
                assertTrue(baseLatch.await(3, TimeUnit.SECONDS));
                assertArrayEquals(new int[]{-10, 34}, observedDuringBaseWrite.get(),
                        "submitBase MUST record [clearLo, clearHi] [-10, 34] BEFORE entering Voxy write!");
                assertArrayEquals(new int[]{-10, 34}, s2.getWrittenSectionRange(DIM));

                // 2c. submitDelta in tall world [-6, 27]: bounds MUST ALREADY be visible inside write BEFORE DROPPED_STALE!
                var observedDuringDeltaWrite = new java.util.concurrent.atomic.AtomicReference<int[]>();
                ing2.voxyWriteOverrideForTest = eid -> {
                    observedDuringDeltaWrite.set(s2.getWrittenSectionRange(netherDim));
                    return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
                };
                ing2.levelSectionBoundsOverrideForTest = new int[]{-6, 28};
                CountDownLatch deltaLatch = new CountDownLatch(1);
                assertTrue(ing2.submitDelta(
                        1, id, netherDim, 3, 3, narrowDelta.hash64(), narrowDelta.wireBytes(),
                        () -> true, o -> deltaLatch.countDown()));
                assertTrue(deltaLatch.await(3, TimeUnit.SECONDS));
                assertArrayEquals(new int[]{-6, 27}, observedDuringDeltaWrite.get(),
                        "submitDelta MUST record [-6, 27] BEFORE entering Voxy write!");
                assertArrayEquals(new int[]{-6, 27}, s2.getWrittenSectionRange(netherDim));

                // 2d. submitClearColumn in tall world [-12, 39]: bounds MUST ALREADY be visible inside write BEFORE DROPPED_STALE!
                var observedDuringClearWrite = new java.util.concurrent.atomic.AtomicReference<int[]>();
                ing2.voxyWriteOverrideForTest = eid -> {
                    observedDuringClearWrite.set(s2.getWrittenSectionRange(endDim));
                    return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
                };
                ing2.levelSectionBoundsOverrideForTest = new int[]{-12, 40};
                assertEquals(CdnLodFetcher.IngestOutcome.DROPPED_STALE,
                        ing2.submitClearColumn(1, id, endDim, 0, 0, () -> true));
                assertArrayEquals(new int[]{-12, 39}, observedDuringClearWrite.get(),
                        "submitClearColumn MUST record [-12, 39] BEFORE entering Voxy write!");
                assertArrayEquals(new int[]{-12, 39}, s2.getWrittenSectionRange(endDim));
            }

            // 3. [P2 #3 + R19 #1/#2/#3]: Beyond 4,096 exact dimensions, overflowWrittenSectionBounds persists under ""
            //    in YBND, BandAwareVoxyIngester treats bound V22ClientSyncState as single source of truth (zero dual-table
            //    split after restart!), newly created exact entries inherit overflowWrittenSectionBounds when < 4,096,
            //    and SYNC_VERSION=22 single-"" vs duplicate-"" YBND trailers are positively/negatively verified!
            Path overflowYBoundsFile = dir.resolve("sync-r18-overflow-ybnd.bin");
            var tallDelta4096 = V22Codec.encodeDelta(
                    V22Codec.ColumnPayload.allAir(4, 4, -8, 30, true), 3);
            try (V22ClientSyncState s3Before = new V22ClientSyncState(overflowYBoundsFile, 0L);
                 BandAwareVoxyIngester ing3Before = new BandAwareVoxyIngester()) {
                for (int d = 0; d < 4_096; d++) {
                    s3Before.recordWrittenSectionRange("instanced_dim_" + d, -4, 19);
                }
                assertNull(s3Before.getWrittenSectionRange("instanced_dim_4096"),
                        "Before overflow write, 4,097th dimension MUST return null!");

                ing3Before.bindEpochSupplier(() -> 1);
                ing3Before.bindSyncState(s3Before);
                ing3Before.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;
                ing3Before.levelSectionBoundsOverrideForTest = new int[]{-8, 31};
                CountDownLatch d4096Latch = new CountDownLatch(1);
                assertTrue(ing3Before.submitDelta(
                        1, id, "instanced_dim_4096", 4, 4, tallDelta4096.hash64(), tallDelta4096.wireBytes(),
                        () -> true, o -> d4096Latch.countDown()));
                assertTrue(d4096Latch.await(3, TimeUnit.SECONDS));

                assertArrayEquals(new int[]{-4, 19}, s3Before.getWrittenSectionRange("instanced_dim_0"),
                        "Exact dimension #0 MUST keep its exact [-4, 19] bounds unpolluted by overflow!");
                assertArrayEquals(new int[]{-8, 30}, s3Before.getWrittenSectionRange("instanced_dim_4096"),
                        "4,097th dimension MUST record [-8, 30] into overflowWrittenSectionBounds!");
            }

            // Reload from disk after restart:
            // First drive 4,097 NEW post-restart dimension writes [-10, 32] through ing3After BEFORE touching
            // "instanced_dim_0"! Because s3After is the single source of truth (no separate ingester memory table union!),
            // "instanced_dim_0" MUST still clear strictly [-4, 19] after shrinking world to [-4, 19]!
            CdnIdentity otherServerId = sampleId("r18-other-isolated-srv");
            try (V22ClientSyncState s3After = new V22ClientSyncState(overflowYBoundsFile, 0L);
                 V22ClientSyncState otherSync = new V22ClientSyncState(dir.resolve("sync-r18-other.bin"), 0L);
                 BandAwareVoxyIngester ing3After = new BandAwareVoxyIngester()) {
                assertArrayEquals(new int[]{-8, 30}, s3After.getWrittenSectionRange("instanced_dim_4096"));
                assertArrayEquals(new int[]{-4, 19}, s3After.getWrittenSectionRange("instanced_dim_0"));

                ing3After.bindEpochSupplier(() -> 2);
                ing3After.bindSyncStateResolver(eid -> otherServerId.equals(eid) ? otherSync : s3After);
                ing3After.voxyWriteOverrideForTest = eid -> CdnLodFetcher.IngestOutcome.APPLIED;

                // Touch 4,097 post-restart dimensions in tall world [-10, 32] before ever touching instanced_dim_0
                ing3After.levelSectionBoundsOverrideForTest = new int[]{-10, 33};
                for (int d = 0; d < 4_097; d++) {
                    assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                            ing3After.submitClearColumn(2, id, "post_restart_dim_" + d, 0, 0, () -> true));
                }

                // Now shrink world to [-4, 19]
                ing3After.levelSectionBoundsOverrideForTest = new int[]{-4, 20};
                var lastRange = new java.util.concurrent.atomic.AtomicReference<int[]>();
                ing3After.columnWriteObserverForTest = new BandAwareVoxyIngester.ColumnWriteObserver() {
                    @Override
                    public void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections) {}

                    @Override
                    public void onColumnRangeWritten(
                            int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
                        lastRange.set(new int[]{lo, hi});
                    }
                };

                assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                        ing3After.submitClearColumn(2, id, "instanced_dim_4096", 4, 4, () -> true));
                assertArrayEquals(new int[]{-10, 32}, lastRange.get(),
                        "Overflow dimension MUST clear expanded [-10, 32] via s3After single source of truth!");

                assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                        ing3After.submitClearColumn(2, id, "instanced_dim_0", 0, 0, () -> true));
                assertArrayEquals(new int[]{-4, 19}, lastRange.get(),
                        "Exact dimension #0 MUST clear strictly [-4, 19] with ZERO dual-table memory overflow pollution!");

                VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(otherServerId, 2L);
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, otherServerId));
                assertEquals(CdnLodFetcher.IngestOutcome.APPLIED,
                        ing3After.submitClearColumn(2, otherServerId, "instanced_dim_4096", 4, 4, () -> true));
                assertArrayEquals(new int[]{-4, 19}, lastRange.get(),
                        "Different CdnIdentity MUST remain 100% isolated from previous server's overflow Y-bounds!");
            }

            // Positive control (SYNC_VERSION = 22, 1 exact dim + 1 single "" overflow entry -> < 4,096 exact dims!):
            // 1) MUST load cleanly (returns true)!
            // 2) Recording narrow [0, 2] on a new dimension MUST inherit [-8, 30] from overflowWrittenSectionBounds
            //    and NEVER narrow it down to [0, 2]!
            Path validSingleOverflowFile = dir.resolve("sync-r19-valid-single-overflow-ybnd.bin");
            WireBytes.Writer wOk = new WireBytes.Writer(64);
            wOk.writeInt(0x56323253); // SYNC_MAGIC ("V22S")
            wOk.writeByte(22);        // SYNC_VERSION = 22
            wOk.writeVarInt(0);       // 0 regions
            wOk.writeInt(0x59424E44); // YBOUNDS_TRAILER_MAGIC ("YBND")
            wOk.writeVarInt(2);       // 1 exact dim + 1 single "" overflow entry
            wOk.writeUtf("exact_dim", 256);
            wOk.writeInt(-4);
            wOk.writeInt(19);
            wOk.writeUtf("", 256);
            wOk.writeInt(-8);
            wOk.writeInt(30);
            byte[] okBody = wOk.toByteArray();
            ByteBuffer okBuf = ByteBuffer.allocate(okBody.length + 8).order(ByteOrder.BIG_ENDIAN);
            okBuf.put(okBody);
            okBuf.putLong(Xxh3Hash64.rawHash(okBody));
            Files.write(validSingleOverflowFile, okBuf.array());

            try (V22ClientSyncState okReader = new V22ClientSyncState()) {
                assertTrue(okReader.loadFromDisk(validSingleOverflowFile),
                        "SYNC_VERSION=22 YBND trailer with 1 exact dim + 1 single empty-string overflow key MUST load!");
                assertArrayEquals(new int[]{-4, 19}, okReader.getWrittenSectionRange("exact_dim"));
                assertArrayEquals(new int[]{-8, 30}, okReader.getWrittenSectionRange("overflow_dep_dim"));

                // Narrow [0, 2] write on "overflow_dep_dim" while exact map size (1) < 4,096 MUST inherit [-8, 30]!
                okReader.recordWrittenSectionRange("overflow_dep_dim", 0, 2);
                assertArrayEquals(new int[]{-8, 30}, okReader.getWrittenSectionRange("overflow_dep_dim"),
                        "Creating new exact entry when overflowWrittenSectionBounds != null MUST inherit [-8, 30] and NEVER narrow!");
                assertArrayEquals(new int[]{-4, 19}, okReader.getWrittenSectionRange("exact_dim"),
                        "Existing exact_dim entry MUST remain [-4, 19]!");
            }

            // Negative control (identical SYNC_VERSION = 22 header, but 2 duplicate "" overflow entries):
            // MUST hit seenOverflowYBounds and return false!
            Path dupOverflowFile = dir.resolve("sync-r18-dup-overflow-ybnd.bin");
            WireBytes.Writer w = new WireBytes.Writer(64);
            w.writeInt(0x56323253); // SYNC_MAGIC ("V22S")
            w.writeByte(22);        // SYNC_VERSION = 22
            w.writeVarInt(0);       // 0 regions
            w.writeInt(0x59424E44); // YBOUNDS_TRAILER_MAGIC ("YBND")
            w.writeVarInt(2);       // 2 records, both "" -> duplicate overflow entry!
            w.writeUtf("", 256);
            w.writeInt(-8);
            w.writeInt(30);
            w.writeUtf("", 256);
            w.writeInt(-4);
            w.writeInt(20);
            byte[] body = w.toByteArray();
            long checksum = Xxh3Hash64.rawHash(body);
            ByteBuffer dupBuf = ByteBuffer.allocate(body.length + 8).order(ByteOrder.BIG_ENDIAN);
            dupBuf.put(body);
            dupBuf.putLong(checksum);
            Files.write(dupOverflowFile, dupBuf.array());
            try (V22ClientSyncState corruptReader = new V22ClientSyncState()) {
                assertFalse(corruptReader.loadFromDisk(dupOverflowFile),
                        "SYNC_VERSION=22 YBND trailer with duplicate empty-string overflow keys MUST be rejected by seenOverflowYBounds!");
            }
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }
}
