package dev.vox.lss.mctg.client;

import com.sun.net.httpserver.HttpServer;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.mctg.server.MctgServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class MctgTallWorldAndHolePreventionTest {

    private static final String DIM = "minecraft:overworld";

    private static CdnIdentity sampleId(String srv) {
        return new CdnIdentity("mctg", srv, "dd819ed0a916", 1L, "f144b34bad44a0b8", CdnIdentity.CURRENT_SCHEMA_VERSION);
    }

    private static V22Codec.EncodedBlob makeBase(int rx, int rz) {
        long[] mask = new long[]{1L, 0L, 0L, 0L};
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        cols[0] = V22Codec.BaseColumn.ALL_AIR;
        return V22Codec.encodeBase(new V22Codec.BasePayload(rx, rz, -4, 126, true, mask, List.of(), cols), 3);
    }

    public static final class StubWorldSection {
        private final byte nonEmptyChildren;
        private final AtomicInteger activeRefs;

        StubWorldSection(byte nonEmptyChildren, AtomicInteger activeRefs) {
            this.nonEmptyChildren = nonEmptyChildren;
            this.activeRefs = activeRefs;
        }

        public byte getNonEmptyChildren() {
            return nonEmptyChildren;
        }

        public int release() {
            return activeRefs.decrementAndGet();
        }
    }

    public static final class StubWorldEngine {
        final AtomicInteger activeRefs = new AtomicInteger();
        final AtomicInteger lvl4Acquires = new AtomicInteger();
        final AtomicInteger lvl3Acquires = new AtomicInteger();
        final Map<String, Byte> masks = new ConcurrentHashMap<>();

        void putMask(int lvl, int x, int y, int z, int mask) {
            masks.put(lvl + ":" + x + ":" + y + ":" + z, (byte) mask);
        }

        public StubWorldSection acquire(int lvl, int x, int y, int z) {
            if (lvl == 4) lvl4Acquires.incrementAndGet();
            if (lvl == 3) lvl3Acquires.incrementAndGet();
            activeRefs.incrementAndGet();
            byte m = masks.getOrDefault(lvl + ":" + x + ":" + y + ":" + z, (byte) 0);
            return new StubWorldSection(m, activeRefs);
        }
    }

    @Test
    void tallWorldSkyAirCappingSkipsEmptySkyWhileWipingOccupiedOctreeTowers() throws Throwable {
        // 1. Content ceiling calculation across Overworld / Torchlight / Nether / All-Air
        var secNeg4 = new V22Codec.EncodedSection(-4, 4096, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        var sec10 = new V22Codec.EncodedSection(10, 512, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, null, null);
        byte[] torch = new byte[V22Codec.LIGHT_ARRAY_BYTES];
        torch[0] = 0x0F;
        var airWithTorch14 = new V22Codec.EncodedSection(14, 0, new int[]{0}, new long[0], 0, new int[]{0}, new long[0], 0, torch, null);

        // Overworld [-4, 126] with solid terrain up to sy=10 -> caps at sy=11 (1 sky-lit air layer, skipping 115 empty layers!)
        assertEquals(11, BandAwareVoxyIngester.computeColumnContentTopSectionY(
                -4, 126, true, List.of(secNeg4, sec10)));
        // Explicit torchlight air section at sy=14 above solid sy=10 -> preserves sy=14
        assertEquals(14, BandAwareVoxyIngester.computeColumnContentTopSectionY(
                -4, 126, true, List.of(secNeg4, sec10, airWithTorch14)));
        // Nether / non-skylight dimensions (hasSkyLight=false) MUST return full hi so Voxy's default sky=15 is zeroed
        assertEquals(126, BandAwareVoxyIngester.computeColumnContentTopSectionY(
                -4, 126, false, List.of(secNeg4, sec10)));
        // All-air column on fresh world -> caps at lo (-4)
        assertEquals(-4, BandAwareVoxyIngester.computeColumnContentTopSectionY(
                -4, 126, true, List.of()));

        // 2. End-to-end MethodHandle octree probe: empty sky vs demolished tower at sy=85 in Base r(15, 12)
        MethodHandles.Lookup lk = MethodHandles.publicLookup();
        MethodHandle acquireMh = lk.findVirtual(StubWorldEngine.class, "acquire",
                        MethodType.methodType(StubWorldSection.class, int.class, int.class, int.class, int.class))
                .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class, int.class));
        MethodHandle childrenMh = lk.findVirtual(StubWorldSection.class, "getNonEmptyChildren",
                        MethodType.methodType(byte.class))
                .asType(MethodType.methodType(byte.class, Object.class));
        MethodHandle releaseMh = lk.unreflect(StubWorldSection.class.getMethod("release"))
                .asType(MethodType.methodType(void.class, Object.class));

        StubWorldEngine engine = new StubWorldEngine();
        int rx16 = 15, rz16 = 12;
        // Brand-new region (all octants 0): probes only lvl=4 (4 bands for y16=0..7) and ZERO lvl=3 sections!
        IntUnaryOperator emptyLookup = BandAwareVoxyIngester.probeOctreeLvl3Masks(
                acquireMh, childrenMh, releaseMh, engine, rx16, rz16, 0, 7);
        assertNotNull(emptyLookup);
        assertEquals(0, engine.activeRefs.get(), "All WorldSection refs MUST be released");
        assertEquals(4, engine.lvl4Acquires.get());
        assertEquals(0, engine.lvl3Acquires.get(), "Empty lvl=4 octants MUST short-circuit without acquiring lvl=3");
        assertEquals(11, BandAwareVoxyIngester.resolveEffectiveWriteHi(-4, 126, 11, emptyLookup, 0, 0));
        assertEquals(11, BandAwareVoxyIngester.resolveEffectiveWriteHi(-4, 126, 11, emptyLookup, 1, 1));

        // Now place an old sky-tower in quadrant (tx8=1, tz8=0) at sy=85 (y8=10 -> bandY16=5, y8&1=0 -> childBit3 = 1|0|0 = 1)
        // For rx16=15 (15&1=1), bandY16=5 (5&1=1), rz16=12 (12&1=0) -> childBit16 = 1 | (1<<2) | 0 = 5
        engine.putMask(4, rx16 >> 1, 5 >> 1, rz16 >> 1, 1 << 5);
        engine.putMask(3, rx16, 5, rz16, 1 << 1); // tx8=1, y8&1=0, tz8=0 -> bit 1

        IntUnaryOperator towerLookup = BandAwareVoxyIngester.probeOctreeLvl3Masks(
                acquireMh, childrenMh, releaseMh, engine, rx16, rz16, 0, 7);
        assertNotNull(towerLookup);
        assertEquals(0, engine.activeRefs.get(), "All WorldSection refs MUST be released");
        // Quadrant (1, 0) MUST wipe up to (10 * 8 + 7) = 87 to erase the demolished tower at sy=85!
        assertEquals(87, BandAwareVoxyIngester.resolveEffectiveWriteHi(-4, 126, 11, towerLookup, 1, 0));
        // Sibling quadrant (0, 1) has NO tower -> still stops at 11!
        assertEquals(11, BandAwareVoxyIngester.resolveEffectiveWriteHi(-4, 126, 11, towerLookup, 0, 1));
        // Null lookup fallback -> conservatively writes full hi (126)
        assertEquals(126, BandAwareVoxyIngester.resolveEffectiveWriteHi(-4, 126, 11, null, 0, 0));
    }

    @Test
    void decodeQueueBackpressureNeverDropsBasesEvenPastSixRejections(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("backpressure-no-hole");
        int regionCount = 8;
        List<V22Codec.EncodedBlob> bases = new ArrayList<>();
        Map<String, byte[]> payloadsByPath = new ConcurrentHashMap<>();
        List<BridgeControlWire.RegionSnap> snaps = new ArrayList<>();
        for (int i = 0; i < regionCount; i++) {
            var b = makeBase(i, 0);
            bases.add(b);
            payloadsByPath.put(CdnUrlSchema.basePath(id, DIM, i, 0, b.hash64()), b.wireBytes());
            snaps.add(new BridgeControlWire.RegionSnap(i, 0, b.hash64(), new short[0], new long[0]));
        }

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                byte[] body = payloadsByPath.get(ex.getRequestURI().getPath());
                if (body != null) {
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            AtomicBoolean sinkBusy = new AtomicBoolean(true);
            AtomicInteger rejectedHandoffs = new AtomicInteger();
            ConcurrentHashMap<Integer, Boolean> appliedRegions = new ConcurrentHashMap<>();

            var sink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(
                        int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                        int rx16, int rz16, long expectedHash64, byte[] wireBytes,
                        long[] clearAbsentSlotsMask, BooleanSupplier stillCurrent,
                        Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
                    if (sinkBusy.get()) {
                        rejectedHandoffs.incrementAndGet();
                        return false; // Simulate MAX_QUEUED_DECODE_BYTES saturation!
                    }
                    appliedRegions.put(rx16, Boolean.TRUE);
                    onOutcome.accept(CdnLodFetcher.IngestOutcome.APPLIED);
                    return true;
                }

                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return appliedRegions.size(); }
            };

            AtomicLong fakeClock = new AtomicLong(50_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-bp.bin"))) {
                fetcher.millisClock = fakeClock::get;
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 8, true));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, snaps));

                // Drive > 10 retry cycles while sinkBusy == true (exceeding MAX_BASE_RETRIES=6 AND MAX_SINK_NOT_READY_RETRIES=8!)
                for (int step = 0; step < 12; step++) {
                    fakeClock.addAndGet(2_500L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(25);
                }
                assertTrue(rejectedHandoffs.get() >= regionCount * 7,
                        "Expected >6 backpressure rejections per region, got " + rejectedHandoffs.get());
                assertEquals(0, appliedRegions.size());

                // Unblock sink -> ALL 8 regions MUST recover from waitingForEngineBases with ZERO permanent holes!
                sinkBusy.set(false);
                long deadline = System.currentTimeMillis() + 5_000L;
                while (appliedRegions.size() < regionCount && System.currentTimeMillis() < deadline) {
                    fakeClock.addAndGet(2_500L);
                    fetcher.tick(DIM, 0, 0, 128);
                    Thread.sleep(20);
                }
                assertEquals(regionCount, appliedRegions.size(),
                        "Zero regions may be dropped as permanent holes after local decode backpressure!");
                assertEquals(regionCount, fetcher.basesFetched());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void transientHttp404RecoversRegionWithoutOutageTrip(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("transient-404");
        var base = makeBase(2, 3);
        String basePath = CdnUrlSchema.basePath(id, DIM, 2, 3, base.hash64());
        AtomicInteger attempts = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                if (ex.getRequestURI().getPath().equals(basePath)) {
                    int n = attempts.incrementAndGet();
                    if (n == 1) {
                        ex.sendResponseHeaders(404, -1); // First hit: transient CDN edge miss / race
                    } else {
                        ex.sendResponseHeaders(200, base.wireBytes().length);
                        ex.getResponseBody().write(base.wireBytes());
                    }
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
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return applied.get(); }
            };

            AtomicLong fakeClock = new AtomicLong(10_000L);
            try (CdnLodFetcher fetcher = new CdnLodFetcher(sink, i -> dir.resolve("sync-404.bin"))) {
                fetcher.millisClock = fakeClock::get;
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                        new BridgeControlWire.RegionSnap(2, 3, base.hash64(), new short[0], new long[0]))));

                long deadline = System.currentTimeMillis() + 3_000L;
                while (applied.get() < 1 && System.currentTimeMillis() < deadline) {
                    fakeClock.addAndGet(500L);
                    fetcher.tick(DIM, 32, 48, 128);
                    Thread.sleep(20);
                }
                assertEquals(1, applied.get(), "Transient single HTTP 404 MUST retry and recover region");
                assertEquals(2, attempts.get());
                assertFalse(fetcher.isPausedByOutage());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void threadSizingJoinRampUpMeshBackpressureAndServerConfigDefaults() {
        // 1. Decode pool sizing: bounded to [2, 4] even on 32/64-core CPUs
        assertEquals(2, BandAwareVoxyIngester.computeDefaultDecodeThreads(4));
        assertEquals(2, BandAwareVoxyIngester.computeDefaultDecodeThreads(16));
        assertEquals(4, BandAwareVoxyIngester.computeDefaultDecodeThreads(32));
        assertEquals(4, BandAwareVoxyIngester.computeDefaultDecodeThreads(64));

        // 2. Join stream ramp-up + Voxy renderGen mesh queue backpressure
        AtomicInteger fakeMeshDepth = new AtomicInteger(0);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.voxyMeshQueueSupplierForTest = fakeMeshDepth::get;
            assertTrue(ingester.hasDecodeCapacity());
            assertEquals(2, ingester.recommendedMaxConcurrentStreams(500L, 16));
            assertEquals(4, ingester.recommendedMaxConcurrentStreams(4_000L, 16));
            assertEquals(6, ingester.recommendedMaxConcurrentStreams(10_000L, 16));

            fakeMeshDepth.set(BandAwareVoxyIngester.VOXY_RENDER_GEN_SOFT_CAP);
            assertTrue(ingester.hasDecodeCapacity());
            assertEquals(2, ingester.recommendedMaxConcurrentStreams(10_000L, 16));

            fakeMeshDepth.set(BandAwareVoxyIngester.VOXY_RENDER_GEN_HARD_CAP);
            assertFalse(ingester.hasDecodeCapacity(), "Hard mesh queue cap MUST pause new CDN decode submissions");
            assertEquals(1, ingester.recommendedMaxConcurrentStreams(10_000L, 16));
        }

        // 3. Server config defaults prevent 192-vs-256 outer-ring holes and 16-stream join floods
        MctgServerConfig cfg = new MctgServerConfig();
        assertEquals(256, cfg.maxClientRequestedDistanceChunks);
        assertEquals(256, cfg.diskConvertMaxDistanceChunks);
        assertEquals(6, cfg.maxConcurrentStreamsPerPlayer);
    }

    public static final class StubRenderGen {
        final AtomicInteger tasks = new AtomicInteger();

        public int getTaskCount() {
            return tasks.get();
        }
    }

    public static final class StubRenderSystem {
        @SuppressWarnings("unused")
        private final StubRenderGen renderGen;

        public StubRenderSystem(StubRenderGen renderGen) {
            this.renderGen = renderGen;
        }
    }

    /** Bytecode-accurate stub of Voxy 0.2.18+ {@code IVoxyRenderSystemHolder}. */
    public interface StubModernHolder0218 {
        java.util.concurrent.atomic.AtomicReference<StubModernHolder0218> HOLDER =
                new java.util.concurrent.atomic.AtomicReference<>();

        static StubModernHolder0218 getNullableHolder() {
            return HOLDER.get();
        }

        StubRenderSystem voxy$getRenderSystem();
    }

    /** Stub of Voxy 0.2.15-beta {@code IGetVoxyRenderSystem} (namespaced {@code voxy$getRenderSystem}). */
    public interface StubLegacyHolder0215 {
        StubRenderSystem voxy$getRenderSystem();
    }

    /** Stub of Voxy 0.2.9-alpha {@code IGetVoxyRenderSystem} ({@code static getNullable()} + {@code getVoxyRenderSystem()}). */
    public interface StubLegacyHolder0209 {
        java.util.concurrent.atomic.AtomicReference<StubRenderSystem> STATIC_RS =
                new java.util.concurrent.atomic.AtomicReference<>();

        static StubRenderSystem getNullable() {
            return STATIC_RS.get();
        }

        StubRenderSystem getVoxyRenderSystem();
    }

    public static final class StubVoidWorldSection {
        private final byte mask;
        private final AtomicInteger refs;

        StubVoidWorldSection(byte mask, AtomicInteger refs) {
            this.mask = mask;
            this.refs = refs;
        }

        public byte getNonEmptyChildren() {
            return mask;
        }

        public void release() {
            refs.decrementAndGet();
        }
    }

    public static final class StubVoidWorldEngine {
        final AtomicInteger refs = new AtomicInteger();

        public StubVoidWorldSection acquire(int lvl, int x, int y, int z) {
            refs.incrementAndGet();
            return new StubVoidWorldSection((byte) 0, refs);
        }
    }

    @Test
    void voxyRenderQueueProbeResolvesAcross0218ModernHolder0215And0209LegacyAndAbsent() throws Throwable {
        StubRenderGen rg = new StubRenderGen();
        StubRenderSystem rs = new StubRenderSystem(rg);

        // (a) Voxy 0.2.18+ IVoxyRenderSystemHolder: static getNullableHolder() -> voxy$getRenderSystem()
        StubModernHolder0218 modernInst = () -> rs;
        StubModernHolder0218.HOLDER.set(modernInst);
        try {
            var modernProbe = BandAwareVoxyIngester.resolveRenderQueueProbe(
                    StubRenderSystem.class, StubRenderGen.class,
                    StubModernHolder0218.class, StubLegacyHolder0209.class);
            assertNotNull(modernProbe, "0.2.18+ IVoxyRenderSystemHolder MUST resolve via getNullableHolder()");
            assertEquals(StubModernHolder0218.class, modernProbe.holderClass());
            rg.tasks.set(255);
            assertEquals(255, modernProbe.readTaskCount(() -> null));

            // Fallback when getNullableHolder() returns null -> reads from mc.levelRenderer instance
            StubModernHolder0218.HOLDER.set(null);
            assertEquals(0, modernProbe.readTaskCount(() -> null));
            assertEquals(255, modernProbe.readTaskCount(() -> modernInst));
        } finally {
            StubModernHolder0218.HOLDER.set(null);
        }

        // (b) Voxy 0.2.15-beta IGetVoxyRenderSystem: voxy$getRenderSystem() on levelRenderer instance
        StubLegacyHolder0215 leg0215 = () -> rs;
        var probe0215 = BandAwareVoxyIngester.resolveRenderQueueProbe(
                StubRenderSystem.class, StubRenderGen.class, null, StubLegacyHolder0215.class);
        assertNotNull(probe0215, "0.2.15-beta IGetVoxyRenderSystem MUST resolve");
        rg.tasks.set(192);
        assertEquals(192, probe0215.readTaskCount(() -> leg0215));

        // (c) Voxy 0.2.9-alpha IGetVoxyRenderSystem: static getNullable() + getVoxyRenderSystem() fallback
        StubLegacyHolder0209 leg0209 = () -> rs;
        var probe0209 = BandAwareVoxyIngester.resolveRenderQueueProbe(
                StubRenderSystem.class, StubRenderGen.class, null, StubLegacyHolder0209.class);
        assertNotNull(probe0209, "0.2.9 IGetVoxyRenderSystem MUST resolve");
        StubLegacyHolder0209.STATIC_RS.set(rs);
        try {
            rg.tasks.set(245);
            assertEquals(245, probe0209.readTaskCount(() -> null));
            // When static getNullable() returns null, falls back to levelRenderer.getVoxyRenderSystem()
            StubLegacyHolder0209.STATIC_RS.set(null);
            assertEquals(245, probe0209.readTaskCount(() -> leg0209));
        } finally {
            StubLegacyHolder0209.STATIC_RS.set(null);
        }

        // (d) Absent Voxy environment -> returns null / 0 cleanly + void release() compatibility
        assertNull(BandAwareVoxyIngester.resolveRenderQueueProbe(null, null, null, null));
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            assertEquals(0, ingester.currentVoxyMeshQueueDepth());
        }
        MethodHandles.Lookup lk = MethodHandles.publicLookup();
        StubVoidWorldEngine voidEngine = new StubVoidWorldEngine();
        IntUnaryOperator voidLookup = BandAwareVoxyIngester.probeOctreeLvl3Masks(
                lk.findVirtual(StubVoidWorldEngine.class, "acquire",
                                MethodType.methodType(StubVoidWorldSection.class, int.class, int.class, int.class, int.class))
                        .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class, int.class)),
                lk.findVirtual(StubVoidWorldSection.class, "getNonEmptyChildren", MethodType.methodType(byte.class))
                        .asType(MethodType.methodType(byte.class, Object.class)),
                lk.unreflect(StubVoidWorldSection.class.getMethod("release"))
                        .asType(MethodType.methodType(void.class, Object.class)),
                voidEngine, 0, 0, 0, 3);
        assertNotNull(voidLookup);
        assertEquals(0, voidEngine.refs.get(), "void release() WorldSection MUST also be cleanly released");
    }

    @Test
    void emptyHttp200BodyUsesBoundedRetryAndNeverLoopsInSinkNotReady(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleId("empty-200-guard");
        var alwaysEmptyBase = makeBase(0, 0);
        var transientEmptyBase = makeBase(1, 0);
        String alwaysEmptyPath = CdnUrlSchema.basePath(id, DIM, 0, 0, alwaysEmptyBase.hash64());
        String transientEmptyPath = CdnUrlSchema.basePath(id, DIM, 1, 0, transientEmptyBase.hash64());

        AtomicInteger alwaysEmptyHits = new AtomicInteger();
        AtomicInteger transientEmptyHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                if (path.equals(alwaysEmptyPath)) {
                    alwaysEmptyHits.incrementAndGet();
                    ex.sendResponseHeaders(200, -1); // 0-byte HTTP 200 response
                } else if (path.equals(transientEmptyPath)) {
                    int n = transientEmptyHits.incrementAndGet();
                    if (n == 1) {
                        ex.sendResponseHeaders(200, -1); // First hit: broken 0-byte HTTP 200
                    } else {
                        byte[] body = transientEmptyBase.wireBytes();
                        ex.sendResponseHeaders(200, body.length);
                        ex.getResponseBody().write(body);
                    }
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
                 CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve("sync-empty200.bin"))) {
                ingester.sessionReadyOverrideForTest = ignored -> true;
                ingester.voxyWriteOverrideForTest = ignored -> CdnLodFetcher.IngestOutcome.APPLIED;
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(
                        VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id));
                try {
                    AtomicLong fakeClock = new AtomicLong(100_000L);
                    fetcher.millisClock = fakeClock::get;
                    fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                            id, 1L, "http://127.0.0.1:" + port, 4, true));
                    fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(DIM, List.of(
                            new BridgeControlWire.RegionSnap(0, 0, alwaysEmptyBase.hash64(), new short[0], new long[0]),
                            new BridgeControlWire.RegionSnap(1, 0, transientEmptyBase.hash64(), new short[0], new long[0]))));

                    for (int step = 0; step < 20; step++) {
                        fakeClock.addAndGet(65_000L); // Advance past any outage backoff and retry windows
                        fetcher.tick(DIM, 0, 0, 128);
                        Thread.sleep(20);
                        assertEquals(0, fetcher.waitingForEngineBaseCountForTest(),
                                "0-byte HTTP 200 MUST NEVER enter waitingForEngineBases");
                        assertEquals(0L, fetcher.sinkNotReadyRetriesForTest(),
                                "0-byte HTTP 200 MUST NEVER be misclassified as sinkNotReady");
                    }

                    // Transient 0-byte region (1,0) MUST recover on attempt #2
                    assertEquals(2, transientEmptyHits.get());
                    assertEquals(1L, fetcher.basesFetched());
                    // Always-empty 0-byte region (0,0) MUST stop after bounded retries (1 initial + 6 retries = 7)
                    assertEquals(7, alwaysEmptyHits.get(),
                            "Persistent 0-byte HTTP 200 MUST terminate after bounded MAX_BASE_RETRIES=6");
                    assertEquals(0, fetcher.pendingBaseCountForTest());
                } finally {
                    VoxyVelocityLifecycleBridge.onDisconnect();
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
