package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.SharedBandwidthLimiter;
import dev.vox.lss.common.cdn.AnvilRegionReader;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.compat.V16CompatManager;
import dev.vox.lss.common.compat.WireDialectTracker;
import dev.vox.lss.common.processing.DiskReaderDiagnostics;
import dev.vox.lss.common.processing.ProcessingDiagnostics;
import dev.vox.lss.common.processing.TickDiagnostics;
import dev.vox.lss.paper.PaperChunkDiskReader;
import dev.vox.lss.paper.PaperCommands;
import dev.vox.lss.paper.PaperConfig;
import dev.vox.lss.paper.PaperOffThreadProcessor;
import dev.vox.lss.paper.PaperRequestProcessingService;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for Paper / Folia v22 on-demand LOD pipeline:
 * <ul>
 *   <li>Shared {@link AnvilRegionReader} 4 KiB header probing, external {@code .mcc} safety, and selective NBT decode;</li>
 *   <li>O(1) RAM {@link V22RegionStore#getPublishedTile8x8Mask} across active Deltas, compacted Bases, and restarts;</li>
 *   <li>{@link PaperMctgConfig} on-demand YAML loading, {@code CpuAffinityBinder} core fields, and {@code FULL_CHUNK} mode;</li>
 *   <li>{@link PaperOnDemandLodService} server-driven scheduling, proximity gating, native-gen own-load exclusion;</li>
 *   <li>{@link PaperOffscreenTerrainGen} custom-height (Tectonic) synthetic lighting, Anti-Xray glowing-ore masking, and {@code OffscreenWorldGenRegion} isolation.</li>
 * </ul>
 */
class PaperOnDemandLodTest {

    private static final String DIM_OVERWORLD = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
    private static final String DIM_NETHER = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");

    @BeforeAll
    static void bootstrapMc() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void mcaHeaderProbeHandlesMissingTruncatedCorruptAndValidTiles(@TempDir Path dir) throws Exception {
        Path missing = dir.resolve("r.0.0.mca");
        assertEquals(0L, PaperOnDemandLodService.readMcaTileExistenceMask(missing, 0, 0));
        assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.NEEDS_GENERATION,
                PaperOnDemandLodService.evaluateTileProbe(0L, ~0L, 0L, 0L));

        Path truncated = dir.resolve("r.1.0.mca");
        Files.write(truncated, new byte[1234]);
        assertEquals(0L, PaperOnDemandLodService.readMcaTileExistenceMask(truncated, 0, 0));

        Path corrupt = dir.resolve("r.2.0.mca");
        byte[] corruptBytes = new byte[8192];
        ByteBuffer cb = ByteBuffer.wrap(corruptBytes).order(ByteOrder.BIG_ENDIAN);
        cb.putInt(0, (1 << 8) | 1);
        cb.putInt(4, (2 << 8) | 0);
        cb.putInt(8, (5 << 8) | 1);
        Files.write(corrupt, corruptBytes);
        assertEquals(0L, PaperOnDemandLodService.readMcaTileExistenceMask(corrupt, 0, 0));

        Path valid = dir.resolve("r.0.0.mca");
        byte[] validFile = new byte[4096 * 4];
        ByteBuffer vb = ByteBuffer.wrap(validFile).order(ByteOrder.BIG_ENDIAN);
        vb.putInt(((17 << 5) | 9) << 2, (2 << 8) | 1);
        vb.putInt(((23 << 5) | 15) << 2, (3 << 8) | 1);
        Files.write(valid, validFile);

        long tile12Mask = PaperOnDemandLodService.readMcaTileExistenceMask(valid, 1, 2);
        long expectedMask = (1L << 9) | (1L << 63);
        assertEquals(expectedMask, tile12Mask);
        assertEquals(0L, PaperOnDemandLodService.readMcaTileExistenceMask(valid, 0, 0));

        assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.EXISTS_ON_DISK,
                PaperOnDemandLodService.evaluateTileProbe(0L, ~0L, 0L, tile12Mask));
        assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.NEEDS_GENERATION,
                PaperOnDemandLodService.evaluateTileProbe(expectedMask, ~0L, 0L, tile12Mask));
        assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.ALREADY_PUBLISHED,
                PaperOnDemandLodService.evaluateTileProbe(~0L, ~0L, 0L, tile12Mask));
        assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.SKIP,
                PaperOnDemandLodService.evaluateTileProbe(0L, 0L, 0L, tile12Mask));
    }

    @Test
    void mcaChunkPayloadReadAndNbtDecodeSupportsDeflateGzipAndRaw(@TempDir Path dir) throws Exception {
        Path mca = dir.resolve("r.0.0.mca");
        byte[] file = new byte[4096 * 5];
        ByteBuffer hdr = ByteBuffer.wrap(file).order(ByteOrder.BIG_ENDIAN);

        CompoundTag tagDeflate = new CompoundTag();
        tagDeflate.putString("Status", "minecraft:full");
        tagDeflate.putInt("xPos", 1);
        tagDeflate.put("sections", singleSectionList(1));
        writeChunkIntoSector(file, hdr, 1, 0, 2, 2, tagDeflate);

        CompoundTag tagGzip = new CompoundTag();
        tagGzip.putString("Status", "minecraft:full");
        tagGzip.putInt("xPos", 2);
        tagGzip.put("sections", singleSectionList(2));
        writeChunkIntoSector(file, hdr, 2, 0, 3, 1, tagGzip);

        CompoundTag tagRaw = new CompoundTag();
        tagRaw.putString("Status", "minecraft:full");
        tagRaw.putInt("xPos", 3);
        tagRaw.put("sections", singleSectionList(3));
        writeChunkIntoSector(file, hdr, 3, 0, 4, 3, tagRaw);

        Files.write(mca, file);

        try (FileChannel ch = FileChannel.open(mca, StandardOpenOption.READ)) {
            long size = ch.size();
            for (int x = 1; x <= 3; x++) {
                int loc = hdr.getInt(x << 2);
                var raw = AnvilRegionReader.readChunkFromChannel(ch, dir, size, loc, x, 0);
                assertNotNull(raw);
                CompoundTag decoded = PaperOnDemandLodService.decodeRawMcaChunk(raw);
                assertNotNull(decoded);
                assertEquals("minecraft:full", decoded.getString("Status"));
                var secs = decoded.getList("sections", Tag.TAG_COMPOUND);
                assertEquals(1, secs.size());
                assertEquals(x, secs.getCompound(0).getInt("Y"));
                assertFalse(decoded.contains("xPos"), "Non-whitelisted root tag must be skipped");
            }
        }
    }

    @Test
    void publishedTileMaskPersistsAcrossV22RegionStoreReload(@TempDir Path dir) throws Exception {
        var tile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0); // chunks [0..7] x [0..7]
        try (var store = new V22RegionStore(dir, 600L)) {
            var b0 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3);
            var b7 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(7, 7, -4, 19, true), 3);
            store.putDelta(DIM_OVERWORLD, 0, 0, b0);
            store.putDelta(DIM_OVERWORLD, 7, 7, b7);

            long mask = PaperOnDemandLodService.computePublishedTileMask(store, DIM_OVERWORLD, tile);
            assertEquals((1L << 0) | (1L << 63), mask);
            store.saveIndexIfDirty();
        }

        // Reopen fresh V22RegionStore -> index.bin / disk recovery MUST preserve both columns!
        try (var reopened = new V22RegionStore(dir, 600L)) {
            long reloadedMask = PaperOnDemandLodService.computePublishedTileMask(reopened, DIM_OVERWORLD, tile);
            assertEquals((1L << 0) | (1L << 63), reloadedMask);
        }
    }

    @Test
    void paperMctgConfigOnDemandDefaultsAffinityAndFullChunkRoundTrip() {
        PaperMctgConfig def = new PaperMctgConfig();
        assertTrue(def.onDemandLodEnabled);
        assertEquals(256, def.maxClientRequestedDistanceChunks);
        assertTrue(def.diskConvertEnabled);
        assertEquals(256, def.diskConvertMaxDistanceChunks);
        assertEquals(2, def.diskReadThreads);
        assertEquals("", def.diskReadCpuCores);
        assertEquals(2, def.lodGenerateThreads);
        assertEquals("", def.lodGenerateCpuCores);
        assertTrue(def.terrainGenEnabled);
        assertEquals(OnDemandLodScheduler.TerrainGenMode.FEATURES, def.terrainGenMode);
        assertEquals(128, def.terrainGenMaxDistanceChunks);
        assertEquals(2, def.terrainGenThreads);
        assertEquals("", def.terrainGenCpuCores);
        assertTrue(def.prioritizeNativeTerrainGen);
        assertEquals(35.0, def.terrainGenPauseAboveMspt);

        PaperMctgConfig custom = new PaperMctgConfig();
        custom.enabled = true;
        custom.diskReadCpuCores = "8-9";
        custom.lodGenerateCpuCores = "10-13";
        custom.terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK;
        custom.terrainGenCpuCores = "14,15";
        custom.terrainGenPauseAboveMspt = 42.5;

        PaperMctgConfig parsed = PaperMctgConfig.fromYaml(custom.toYaml());
        assertEquals("8-9", parsed.diskReadCpuCores);
        assertEquals("10-13", parsed.lodGenerateCpuCores);
        assertEquals(OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, parsed.terrainGenMode);
        assertEquals("14,15", parsed.terrainGenCpuCores);
        assertEquals(42.5, parsed.terrainGenPauseAboveMspt);

        OnDemandLodScheduler.Config schedCfg = parsed.toOnDemandConfig();
        assertEquals(OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, schedCfg.terrainGenMode());
        assertEquals("8-9", schedCfg.diskReadCpuCores());
        assertEquals("10-13", schedCfg.lodGenerateCpuCores());
        assertEquals("14,15", schedCfg.terrainGenCpuCores());
    }

    @Test
    void serviceEnforcesAuthoritativeProximityAndExcludesOwnFullChunkLoads(@TempDir Path dir) {
        PaperMctgConfig cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;

        MinecraftServer nms = mock(MinecraftServer.class);
        when(nms.getAllLevels()).thenReturn(List.of());
        when(nms.getAverageTickTimeNanos()).thenReturn(18_500_000L);

        try (var store = new V22RegionStore(dir, 600L);
             var svc = new PaperOnDemandLodService(
                     null, cfg, store, null, null, () -> nms, () -> null, () -> {})) {
            assertEquals(18.5, svc.currentServerMspt(), 0.01);

            UUID player = UUID.randomUUID();
            assertFalse(svc.isPlayerNearTile(player, DIM_OVERWORLD, 0, 0, 128));

            svc.updatePlayerPosition(player, DIM_OVERWORLD, 10, -20);
            assertTrue(svc.isPlayerNearTile(player, DIM_OVERWORLD, 10 + 128, -20 - 128, 128));
            assertFalse(svc.isPlayerNearTile(player, DIM_OVERWORLD, 10 + 129, -20, 128));
            assertFalse(svc.isPlayerNearTile(player, DIM_NETHER, 10, -20, 128));

            svc.removePlayer(player);
            assertFalse(svc.isPlayerNearTile(player, DIM_OVERWORLD, 10, -20, 128));

            assertEquals(0, svc.activeNativeGenerationCount());
            svc.onOwnFullChunkStart(DIM_OVERWORLD, 50, 60);
            svc.recordChunkLoadEvent(DIM_OVERWORLD, 50, 60, true);
            assertEquals(0, svc.activeNativeGenerationCount(),
                    "Own FULL_CHUNK load MUST NOT self-trigger native generation throttling");
            svc.onOwnFullChunkEnd(DIM_OVERWORLD, 50, 60);

            svc.recordChunkLoadEvent(DIM_OVERWORLD, 99, 99, false);
            assertEquals(0, svc.activeNativeGenerationCount());

            svc.recordChunkLoadEvent(DIM_OVERWORLD, 99, 99, true);
            assertTrue(svc.activeNativeGenerationCount() > 0);
        }
    }

    @Test
    void schedulerWiringDispatchesDiskConvertAndTerrainGenThroughService(@TempDir Path dir) throws Exception {
        PaperMctgConfig cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.diskConvertEnabled = true;
        cfg.terrainGenEnabled = true;
        cfg.terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FEATURES;
        cfg.diskReadThreads = 1;
        cfg.lodGenerateThreads = 1;
        cfg.terrainGenThreads = 1;

        var diskTile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);
        var genTile = new OnDemandLodScheduler.TileCoord(0, 0, 1, 0);
        var diskDone = new CountDownLatch(1);
        var genDone = new CountDownLatch(1);
        var diskCalls = new AtomicInteger();
        var genCalls = new AtomicInteger();
        UUID player = UUID.randomUUID();

        OnDemandLodScheduler.PlatformBackend stubBackend = new OnDemandLodScheduler.PlatformBackend() {
            @Override
            public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                if (tile.equals(diskTile)) return TileProbeResult.EXISTS_ON_DISK;
                if (tile.equals(genTile)) return TileProbeResult.NEEDS_GENERATION;
                return TileProbeResult.ALREADY_PUBLISHED;
            }

            @Override
            public int convertTileFromDisk(String dimKey, OnDemandLodScheduler.TileCoord tile, Executor ex, BooleanSupplier c) {
                diskCalls.incrementAndGet();
                diskDone.countDown();
                return 64;
            }

            @Override
            public int generateTileTerrain(String dimKey, OnDemandLodScheduler.TileCoord tile,
                                           OnDemandLodScheduler.TerrainGenMode mode, Executor ex,
                                           BooleanSupplier y, BooleanSupplier c) {
                genCalls.incrementAndGet();
                genDone.countDown();
                return 64;
            }

            @Override public int activeNativeGenerationCount() { return 0; }
            @Override public double currentServerMspt() { return 5.0; }
            @Override public boolean isPlayerNearTile(UUID pid, String dk, int cx, int cz, int maxD) { return player.equals(pid); }
        };

        try (var store = new V22RegionStore(dir, 600L);
             var svc = new PaperOnDemandLodService(
                     null, cfg, store, null, null, () -> null, () -> null, () -> {}, stubBackend)) {
            int accepted = svc.scheduleAroundPlayer(player, DIM_OVERWORLD, 8, 4, 32);
            assertTrue(accepted >= 2);
            assertTrue(diskDone.await(5, TimeUnit.SECONDS));
            assertTrue(genDone.await(5, TimeUnit.SECONDS));
            assertEquals(1, diskCalls.get());
            assertEquals(1, genCalls.get());
        }
    }

    @Test
    void offscreenProtoExtractionSupportsCustomBuildHeightLightingAndExtraHiddenMask() {
        LevelHeightAccessor customHeight = LevelHeightAccessor.create(-128, 512);
        MappedRegistry<Biome> biomeReg = createPlainsBiomeRegistry();

        ProtoChunk proto = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, customHeight, biomeReg, null);
        proto.setBlockState(new BlockPos(2, 351, 3), Blocks.GRASS_BLOCK.defaultBlockState(), false);
        proto.setBlockState(new BlockPos(4, 340, 5), Blocks.LAVA.defaultBlockState(), false);
        proto.setBlockState(new BlockPos(1, -100, 1), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(), false);

        var extracted = PaperOffscreenTerrainGen.extractProtoColumn(
                null, proto, null, Set.of(Blocks.DEEPSLATE_DIAMOND_ORE), customHeight.getMinSection(), true);

        assertEquals(21, extracted.topOpaqueSy());
        var sec22 = extracted.sections().stream().filter(s -> s.sectionY() == 22).findFirst().orElse(null);
        assertNotNull(sec22);
        assertNull(sec22.blocks());
        assertEquals(15, getNibble(sec22.skyLight(), 2, 0, 3));

        var sec21 = extracted.sections().stream().filter(s -> s.sectionY() == 21).findFirst().orElseThrow();
        assertEquals(0, getNibble(sec21.skyLight(), 2, 15, 3));
        assertEquals(0, getNibble(sec21.skyLight(), 2, 14, 3));
        assertEquals(15, getNibble(sec21.skyLight(), 0, 14, 0));
        assertEquals(15, getNibble(sec21.blockLight(), 4, 4, 5));

        var secNeg7 = extracted.sections().stream().filter(s -> s.sectionY() == -7).findFirst().orElseThrow();
        assertEquals(Blocks.DEEPSLATE.defaultBlockState(), secNeg7.blocks()[(12 << 8) | (1 << 4) | 1]);
    }

    @Test
    void commandsDisplayOnDemandLodStatusInMctgStatusAndDiag(@TempDir Path dir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FEATURES;
        cfg.diskReadCpuCores = "0";
        cfg.lodGenerateCpuCores = "1";
        cfg.terrainGenCpuCores = "2";

        try (var store = new V22RegionStore(dir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.isConnected()).thenReturn(true);
            var publisher = new PaperYBandPublisher(null, cfg, store, pipeline, tunnel, Set.of(), () -> null, () -> {});
            try (var onDemand = new PaperOnDemandLodService(
                    null, cfg, store, tunnel, publisher, () -> null, () -> null, () -> {})) {
                var module = new MctgPaperModule(mock(org.bukkit.plugin.java.JavaPlugin.class));
                for (var entry : Map.of(
                        "config", cfg,
                        "regionStore", store,
                        "pipeline", pipeline,
                        "tunnel", tunnel,
                        "publisher", publisher,
                        "onDemandService", onDemand).entrySet()) {
                    var f = MctgPaperModule.class.getDeclaredField(entry.getKey());
                    f.setAccessible(true);
                    f.set(module, entry.getValue());
                }

                var ctor = PaperCommands.class.getDeclaredConstructor(Supplier.class, Supplier.class, Supplier.class);
                ctor.setAccessible(true);
                var service = mock(PaperRequestProcessingService.class);
                var offThread = mock(PaperOffThreadProcessor.class);
                when(offThread.getDiagnostics()).thenReturn(new ProcessingDiagnostics());
                doReturn(offThread).when(service).getOffThreadProcessor();
                var diskReader = mock(PaperChunkDiskReader.class);
                when(diskReader.getDiag()).thenReturn(new DiskReaderDiagnostics());
                when(diskReader.getDiagnostics()).thenReturn("idle");
                when(service.getDiskReader()).thenReturn(diskReader);
                when(service.getBandwidthLimiter()).thenReturn(new SharedBandwidthLimiter(1024));
                when(service.getV16CompatManager()).thenReturn(new V16CompatManager());
                when(service.getDialectTracker()).thenReturn(new WireDialectTracker());
                when(service.getTickDiagnostics()).thenReturn("tick");
                when(service.getTickDiag()).thenReturn(new TickDiagnostics());
                when(service.getPlayers()).thenReturn(Map.of());

                var commands = ctor.newInstance(
                        (Supplier<?>) () -> service,
                        (Supplier<?>) PaperConfig::new,
                        (Supplier<?>) () -> module);

                List<String> msgs = new ArrayList<>();
                CommandSender op = mock(CommandSender.class);
                when(op.isOp()).thenReturn(true);
                doAnswer(inv -> { msgs.add(inv.getArgument(0)); return null; }).when(op).sendMessage(anyString());

                assertTrue(commands.onCommand(op, null, "lsslod", new String[]{"mctg", "status"}));
                assertEquals(1, msgs.size());
                assertTrue(msgs.getFirst().contains("onDemand=[enabled=true, mode=FEATURES"), msgs.getFirst());
                assertTrue(msgs.getFirst().contains("cores=disk:"), msgs.getFirst());

                msgs.clear();
                assertTrue(commands.onCommand(op, null, "lsslod", new String[]{"diag"}));
                assertTrue(msgs.stream().anyMatch(m -> m.startsWith("OnDemandLOD: enabled=true, mode=FEATURES")));
            }
        }
    }

    @Test
    void onlyIfColumnAbsentPreservesLiveEditsAcrossDetachedOnDemandCommits(@TempDir Path dir) {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "policyhash000003");

        try (var store = new V22RegionStore(dir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());
            var publisher = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {});

            BlockState[] liveBlocks = new BlockState[4096];
            Arrays.fill(liveBlocks, Blocks.AIR.defaultBlockState());
            liveBlocks[0] = Blocks.DIAMOND_BLOCK.defaultBlockState();
            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            var liveSec = List.of(new PaperYBandPublisher.DetachedSection(0, liveBlocks, biomes, null, null));

            assertTrue(publisher.encodeAndCommitDetached(
                    policy, DIM_OVERWORLD, 4, 5, -4, 19, true, liveSec, false));
            long liveHash = store.snapshotRegion(DIM_OVERWORLD, 0, 0).deltaHashes64()[0];

            BlockState[] staleBlocks = new BlockState[4096];
            Arrays.fill(staleBlocks, Blocks.AIR.defaultBlockState());
            staleBlocks[0] = Blocks.DIRT.defaultBlockState();
            var staleSec = List.of(new PaperYBandPublisher.DetachedSection(0, staleBlocks, biomes, null, null));

            assertFalse(publisher.encodeAndCommitDetached(
                    policy, DIM_OVERWORLD, 4, 5, -4, 19, true, staleSec, true),
                    "Background on-demand commit MUST NOT overwrite an existing live column");
            assertEquals(liveHash, store.snapshotRegion(DIM_OVERWORLD, 0, 0).deltaHashes64()[0]);

            assertTrue(publisher.encodeAndCommitDetached(
                    policy, DIM_OVERWORLD, 6, 7, -4, 19, true, staleSec, true));
        }
    }

    @Test
    void offscreenWorldGenRegionIsolatesBlockWritesAndEntitiesFromLiveServerLevel() throws Exception {
        Class<?> regionCls = PaperOffscreenTerrainGen.OffscreenWorldGenRegion.class;
        assertEquals(net.minecraft.server.level.WorldGenRegion.class, regionCls.getSuperclass());
        assertNotNull(regionCls.getDeclaredMethod("setBlock", BlockPos.class, BlockState.class, int.class, int.class));
        assertNotNull(regionCls.getDeclaredMethod("addFreshEntity", net.minecraft.world.entity.Entity.class));

        LevelHeightAccessor height = LevelHeightAccessor.create(-64, 384);
        MappedRegistry<Biome> biomeReg = createPlainsBiomeRegistry();
        ProtoChunk centerProto = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, height, biomeReg, null);

        ServerLevel mockLevel = mock(ServerLevel.class);
        var mockChunkSource = mock(net.minecraft.server.level.ServerChunkCache.class);
        var mockRandomState = mock(net.minecraft.world.level.levelgen.RandomState.class);
        var mockRandomFactory = mock(net.minecraft.world.level.levelgen.PositionalRandomFactory.class);
        var mockDimType = mock(net.minecraft.world.level.dimension.DimensionType.class);
        when(mockDimType.minY()).thenReturn(-64);
        when(mockDimType.height()).thenReturn(384);
        when(mockLevel.getSeed()).thenReturn(42L);
        when(mockLevel.getLevelData()).thenReturn(mock(net.minecraft.world.level.storage.ServerLevelData.class));
        when(mockLevel.getChunkSource()).thenReturn(mockChunkSource);
        when(mockChunkSource.randomState()).thenReturn(mockRandomState);
        when(mockRandomState.getOrCreateRandomFactory(any())).thenReturn(mockRandomFactory);
        when(mockRandomFactory.at(any(BlockPos.class)))
                .thenReturn(net.minecraft.util.RandomSource.create(42L));
        when(mockLevel.dimensionType()).thenReturn(mockDimType);
        when(mockLevel.getDifficulty()).thenReturn(net.minecraft.world.Difficulty.NORMAL);
        when(mockLevel.getDayTime()).thenReturn(6000L);
        when(mockLevel.getMoonBrightness()).thenReturn(0.5f);

        var holderCtor = Class.forName(
                        "dev.vox.lss.paper.mctg.PaperOffscreenTerrainGen$TransientChunkHolder")
                .getDeclaredConstructor(ProtoChunk.class);
        holderCtor.setAccessible(true);
        var holder = (net.minecraft.server.level.GenerationChunkHolder) holderCtor.newInstance(centerProto);
        var cache = net.minecraft.util.StaticCache2D.create(0, 0, 0, (x, z) -> holder);
        var stepField = PaperOffscreenTerrainGen.class.getDeclaredField("OFFSCREEN_SURFACE_STEP");
        stepField.setAccessible(true);
        var surfaceStep = (net.minecraft.world.level.chunk.status.ChunkStep) stepField.get(null);

        var region = new PaperOffscreenTerrainGen.OffscreenWorldGenRegion(
                mockLevel, cache, surfaceStep, centerProto, Map.of(ChunkPos.asLong(0, 0), centerProto),
                height, biomeReg, 0);
        clearInvocations(mockLevel);

        BlockPos inBounds = new BlockPos(3, 64, 4);
        assertTrue(region.setBlock(inBounds, Blocks.OAK_LOG.defaultBlockState(), 3));
        assertEquals(Blocks.OAK_LOG.defaultBlockState(), centerProto.getBlockState(inBounds));
        verify(mockLevel, never()).onBlockStateChange(any(), any(), any());
        assertFalse(region.addFreshEntity(mock(net.minecraft.world.entity.Entity.class)));
        verify(mockLevel, never()).addFreshEntity(any());

        Path src = Path.of("src/main/java/dev/vox/lss/paper/mctg/PaperOffscreenTerrainGen.java");
        if (Files.exists(src)) {
            assertFalse(Files.readString(src, StandardCharsets.UTF_8).contains("new WorldGenRegion("));
        }
    }

    @Test
    void externalMccRejectsSymlinkAndOversizedFileAndSelectiveNbtSkipsHugeUnrelatedTags(@TempDir Path dir)
            throws Exception {
        CompoundTag validChunk = new CompoundTag();
        validChunk.putString("Status", "minecraft:full");
        validChunk.put("sections", singleSectionList(0));
        byte[] validCompressed = deflateNbt(validChunk);

        Path symlinkTarget = dir.resolve("real-target.mcc");
        Files.write(symlinkTarget, validCompressed);
        Path symlinkMcc = dir.resolve("c.0.0.mcc");
        Files.createSymbolicLink(symlinkMcc, symlinkTarget);

        Path oversizedMcc = dir.resolve("c.1.0.mcc");
        try (FileChannel ov = FileChannel.open(oversizedMcc,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ov.write(ByteBuffer.wrap(new byte[]{1}), PaperOnDemandLodService.MAX_CHUNK_COMPRESSED_BYTES + 1024L);
        }

        Path validMcc = dir.resolve("c.2.0.mcc");
        Files.write(validMcc, validCompressed);

        assertNull(AnvilRegionReader.readBoundedRegularFile(symlinkMcc, 4096));
        assertNull(AnvilRegionReader.readBoundedRegularFile(validMcc, validCompressed.length - 1));
        assertArrayEquals(validCompressed, AnvilRegionReader.readBoundedRegularFile(validMcc, validCompressed.length));

        CompoundTag heavyUnrelated = new CompoundTag();
        heavyUnrelated.putString("Status", "minecraft:full");
        heavyUnrelated.put("sections", singleSectionList(4));
        heavyUnrelated.putByteArray("Entities", new byte[64 * 1024]);
        heavyUnrelated.putString("HugeCustomModTag", "X".repeat(32_000));

        var rawHeavy = new AnvilRegionReader.RawChunkData(0, 0, 2, deflateNbt(heavyUnrelated));
        CompoundTag selective = PaperOnDemandLodService.decodeRawMcaChunk(rawHeavy, 8192L);
        assertNotNull(selective);
        assertEquals("minecraft:full", selective.getString("Status"));
        assertFalse(selective.contains("Entities"));
        assertFalse(selective.contains("HugeCustomModTag"));

        var customVerRaw = new AnvilRegionReader.RawChunkData(
                0, 0, net.minecraft.world.level.chunk.storage.RegionFileVersion.VERSION_CUSTOM.getId(), validCompressed);
        assertNull(PaperOnDemandLodService.decodeRawMcaChunk(customVerRaw));
    }

    @Test
    void extractProtoColumnMasksGlowingOresBeforeEmissiveBlockLight() throws Exception {
        LevelHeightAccessor height = LevelHeightAccessor.create(-64, 384);
        MappedRegistry<Biome> biomeReg = createPlainsBiomeRegistry();

        var regAccess = mock(net.minecraft.core.RegistryAccess.class);
        when(regAccess.registryOrThrow(Registries.BIOME)).thenReturn(biomeReg);
        var maskedLevel = mock(ServerLevel.class);
        when(maskedLevel.registryAccess()).thenReturn(regAccess);
        when(maskedLevel.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);

        var worldCfg = mock(io.papermc.paper.configuration.WorldConfiguration.class);
        worldCfg.anticheat = mock(io.papermc.paper.configuration.WorldConfiguration.Anticheat.class);
        worldCfg.anticheat.antiXray = mock(io.papermc.paper.configuration.WorldConfiguration.Anticheat.AntiXray.class);
        worldCfg.anticheat.antiXray.enabled = true;
        worldCfg.anticheat.antiXray.maxBlockHeight = 64;
        worldCfg.anticheat.antiXray.hiddenBlocks = List.of(Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE);
        when(maskedLevel.paperConfig()).thenReturn(worldCfg);

        var settings = mock(PaperConfig.class);
        when(settings.xrayObfuscation()).thenReturn("auto");
        var mgrClass = dev.vox.lss.paper.PaperXrayMaskManager.class;
        var activate = mgrClass.getDeclaredMethod("activate", dev.vox.lss.common.config.ServerConfigBase.class);
        activate.setAccessible(true);
        var deactivate = mgrClass.getDeclaredMethod("deactivate", mgrClass);
        deactivate.setAccessible(true);
        Object owner = activate.invoke(null, settings);
        try {
            var maskEntry = dev.vox.lss.paper.PaperXrayMaskManager.entryForActive(maskedLevel);
            assertNotNull(maskEntry);

            var litRedstoneOre = Blocks.REDSTONE_ORE.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.RedStoneOreBlock.LIT, true);
            ProtoChunk proto = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, height, biomeReg, null);
            proto.setBlockState(new BlockPos(0, 16, 0), Blocks.STONE.defaultBlockState(), false);
            proto.setBlockState(new BlockPos(1, 16, 0), Blocks.STONE.defaultBlockState(), false);
            proto.setBlockState(new BlockPos(3, 16, 4), litRedstoneOre, false);
            proto.setBlockState(new BlockPos(8, 16, 8), Blocks.LAVA.defaultBlockState(), false);
            proto.setBlockState(new BlockPos(0, 0, 0), Blocks.STONE.defaultBlockState(), false);
            proto.setBlockState(new BlockPos(1, 0, 0), Blocks.STONE.defaultBlockState(), false);
            proto.setBlockState(new BlockPos(2, 5, 2), litRedstoneOre, false);

            var extracted = PaperOffscreenTerrainGen.extractProtoColumn(
                    maskedLevel, proto, maskEntry, Set.of(Blocks.GLOWSTONE), height.getMinSection(), true);

            var sec1 = extracted.sections().stream().filter(s -> s.sectionY() == 1).findFirst().orElseThrow();
            assertEquals(Blocks.STONE.defaultBlockState(), sec1.blocks()[(0 << 8) | (4 << 4) | 3]);
            assertEquals(0, getNibble(sec1.blockLight(), 3, 0, 4),
                    "Hidden lit redstone ore MUST NOT leak emissive blockLight");
            assertEquals(15, getNibble(sec1.blockLight(), 8, 0, 8));

            var sec0 = extracted.sections().stream().filter(s -> s.sectionY() == 0).findFirst().orElseThrow();
            assertNull(sec0.blockLight(), "Section whose only glowing block was hidden MUST have null blockLight");
        } finally {
            deactivate.invoke(null, owner);
        }
    }

    @Test
    void generateTileTerrainSkipsMcaPublishedOutOfBorderAndLoadedChunks(@TempDir Path dir) throws Exception {
        Path regionDir = dir.resolve("region");
        Files.createDirectories(regionDir);

        Path mcaPath = regionDir.resolve("r.0.0.mca");
        byte[] mcaBytes = new byte[4096 * 4];
        ByteBuffer hdr = ByteBuffer.wrap(mcaBytes).order(ByteOrder.BIG_ENDIAN);
        CompoundTag fullTag = new CompoundTag();
        fullTag.putString("Status", "minecraft:full");
        fullTag.put("sections", singleSectionList(0));
        writeChunkIntoSector(mcaBytes, hdr, 1, 0, 2, 2, fullTag);
        writeChunkIntoSector(mcaBytes, hdr, 2, 0, 3, 2, fullTag);
        Files.write(mcaPath, mcaBytes);

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;

        Path storeDir = dir.resolve("v22-store");
        try (var store = new V22RegionStore(storeDir, 600L)) {
            var id = new CdnIdentity("mctg", "paper", "world", 1L, "policyhash000005");
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of("minecraft:overworld", "off"));
            var ns = new SubServerTunnelService.PublicationNamespace(store.currentEpoch(), id);

            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.publicationNamespace()).thenReturn(ns);
            var publisher = mock(PaperYBandPublisher.class);
            when(publisher.isStorageWriteHalted()).thenReturn(false);
            when(publisher.verifyActivePolicyForLevel(any())).thenReturn(
                    new PaperYBandPublisher.VerifiedPolicy(policy, null));

            var worldBorder = mock(net.minecraft.world.level.border.WorldBorder.class);
            when(worldBorder.isWithinBounds(any(ChunkPos.class))).thenAnswer(inv -> {
                ChunkPos p = inv.getArgument(0);
                return p.x >= 0 && p.x < 6 && p.z >= 0 && p.z < 8;
            });

            var craftWorld = mock(org.bukkit.craftbukkit.CraftWorld.class);
            when(craftWorld.getWorldFolder()).thenReturn(dir.toFile());
            var level = mock(ServerLevel.class);
            when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
            when(level.getWorldBorder()).thenReturn(worldBorder);
            when(level.getWorld()).thenReturn(craftWorld);
            when(level.getChunkSource()).thenThrow(new AssertionError("Off-thread getChunkSource() forbidden"));

            var nms = mock(MinecraftServer.class);
            when(nms.getAllLevels()).thenReturn(List.of(level));

            var mockOffscreenGen = mock(PaperOffscreenTerrainGen.class);
            var capturedSkipMask = new AtomicLong(0L);
            when(mockOffscreenGen.generateTile(
                    eq(level), eq(DIM_OVERWORLD), any(), any(), eq(policy), any(),
                    anyLong(), any(), any(), any(), any())).thenAnswer(inv -> {
                capturedSkipMask.set(inv.getArgument(6));
                PaperOffscreenTerrainGen.ChunkLoadedPredicate pred = inv.getArgument(7);
                assertTrue(pred.isLoaded(3, 0));
                assertFalse(pred.isLoaded(4, 0));
                return 12;
            });

            var tile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);
            try (var svc = new PaperOnDemandLodService(
                    null, cfg, store, tunnel, publisher, () -> nms, () -> policy, () -> {}, null, mockOffscreenGen)) {
                store.putDelta(DIM_OVERWORLD, 0, 0,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3));
                svc.recordChunkLoaded(DIM_OVERWORLD, 3, 0);

                int generated = svc.generateTileTerrain(
                        DIM_OVERWORLD, tile, OnDemandLodScheduler.TerrainGenMode.FEATURES,
                        Runnable::run, () -> false, () -> false);
                assertEquals(12, generated);
                verify(publisher, times(1)).markDirty(level, 3, 0);

                long skip = capturedSkipMask.get();
                assertTrue((skip & (1L << 0)) != 0L, "Published chunk (0,0) must be skipped");
                assertTrue((skip & (1L << 1)) != 0L, ".mca chunk (1,0) must be skipped");
                assertTrue((skip & (1L << 2)) != 0L, ".mca chunk (2,0) must be skipped");
                assertTrue((skip & (1L << 3)) != 0L, "Loaded chunk (3,0) must be skipped");
                assertEquals(0L, skip & (1L << 4), "Unpublished in-border chunk (4,0) must NOT be skipped");
            }
        }
    }

    @Test
    void convertTileFromDiskCommitsColdMcaBatchDirectlyToV22BaseWithoutColdDeltasAndProtectsLive(@TempDir Path dir)
            throws Exception {
        Path regionDir = dir.resolve("region");
        Files.createDirectories(regionDir);

        Path mcaPath = regionDir.resolve("r.0.0.mca");
        byte[] mcaBytes = new byte[4096 * 6];
        ByteBuffer hdr = ByteBuffer.wrap(mcaBytes).order(ByteOrder.BIG_ENDIAN);

        CompoundTag stoneSection = new CompoundTag();
        stoneSection.putByte("Y", (byte) 0);
        CompoundTag blockStates = new CompoundTag();
        ListTag palette = new ListTag();
        CompoundTag stoneEntry = new CompoundTag();
        stoneEntry.putString("Name", "minecraft:stone");
        palette.add(stoneEntry);
        blockStates.put("palette", palette);
        stoneSection.put("block_states", blockStates);
        ListTag sections = new ListTag();
        sections.add(stoneSection);

        CompoundTag fullChunkTag = new CompoundTag();
        fullChunkTag.putString("Status", "minecraft:full");
        fullChunkTag.put("sections", sections);

        // 4 chunks in tile (0, 0): (0,0), (1,0), (2,0), (3,0)
        writeChunkIntoSector(mcaBytes, hdr, 0, 0, 2, 2, fullChunkTag);
        writeChunkIntoSector(mcaBytes, hdr, 1, 0, 3, 2, fullChunkTag);
        writeChunkIntoSector(mcaBytes, hdr, 2, 0, 4, 2, fullChunkTag);
        writeChunkIntoSector(mcaBytes, hdr, 3, 0, 5, 2, fullChunkTag);
        Files.write(mcaPath, mcaBytes);

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.compactDeltaThreshold = 64;

        var id = new CdnIdentity("mctg", "paper", "world", 1L, "policyhash000006");
        Path storeDir = dir.resolve("v22-store");
        try (var store = cfg.createRegionStore(storeDir, id);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of("minecraft:overworld", "off"));
            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.publicationNamespace()).thenReturn(
                    new SubServerTunnelService.PublicationNamespace(store.currentEpoch(), id));

            try (var publisher = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                // Pre-existing live Delta at (2, 0) MUST NOT be overwritten
                BlockState[] diamondBlocks = new BlockState[4096];
                Arrays.fill(diamondBlocks, Blocks.AIR.defaultBlockState());
                diamondBlocks[0] = Blocks.DIAMOND_BLOCK.defaultBlockState();
                String[] biomes = new String[64];
                Arrays.fill(biomes, "minecraft:plains");
                assertTrue(publisher.encodeAndCommitDetached(
                        policy, DIM_OVERWORLD, 2, 0, -4, 19, true,
                        List.of(new PaperYBandPublisher.DetachedSection(0, diamondBlocks, biomes, null, null)),
                        false));
                long liveHash20 = store.snapshotRegion(DIM_OVERWORLD, 0, 0).deltaHashes64()[0];

                // Live dirty mutation on (3, 0) MUST be protected from cold .mca batch overwrite
                pipeline.markDirty(DIM_OVERWORLD, 3, 0);

                MappedRegistry<Biome> biomeReg = createPlainsBiomeRegistry();
                var regAccess = mock(net.minecraft.core.RegistryAccess.class);
                when(regAccess.registryOrThrow(Registries.BIOME)).thenReturn(biomeReg);
                var dimType = mock(net.minecraft.world.level.dimension.DimensionType.class);
                when(dimType.hasSkyLight()).thenReturn(true);
                var worldBorder = mock(net.minecraft.world.level.border.WorldBorder.class);
                when(worldBorder.isWithinBounds(any(ChunkPos.class))).thenReturn(true);
                var craftWorld = mock(org.bukkit.craftbukkit.CraftWorld.class);
                when(craftWorld.getWorldFolder()).thenReturn(dir.toFile());

                var level = mock(ServerLevel.class);
                when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
                when(level.registryAccess()).thenReturn(regAccess);
                when(level.dimensionType()).thenReturn(dimType);
                when(level.getMinSection()).thenReturn(-4);
                when(level.getMaxSection()).thenReturn(20);
                when(level.getWorldBorder()).thenReturn(worldBorder);
                when(level.getWorld()).thenReturn(craftWorld);

                var nms = mock(MinecraftServer.class);
                when(nms.getAllLevels()).thenReturn(List.of(level));

                // Spy publisher only to return verified policy without PaperXrayMaskManager worldConfig setup
                var pubSpy = spy(publisher);
                doReturn(new PaperYBandPublisher.VerifiedPolicy(policy, null))
                        .when(pubSpy).verifyActivePolicyForLevel(level);

                var tile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);
                try (var svc = new PaperOnDemandLodService(
                        null, cfg, store, tunnel, pubSpy, () -> nms, () -> policy, () -> {})) {
                    int converted = svc.convertTileFromDisk(
                            DIM_OVERWORLD, tile, Runnable::run, () -> false);
                    assertTrue(converted >= 2, "Should convert cold chunks (0,0) and (1,0)");

                    var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                    assertNotNull(snap);
                    assertNotEquals(0L, snap.baseHash64(),
                            "Cold .mca batch MUST commit directly to a 16x16 .v22r Base file");
                    assertEquals(1, snap.deltaIndices().length,
                            "ZERO cold .v22c Delta files should be created; only pre-existing live delta (2,0) remains");
                    assertEquals(CdnUrlSchema.localChunkIndex(2, 0), snap.deltaIndices()[0] & 0xFF);
                    assertEquals(liveHash20, snap.deltaHashes64()[0]);

                    byte[] baseBytes = store.readBlobBytes(V22Codec.KIND_BASE, DIM_OVERWORLD, 0, 0, snap.baseHash64());
                    assertNotNull(baseBytes);
                    V22Codec.BasePayload decodedBase = V22Codec.decodeBase(baseBytes, snap.baseHash64());
                    assertTrue(decodedBase.isColumnPresent(CdnUrlSchema.localChunkIndex(0, 0)));
                    assertTrue(decodedBase.isColumnPresent(CdnUrlSchema.localChunkIndex(1, 0)));
                    assertFalse(decodedBase.isColumnPresent(CdnUrlSchema.localChunkIndex(3, 0)),
                            "Live-dirty column (3,0) MUST NOT be overwritten by cold .mca batch");
                }
            }
        }
    }

    @Test
    void protoChunkTerrainReadyStatusesConvertWithSkylightAndNonFullMcaMaskBreaks30sLoop(@TempDir Path dir)
            throws Exception {
        // 1. S-P0-1 & S-P1-4: .mca containing unlit SURFACE (0,0), unlit FEATURES (1,0), early NOISE (2,0), early EMPTY (3,0)
        Path regionDir = dir.resolve("region");
        Files.createDirectories(regionDir);

        Path mcaPath = regionDir.resolve("r.0.0.mca");
        byte[] mcaBytes = new byte[4096 * 6];
        ByteBuffer hdr = ByteBuffer.wrap(mcaBytes).order(ByteOrder.BIG_ENDIAN);

        CompoundTag stoneSection = new CompoundTag();
        stoneSection.putByte("Y", (byte) 0);
        CompoundTag blockStates = new CompoundTag();
        ListTag palette = new ListTag();
        CompoundTag stoneEntry = new CompoundTag();
        stoneEntry.putString("Name", "minecraft:stone");
        palette.add(stoneEntry);
        blockStates.put("palette", palette);
        stoneSection.put("block_states", blockStates);
        ListTag terrainSections = new ListTag();
        terrainSections.add(stoneSection);

        CompoundTag surfaceChunk = new CompoundTag();
        surfaceChunk.putString("Status", "minecraft:surface");
        surfaceChunk.put("sections", terrainSections.copy());

        CompoundTag featuresChunk = new CompoundTag();
        featuresChunk.putString("Status", "minecraft:features");
        featuresChunk.put("sections", terrainSections.copy());

        CompoundTag noiseProto = new CompoundTag();
        noiseProto.putString("Status", "minecraft:noise");
        noiseProto.put("sections", singleSectionList(0));

        CompoundTag emptyProto = new CompoundTag();
        emptyProto.putString("Status", "minecraft:empty");
        emptyProto.put("sections", singleSectionList(0));

        writeChunkIntoSector(mcaBytes, hdr, 0, 0, 2, 2, surfaceChunk);
        writeChunkIntoSector(mcaBytes, hdr, 1, 0, 3, 2, featuresChunk);
        writeChunkIntoSector(mcaBytes, hdr, 2, 0, 4, 2, noiseProto);
        writeChunkIntoSector(mcaBytes, hdr, 3, 0, 5, 2, emptyProto);
        Files.write(mcaPath, mcaBytes);

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;

        var id = new CdnIdentity("mctg", "paper-proto", "world-proto", 1L, "policyhash000077");
        try (var store = cfg.createRegionStore(dir.resolve("v22-store-proto"), id);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of("minecraft:overworld", "off"));
            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.publicationNamespace()).thenReturn(
                    new SubServerTunnelService.PublicationNamespace(store.currentEpoch(), id));

            MappedRegistry<Biome> biomeReg = createPlainsBiomeRegistry();
            var regAccess = mock(net.minecraft.core.RegistryAccess.class);
            when(regAccess.registryOrThrow(Registries.BIOME)).thenReturn(biomeReg);
            var dimType = mock(net.minecraft.world.level.dimension.DimensionType.class);
            when(dimType.hasSkyLight()).thenReturn(true);
            var worldBorder = mock(net.minecraft.world.level.border.WorldBorder.class);
            when(worldBorder.isWithinBounds(any(ChunkPos.class))).thenReturn(true);
            var craftWorld = mock(org.bukkit.craftbukkit.CraftWorld.class);
            when(craftWorld.getWorldFolder()).thenReturn(dir.toFile());

            var level = mock(ServerLevel.class);
            when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
            when(level.registryAccess()).thenReturn(regAccess);
            when(level.dimensionType()).thenReturn(dimType);
            when(level.getMinSection()).thenReturn(-4);
            when(level.getMaxSection()).thenReturn(20);
            when(level.getWorldBorder()).thenReturn(worldBorder);
            when(level.getWorld()).thenReturn(craftWorld);

            var nms = mock(MinecraftServer.class);
            when(nms.getAllLevels()).thenReturn(List.of(level));

            try (var publisher = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var pubSpy = spy(publisher);
                doReturn(new PaperYBandPublisher.VerifiedPolicy(policy, null))
                        .when(pubSpy).verifyActivePolicyForLevel(level);

                var mockOffscreenGen = mock(PaperOffscreenTerrainGen.class);
                var capturedSkipMask = new AtomicLong(0L);
                when(mockOffscreenGen.generateTile(
                        eq(level), eq(DIM_OVERWORLD), any(), any(), eq(policy), any(),
                        anyLong(), any(), any(), any(), any())).thenAnswer(inv -> {
                    capturedSkipMask.set(inv.getArgument(6));
                    return 62;
                });

                var tile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);
                try (var svc = new PaperOnDemandLodService(
                        null, cfg, store, tunnel, pubSpy, () -> nms, () -> policy, () -> {}, null, mockOffscreenGen)) {

                    // Initial probe sees SURFACE (0,0) & FEATURES (1,0) -> EXISTS_ON_DISK!
                    assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.EXISTS_ON_DISK,
                            svc.probeTile(DIM_OVERWORLD, tile));

                    // Convert tile from disk: SURFACE & FEATURES convert to .v22r Base with synthesized skylight;
                    // NOISE & EMPTY populate nonFullMcaMask!
                    int converted = svc.convertTileFromDisk(DIM_OVERWORLD, tile, Runnable::run, () -> false);
                    assertEquals(2, converted, "SURFACE (0,0) and FEATURES (1,0) ProtoChunks MUST convert to Base");

                    var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                    assertNotNull(snap);
                    assertNotEquals(0L, snap.baseHash64());
                    byte[] baseBytes = store.readBlobBytes(V22Codec.KIND_BASE, DIM_OVERWORLD, 0, 0, snap.baseHash64());
                    V22Codec.BasePayload base = V22Codec.decodeBase(baseBytes, snap.baseHash64());
                    assertTrue(base.isColumnPresent(CdnUrlSchema.localChunkIndex(0, 0)));
                    assertTrue(base.isColumnPresent(CdnUrlSchema.localChunkIndex(1, 0)));
                    assertFalse(base.isColumnPresent(CdnUrlSchema.localChunkIndex(2, 0)));
                    assertFalse(base.isColumnPresent(CdnUrlSchema.localChunkIndex(3, 0)));

                    // Verify synthesized top-down skylight cap section (Y=1 above solid stone Y=0) has skyLight=15!
                    V22Codec.BaseColumn col00 = base.columns()[CdnUrlSchema.localChunkIndex(0, 0)];
                    assertNotNull(col00);
                    var capSec = col00.sections().stream()
                            .filter(s -> s.sectionY() == 1)
                            .findFirst()
                            .orElseThrow(() -> new AssertionError("Missing synthesized skyLight cap section at Y=1"));
                    assertNotNull(capSec.skyLight());
                    assertEquals(15, getNibble(capSec.skyLight(), 0, 0, 0),
                            "Synthesized cap section above unlit SURFACE ProtoChunk MUST have skyLight=15");

                    // Second probe MUST immediately return NEEDS_GENERATION (NOT EXISTS_ON_DISK -> zero 30s loop!)
                    assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.NEEDS_GENERATION,
                            svc.probeTile(DIM_OVERWORLD, tile),
                            "Cached nonFullMcaMask for NOISE & EMPTY MUST route tile directly to NEEDS_GENERATION");

                    // generateTileTerrain MUST NOT skip NOISE (bit 2) or EMPTY (bit 3)!
                    assertEquals(62, svc.generateTileTerrain(
                            DIM_OVERWORLD, tile, OnDemandLodScheduler.TerrainGenMode.FEATURES,
                            Runnable::run, () -> false, () -> false));
                    long skip = capturedSkipMask.get();
                    assertEquals((1L << 0) | (1L << 1), skip & 0xFL,
                            "Early ProtoChunk slots (2,0) & (3,0) MUST NOT be skipped by OffscreenTerrainGen");

                    // S-P1-3: PaperOffscreenTerrainGen concurrency hazard circuit-breaker
                    var realOffscreen = new PaperOffscreenTerrainGen(null, pubSpy, svc);
                    assertFalse(realOffscreen.isBiomesSafeFallbackTripped());
                    assertFalse(realOffscreen.tripBiomesSafeFallbackIfHazard(
                            "FEATURES", DIM_OVERWORLD, 0, 0, new IllegalArgumentException("benign")));
                    assertTrue(realOffscreen.tripBiomesSafeFallbackIfHazard(
                            "FEATURES", DIM_OVERWORLD, 2, 0,
                            new IllegalStateException("Accessing LegacyRandomSource from multiple threads")));
                    assertTrue(realOffscreen.isBiomesSafeFallbackTripped());
                }
            }
        }
        assertEquals(V22Codec.VOXY_MIN_SAFE_SECTION_Y, PaperOnDemandLodService.clampSectionY(-500));
        assertEquals(V22Codec.VOXY_MAX_SAFE_SECTION_Y, PaperOnDemandLodService.clampSectionY(500));
    }

    // ---- Test utilities ----

    private static MappedRegistry<Biome> createPlainsBiomeRegistry() {
        MappedRegistry<Biome> biomeReg = new MappedRegistry<>(
                Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
        Biome plains = new Biome.BiomeBuilder()
                .hasPrecipitation(true).temperature(0.8f).downfall(0.4f)
                .specialEffects(new BiomeSpecialEffects.Builder()
                        .waterColor(4159204).waterFogColor(329011).fogColor(12638463).skyColor(7907327).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY).build();
        Registry.register(biomeReg, ResourceKey.create(Registries.BIOME, Biomes.PLAINS.location()), plains);
        return biomeReg;
    }

    private static ListTag singleSectionList(int sectionY) {
        var list = new ListTag();
        var sec = new CompoundTag();
        sec.putByte("Y", (byte) sectionY);
        list.add(sec);
        return list;
    }

    private static void writeChunkIntoSector(
            byte[] file, ByteBuffer hdr, int lx, int lz, int sector, int compressionVersion, CompoundTag tag)
            throws IOException {
        ByteArrayOutputStream payloadOut = new ByteArrayOutputStream();
        switch (compressionVersion) {
            case 1 -> {
                try (DataOutputStream dos = new DataOutputStream(new GZIPOutputStream(payloadOut))) {
                    NbtIo.write(tag, dos);
                }
            }
            case 2 -> {
                try (DataOutputStream dos = new DataOutputStream(new DeflaterOutputStream(payloadOut))) {
                    NbtIo.write(tag, dos);
                }
            }
            case 3 -> {
                try (DataOutputStream dos = new DataOutputStream(payloadOut)) {
                    NbtIo.write(tag, dos);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported compression: " + compressionVersion);
        }
        byte[] compressed = payloadOut.toByteArray();
        int idx = (lz << 5) | lx;
        hdr.putInt(idx << 2, (sector << 8) | 1);
        int offset = sector * 4096;
        ByteBuffer secBuf = ByteBuffer.wrap(file, offset, 4096).slice().order(ByteOrder.BIG_ENDIAN);
        secBuf.putInt(0, compressed.length + 1);
        secBuf.put(4, (byte) compressionVersion);
        System.arraycopy(compressed, 0, file, offset + 5, compressed.length);
    }

    private static byte[] deflateNbt(CompoundTag tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(new DeflaterOutputStream(baos))) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }

    private static int getNibble(byte[] data, int x, int y, int z) {
        int idx = (y << 8) | (z << 4) | x;
        int b = data[idx >>> 1] & 0xFF;
        return (idx & 1) == 0 ? (b & 0x0F) : ((b >>> 4) & 0x0F);
    }
}
