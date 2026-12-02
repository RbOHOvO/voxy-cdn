package dev.vox.lss.common.cdn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

final class V22PreloadCoordinatorTest {

    private static OnDemandLodScheduler.Config baseConfig(boolean diskEnabled, boolean genEnabled) {
        return new OnDemandLodScheduler.Config(
                true,
                128,
                diskEnabled,
                128,
                2,
                "",
                2,
                "",
                genEnabled,
                OnDemandLodScheduler.TerrainGenMode.FEATURES,
                64,
                2,
                "",
                true,
                35.0,
                128,
                32);
    }

    /** Writes a minimal valid 12 KiB .mca file marking the specified (localCx, localCz) slots present. */
    private static void writeMinimalMca(Path regionDir, int rx, int rz, int[][] presentLocalChunks) throws Exception {
        byte[] bytes = new byte[12288];
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        for (int[] slot : presentLocalChunks) {
            int lcx = slot[0] & 31;
            int lcz = slot[1] & 31;
            int idx = (lcz << 5) | lcx;
            // Sector offset = 2 (byte 8192), sector count = 1 -> non-zero valid header entry
            buf.putInt(idx * 4, (2 << 8) | 1);
        }
        Files.write(regionDir.resolve("r." + rx + "." + rz + ".mca"), bytes);
    }

