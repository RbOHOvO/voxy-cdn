package dev.vox.lss.mctg.client;

import com.sun.net.httpserver.HttpServer;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.farplayers.FarPlayerRichWire;
import net.minecraft.client.renderer.LightTexture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit tests covering all client-side red-team audit fixes:
 * C-P0-1, C-P0-2, C-P0-3, C-P0-5, C-P1-1, C-P1-2, C-P1-3, C-P1-4, C-P1-5, C-P1-6,
 * C-P2-1, C-P2-2, and C-P2-3.
 */
class MctgClientAuditFixesTest {

    private static final String DIM = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    private static CdnIdentity sampleId(String srv) {
        return new CdnIdentity("cluster-audit", srv, "world-01", 1L, "policy-v22", CdnIdentity.CURRENT_SCHEMA_VERSION);
    }

    private static V22Codec.EncodedBlob makeBase(int rx, int rz, int colCx, int colCz) {
        int localIdx = CdnUrlSchema.localChunkIndex(colCx, colCz);
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        bitmap[localIdx >>> 6] |= 1L << (localIdx & 63);
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        cols[localIdx] = V22Codec.BaseColumn.ALL_AIR;
        return V22Codec.encodeBase(new V22Codec.BasePayload(rx, rz, -4, 19, true, bitmap, List.of(), cols), 3);
    }

