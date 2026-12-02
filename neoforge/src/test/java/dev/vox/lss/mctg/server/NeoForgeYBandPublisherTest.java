package dev.vox.lss.mctg.server;

import com.mojang.brigadier.CommandDispatcher;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.cdn.V22ServerSyncHelper;
import dev.vox.lss.common.wire.IdentityDictionary;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.IdMapper;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class NeoForgeYBandPublisherTest {

    private static V22PublishPipeline newTestPipeline(V22RegionStore store, V22BaseCompactor compactor) {
        return new V22PublishPipeline(store, compactor, 3, 0, 2, "");
    }

    @Test
    void newlyUnmaskedDimensionCannotBeCapturedUnderOldPolicy(@TempDir Path dir) throws Exception {
        String dimension = "minecraft:overworld";
        String dimKey = CdnUrlSchema.encodeDimensionKey(dimension);
        var oldId = new CdnIdentity("cluster", "srv", "world", 1, "strict", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var cfg = new MctgServerConfig();
        try (var store = new V22RegionStore(dir.resolve("store"), 600);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, oldId, store, "test")) {
            var exposed = new AtomicReference<>(new MctgSubServerConfig.PublishedPolicySnapshot(
                    oldId, store.currentEpoch(), Map.of(dimension, "engine:OVERWORLD:123")));
            try (var guarded = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, exposed::get)) {
                // Live dimension has settled to no mask since last identity check -> MUST fail closed
                assertFalse(guarded.captureWithPublishedPolicy(dimension, Optional.empty(),
                        (snap, mask) -> fail("captured under the old policy")));
                assertEquals(0, store.activeDeltaCountTotal());

                var newId = new CdnIdentity("cluster", "srv", "world", 1, "unmasked", CdnIdentity.CURRENT_SCHEMA_VERSION);
                assertTrue(tunnel.rotateIdentityAndReconnect(newId));
                assertFalse(guarded.captureWithPublishedPolicy(dimension, Optional.empty(),
                        (snap, mask) -> fail("stale snapshot used after rotation")));

                exposed.set(new MctgSubServerConfig.PublishedPolicySnapshot(
                        newId, store.currentEpoch(), Map.of(dimension, "off")));
                assertFalse(guarded.captureWithPublishedPolicy(dimension, null,
                        (snap, mask) -> fail("transient null mask captured")));
                assertTrue(guarded.captureWithPublishedPolicy(dimension, Optional.empty(), (snap, mask) -> {
                    assertNull(mask);
                    assertEquals(newId, snap.identity());
                    assertTrue(guarded.commitColumnDirect(snap.catalogEpoch(), dimKey, 0, 0, -4, 19, true, List.of()));
                }));
                assertEquals(1, store.activeDeltaCountTotal());
            }
        }
    }

    @Test
    void unwritableStoreHaltsPublisherAndNotifiesOnce(@TempDir Path dir) throws Exception {
        Path storeRoot = Files.createDirectory(dir.resolve("store"));
        var cfg = new MctgServerConfig();
        var id = new CdnIdentity("cluster", "srv", "world", 1, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var notifications = new AtomicInteger();

        try (var store = new V22RegionStore(storeRoot, 600);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {
            publisher.setStorageErrorListener(msg -> notifications.incrementAndGet());

            // Block delta file directory creation by placing a regular file at storeRoot/dim
            Path blocker = Files.createFile(storeRoot.resolve("dim"));

            assertFalse(publisher.commitColumnDirect(store.currentEpoch(), "dim", 0, 0, -4, 19, true, List.of()));
            assertTrue(publisher.isStorageWriteHalted());
            assertEquals(1, notifications.get());

            // Second attempt while halted must short-circuit without re-notifying
            assertFalse(publisher.commitColumnDirect(store.currentEpoch(), "dim", 1, 0, -4, 19, true, List.of()));
            assertEquals(1, notifications.get());

            // Remove blocker and resume
            Files.deleteIfExists(blocker);
            assertTrue(publisher.resumePublishing());
            assertFalse(publisher.isStorageWriteHalted());
            assertTrue(publisher.commitColumnDirect(store.currentEpoch(), "dim", 0, 0, -4, 19, true, List.of()));
            assertEquals(1, store.activeDeltaCountTotal());
        }
    }

    @Test
    void rotationReseedsDistantLoadedChunksAcrossLevels() {
        var dimension = Level.OVERWORLD;
        var other = Level.NETHER;
        long distant = ChunkPos.asLong(200, -140);
        long unloaded = ChunkPos.asLong(201, -140);
        try {
            MctgNeoServer.recordChunkLoad(dimension, distant);
            MctgNeoServer.recordChunkLoad(dimension, unloaded);
            MctgNeoServer.recordChunkLoad(other, unloaded);
            MctgNeoServer.recordChunkUnload(dimension, unloaded);
            var dirty = new HashSet<Long>();
            MctgNeoServer.reseedDimension(dimension, dirty::add);
            assertEquals(Set.of(distant), dirty);
            dirty.clear();
            MctgNeoServer.reseedDimension(other, dirty::add);
            assertEquals(Set.of(unloaded), dirty);
        } finally {
            MctgNeoServer.recordChunkUnload(dimension, distant);
            MctgNeoServer.recordChunkUnload(other, unloaded);
        }
    }

    @Test
    void staleEpochCommitIsDiscardedWithoutHaltingPublisher(@TempDir Path dir) throws Exception {
        var cfg = new MctgServerConfig();
        var id = new CdnIdentity("cluster", "srv", "world", 1, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var notifications = new AtomicInteger();

        try (var store = new V22RegionStore(dir.resolve("store"), 600);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {
            publisher.setStorageErrorListener(msg -> notifications.incrementAndGet());

            long oldEpoch = store.currentEpoch();
            store.clearAndBumpEpoch();
            assertNotEquals(oldEpoch, store.currentEpoch());

            // Stale epoch must be silently discarded without halting
            assertFalse(publisher.commitColumnDirect(oldEpoch, "dim", 0, 0, -4, 19, true, List.of()));
            assertFalse(publisher.isStorageWriteHalted());
            assertEquals(0, notifications.get());
            assertEquals(0, store.activeDeltaCountTotal());

            // Current epoch commits cleanly
            assertTrue(publisher.commitColumnDirect(store.currentEpoch(), "dim", 0, 0, -4, 19, true, List.of()));
            assertEquals(1, store.activeDeltaCountTotal());
        }
    }

    @Test
    void sixtyFourDeltasTriggerBaseCompactionAndEmitBeat15sUpdate(@TempDir Path dir) throws Exception {
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        var id = new CdnIdentity("cluster", "srv", "world", 1, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var beats = new CopyOnWriteArrayList<BridgeControlWire.Beat15sUpdate>();

        try (var store = new V22RegionStore(dir.resolve("store"), 600);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {
            pipe.setBeatListener(beats::add);

            // Commit 64 distinct columns inside Base region (0, 0) (cx in 0..7, cz in 0..7)
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    assertTrue(publisher.commitColumnDirect(
                            store.currentEpoch(), dimKey, x, z, -4, 19, true, List.of()));
                }
            }

            // Beat 1 flushes the 64 ready Deltas to online clients AND triggers post-beat Base compaction
            pipe.flushReadyBeat();
            assertEquals(1, beats.size(), "Beat 1 must announce the 64 ready Deltas");
            assertEquals(64, beats.getFirst().deltas().size());
            assertTrue(beats.getFirst().merges().isEmpty(),
                    "Post-beat compaction MUST defer BaseMergeItem to Beat 2 so online clients fast-forward in 0 bytes");

            // Wait for post-beat background compaction to finish .v22r, then flush Beat 2
            assertTrue(pipe.awaitIdle(5_000L));
            pipe.flushReadyBeat();

            assertEquals(2, beats.size(), "Beat 2 must fire with the compacted BaseMergeItem");
            boolean sawBaseMerge = beats.get(1).merges().size() == 1 && beats.get(1).deltas().isEmpty();
            assertTrue(sawBaseMerge,
                    "64 deltas in region (0,0) MUST trigger post-beat Base compaction (.v22r) and emit BaseMergeItem on Beat 2");
            var snap = store.snapshotRegion(dimKey, 0, 0);
            assertNotNull(snap);
            assertNotEquals(0L, snap.baseHash64(), "Compacted region (0,0) must have non-zero baseHash64");
            assertEquals(0, snap.deltaIndices().length, "Active delta map should be cleared after Base compaction");
        }
    }

    @Test
    void brigadierMctgCommandsReportStatusEnforceOpAndResumeHaltedPublisher(@TempDir Path dir) throws Exception {
        Path storeRoot = Files.createDirectory(dir.resolve("store"));
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("cluster", "srv", "world", 1, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        long loadedPos = ChunkPos.asLong(12, -7);
        var reseeded = new HashSet<Long>();

        var lines = new ArrayList<String>();
        CommandSource recorder = new CommandSource() {
            @Override public void sendSystemMessage(Component component) { lines.add(component.getString()); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        var nonOp = new CommandSourceStack(
                recorder, Vec3.ZERO, Vec2.ZERO, null, 0, "player", Component.literal("player"), null, null);
        var op = new CommandSourceStack(
                recorder, Vec3.ZERO, Vec2.ZERO, null, 2, "op", Component.literal("op"), null, null);

        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        MctgNeoServer.registerMctgCommands(dispatcher);

        try (var store = new V22RegionStore(storeRoot, 600);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());
            MctgNeoServer.bindStateForTest(cfg, store, pipe, tunnel, publisher,
                    pub -> MctgNeoServer.reseedDimension(Level.OVERWORLD, reseeded::add), policy);
            MctgNeoServer.recordChunkLoad(Level.OVERWORLD, loadedPos);

            // Non-OP must not see /lsslod mctg commands
            assertTrue(dispatcher.parse("lsslod mctg status", nonOp).getContext().getNodes().isEmpty());
            assertTrue(dispatcher.parse("lsslod mctg resume", nonOp).getContext().getNodes().isEmpty());

            // Force write halt by blocking storeRoot/dim
            Path blocker = Files.createFile(storeRoot.resolve("dim"));
            assertFalse(publisher.commitColumnDirect(store.currentEpoch(), "dim", 0, 0, -4, 19, true, List.of()));
            assertTrue(publisher.isStorageWriteHalted());

            lines.clear();
            assertEquals(1, dispatcher.execute("lsslod mctg status", op));
            assertEquals(1, lines.size());
            assertTrue(lines.getFirst().contains("enabled=true"));
            assertTrue(lines.getFirst().contains("halted=true"));

            // Remove blocker and resume via OP command
            Files.deleteIfExists(blocker);
            lines.clear();
            assertEquals(1, dispatcher.execute("lsslod mctg resume", op));
            assertFalse(publisher.isStorageWriteHalted(), "OP /lsslod mctg resume MUST clear halted state");
            assertEquals(Set.of(loadedPos), reseeded, "Resume MUST reseed loaded chunks");
            assertTrue(lines.stream().anyMatch(l -> l.contains("resumed")));

            assertTrue(publisher.commitColumnDirect(store.currentEpoch(), "dim", 0, 0, -4, 19, true, List.of()));
            lines.clear();
            assertEquals(1, dispatcher.execute("lsslod mctg status", op));
            assertTrue(lines.getFirst().contains("halted=false"));

            // Non-OP must not see backfill/pregen subcommands
            assertTrue(dispatcher.parse("lsslod mctg backfill status", nonOp).getContext().getNodes().isEmpty());
            assertTrue(dispatcher.parse("lsslod mctg pregen start 64", nonOp).getContext().getNodes().isEmpty());

            // OP backfill/pregen commands are wired and report cleanly when onDemandService is active
            try (var od = new NeoForgeOnDemandLodService(null, cfg, store, tunnel, publisher, () -> policy)) {
                MctgNeoServer.bindOnDemandServiceForTest(od);
                lines.clear();
                assertEquals(1, dispatcher.execute("lsslod mctg backfill status", op));
                assertTrue(lines.getFirst().contains("idle"), "Expected idle status: " + lines);

                lines.clear();
                assertEquals(1, dispatcher.execute("lsslod mctg pregen status", op));
                assertTrue(lines.getFirst().contains("idle"), "Expected idle status: " + lines);

                // Stopping when idle returns 0 with helpful failure message
                lines.clear();
                assertEquals(0, dispatcher.execute("lsslod mctg backfill stop", op));
                assertTrue(lines.getFirst().contains("No v22 preload job"));

                // Parsing greedy dimension target & explicit center coords works cleanly
                assertFalse(dispatcher.parse("lsslod mctg backfill start all", op).getReader().canRead());
                assertFalse(dispatcher.parse("lsslod mctg backfill start minecraft:overworld", op).getReader().canRead());
                assertFalse(dispatcher.parse("lsslod mctg pregen start 128 0 0", op).getReader().canRead());
            }
        } finally {
            MctgNeoServer.recordChunkUnload(Level.OVERWORLD, loadedPos);
            MctgNeoServer.clearStateForTest();
        }
    }

    @Test
    void packSectionMatchesMinecraftSimpleBitStorageAcrossBitWidths1To12() {
        String[] uniformBiomes = new String[64];
        Arrays.fill(uniformBiomes, "minecraft:plains");

        var allAir = V22Codec.packSection(0, (String[]) null, uniformBiomes, null, null, new IdentityDictionary());
        assertEquals(0, allAir.blockBitsPerEntry());
        assertEquals(0, allAir.blockStorageLongs().length);
        assertEquals(0, allAir.nonEmptyBlockCount());

        String[] uniformBlocks = new String[4096];
        Arrays.fill(uniformBlocks, "minecraft:stone");
        var uniform = V22Codec.packSection(1, uniformBlocks, uniformBiomes, null, null, new IdentityDictionary());
        assertEquals(0, uniform.blockBitsPerEntry());
        assertEquals(0, uniform.blockStorageLongs().length);
        assertEquals(4096, uniform.nonEmptyBlockCount());

        for (int bits = 1; bits <= 12; bits++) {
            int minPalette = (1 << (bits - 1)) + 1;
            int maxPalette = Math.min(4096, 1 << bits);
            for (int paletteSize : new int[]{minPalette, maxPalette}) {
                var rng = new Random(0xC0DEC0L + bits * 997L + paletteSize);
                String[] blocks = new String[4096];
                int[] expectedIndices = new int[4096];
                int expectedNonAir = 0;
                for (int i = 0; i < 4096; i++) {
                    int pIdx = i < paletteSize ? i : rng.nextInt(paletteSize);
                    expectedIndices[i] = pIdx;
                    blocks[i] = pIdx == 0 ? "minecraft:air" : ("mod:block_" + pIdx);
                    if (pIdx != 0) expectedNonAir++;
                }

                String[] biomes = new String[64];
                int biomeBitsExpected = Math.min(bits, 6);
                int biomePaletteSize = (1 << (biomeBitsExpected - 1)) + 1;
                int[] expectedBiomeIndices = new int[64];
                for (int i = 0; i < 64; i++) {
                    int bIdx = i < biomePaletteSize ? i : rng.nextInt(biomePaletteSize);
                    expectedBiomeIndices[i] = bIdx;
                    biomes[i] = "mod:biome_" + bIdx;
                }

                var dict = new IdentityDictionary();
                var encoded = V22Codec.packSection(bits, blocks, biomes, null, null, dict);
                assertEquals(bits, encoded.blockBitsPerEntry());
                assertEquals(expectedNonAir, encoded.nonEmptyBlockCount());
                assertEquals(biomeBitsExpected, encoded.biomeBitsPerEntry());

                SimpleBitStorage mcBlockStorage = new SimpleBitStorage(bits, 4096);
                for (int i = 0; i < 4096; i++) {
                    mcBlockStorage.set(i, expectedIndices[i]);
                }
                assertArrayEquals(mcBlockStorage.getRaw(), encoded.blockStorageLongs(),
                        "V22Codec.packSection block long[] MUST match MC SimpleBitStorage for bits="
                                + bits + ", paletteSize=" + paletteSize);

                SimpleBitStorage readBackBlocks = new SimpleBitStorage(
                        encoded.blockBitsPerEntry(), 4096, encoded.blockStorageLongs());
                for (int i = 0; i < 4096; i++) {
                    assertEquals(expectedIndices[i], readBackBlocks.get(i));
                }

                SimpleBitStorage mcBiomeStorage = new SimpleBitStorage(biomeBitsExpected, 64);
                for (int i = 0; i < 64; i++) {
                    mcBiomeStorage.set(i, expectedBiomeIndices[i]);
                }
                assertArrayEquals(mcBiomeStorage.getRaw(), encoded.biomeStorageLongs(),
                        "V22Codec.packSection biome long[] MUST match MC SimpleBitStorage for biomeBits="
                                + biomeBitsExpected);
            }
        }
    }

    @Test
    void serverControlPacketSlicingWindowPruningAndEffectiveCdnRequired() {
        String dim = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        // 1. Oversized RegionBaselineBatch (> 256 KiB total) splits safely <= MAX_CONTROL_BYTES with zero loss
        List<BridgeControlWire.RegionSnap> snaps = new ArrayList<>();
        short[] slots = new short[64];
        long[] hashes = new long[64];
        for (int i = 0; i < 64; i++) {
            slots[i] = (short) i;
            hashes[i] = 0x1000L + i;
        }
        for (int r = 0; r < 600; r++) {
            snaps.add(new BridgeControlWire.RegionSnap(r, 0, 0xABCDL + r, slots, hashes));
        }
        var baselineSlices = MctgNeoServer.sliceBaselineRegions(dim, snaps, 192 * 1024);
        assertTrue(baselineSlices.size() >= 2, "600 dense RegionSnaps MUST be chunked across multiple packets");
        int totalRegions = 0;
        for (var slice : baselineSlices) {
            byte[] encoded = BridgeControlWire.encode(new BridgeControlWire.RegionBaselineBatch(dim, slice));
            assertTrue(encoded.length <= BridgeControlWire.MAX_CONTROL_BYTES);
            var decoded = (BridgeControlWire.RegionBaselineBatch) BridgeControlWire.decode(encoded);
            totalRegions += decoded.regions().size();
        }
        assertEquals(600, totalRegions);

        // 2. Oversized Beat15sUpdate (> 16,384 deltas + merges) splits safely <= MAX_CONTROL_BYTES with zero loss
        List<BridgeControlWire.DeltaItem> deltas = new ArrayList<>(18_000);
        for (int i = 0; i < 18_000; i++) {
            deltas.add(new BridgeControlWire.DeltaItem(i, 0, 1L + i));
        }
        List<BridgeControlWire.BaseMergeItem> merges = new ArrayList<>(40);
        for (int i = 0; i < 40; i++) {
            merges.add(new BridgeControlWire.BaseMergeItem(i, 0, 0L, 0x9000L + i, slots, hashes));
        }
        List<byte[]> beatPackets = MctgNeoServer.encodeBeatSlices(dim, deltas, merges, 192 * 1024);
        assertTrue(beatPackets.size() >= 2, "Oversized Beat15sUpdate MUST split across multiple packets");
        int decodedDeltas = 0;
        int decodedMerges = 0;
        for (byte[] pkt : beatPackets) {
            assertTrue(pkt.length <= BridgeControlWire.MAX_CONTROL_BYTES);
            var decoded = (BridgeControlWire.Beat15sUpdate) BridgeControlWire.decode(pkt);
            decodedDeltas += decoded.deltas().size();
            decodedMerges += decoded.merges().size();
        }
        assertEquals(18_000, decodedDeltas);
        assertEquals(40, decodedMerges);

        // 3. Sent region window pruning evicts far regions while keeping nearby ones
        Set<Long> sent = new HashSet<>();
        long nearReg = (((long) 1) << 32) | (1 & 0xFFFFFFFFL);     // center chunk (24, 24)
        long farReg = (((long) 40) << 32) | (0 & 0xFFFFFFFFL);     // center chunk (648, 8)
        sent.add(nearReg);
        sent.add(farReg);
        MctgNeoServer.pruneOutOfWindowSentRegions(sent, 0, 0, 128);
        assertTrue(sent.contains(nearReg), "Near region must remain cached in sentBaseRegions");
        assertFalse(sent.contains(farReg), "Out-of-window region must be pruned so re-entry re-pushes baseline");

        // 4. effectiveCdnRequired overrides config default cleanly
        MctgServerConfig cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.cdnRequired = true;
        assertTrue(MctgNeoPermissions.isNativeFallbackAllowed(cfg, false, null),
                "Negotiated effectiveCdnRequired=false MUST permit native fallback");
        cfg.cdnRequired = false;
        assertFalse(MctgNeoPermissions.isNativeFallbackAllowed(cfg, true, null),
                "Negotiated effectiveCdnRequired=true MUST block native fallback for non-whitelisted player");
    }

    @Test
    void identityIsolatedStoreRotationPreservesPreviousDirectoriesWithZeroDeletion(@TempDir Path dir) throws Exception {
        String dim = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.clusterId = "cluster";
        cfg.serverId = "srv-iso";
        cfg.worldUid = "world-iso-01";
        cfg.incarnation = 1L;
        cfg.tunnelMode = MctgSubServerConfig.TunnelMode.DISABLED;

        CdnIdentity idXrayOff = MctgNeoServer.buildIdentity(cfg, "reg1", Map.of("minecraft:overworld", "off"), "off");
        CdnIdentity idXrayOn = MctgNeoServer.buildIdentity(cfg, "reg1", Map.of("minecraft:overworld", "engine:OVERWORLD:99"), "stone");
        assertNotEquals(idXrayOff, idXrayOn);
        assertNotEquals(idXrayOff.localStorageDirectoryName(), idXrayOn.localStorageDirectoryName());

        Path baseRootDir = dir.resolve("vss-mctg-v22");
        try (var store = cfg.createRegionStore(baseRootDir, idXrayOff);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, idXrayOff, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {
            tunnel.setOnIdentitySwitchedListener(pipe::clearPendingAndReadyOnEpochChange);
            Path dirOff = baseRootDir.resolve(idXrayOff.localStorageDirectoryName());
            Path dirOn = baseRootDir.resolve(idXrayOn.localStorageDirectoryName());
            assertEquals(dirOff, store.rootDir());

            // Publish cold Base + live Delta in idXrayOff's directory
            var coldCol = V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true);
            assertTrue(publisher.commitColdBaseBatch(store.currentEpoch(), dim, 0, 0, List.of(coldCol)));
            assertTrue(publisher.commitColumnDirect(store.currentEpoch(), dim, 1, 0, -4, 19, true, List.of()));
            store.saveIndexIfDirty();

            var snapOffBefore = store.snapshotRegion(dim, 0, 0);
            assertNotNull(snapOffBefore);
            long baseHashOff = snapOffBefore.baseHash64();
            assertNotEquals(0L, baseHashOff);
            assertEquals(1, snapOffBefore.deltaIndices().length);
            assertTrue(Files.exists(dirOff.resolve("index.bin")));

            // Rotate Anti-Xray policy to idXrayOn: MUST isolate in dirOn and NEVER delete dirOff or its files!
            MctgNeoServer.bindStateForTest(cfg, store, pipe, tunnel, publisher, null,
                    new MctgSubServerConfig.PublishedPolicySnapshot(idXrayOff, store.currentEpoch(), Map.of("minecraft:overworld", "off")));
            try {
                assertTrue(MctgNeoServer.rotateIdentityToIsolatedDir(
                        idXrayOn, Map.of("minecraft:overworld", "engine:OVERWORLD:99"), null));
                assertEquals(dirOn, store.rootDir());
                assertEquals(idXrayOn, MctgNeoServer.currentIdentity());
                assertNull(store.snapshotRegion(dim, 0, 0),
                        "New Anti-Xray identity directory MUST start clean without leaking unmasked blobs!");

                // Zero-deletion invariant: previous identity directory and all its blobs MUST still exist untouched!
                assertTrue(Files.isDirectory(dirOff), "Previous identity directory MUST NEVER be deleted");
                assertTrue(Files.exists(dirOff.resolve("index.bin")), "Previous index.bin MUST NEVER be deleted");
                assertNotNull(store.readBlobBytes(V22Codec.KIND_BASE, dim, 0, 0, baseHashOff) == null ? "isolated" : null);
                try (var inspectOld = new V22RegionStore(dirOff, 600)) {
                    var preserved = inspectOld.snapshotRegion(dim, 0, 0);
                    assertNotNull(preserved, "Old identity's published region MUST remain intact on disk");
                    assertEquals(baseHashOff, preserved.baseHash64());
                    assertEquals(1, preserved.deltaIndices().length);
                }

                // Switching back to idXrayOff seamlessly reuses the preserved cache!
                assertTrue(MctgNeoServer.rotateIdentityToIsolatedDir(
                        idXrayOff, Map.of("minecraft:overworld", "off"), null));
                assertEquals(dirOff, store.rootDir());
                var restored = store.snapshotRegion(dim, 0, 0);
                assertNotNull(restored);
                assertEquals(baseHashOff, restored.baseHash64());
            } finally {
                MctgNeoServer.clearStateForTest();
            }
        }
    }

    @Test
    void dimensionSwitchWaitsForClientViewSyncMergesPrecedeDeltasAndZeroBlindRing() {
        String overworld = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        String nether = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");

        // 1. Dimension switch state machine: NEVER marks ready for baseline before matching ClientViewSync!
        var view = new MctgNeoServer.PlayerSyncView();
        view.bootstrapSent = true;
        view.onLoginOrDimensionSwitch(overworld);
        assertFalse(view.isReadyForIncrementalBaseline(overworld),
                "Before initial ClientViewSync, incremental scan MUST wait");
        assertTrue(view.onClientViewSync(overworld, overworld, 128));
        assertTrue(view.isReadyForIncrementalBaseline(overworld));
        view.sentBaseRegions.add(12345L);

        // Player switches Overworld -> Nether: sentBaseRegions cleared and clientViewConfirmed=false
        view.onLoginOrDimensionSwitch(nether);
        assertTrue(view.sentBaseRegions.isEmpty());
        assertFalse(view.isReadyForIncrementalBaseline(nether),
                "After dimension switch, server MUST wait for Nether ClientViewSync instead of prematurely consuming regions");
        assertFalse(view.onClientViewSync(nether, overworld, 128),
                "Late Overworld ClientViewSync MUST be ignored while player is in Nether");
        assertFalse(view.isReadyForIncrementalBaseline(nether));

        // Client arrives in Nether and sends ClientViewSync(nether) -> now ready!
        assertTrue(view.onClientViewSync(nether, nether, 96));
        assertTrue(view.isReadyForIncrementalBaseline(nether));
        assertEquals(96, view.desiredRadiusChunks);

        // Bootstrap re-push (e.g. cdn_public_base_url reload) MUST clear sentBaseRegions!
        view.sentBaseRegions.add(999L);
        view.onBootstrapRePush(nether);
        assertTrue(view.sentBaseRegions.isEmpty(), "Bootstrap re-push MUST clear sentBaseRegions");

        // 2. Zero blind ring invariant: EVERY chunk inside EVERY retained sentBaseRegions MUST be covered by Beat15sUpdate!
        int radius = 128;
        Set<Long> retained = new HashSet<>();
        for (int rx = -20; rx <= 20; rx++) {
            for (int rz = -20; rz <= 20; rz++) {
                retained.add((((long) rx) << 32) | (rz & 0xFFFFFFFFL));
            }
        }
        MctgNeoServer.pruneOutOfWindowSentRegions(retained, 0, 0, radius);
        assertFalse(retained.isEmpty());
        for (long packed : retained) {
            int rx = (int) (packed >> 32);
            int rz = (int) packed;
            assertTrue(MctgNeoServer.isBeatMergeInRange(0, 0, radius, rx, rz),
                    "Retained region (" + rx + "," + rz + ") MUST receive BaseMergeItems");
            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    int cx = (rx << 4) + lx;
                    int cz = (rz << 4) + lz;
                    assertTrue(MctgNeoServer.isBeatDeltaInRange(0, 0, radius, cx, cz),
                            "Chunk (" + cx + "," + cz + ") in retained region (" + rx + "," + rz + ") MUST NOT fall in a blind ring!");
                }
            }
        }

        // 3. encodeBeatSlices MUST pack BaseMergeItems BEFORE DeltaItems across multi-packet splits!
        List<BridgeControlWire.DeltaItem> deltas = new ArrayList<>(15_000);
        for (int i = 0; i < 15_000; i++) {
            deltas.add(new BridgeControlWire.DeltaItem(i, 0, 0x100L + i));
        }
        List<BridgeControlWire.BaseMergeItem> merges = List.of(
                new BridgeControlWire.BaseMergeItem(0, 0, 0L, 0xCAFEBABEL, new short[]{0}, new long[]{0x111L}),
                new BridgeControlWire.BaseMergeItem(1, 0, 0L, 0xDEADBEEFL, new short[]{1}, new long[]{0x222L}));
        List<byte[]> packets = MctgNeoServer.encodeBeatSlices(overworld, deltas, merges, 64 * 1024);
        assertTrue(packets.size() >= 2);
        var firstPacket = (BridgeControlWire.Beat15sUpdate) BridgeControlWire.decode(packets.getFirst());
        assertEquals(2, firstPacket.merges().size(),
                "First Beat15sUpdate slice MUST carry BaseMergeItems ahead of trailing DeltaItems!");
    }

    @Test
    void asyncUnloadSnapshotAndColdBaseBatchEmitDirectV22rWithoutOverwritingLiveEdits(@TempDir Path dir)
            throws Exception {
        String dim = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("cluster", "srv-cold", "world-cold", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var litSec = new NeoForgeYBandPublisher.DetachedSection(4, null, biomes, null, sky);

        try (var store = cfg.createRegionStore(dir.resolve("store-cold"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test");
             var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null)) {

            // 1. Live unload snapshot packs & commits asynchronously via V22PublishPipeline.submitCapturedColumn
            assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                    store.currentEpoch(), dim, 2, 3, -4, 19, true, List.of(litSec)));
            long dl = System.currentTimeMillis() + 3_000L;
            while (store.activeDeltaCountTotal() < 1 && System.currentTimeMillis() < dl) {
                Thread.sleep(15);
            }
            assertTrue(pipe.awaitIdle(3_000L));
            assertEquals(1, store.activeDeltaCountTotal(), "Async unload snapshot MUST commit live Delta(2,3)");
            var liveSnapBefore = store.snapshotRegion(dim, 0, 0);
            assertNotNull(liveSnapBefore);
            short liveIdx = (short) CdnUrlSchema.localChunkIndex(2, 3);
            assertEquals(liveIdx, liveSnapBefore.deltaIndices()[0]);
            long liveDeltaHash = liveSnapBefore.deltaHashes64()[0];

            // 2. Cold 8x8 partial tile batch (<64 columns, including (2,3)!) commits directly into .v22r Base
            //    WITHOUT overwriting live-modified column (2,3) and WITHOUT creating .v22c Delta fragmentation!
            List<V22Codec.ColumnPayload> coldBatch = new ArrayList<>();
            for (int cx = 0; cx < 10; cx++) {
                coldBatch.add(V22Codec.ColumnPayload.allAir(cx, 3, -4, 19, true));
            }
            assertTrue(publisher.commitColdBaseBatch(store.currentEpoch(), dim, 0, 0, coldBatch));

            var snapAfter = store.snapshotRegion(dim, 0, 0);
            assertNotNull(snapAfter);
            assertNotEquals(0L, snapAfter.baseHash64(),
                    "Sub-64 cold batch MUST directly produce a .v22r Base file (zero permanent fragmentation)");
            assertEquals(1, snapAfter.deltaIndices().length,
                    "Cold Base batch MUST NOT add .v22c Deltas and MUST preserve live active Delta(2,3)");
            assertEquals(liveIdx, snapAfter.deltaIndices()[0]);
            assertEquals(liveDeltaHash, snapAfter.deltaHashes64()[0]);

            // Verify Base .v22r contains the 9 cold columns while skipping live-touched (2,3)!
            byte[] baseBytes = store.readBlobBytes(V22Codec.KIND_BASE, dim, 0, 0, snapAfter.baseHash64());
            assertNotNull(baseBytes);
            V22Codec.BasePayload decodedBase = V22Codec.decodeBase(baseBytes, snapAfter.baseHash64());
            assertFalse(decodedBase.isColumnPresent(liveIdx),
                    "Cold Base batch MUST skip column (2,3) that already has live activity!");
            assertTrue(decodedBase.isColumnPresent(CdnUrlSchema.localChunkIndex(0, 3)));
            assertTrue(decodedBase.isColumnPresent(CdnUrlSchema.localChunkIndex(9, 3)));
        }
    }

    @Test
    void concurrentUnloadPackAndReloadMarkDirtyNeverWipesFreshLiveDirtyTodoAndCleansTracking(@TempDir Path dir)
            throws Exception {
        String dimension = "minecraft:overworld";
        String dim = CdnUrlSchema.encodeDimensionKey(dimension);
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.lodGenerateThreads = 2;
        var id = new CdnIdentity("cluster", "srv-unload-race", "world-race", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION);

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var oldUnloadSec = new NeoForgeYBandPublisher.DetachedSection(1, null, biomes, null, sky);
        var newLiveSec = new NeoForgeYBandPublisher.DetachedSection(10, null, biomes, null, sky);
        var directNewSec = new NeoForgeYBandPublisher.DetachedSection(12, null, biomes, null, sky);

        long expectedNewLiveHash = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(4, 7, -4, 19, true, List.of(newLiveSec)), 3).hash64();
        long expectedDirectHash = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(5, 8, -4, 19, true, List.of(directNewSec)), 3).hash64();

        try (var store = cfg.createRegionStore(dir.resolve("store-unload-race"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of(dimension, "off"));
            try (var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> policy)) {
                var key47 = new V22PublishPipeline.ColumnKey(dim, 4, 7);

                // Sub-probe A: E1 (old unload snapshot) finishes packing and pauses right before acquiring packLock;
                //              chunk reloads and player edits E2 via markDirtyDim -> E1 MUST abort and NEVER wipe E2!
                CountDownLatch e1ReadyToSubmit = new CountDownLatch(1);
                CountDownLatch releaseE1 = new CountDownLatch(1);
                publisher.beforePackSubmitHookForTest = k -> {
                    if (k.equals(key47)) {
                        e1ReadyToSubmit.countDown();
                        try {
                            releaseE1.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                };

                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 4, 7, -4, 19, true, List.of(oldUnloadSec)));
                assertTrue(e1ReadyToSubmit.await(3, TimeUnit.SECONDS));

                // Reload + new live block edit E2 on (4, 7)
                publisher.markDirtyDim(dim, 4, 7);
                assertTrue(publisher.isMutatedLiveForTest(key47));
                assertTrue(publisher.isPendingDirtyLiveForTest(key47));

                publisher.beforePackSubmitHookForTest = null;
                releaseE1.countDown();

                long dlClean1 = System.currentTimeMillis() + 3_000L;
                while (publisher.pendingDetachedTaskCountForTest() > 0 && System.currentTimeMillis() < dlClean1) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));
                assertEquals(0, store.activeDeltaCountTotal(),
                        "Superseded old unload snapshot E1 MUST NOT commit to store");
                assertEquals(0, publisher.trackedDetachedSeqCountForTest(),
                        "Idle latestDetachedSeq MUST be cleaned to zero entries");

                // E2's dirty todo MUST still be intact in V22PublishPipeline!
                var polled = pipe.pollDirtyBatch(16, null);
                assertEquals(List.of(key47), polled,
                        "In-flight old unload snapshot MUST NEVER wipe freshly marked live dirty todo E2!");

                assertTrue(publisher.captureAndSchedulePolled(dimension, Optional.empty(), key47,
                        (snap, mask) -> publisher.scheduleDetachedPolledForTest(
                                snap.catalogEpoch(), key47, -4, 19, true, List.of(newLiveSec))));
                long dlE2 = System.currentTimeMillis() + 3_000L;
                while (store.getActiveDeltaHash(dim, 4, 7) != expectedNewLiveHash && System.currentTimeMillis() < dlE2) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));
                assertEquals(expectedNewLiveHash, store.getActiveDeltaHash(dim, 4, 7));
                assertFalse(publisher.isMutatedLiveForTest(key47));
                assertFalse(publisher.isPendingDirtyLiveForTest(key47));

                // Sub-probe B: commitColumnDirect and markLoadedDim also supersede an in-flight unload under packLock
                var key58 = new V22PublishPipeline.ColumnKey(dim, 5, 8);
                var key68 = new V22PublishPipeline.ColumnKey(dim, 6, 8);
                CountDownLatch subBEntered = new CountDownLatch(2);
                CountDownLatch releaseSubB = new CountDownLatch(1);
                publisher.beforePackSubmitHookForTest = k -> {
                    if (k.equals(key58) || k.equals(key68)) {
                        subBEntered.countDown();
                        try {
                            releaseSubB.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                };

                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 5, 8, -4, 19, true, List.of(oldUnloadSec)));
                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 6, 8, -4, 19, true, List.of(oldUnloadSec)));
                assertTrue(subBEntered.await(3, TimeUnit.SECONDS));

                assertTrue(publisher.commitColumnDirect(
                        store.currentEpoch(), dim, 5, 8, -4, 19, true, List.of(directNewSec)));
                publisher.markLoadedDim(dim, 6, 8);

                publisher.beforePackSubmitHookForTest = null;
                releaseSubB.countDown();
                long dlClean2 = System.currentTimeMillis() + 3_000L;
                while (publisher.pendingDetachedTaskCountForTest() > 0 && System.currentTimeMillis() < dlClean2) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));

                assertEquals(expectedDirectHash, store.getActiveDeltaHash(dim, 5, 8),
                        "Paused old unload on (5,8) MUST NOT overwrite commitColumnDirect!");
                assertEquals(0L, store.getActiveDeltaHash(dim, 6, 8),
                        "Paused old unload on (6,8) MUST yield to markLoadedDim seed!");
                assertEquals(List.of(key68), pipe.pollDirtyBatch(16, null),
                        "markLoadedDim dirty entry MUST NOT be wiped by superseded unload!");
                pipe.releaseUnscheduled(key68, false);

                assertEquals(0, publisher.trackedDetachedSeqCountForTest());
                assertEquals(0, publisher.pendingDetachedTaskCountForTest());
            }
        }
    }

    @Test
    void rejectedPackExecutionRestoresMutatedLiveStateRequeuesDirtyAndLeavesZeroResidualTracking(@TempDir Path dir)
            throws Exception {
        String dimension = "minecraft:overworld";
        String dim = CdnUrlSchema.encodeDimensionKey(dimension);
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.lodGenerateThreads = 1; // 1 worker thread + packQueueCapacity=1 -> 3rd task triggers RejectedExecutionException!
        var id = new MctgSubServerConfig.PublishedPolicySnapshot(
                new CdnIdentity("cluster", "srv-reject", "world-rej", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION),
                1L,
                Map.of(dimension, "off")).identity();

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var editSec = new NeoForgeYBandPublisher.DetachedSection(8, null, biomes, null, sky);
        long expectedEditHash = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(9, 9, -4, 19, true, List.of(editSec)), 3).hash64();

        try (var store = cfg.createRegionStore(dir.resolve("store-reject"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of(dimension, "off"));
            try (var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> policy, 1)) {
                var blockerKey = new V22PublishPipeline.ColumnKey(dim, 0, 0);
                CountDownLatch blockerEntered = new CountDownLatch(1);
                CountDownLatch releaseBlocker = new CountDownLatch(1);
                publisher.beforePackSubmitHookForTest = k -> {
                    if (k.equals(blockerKey)) {
                        blockerEntered.countDown();
                        try {
                            releaseBlocker.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                };

                // Occupy the single pack worker (0,0) and the single queue slot (1,0)
                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 0, 0, -4, 19, true, List.of()));
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS));
                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 1, 0, -4, 19, true, List.of()));
                assertEquals(2, publisher.trackedDetachedSeqCountForTest());
                assertEquals(2, publisher.pendingDetachedTaskCountForTest());

                // 1. Live dirty chunk (9, 9) polled while packExecutor is saturated -> RejectedExecutionException!
                var key99 = new V22PublishPipeline.ColumnKey(dim, 9, 9);
                publisher.markDirtyDim(dim, 9, 9);
                assertTrue(publisher.isMutatedLiveForTest(key99));
                assertEquals(List.of(key99), pipe.pollDirtyBatch(16, null));

                assertFalse(publisher.captureAndSchedulePolled(dimension, Optional.empty(), key99,
                        (snap, mask) -> publisher.scheduleDetachedPolledForTest(
                                snap.catalogEpoch(), key99, -4, 19, true, List.of(editSec))),
                        "Saturated packExecutor MUST return false from captureAndSchedulePolled");
                pipe.releaseUnscheduled(key99, true);

                assertTrue(publisher.isMutatedLiveForTest(key99),
                        "Rejected captureAndSchedule MUST NOT lose mutatedLiveChunks!");
                assertTrue(publisher.isPendingDirtyLiveForTest(key99),
                        "Rejected captureAndSchedule MUST preserve pendingDirtyLive!");
                assertEquals(2, publisher.trackedDetachedSeqCountForTest(),
                        "Rejected scheduleDetachedPayload MUST NOT leak latestDetachedSeq!");
                assertEquals(2, publisher.pendingDetachedTaskCountForTest());

                // 2. Direct unload snapshot rejection on (10, 10) MUST also roll back tracking maps cleanly
                assertThrows(RejectedExecutionException.class, () ->
                        publisher.submitDetachedUnloadSnapshotForTest(
                                store.currentEpoch(), dim, 10, 10, -4, 19, true, List.of()));
                assertEquals(2, publisher.trackedDetachedSeqCountForTest(),
                        "Rejected unload snapshot MUST roll back latestDetachedSeq with zero leak!");
                assertEquals(2, publisher.pendingDetachedTaskCountForTest());

                // 3. Drain blockers -> re-poll (9, 9) -> succeeds, commits edit, and cleans all tracking maps to 0!
                publisher.beforePackSubmitHookForTest = null;
                releaseBlocker.countDown();
                long dlDrain = System.currentTimeMillis() + 3_000L;
                while (publisher.pendingDetachedTaskCountForTest() > 0 && System.currentTimeMillis() < dlDrain) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));
                assertEquals(0, publisher.trackedDetachedSeqCountForTest());
                assertEquals(0, publisher.pendingDetachedTaskCountForTest());

                assertEquals(List.of(key99), pipe.pollDirtyBatch(16, null),
                        "Rejected live chunk (9,9) MUST remain requeued for next tick");
                assertTrue(publisher.captureAndSchedulePolled(dimension, Optional.empty(), key99,
                        (snap, mask) -> publisher.scheduleDetachedPolledForTest(
                                snap.catalogEpoch(), key99, -4, 19, true, List.of(editSec))));
                long dlCommit = System.currentTimeMillis() + 3_000L;
                while (store.getActiveDeltaHash(dim, 9, 9) != expectedEditHash && System.currentTimeMillis() < dlCommit) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));

                assertEquals(expectedEditHash, store.getActiveDeltaHash(dim, 9, 9));
                assertFalse(publisher.isMutatedLiveForTest(key99));
                assertFalse(publisher.isPendingDirtyLiveForTest(key99));
                assertEquals(0, publisher.trackedDetachedSeqCountForTest());
                assertEquals(0, publisher.pendingDetachedTaskCountForTest());
            }
        }
    }

    @Test
    void packQueueSaturationPreservesAlreadyQueuedSnapshotAndRecoversRejectedUnloadOnNextLoad(@TempDir Path dir)
            throws Exception {
        String dimension = "minecraft:overworld";
        String dim = CdnUrlSchema.encodeDimensionKey(dimension);
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.lodGenerateThreads = 1;
        var id = new CdnIdentity("cluster", "srv-sat-preserve", "world-sat", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION);

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var secV1 = new NeoForgeYBandPublisher.DetachedSection(3, null, biomes, null, sky);
        var secV2 = new NeoForgeYBandPublisher.DetachedSection(14, null, biomes, null, sky);
        var secAncient88 = new NeoForgeYBandPublisher.DetachedSection(0, null, biomes, null, sky);
        var secFinal88 = new NeoForgeYBandPublisher.DetachedSection(9, null, biomes, null, sky);

        long hashV1 = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(7, 7, -4, 19, true, List.of(secV1)), 3).hash64();
        long hashV2 = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(7, 7, -4, 19, true, List.of(secV2)), 3).hash64();
        long hashAncient88 = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(8, 8, -4, 19, true, List.of(secAncient88)), 3).hash64();
        long hashFinal88 = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(8, 8, -4, 19, true, List.of(secFinal88)), 3).hash64();
        assertNotEquals(hashV1, hashV2);
        assertNotEquals(hashAncient88, hashFinal88);

        try (var store = cfg.createRegionStore(dir.resolve("store-sat-preserve"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of(dimension, "off"));
            try (var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> policy, 1)) {
                // Pre-publish ancient version of (8, 8) so isColumnPublished(8, 8) is already true!
                assertTrue(publisher.commitColumnDirect(
                        store.currentEpoch(), dim, 8, 8, -4, 19, true, List.of(secAncient88)));
                assertEquals(hashAncient88, store.getActiveDeltaHash(dim, 8, 8));

                var blockerKey = new V22PublishPipeline.ColumnKey(dim, 0, 0);
                var key77 = new V22PublishPipeline.ColumnKey(dim, 7, 7);
                var key88 = new V22PublishPipeline.ColumnKey(dim, 8, 8);
                CountDownLatch blockerEntered = new CountDownLatch(1);
                CountDownLatch releaseBlocker = new CountDownLatch(1);
                publisher.beforePackSubmitHookForTest = k -> {
                    if (k.equals(blockerKey)) {
                        blockerEntered.countDown();
                        try {
                            releaseBlocker.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                };

                // 1. Worker holds blocker(0,0); single queue slot holds V1 for (7,7)!
                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 0, 0, -4, 19, true, List.of()));
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS));
                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 7, 7, -4, 19, true, List.of(secV1)));

                // 2. Queue is now full -> V2 for (7,7) AND final unload for already-published (8,8) are rejected!
                assertThrows(RejectedExecutionException.class, () ->
                        publisher.submitDetachedUnloadSnapshotForTest(
                                store.currentEpoch(), dim, 7, 7, -4, 19, true, List.of(secV2)));
                assertThrows(RejectedExecutionException.class, () ->
                        publisher.submitDetachedUnloadSnapshotForTest(
                                store.currentEpoch(), dim, 8, 8, -4, 19, true, List.of(secFinal88)));

                assertTrue(publisher.isRejectedUnloadReseedPendingForTest(key77),
                        "Rejected newer unload on (7,7) MUST record reseed recovery marker");
                assertTrue(publisher.isRejectedUnloadReseedPendingForTest(key88),
                        "Rejected final unload on already-published (8,8) MUST record reseed recovery marker");

                // 3. Drain queue: already-queued V1 on (7,7) MUST NOT have been invalidated by rejected V2!
                publisher.beforePackSubmitHookForTest = null;
                releaseBlocker.countDown();
                long dl1 = System.currentTimeMillis() + 3_000L;
                while (publisher.pendingDetachedTaskCountForTest() > 0 && System.currentTimeMillis() < dl1) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));
                assertEquals(hashV1, store.getActiveDeltaHash(dim, 7, 7),
                        "Rejected V2 MUST NOT invalidate already-queued V1; V1 MUST still commit rather than losing both!");

                // 4. Next time player walks back: markLoadedDim on BOTH already-published (7,7) and (8,8)
                //    MUST hit the rejected-unload recovery marker and enqueue fresh captures!
                publisher.markLoadedDim(dim, 7, 7);
                publisher.markLoadedDim(dim, 8, 8);
                var recoveredBatch = new HashSet<>(pipe.pollDirtyBatch(16, null));
                assertEquals(Set.of(key77, key88), recoveredBatch,
                        "markLoadedDim MUST reseed published chunks that had rejected unload snapshots!");

                assertTrue(publisher.captureAndSchedulePolled(dimension, Optional.empty(), key77,
                        (snap, mask) -> publisher.scheduleDetachedPolledForTest(
                                snap.catalogEpoch(), key77, -4, 19, true, List.of(secV2))));
                assertTrue(publisher.captureAndSchedulePolled(dimension, Optional.empty(), key88,
                        (snap, mask) -> publisher.scheduleDetachedPolledForTest(
                                snap.catalogEpoch(), key88, -4, 19, true, List.of(secFinal88))));

                long dl2 = System.currentTimeMillis() + 3_000L;
                while ((store.getActiveDeltaHash(dim, 7, 7) != hashV2
                        || store.getActiveDeltaHash(dim, 8, 8) != hashFinal88)
                        && System.currentTimeMillis() < dl2) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));

                assertEquals(hashV2, store.getActiveDeltaHash(dim, 7, 7));
                assertEquals(hashFinal88, store.getActiveDeltaHash(dim, 8, 8));
                assertFalse(publisher.isRejectedUnloadReseedPendingForTest(key77));
                assertFalse(publisher.isRejectedUnloadReseedPendingForTest(key88));
                assertEquals(0, publisher.trackedDetachedSeqCountForTest());
                assertEquals(0, publisher.pendingDetachedTaskCountForTest());
            }
        }
    }

    @Test
    void overflowDirectWriteNeverHoldsSharedPackStripeLockOrBlocksSameStripeMainThreadMarkDirty(@TempDir Path dir)
            throws Exception {
        String dimension = "minecraft:overworld";
        String dim = CdnUrlSchema.encodeDimensionKey(dimension);
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.lodGenerateThreads = 2;
        var id = new CdnIdentity("cluster", "srv-nonblock-stripe", "world-stripe", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION);

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var overflowSec00 = new NeoForgeYBandPublisher.DetachedSection(5, null, biomes, null, sky);

        var key00 = new V22PublishPipeline.ColumnKey(dim, 0, 0);
        var key64_0 = new V22PublishPipeline.ColumnKey(dim, 64, 0);
        // Also find an explicit ColumnKey guaranteed to collide on the exact same 64-way packStripe as (0, 0)!
        int targetStripe = NeoForgeYBandPublisher.packStripe(key00);
        V22PublishPipeline.ColumnKey collidingKey = null;
        for (int cz = 1; cz <= 512; cz++) {
            var cand = new V22PublishPipeline.ColumnKey(dim, 0, cz);
            if (NeoForgeYBandPublisher.packStripe(cand) == targetStripe) {
                collidingKey = cand;
                break;
            }
        }
        assertNotNull(collidingKey);
        assertEquals(targetStripe, NeoForgeYBandPublisher.packStripe(collidingKey));

        try (var store = cfg.createRegionStore(dir.resolve("store-nonblock-stripe"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of(dimension, "off"));
            try (var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> policy)) {
                publisher.forceOverflowDirectWriteForTest = true;

                CountDownLatch overflowWritePaused = new CountDownLatch(1);
                CountDownLatch releaseOverflowWrite = new CountDownLatch(1);
                publisher.beforeOverflowDirectWriteHookForTest = k -> {
                    if (k.equals(key00)) {
                        overflowWritePaused.countDown();
                        try {
                            releaseOverflowWrite.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                };

                // 1. Trigger unload overflow direct write on (0, 0) and freeze it mid-write!
                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 0, 0, -4, 19, true, List.of(overflowSec00)));
                assertTrue(overflowWritePaused.await(3, TimeUnit.SECONDS),
                        "Overflow direct write on (0,0) must enter paused write hook");

                // 2. While (0, 0) overflow write is completely frozen, game main thread calls markDirtyDim
                //    on (64, 0) AND on exact same-stripe collidingKey: MUST complete immediately without BLOCKED!
                final V22PublishPipeline.ColumnKey sameStripe = collidingKey;
                CountDownLatch mainCallsDone = new CountDownLatch(1);
                Thread simulatedServerThread = new Thread(() -> {
                    publisher.markDirtyDim(dim, 64, 0);
                    publisher.markDirtyDim(dim, sameStripe.chunkX(), sameStripe.chunkZ());
                    mainCallsDone.countDown();
                }, "simulated-neoforge-main-thread");
                simulatedServerThread.start();

                assertTrue(mainCallsDone.await(500, TimeUnit.MILLISECONDS),
                        "Main-thread markDirty on (64,0) and same-stripe chunk MUST NEVER block on paused (0,0) overflow write!");
                simulatedServerThread.join(1_000L);
                assertNotEquals(Thread.State.BLOCKED, simulatedServerThread.getState());

                var polledWhilePaused = new HashSet<>(pipe.pollDirtyBatch(16, null));
                assertEquals(Set.of(key64_0, sameStripe), polledWhilePaused);
                pipe.releaseUnscheduled(key64_0, false);
                pipe.releaseUnscheduled(sameStripe, false);

                // 3. Release (0, 0) overflow write and verify clean completion
                publisher.beforeOverflowDirectWriteHookForTest = null;
                publisher.forceOverflowDirectWriteForTest = false;
                releaseOverflowWrite.countDown();

                long dl = System.currentTimeMillis() + 3_000L;
                while (publisher.pendingDetachedTaskCountForTest() > 0 && System.currentTimeMillis() < dl) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));
                assertNotEquals(0L, store.getActiveDeltaHash(dim, 0, 0));
                assertEquals(0, publisher.trackedDetachedSeqCountForTest());
                assertEquals(0, publisher.pendingDetachedTaskCountForTest());
            }
        }
    }

    @Test
    void pausedOverflowDirectWriteRejectedByPipelineCommitOrderAfterNewerEncodePoolCommitLands(@TempDir Path dir)
            throws Exception {
        String dimension = "minecraft:overworld";
        String dim = CdnUrlSchema.encodeDimensionKey(dimension);
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.lodGenerateThreads = 2; // 2 pack threads so V2 packs & submits to encodePool while V1 is paused!
        var id = new CdnIdentity("cluster", "srv-commit-order", "world-order", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION);

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var staleSecV1 = new NeoForgeYBandPublisher.DetachedSection(2, null, biomes, null, sky);
        var freshSecV2 = new NeoForgeYBandPublisher.DetachedSection(15, null, biomes, null, sky);

        long hashV1 = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(3, 5, -4, 19, true, List.of(staleSecV1)), 3).hash64();
        long hashV2 = V22Codec.encodeDelta(
                NeoForgeYBandPublisher.buildColumnPayload(3, 5, -4, 19, true, List.of(freshSecV2)), 3).hash64();
        assertNotEquals(hashV1, hashV2);

        try (var store = cfg.createRegionStore(dir.resolve("store-commit-order"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of(dimension, "off"));
            try (var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> policy)) {
                var key35 = new V22PublishPipeline.ColumnKey(dim, 3, 5);

                // 1. Old unload V1 reserves commitOrder_V1 and pauses inside runOverflowDirectWrite
                //    AFTER passing its pre-write freshness check!
                publisher.forceOverflowDirectWriteForTest = true;
                CountDownLatch v1PausedInDirectWrite = new CountDownLatch(1);
                CountDownLatch releaseV1DirectWrite = new CountDownLatch(1);
                publisher.beforeOverflowDirectWriteHookForTest = k -> {
                    if (k.equals(key35)) {
                        v1PausedInDirectWrite.countDown();
                        try {
                            releaseV1DirectWrite.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                };

                assertTrue(publisher.submitDetachedUnloadSnapshotForTest(
                        store.currentEpoch(), dim, 3, 5, -4, 19, true, List.of(staleSecV1)));
                assertTrue(v1PausedInDirectWrite.await(3, TimeUnit.SECONDS),
                        "Old unload V1 must pause right before encodeAndCommitDirectWithOrder");

                // 2. While V1 is frozen mid-direct-write, encodePool opens up, chunk (3,5) reloads with V2,
                //    reserves higher commitOrder_V2, and lands on disk via submitCapturedColumn -> encodePool!
                publisher.forceOverflowDirectWriteForTest = false;
                publisher.markDirtyDim(dim, 3, 5);
                assertEquals(List.of(key35), pipe.pollDirtyBatch(16, null));
                assertTrue(publisher.captureAndSchedulePolled(dimension, Optional.empty(), key35,
                        (snap, mask) -> publisher.scheduleDetachedPolledForTest(
                                snap.catalogEpoch(), key35, -4, 19, true, List.of(freshSecV2))));

                long dlV2 = System.currentTimeMillis() + 3_000L;
                while (store.getActiveDeltaHash(dim, 3, 5) != hashV2 && System.currentTimeMillis() < dlV2) {
                    Thread.sleep(10);
                }
                assertEquals(hashV2, store.getActiveDeltaHash(dim, 3, 5),
                        "Newer V2 must commit via encodePool while V1 is still paused");

                // 3. Resume V1's paused overflow direct write: V22PublishPipeline MUST reject stale commitOrder_V1!
                publisher.beforeOverflowDirectWriteHookForTest = null;
                releaseV1DirectWrite.countDown();

                long dlDrain = System.currentTimeMillis() + 3_000L;
                while (publisher.pendingDetachedTaskCountForTest() > 0 && System.currentTimeMillis() < dlDrain) {
                    Thread.sleep(10);
                }
                assertTrue(pipe.awaitIdle(3_000L));

                assertEquals(hashV2, store.getActiveDeltaHash(dim, 3, 5),
                        "Resumed stale overflow direct write V1 MUST be rejected by commitOrder and NEVER overwrite V2!");
                var beats = pipe.flushReadyBeat();
                assertEquals(1, beats.size());
                assertEquals(1, beats.getFirst().deltas().size());
                assertEquals(hashV2, beats.getFirst().deltas().getFirst().colHash64(),
                        "Beat15sUpdate broadcast MUST carry V2 hash, never stale V1!");
                assertFalse(pipe.hasLiveColumnActivity(dim, 3, 5),
                        "inFlightLiveSeq MUST be completely reclaimed once both V2 and rejected V1 finish");
                assertEquals(0, publisher.trackedDetachedSeqCountForTest());
                assertEquals(0, publisher.pendingDetachedTaskCountForTest());
            }
        }
    }

    @Test
    void phase2ServerHotPathOptimizationsPreserveBaselineBeatExplosionAndBiomeSemantics(@TempDir Path dir)
            throws Exception {
        String dim = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var id = new CdnIdentity("cluster", "srv-p2", "world-p2", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION);

        // 1. Pre-filtered collectUnsentBaselineRegions skips already-sent regions before touching V22RegionStore
        try (var store = V22RegionStore.open(dir.resolve("store-p2"), id, 600L)) {
            var d00 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(1, 2, -4, 19, true), 3);
            store.putDelta(dim, 1, 2, d00);

            Set<Long> sentRegions = new HashSet<>();
            var firstPass = MctgNeoServer.collectUnsentBaselineRegions(store, dim, 0, 0, 32, sentRegions);
            assertEquals(1, firstPass.size());
            assertEquals(0, firstPass.getFirst().regionX());
            assertEquals(0, firstPass.getFirst().regionZ());
            assertEquals(1, sentRegions.size(), "Unpublished regions in window MUST NOT be marked sent prematurely");

            // Stationary second pass: 0 unsent regions
            var stationaryPass = MctgNeoServer.collectUnsentBaselineRegions(store, dim, 0, 0, 32, sentRegions);
            assertTrue(stationaryPass.isEmpty());

            // Newly published region (1, 0) in view is picked up cleanly on next check
            var d10 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(18, 2, -4, 19, true), 3);
            store.putDelta(dim, 18, 2, d10);
            var thirdPass = MctgNeoServer.collectUnsentBaselineRegions(store, dim, 0, 0, 32, sentRegions);
            assertEquals(1, thirdPass.size());
            assertEquals(1, thirdPass.getFirst().regionX());
            assertEquals(0, thirdPass.getFirst().regionZ());
            assertEquals(2, sentRegions.size());
        }

        // 2. BeatBroadcastPlan: O(1) disjoint skip, shared full-containment slices, and exact partial filtering
        assertNull(V22ServerSyncHelper.BeatBroadcastPlan.create(
                new BridgeControlWire.Beat15sUpdate(dim, List.of(), List.of()), 64 * 1024));

        var nearDelta = new BridgeControlWire.DeltaItem(2, 3, 0x1111L);
        var farEastDelta = new BridgeControlWire.DeltaItem(200, 3, 0x2222L);
        var nearMerge = new BridgeControlWire.BaseMergeItem(0, 0, 0L, 0xAAAAL, new short[]{0}, new long[]{0x99L});
        var beat = new BridgeControlWire.Beat15sUpdate(dim, List.of(nearDelta, farEastDelta), List.of(nearMerge));
        var plan = V22ServerSyncHelper.BeatBroadcastPlan.create(beat, 64 * 1024);
        assertNotNull(plan);

        // Disjoint distant player at (5000, 5000) -> empty in O(1)
        assertTrue(plan.packetsForPlayer(5_000, 5_000, 64, MctgNeoServer.BEAT_PUSH_MARGIN_CHUNKS).isEmpty());

        // Two nearby full-containment players -> share exact same encoded packet instances!
        List<byte[]> fullA = plan.packetsForPlayer(100, 0, 160, MctgNeoServer.BEAT_PUSH_MARGIN_CHUNKS);
        List<byte[]> fullB = plan.packetsForPlayer(90, 5, 160, MctgNeoServer.BEAT_PUSH_MARGIN_CHUNKS);
        assertEquals(1, fullA.size());
        assertSame(fullA, fullB, "Full-containment players MUST share the pre-encoded packet list");
        assertSame(fullA.getFirst(), fullB.getFirst(), "Full-containment players MUST share exact byte[] packet");
        List<byte[]> refFull = MctgNeoServer.encodeBeatSlices(
                dim, List.of(nearDelta, farEastDelta), List.of(nearMerge), 64 * 1024);
        assertArrayEquals(refFull.getFirst(), fullA.getFirst());

        // Partial-overlap player at (-50, 0) with radius=32 (maxDist = 32 + 64 = 96 -> X window [-146, 46]):
        // includes nearDelta(2,3) & nearMerge(rCx=8,rCz=8), excludes farEastDelta(200,3)!
        List<byte[]> partial = plan.packetsForPlayer(-50, 0, 32, MctgNeoServer.BEAT_PUSH_MARGIN_CHUNKS);
        assertEquals(1, partial.size());
        var decodedPartial = (BridgeControlWire.Beat15sUpdate) BridgeControlWire.decode(partial.getFirst());
        assertEquals(List.of(nearDelta), decodedPartial.deltas());
        assertEquals(1, decodedPartial.merges().size());
        var gotMerge = decodedPartial.merges().getFirst();
        assertEquals(nearMerge.regionX(), gotMerge.regionX());
        assertEquals(nearMerge.regionZ(), gotMerge.regionZ());
        assertEquals(nearMerge.newBaseHash64(), gotMerge.newBaseHash64());
        assertArrayEquals(nearMerge.absorbedIndices(), gotMerge.absorbedIndices());
        assertArrayEquals(nearMerge.absorbedHashes64(), gotMerge.absorbedHashes64());

        // 3. Explosion chunk deduplication: 400 blocks in 1 chunk -> 1 call; 400 blocks across 4 chunks -> 4 calls
        List<BlockPos> singleChunkBlocks = new ArrayList<>(400);
        for (int i = 0; i < 400; i++) {
            singleChunkBlocks.add(new BlockPos(32 + (i & 15), 64 + (i >> 4), -48 + ((i >> 2) & 15)));
        }
        List<Long> singleHits = new ArrayList<>();
        MctgNeoServer.forEachUniqueAffectedChunk(singleChunkBlocks, (cx, cz) -> singleHits.add(ChunkPos.asLong(cx, cz)));
        assertEquals(List.of(ChunkPos.asLong(2, -3)), singleHits);

        List<BlockPos> multiChunkBlocks = new ArrayList<>(400);
        for (int i = 0; i < 100; i++) {
            multiChunkBlocks.add(new BlockPos(0 + (i & 15), 70, 0));
            multiChunkBlocks.add(new BlockPos(16 + (i & 15), 70, 0));
            multiChunkBlocks.add(new BlockPos(0 + (i & 15), 70, 16));
            multiChunkBlocks.add(new BlockPos(-16 + (i & 15), 70, -16));
        }
        List<Long> multiHits = new ArrayList<>();
        MctgNeoServer.forEachUniqueAffectedChunk(multiChunkBlocks, (cx, cz) -> multiHits.add(ChunkPos.asLong(cx, cz)));
        assertEquals(
                List.of(ChunkPos.asLong(0, 0), ChunkPos.asLong(1, 0), ChunkPos.asLong(0, 1), ChunkPos.asLong(-1, -1)),
                multiHits);

        // 4. BiomeIdentityCursor reference-equality cache across 24 sections (1,536 biome cells -> 1 lookup miss!)
        HolderOwner<Biome> owner = new HolderOwner<>() {};
        Holder<Biome> plainsHolder = Holder.Reference.createStandAlone(
                owner,
                ResourceKey.create(Registries.BIOME, ResourceLocation.withDefaultNamespace("plains")));
        Holder<Biome> groveHolder = Holder.Reference.createStandAlone(
                owner,
                ResourceKey.create(Registries.BIOME, ResourceLocation.withDefaultNamespace("grove")));
        IdMapper<Holder<Biome>> biomeMap = new IdMapper<>(4);
        biomeMap.add(plainsHolder);
        biomeMap.add(groveHolder);

        PalettedContainer<Holder<Biome>> uniformPlains = new PalettedContainer<>(
                biomeMap, plainsHolder, PalettedContainer.Strategy.SECTION_BIOMES);
        var biomeCursor = new NeoForgeYBandPublisher.BiomeIdentityCursor();
        for (int sec = 0; sec < 24; sec++) {
            String[] names = biomeCursor.extractSectionBiomes(uniformPlains);
            assertEquals(64, names.length);
            assertEquals("minecraft:plains", names[0]);
            assertEquals("minecraft:plains", names[63]);
        }
        assertEquals(1, biomeCursor.lookupMissesForTest(),
                "24 uniform-biome sections (1,536 cells) MUST resolve Holder<Biome> key only ONCE!");

        PalettedContainer<Holder<Biome>> splitBiome = new PalettedContainer<>(
                biomeMap, plainsHolder, PalettedContainer.Strategy.SECTION_BIOMES);
        splitBiome.set(3, 3, 3, groveHolder);
        String[] splitNames = biomeCursor.extractSectionBiomes(splitBiome);
        assertEquals("minecraft:plains", splitNames[0]);
        assertEquals("minecraft:grove", splitNames[63]);
        assertEquals(2, biomeCursor.lookupMissesForTest());
    }

    private static Path resolveRepoFile(String relativePath) {
        Path cur = Path.of("").toAbsolutePath();
        for (int i = 0; i < 5 && cur != null; i++, cur = cur.getParent()) {
            Path candidate = cur.resolve(relativePath);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("Cannot locate " + relativePath);
    }

    private static net.minecraft.world.level.chunk.LevelChunk allocateUninitializedLevelChunk() throws Exception {
        var f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) f.get(null);
        return (net.minecraft.world.level.chunk.LevelChunk) unsafe.allocateInstance(
                net.minecraft.world.level.chunk.LevelChunk.class);
    }

    @Test
    void pseudoDirtySuppressionOffThreadLazyExpansionAndGracefulPackExecutorDrain(@TempDir Path dir)
            throws Exception {
        // 1. S-P0-2 & S-P1-2 wiring pin on LSSNeoMod & NeoForgeYBandPublisher:
        //    NeighborNotifyEvent MUST NOT be registered; PlayerRespawnEvent MUST be wired;
        //    captureBeforeUnload MUST NOT trigger on vanilla !chunk.isUnsaved().
        String modSrc = Files.readString(
                resolveRepoFile("neoforge/src/main/java/dev/vox/lss/neoforge/LSSNeoMod.java"));
        assertFalse(modSrc.contains("NeighborNotifyEvent"),
                "LSSNeoMod MUST NOT register NeighborNotifyEvent (eliminates redstone/fluid neighbor dirty storm)");
        assertTrue(modSrc.contains("PlayerRespawnEvent") && modSrc.contains("onPlayerRespawn"),
                "LSSNeoMod MUST wire PlayerRespawnEvent to MctgNeoServer::onPlayerRespawn");

        String pubSrc = Files.readString(
                resolveRepoFile("neoforge/src/main/java/dev/vox/lss/mctg/server/NeoForgeYBandPublisher.java"));
        assertFalse(pubSrc.contains("isUnsaved("),
                "NeoForgeYBandPublisher.captureBeforeUnload MUST NOT rely on vanilla chunk.isUnsaved()");

        // 2. S-P0-2: LSSServerNetworking.observeMctgChunkSave gates 5-min autosave on DirtyContentFilter content change
        var currentBytes = new AtomicReference<>(new byte[]{1, 2, 3, 4});
        var saveFilter = dev.vox.lss.networking.server.LSSServerNetworking.newMctgSaveFilterForTest(
                (cx, cz) -> currentBytes.get());
        saveFilter.seed("minecraft:overworld", 5, -3, currentBytes.get());

        var dummyChunk = allocateUninitializedLevelChunk();
        var dirtyCalls = new AtomicInteger();
        // Metadata-only autosave (identical section bytes) -> suppressed!
        assertFalse(dev.vox.lss.networking.server.LSSServerNetworking.observeMctgChunkSave(
                saveFilter, null, dummyChunk, "minecraft:overworld", 5, -3,
                (cx, cz) -> dirtyCalls.incrementAndGet()),
                "Unchanged 5-minute autosave MUST be suppressed by MCTG DirtyContentFilter");
        assertEquals(0, dirtyCalls.get());

        // Real block/light content edit -> marks dirty once, then suppresses subsequent identical autosaves!
        currentBytes.set(new byte[]{1, 2, 3, 99});
        assertTrue(dev.vox.lss.networking.server.LSSServerNetworking.observeMctgChunkSave(
                saveFilter, null, dummyChunk, "minecraft:overworld", 5, -3,
                (cx, cz) -> dirtyCalls.incrementAndGet()));
        assertEquals(1, dirtyCalls.get());
        assertFalse(dev.vox.lss.networking.server.LSSServerNetworking.observeMctgChunkSave(
                saveFilter, null, dummyChunk, "minecraft:overworld", 5, -3,
                (cx, cz) -> dirtyCalls.incrementAndGet()));
        assertEquals(1, dirtyCalls.get());

        // 3. S-P0-2 & S-P1-5: Lazy section expansion executes on vss-mctg-v22-pack background thread,
        //    and publisher.close() gracefully drains queued pack tasks instead of shutdownNow() dropping them!
        String dim = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        var cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.lodGenerateThreads = 1;
        var id = new CdnIdentity("cluster", "srv-drain", "world-drain", 1L, "off", CdnIdentity.CURRENT_SCHEMA_VERSION);

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        var sec = new NeoForgeYBandPublisher.DetachedSection(4, null, biomes, null, sky);

        try (var store = cfg.createRegionStore(dir.resolve("store-drain"), id);
             var pipe = newTestPipeline(store, new V22BaseCompactor(store, 64, 3));
             var tunnel = new SubServerTunnelService(cfg, id, store, "test")) {
            var expansionThreadName = new AtomicReference<String>();
            var firstTaskStarted = new CountDownLatch(1);
            var releaseFirstTask = new CountDownLatch(1);
            var publisher = new NeoForgeYBandPublisher(cfg, store, pipe, tunnel, () -> null);

            var key0 = new V22PublishPipeline.ColumnKey(dim, 0, 0);
            var key1 = new V22PublishPipeline.ColumnKey(dim, 1, 0);

            // Schedule task 0 (pauses on packExecutor) and task 1 (queued behind task 0 in packExecutor)
            assertTrue(publisher.scheduleLazyDetachedPayload(store.currentEpoch(), key0, -4, 19, true, () -> {
                expansionThreadName.set(Thread.currentThread().getName());
                firstTaskStarted.countDown();
                try {
                    releaseFirstTask.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return List.of(sec);
            }, false));
            assertTrue(firstTaskStarted.await(3, TimeUnit.SECONDS));
            assertTrue(expansionThreadName.get().startsWith("vss-mctg-v22-pack"),
                    "4096-state expansion & Anti-Xray masking MUST run on background packExecutor, never on server thread");

            assertTrue(publisher.scheduleLazyDetachedPayload(
                    store.currentEpoch(), key1, -4, 19, true, () -> List.of(sec), false));

            // Invoke publisher.close() on a separate thread while task 0 is running & task 1 is queued,
            // then release task 0 after 60ms: close() MUST drain BOTH tasks cleanly to pipeline!
            Thread closer = new Thread(publisher::close, "test-publisher-closer");
            closer.start();
            Thread.sleep(60);
            releaseFirstTask.countDown();
            closer.join(5_000L);
            assertFalse(closer.isAlive(), "publisher.close() must finish bounded graceful drain");

            assertTrue(pipe.awaitIdle(3_000L));
            assertNotEquals(0L, store.getActiveDeltaHash(dim, 0, 0),
                    "In-flight pack task (0,0) MUST survive close() drain and commit to store");
            assertNotEquals(0L, store.getActiveDeltaHash(dim, 1, 0),
                    "Queued pack task (1,0) MUST be drained before close() terminates packExecutor");
        }
    }

    @Test
    void dualEngineBypassOpEffectiveCdnRequiredReconnectDedupRespawnAndLinearFarPlayerBroadcast()
            throws Exception {
        // 1. S-P0-5: MctgNeoServer.applyLegacyBypassPolicy & OP effectiveCdnRequired in SyncBootstrap
        try {
            var cfg = new MctgServerConfig();
            cfg.enabled = true;
            cfg.cdnRequired = true;
            cfg.cdnFallbackAllowOps = false;
            MctgNeoServer.applyLegacyBypassPolicy(cfg);
            assertTrue(dev.vox.lss.networking.server.RequestProcessingService.isMctgLegacyBackfillBypassed(),
                    "Traditional StoreBackfill MUST be bypassed when vss-mctg cdn_required=true");
            assertTrue(dev.vox.lss.networking.server.RequestProcessingService.isMctgLegacyStoreBypassed(),
                    "Traditional SqliteLodStore MUST be bypassed when zero fallback exemptions exist");

            // Enable OP fallback -> StoreBackfill stays bypassed, but SqliteLodStore stays available for OP fallback!
            cfg.cdnFallbackAllowOps = true;
            cfg.cdnFallbackOpLevel = 2;
            MctgNeoServer.applyLegacyBypassPolicy(cfg);
            assertTrue(dev.vox.lss.networking.server.RequestProcessingService.isMctgLegacyBackfillBypassed());
            assertFalse(dev.vox.lss.networking.server.RequestProcessingService.isMctgLegacyStoreBypassed(),
                    "SqliteLodStore must remain available when cdn_fallback_allow_ops=true");

            // Regular non-OP player gets effectiveCdnRequired=true; OP gets effectiveCdnRequired=false!
            assertTrue(NeoForgePlayerSyncTracker.computeEffectiveCdnRequired(
                    cfg, true, false, false, false, false),
                    "Regular non-OP player MUST receive cdnRequired=true in SyncBootstrap");
            assertFalse(NeoForgePlayerSyncTracker.computeEffectiveCdnRequired(
                    cfg, true, false, true, false, false),
                    "OP player with cdn_fallback_allow_ops=true MUST receive cdnRequired=false in SyncBootstrap");
            assertFalse(NeoForgePlayerSyncTracker.computeEffectiveCdnRequired(
                    cfg, true, true, false, false, false),
                    "Whitelisted fallback player MUST receive cdnRequired=false in SyncBootstrap");

            cfg.enabled = false;
            MctgNeoServer.applyLegacyBypassPolicy(cfg);
            assertFalse(dev.vox.lss.networking.server.RequestProcessingService.isMctgLegacyBackfillBypassed());
            assertFalse(dev.vox.lss.networking.server.RequestProcessingService.isMctgLegacyStoreBypassed());
        } finally {
            dev.vox.lss.networking.server.RequestProcessingService.resetMctgCdnBypass();
        }

        // 2. S-P1-2: Same-identity tunnel reconnect skips SyncBootstrap re-push & preserves sentBaseRegions;
        //    PlayerRespawnEvent clears stale sentBaseRegions on both same-dim and cross-dim respawns!
        String overworld = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        String theEnd = CdnUrlSchema.encodeDimensionKey("minecraft:the_end");
        var id1 = new CdnIdentity("cluster", "srv-sync", "world-sync", 1L, "p1", CdnIdentity.CURRENT_SCHEMA_VERSION);
        var id2 = new CdnIdentity("cluster", "srv-sync", "world-sync", 1L, "p2", CdnIdentity.CURRENT_SCHEMA_VERSION);

        var view = new MctgNeoServer.PlayerSyncView();
        view.onLoginOrDimensionSwitch(overworld);
        assertTrue(view.onClientViewSync(overworld, overworld, 128));
        var boot1 = new NeoForgePlayerSyncTracker.SentBootstrapState(
                id1, 1L, "https://cdn.example.com", 16, true);
        view.bootstrapSent = true;
        view.lastSentBootstrap = boot1;
        view.sentBaseRegions.add(0x00000001_00000002L);

        // Transient WS tunnel reconnect with identical (id1, gen=1, url, streams, cdnReq) -> SKIP re-push!
        assertTrue(view.shouldSkipBootstrapRePush(boot1, overworld),
                "Same-identity tunnel reconnect MUST NOT clear sentBaseRegions or re-push SyncBootstrap");
        assertEquals(1, view.sentBaseRegions.size());

        // URL or generation or identity change -> MUST NOT skip!
        assertFalse(view.shouldSkipBootstrapRePush(
                new NeoForgePlayerSyncTracker.SentBootstrapState(id1, 1L, "https://cdn2.example.com", 16, true),
                overworld));
        assertFalse(view.shouldSkipBootstrapRePush(
                new NeoForgePlayerSyncTracker.SentBootstrapState(id1, 2L, "https://cdn.example.com", 16, true),
                overworld));
        assertFalse(view.shouldSkipBootstrapRePush(
                new NeoForgePlayerSyncTracker.SentBootstrapState(id2, 1L, "https://cdn.example.com", 16, true),
                overworld));

        // Same-dimension respawn (e.g. death far away -> bed respawn in Overworld): keeps clientViewConfirmed, clears sentBaseRegions
        assertTrue(view.onRespawn(overworld));
        assertTrue(view.clientViewConfirmed);
        assertTrue(view.sentBaseRegions.isEmpty(),
                "Same-dimension respawn MUST clear sentBaseRegions so aborted death downloads re-sync at bed");

        // Cross-dimension respawn (e.g. dying in The End -> respawning in Overworld): resets dimKey & clientViewConfirmed
        view.onLoginOrDimensionSwitch(theEnd);
        assertTrue(view.onClientViewSync(theEnd, theEnd, 96));
        view.sentBaseRegions.add(42L);
        assertFalse(view.onRespawn(overworld));
        assertEquals(overworld, view.dimKey);
        assertFalse(view.clientViewConfirmed, "Cross-dimension respawn MUST wait for new dimension's ClientViewSync");
        assertTrue(view.sentBaseRegions.isEmpty());

        // ClientViewSync(dim, 0) force-reset clears ALL sentBaseRegions (including (0, 0) inside hysteresis)
        // while rejecting cross-dimension stale reset packets
        assertTrue(view.onClientViewSync(overworld, overworld, 128));
        view.sentBaseRegions.add(0L);
        assertFalse(view.onForceBaselineReset(overworld, theEnd),
                "Cross-dimension ClientViewSync(0) MUST NOT clear active dimension sentBaseRegions");
        assertEquals(1, view.sentBaseRegions.size());
        assertTrue(view.onForceBaselineReset(overworld, overworld),
                "Matching ClientViewSync(0) MUST clear all sentBaseRegions including (0,0)");
        assertTrue(view.sentBaseRegions.isEmpty());

        // 3. S-P1-1 & C-P1-5: Pre-encoded O(N) FarPlayerRichWire frame assembly + 120-tick periodic vehicle full refresh
        var actions = new dev.vox.lss.common.farplayers.FarPlayerRichWire.ActionVisualState(
                (byte) 0, true, false, true, false, true, false, false, false, 0x7F, false, false, 0, 1, false);
        byte[][] emptySlots = new byte[dev.vox.lss.common.farplayers.FarPlayerRichWire.EQUIPMENT_SLOTS][];
        Arrays.fill(emptySlots, new byte[0]);
        var eq = new dev.vox.lss.common.farplayers.FarPlayerRichWire.EquipmentPayload(
                dev.vox.lss.common.farplayers.FarPlayerRichWire.EquipmentProfile.NEOFORGE_NATIVE, 1, emptySlots, null);

        var trainSnap = new dev.vox.lss.common.farplayers.FarPlayerRichWire.ComplexVehicleSnapshot(
                77, "create:carriage_contraption", 100.5, 65.0, -20.25, 90f, 0f, 90f, 90f,
                false, false, false, false, true, java.util.UUID.randomUUID(), 0, 3,
                true, new byte[]{10, 20, 30}, new byte[]{40, 50});
        List<NeoForgeFarPlayerRichBroadcaster.PreEncodedTarget> preEncoded = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            var entry = new dev.vox.lss.common.farplayers.FarPlayerRichWire.RichPlayerEntry(
                    java.util.UUID.randomUUID(), "Player" + i, 10.0 * i, 64.0, 0.0, 0f, 0f, 0f, 0f,
                    actions, eq, 1, null, i == 0 ? List.of(trainSnap) : List.of());
            var enc = NeoForgeFarPlayerRichBroadcaster.encodeSingleEntryClamped(
                    entry, dev.vox.lss.common.farplayers.FarPlayerRichWire.MAX_FRAME_BYTES - 96);
            assertNotNull(enc);
            preEncoded.add(enc);
        }
        var assembled = NeoForgeFarPlayerRichBroadcaster.assemblePreEncodedFrames(
                5, 1234L, preEncoded, dev.vox.lss.common.farplayers.FarPlayerRichWire.MAX_FRAME_BYTES);
        assertEquals(1, assembled.frames().size());
        assertEquals(Set.of("77:3"), assembled.encodedFullVehicleKeys());
        var decodedFrame = dev.vox.lss.common.farplayers.FarPlayerRichWire.decode(assembled.frames().getFirst());
        assertEquals(5, decodedFrame.rosterEpoch());
        assertEquals(1234L, decodedFrame.serverTick());
        assertEquals(4, decodedFrame.entries().size());
        assertTrue(decodedFrame.entries().getFirst().vehicles().getFirst().hasFullData());

        Map<String, Long> lastFullMap = new java.util.HashMap<>();
        assertTrue(NeoForgeFarPlayerRichBroadcaster.shouldSendFullVehicleData(lastFullMap, "77:3", 10L));
        lastFullMap.put("77:3", 10L);
        assertFalse(NeoForgeFarPlayerRichBroadcaster.shouldSendFullVehicleData(lastFullMap, "77:3", 10L + 119L));
        assertTrue(NeoForgeFarPlayerRichBroadcaster.shouldSendFullVehicleData(
                lastFullMap, "77:3", 10L + NeoForgeFarPlayerRichBroadcaster.VEHICLE_FULL_REFRESH_TICKS),
                "Active Create train/contraption MUST refresh full vehicle snapshot every 120 ticks (~6s) to heal missed initial frames");
    }
}