    private static void waitUntilDone(V22PreloadCoordinator coordinator, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            V22PreloadCoordinator.State st = coordinator.status().state();
            if (st != V22PreloadCoordinator.State.RUNNING) {
                return;
            }
            Thread.sleep(10L);
        }
    }

    @Test
    void backfillConvertsExistingMcaTilesWithoutPlayersAndSkipsPublishedAndTerrainGen(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);
        // r.0.0.mca has chunks in tile (0,0), tile (1,0), and tile (2,0)
        writeMinimalMca(regionDir, 0, 0, new int[][]{{0, 0}, {8, 0}, {16, 0}});
        // r.1.0.mca has a chunk in tile (0,0)
        writeMinimalMca(regionDir, 1, 0, new int[][]{{0, 0}});
        // Ignored non-mca file
        Files.writeString(regionDir.resolve("notes.txt"), "ignore");

        OnDemandLodScheduler.TileCoord alreadyPublishedTile = new OnDemandLodScheduler.TileCoord(0, 0, 1, 0);
        OnDemandLodScheduler.TileCoord needsGenTile = new OnDemandLodScheduler.TileCoord(0, 0, 2, 0);

        Set<OnDemandLodScheduler.TileCoord> convertedTiles = ConcurrentHashMap.newKeySet();
        AtomicInteger terrainGenCalls = new AtomicInteger();

        OnDemandLodScheduler.PlatformBackend backend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                if (tile.equals(needsGenTile)) {
                    return TileProbeResult.NEEDS_GENERATION;
                }
                return TileProbeResult.EXISTS_ON_DISK;
            }

            @Override
            public int convertTileFromDisk(
                    String dimKey,
                    OnDemandLodScheduler.TileCoord tile,
                    Executor lodEncodeExecutor,
                    BooleanSupplier cancelled) {
                assertFalse(cancelled.getAsBoolean(), "Preload disk tile must not be cancelled when no player is nearby");
                convertedTiles.add(tile);
                return 16;
            }

            @Override
            public int generateTileTerrain(
                    String dimKey,
                    OnDemandLodScheduler.TileCoord tile,
                    OnDemandLodScheduler.TerrainGenMode mode,
                    Executor lodEncodeExecutor,
                    BooleanSupplier shouldYield,
                    BooleanSupplier cancelled) {
                terrainGenCalls.incrementAndGet();
                return 64;
            }

            @Override
            public int activeNativeGenerationCount() {
                return 0;
            }

            @Override
            public double currentServerMspt() {
                return 10.0;
            }

            @Override
            public boolean isPlayerNearTile(
                    UUID playerId, String dimKey, int tileCenterChunkX, int tileCenterChunkZ, int maxDistanceChunks) {
                return false; // Zero online players!
            }
        };

        try (OnDemandLodScheduler scheduler = new OnDemandLodScheduler(baseConfig(true, true), backend, 0L, 5L);
             V22PreloadCoordinator coordinator = new V22PreloadCoordinator(
                     scheduler,
                     (dim, tc) -> tc.equals(alreadyPublishedTile),
                     () -> false,
                     8,
                     5L)) {

            V22PreloadCoordinator.DimensionTarget target =
                    new V22PreloadCoordinator.DimensionTarget("minecraft:overworld", regionDir, 0, 0);
            V22PreloadCoordinator.StartResult res = coordinator.startBackfill(List.of(target));
            assertTrue(res.started(), res.message());

            waitUntilDone(coordinator, 5_000L);
            V22PreloadCoordinator.StatusSnapshot snap = coordinator.status();
            assertEquals(V22PreloadCoordinator.State.COMPLETED, snap.state(), snap.formatDetailed());
            assertEquals(V22PreloadCoordinator.Mode.BACKFILL, snap.mode());
            assertEquals(4L, snap.scannedTiles());
            assertEquals(1L, snap.alreadyPublishedSkipped());
            assertEquals(2L, snap.convertedDiskTiles());
            assertEquals(32L, snap.convertedDiskColumns());
            assertEquals(0L, snap.generatedTerrainTiles());
            assertEquals(1L, snap.skippedTiles());
            assertEquals(0, terrainGenCalls.get(), "Backfill must never trigger terrain generation");
            assertEquals(Set.of(
                    new OnDemandLodScheduler.TileCoord(0, 0, 0, 0),
                    new OnDemandLodScheduler.TileCoord(1, 0, 0, 0)), convertedTiles);
        }
    }

    @Test
    void pregenWalksOutwardSpiralAndGeneratesMissingTerrainWithoutPlayers() throws Exception {
        List<OnDemandLodScheduler.TileCoord> order = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger diskCalls = new AtomicInteger();
        AtomicInteger genCalls = new AtomicInteger();

        OnDemandLodScheduler.TileCoord diskTile = OnDemandLodScheduler.TileCoord.fromChunk(0, 0);

        OnDemandLodScheduler.PlatformBackend backend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                order.add(tile);
                return tile.equals(diskTile) ? TileProbeResult.EXISTS_ON_DISK : TileProbeResult.NEEDS_GENERATION;
            }

            @Override
            public int convertTileFromDisk(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, Executor lodEncodeExecutor, BooleanSupplier cancelled) {
                diskCalls.incrementAndGet();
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
                genCalls.incrementAndGet();
                return 64;
            }

            @Override
            public int activeNativeGenerationCount() {
                return 0;
            }

            @Override
            public double currentServerMspt() {
                return 8.0;
            }

            @Override
            public boolean isPlayerNearTile(UUID playerId, String dimKey, int cx, int cz, int maxDist) {
                return false;
            }
        };

        // Single-threaded pools for deterministic spiral ordering verification
        OnDemandLodScheduler.Config cfg = new OnDemandLodScheduler.Config(
                true, 128, true, 128, 1, "", 1, "", true,
                OnDemandLodScheduler.TerrainGenMode.SURFACE, 64, 1, "", true, 35.0, 128, 32);

        try (OnDemandLodScheduler scheduler = new OnDemandLodScheduler(cfg, backend, 0L, 5L);
             V22PreloadCoordinator coordinator = new V22PreloadCoordinator(
                     scheduler, (dim, tc) -> false, () -> false, 8, 5L)) {
            V22PreloadCoordinator.DimensionTarget target =
                    new V22PreloadCoordinator.DimensionTarget("minecraft:overworld", null, 0, 0);
            V22PreloadCoordinator.StartResult res = coordinator.startPregen(target, 4, 4, 12);
            assertTrue(res.started(), res.message());

            waitUntilDone(coordinator, 5_000L);
            V22PreloadCoordinator.StatusSnapshot snap = coordinator.status();
            assertEquals(V22PreloadCoordinator.State.COMPLETED, snap.state(), snap.formatDetailed());
            assertEquals(V22PreloadCoordinator.Mode.PREGEN, snap.mode());
            assertTrue(snap.terrainGenRequested());
            assertEquals(1, diskCalls.get());
            assertTrue(genCalls.get() >= 8, "Expected surrounding 8x8 tiles within radius 12 to be generated, got " + genCalls.get());
            assertEquals(diskTile, order.get(0), "Center tile must be processed first in outward spiral");
        }
    }

    @Test
    void stopCancelsPreloadImmediatelyAndRejectsConcurrentOrHaltedStart() throws Exception {
        CountDownLatch enteredWorker = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicBoolean halted = new AtomicBoolean(true);

        OnDemandLodScheduler.PlatformBackend backend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                return TileProbeResult.EXISTS_ON_DISK;
            }

            @Override
            public int convertTileFromDisk(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, Executor lodEncodeExecutor, BooleanSupplier cancelled) {
                enteredWorker.countDown();
                try {
                    releaseWorker.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return cancelled.getAsBoolean() ? 0 : 64;
            }

            @Override
            public int generateTileTerrain(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, OnDemandLodScheduler.TerrainGenMode mode,
                    Executor lodEncodeExecutor, BooleanSupplier shouldYield, BooleanSupplier cancelled) {
                return 0;
            }

            @Override
            public int activeNativeGenerationCount() {
                return 0;
            }

            @Override
            public double currentServerMspt() {
                return 10.0;
            }

            @Override
            public boolean isPlayerNearTile(UUID playerId, String dimKey, int cx, int cz, int maxDist) {
                return false;
            }
        };

        try (OnDemandLodScheduler scheduler = new OnDemandLodScheduler(baseConfig(true, false), backend, 0L, 5L);
             V22PreloadCoordinator coordinator = new V22PreloadCoordinator(
                     scheduler, (dim, tc) -> false, halted::get, 4, 5L)) {
            V22PreloadCoordinator.DimensionTarget target =
                    new V22PreloadCoordinator.DimensionTarget("minecraft:overworld", null, 0, 0);

            // Halted storage must block start cleanly
            assertFalse(coordinator.startPregen(target, 0, 0, 64).started());

            halted.set(false);
            assertTrue(coordinator.startPregen(target, 0, 0, 128).started());
            assertTrue(enteredWorker.await(2, TimeUnit.SECONDS));

            // Concurrent start while running must be rejected
            assertFalse(coordinator.startBackfill(List.of(target)).started());

            V22PreloadCoordinator.StartResult stopRes = coordinator.stop();
            assertTrue(stopRes.started(), stopRes.message());
            releaseWorker.countDown();

            waitUntilDone(coordinator, 5_000L);
            assertEquals(V22PreloadCoordinator.State.STOPPED, coordinator.status().state());
            assertFalse(coordinator.stop().started(), "Second stop when idle/stopped should return false");
        }
    }

    @Test
    void livePlayerTilesAlwaysTakePriorityOverPreloadTiles() throws Exception {
        CountDownLatch blockFirstTile = new CountDownLatch(1);
        CountDownLatch firstTileEntered = new CountDownLatch(1);
        List<OnDemandLodScheduler.TileCoord> executionOrder = Collections.synchronizedList(new ArrayList<>());

        UUID playerId = UUID.randomUUID();
        OnDemandLodScheduler.TileCoord preload0 = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);
        OnDemandLodScheduler.TileCoord preload1 = new OnDemandLodScheduler.TileCoord(0, 0, 1, 0);
        OnDemandLodScheduler.TileCoord playerTile = new OnDemandLodScheduler.TileCoord(0, 0, 2, 0);

        OnDemandLodScheduler.PlatformBackend backend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                return TileProbeResult.EXISTS_ON_DISK;
            }

            @Override
            public int convertTileFromDisk(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, Executor lodEncodeExecutor, BooleanSupplier cancelled) {
                executionOrder.add(tile);
                if (tile.equals(preload0)) {
                    firstTileEntered.countDown();
                    try {
                        blockFirstTile.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return 64;
            }

            @Override
            public int generateTileTerrain(
                    String dimKey, OnDemandLodScheduler.TileCoord tile, OnDemandLodScheduler.TerrainGenMode mode,
                    Executor lodEncodeExecutor, BooleanSupplier shouldYield, BooleanSupplier cancelled) {
                return 0;
            }

            @Override
            public int activeNativeGenerationCount() {
                return 0;
            }

            @Override
            public double currentServerMspt() {
                return 10.0;
            }

            @Override
            public boolean isPlayerNearTile(UUID pid, String dimKey, int cx, int cz, int maxDist) {
                return playerId.equals(pid);
            }
        };

        OnDemandLodScheduler.Config singleThreadCfg = new OnDemandLodScheduler.Config(
                true, 128, true, 128, 1, "", 1, "", false,
                OnDemandLodScheduler.TerrainGenMode.FEATURES, 0, 1, "", true, 35.0, 128, 32);

        try (OnDemandLodScheduler scheduler = new OnDemandLodScheduler(singleThreadCfg, backend, 0L, 5L)) {
            long gen = scheduler.beginPreloadSession();
            assertEquals(2, scheduler.submitPreloadTiles(gen, "minecraft:overworld", List.of(preload0, preload1), false, 64));
            assertTrue(firstTileEntered.await(2, TimeUnit.SECONDS));

            // While preload0 is running and preload1 is pending, a live player submits playerTile
            assertEquals(1, scheduler.submitPlayerTiles(
                    playerId, "minecraft:overworld", playerTile.centerChunkX(), playerTile.centerChunkZ(), List.of(playerTile)));
            blockFirstTile.countDown();

            long deadline = System.currentTimeMillis() + 3_000L;
            while (executionOrder.size() < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(List.of(preload0, playerTile, preload1), executionOrder,
                    "Live player tile must jump ahead of queued preload tiles");
        }
    }
}