    private static V22Codec.EncodedBlob makeDelta(int cx, int cz) {
        return V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, cz, -4, 19, true), 3);
    }

    @Test
    void readsJarFilenameFromWindowsSecureJarCodeSource() {
        String name = "voxy-cdn-neoforge-1.0.3alpha.jar";
        assertEquals(name, MctgClientNetBridge.jarName(java.net.URI.create(
                "union:/E:/Minecraft/My%20Pack/mods/" + name + "%23258!/")));
        assertEquals(name, MctgClientNetBridge.jarName(java.net.URI.create("file:/mods/" + name)));
        assertNull(MctgClientNetBridge.jarName(java.net.URI.create("file:/build/classes/java/main/")));
        assertNull(MctgClientNetBridge.jarName(java.net.URI.create("file:/mod.jar-cache/classes/")));
    }

    @Test
    void summaryCountsOnlyWorkSinceBootstrapAndIgnoresEmptyResets() {
        try (var sink = new BandAwareVoxyIngester(); var fetcher = new CdnLodFetcher(sink, id -> null)) {
            var boot = new BridgeControlWire.SyncBootstrap(sampleId("summary"), 1, "http://localhost", 4, true);
            fetcher.onSyncBootstrap(boot);
            assertNull(fetcher.sessionSummary());
            fetcher.activeSyncState().markDeltaApplied(DIM, 0, 0, 17L);
            fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(DIM, List.of(), List.of(
                    new BridgeControlWire.BaseMergeItem(0, 0, 0L, 32L, new short[]{0}, new long[]{17L}))));
            String expected = "vss-mctg: session summary bases=0 ff=1 deltas=0 cols=0 downKB=0 "
                    + "directCanary=untested uniformMipSkip=untested pacingMs=0 detachedCloses=0";
            assertEquals(expected, fetcher.sessionSummary());
            fetcher.onSyncBootstrap(boot);
            assertEquals(expected, fetcher.sessionSummary());
            fetcher.resetSession();
            assertNull(fetcher.sessionSummary());
            fetcher.onSyncBootstrap(boot);
            assertNull(fetcher.sessionSummary());
        }
    }

    @AfterEach
    void restoreGlobalTestOverrides() {
        VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(null);
        VoxyVelocityLifecycleBridge.setVoxyVanillaIngestEnabledForTest(null);
        FarPlayerRichClientRenderer.resetStateForTest();
    }

    // =========================================================================
    // C-P0-1: Silent suspension when VoxyCommon.isAvailable()==false or disabled
    // =========================================================================
    @Test
    void recoveryDirectoryReplaysAlreadyReceiptedTargets(@TempDir Path dir) {
        var id = sampleId("cache-recovery");
        try (var sink = new BandAwareVoxyIngester();
             var fetcher = new CdnLodFetcher(sink, identity ->
                     VoxyVelocityLifecycleBridge.cachePath(dir, identity).resolve("v22-sync.bin"), true)) {
            var boot = new BridgeControlWire.SyncBootstrap(id, 1, "http://127.0.0.1:18080", 4, true);
            fetcher.onSyncBootstrap(boot);
            var previous = fetcher.activeSyncState();
            previous.markBaseApplied(DIM, 0, 0, 73L);
            fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                    new BridgeControlWire.RegionSnap(0, 0, 73L, new short[0], new long[0]))));
            assertEquals(0, fetcher.queueSizeForTest());
            VoxyVelocityLifecycleBridge.poisonStorage(id.localStorageDirectoryName());
            fetcher.tick(DIM, 0, 0, 64);
            assertNotEquals(previous.syncFile(), fetcher.activeSyncState().syncFile());
            assertEquals(0, fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
            assertEquals(1, fetcher.queueSizeForTest());
        } finally {
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
        }
    }

    @Test
    void teleportCancelsInFlightBaseAndDeltaWithoutLosingReturnTripTargets() {
        var boot = new BridgeControlWire.SyncBootstrap(sampleId("flight"), 1, "http://localhost", 4, true);
        var state = new CdnClientSessionState(boot, new V22ClientSyncState(), 1);
        state.ensureActiveDimension(DIM, () -> 1);
        state.onTick(0, 0, 64, true, 1000);
        state.onRegionBaselineBatch(DIM, List.of(
                new BridgeControlWire.RegionSnap(0, 0, 15, new short[0], new long[0])));
        state.onBeat15sUpdate(DIM, List.of(), List.of(new BridgeControlWire.DeltaItem(32, 0, 17)));
        var base = state.pollNextLive(64, 1000);
        var delta = state.pollNextLive(64, 1000);
        assertTrue(base.isBase());
        assertFalse(delta.isBase());
        var pending = new java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<java.io.InputStream>>();
        base.onTransferAbandoned(() -> CdnLodFetcher.abortHttpTransfer(pending));
        state.onTick(2000, 2000, 64, true, 1050);
        assertTrue(pending.isCancelled());
        var aborts = new AtomicInteger();
        delta.onTransferAbandoned(aborts::incrementAndGet); // Lost interest before HTTP registration.
        assertEquals(1, aborts.get());
        assertFalse(state.isStillCurrent(base));
        assertFalse(state.isStillCurrentLockFree(delta));
        state.onBaseFinished(base, false, false, false, 1050);
        state.onDeltaFinished(delta, false, false, false, 1050);
        assertNull(state.pollNextLive(64, 1050));
        state.onTick(0, 0, 64, true, 1100);
        assertEquals(15, state.pollNextLive(64, 1100).hash64());
        assertEquals(17, state.pollNextLive(64, 1100).hash64());
    }

    @Test
    void supersededBodyClosesAfterCurrentReadForExactAndChunkedResponses() throws Exception {
        for (long length : new long[]{64, -1}) {
            var live = new java.util.concurrent.atomic.AtomicBoolean(true);
            var closed = new java.util.concurrent.atomic.AtomicBoolean();
            var stream = new java.io.ByteArrayInputStream(new byte[64]) {
                @Override public int read(byte[] buffer, int start, int count) {
                    assertTrue(live.getAndSet(false));
                    return super.read(buffer, start, 1);
                }
                @Override public void close() { closed.set(true); }
            };
            assertNull(CdnLodFetcher.readAllBounded(stream, length, 64, 0, live::get));
            assertEquals(63, stream.available());
            assertTrue(closed.get());
        }
    }

    @Test
    void fetcherSuspendsHttpAndViewSyncWhenVoxyUnavailableOrDisabled(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("p0-1-srv");
        var base = makeBase(0, 0, 0, 0);
        String basePath = CdnUrlSchema.basePath(id, DIM, 0, 0, base.hash64());

        AtomicInteger httpHits = new AtomicInteger();
        List<BridgeControlWire.ClientViewSync> viewSyncs = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                httpHits.incrementAndGet();
                if (ex.getRequestURI().getPath().equals(basePath)) {
                    ex.sendResponseHeaders(200, base.wireBytes().length);
                    ex.getResponseBody().write(base.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            AtomicBoolean runtimeUsable = new AtomicBoolean(false);
            AtomicInteger applied = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    applied.incrementAndGet();
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    a.run(); c.run(); return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return applied.get(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("v22-sync.bin"))) {
                fetcher.setRuntimeUsableSupplier(runtimeUsable::get);
                fetcher.setControlSender(raw -> {
                    var msg = BridgeControlWire.decode(raw);
                    if (msg instanceof BridgeControlWire.ClientViewSync vs) viewSyncs.add(vs);
                    return true;
                });
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, base.hash64(), new short[0], new long[0]))));

                // Tick repeatedly while Voxy is unavailable/disabled -> ZERO HTTP hits, ZERO ClientViewSync!
                for (int i = 0; i < 5; i++) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(0, httpHits.get(), "Suspended fetcher MUST NOT hit CDN while Voxy is disabled/unavailable");
                assertTrue(viewSyncs.isEmpty(), "Suspended fetcher MUST NOT emit ClientViewSync");
                assertTrue(fetcher.statusSummary().contains("SUSPENDED"));

                // Re-enable Voxy -> immediately resumes ViewSync and downloads queued Base!
                runtimeUsable.set(true);
                long deadline = System.currentTimeMillis() + 3_000L;
                while (applied.get() < 1 && System.currentTimeMillis() < deadline) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertEquals(1, applied.get());
                assertEquals(1, httpHits.get());
                assertFalse(viewSyncs.isEmpty());
            }
        } finally {
            server.stop(0);
        }
    }

    // =========================================================================
    // C-P0-2, C-P1-5 (client half), C-P2-3(4): Rich renderer stream suppression,
    // pre-level buffer, dynamic sky light, vehicle backoff, negative entity IDs
    // =========================================================================
    @Test
    void richRendererStreamSuppressionPreLevelBufferDynamicLightVehicleBackoffAndNegativeIds() {
        AtomicLong fakeNanos = new AtomicLong(10_000_000_000L);
        FarPlayerRichClientRenderer.resetStateForTest();
        FarPlayerRichClientRenderer.setNanoClockForTest(fakeNanos::get);

        assertFalse(FarPlayerRichClientRenderer.isRichStreamActive());

        // Encode a valid RichBatchFrame arriving while Minecraft.getInstance().level == null (login/respawn window)
        var action = new FarPlayerRichWire.ActionVisualState(
                (byte) 0, true, false, false, false, true, false, false, false, 0x7F, false, false, 0, 1, false);
        var eq = new FarPlayerRichWire.EquipmentPayload(FarPlayerRichWire.EquipmentProfile.NONE, 0, null, null);
        var trainSnap = new FarPlayerRichWire.ComplexVehicleSnapshot(
                777, "create:carriage_contraption", 100.0, 64.0, 200.0, 90f, 0f, 90f, 90f,
                true, false, false, false, true, UUID.randomUUID(), 0, 1, true, new byte[]{1, 2, 3}, new byte[]{4, 5});
        var entry = new FarPlayerRichWire.RichPlayerEntry(
                UUID.randomUUID(), "TrainRider", 100.0, 65.0, 200.0, 90f, 0f, 90f, 90f,
                action, eq, 0, null, List.of(trainSnap));
        byte[] wire = FarPlayerRichWire.encode(new FarPlayerRichWire.RichBatchFrame(1, 100L, 0, 1, List.of(entry)));

        FarPlayerRichClientRenderer.handleBatch(wire);
        assertTrue(FarPlayerRichClientRenderer.isRichStreamActive(),
                "Valid rich batch MUST activate isRichStreamActive() to suppress legacy FarPlayerRenderer");
        assertEquals(1, FarPlayerRichClientRenderer.bufferedPreLevelFrameCountForTest(),
                "Initial vehicle/roster batch arriving while level==null MUST be buffered for first tick");

        // Advance past 3.5s active window -> legacy suppression expires cleanly
        fakeNanos.addAndGet(FarPlayerRichClientRenderer.RICH_STREAM_ACTIVE_WINDOW_NANOS + 1_000_000L);
        assertFalse(FarPlayerRichClientRenderer.isRichStreamActive());

        // Dynamic dimension-aware packedLight (C-P0-2)
        int vanillaBlock7 = LightTexture.pack(7, 0); // e.g., C2ME unbaked sky=0 with torch block=7
        assertEquals(LightTexture.FULL_BRIGHT,
                FarPlayerRichClientRenderer.computeDynamicPackedLight(true, true, false, 0.2f, vanillaBlock7));
        // Overworld noon (skyBrightness=1.0f): sky=15, preserves block=7
        assertEquals(LightTexture.pack(7, 15),
                FarPlayerRichClientRenderer.computeDynamicPackedLight(false, true, false, 1.0f, vanillaBlock7));
        // Overworld midnight (skyBrightness=0.2f): sky=3 (NOT 15 FULL_SKY!), preserves block=7
        assertEquals(LightTexture.pack(7, 3),
                FarPlayerRichClientRenderer.computeDynamicPackedLight(false, true, false, 0.2f, vanillaBlock7));
        // Nether (hasSkyLight=false, hasCeiling=true) & End (hasSkyLight=false): sky=0, preserves block=7
        assertEquals(LightTexture.pack(7, 0),
                FarPlayerRichClientRenderer.computeDynamicPackedLight(false, false, true, 1.0f, vanillaBlock7));
        assertEquals(LightTexture.pack(7, 0),
                FarPlayerRichClientRenderer.computeDynamicPackedLight(false, false, false, 1.0f, vanillaBlock7));

        // Vehicle render exception bounded backoff without permanently nulling vs.entity (C-P1-5)
        FarPlayerRichClientRenderer.ProxyVehicleState vs = new FarPlayerRichClientRenderer.ProxyVehicleState();
        assertEquals(250_000_000L, vs.recordRenderFailure(1_000_000_000L));
        assertEquals(1, vs.consecutiveRenderFailures);
        assertEquals(1_250_000_000L, vs.retryAfterNanos);
        assertEquals(500_000_000L, vs.recordRenderFailure(1_250_000_000L));
        assertEquals(1_000_000_000L, vs.recordRenderFailure(1_750_000_000L));
        vs.recordRenderSuccess();
        assertEquals(0, vs.consecutiveRenderFailures);
        assertEquals(0L, vs.retryAfterNanos);

        // Collision-free atomic negative entity ID allocator probing occupied IDs (C-P2-3(4))
        Set<Integer> occupied = new HashSet<>();
        int firstCandidate = FarPlayerRichClientRenderer.SYNTH_ENTITY_ID_START - 1;
        occupied.add(firstCandidate);
        occupied.add(firstCandidate - 1);
        int allocated = FarPlayerRichClientRenderer.allocateSyntheticEntityId(id -> !occupied.contains(id));
        assertEquals(firstCandidate - 2, allocated, "Allocator MUST skip IDs occupied in ClientLevel");
        assertTrue(allocated < 0);
    }

    // =========================================================================
    // C-P0-3: clearCacheAndResync / reset pipeline drains, wipes sync, replays
    // =========================================================================
    @Test
    void clearCacheAndResyncDrainsWipesSyncReplaysBaselineAndResendsViewSync(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("p0-3-reset");
        var base = makeBase(0, 0, 0, 0);
        String basePath = CdnUrlSchema.basePath(id, DIM, 0, 0, base.hash64());

        AtomicInteger httpDownloads = new AtomicInteger();
        List<BridgeControlWire.ClientViewSync> viewSyncs = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                if (ex.getRequestURI().getPath().equals(basePath)) {
                    httpDownloads.incrementAndGet();
                    ex.sendResponseHeaders(200, base.wireBytes().length);
                    ex.getResponseBody().write(base.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            AtomicInteger applied = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    applied.incrementAndGet();
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    a.run(); c.run(); return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return applied.get(); }
            };

            Path syncFile = dir.resolve("v22-sync.bin");
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> syncFile)) {
                fetcher.setControlSender(raw -> {
                    var msg = BridgeControlWire.decode(raw);
                    if (msg instanceof BridgeControlWire.ClientViewSync vs) viewSyncs.add(vs);
                    return true;
                });
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, base.hash64(), new short[0], new long[0]))));

                long dl1 = System.currentTimeMillis() + 3_000L;
                while (applied.get() < 1 && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 96);
                    Thread.sleep(20);
                }
                assertEquals(1, applied.get());
                assertEquals(1, httpDownloads.get());
                assertEquals(base.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));

                viewSyncs.clear();
                AtomicBoolean wipeCallbackRanWhileSessionPaused = new AtomicBoolean(false);
                fetcher.clearCacheAndResync(() -> {
                    assertFalse(fetcher.hasActiveSession(),
                            "Fetcher session MUST be paused and drained while Voxy DB directory is wiped!");
                    wipeCallbackRanWhileSessionPaused.set(true);
                });

                assertTrue(wipeCallbackRanWhileSessionPaused.get());
                assertTrue(fetcher.hasActiveSession());
                assertTrue(viewSyncs.size() >= 2,
                        "clearCacheAndResync MUST send radius=0 reset + expansion ClientViewSync to clear sentBaseRegions");
                assertEquals(0, viewSyncs.get(0).desiredRadiusChunks());
                assertEquals(96, viewSyncs.get(viewSyncs.size() - 1).desiredRadiusChunks());

                // Even without a new RegionBaselineBatch from server yet, preserved RegionSnap target re-downloads!
                long dl2 = System.currentTimeMillis() + 3_000L;
                while (applied.get() < 2 && System.currentTimeMillis() < dl2) {
                    fetcher.tick(DIM, 0, 0, 96);
                    Thread.sleep(20);
                }
                assertEquals(2, applied.get(), "Wiped region MUST re-download and re-apply cleanly");
                assertEquals(2, httpDownloads.get());
            }
        } finally {
            server.stop(0);
        }
    }

    // =========================================================================
    // C-P0-5: SavingService (800/1500) & IngestService queue backpressure probes
    // =========================================================================
    public static class StubSavingService {
        static int tasks;
        public int getTaskCount() { return tasks; }
    }

    public static class StubIngestService {
        static int tasks;
        public int getTaskCount() { return tasks; }
    }

    public static class StubVoxyInstanceWithServices {
        public final StubSavingService savingService = new StubSavingService();
        private final StubIngestService ingest = new StubIngestService();
        public StubIngestService getIngestService() { return ingest; }
    }

    public static class StubVoxyCommonForQueues {
        static final StubVoxyInstanceWithServices INST = new StubVoxyInstanceWithServices();
        public static StubVoxyInstanceWithServices getInstance() { return INST; }
    }

    @Test
    void ingesterSavingAndIngestQueueProbesThrottleCapacityAndConcurrency() {
        BandAwareVoxyIngester.InstanceQueueProbe probe = BandAwareVoxyIngester.resolveInstanceQueueProbe(
                StubVoxyCommonForQueues.class, StubVoxyInstanceWithServices.class);
        assertNotNull(probe, "Must reflectively bind field-backed savingService and getter-backed ingestService");
        StubSavingService.tasks = 950;
        StubIngestService.tasks = 600;
        assertEquals(950, probe.readSavingTaskCount());
        assertEquals(600, probe.readIngestTaskCount());

        AtomicInteger savingDepth = new AtomicInteger(0);
        AtomicInteger ingestDepth = new AtomicInteger(0);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.voxyMeshQueueSupplierForTest = () -> 0; // Simulate underground/looking down (renderGen == 0!)
            ingester.voxySavingQueueSupplierForTest = savingDepth::get;
            ingester.voxyIngestQueueSupplierForTest = ingestDepth::get;

            assertTrue(ingester.hasDecodeCapacity());
            assertEquals(6, ingester.recommendedMaxConcurrentStreams(30_000L, 6));

            // Soft cap (800..1499): still accepts streams, but throttles concurrency from 6 down to 2!
            savingDepth.set(850);
            assertTrue(ingester.hasDecodeCapacity());
            assertEquals(2, ingester.recommendedMaxConcurrentStreams(30_000L, 6));

            // Hard cap (>= 1500): completely blocks new decode admissions well before Voxy's 5000 cliff!
            savingDepth.set(1_500);
            assertFalse(ingester.hasDecodeCapacity(),
                    "savingService >= 1500 MUST halt decode capacity even when renderGen == 0");
            assertEquals(1, ingester.recommendedMaxConcurrentStreams(30_000L, 6));

            // Reset savingService, trip ingestService hard cap (>= 1024)
            savingDepth.set(0);
            ingestDepth.set(1_024);
            assertFalse(ingester.hasDecodeCapacity(),
                    "ingestService >= 1024 MUST halt decode capacity");
        }
    }

    // =========================================================================
    // C-P1-1: Pre-reserved decode budget preserves syncState & reuses staged RAM Base
    // =========================================================================
    @Test
    void localBackpressurePreservesSyncStateAndReusesStagedBaseWithoutRedownload(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("p1-1-staged");
        var oldBase = makeBase(0, 0, 0, 0);
        var newBase = makeBase(0, 0, 1, 1);
        String newBasePath = CdnUrlSchema.basePath(id, DIM, 0, 0, newBase.hash64());

        AtomicInteger httpHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                if (ex.getRequestURI().getPath().equals(newBasePath)) {
                    httpHits.incrementAndGet();
                    ex.sendResponseHeaders(200, newBase.wireBytes().length);
                    ex.getResponseBody().write(newBase.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            Path syncFile = dir.resolve("v22-sync.bin");
            try (V22ClientSyncState seed = new V22ClientSyncState(syncFile, 0L)) {
                seed.markBaseApplied(DIM, 0, 0, oldBase.hash64());
            }

            AtomicBoolean rejectTicket = new AtomicBoolean(true);
            AtomicInteger ticketRejections = new AtomicInteger();
            AtomicInteger appliedNewBase = new AtomicInteger();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public CdnLodFetcher.V22Sink.DecodeTicket tryReserveDecodeTicket(
                        byte[] wireBytes, boolean allowBurstWhenEmpty) {
                    if (rejectTicket.get()) {
                        ticketRejections.incrementAndGet();
                        return null; // Local decode budget full!
                    }
                    return () -> {};
                }
                @Override
                public boolean submitBase(
                        int epoch, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                        long[] clearMask, BooleanSupplier stillCurrent, Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
                    appliedNewBase.incrementAndGet();
                    onOutcome.accept(CdnLodFetcher.IngestOutcome.APPLIED);
                    return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedNewBase.get(); }
            };

            AtomicLong clock = new AtomicLong(100_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> syncFile)) {
                fetcher.millisClock = clock::get;
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, newBase.hash64(), new short[0], new long[0]))));

                // First download completes HTTP 200, hits tryReserveDecodeTicket()==null BEFORE tryMarkHandedToSink!
                long dl1 = System.currentTimeMillis() + 3_000L;
                while (ticketRejections.get() < 1 && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(1, httpHits.get(), "Should download Base once over HTTP");
                assertEquals(oldBase.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0),
                        "Local decode backpressure MUST NOT call invalidateRegionForBaseSink or clobber oldBaseHash64!");
                assertNull(fetcher.activeSyncState().copyDirtyOrAppliedSlotMask(DIM, 0, 0, oldBase.hash64()),
                        "Local decode backpressure MUST NOT set clearAllAbsentColumnsOnNextBase!");

                // Unblock decode ticket and advance retry clock -> MUST apply from 32 MiB staged RAM cache with ZERO extra HTTP hits!
                rejectTicket.set(false);
                long dl2 = System.currentTimeMillis() + 3_000L;
                while (appliedNewBase.get() < 1 && System.currentTimeMillis() < dl2) {
                    clock.addAndGet(500L);
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(15);
                }
                assertEquals(1, appliedNewBase.get());
                assertEquals(1, httpHits.get(),
                        "Staged 200 OK Base blob MUST be handed to sink from RAM without a second HTTP download!");
                assertEquals(newBase.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
            }
        } finally {
            server.stop(0);
        }
    }

    // =========================================================================
    // C-P1-2: 3s out-of-range hysteresis, minPrunedRadius ViewSync, 404 backoff + Delta->Base revalidation
    // =========================================================================
    @Test
    void outOfRangeHysteresisSliderShrinkViewSyncAndDelta404BaseRevalidation(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("p1-2-hysteresis");
        var baseHome = makeBase(0, 0, 0, 0);
        var staleDelta = makeDelta(2, 2);
        String baseHomePath = CdnUrlSchema.basePath(id, DIM, 0, 0, baseHome.hash64());

        AtomicInteger baseHomeHits = new AtomicInteger();
        AtomicInteger staleDeltaHits = new AtomicInteger();
        List<BridgeControlWire.ClientViewSync> viewSyncs = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String p = ex.getRequestURI().getPath();
                if (p.equals(baseHomePath)) {
                    baseHomeHits.incrementAndGet();
                    ex.sendResponseHeaders(200, baseHome.wireBytes().length);
                    ex.getResponseBody().write(baseHome.wireBytes());
                } else {
                    if (p.endsWith(".v22c")) {
                        staleDeltaHits.incrementAndGet();
                    }
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            AtomicInteger appliedBases = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    appliedBases.incrementAndGet();
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    a.run(); c.run(); return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedBases.get(); }
            };

            AtomicLong clock = new AtomicLong(200_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("v22-sync.bin"))) {
                fetcher.millisClock = clock::get;
                fetcher.setControlSender(raw -> {
                    var msg = BridgeControlWire.decode(raw);
                    if (msg instanceof BridgeControlWire.ClientViewSync vs) viewSyncs.add(vs);
                    return true;
                });
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));

                // 1. Player starts at home (0, 0) with radius 256 -> sends initial ViewSync(256)
                fetcher.tick(DIM, 0, 0, 256);
                assertEquals(1, viewSyncs.size());
                assertEquals(256, viewSyncs.get(0).desiredRadiusChunks());

                // Server sends RegionSnap(0, 0) right as player /tp's to (1000, 1000) and dips slider 256 -> 32!
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, baseHome.hash64(), new short[0], new long[0]))));

                // 2. Within 1s throttle window: drag slider 256 -> 32 -> 256 AND /tp to (1000, 1000) for 1.5s (< 3s!)
                clock.addAndGet(200L);
                fetcher.tick(DIM, 1000, 1000, 32); // pollNextLive quarantines baseHome & records minPrunedRadiusChunks = 32!
                assertEquals(0, fetcher.queueSizeForTest(), "Out-of-range task moves to 3s quarantine");
                assertEquals(0, baseHomeHits.get(), "Quarantined out-of-range task must not download while away");

                clock.addAndGet(1_300L); // Total away time = 1.5s (< 3.0s hysteresis), throttle > 1.0s elapsed!
                viewSyncs.clear();
                fetcher.tick(DIM, 0, 0, 256); // /back to (0, 0) with slider back at 256!

                // Verify contraction+expansion ViewSync was emitted even though final radius (256) == initial (256)!
                assertTrue(viewSyncs.size() >= 2,
                        "Slider dip 256->32->256 inside 1s window MUST emit contraction+expansion ClientViewSync");
                assertEquals(32, viewSyncs.get(0).desiredRadiusChunks());
                assertEquals(256, viewSyncs.get(viewSyncs.size() - 1).desiredRadiusChunks());

                // Verify baseHome recovered from <3s quarantine without server needing to resend RegionSnap!
                long dl1 = System.currentTimeMillis() + 3_000L;
                while (appliedBases.get() < 1 && System.currentTimeMillis() < dl1) {
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(15);
                }
                assertEquals(1, appliedBases.get(), "Base MUST survive <3s /tp+/back round-trip via hysteresis");

                // 3. Delta returns 404 across 4 attempts (initial + 500ms + 2s + 8s) -> triggers Base revalidation!
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(2, 2, staleDelta.hash64())), List.of()));
                long dl2 = System.currentTimeMillis() + 4_000L;
                while (appliedBases.get() < 2 && System.currentTimeMillis() < dl2) {
                    clock.addAndGet(8_500L);
                    fetcher.tick(DIM, 0, 0, 256);
                    Thread.sleep(20);
                }
                assertEquals(4, staleDeltaHits.get(), "404 Delta must retry 3 times (4 total hits) before degrading");
                assertEquals(2, appliedBases.get(),
                        "Permanent Delta 404 MUST trigger region Base revalidation instead of leaving a hole!");
                assertFalse(fetcher.isPausedByOutage(), "404 retries must NOT trip global CDN outage circuit breaker");
            }
        } finally {
            server.stop(0);
        }
    }

    // =========================================================================
    // C-P1-3: WorldSection (cx >> 1, cz >> 1) stripe lock & vanilla chunk skip
    // =========================================================================
    @Test
    void worldSectionColumnStripeAlignmentAndLoadedVanillaChunkSkip() throws Exception {
        // Every 2x2 chunk quad sharing a 32x32x32 lvl=0 WorldSection MUST map to the exact same lock stripe!
        for (int sx = -8; sx <= 8; sx++) {
            for (int sz = -8; sz <= 8; sz++) {
                int baseCx = sx << 1;
                int baseCz = sz << 1;
                int expectedStripe = BandAwareVoxyIngester.columnStripe(baseCx, baseCz);
                assertEquals(expectedStripe, BandAwareVoxyIngester.columnStripe(baseCx + 1, baseCz));
                assertEquals(expectedStripe, BandAwareVoxyIngester.columnStripe(baseCx, baseCz + 1));
                assertEquals(expectedStripe, BandAwareVoxyIngester.columnStripe(baseCx + 1, baseCz + 1));
            }
        }

        // Verify loaded+lit vanilla chunks are skipped when VoxyConfig.CONFIG.ingestEnabled == true
        CdnIdentity id = sampleId("p1-3-vanilla-skip");
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(Path.of("/tmp"), id));
        VoxyVelocityLifecycleBridge.setVoxyVanillaIngestEnabledForTest(true);

        long[] bitmap = new long[]{0b11L, 0L, 0L, 0L}; // columns (0,0) and (1,0)
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        cols[0] = V22Codec.BaseColumn.ALL_AIR;
        cols[1] = V22Codec.BaseColumn.ALL_AIR;
        var base = V22Codec.encodeBase(new V22Codec.BasePayload(0, 0, -4, 19, true, bitmap, List.of(), cols), 3);

        List<String> writtenColumns = new CopyOnWriteArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.voxyWriteOverrideForTest = ignored -> CdnLodFetcher.IngestOutcome.APPLIED;
            ingester.vanillaChunkLoadedAndLitForTest = (cx, cz) -> cx == 0 && cz == 0; // (0,0) loaded in ClientChunkCache!
            ingester.columnWriteObserverForTest = (cx, cz, sections) -> writtenColumns.add(cx + "," + cz);

            assertTrue(ingester.submitBase(
                    0, id, DIM, 0, 0, base.hash64(), base.wireBytes(), null, () -> true,
                    outcome -> finished.countDown()));
            assertTrue(finished.await(3, TimeUnit.SECONDS));
            assertEquals(List.of("1,0"), writtenColumns,
                    "Loaded & lit vanilla chunk (0,0) MUST be skipped when Voxy vanilla ingest is enabled");
            assertEquals(1L, ingester.skippedVanillaLoadedColumns());
            assertEquals(1L, ingester.ingestedColumns());
        }
    }

    // =========================================================================
    // C-P1-4: Lock-free FetchTask.cancelled & balanced lazy rerank on 16-chunk jump
    // =========================================================================
    @Test
    void lockFreeFetchTaskCancellationAndLazyBalancedRerank() {
        V22ClientSyncState sync = new V22ClientSyncState();
        CdnIdentity id = sampleId("p1-4-lockfree");
        var boot = new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:18080", 4, true);
        CdnClientSessionState state = new CdnClientSessionState(boot, sync, 1);
        state.ensureActiveDimension(DIM, () -> 1);

        // Enqueue 6,000 deltas (filling 4,096 queue + 1,904 overflowDeltas)
        List<BridgeControlWire.DeltaItem> deltas = new ArrayList<>(6_000);
        for (int i = 0; i < 6_000; i++) {
            deltas.add(new BridgeControlWire.DeltaItem(i % 80, i / 80, 0x7000_0000L + i));
        }
        state.onBeat15sUpdate(DIM, List.of(), deltas);
        state.onTick(0, 0, 256, true, 1_000L);

        CdnClientSessionState.FetchTask polled = state.pollNextLive(256, 1_000L);
        assertNotNull(polled);
        assertFalse(polled.isCancelled());
        assertTrue(state.isStillCurrentLockFree(polled));

        // Supersede polled task with a newer hash -> lock-free volatile cancelled flips immediately!
        state.onBeat15sUpdate(DIM, List.of(), List.of(
                new BridgeControlWire.DeltaItem(polled.x(), polled.z(), 0x9999_9999L)));
        assertTrue(polled.isCancelled(), "Superseding an in-flight task MUST set volatile cancelled=true");
        assertFalse(state.isStillCurrentLockFree(polled));

        // Simulate multiple >=16-chunk elytra jumps and verify nearest ordering updates accurately in sub-ms
        state.onTick(64, 64, 256, true, 1_050L);
        CdnClientSessionState.FetchTask near64 = state.pollNextLive(256, 1_050L);
        assertNotNull(near64);
        assertEquals(64, near64.x());
        assertEquals(64, near64.z());
    }

    // =========================================================================
    // C-P1-6: Unified [clearLo, clearHi] on non-dirty columns + registry wipe hook
    // =========================================================================
    @Test
    void unifiedClearHiRangeAndRegistryFingerprintMismatchWipeHook(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("p1-6-clearhi");
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));
        long[] bitmap = new long[]{1L, 0L, 0L, 0L}; // Single non-dirty present column (0, 0)
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        cols[0] = V22Codec.BaseColumn.ALL_AIR;
        // Base payload itself only spans [-4, 10], while client world / historical bounds reach sy=31!
        var base = V22Codec.encodeBase(new V22Codec.BasePayload(0, 0, -4, 10, true, bitmap, List.of(), cols), 3);

        AtomicInteger observedLo = new AtomicInteger(Integer.MAX_VALUE);
        AtomicInteger observedHi = new AtomicInteger(Integer.MIN_VALUE);
        CountDownLatch done = new CountDownLatch(1);

        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.voxyWriteOverrideForTest = ignored -> CdnLodFetcher.IngestOutcome.APPLIED;
            ingester.levelSectionBoundsOverrideForTest = new int[]{-4, 32}; // getMaxSection() is exclusive (32 -> inclusive 31)
            ingester.columnWriteObserverForTest = new BandAwareVoxyIngester.ColumnWriteObserver() {
                @Override
                public void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections) {}

                @Override
                public void onColumnRangeWritten(int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
                    observedLo.set(lo);
                    observedHi.set(hi);
                }
            };
            assertTrue(ingester.submitBase(
                    0, id, DIM, 0, 0, base.hash64(), base.wireBytes(), null, () -> true,
                    out -> done.countDown()));
            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(-4, observedLo.get());
            assertEquals(31, observedHi.get(),
                    "Even non-dirty Base columns MUST pass full clearHi (31) so probeOctreeLvl3Masks erases high remnants!");
        }

        // Verify deterministic registry fingerprint changes when a mod block/biome is added or state count changes
        long fp1 = MctgClientNetBridge.computeRegistryFingerprintFromLists(
                List.of("minecraft:air#1", "minecraft:stone#1"), 2, List.of("minecraft:plains"));
        long fp2 = MctgClientNetBridge.computeRegistryFingerprintFromLists(
                List.of("minecraft:stone#1", "minecraft:air#1"), 2, List.of("minecraft:plains"));
        long fpWithMod = MctgClientNetBridge.computeRegistryFingerprintFromLists(
                List.of("minecraft:air#1", "minecraft:stone#1", "create:andesite_casing#1"),
                3, List.of("minecraft:plains"));
        assertEquals(fp1, fp2, "Registry fingerprint must be order-independent");
        assertNotEquals(fp1, fpWithMod, "Installing a mod block must change client registry fingerprint");

        // Verify CdnLodFetcher invokes registryMismatchWipeHook on late-bind mismatch
        Path syncFile = dir.resolve("reg-sync.bin");
        try (V22ClientSyncState writer = new V22ClientSyncState(syncFile, 0L, fp1)) {
            writer.markBaseApplied(DIM, 0, 0, base.hash64());
        }
        AtomicLong liveFp = new AtomicLong(0L);
        AtomicInteger wipeHookCalls = new AtomicInteger();
        var noopSink = new CdnLodFetcher.V22Sink() {
            @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { return true; }
            @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { return true; }
            @Override public boolean hasDecodeCapacity() { return false; }
            @Override public long ingestedColumns() { return 0; }
        };
        try (CdnLodFetcher fetcher = new CdnLodFetcher(noopSink, i -> syncFile)) {
            fetcher.setRegistryFingerprintSupplier(liveFp::get);
            fetcher.setRegistryMismatchWipeHook(wipeHookCalls::incrementAndGet);
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(id, 1L, "http://127.0.0.1:19999", 4, true));
            assertEquals(base.hash64(), fetcher.activeSyncState().getBaseHash(DIM, 0, 0));

            liveFp.set(fpWithMod);
            fetcher.tick(DIM, 0, 0, 64);
            assertEquals(1, wipeHookCalls.get(), "Late-bound registry mismatch MUST trigger Voxy storage wipe hook");
            assertEquals(0L, fetcher.activeSyncState().getBaseHash(DIM, 0, 0));
        }
    }

    // =========================================================================
    // C-P2-1 & C-P2-3(3): Raw decompressed memory budget, direct section array
    // packing, and 2-generation 65,536 blockMemo rotation
    // =========================================================================
    @Test
    void decompressedHeaderMemoryBudgetDirectSectionPackingAndGenerationalMemo() throws Throwable {
        var base = makeBase(0, 0, 0, 0);
        V22Codec.BlobHeader hdr = V22Codec.peekHeader(base.wireBytes());
        assertEquals((long) base.wireBytes().length + hdr.rawLength(),
                BandAwareVoxyIngester.estimateDecodeMemoryBytes(base.wireBytes()),
                "Decode memory budget MUST account for wireBytes.length + peekHeader.rawLength()");

        // Verify zero-PalettedContainer fillSectionArrayDirect unpacks blocks, 4x4x4 biomes, and light nibbles
        long[] blockStorage = new long[256]; // 4 bits per entry -> 16 entries per long -> 256 longs for 4096 voxels
        blockStorage[0] = 0x0000_0000_0000_0021L; // idx 0 -> pal[1] (stone=101), idx 1 -> pal[2] (oak=202), rest -> pal[0] (air=0)
        long[] biomeStorage = new long[1]; // 1 bit per entry -> 64 entries in 1 long
        biomeStorage[0] = 0b10L; // biome cell 0 -> pal[0] (plains=7), biome cell 1 (bx=1,bz=0,by=0 -> x=4..7,y=0..3,z=0..3) -> pal[1] (forest=9)
        byte[] blockLight = new byte[2048];
        byte[] skyLight = new byte[2048];
        blockLight[0] = (byte) 0x5A; // idx 0 = 10 (0xA), idx 1 = 5 (0x5)
        skyLight[0] = (byte) 0xCE;   // idx 0 = 14 (0xE), idx 1 = 12 (0xC)

        var enc = new V22Codec.EncodedSection(
                4, 2,
                new int[]{0, 1, 2}, blockStorage, 4,
                new int[]{0, 1}, biomeStorage, 1,
                blockLight, skyLight);
        long[] dst = new long[4096];
        int nonAir = BandAwareVoxyIngester.fillSectionArrayDirect(
                dst,
                enc,
                new int[]{0, 101, 202},
                999,
                0,
                new int[]{7, 9},
                7,
                (light, blockId, biomeId) ->
                        ((long) (light & 0xFF) << 48) | ((long) blockId << 16) | (biomeId & 0xFFFFL));

        assertEquals(2, nonAir);
        // idx 0: block=101, biome=7, light=(sky=14 | block=10<<4) = 0xAE
        assertEquals((0xAEL << 48) | (101L << 16) | 7L, dst[0]);
        // idx 1: block=202, biome=7, light=(sky=12 | block=5<<4) = 0x5C
        assertEquals((0x5CL << 48) | (202L << 16) | 7L, dst[1]);
        // idx 4 (x=4, y=0, z=0 -> bx=1): block=0 (air), biome=9
        assertEquals(9L, dst[4]);

        // Verify GenerationalMemo rotates cleanly past 65,536 without freezing new insertions!
        BandAwareVoxyIngester.GenerationalMemo<String, String> memo =
                new BandAwareVoxyIngester.GenerationalMemo<>(32_768);
        memo.put("hot-key", "hot-val");
        for (int i = 0; i < 70_000; i++) {
            if (i == 32_768) {
                // Promote hot-key from secondary into new primary right after first rotation!
                assertEquals("hot-val", memo.get("hot-key"));
            }
            memo.put("mod:block_" + i, "state_" + i);
        }
        assertEquals("state_69999", memo.get("mod:block_69999"),
                "Memo MUST NOT freeze after 65,536 entries; new block states must still be cached!");
        assertTrue(memo.totalApproxSize() <= 65_536,
                "Two-generation memo total size must stay bounded <= 65,536, got: " + memo.totalApproxSize());
    }

    // =========================================================================
    // C-P2-2: Hard whole-body read timeout closes stalled stream & releases permit
    // =========================================================================
    @Test
    void stalledHttpBodyStreamTripsHardReadTimeoutReleasesPermitsAndRecovers(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("p2-2-timeout");
        var base = makeBase(0, 0, 0, 0);
        String basePath = CdnUrlSchema.basePath(id, DIM, 0, 0, base.hash64());

        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch releaseStalledHandler = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                if (!ex.getRequestURI().getPath().equals(basePath)) {
                    ex.sendResponseHeaders(404, -1);
                    ex.close();
                    return;
                }
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    // Send 200 OK headers + first 4 bytes, then stall mid-body without FIN/RST!
                    ex.sendResponseHeaders(200, base.wireBytes().length);
                    OutputStream os = ex.getResponseBody();
                    os.write(base.wireBytes(), 0, 4);
                    os.flush();
                    try {
                        releaseStalledHandler.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    try {
                        ex.close();
                    } catch (Exception ignored) {
                    }
                } else {
                    ex.sendResponseHeaders(200, base.wireBytes().length);
                    ex.getResponseBody().write(base.wireBytes());
                    ex.close();
                }
            });
            server.start();

            AtomicInteger applied = new AtomicInteger();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    applied.incrementAndGet();
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    a.run(); c.run(); return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return applied.get(); }
            };

            AtomicLong clock = new AtomicLong(500_000L);
            // maxConcurrentStreams = 1: if streamPermits leaked on stall, attempt #2 could NEVER run!
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("v22-sync.bin"))) {
                fetcher.millisClock = clock::get;
                fetcher.baseReadTimeoutMs = 150L; // Fast 150ms whole-body watchdog for unit test
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 1, true));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, base.hash64(), new short[0], new long[0]))));

                long deadline = System.currentTimeMillis() + 4_000L;
                while (applied.get() < 1 && System.currentTimeMillis() < deadline) {
                    clock.addAndGet(600L);
                    fetcher.tick(DIM, 0, 0, 64);
                    Thread.sleep(40);
                }
                assertEquals(2, attempts.get(), "Watchdog must abort stalled attempt #1 and retry attempt #2");
                assertEquals(1, applied.get(), "Single streamPermit MUST be released on read timeout so retry succeeds");
            }
        } finally {
            releaseStalledHandler.countDown();
            server.stop(0);
        }
    }

    @Test
    void permanent404And400DeduplicateViewSyncZeroResetPreventingInfiniteStorm(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("dedup-404-reset");
        V22Codec.EncodedBlob bad400Base = makeBase(1, 0, 16, 0);
        V22Codec.EncodedBlob missing404Base = makeBase(0, 0, 0, 0);
        V22Codec.EncodedBlob goodBase2 = makeBase(0, 0, 1, 0);
        V22Codec.EncodedBlob missing404Delta = makeDelta(5, 5);

        String bad400Path = CdnUrlSchema.basePath(id, DIM, 1, 0, bad400Base.hash64());
        String missingBasePath = CdnUrlSchema.basePath(id, DIM, 0, 0, missing404Base.hash64());
        String goodBase2Path = CdnUrlSchema.basePath(id, DIM, 0, 0, goodBase2.hash64());

        AtomicInteger bad400Hits = new AtomicInteger();
        AtomicInteger missingBaseHits = new AtomicInteger();
        AtomicInteger missingDeltaHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        try {
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                if (path.equals(bad400Path)) {
                    bad400Hits.incrementAndGet();
                    ex.sendResponseHeaders(400, -1);
                    ex.close();
                } else if (path.equals(missingBasePath)) {
                    missingBaseHits.incrementAndGet();
                    ex.sendResponseHeaders(404, -1);
                    ex.close();
                } else if (path.equals(goodBase2Path)) {
                    ex.sendResponseHeaders(200, goodBase2.wireBytes().length);
                    ex.getResponseBody().write(goodBase2.wireBytes());
                    ex.close();
                } else {
                    missingDeltaHits.incrementAndGet();
                    ex.sendResponseHeaders(404, -1);
                    ex.close();
                }
            });
            server.start();

            AtomicInteger appliedBases = new AtomicInteger();
            List<BridgeControlWire.ClientViewSync> viewSyncs = new CopyOnWriteArrayList<>();
            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b,
                                          Runnable onApplied, Runnable onComplete) {
                    appliedBases.incrementAndGet();
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    a.run(); c.run(); return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedBases.get(); }
            };

            AtomicLong clock = new AtomicLong(100_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("v22-sync.bin"))) {
                fetcher.millisClock = clock::get;
                fetcher.setControlSender(raw -> {
                    var msg = BridgeControlWire.decode(raw);
                    if (msg instanceof BridgeControlWire.ClientViewSync vs) {
                        viewSyncs.add(vs);
                    }
                    return true;
                });
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                fetcher.tick(DIM, 0, 0, 128);
                viewSyncs.clear();

                // 1. HTTP 400 permanent drop on Base MUST NEVER trigger ClientViewSync(dim, 0) storm!
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(1, 0, bad400Base.hash64(), new short[0], new long[0]))));
                long dl400 = System.currentTimeMillis() + 2_000L;
                while (bad400Hits.get() < 1 && System.currentTimeMillis() < dl400) {
                    clock.addAndGet(2_000L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                clock.addAndGet(2_000L);
                fetcher.tick(DIM, 0, 0, 128);
                assertEquals(0L, viewSyncs.stream().filter(v -> v.desiredRadiusChunks() == 0).count(),
                        "HTTP 400 / non-404 drop MUST NOT emit ClientViewSync(0)");

                // 2. Repeated permanent 404 on the SAME Base (0, 0, missing404Base) -> at most ONE ClientViewSync(0)!
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, missing404Base.hash64(), new short[0], new long[0]))));
                long dlBase1 = System.currentTimeMillis() + 3_000L;
                while (missingBaseHits.get() < 4 && System.currentTimeMillis() < dlBase1) {
                    clock.addAndGet(9_000L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                clock.addAndGet(2_000L);
                fetcher.tick(DIM, 0, 0, 128);
                assertEquals(1L, viewSyncs.stream().filter(v -> v.desiredRadiusChunks() == 0).count(),
                        "First permanent Base 404 may emit exactly 1 ClientViewSync(0) revalidation");

                // Server replies to ClientViewSync(0)+ClientViewSync(128) with the SAME missing404Base hash -> MUST NOT emit a 2nd reset!
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, missing404Base.hash64(), new short[0], new long[0]))));
                long dlBase2 = System.currentTimeMillis() + 3_000L;
                while (missingBaseHits.get() < 8 && System.currentTimeMillis() < dlBase2) {
                    clock.addAndGet(9_000L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                clock.addAndGet(2_000L);
                fetcher.tick(DIM, 0, 0, 128);
                assertEquals(1L, viewSyncs.stream().filter(v -> v.desiredRadiusChunks() == 0).count(),
                        "Duplicate permanent Base 404 on identical hash MUST NOT loop ClientViewSync(0)");

                // New Base hash goodBase2 succeeds cleanly
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(0, 0, goodBase2.hash64(), new short[0], new long[0]))));
                long dlGood = System.currentTimeMillis() + 3_000L;
                while (appliedBases.get() < 1 && System.currentTimeMillis() < dlGood) {
                    clock.addAndGet(1_000L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                assertEquals(1, appliedBases.get());

                // 3. Repeated permanent 404 on the SAME Delta (5, 5, missing404Delta) -> at most ONE ClientViewSync(0)!
                viewSyncs.clear();
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        DIM, List.of(new BridgeControlWire.DeltaItem(5, 5, missing404Delta.hash64())), List.of()));
                long dlDelta1 = System.currentTimeMillis() + 3_000L;
                while (missingDeltaHits.get() < 4 && System.currentTimeMillis() < dlDelta1) {
                    clock.addAndGet(9_000L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                clock.addAndGet(2_000L);
                fetcher.tick(DIM, 0, 0, 128);
                assertEquals(1L, viewSyncs.stream().filter(v -> v.desiredRadiusChunks() == 0).count(),
                        "First permanent Delta 404 may emit 1 ClientViewSync(0)");

                // Server re-sends RegionSnap carrying the SAME missing404Delta -> MUST NOT emit a 2nd ClientViewSync(0)!
                int slot55 = CdnUrlSchema.localChunkIndex(5, 5);
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(
                        DIM, List.of(new BridgeControlWire.RegionSnap(
                                0, 0, goodBase2.hash64(), new short[]{(short) slot55}, new long[]{missing404Delta.hash64()}))));
                long dlDelta2 = System.currentTimeMillis() + 3_000L;
                while (missingDeltaHits.get() < 8 && System.currentTimeMillis() < dlDelta2) {
                    clock.addAndGet(9_000L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(15);
                }
                clock.addAndGet(2_000L);
                fetcher.tick(DIM, 0, 0, 128);
                assertEquals(1L, viewSyncs.stream().filter(v -> v.desiredRadiusChunks() == 0).count(),
                        "Duplicate permanent Delta 404 on identical hash MUST NOT loop ClientViewSync(0)");
            }
        } finally {
            server.stop(0);
        }
    }

    // =========================================================================
    // Performance fixes: 2D Morton order, mid-Base hard-cap pacing, type-based probe fallbacks, per-Base dict pre-map
    // =========================================================================
    @Test
    void baseIngestionFollows2DMortonOctreeOrder() throws Exception {
        int[] order = BandAwareVoxyIngester.BASE_MORTON_ORDER;
        assertEquals(256, order.length);
        boolean[] seen = new boolean[256];
        for (int m = 0; m < 256; m++) {
            int idx = order[m];
            assertTrue(idx >= 0 && idx < 256);
            assertFalse(seen[idx], "Duplicate localIdx in Morton order: " + idx);
            seen[idx] = true;
        }
        // Verify Voxy octree contiguity: lvl=0 (2x2), lvl=1 (4x4), lvl=2 (8x8)
        for (int g = 0; g < 64; g++) {
            int baseIdx = order[g * 4];
            int bx = (baseIdx & 15) >> 1;
            int bz = (baseIdx >>> 4) >> 1;
            for (int k = 1; k < 4; k++) {
                int idx = order[g * 4 + k];
                assertEquals(bx, (idx & 15) >> 1, "4 consecutive entries must share lvl=0 X");
                assertEquals(bz, (idx >>> 4) >> 1, "4 consecutive entries must share lvl=0 Z");
            }
        }
        for (int g = 0; g < 16; g++) {
            int baseIdx = order[g * 16];
            int bx = (baseIdx & 15) >> 2;
            int bz = (baseIdx >>> 4) >> 2;
            for (int k = 1; k < 16; k++) {
                int idx = order[g * 16 + k];
                assertEquals(bx, (idx & 15) >> 2, "16 consecutive entries must share lvl=1 X");
                assertEquals(bz, (idx >>> 4) >> 2, "16 consecutive entries must share lvl=1 Z");
            }
        }
        for (int g = 0; g < 4; g++) {
            int baseIdx = order[g * 64];
            int bx = (baseIdx & 15) >> 3;
            int bz = (baseIdx >>> 4) >> 3;
            for (int k = 1; k < 64; k++) {
                int idx = order[g * 64 + k];
                assertEquals(bx, (idx & 15) >> 3, "64 consecutive entries must share lvl=2 X");
                assertEquals(bz, (idx >>> 4) >> 3, "64 consecutive entries must share lvl=2 Z");
            }
        }

        // End-to-end verification on submitBase with multiple columns spanning two lvl=2 quadrants
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        int expectedCols = 0;
        for (int lz = 0; lz < 4; lz++) {
            for (int lx = 0; lx < 16; lx += 7) { // lx = 0, 7 (west L2) and 14 (east L2)
                int localIdx = CdnUrlSchema.localChunkIndex(lx, lz);
                bitmap[localIdx >>> 6] |= 1L << (localIdx & 63);
                cols[localIdx] = V22Codec.BaseColumn.ALL_AIR;
                expectedCols++;
            }
        }
        V22Codec.EncodedBlob baseBlob = V22Codec.encodeBase(
                new V22Codec.BasePayload(0, 0, -4, 19, true, bitmap, List.of(), cols), 3);

        CdnIdentity mortonId = sampleId("morton-order");
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(Path.of("/tmp"), mortonId));
        List<String> writtenOrder = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.bindEpochSupplier(() -> 1);
            ingester.sessionReadyOverrideForTest = ignored -> true;
            ingester.voxyWriteOverrideForTest = ignored -> CdnLodFetcher.IngestOutcome.APPLIED;
            ingester.columnWriteObserverForTest = (cx, cz, sections) -> writtenOrder.add(cx + "," + cz);
            assertTrue(ingester.submitBase(
                    1, mortonId, DIM, 0, 0, baseBlob.hash64(), baseBlob.wireBytes(),
                    () -> true, outcome -> done.countDown()));
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
        assertEquals(expectedCols, writtenOrder.size());
        // All west lvl=2 quadrant columns (cx <= 7) MUST complete BEFORE any east lvl=2 column (cx == 14)!
        int firstEastIdx = -1;
        int lastWestIdx = -1;
        for (int i = 0; i < writtenOrder.size(); i++) {
            int cx = Integer.parseInt(writtenOrder.get(i).split(",")[0]);
            if (cx <= 7) lastWestIdx = i;
            if (cx >= 8 && firstEastIdx < 0) firstEastIdx = i;
        }
        assertTrue(lastWestIdx >= 0 && firstEastIdx > lastWestIdx,
                "West lvl=2 quadrant must finish before east lvl=2 quadrant starts; order=" + writtenOrder);
    }

    @Test
    void midBaseBackpressurePacingRespectsSoftHardCapsAndCancellations() {
        AtomicInteger savingDepth = new AtomicInteger(0);
        AtomicInteger epoch = new AtomicInteger(7);
        AtomicInteger slices = new AtomicInteger(0);
        AtomicLong parkedTotal = new AtomicLong(0L);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.bindEpochSupplier(epoch::get);
            ingester.voxyMeshQueueSupplierForTest = () -> 0;
            ingester.voxyIngestQueueSupplierForTest = () -> 0;
            ingester.voxySavingQueueSupplierForTest = savingDepth::get;
            ingester.parkNanosForTest = ns -> {
                slices.incrementAndGet();
                parkedTotal.addAndGet(ns);
            };

            // 1. Healthy queue: zero wait
            assertEquals(0L, ingester.paceBetweenBaseBatches(7, () -> true));
            assertEquals(0, slices.get());

            // 2. Soft cap (800..1499): single 1.5 ms yield
            savingDepth.set(BandAwareVoxyIngester.VOXY_SAVING_SOFT_CAP);
            long softWait = ingester.paceBetweenBaseBatches(7, () -> true);
            assertEquals(1_500_000L, softWait);
            assertEquals(1, slices.get());

            // 3. Hard cap recovering after 3 slices: exits early once saving drops under hard cap
            slices.set(0);
            parkedTotal.set(0L);
            savingDepth.set(BandAwareVoxyIngester.VOXY_SAVING_HARD_CAP);
            ingester.parkNanosForTest = ns -> {
                parkedTotal.addAndGet(ns);
                if (slices.incrementAndGet() >= 3) {
                    savingDepth.set(BandAwareVoxyIngester.VOXY_SAVING_HARD_CAP - 1);
                }
            };
            long recoveredWait = ingester.paceBetweenBaseBatches(7, () -> true);
            assertEquals(3, slices.get());
            assertEquals(6_000_000L, recoveredWait);

            // 4. Hard cap persistently saturated: bounded at VOXY_HARD_CAP_MAX_WAIT_NANOS (50 ms)
            slices.set(0);
            parkedTotal.set(0L);
            savingDepth.set(BandAwareVoxyIngester.VOXY_SAVING_HARD_CAP + 500);
            ingester.parkNanosForTest = ns -> {
                slices.incrementAndGet();
                parkedTotal.addAndGet(ns);
            };
            long cappedWait = ingester.paceBetweenBaseBatches(7, () -> true);
            assertEquals(BandAwareVoxyIngester.VOXY_HARD_CAP_MAX_WAIT_NANOS, cappedWait);
            assertEquals(BandAwareVoxyIngester.VOXY_HARD_CAP_MAX_WAIT_NANOS, parkedTotal.get());

            // 5. Stale epoch, cancelled stillCurrent, or inactive Voxy target aborts immediately (0 ns)
            slices.set(0);
            assertEquals(0L, ingester.paceBetweenBaseBatches(6, () -> true, () -> true));
            assertEquals(0L, ingester.paceBetweenBaseBatches(7, () -> false, () -> true));
            assertEquals(0L, ingester.paceBetweenBaseBatches(7, () -> true, () -> false));
            assertEquals(0, slices.get());

            // 6. Voxy instance shutdown mid-wait (targetStillActive flips false after 2 slices) exits early
            slices.set(0);
            AtomicBoolean targetAlive = new AtomicBoolean(true);
            ingester.parkNanosForTest = ns -> {
                if (slices.incrementAndGet() >= 2) {
                    targetAlive.set(false);
                }
            };
            long midShutdownWait = ingester.paceBetweenBaseBatches(7, () -> true, targetAlive::get);
            assertEquals(2, slices.get());
            assertEquals(4_000_000L, midShutdownWait);
        }
    }

    public interface SuperQueueMetrics {
        int getTaskCount();
    }

    public interface SubQueueMetrics extends SuperQueueMetrics {}

    public static final class SectionSavingService {
        static int remaining;
        public int getRemainingTaskCount() { return remaining; }
    }

    public static final class StubVoxyInstanceWithRenamedSaver {
        // Colliding getter with wrong return type must NOT block fallback to SectionSavingService field!
        public Object getSavingService() { return new Object(); }
        @SuppressWarnings("unused")
        private final SectionSavingService customInternalSaver = new SectionSavingService();
        private final SubQueueMetrics ingestMetrics = () -> 321;
        public SubQueueMetrics getIngestService() { return ingestMetrics; }
    }

    public static final class StubVoxyCommonRenamedSaver {
        static final StubVoxyInstanceWithRenamedSaver INST = new StubVoxyInstanceWithRenamedSaver();
        public static StubVoxyInstanceWithRenamedSaver getInstance() { return INST; }
    }

    public static final class StubCustomRenderGen {
        int queued;
        public int getQueuedTaskCount() { return queued; }
    }

    public static final class StubRenderSystemRenamedField {
        @SuppressWarnings("unused")
        private final StubCustomRenderGen meshBuilderField;
        StubRenderSystemRenamedField(StubCustomRenderGen g) { this.meshBuilderField = g; }
    }

    public interface StubHolderForRenamedRenderGen {
        StubRenderSystemRenamedField voxy$getRenderSystem();
    }

    @Test
    void typeBasedFallbackResolvesRenamedSavingAndRenderGenFieldsAndPreMapsDictionaryOnce() throws Throwable {
        // 1. Colliding getSavingService() falls through cleanly to SectionSavingService field + getRemainingTaskCount(),
        //    and super-interface SubQueueMetrics -> SuperQueueMetrics.getTaskCount() resolves via public lookup!
        var instProbe = BandAwareVoxyIngester.resolveInstanceQueueProbe(
                StubVoxyCommonRenamedSaver.class, StubVoxyInstanceWithRenamedSaver.class);
        assertNotNull(instProbe, "Type-based fallback must bind SectionSavingService even with colliding getter");
        SectionSavingService.remaining = 1_620;
        assertEquals(1_620, instProbe.readSavingTaskCount());
        assertEquals(321, instProbe.readIngestTaskCount());

        // 2. Renamed renderGen field resolved by RenderGenerationService assignability + getQueuedTaskCount()
        StubCustomRenderGen customGen = new StubCustomRenderGen();
        customGen.queued = 215;
        StubRenderSystemRenamedField rs = new StubRenderSystemRenamedField(customGen);
        var renderProbe = BandAwareVoxyIngester.resolveRenderQueueProbe(
                StubRenderSystemRenamedField.class, StubCustomRenderGen.class,
                StubHolderForRenamedRenderGen.class, null);
        assertNotNull(renderProbe, "Type-based fallback must bind RenderGenerationService even with renamed field");
        StubHolderForRenamedRenderGen holder = () -> rs;
        assertEquals(215, renderProbe.readTaskCount(() -> holder));

        // 3. Pre-mapped dictionary resolves each entry once into reusable arrays
        AtomicInteger blockLookups = new AtomicInteger();
        AtomicInteger biomeLookups = new AtomicInteger();
        java.lang.invoke.MethodHandles.Lookup lk = java.lang.invoke.MethodHandles.lookup();
        java.util.function.Function<Object, Integer> blockFn = s -> {
            int n = blockLookups.incrementAndGet();
            return n * 10;
        };
        java.util.function.Function<Object, Integer> biomeFn = b -> {
            int n = biomeLookups.incrementAndGet();
            return n * 100;
        };
        java.lang.invoke.MethodHandle blockMh = java.lang.invoke.MethodHandles.dropArguments(
                lk.findVirtual(java.util.function.Function.class, "apply",
                        java.lang.invoke.MethodType.methodType(Object.class, Object.class))
                        .bindTo(blockFn)
                        .asType(java.lang.invoke.MethodType.methodType(int.class, Object.class)),
                0, Object.class);
        java.lang.invoke.MethodHandle biomeMh = java.lang.invoke.MethodHandles.dropArguments(
                lk.findVirtual(java.util.function.Function.class, "apply",
                        java.lang.invoke.MethodType.methodType(Object.class, Object.class))
                        .bindTo(biomeFn)
                        .asType(java.lang.invoke.MethodType.methodType(int.class, Object.class)),
                0, Object.class);
        var dm = new BandAwareVoxyIngester.DirectMapperHandles(blockMh, biomeMh, null, (l, b, bio) -> 0L);
        net.minecraft.world.level.block.state.BlockState[] blocks = new net.minecraft.world.level.block.state.BlockState[3];
        @SuppressWarnings("unchecked")
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] biomes =
                (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[]) new net.minecraft.core.Holder<?>[3];
        var preMapped = BandAwareVoxyIngester.preMapDictionary(dm, new Object(), null, null, blocks, biomes, null);
        assertEquals(5, blockLookups.get(), "air + stone + 3 dict blocks = 5 total mapper calls");
        assertEquals(4, biomeLookups.get(), "defaultBiome + 3 dict biomes = 4 total mapper calls");
        assertEquals(10, preMapped.airMapperId());
        assertEquals(20, preMapped.fallbackStoneMapperId());
        assertEquals(100, preMapped.defaultBiomeMapperId());
        assertArrayEquals(new int[]{30, 40, 50}, preMapped.blockIds());
        assertArrayEquals(new int[]{200, 300, 400}, preMapped.biomeIds());
    }

    public static final class StubRenderSystemSupertypeRenderGen {
        @SuppressWarnings("unused")
        private Object renderGen;
        StubRenderSystemSupertypeRenderGen(Object rg) { this.renderGen = rg; }
    }

    public interface StubVoxyRenderSystemAccessForProbe {
        StubRenderSystemSupertypeRenderGen voxy$getRenderSystem();
        static StubRenderSystemSupertypeRenderGen getNullable() { return null; }
    }

    @Test
    void supertypeDeclaredRenderGenFieldBindsViaConcreteTypeAndChecksRuntimeInstance() {
        StubCustomRenderGen realGen = new StubCustomRenderGen();
        realGen.queued = 188;
        StubRenderSystemSupertypeRenderGen rs = new StubRenderSystemSupertypeRenderGen(realGen);
        var probe = BandAwareVoxyIngester.resolveRenderQueueProbe(
                StubRenderSystemSupertypeRenderGen.class,
                StubCustomRenderGen.class,
                null,
                StubVoxyRenderSystemAccessForProbe.class,
                null);
        assertNotNull(probe, "Supertype-declared renderGen field must bind count method from concrete rgCls");
        StubVoxyRenderSystemAccessForProbe holder = () -> rs;
        assertEquals(188, probe.readTaskCount(() -> holder));

        // Runtime type safety: non-matching runtime instance must return 0 cleanly (no ClassCastException)
        rs.renderGen = new Object();
        assertEquals(0, probe.readTaskCount(() -> holder));
    }

    public interface PublicMetricsIface {
        int getTaskCount();
    }

    private static final class PrivateMetricsImpl implements PublicMetricsIface {
        int count = 77;
        @Override
        public int getTaskCount() { return count; }
    }

    public static final class StubGl46Backend {
        @SuppressWarnings("unused")
        private final StubCustomRenderGen renderGen;
        StubGl46Backend(StubCustomRenderGen rg) { this.renderGen = rg; }
    }

    public static final class StubTerrainResources {
        @SuppressWarnings("unused")
        private final StubCustomRenderGen renderGen;
        StubTerrainResources(StubCustomRenderGen rg) { this.renderGen = rg; }
    }

    public static final class StubMetalBackend {
        @SuppressWarnings("unused")
        private final StubTerrainResources terrainResources;
        StubMetalBackend(StubTerrainResources tr) { this.terrainResources = tr; }
    }

    public static final class StubRenderSystemWithBackend {
        @SuppressWarnings("unused")
        private Object backend;
        StubRenderSystemWithBackend(Object b) { this.backend = b; }
    }

    public interface StubVrsaBackendHolder {
        StubRenderSystemWithBackend voxy$getRenderSystem();
    }

    public static final class StubInstanceWithPrivateMetricsImpl {
        @SuppressWarnings("unused")
        private final PrivateMetricsImpl savingService = new PrivateMetricsImpl();
    }

    public static final class StubCommonPrivateMetrics {
        static final StubInstanceWithPrivateMetricsImpl INST = new StubInstanceWithPrivateMetricsImpl();
        public static StubInstanceWithPrivateMetricsImpl getInstance() { return INST; }
    }

    @Test
    void backendIndirectionResolvesGl46AndMetalRenderGenAndPublicInterfaceWalkResolvesPrivateImpl() {
        // 1. Voxy 0.2.15-alpha backend indirection: VoxyRenderSystem.backend -> Gl46RenderBackend.renderGen
        //    AND Gl41MetalRenderBackend.terrainResources.renderGen
        StubCustomRenderGen gl46Gen = new StubCustomRenderGen();
        gl46Gen.queued = 144;
        StubCustomRenderGen metalGen = new StubCustomRenderGen();
        metalGen.queued = 266;
        StubRenderSystemWithBackend rs = new StubRenderSystemWithBackend(new StubGl46Backend(gl46Gen));
        var probe = BandAwareVoxyIngester.resolveRenderQueueProbe(
                StubRenderSystemWithBackend.class,
                StubCustomRenderGen.class,
                StubVrsaBackendHolder.class);
        assertNotNull(probe, "Must resolve render queue probe through VoxyRenderSystem.backend");
        StubVrsaBackendHolder holder = () -> rs;
        assertEquals(144, probe.readTaskCount(() -> holder));

        rs.backend = new StubMetalBackend(new StubTerrainResources(metalGen));
        assertEquals(266, probe.readTaskCount(() -> holder));

        // 2. Non-public implementation class implementing a public metrics interface resolves cleanly
        var instProbe = BandAwareVoxyIngester.resolveInstanceQueueProbe(
                StubCommonPrivateMetrics.class, StubInstanceWithPrivateMetricsImpl.class);
        assertNotNull(instProbe, "Public super-interface walk must bind PrivateMetricsImpl.getTaskCount()");
        assertEquals(77, instProbe.readSavingTaskCount());
    }

    @Test
    void directMapperFourStateCanaryVerificationNeverCommitsWhenDisabledOrConcurrent() {
        try (BandAwareVoxyIngester ing = new BandAwareVoxyIngester()) {
            // 1. Single worker claims UNTESTED(0) -> IN_PROGRESS(2); concurrent worker gets FALLBACK(0)
            int w1 = ing.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DIRECT_ATTEMPT_CLAIMED_CANARY, w1);
            assertEquals(2, ing.directMapperVerificationStateForTest());
            assertEquals(BandAwareVoxyIngester.DIRECT_ATTEMPT_FALLBACK, ing.beginDirectSectionAttempt(),
                    "Concurrent worker during canary verification MUST fall back to converter");

            // 2. Transient target retirement releases canary claim back to UNTESTED(0) without poisoning -1
            ing.releaseDirectCanary(w1);
            assertEquals(0, ing.directMapperVerificationStateForTest(),
                    "Target retirement must NOT permanently disable direct mapper verification");

            // 3. Canary mismatch transitions to DISABLED(-1) and refuses commit
            int w2 = ing.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DIRECT_ATTEMPT_CLAIMED_CANARY, w2);
            assertFalse(ing.finishDirectSectionAttempt(w2, false));
            assertEquals(-1, ing.directMapperVerificationStateForTest());
            assertEquals(BandAwareVoxyIngester.DIRECT_ATTEMPT_FALLBACK, ing.beginDirectSectionAttempt());

            // 4. Even a stale worker that entered with FAST_OK(1) before disable MUST NOT commit after -1
            assertFalse(ing.finishDirectSectionAttempt(BandAwareVoxyIngester.DIRECT_ATTEMPT_FAST_OK, true),
                    "FAST_OK completion MUST re-read state and refuse commit once state is DISABLED(-1)");
        }

        try (BandAwareVoxyIngester ing = new BandAwareVoxyIngester()) {
            // 5. Healthy canary match promotes 0 -> 2 -> 1 and allows subsequent FAST_OK commits
            int w1 = ing.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DIRECT_ATTEMPT_CLAIMED_CANARY, w1);
            assertTrue(ing.finishDirectSectionAttempt(w1, true));
            assertEquals(1, ing.directMapperVerificationStateForTest());
            int w2 = ing.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DIRECT_ATTEMPT_FAST_OK, w2);
            assertTrue(ing.finishDirectSectionAttempt(w2, true));
        }
    }

    @Test
    void runWhenIdleFiresImmediatelyWhenIdleAndDefersUntilLastDecodeTaskCompletes() throws Exception {
        CdnIdentity id = new CdnIdentity("cluster", "srv1", "w1", 1L, "pol1", CdnIdentity.CURRENT_SCHEMA_VERSION);
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(Path.of("/tmp"), id));
        CountDownLatch taskRunning = new CountDownLatch(1);
        CountDownLatch releaseTask = new CountDownLatch(1);
        CountDownLatch idleFired = new CountDownLatch(1);
        AtomicInteger immediateCount = new AtomicInteger();
        try (BandAwareVoxyIngester ing = new BandAwareVoxyIngester()) {
            // When idle, callback fires immediately
            ing.runWhenIdle(immediateCount::incrementAndGet);
            assertEquals(1, immediateCount.get());

            // While a decode task is in flight, callback defers until task finishes
            ing.voxyWriteOverrideForTest = ignored -> {
                taskRunning.countDown();
                try {
                    releaseTask.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored2) {
                }
                return CdnLodFetcher.IngestOutcome.APPLIED;
            };
            V22Codec.EncodedBlob deltaBlob = V22Codec.encodeDelta(
                    V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3);
            assertTrue(ing.submitDelta(0, id, "minecraft_overworld", 0, 0,
                    deltaBlob.hash64(), deltaBlob.wireBytes(), () -> true, o -> {}));
            assertTrue(taskRunning.await(2, TimeUnit.SECONDS));

            ing.runWhenIdle(idleFired::countDown);
            assertEquals(1L, idleFired.getCount(), "Callback must stay deferred while decode task is active");

            releaseTask.countDown();
            assertTrue(idleFired.await(2, TimeUnit.SECONDS),
                    "Deferred shutdown continuation must run as soon as last decode task finishes");
        } finally {
            releaseTask.countDown();
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void v22CodecLightClassifierAndEmptyLongsReuseMatchByteExactSemantics() {
        // 1. Light classifier edge cases: null, empty, tail bytes, 2048 all-zero, 2048 all-0xFF, single-byte mismatch
        assertEquals(V22Codec.LIGHT_ALL_ZERO, V22Codec.classifyLightArray(null));
        assertEquals(V22Codec.LIGHT_ALL_ZERO, V22Codec.classifyLightArray(new byte[0]));
        assertTrue(V22Codec.isLightArrayAllZero(new byte[0]));
        assertFalse(V22Codec.isUniformFullSkyLight(new byte[0]));

        byte[] shortZero = new byte[13];
        assertEquals(V22Codec.LIGHT_ALL_ZERO, V22Codec.classifyLightArray(shortZero));
        assertTrue(V22Codec.isLightArrayAllZero(shortZero));

        byte[] shortTailNonZero = new byte[13];
        shortTailNonZero[12] = 1;
        assertEquals(V22Codec.LIGHT_MIXED, V22Codec.classifyLightArray(shortTailNonZero));
        assertFalse(V22Codec.isLightArrayAllZero(shortTailNonZero));

        byte[] fullZero = new byte[2048];
        assertEquals(V22Codec.LIGHT_ALL_ZERO, V22Codec.classifyLightArray(fullZero));
        assertTrue(V22Codec.isLightArrayAllZero(fullZero));
        assertFalse(V22Codec.isUniformFullSkyLight(fullZero));

        byte[] lastByteNonZero = new byte[2048];
        lastByteNonZero[2047] = 0x10;
        assertEquals(V22Codec.LIGHT_MIXED, V22Codec.classifyLightArray(lastByteNonZero));
        assertFalse(V22Codec.isLightArrayAllZero(lastByteNonZero));

        byte[] fullSky = new byte[2048];
        java.util.Arrays.fill(fullSky, (byte) 0xFF);
        assertEquals(V22Codec.LIGHT_UNIFORM_FULL_2048, V22Codec.classifyLightArray(fullSky));
        assertTrue(V22Codec.isUniformFullSkyLight(fullSky));
        assertFalse(V22Codec.isLightArrayAllZero(fullSky));

        byte[] almostFullSky = fullSky.clone();
        almostFullSky[2047] = (byte) 0xFE;
        assertEquals(V22Codec.LIGHT_MIXED, V22Codec.classifyLightArray(almostFullSky));
        assertFalse(V22Codec.isUniformFullSkyLight(almostFullSky));

        byte[] wrongLenFull = new byte[2040];
        java.util.Arrays.fill(wrongLenFull, (byte) 0xFF);
        assertEquals(V22Codec.LIGHT_MIXED, V22Codec.classifyLightArray(wrongLenFull));
        assertFalse(V22Codec.isUniformFullSkyLight(wrongLenFull));

        // 2. bits==0 single-value palette decode reuses static zero-length storage (zero allocation)
        V22Codec.EncodedSection uniformSec = new V22Codec.EncodedSection(
                0, 4096, new int[]{0}, new long[0], 0, new int[]{1}, new long[0], 0, null, null);
        V22Codec.EncodedBlob blob = V22Codec.encodeDelta(new V22Codec.ColumnPayload(
                0, 0, -4, 19, true, List.of("minecraft:stone", "minecraft:plains"), List.of(uniformSec)), 3);
        V22Codec.ColumnPayload decoded = V22Codec.decodeDelta(blob.wireBytes(), blob.hash64());
        assertEquals(1, decoded.sections().size());
        assertSame(decoded.sections().get(0).blockStorageLongs(), decoded.sections().get(0).biomeStorageLongs(),
                "Zero-bit decoded palettes must share the static EMPTY_LONGS array");
        assertEquals(0, decoded.sections().get(0).blockStorageLongs().length);
    }

    @Test
    void standardBitLayoutInlineFillerMatchesComposerBitForBitAcrossAllLightAndBiomeCombos() throws Throwable {
        BandAwareVoxyIngester.DirectIdComposer stdComposer = BandAwareVoxyIngester::composeStandardVoxyId;
        assertTrue(BandAwareVoxyIngester.verifyStandardVoxyBitLayout(stdComposer));
        assertFalse(BandAwareVoxyIngester.verifyStandardVoxyBitLayout(
                (light, blockId, biomeId) -> (Byte.toUnsignedLong(light) << 56) | ((long) biomeId << 47) | ((long) blockId << 27)),
                "Composer that preserves biome on air (blockId==0) MUST fail standard layout verification");
        assertFalse(BandAwareVoxyIngester.verifyStandardVoxyBitLayout(
                (light, blockId, biomeId) -> (Byte.toUnsignedLong(light) << 56) | ((long) biomeId << 40) | ((long) blockId << 20)),
                "Custom shifted layout MUST fail standard layout verification");

        int[] dictBlockIds = {0, 1, 42, 0x80001, 0xFFFFF};
        int[] dictBiomeIds = {0, 3, 7, 0x101, 0x1FF};

        byte[] sampleBl = new byte[2048];
        byte[] sampleSl = new byte[2048];
        for (int i = 0; i < 2048; i++) {
            sampleBl[i] = (byte) ((i * 37) & 0xFF);
            sampleSl[i] = (byte) ((i * 53 + 17) & 0xFF);
        }
        byte[][] blVariants = {null, sampleBl};
        byte[][] slVariants = {null, sampleSl};

        // Pack a 4-bit block storage with 5 palette entries (0..4) + 2-bit multi-biome storage (0..3)
        long[] palBlockLongs = new long[256]; // 4 bits/entry -> 16 entries/long -> 256 longs
        for (int i = 0; i < 4096; i++) {
            int pIdx = i % 5;
            palBlockLongs[i / 16] |= ((long) pIdx) << ((i % 16) * 4);
        }
        long[] multiBiomeLongs = new long[2]; // 2 bits/entry -> 32 entries/long -> 2 longs
        for (int i = 0; i < 64; i++) {
            int pIdx = i & 3;
            multiBiomeLongs[i / 32] |= ((long) pIdx) << ((i % 32) * 2);
        }

        List<V22Codec.EncodedSection> cases = new ArrayList<>();
        for (byte[] bl : blVariants) {
            for (byte[] sl : slVariants) {
                // Uniform air + uniform biome
                cases.add(new V22Codec.EncodedSection(0, 0, new int[]{0}, new long[0], 0, new int[]{2}, new long[0], 0, bl, sl));
                // Uniform solid + uniform biome
                cases.add(new V22Codec.EncodedSection(1, 4096, new int[]{3}, new long[0], 0, new int[]{4}, new long[0], 0, bl, sl));
                // Uniform solid + multi-biome
                cases.add(new V22Codec.EncodedSection(2, 4096, new int[]{4}, new long[0], 0, new int[]{1, 2, 3, 4}, multiBiomeLongs, 2, bl, sl));
                // Paletted blocks + uniform biome
                cases.add(new V22Codec.EncodedSection(3, 3276, new int[]{0, 1, 2, 3, 4}, palBlockLongs, 4, new int[]{3}, new long[0], 0, bl, sl));
                // Paletted blocks + multi-biome
                cases.add(new V22Codec.EncodedSection(4, 3276, new int[]{0, 1, 2, 3, 4}, palBlockLongs, 4, new int[]{1, 2, 3, 4}, multiBiomeLongs, 2, bl, sl));
            }
        }

        long[] refArr = new long[4096];
        long[] fastArr = new long[4096];
        for (V22Codec.EncodedSection enc : cases) {
            int refNonAir = BandAwareVoxyIngester.fillSectionArrayDirect(
                    refArr, enc, dictBlockIds, 1, 0, dictBiomeIds, 0, stdComposer, false);
            int fastNonAir = BandAwareVoxyIngester.fillSectionArrayDirect(
                    fastArr, enc, dictBlockIds, 1, 0, dictBiomeIds, 0, stdComposer, true);
            assertEquals(refNonAir, fastNonAir, "nonAir count mismatch for section " + enc.sectionY());
            assertArrayEquals(refArr, fastArr, "Bit-for-bit mismatch for section " + enc.sectionY());
        }

        // Out-of-range blockId (> 20-bit 0xFFFFF) must fall back to composer cleanly without bit truncation!
        int[] hugeBlockIds = {0, 0x100001};
        AtomicInteger composerCalls = new AtomicInteger();
        BandAwareVoxyIngester.DirectIdComposer trackingComposer = (light, blockId, biomeId) -> {
            composerCalls.incrementAndGet();
            return stdComposer.compose(light, blockId, biomeId);
        };
        V22Codec.EncodedSection hugeSec = new V22Codec.EncodedSection(
                5, 4096, new int[]{1}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        BandAwareVoxyIngester.fillSectionArrayDirect(
                fastArr, hugeSec, hugeBlockIds, 1, 0, dictBiomeIds, 0, trackingComposer, true);
        assertEquals(4096, composerCalls.get(), "IDs exceeding 20-bit verified range must fall back to composer");
    }

    @Test
    void roleFilteredDictionaryPreMapSkipsUnusedRolesAndUniformEligibilityExcludesBlockLitAir() throws Throwable {
        // 1. Dictionary with 6 entries: indices 0,1,2 used only as blocks; 3 shared as block+biome; 4 only biome; 5 unused
        V22Codec.EncodedSection sec = new V22Codec.EncodedSection(
                0, 4096, new int[]{0, 2, 3}, new long[256], 4, new int[]{3, 4}, new long[2], 2, null, null);
        long[] bitmap = new long[4];
        bitmap[0] = 1L;
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[256];
        cols[0] = new V22Codec.BaseColumn(List.of(sec));
        V22Codec.BasePayload base = new V22Codec.BasePayload(
                0, 0, -4, 19, true, bitmap,
                List.of("b0", "b1", "b2", "shared3", "bio4", "unused5"), cols);

        boolean[] usedAsBlock = new boolean[6];
        boolean[] usedAsBiome = new boolean[6];
        BandAwareVoxyIngester.markDictionaryRolesForBase(base, usedAsBlock, usedAsBiome);
        assertArrayEquals(new boolean[]{true, false, true, true, false, false}, usedAsBlock);
        assertArrayEquals(new boolean[]{false, false, false, true, true, false}, usedAsBiome);

        AtomicInteger blockCalls = new AtomicInteger();
        AtomicInteger biomeCalls = new AtomicInteger();
        java.lang.invoke.MethodHandles.Lookup lk = java.lang.invoke.MethodHandles.lookup();
        java.util.function.Function<Object, Integer> blockFn = s -> blockCalls.incrementAndGet() * 10;
        java.util.function.Function<Object, Integer> biomeFn = b -> biomeCalls.incrementAndGet() * 100;
        java.lang.invoke.MethodHandle blockMh = java.lang.invoke.MethodHandles.dropArguments(
                lk.findVirtual(java.util.function.Function.class, "apply",
                        java.lang.invoke.MethodType.methodType(Object.class, Object.class))
                        .bindTo(blockFn).asType(java.lang.invoke.MethodType.methodType(int.class, Object.class)),
                0, Object.class);
        java.lang.invoke.MethodHandle biomeMh = java.lang.invoke.MethodHandles.dropArguments(
                lk.findVirtual(java.util.function.Function.class, "apply",
                        java.lang.invoke.MethodType.methodType(Object.class, Object.class))
                        .bindTo(biomeFn).asType(java.lang.invoke.MethodType.methodType(int.class, Object.class)),
                0, Object.class);
        var dm = new BandAwareVoxyIngester.DirectMapperHandles(blockMh, biomeMh, null, (l, b, bio) -> 0L, true);
        net.minecraft.world.level.block.state.BlockState[] blocks = new net.minecraft.world.level.block.state.BlockState[6];
        @SuppressWarnings("unchecked")
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] biomes =
                (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[]) new net.minecraft.core.Holder<?>[6];

        var mapped = BandAwareVoxyIngester.preMapDictionary(
                dm, new Object(), null, null, blocks, biomes, null, usedAsBlock, usedAsBiome);
        assertEquals(5, blockCalls.get(), "air + stone + ONLY 3 used block indices = 5 calls (not 8)");
        assertEquals(3, biomeCalls.get(), "defaultBiome + ONLY 2 used biome indices = 3 calls (not 7)");
        assertEquals(mapped.fallbackStoneMapperId(), mapped.blockIds()[1]);
        assertEquals(mapped.fallbackStoneMapperId(), mapped.blockIds()[4]);
        assertEquals(mapped.defaultBiomeMapperId(), mapped.biomeIds()[0]);
        assertEquals(mapped.defaultBiomeMapperId(), mapped.biomeIds()[5]);

        // 2. Uniform fast-fill eligibility MUST exclude block-lit sections (Voxy 0.2.9 Mipper blockLight bug!)
        V22Codec.EncodedSection uniformSec = new V22Codec.EncodedSection(
                0, 4096, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        assertTrue(BandAwareVoxyIngester.isUniformSectionEligibleForFastFill(
                uniformSec, V22Codec.LIGHT_ALL_ZERO, V22Codec.LIGHT_ALL_ZERO));
        assertTrue(BandAwareVoxyIngester.isUniformSectionEligibleForFastFill(
                uniformSec, V22Codec.LIGHT_ALL_ZERO, V22Codec.LIGHT_UNIFORM_FULL_2048));
        assertFalse(BandAwareVoxyIngester.isUniformSectionEligibleForFastFill(
                uniformSec, V22Codec.LIGHT_MIXED, V22Codec.LIGHT_ALL_ZERO),
                "Block-lit uniform sections MUST NOT enter uniform skip-mip fast path");
        assertFalse(BandAwareVoxyIngester.isUniformSectionEligibleForFastFill(
                uniformSec, V22Codec.LIGHT_UNIFORM_FULL_2048, V22Codec.LIGHT_ALL_ZERO),
                "Uniform full blockLight MUST NOT enter uniform skip-mip fast path");
        assertFalse(BandAwareVoxyIngester.isUniformSectionEligibleForFastFill(
                uniformSec, V22Codec.LIGHT_ALL_ZERO, V22Codec.LIGHT_MIXED));
        assertFalse(BandAwareVoxyIngester.isUniformSectionEligibleForFastFill(
                sec, V22Codec.LIGHT_ALL_ZERO, V22Codec.LIGHT_ALL_ZERO),
                "Non-uniform blockBits/biomeBits MUST NOT enter uniform fast path");
    }
    @Test
    void resetRestoresFetcherGenerationEvenWhenTheStoredBootstrapWasUnchanged() {
        CdnIdentity identity = sampleId("reset-generation");
        CdnIdentity other = sampleId("stale-generation");
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
             CdnLodFetcher fetcher = new CdnLodFetcher(ingester, ignored -> null)) {
            fetcher.setRuntimeUsableSupplier(() -> false);
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(identity, 3L, "http://localhost", 4, true));
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(identity, 5L, "http://localhost", 4, true));
            CdnLodFetcher.ResetSnapshot stored = fetcher.pauseAndDrainForReset();
            assertEquals(3L, stored.bootstrap().switchGeneration());
            assertEquals(5L, stored.activeSwitchGeneration());
            fetcher.resumeFromResetSnapshot(stored);

            var restored = fetcher.activeSyncState();
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(other, 4L, "http://localhost", 4, true));
            assertSame(restored, fetcher.activeSyncState());
            fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(other, 6L, "http://localhost", 4, true));
            assertNotSame(restored, fetcher.activeSyncState());
        }
    }

    @Test
    void firstBaseColumnCanBeTakenOverByVanillaWhileWaitingForItsStripe() throws Exception {
        CdnIdentity identity = sampleId("vanilla-late");
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(Path.of(identity.localStorageDirectoryName()));
        VoxyVelocityLifecycleBridge.setVoxyVanillaIngestEnabledForTest(true);
        CountDownLatch firstProbe = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        AtomicBoolean vanillaLit = new AtomicBoolean(false);
        AtomicBoolean lateProbeHeldStripe = new AtomicBoolean(false);
        var outcomes = new CopyOnWriteArrayList<CdnLodFetcher.IngestOutcome>();
        var writes = new CopyOnWriteArrayList<String>();
        var base = makeBase(0, 0, 0, 0);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            Object stripe = ingester.columnLock(0, 0);
            ingester.voxyWriteOverrideForTest = ignored -> CdnLodFetcher.IngestOutcome.APPLIED;
            ingester.vanillaChunkLoadedAndLitForTest = (cx, cz) -> {
                boolean loaded = vanillaLit.get();
                if (!loaded) {
                    firstProbe.countDown();
                } else {
                    lateProbeHeldStripe.set(Thread.holdsLock(stripe));
                }
                return loaded;
            };
            ingester.columnWriteObserverForTest = (cx, cz, ignored) -> writes.add(cx + "," + cz);
            synchronized (stripe) {
                assertTrue(ingester.submitBase(0, identity, DIM, 0, 0, base.hash64(), base.wireBytes(),
                        null, () -> true, outcome -> {
                            outcomes.add(outcome);
                            complete.countDown();
                        }));
                assertTrue(firstProbe.await(2, TimeUnit.SECONDS));
                vanillaLit.set(true);
            }
            assertTrue(complete.await(2, TimeUnit.SECONDS));
            assertTrue(lateProbeHeldStripe.get());
            assertEquals(List.of(CdnLodFetcher.IngestOutcome.APPLIED), outcomes);
            assertTrue(writes.isEmpty());
            assertEquals(1L, ingester.skippedVanillaLoadedColumns());
            assertEquals(0L, ingester.ingestedColumns());
        }
    }

    @Test
    void directCanarySeparatesRetirementAndTransientConversionFailureFromMismatch() {
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            var active = new AtomicBoolean(true);
            int attempt = ingester.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DirectCanaryResult.RETIRED,
                    BandAwareVoxyIngester.compareDirectCanary(active::get, () -> {
                        active.set(false);
                        return false;
                    }));
            ingester.releaseDirectCanary(attempt);
            assertEquals(0, ingester.directMapperVerificationStateForTest());

            active.set(true);
            attempt = ingester.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DirectCanaryResult.TRANSIENT_FAILURE,
                    BandAwareVoxyIngester.compareDirectCanary(active::get, () -> {
                        throw new IllegalStateException("temporary converter failure");
                    }));
            ingester.releaseDirectCanary(attempt);
            assertEquals(0, ingester.directMapperVerificationStateForTest());

            attempt = ingester.beginDirectSectionAttempt();
            assertEquals(BandAwareVoxyIngester.DirectCanaryResult.MISMATCH,
                    BandAwareVoxyIngester.compareDirectCanary(active::get, () -> false));
            assertFalse(ingester.finishDirectSectionAttempt(attempt, false));
            assertEquals(-1, ingester.directMapperVerificationStateForTest());
        }
    }

    @Test
    void directCommitRequiresVerifiedCanaryAndLiveTarget() {
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            int claim = ingester.beginDirectSectionAttempt();
            assertFalse(ingester.canCommitDirectSection(() -> true));
            assertTrue(ingester.finishDirectSectionAttempt(claim, true));
            assertTrue(ingester.canCommitDirectSection(() -> true));
            assertFalse(ingester.canCommitDirectSection(() -> false));
            assertFalse(ingester.finishDirectSectionAttempt(claim, false));
            assertTrue(ingester.canCommitDirectSection(() -> true), "Verified state is terminal");
            assertFalse(Arrays.stream(BandAwareVoxyIngester.class.getDeclaredFields()).anyMatch(
                    f -> java.util.concurrent.locks.ReadWriteLock.class.isAssignableFrom(f.getType())));
        }
    }

    @Test
    void uniformMipComparisonChecksL0LastMipAndNonAirCount() {
        long[] candidate = new long[4681];
        Arrays.fill(candidate, 0x0f00001000000000L);
        long[] nativeResult = candidate.clone();
        assertTrue(BandAwareVoxyIngester.uniformMipMatchesNative(candidate, 4096, nativeResult, 4096));
        assertFalse(BandAwareVoxyIngester.uniformMipMatchesNative(candidate, 4096, nativeResult, 4095));
        assertFalse(BandAwareVoxyIngester.uniformMipMatchesNative(candidate, 4096, nativeResult, -1));
        assertTrue(BandAwareVoxyIngester.uniformMipMatchesNative(candidate, 4096, nativeResult, null));
        nativeResult[0] ^= 1L;
        assertFalse(BandAwareVoxyIngester.uniformMipMatchesNative(candidate, 4096, nativeResult, 4096));
        nativeResult[0] = candidate[0];
        nativeResult[4680] ^= 1L;
        assertFalse(BandAwareVoxyIngester.uniformMipMatchesNative(candidate, 4096, nativeResult, 4096));
        assertFalse(BandAwareVoxyIngester.uniformMipMatchesNative(
                candidate, 4096, Arrays.copyOf(candidate, 4680), 4096));
    }

    static final class TestSection {
        final long[] data = new long[4681];
        int nonAir = -1;
    }

    @Test
    void regularAndAirSectionsReuseIsolatedBuffersPerWorker() throws Throwable {
        var lookup = MethodHandles.lookup();
        var create = lookup.findConstructor(TestSection.class, MethodType.methodType(void.class))
                .asType(MethodType.methodType(Object.class));
        var data = lookup.findGetter(TestSection.class, "data", long[].class)
                .asType(MethodType.methodType(long[].class, Object.class));
        var setCount = lookup.findSetter(TestSection.class, "nonAir", int.class)
                .asType(MethodType.methodType(void.class, Object.class, int.class));
        var core = new BandAwareVoxyIngester.VoxyCoreHandles(null, null, null, null, null, null, null, null, null,
                create, null, MethodHandles.identity(Object.class), setCount, null, data,
                null, null, null, null, null, null, null, null, null);
        try (var ingester = new BandAwareVoxyIngester(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var regular = (TestSection) ingester.acquireVoxelizedSection(core);
            var sky = (TestSection) ingester.acquireSkyLitAirSection(core);
            var zero = (TestSection) ingester.acquireZeroSection(core);
            Arrays.fill(regular.data, 17L);
            assertSame(regular, ingester.acquireVoxelizedSection(core));
            assertSame(sky, ingester.acquireSkyLitAirSection(core));
            assertSame(zero, ingester.acquireZeroSection(core));
            assertTrue(Arrays.stream(sky.data).allMatch(v -> v == BandAwareVoxyIngester.VOXY_SKY_LIT_AIR_ID));
            assertEquals(0, sky.nonAir);
            assertTrue(Arrays.stream(zero.data).allMatch(v -> v == 0L));
            workers.submit(() -> assertAll(
                    () -> assertNotSame(regular, ingester.acquireVoxelizedSection(core)),
                    () -> assertNotSame(sky, ingester.acquireSkyLitAirSection(core)),
                    () -> assertNotSame(zero, ingester.acquireZeroSection(core)))).get(2, TimeUnit.SECONDS);
        }
    }
}
