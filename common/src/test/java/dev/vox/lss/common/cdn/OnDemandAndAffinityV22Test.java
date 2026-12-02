package dev.vox.lss.common.cdn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class OnDemandAndAffinityV22Test {

    private static final String DIM_OVERWORLD = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    @TempDir
    Path tmp;

    private static final class TestSubConfig extends MctgSubServerConfig {
        static TestSubConfig fromYaml(String yaml) {
            TestSubConfig cfg = new TestSubConfig();
            cfg.populateBaseFromYaml(SimpleYamlMap.parse(yaml));
            return cfg;
        }

        @Override
        public String toYaml() {
            StringBuilder sb = new StringBuilder();
            appendBaseYaml(sb);
            return sb.toString();
        }
    }

    @Test
    void cpuAffinityCoreSpecParsingFormattingDockerIntersectionAndThreadFactory() throws Exception {
        assertArrayEquals(new int[0], CpuAffinityBinder.parseCoreSpec(null));
        assertArrayEquals(new int[0], CpuAffinityBinder.parseCoreSpec(""));
        assertArrayEquals(new int[0], CpuAffinityBinder.parseCoreSpec("auto"));
        assertArrayEquals(new int[0], CpuAffinityBinder.parseCoreSpec("NONE"));

        assertArrayEquals(new int[]{16, 17, 18, 19}, CpuAffinityBinder.parseCoreSpec("16-19"));
        assertArrayEquals(new int[]{0, 2, 4, 5, 6}, CpuAffinityBinder.parseCoreSpec("0,2,4-6"));
        assertArrayEquals(new int[]{7, 1023},
                CpuAffinityBinder.parseCoreSpec("-1, 1024, 20-16, abc, 5-, 16-1024, 7, 1023"));

        assertEquals("16,18,20-23", CpuAffinityBinder.formatCores(new int[]{16, 18, 20, 21, 22, 23}));

        String procStatus = """
                Name:\tjava
                Cpus_allowed_list:\t0-3,16,18-20
                """;
        int[] containerAllowed = CpuAffinityBinder.parseLinuxCpuList(procStatus);
        assertArrayEquals(new int[]{16, 18, 19, 20},
                CpuAffinityBinder.intersectCores(CpuAffinityBinder.parseCoreSpec("16-23"), containerAllowed));

        byte[] set64 = CpuAffinityBinder.buildLinuxCpuSetBytes(new int[]{0, 7, 65, 1023}, 8);
        assertEquals(128, set64.length);
        assertNotEquals(0, set64[8] & (1 << 1));
        assertNotEquals(0, set64[127] & (1 << 7));

        AtomicInteger callbackCalls = new AtomicInteger();
        var tf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-test-pinned", "0-1", Thread.NORM_PRIORITY - 1, true, res -> callbackCalls.incrementAndGet());
        CountDownLatch done = new CountDownLatch(2);
        tf.newThread(done::countDown).start();
        tf.newThread(done::countDown).start();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(1, callbackCalls.get());
    }

    @Test
    void subServerConfigRoundTripsV22FieldsCpuAffinityAndFullChunkMode() {
        Path cfgFile = tmp.resolve("vss-mctg.yaml");
        TestSubConfig created = MctgSubServerConfig.loadOrCreate(cfgFile, TestSubConfig::new, TestSubConfig::fromYaml);
        assertFalse(created.enabled);
        assertFalse(created.worldUid.isBlank());
        assertEquals(15, created.publishIntervalSec);
        assertEquals(64, created.compactDeltaThreshold);
        assertEquals(600, created.gracePeriodSec);

        created.enabled = true;
        created.publishIntervalSec = 20;
        created.compactDeltaThreshold = 48;
        created.gracePeriodSec = 900;
        created.diskReadCpuCores = "8-9";
        created.lodGenerateCpuCores = "10-11";
        created.terrainGenCpuCores = "12-15";
        created.terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK;

        TestSubConfig reparsed = TestSubConfig.fromYaml(created.toYaml());
        assertTrue(reparsed.enabled);
        assertEquals(20, reparsed.publishIntervalSec);
        assertEquals(48, reparsed.compactDeltaThreshold);
        assertEquals(900, reparsed.gracePeriodSec);
        assertEquals("8-9", reparsed.diskReadCpuCores);
        assertEquals("10-11", reparsed.lodGenerateCpuCores);
        assertEquals("12-15", reparsed.terrainGenCpuCores);
        assertEquals(OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, reparsed.terrainGenMode);
    }

    @Test
    void onDemandSchedulerSupportsFullChunkModeNativeYieldingAndAffinityPools() throws Exception {
        AtomicInteger nativeGenActive = new AtomicInteger(1);
        AtomicReference<OnDemandLodScheduler.TerrainGenMode> observedMode = new AtomicReference<>();
        CountDownLatch genCompleted = new CountDownLatch(1);
        List<OnDemandLodScheduler.TileCoord> convertedOrder = new CopyOnWriteArrayList<>();

        var cfg = new OnDemandLodScheduler.Config(
                true, 256,
                true, 192, 1, "0-1",
                1, "0-1",
                true, OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, 128, 1, "0-1",
                true, 35.0, 128, 32);

        var backend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                return tile.tileX() == 2 ? TileProbeResult.NEEDS_GENERATION : TileProbeResult.EXISTS_ON_DISK;
            }

            @Override
            public int convertTileFromDisk(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, Executor lodEncodeExecutor, BooleanSupplier cancelled) {
                convertedOrder.add(tile);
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
                observedMode.set(mode);
                genCompleted.countDown();
                return 64;
            }

            @Override
            public int activeNativeGenerationCount() {
                return nativeGenActive.get();
            }

            @Override
            public double currentServerMspt() {
                return 10.0;
            }

            @Override
            public boolean isPlayerNearTile(UUID playerId, String dimKey, int centerCx, int centerCz, int maxDist) {
                return Math.max(Math.abs(centerCx), Math.abs(centerCz)) <= maxDist;
            }
        };

        UUID player = UUID.randomUUID();
        try (OnDemandLodScheduler scheduler = new OnDemandLodScheduler(cfg, backend, TimeUnit.SECONDS.toNanos(5), 10L)) {
            List<OnDemandLodScheduler.TileCoord> candidates =
                    scheduler.collectCandidateTilesAround(DIM_OVERWORLD, 4, 4, 32, 8, null);
            assertFalse(candidates.isEmpty());
            assertEquals(new OnDemandLodScheduler.TileCoord(0, 0, 0, 0), candidates.get(0),
                    "Nearest tile to (4,4) must be ordered first");

            var diskTile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);
            var genTile = new OnDemandLodScheduler.TileCoord(0, 0, 2, 0);
            assertEquals(2, scheduler.submitPlayerTiles(player, DIM_OVERWORLD, 4, 4, List.of(diskTile, genTile)));

            // While nativeGenActive == 1, terrainGen yields cleanly
            Thread.sleep(40L);
            assertTrue(scheduler.status().nativeYieldPauses() > 0);
            nativeGenActive.set(0);

            assertTrue(genCompleted.await(5, TimeUnit.SECONDS));
            assertEquals(OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, observedMode.get());
            assertEquals(1, convertedOrder.size());
        }
    }

    @Test
    void singleFlightCoalescerAndMctgTerrainPolicyWorkCleanly() throws Exception {
        SingleFlightCoalescer<String, String> coalescer = new SingleFlightCoalescer<>(4);
        CompletableFuture<String> gate = new CompletableFuture<>();
        AtomicInteger loads = new AtomicInteger();

        CompletableFuture<String> f1 = coalescer.execute("k1", () -> {
            loads.incrementAndGet();
            return gate;
        });
        CompletableFuture<String> f2 = coalescer.execute("k1", () -> {
            loads.incrementAndGet();
            return gate;
        });
        assertEquals(1, loads.get());
        assertEquals(1, coalescer.coalescedHits());
        gate.complete("payload");
        assertEquals("payload", f1.get(1, TimeUnit.SECONDS));
        assertEquals("payload", f2.get(1, TimeUnit.SECONDS));

        AtomicBoolean block = new AtomicBoolean(true);
        MctgTerrainPolicy.setClientLegacyTerrainBlocker(block::get);
        assertTrue(MctgTerrainPolicy.shouldClientBlockLegacyTerrain());
        MctgTerrainPolicy.resetClientLegacyTerrainBlocker();
        assertFalse(MctgTerrainPolicy.shouldClientBlockLegacyTerrain());

        UUID allowedUuid = UUID.randomUUID();
        MctgTerrainPolicy.setServerNativeTerrainAllowance(allowedUuid::equals);
        assertTrue(MctgTerrainPolicy.isServerNativeTerrainAllowed(allowedUuid));
        assertFalse(MctgTerrainPolicy.isServerNativeTerrainAllowed(UUID.randomUUID()));
        assertFalse(MctgTerrainPolicy.isServerNativeTerrainAllowed(null));
        MctgTerrainPolicy.resetServerNativeTerrainAllowance();
    }
}
