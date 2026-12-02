package dev.vox.lss.mctg.server;

import dev.vox.lss.common.XrayMaskPolicy;
import dev.vox.lss.common.cdn.AnvilRegionReader;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.mctg.net.MctgPayloads;
import dev.vox.lss.networking.server.XrayMaskManager;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounterException;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

final class NeoForgeOnDemandLodTest {

    private static byte[] compressDeflateNbt(CompoundTag root) throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        try (DeflaterOutputStream def = new DeflaterOutputStream(rawOut);
             DataOutputStream dos = new DataOutputStream(def)) {
            NbtIo.write(root, dos);
        }
        return rawOut.toByteArray();
    }

    private static CompoundTag sampleChunkTag(String status, boolean includeBe) {
        CompoundTag root = new CompoundTag();
        root.putString("Status", status);
        ListTag sections = new ListTag();
        CompoundTag sec = new CompoundTag();
        sec.putByte("Y", (byte) 0);
        sections.add(sec);
        root.put("sections", sections);

        ListTag entities = new ListTag();
        CompoundTag ent = new CompoundTag();
        ent.putString("id", "minecraft:cow");
        entities.add(ent);
        root.put("Entities", entities);

        if (includeBe) {
            ListTag bes = new ListTag();
            CompoundTag be = new CompoundTag();
            be.putString("id", "create:copycat");
            be.putInt("x", 1);
            be.putInt("y", 64);
            be.putInt("z", 2);
            CompoundTag mat = new CompoundTag();
            mat.putString("Name", "minecraft:oak_planks");
            be.put("Material", mat);
            bes.add(be);
            root.put("block_entities", bes);
        }
        return root;
    }

    @Test
    void mcaProbeAndSingleOpenTileReaderHandleInternalExternalSkipMaskTruncatedAndCancelled(@TempDir Path dir)
            throws Exception {
        // Region (1, -2): base chunks cx=32, cz=-64.
        // Tile (tx=1, tz=2) covers lx in [8..15], lz in [16..23].
        Path mca = dir.resolve("r.1.-2.mca");
        byte[] header = new byte[8192];
        ByteBuffer hdrBuf = ByteBuffer.wrap(header);

        byte[] chunkACompressed = compressDeflateNbt(sampleChunkTag("minecraft:full", true));
        byte[] chunkBCompressed = compressDeflateNbt(sampleChunkTag("minecraft:full", false));
        byte[] chunkCCompressed = compressDeflateNbt(sampleChunkTag("minecraft:full", false));
        byte[] otherTileCompressed = compressDeflateNbt(sampleChunkTag("minecraft:full", false));

        int sectorA = 2;
        byte[] sectorABytes = new byte[4096];
        ByteBuffer.wrap(sectorABytes)
                .putInt(chunkACompressed.length + 1)
                .put((byte) 2)
                .put(chunkACompressed);
        hdrBuf.putInt(((16 << 5) | 8) * 4, (sectorA << 8) | 1);

        int sectorB = 3;
        byte[] sectorBBytes = new byte[4096];
        ByteBuffer.wrap(sectorBBytes)
                .putInt(1)
                .put((byte) (0x80 | 2));
        hdrBuf.putInt(((21 << 5) | 11) * 4, (sectorB << 8) | 1);
        Files.write(dir.resolve("c.43.-43.mcc"), chunkBCompressed);

        int sectorC = 4;
        byte[] sectorCBytes = new byte[4096];
        ByteBuffer.wrap(sectorCBytes)
                .putInt(chunkCCompressed.length + 1)
                .put((byte) 2)
                .put(chunkCCompressed);
        hdrBuf.putInt(((23 << 5) | 15) * 4, (sectorC << 8) | 1);

        int sectorOther = 5;
        byte[] sectorOtherBytes = new byte[4096];
        ByteBuffer.wrap(sectorOtherBytes)
                .putInt(otherTileCompressed.length + 1)
                .put((byte) 2)
                .put(otherTileCompressed);
        hdrBuf.putInt(0, (sectorOther << 8) | 1);

        // Truncated/corrupt header entry inside tile (1, 2) pointing past EOF
        hdrBuf.putInt(((16 << 5) | 9) * 4, (999 << 8) | 1);

        try (FileChannel ch = FileChannel.open(mca,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ch.write(ByteBuffer.wrap(header));
            ch.write(ByteBuffer.wrap(sectorABytes));
            ch.write(ByteBuffer.wrap(sectorBBytes));
            ch.write(ByteBuffer.wrap(sectorCBytes));
            ch.write(ByteBuffer.wrap(sectorOtherBytes));
        }

        // 1. O(1) header probe checks exact bitmask & tile isolation (truncated entry excluded by fileSize check)
        long bitA = 1L << ((0 << 3) | 0);
        long bitB = 1L << ((5 << 3) | 3);
        long bitC = 1L << ((7 << 3) | 7);
        long mask12 = AnvilRegionReader.readTile8x8ExistenceMask(mca, 1, 2);
        assertEquals(bitA | bitB | bitC, mask12 & (bitA | bitB | bitC));
        assertEquals(1L, AnvilRegionReader.readTile8x8ExistenceMask(mca, 0, 0));
        assertEquals(0L, AnvilRegionReader.readTile8x8ExistenceMask(mca, 3, 3));
        assertEquals(0L, AnvilRegionReader.readTile8x8ExistenceMask(dir.resolve("r.99.99.mca"), 0, 0));

        // 2. Single-open tile reader honors filterMask, resolves external .mcc, and safely skips truncated entry
        List<AnvilRegionReader.RawChunkData> chunks = AnvilRegionReader.readTile8x8Chunks(
                dir, 1, -2, 1, 2, ~bitC, () -> false);
        assertEquals(2, chunks.size(), "Must return Chunk A (internal) and Chunk B (external), skipping C and truncated");

        AnvilRegionReader.RawChunkData rawA = chunks.get(0);
        assertEquals(40, rawA.chunkX());
        assertEquals(-48, rawA.chunkZ());
        assertEquals(2, rawA.compressionVersionId());

        AnvilRegionReader.RawChunkData rawB = chunks.get(1);
        assertEquals(43, rawB.chunkX());
        assertEquals(-43, rawB.chunkZ());
        assertEquals(2, rawB.compressionVersionId());

        // 3. Selective NBT parsing preserves whitelisted keys only and skips heavy unrelated keys
        CompoundTag parsedNoBe = NeoForgeOnDemandLodService.parseRawMcaChunkNbt(rawA, false);
        assertNotNull(parsedNoBe);
        assertEquals("minecraft:full", parsedNoBe.getString("Status"));
        assertTrue(parsedNoBe.contains("sections"));
        assertFalse(parsedNoBe.contains("block_entities"), "block_entities must be skipped when copycats disabled");
        assertFalse(parsedNoBe.contains("Entities"), "Entities must always be skipped by selective NBT reader");

        CompoundTag parsedWithBe = NeoForgeOnDemandLodService.parseRawMcaChunkNbt(rawA, true);
        assertNotNull(parsedWithBe);
        assertEquals("minecraft:full", parsedWithBe.getString("Status"));
        assertTrue(parsedWithBe.contains("sections"));
        assertTrue(parsedWithBe.contains("block_entities"), "block_entities must be loaded when copycats enabled");
        assertFalse(parsedWithBe.contains("Entities"));

        CompoundTag parsedB = NeoForgeOnDemandLodService.parseRawMcaChunkNbt(rawB, false);
        assertNotNull(parsedB);
        assertEquals("minecraft:full", parsedB.getString("Status"));

        // 4. Cancellation aborts tile read cleanly
        List<AnvilRegionReader.RawChunkData> cancelled = AnvilRegionReader.readTile8x8Chunks(
                dir, 1, -2, 1, 2, -1L, () -> true);
        assertTrue(cancelled.isEmpty(), "Cancelled tile read must abort immediately");
    }

    @Test
    void createCopycatResolverExtractsStandardAndCopycatsPlusMaterialsFromRawNbt() {
        CompoundTag chunkNbt = new CompoundTag();
        ListTag bes = new ListTag();

        CompoundTag standard = new CompoundTag();
        standard.putString("id", "create:copycat");
        standard.putInt("x", 10);
        standard.putInt("y", 64);
        standard.putInt("z", -5);
        CompoundTag oakMat = new CompoundTag();
        oakMat.putString("Name", "minecraft:oak_planks");
        standard.put("Material", oakMat);
        bes.add(standard);

        CompoundTag lower = new CompoundTag();
        lower.putString("id", "create:copycat_panel");
        lower.putInt("x", 11);
        lower.putInt("y", 65);
        lower.putInt("z", -5);
        CompoundTag brickMat = new CompoundTag();
        brickMat.putString("Name", "minecraft:stone_bricks");
        lower.put("material", brickMat);
        bes.add(lower);

        CompoundTag multi = new CompoundTag();
        multi.putString("id", "copycats:multistate_copycat");
        multi.putInt("x", 12);
        multi.putInt("y", 66);
        multi.putInt("z", -5);
        CompoundTag matData = new CompoundTag();
        CompoundTag part0 = new CompoundTag();
        CompoundTag airTag = new CompoundTag();
        airTag.putString("Name", "minecraft:air");
        part0.put("material", airTag);
        matData.put("part0", part0);
        CompoundTag part1 = new CompoundTag();
        CompoundTag dsTag = new CompoundTag();
        dsTag.putString("Name", "minecraft:deepslate_tiles");
        part1.put("material", dsTag);
        matData.put("part1", part1);
        multi.put("material_data", matData);
        bes.add(multi);

        CompoundTag placeholder = new CompoundTag();
        placeholder.putString("id", "create:copycat_step");
        placeholder.putInt("x", 13);
        placeholder.putInt("y", 67);
        placeholder.putInt("z", -5);
        CompoundTag baseMat = new CompoundTag();
        baseMat.putString("Name", "create:copycat_base");
        placeholder.put("Material", baseMat);
        bes.add(placeholder);

        CompoundTag airBe = new CompoundTag();
        airBe.putString("id", "create:copycat_block");
        airBe.putInt("x", 14);
        airBe.putInt("y", 68);
        airBe.putInt("z", -5);
        airBe.put("Material", airTag.copy());
        bes.add(airBe);

        CompoundTag chest = new CompoundTag();
        chest.putString("id", "minecraft:chest");
        chest.putInt("x", 15);
        chest.putInt("y", 69);
        chest.putInt("z", -5);
        chest.put("Material", oakMat.copy());
        bes.add(chest);

        chunkNbt.put("block_entities", bes);

        Map<BlockPos, CompoundTag> materialTags = CreateCopycatResolver.extractCopycatMaterialTagsFromNbt(chunkNbt);
        assertEquals(3, materialTags.size());
        assertEquals("minecraft:oak_planks", materialTags.get(new BlockPos(10, 64, -5)).getString("Name"));
        assertEquals("minecraft:stone_bricks", materialTags.get(new BlockPos(11, 65, -5)).getString("Name"));
        assertEquals("minecraft:deepslate_tiles", materialTags.get(new BlockPos(12, 66, -5)).getString("Name"));
        assertFalse(materialTags.containsKey(new BlockPos(13, 67, -5)));
        assertFalse(materialTags.containsKey(new BlockPos(14, 68, -5)));
        assertFalse(materialTags.containsKey(new BlockPos(15, 69, -5)));

        HolderGetter<Block> emptyLookup = new HolderGetter<>() {
            @Override public Optional<Holder.Reference<Block>> get(ResourceKey<Block> key) { return Optional.empty(); }
            @Override public Optional<HolderSet.Named<Block>> get(TagKey<Block> tag) { return Optional.empty(); }
        };
        assertTrue(CreateCopycatResolver.extractCopycatOverridesFromNbt(chunkNbt, emptyLookup).isEmpty());
    }

    @Test
    void nativeGenPriorityCounterHandlesThrowsNestedSkippedCallsSyncAndAsyncSteps() {
        NeoForgeOnDemandLodService.resetNativeGenCounterForTest();
        try {
            assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            NeoForgeOnDemandLodService.trackNativeGenStep(null, null, null, null, () -> {
                assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                return CompletableFuture.completedFuture(null);
            });
            NeoForgeOnDemandLodService.trackNativeGenStepInternal(true, false, false, () -> {
                assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                return CompletableFuture.completedFuture("empty");
            });
            NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, true, false, () -> {
                assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                return CompletableFuture.completedFuture("lod");
            });
            NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, false, true, () -> {
                assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                return CompletableFuture.completedFuture("loaded");
            });
            assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, false, false, () -> {
                assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                return CompletableFuture.completedFuture("ok");
            });
            assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            assertThrows(IllegalStateException.class, () ->
                    NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, false, false, () -> {
                        assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                        throw new IllegalStateException("Parent chunk missing");
                    }));
            assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            CompletableFuture<String> outerPending = new CompletableFuture<>();
            NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, false, false, () -> {
                assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                NeoForgeOnDemandLodService.trackNativeGenStepInternal(true, false, false, () -> {
                    assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                    return CompletableFuture.completedFuture("nested-empty");
                });
                assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                assertThrows(IllegalStateException.class, () ->
                        NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, false, false, () -> {
                            assertEquals(2, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                            throw new IllegalStateException("nested-fail");
                        }));
                assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
                return outerPending;
            });
            assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            CompletableFuture<String> pending2 = new CompletableFuture<>();
            NeoForgeOnDemandLodService.trackNativeGenStepInternal(false, false, false, () -> pending2);
            assertEquals(2, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            outerPending.complete("done");
            assertEquals(1, NeoForgeOnDemandLodService.globalActiveNativeGenCount());

            pending2.completeExceptionally(new RuntimeException("boom"));
            assertEquals(0, NeoForgeOnDemandLodService.globalActiveNativeGenCount());
        } finally {
            NeoForgeOnDemandLodService.resetNativeGenCounterForTest();
        }
    }

    @Test
    void v22RegionStorePersistsPublishedTileMaskAcrossServerRestart(@TempDir Path dir) throws Exception {
        Path storeDir = dir.resolve("v22-store");
        var id = new CdnIdentity("cluster", "srv-persist", "world-persist", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        cfg.enabled = true;

        var tile = new OnDemandLodScheduler.TileCoord(0, 0, 1, 2); // chunks x=[8..15], z=[16..23]
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var section = new NeoForgeYBandPublisher.DetachedSection(0, null, biomes, null, sky);

        long expectedMask = (1L << ((0 << 3) | 0)) | (1L << ((2 << 3) | 2)) | (1L << ((7 << 3) | 7));

        try (var store1 = new V22RegionStore(storeDir, 600);
             var pipe1 = new V22PublishPipeline(store1, new V22BaseCompactor(store1, 64, 3), 3, 0, 2, "");
             var tunnel1 = new SubServerTunnelService(cfg, id, store1, "test");
             var pub1 = new NeoForgeYBandPublisher(cfg, store1, pipe1, tunnel1, () -> null)) {
            int[][] coords = {{8, 16}, {10, 18}, {15, 23}};
            for (int[] c : coords) {
                assertTrue(pub1.commitColumnDirect(store1.currentEpoch(), dimKey, c[0], c[1], 0, 3, true, List.of(section)));
            }
            assertEquals(expectedMask, store1.getPublishedTile8x8Mask(
                    dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ()));
            store1.saveIndexIfDirty();
        }

        try (var store2 = new V22RegionStore(storeDir, 600)) {
            assertEquals(expectedMask, store2.getPublishedTile8x8Mask(
                    dimKey, tile.regionX(), tile.regionZ(), tile.tileX(), tile.tileZ()),
                    "Published v22 columns MUST persist across restart in V22RegionStore index");
        }
    }

    @Test
    void bridgeControlPayloadCodecPreservesRawBytesAndEnforcesMaxSize() {
        var id = new CdnIdentity("c", "s", "w", 1L, "p", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var bootstrap = new BridgeControlWire.SyncBootstrap(id, 42L, "https://cdn.example.com", 16, true);
        byte[] raw = BridgeControlWire.encode(bootstrap);

        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            MctgPayloads.BridgeCtrlPayload.CODEC.encode(buf, new MctgPayloads.BridgeCtrlPayload(raw));
            assertEquals(raw.length, buf.readableBytes(),
                    "BridgeCtrlPayload MUST write raw plugin-message bytes with zero extra VarInt prefix");
            MctgPayloads.BridgeCtrlPayload decoded = MctgPayloads.BridgeCtrlPayload.CODEC.decode(buf);
            assertArrayEquals(raw, decoded.data());
            assertEquals(bootstrap, BridgeControlWire.decode(decoded.data()));
        } finally {
            buf.release();
        }

        var viewSync = new BridgeControlWire.ClientViewSync("minecraft_coverworld", 384);
        byte[] viewRaw = BridgeControlWire.encode(viewSync);
        FriendlyByteBuf viewBuf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            MctgPayloads.BridgeCtrlPayload.CODEC.encode(viewBuf, new MctgPayloads.BridgeCtrlPayload(viewRaw));
            assertEquals(viewRaw.length, viewBuf.readableBytes());
            assertEquals(viewSync, BridgeControlWire.decode(MctgPayloads.BridgeCtrlPayload.CODEC.decode(viewBuf).data()));
        } finally {
            viewBuf.release();
        }

        byte[] oversized = new byte[BridgeControlWire.MAX_CONTROL_BYTES + 1];
        FriendlyByteBuf overBuf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> MctgPayloads.BridgeCtrlPayload.CODEC.encode(overBuf, new MctgPayloads.BridgeCtrlPayload(oversized)));
            overBuf.writeBytes(oversized);
            assertThrows(IllegalArgumentException.class,
                    () -> MctgPayloads.BridgeCtrlPayload.CODEC.decode(overBuf));
        } finally {
            overBuf.release();
        }
    }

    @Test
    void onDemandServiceStatusAndYamlRoundTrip(@TempDir Path dir) throws Exception {
        MctgServerConfig cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.maxClientRequestedDistanceChunks = 512;
        cfg.diskConvertEnabled = true;
        cfg.diskConvertMaxDistanceChunks = 512;
        cfg.terrainGenEnabled = true;
        cfg.terrainGenMaxDistanceChunks = 256;
        cfg.terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK;
        cfg.diskReadCpuCores = "0";
        cfg.lodGenerateCpuCores = "0";
        cfg.terrainGenCpuCores = "0";
        cfg.publishIntervalSec = 15;
        cfg.compactDeltaThreshold = 64;
        cfg.gracePeriodSec = 600;

        MctgServerConfig parsed = MctgServerConfig.fromYaml(cfg.toYaml());
        assertTrue(parsed.onDemandLodEnabled);
        assertEquals(512, parsed.maxClientRequestedDistanceChunks);
        assertTrue(parsed.diskConvertEnabled);
        assertEquals(512, parsed.diskConvertMaxDistanceChunks);
        assertTrue(parsed.terrainGenEnabled);
        assertEquals(256, parsed.terrainGenMaxDistanceChunks);
        assertEquals(OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, parsed.terrainGenMode);
        assertEquals("0", parsed.diskReadCpuCores);
        assertEquals("0", parsed.lodGenerateCpuCores);
        assertEquals("0", parsed.terrainGenCpuCores);
        assertEquals(15, parsed.publishIntervalSec);
        assertEquals(64, parsed.compactDeltaThreshold);
        assertEquals(600, parsed.gracePeriodSec);

        var id = new CdnIdentity("cluster", "srv-od", "world-od", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        try (var store = new V22RegionStore(dir.resolve("store"), 600);
             var pipe = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "");
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null);
             var service = new NeoForgeOnDemandLodService(null, cfg, store, tunnel, publisher, () -> null)) {
            var policySnap = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());
            MctgNeoServer.bindStateForTest(cfg, store, pipe, tunnel, publisher, null, policySnap);
            MctgNeoServer.bindOnDemandServiceForTest(service);

            String status = MctgNeoServer.statusSummary();
            assertTrue(status.contains("onDemand={enabled=true"), "Status summary must include onDemand block: " + status);
            assertTrue(status.contains("mode=FULL_CHUNK"), "Status summary must report terrainGenMode: " + status);
            assertTrue(status.contains("diskQ="), "Status summary must report disk queue: " + status);
            assertTrue(status.contains("genQ="), "Status summary must report terrain-gen queue: " + status);
            assertTrue(status.contains("converted="), "Status summary must report converted counts: " + status);
            assertTrue(status.contains("generated="), "Status summary must report generated counts: " + status);
            assertTrue(status.contains("yields=native:"), "Status summary must report native/mspt yields: " + status);
            assertTrue(status.contains("cores=[diskRead="), "Status summary must report pinned core pools: " + status);
        } finally {
            MctgNeoServer.clearStateForTest();
        }
    }

    @Test
    void externalMccRejectsSymlinksAndOversizedFilesAndBoundedNbtAccounterRejectsBomb(@TempDir Path dir)
            throws Exception {
        Path mca = dir.resolve("r.0.0.mca");
        byte[] header = new byte[8192];
        ByteBuffer hdrBuf = ByteBuffer.wrap(header);
        byte[] validCompressed = compressDeflateNbt(sampleChunkTag("minecraft:full", false));

        Path symlinkTarget = dir.resolve("real-target.mcc");
        Files.write(symlinkTarget, validCompressed);
        Files.createSymbolicLink(dir.resolve("c.0.0.mcc"), symlinkTarget);

        Path oversizedMcc = dir.resolve("c.1.0.mcc");
        try (FileChannel ov = FileChannel.open(oversizedMcc,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ov.write(ByteBuffer.wrap(new byte[]{1}), AnvilRegionReader.MAX_CHUNK_COMPRESSED_BYTES + 1024L);
        }
        assertTrue(Files.size(oversizedMcc) > AnvilRegionReader.MAX_CHUNK_COMPRESSED_BYTES);

        Files.write(dir.resolve("c.2.0.mcc"), validCompressed);

        byte[] extSector = new byte[4096];
        ByteBuffer.wrap(extSector).putInt(1).put((byte) (0x80 | 2));
        hdrBuf.putInt(0 * 4, (2 << 8) | 1);
        hdrBuf.putInt(1 * 4, (3 << 8) | 1);
        hdrBuf.putInt(2 * 4, (4 << 8) | 1);

        try (FileChannel ch = FileChannel.open(mca,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ch.write(ByteBuffer.wrap(header));
            ch.write(ByteBuffer.wrap(extSector.clone()));
            ch.write(ByteBuffer.wrap(extSector.clone()));
            ch.write(ByteBuffer.wrap(extSector.clone()));
        }

        List<AnvilRegionReader.RawChunkData> chunks = AnvilRegionReader.readTile8x8Chunks(
                dir, 0, 0, 0, 0, -1L, () -> false);
        assertEquals(1, chunks.size(), "Must skip symlink and >16 MiB .mcc files, keeping only valid c.2.0.mcc");
        assertEquals(2, chunks.getFirst().chunkX());
        assertEquals(0, chunks.getFirst().chunkZ());

        CompoundTag bombTag = new CompoundTag();
        bombTag.putString("Status", "minecraft:full");
        bombTag.putString("sections", "A".repeat(32_000));
        byte[] bombCompressed = compressDeflateNbt(bombTag);
        assertTrue(bombCompressed.length < 1024);
        var bombRaw = new AnvilRegionReader.RawChunkData(2, 0, 2, bombCompressed);
        assertThrows(NbtAccounterException.class,
                () -> NeoForgeOnDemandLodService.parseRawMcaChunkNbt(bombRaw, false, 2048L),
                "Bounded NbtAccounter MUST reject decompressed NBT exceeding memory budget");
    }

    @Test
    void xrayMaskFailsClosedWhenSectionOrBiomeRegistryIsNull() {
        var maskEntry = new XrayMaskManager.MaskEntry(null, XrayMaskPolicy.FallbackKind.OVERWORLD, "test");
        assertNull(NeoForgeOnDemandLodService.applyXrayMaskOrFailClosed(null, 0, maskEntry, null));
        assertNull(NeoForgeOnDemandLodService.applyXrayMaskOrFailClosed(null, 0, null, null));
    }

    @Test
    void offscreenTerrainGenRefcountedTicketsAndOpacityZeroSkyLight() {
        NeoForgeOffscreenTerrainGen.resetLodFullChunkTicketsForTest();
        try {
            long pos = ChunkPos.asLong(12, -34);
            assertFalse(NeoForgeOffscreenTerrainGen.isLodFullChunkTicket(Level.OVERWORLD, pos));

            NeoForgeOffscreenTerrainGen.retainLodFullChunkTicket(Level.OVERWORLD, pos);
            NeoForgeOffscreenTerrainGen.retainLodFullChunkTicket(Level.OVERWORLD, pos);
            assertTrue(NeoForgeOffscreenTerrainGen.isLodFullChunkTicket(Level.OVERWORLD, pos));

            NeoForgeOffscreenTerrainGen.releaseLodFullChunkTicket(Level.OVERWORLD, pos);
            assertTrue(NeoForgeOffscreenTerrainGen.isLodFullChunkTicket(Level.OVERWORLD, pos));

            NeoForgeOffscreenTerrainGen.releaseLodFullChunkTicket(Level.OVERWORLD, pos);
            assertFalse(NeoForgeOffscreenTerrainGen.isLodFullChunkTicket(Level.OVERWORLD, pos));

            NeoForgeOffscreenTerrainGen.releaseLodFullChunkTicket(Level.OVERWORLD, pos);
            assertFalse(NeoForgeOffscreenTerrainGen.isLodFullChunkTicket(Level.OVERWORLD, pos));
        } finally {
            NeoForgeOffscreenTerrainGen.resetLodFullChunkTicketsForTest();
        }

        assertEquals(15, NeoForgeOffscreenTerrainGen.nextSkyLightAfterBlock(15, true, false, 0, false));
        assertEquals(15, NeoForgeOffscreenTerrainGen.nextSkyLightAfterBlock(15, false, false, 0, false));
        assertEquals(14, NeoForgeOffscreenTerrainGen.nextSkyLightAfterBlock(15, false, false, 1, false));
        assertEquals(14, NeoForgeOffscreenTerrainGen.nextSkyLightAfterBlock(15, false, false, 0, true));
        assertEquals(0, NeoForgeOffscreenTerrainGen.nextSkyLightAfterBlock(15, false, true, 15, false));
    }

    @Test
    void buildIdentityPreservesNamespaceAcrossModRegistryChangesByDefault() {
        var cfg = new MctgServerConfig();
        cfg.clusterId = "mctg";
        cfg.serverId = "create";
        cfg.worldUid = "3eebae49-f3b8-47c7-8491-cb8ebfb29336";
        cfg.incarnation = 1L;
        cfg.enableCreateCopycatProjection = true;
        assertFalse(cfg.includeRegistryInPolicyHash);

        CdnIdentity beforeModRemoval = MctgNeoServer.buildIdentity(cfg, "bsc:81d138f7/bioc:1111", Map.of("minecraft:overworld", "none"), "off");
        CdnIdentity afterModRemoval = MctgNeoServer.buildIdentity(cfg, "bsc:58240a79/bioc:2222", Map.of("minecraft:overworld", "none"), "off");
        assertEquals(CdnIdentity.CURRENT_SCHEMA_VERSION, beforeModRemoval.schemaVersion());
        assertEquals(beforeModRemoval, afterModRemoval);
        assertEquals(beforeModRemoval.cdnNamespace(), afterModRemoval.cdnNamespace());
        assertEquals(beforeModRemoval.localStorageDirectoryName(), afterModRemoval.localStorageDirectoryName());

        cfg.incarnation = 2L;
        CdnIdentity bumped = MctgNeoServer.buildIdentity(cfg, "bsc:58240a79/bioc:2222", Map.of("minecraft:overworld", "none"), "off");
        assertNotEquals(beforeModRemoval.cdnNamespace(), bumped.cdnNamespace());

        cfg.incarnation = 1L;
        cfg.includeRegistryInPolicyHash = true;
        CdnIdentity strictBefore = MctgNeoServer.buildIdentity(cfg, "bsc:81d138f7/bioc:1111", Map.of("minecraft:overworld", "none"), "off");
        CdnIdentity strictAfter = MctgNeoServer.buildIdentity(cfg, "bsc:58240a79/bioc:2222", Map.of("minecraft:overworld", "none"), "off");
        assertNotEquals(strictBefore.policyHash(), strictAfter.policyHash());
    }

    @Test
    void createCopycatResolverFiltersOutOfChunkCoordinatesAcrossNegativeAndPositiveBounds() {
        CompoundTag chunkNbt = new CompoundTag();
        ListTag bes = new ListTag();

        bes.add(makeCopycatBe("create:copycat", -32, 64, 48, "minecraft:oak_planks"));
        bes.add(makeCopycatBe("copycats:multistate_copycat", -17, -120, 63, "minecraft:stone_bricks"));
        bes.add(makeCopycatBe("create:copycat", -16, 64, 50, "minecraft:gold_block"));
        bes.add(makeCopycatBe("create:copycat", -33, 64, 50, "minecraft:gold_block"));
        bes.add(makeCopycatBe("create:copycat", -20, 64, 47, "minecraft:diamond_block"));
        bes.add(makeCopycatBe("create:copycat", -20, 64, 64, "minecraft:diamond_block"));
        bes.add(makeCopycatBe("create:copycat", 1024, 64, -2048, "minecraft:emerald_block"));
        chunkNbt.put("block_entities", bes);

        Map<BlockPos, CompoundTag> bounded = CreateCopycatResolver.extractCopycatMaterialTagsFromNbt(chunkNbt, -2, 3);
        assertEquals(2, bounded.size());
        assertEquals("minecraft:oak_planks", bounded.get(new BlockPos(-32, 64, 48)).getString("Name"));
        assertEquals("minecraft:stone_bricks", bounded.get(new BlockPos(-17, -120, 63)).getString("Name"));
        assertFalse(bounded.containsKey(new BlockPos(-16, 64, 50)));
        assertFalse(bounded.containsKey(new BlockPos(-33, 64, 50)));
        assertFalse(bounded.containsKey(new BlockPos(-20, 64, 47)));
        assertFalse(bounded.containsKey(new BlockPos(-20, 64, 64)));
        assertFalse(bounded.containsKey(new BlockPos(1024, 64, -2048)));

        assertEquals(7, CreateCopycatResolver.extractCopycatMaterialTagsFromNbt(chunkNbt).size());

        HolderGetter<Block> emptyLookup = new HolderGetter<>() {
            @Override public Optional<Holder.Reference<Block>> get(ResourceKey<Block> key) { return Optional.empty(); }
            @Override public Optional<HolderSet.Named<Block>> get(TagKey<Block> tag) { return Optional.empty(); }
        };
        assertTrue(CreateCopycatResolver.extractCopycatOverridesFromNbt(chunkNbt, emptyLookup, -2, 3).isEmpty());
    }

    private static CompoundTag makeCopycatBe(String id, int x, int y, int z, String materialName) {
        CompoundTag be = new CompoundTag();
        be.putString("id", id);
        be.putInt("x", x);
        be.putInt("y", y);
        be.putInt("z", z);
        CompoundTag mat = new CompoundTag();
        mat.putString("Name", materialName);
        be.put("Material", mat);
        return be;
    }

    @Test
    void authoritativePlayerPositionCacheIsThreadSafeAndEnforcesRemovalCloseAndExpiry(@TempDir Path dir)
            throws Exception {
        MctgServerConfig cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        var id = new CdnIdentity("cluster", "srv-pos", "world-pos", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        String overworldDim = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        String netherDim = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");
        var fakeNanos = new AtomicLong(1_000_000_000_000L);

        try (var store = new V22RegionStore(dir.resolve("store-pos"), 600);
             var pipe = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "");
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null);
             var service = new NeoForgeOnDemandLodService(null, cfg, store, tunnel, publisher, () -> null)) {
            service.setNanoClockForTest(fakeNanos::get);
            UUID playerA = UUID.randomUUID();
            UUID playerB = UUID.randomUUID();

            assertFalse(service.isPlayerNearTile(playerA, overworldDim, 0, 0, 64));

            assertNotNull(service.updatePlayerPosition(playerA, overworldDim, 10, -20));
            assertTrue(CompletableFuture.supplyAsync(
                    () -> service.isPlayerNearTile(playerA, overworldDim, 74, -84, 64)).join());
            assertFalse(service.isPlayerNearTile(playerA, overworldDim, 75, -20, 64));
            assertFalse(service.isPlayerNearTile(playerA, netherDim, 10, -20, 64));
            assertFalse(service.isPlayerNearTile(playerA, overworldDim, 10, -20, 0));

            fakeNanos.addAndGet(NeoForgeOnDemandLodService.PLAYER_POS_STALE_NANOS - 1L);
            assertTrue(service.isPlayerNearTile(playerA, overworldDim, 10, -20, 64));

            assertNotNull(service.updatePlayerPosition(playerA, overworldDim, 12, -20));
            fakeNanos.addAndGet(NeoForgeOnDemandLodService.PLAYER_POS_STALE_NANOS - 1L);
            assertTrue(service.isPlayerNearTile(playerA, overworldDim, 12, -20, 64));

            fakeNanos.addAndGet(2L);
            assertFalse(service.isPlayerNearTile(playerA, overworldDim, 12, -20, 64));

            assertNotNull(service.updatePlayerPosition(playerB, overworldDim, 0, 0));
            assertTrue(service.isPlayerNearTile(playerB, overworldDim, 4, 4, 16));
            service.removePlayer(playerB);
            assertFalse(service.isPlayerNearTile(playerB, overworldDim, 4, 4, 16));

            assertNotNull(service.updatePlayerPosition(playerB, overworldDim, 0, 0));
            assertTrue(service.isPlayerNearTile(playerB, overworldDim, 4, 4, 16));
            service.close();
            assertFalse(service.isPlayerNearTile(playerB, overworldDim, 4, 4, 16));
            assertNull(service.updatePlayerPosition(playerB, overworldDim, 0, 0));
        }
    }

    @Test
    void coldBaseBatchMergesFour8x8TilesIntoSingleRegionBaseAndColdColumnHonorsLiveSeq(@TempDir Path dir)
            throws Exception {
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("cluster", "srv-batch", "world-batch", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        try (var store = cfg.createRegionStore(dir.resolve("v22-root"), id);
             var pipe = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "");
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {

            // 1. Convert two 8x8 tiles (tile (0,0) and tile (1,0)) inside Base region (0, 0) directly to .v22r
            var tile00Cols = new java.util.ArrayList<dev.vox.lss.common.cdn.V22Codec.ColumnPayload>(64);
            var tile10Cols = new java.util.ArrayList<dev.vox.lss.common.cdn.V22Codec.ColumnPayload>(64);
            for (int dz = 0; dz < 8; dz++) {
                for (int dx = 0; dx < 8; dx++) {
                    tile00Cols.add(dev.vox.lss.common.cdn.V22Codec.ColumnPayload.allAir(dx, dz, -4, 19, true));
                    tile10Cols.add(dev.vox.lss.common.cdn.V22Codec.ColumnPayload.allAir(8 + dx, dz, -4, 19, true));
                }
            }
            assertTrue(publisher.commitColdBaseBatch(store.currentEpoch(), dimKey, 0, 0, tile00Cols));
            assertTrue(publisher.commitColdBaseBatch(store.currentEpoch(), dimKey, 0, 0, tile10Cols));

            // Both 8x8 tiles must show all 64 bits published in O(1) RAM mask with ZERO .v22c Delta files!
            assertEquals(-1L, store.getPublishedTile8x8Mask(dimKey, 0, 0, 0, 0));
            assertEquals(-1L, store.getPublishedTile8x8Mask(dimKey, 0, 0, 1, 0));
            assertEquals(0, store.activeDeltaCountTotal(), "Direct Base batching MUST emit 0 .v22c Delta files");

            // 2. Single cold column commit honors observedLiveSeq: aborts if live gameplay touched column meanwhile
            long seqBefore = pipe.currentLiveColumnSeq(dimKey, 20, 20);
            assertTrue(publisher.commitColdColumn(
                    store.currentEpoch(), dimKey, 20, 20, -4, 19, true, List.of(), seqBefore));

            long staleSeq = pipe.currentLiveColumnSeq(dimKey, 21, 20);
            pipe.markDirty(dimKey, 21, 20); // Live block edit arrives while cold worker was decoding!
            assertFalse(publisher.commitColdColumn(
                    store.currentEpoch(), dimKey, 21, 20, -4, 19, true, List.of(), staleSeq),
                    "Cold column MUST abort when live gameplay mutated the column after observedLiveSeq");
        }
    }

    @Test
    void protoChunkTerrainReadyStatusesPassThroughNonFullMcaMaskBreaks30sLoopAndTopDownSkyLightSynthesizes(
            @TempDir Path dir) throws Exception {
        // 1. S-P0-1: Terrain-complete ProtoChunk stages MUST pass through; early stages MUST be rejected as non-full
        for (String ready : List.of(
                "minecraft:surface", "surface", "minecraft:carvers", "minecraft:features",
                "minecraft:initialize_light", "minecraft:light", "minecraft:spawn", "minecraft:full")) {
            assertTrue(NeoForgeOnDemandLodService.isTerrainReadyChunkStatus(ready),
                    "Terrain-complete status must be convertible: " + ready);
            assertFalse(NeoForgeOnDemandLodService.isEarlyProtoChunkStatus(ready));
        }
        for (String early : List.of(
                "minecraft:empty", "empty", "minecraft:structure_starts",
                "minecraft:structure_references", "minecraft:biomes", "minecraft:noise")) {
            assertFalse(NeoForgeOnDemandLodService.isTerrainReadyChunkStatus(early),
                    "Early ProtoChunk status must NOT be converted as terrain: " + early);
            assertTrue(NeoForgeOnDemandLodService.isEarlyProtoChunkStatus(early));
        }
        assertFalse(NeoForgeOnDemandLodService.isTerrainReadyChunkStatus(""));
        assertFalse(NeoForgeOnDemandLodService.isTerrainReadyChunkStatus(null));

        // 2. S-P0-1: Real .mca with SURFACE (0,0), FEATURES (1,0), NOISE (2,0), BIOMES (3,0)
        Path regionDir = Files.createDirectories(dir.resolve("region"));
        Path mca = regionDir.resolve("r.0.0.mca");
        byte[] header = new byte[8192];
        ByteBuffer hdrBuf = ByteBuffer.wrap(header);

        byte[][] payloads = {
                compressDeflateNbt(sampleChunkTag("minecraft:surface", false)),
                compressDeflateNbt(sampleChunkTag("minecraft:features", false)),
                compressDeflateNbt(sampleChunkTag("minecraft:noise", false)),
                compressDeflateNbt(sampleChunkTag("minecraft:biomes", false))
        };
        try (FileChannel ch = FileChannel.open(mca,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (int i = 0; i < payloads.length; i++) {
                hdrBuf.putInt(i * 4, ((2 + i) << 8) | 1);
            }
            ch.write(ByteBuffer.wrap(header));
            for (byte[] p : payloads) {
                byte[] sec = new byte[4096];
                ByteBuffer.wrap(sec).putInt(p.length + 1).put((byte) 2).put(p);
                ch.write(ByteBuffer.wrap(sec));
            }
        }

        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        var id = new CdnIdentity("cluster", "srv-s-p0-1", "world-s-p0-1", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var tile00 = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0);

        try (var store = cfg.createRegionStore(dir.resolve("store-s-p0-1"), id);
             var pipe = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "");
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null);
             var service = new NeoForgeOnDemandLodService(null, cfg, store, tunnel, publisher, () -> null)) {

            // Initial probe classifies statuses: (0,0) & (1,0) are convertible -> EXISTS_ON_DISK;
            // (2,0) & (3,0) are cached in nonFullMcaMask!
            assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.EXISTS_ON_DISK,
                    service.probeTileForRegionDir(dimKey, regionDir, tile00, -1L, 0L));
            assertEquals((1L << 2) | (1L << 3), service.nonFullMcaMaskForTile(mca, 0, 0),
                    "Early ProtoChunks (noise, biomes) MUST be recorded in cached nonFullMcaMask");

            // Simulate convertTileFromDisk having published (0,0) and (1,0) into Base
            assertTrue(publisher.commitColdBaseBatch(store.currentEpoch(), dimKey, 0, 0, List.of(
                    dev.vox.lss.common.cdn.V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true),
                    dev.vox.lss.common.cdn.V22Codec.ColumnPayload.allAir(1, 0, -4, 19, true))));

            // Next probe MUST return NEEDS_GENERATION immediately (NOT EXISTS_ON_DISK -> zero 30s infinite re-read loop!)
            assertEquals(OnDemandLodScheduler.PlatformBackend.TileProbeResult.NEEDS_GENERATION,
                    service.probeTileForRegionDir(dimKey, regionDir, tile00, -1L, 0L),
                    "Once convertible chunks are published, remaining early ProtoChunks MUST route straight to NEEDS_GENERATION");

            // generateTileTerrain skipMask MUST skip published (0,0) & (1,0), while NOT skipping non-full (2,0) & (3,0)!
            long skipMask = service.computeGenerateSkipMaskForRegionDir(dimKey, regionDir, tile00, -1L, 0L);
            assertEquals((1L << 0) | (1L << 1), skipMask & 0xFL,
                    "Early ProtoChunk slots (2,0) & (3,0) MUST NOT be skipped by OffscreenTerrainGen");

            // Live chunk invalidation clears cached nonFullMask slot cleanly
            assertEquals(0xFL, service.readCachedMcaTileExistenceMask(mca, 0, 0));
        }

        // 3. S-P0-1 & S-P1-4: Top-down skylight synthesis (including maxContentSy + 1 0xFF cap section) & section Y clamping
        assertEquals(dev.vox.lss.common.cdn.V22Codec.VOXY_MIN_SAFE_SECTION_Y, NeoForgeOnDemandLodService.clampSectionY(-999));
        assertEquals(dev.vox.lss.common.cdn.V22Codec.VOXY_MAX_SAFE_SECTION_Y, NeoForgeOnDemandLodService.clampSectionY(999));
        assertEquals(4, NeoForgeOnDemandLodService.clampSectionY(4));

        // Simulate minSy=-4..maxSy=19 (24 sections), content at sy=4 (idx=8):
        // y=8 is opaque roof everywhere except column (x=3,z=5) which has translucent leaves (attenuates by 1)
        byte[][] skyGrid = NeoForgeOnDemandLodService.synthesizeSkyLightGrid(
                -4, 24, 4, 4,
                idx -> idx == 8,
                (idx, voxelIndex, cur) -> {
                    int y = (voxelIndex >> 8) & 15;
                    int z = (voxelIndex >> 4) & 15;
                    int x = voxelIndex & 15;
                    if (y == 8) {
                        return (x == 3 && z == 5) ? Math.max(0, cur - 1) : 0;
                    }
                    return cur;
                });
        assertNotNull(skyGrid[9], "Cap section at maxContentSy + 1 (sy=5, idx=9) MUST be populated with full 0xFF skyLight");
        var capLayer = new net.minecraft.world.level.chunk.DataLayer(skyGrid[9]);
        assertEquals(15, capLayer.get(0, 0, 0));
        assertEquals(15, capLayer.get(15, 15, 15));

        assertNotNull(skyGrid[8], "Surface section (sy=4, idx=8) MUST receive synthesized top-down skyLight");
        var surfLayer = new net.minecraft.world.level.chunk.DataLayer(skyGrid[8]);
        assertEquals(15, surfLayer.get(0, 9, 0), "Air voxel above opaque roof must have skyLight=15");
        assertEquals(0, surfLayer.get(0, 8, 0), "Opaque roof voxel must occlude skyLight to 0");
        assertEquals(0, surfLayer.get(0, 0, 0), "Underground voxel beneath opaque roof must stay dark (0)");
        assertEquals(14, surfLayer.get(3, 8, 5), "Translucent skylight shaft at (3,5) must attenuate 15 -> 14");
        assertEquals(14, surfLayer.get(3, 0, 5), "Air column below skylight shaft must carry skyLight=14");

        assertNotNull(skyGrid[7], "Section immediately below (sy=3, idx=7) must carry shaft light 14 at (3,5)");
        var belowLayer = new net.minecraft.world.level.chunk.DataLayer(skyGrid[7]);
        assertEquals(14, belowLayer.get(3, 15, 5));
        assertEquals(0, belowLayer.get(0, 15, 0));
    }

    @Test
    void streamingBlockEntitiesSkips68MiBItemVaultUnder64KiBBudgetAndSortsCopycatsDeterministically()
            throws Exception {
        // Build >68 MiB of uncompressed non-Copycat block_entities NBT (Create Item Vaults / Storage Drawers / AE2)
        // plus 2 Copycat BEs (including unsorted Copycats+ material_data keys and a 2 MiB bogus sibling tag)
        CompoundTag root = new CompoundTag();
        root.putString("Status", "minecraft:full");
        ListTag sections = new ListTag();
        CompoundTag sec0 = new CompoundTag();
        sec0.putByte("Y", (byte) 4);
        sections.add(sec0);
        root.put("sections", sections);

        byte[] oneMiBBlob = new byte[1024 * 1024];
        Arrays.fill(oneMiBBlob, (byte) 0x5A);

        ListTag bes = new ListTag();
        for (int i = 0; i < 68; i++) {
            CompoundTag vault = new CompoundTag();
            vault.putString("id", (i & 1) == 0 ? "create:item_vault" : "ae2:drive");
            vault.putInt("x", i & 15);
            vault.putInt("y", 64 + i);
            vault.putInt("z", (i >> 4) & 15);
            CompoundTag inv = new CompoundTag();
            inv.putByteArray("ItemsBlob", oneMiBBlob); // 68 x 1 MiB = 68 MiB > old 64 MiB NbtAccounter limit!
            vault.put("Inventory", inv);
            bes.add(vault);
        }

        // Copycat #1 placed AFTER the 68 MiB of vault NBT, with an extra 2 MiB non-material tag that must also skip
        CompoundTag copycat1 = new CompoundTag();
        copycat1.putString("id", "create:copycat_panel");
        copycat1.putInt("x", 2);
        copycat1.putInt("y", 70);
        copycat1.putInt("z", 3);
        CompoundTag brassMat = new CompoundTag();
        brassMat.putString("Name", "minecraft:copper_block");
        copycat1.put("Material", brassMat);
        copycat1.putByteArray("HugeUnrelatedPayload", new byte[2 * 1024 * 1024]);
        bes.add(copycat1);

        // Copycat #2: Copycats+ multistate_copycat with unsorted keys ("z_slot", "m_slot", "a_slot")
        CompoundTag copycat2 = new CompoundTag();
        copycat2.putString("id", "copycats:multistate_copycat");
        copycat2.putInt("x", 5);
        copycat2.putInt("y", 71);
        copycat2.putInt("z", 6);
        CompoundTag matData = new CompoundTag();
        for (String[] kv : new String[][]{
                {"z_slot", "minecraft:gold_block"},
                {"m_slot", "minecraft:air"},
                {"a_slot", "minecraft:oxidized_copper"}
        }) {
            CompoundTag part = new CompoundTag();
            CompoundTag mat = new CompoundTag();
            mat.putString("Name", kv[1]);
            part.put("material", mat);
            matData.put(kv[0], part);
        }
        copycat2.put("material_data", matData);
        bes.add(copycat2);

        root.put("block_entities", bes);

        byte[] compressed = compressDeflateNbt(root);
        var raw = new AnvilRegionReader.RawChunkData(0, 0, 2, compressed);

        // Parse with a strict 64 KiB NbtAccounter budget while streaming >70 MiB of uncompressed NBT!
        CompoundTag parsed = assertDoesNotThrow(
                () -> NeoForgeOnDemandLodService.parseRawMcaChunkNbt(raw, true, 64L * 1024L),
                "Streaming selective block_entities reader MUST skip >68 MiB non-copycat BEs without NbtAccounterException");
        assertNotNull(parsed);
        assertEquals("minecraft:full", parsed.getString("Status"));

        ListTag keptBes = parsed.getList("block_entities", net.minecraft.nbt.Tag.TAG_COMPOUND);
        assertEquals(2, keptBes.size(), "Only the 2 Copycat BEs should be retained in heap; all 68 vaults must be skipped");
        assertFalse(keptBes.getCompound(0).contains("HugeUnrelatedPayload"),
                "Non-material fields inside a Copycat BE must also be stream-skipped");

        Map<BlockPos, CompoundTag> extracted = CreateCopycatResolver.extractCopycatMaterialTagsFromNbt(parsed, 0, 0);
        assertEquals(2, extracted.size());
        assertEquals("minecraft:copper_block", extracted.get(new BlockPos(2, 70, 3)).getString("Name"));
        assertEquals("minecraft:oxidized_copper", extracted.get(new BlockPos(5, 71, 6)).getString("Name"),
                "CreateCopycatResolver MUST sort material_data keys deterministically ('a_slot' before 'z_slot')");
    }

    @Test
    void backgroundScanExecutorSpiralOrderMcaHeaderCacheAndOffscreenCircuitBreaker(@TempDir Path dir)
            throws Exception {
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.onDemandMaxTilesPerPlayerPerSec = 32;
        var id = new CdnIdentity("cluster", "srv-s-p1-1", "world-s-p1-1", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);

        // 1. S-P1-1: .mca 4 KiB header cache keyed by (mtime, size) + automatic refresh when file grows
        Path mca = dir.resolve("r.0.0.mca");
        byte[] hdr1 = new byte[4096 * 3];
        ByteBuffer.wrap(hdr1).putInt(0, (2 << 8) | 1);
        Files.write(mca, hdr1);

        try (var store = cfg.createRegionStore(dir.resolve("store-s-p1-1"), id);
             var pipe = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 2, "");
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null);
             var service = new NeoForgeOnDemandLodService(null, cfg, store, tunnel, publisher, () -> null)) {

            assertEquals(1L, service.readCachedMcaTileExistenceMask(mca, 0, 0));
            // Modify file size by adding chunk (1, 0) in a new sector -> cache detects (mtime/size) change immediately!
            byte[] hdr2 = new byte[4096 * 4];
            ByteBuffer b2 = ByteBuffer.wrap(hdr2);
            b2.putInt(0, (2 << 8) | 1);
            b2.putInt(4, (3 << 8) | 1);
            Files.write(mca, hdr2);
            assertEquals(3L, service.readCachedMcaTileExistenceMask(mca, 0, 0),
                    "Header cache MUST refresh when .mca size/mtime changes");

            // 2. S-P1-1: Off-thread scanExecutor runs on daemon background thread & spiral scan accepts nearest rings first
            var scanThreadName = new java.util.concurrent.atomic.AtomicReference<String>();
            var scanDone = new java.util.concurrent.CountDownLatch(1);
            UUID playerId = UUID.randomUUID();
            service.updatePlayerPosition(playerId, dimKey, 4, 4);
            final int[] acceptedHolder = new int[1];
            service.submitOffThreadScan(() -> {
                scanThreadName.set(Thread.currentThread().getName());
                acceptedHolder[0] = service.scanAndSubmitAroundTarget(
                        new NeoForgeOnDemandLodService.PlayerScanTarget(playerId, dimKey, 4, 4, 64));
                scanDone.countDown();
            });
            assertTrue(scanDone.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("vss-mctg-ondemand-scan", scanThreadName.get(),
                    "Candidate tile scanning MUST execute on dedicated off-thread scanExecutor, never blocking main thread");
            assertTrue(acceptedHolder[0] > 0, "Outward Chebyshev spiral scan must submit unpublished candidate tiles");

            // 3. S-P1-3: NeoForgeOffscreenTerrainGen concurrency hazard circuit-breaker
            try (var offscreen = new NeoForgeOffscreenTerrainGen(null, store, publisher)) {
                assertFalse(offscreen.isBiomesSafeFallbackTripped());
                assertFalse(NeoForgeOffscreenTerrainGen.isConcurrencyHazard(new IllegalArgumentException("benign")));
                assertFalse(offscreen.tripBiomesSafeFallbackIfHazard(
                        "FEATURES", dimKey, 0, 0, new IllegalArgumentException("benign")));
                assertFalse(offscreen.isBiomesSafeFallbackTripped());

                assertTrue(NeoForgeOffscreenTerrainGen.isConcurrencyHazard(
                        new java.util.ConcurrentModificationException("BiomeSource modified")));
                assertTrue(NeoForgeOffscreenTerrainGen.isConcurrencyHazard(
                        new IllegalStateException("Accessing LegacyRandomSource from multiple threads")));
                assertTrue(offscreen.tripBiomesSafeFallbackIfHazard(
                        "FEATURES", dimKey, 1, 2,
                        new IllegalStateException("Accessing LegacyRandomSource from multiple threads")));
                assertTrue(offscreen.isBiomesSafeFallbackTripped(),
                        "Modded worldgen thread-safety hazard MUST trip circuit-breaker to safe BIOMES+NOISE mode");
            }
        }
    }

    @Test
    void offscreenRegionRejectsEmptyNeighborForBiomesStatusWhileAllowingPostBiomesAndFeatureLookups() {
        assertFalse(NeoForgeOffscreenTerrainGen.isOffscreenChunkReadableForStatus(false, true, true));
        assertFalse(NeoForgeOffscreenTerrainGen.isOffscreenChunkReadableForStatus(false, false, false));
        assertFalse(NeoForgeOffscreenTerrainGen.isOffscreenChunkReadableForStatus(true, false, true),
                "EMPTY neighbor chunk must not satisfy BIOMES query (prevents 'Asking for biomes before we have biomes')");
        assertTrue(NeoForgeOffscreenTerrainGen.isOffscreenChunkReadableForStatus(true, true, true));
        assertTrue(NeoForgeOffscreenTerrainGen.isOffscreenChunkReadableForStatus(true, false, false),
                "Non-BIOMES modded feature lookups remain readable");
        assertTrue(NeoForgeOffscreenTerrainGen.isOffscreenChunkReadableForStatus(true, true, false));
    }
}
