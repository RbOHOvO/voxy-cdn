package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.TunnelWireCodec;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.paper.PaperCommands;
import dev.vox.lss.paper.PaperConfig;
import dev.vox.lss.paper.PaperXrayMaskManager;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Integration tests for Paper / Folia 1.21.1 {@code vss-mctg} v22 configuration, plaintext
 * Configuration-phase identity binding, v22 WebSocket tunnel, Anti-Xray fail-closed publishing,
 * two-beat 15s flush, 64-threshold compaction, spatial culling, and admin commands.
 */
class PaperMctgIntegrationTest {

    private static final String DIM_OVERWORLD = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    @BeforeAll
    static void bootstrapMc() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void paperConfigV22YamlRoundTripAndWorldUidPersistence(@TempDir Path tmpDir) throws Exception {
        PaperMctgConfig defaults = new PaperMctgConfig();
        assertEquals("lobby-paper", defaults.serverId);
        assertEquals("vss.cdn.fallback", defaults.cdnFallbackPermission);
        assertEquals(15, defaults.publishIntervalSec);
        assertEquals(64, defaults.compactDeltaThreshold);
        assertEquals(600, defaults.gracePeriodSec);
        assertEquals(MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE, defaults.tunnelMode);

        PaperMctgConfig cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.clusterId = "mctg-cn";
        cfg.serverId = "lobby-paper-1";
        cfg.worldUid = "paper-uid-77";
        cfg.incarnation = 2L;
        cfg.tunnelMode = MctgSubServerConfig.TunnelMode.DISABLED;
        cfg.cdnPublicBaseUrl = "https://cdn.example.invalid";
        cfg.maxConcurrentStreamsPerPlayer = 24;
        cfg.zstdProvider = dev.vox.lss.common.store.ZstdRuntime.ProviderMode.BUNDLED;
        cfg.zstdCompressionLevel = 4;
        cfg.publishIntervalSec = 15;
        cfg.compactDeltaThreshold = 64;
        cfg.gracePeriodSec = 600;
        cfg.cdnFallbackPermission = "custom.fallback.node";

        PaperMctgConfig parsed = PaperMctgConfig.fromYaml(cfg.toYaml());
        assertTrue(parsed.enabled);
        assertEquals("mctg-cn", parsed.clusterId);
        assertEquals("lobby-paper-1", parsed.serverId);
        assertEquals("paper-uid-77", parsed.worldUid);
        assertEquals(2L, parsed.incarnation);
        assertEquals(MctgSubServerConfig.TunnelMode.DISABLED, parsed.tunnelMode);
        assertEquals("https://cdn.example.invalid", parsed.cdnPublicBaseUrl);
        assertEquals(24, parsed.maxConcurrentStreamsPerPlayer);
        assertEquals(dev.vox.lss.common.store.ZstdRuntime.ProviderMode.BUNDLED, parsed.zstdProvider);
        assertEquals(4, parsed.zstdCompressionLevel);
        assertEquals(15, parsed.publishIntervalSec);
        assertEquals(64, parsed.compactDeltaThreshold);
        assertEquals(600, parsed.gracePeriodSec);
        assertEquals("custom.fallback.node", parsed.cdnFallbackPermission);

        // Missing world_uid persists atomically across restarts + fallback whitelist/groups round-trip
        Path cfgFile = tmpDir.resolve("vss-mctg-paper.yaml");
        Files.writeString(cfgFile,
                "enabled: false\nserver_id: paper-lobby\ncdn_fallback_groups:\n  - vip\ncdn_fallback_players:\n  - Notch\n");
        PaperMctgConfig c1 = PaperMctgConfig.loadOrCreate(cfgFile);
        PaperMctgConfig c2 = PaperMctgConfig.loadOrCreate(cfgFile);
        assertFalse(c1.worldUid.isBlank());
        assertEquals(c1.worldUid, c2.worldUid);
        assertTrue(c2.cdnFallbackGroups.contains("vip"));
        assertTrue(c2.isFallbackWhitelisted("Notch", null));
        Player notchPlayer = mock(Player.class);
        when(notchPlayer.getName()).thenReturn("Notch");
        when(notchPlayer.getUniqueId()).thenReturn(UUID.randomUUID());
        assertTrue(c2.isFallbackWhitelisted(notchPlayer));
        assertFalse(c2.isFallbackWhitelisted((Player) null));
    }

    @Test
    void paperConfigurationPhaseIdentityHookInjectsPlaintextV22ForModdedOnly() {
        CdnIdentity paperId = new CdnIdentity("mctg", "paper-surv-1", "paper-world-uid", 1L, "abcdef0123456789");

        // 1. Modded client registering vssmctg:identity_cfg receives plaintext CanonicalIdentityMsg BEFORE FinishConfiguration
        var moddedHandler = new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(
                () -> new MctgPaperModule.IdentitySnapshot(paperId, 1L));
        var moddedCh = new EmbeddedChannel();
        moddedCh.pipeline().addLast("vssmctg_paper_cfg_id", moddedHandler);
        try {
            byte[] regPayload = ("minecraft:brand\0" + BridgeControlWire.CHANNEL_IDENTITY_CONFIG)
                    .getBytes(StandardCharsets.UTF_8);
            moddedCh.writeInbound(new ServerboundCustomPayloadPacket(
                    new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                            Unpooled.wrappedBuffer(regPayload))));
            assertTrue(moddedHandler.clientSupportsIdentityConfig());

            moddedCh.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
            Object firstOut = moddedCh.readOutbound();
            Object secondOut = moddedCh.readOutbound();

            assertInstanceOf(ClientboundCustomPayloadPacket.class, firstOut,
                    "Canonical identity packet MUST precede ClientboundFinishConfigurationPacket!");
            assertSame(ClientboundFinishConfigurationPacket.INSTANCE, secondOut);
            assertNull(moddedCh.pipeline().get("vssmctg_paper_cfg_id"), "Handler must self-remove after config finishes");

            var custom = (ClientboundCustomPayloadPacket) firstOut;
            var dp = assertInstanceOf(DiscardedPayload.class, custom.payload());
            assertEquals(BridgeControlWire.CHANNEL_IDENTITY_CONFIG, dp.id().toString());
            byte[] rawMsg = new byte[dp.data().readableBytes()];
            dp.data().readBytes(rawMsg);
            var decoded = BridgeControlWire.decode(rawMsg);
            var idMsg = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, decoded);
            assertEquals(paperId, idMsg.identity());
            assertEquals(1L, idMsg.switchGeneration(),
                    "Configuration-phase CanonicalIdentityMsg MUST carry authoritative generation >= 1L");
        } finally {
            moddedCh.finishAndReleaseAll();
        }

        // 1b. Rotated generation supplier (e.g. gen=5 after live policy rotation) & floor clamp (>= 1L)
        var rotatedHandler = new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(() -> paperId, () -> 5L);
        var rotatedCh = new EmbeddedChannel();
        rotatedCh.pipeline().addLast("vssmctg_paper_cfg_id", rotatedHandler);
        try {
            byte[] regPayload = BridgeControlWire.CHANNEL_IDENTITY_CONFIG.getBytes(StandardCharsets.UTF_8);
            rotatedCh.writeInbound(new ServerboundCustomPayloadPacket(
                    new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                            Unpooled.wrappedBuffer(regPayload))));
            rotatedCh.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
            var custom = assertInstanceOf(ClientboundCustomPayloadPacket.class, rotatedCh.readOutbound());
            var dp = assertInstanceOf(DiscardedPayload.class, custom.payload());
            byte[] rawMsg = new byte[dp.data().readableBytes()];
            dp.data().readBytes(rawMsg);
            var idMsg = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, BridgeControlWire.decode(rawMsg));
            assertEquals(5L, idMsg.switchGeneration(),
                    "Configuration-phase identity must carry MctgPaperModule's current authoritative switchGeneration");
        } finally {
            rotatedCh.finishAndReleaseAll();
        }

        var clampedHandler = new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(() -> paperId, () -> 0L);
        var clampedCh = new EmbeddedChannel();
        clampedCh.pipeline().addLast("vssmctg_paper_cfg_id", clampedHandler);
        try {
            clampedCh.writeInbound(new ServerboundCustomPayloadPacket(
                    new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                            Unpooled.wrappedBuffer(BridgeControlWire.CHANNEL_IDENTITY_CONFIG.getBytes(StandardCharsets.UTF_8)))));
            clampedCh.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
            var custom = assertInstanceOf(ClientboundCustomPayloadPacket.class, clampedCh.readOutbound());
            var dp = assertInstanceOf(DiscardedPayload.class, custom.payload());
            byte[] rawMsg = new byte[dp.data().readableBytes()];
            dp.data().readBytes(rawMsg);
            var idMsg = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, BridgeControlWire.decode(rawMsg));
            assertEquals(1L, idMsg.switchGeneration(), "switchGeneration must never drop below 1L");
        } finally {
            clampedCh.finishAndReleaseAll();
        }

        // 2. Vanilla / unmodded client receives ZERO custom config payloads
        var vanillaHandler = new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(
                () -> new MctgPaperModule.IdentitySnapshot(paperId, 1L));
        var vanillaCh = new EmbeddedChannel();
        vanillaCh.pipeline().addLast("vssmctg_paper_cfg_id", vanillaHandler);
        try {
            vanillaCh.writeInbound(new ServerboundCustomPayloadPacket(
                    new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                            Unpooled.wrappedBuffer("minecraft:brand".getBytes(StandardCharsets.UTF_8)))));
            assertFalse(vanillaHandler.clientSupportsIdentityConfig());
            vanillaCh.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
            assertSame(ClientboundFinishConfigurationPacket.INSTANCE, vanillaCh.readOutbound());
            assertNull(vanillaCh.readOutbound(), "Unmodded client MUST receive zero custom identity payloads");
        } finally {
            vanillaCh.finishAndReleaseAll();
        }

        // 3. NeoForge 1.21.1 CommonRegisterPayload (c:register) strict validation
        var nfBuf = new FriendlyByteBuf(Unpooled.buffer());
        nfBuf.writeVarInt(1);
        nfBuf.writeUtf("configuration");
        nfBuf.writeVarInt(3);
        nfBuf.writeUtf(BridgeControlWire.CHANNEL_IDENTITY_CONFIG);
        nfBuf.writeUtf("lss:v2");
        nfBuf.writeUtf("minecraft:brand");
        byte[] neoCommonRegBytes = new byte[nfBuf.readableBytes()];
        nfBuf.readBytes(neoCommonRegBytes);
        nfBuf.release();

        assertTrue(PaperIdentityConfigurationHook.registerPayloadContainsChannel(
                "c:register", neoCommonRegBytes, BridgeControlWire.CHANNEL_IDENTITY_CONFIG));
        assertFalse(PaperIdentityConfigurationHook.registerPayloadContainsChannel(
                "minecraft:register",
                ("evil:" + BridgeControlWire.CHANNEL_IDENTITY_CONFIG).getBytes(StandardCharsets.UTF_8),
                BridgeControlWire.CHANNEL_IDENTITY_CONFIG));

        byte[] withTrailing = Arrays.copyOf(neoCommonRegBytes, neoCommonRegBytes.length + 2);
        withTrailing[withTrailing.length - 1] = 0x7F;
        assertFalse(PaperIdentityConfigurationHook.registerPayloadContainsChannel(
                "c:register", withTrailing, BridgeControlWire.CHANNEL_IDENTITY_CONFIG));

        byte[] hugeReg = new byte[70_000];
        assertFalse(PaperIdentityConfigurationHook.registerPayloadContainsChannel(
                "minecraft:register", hugeReg, BridgeControlWire.CHANNEL_IDENTITY_CONFIG));
    }

    @Test
    void nativeTerrainFallbackPolicyFailClosedGating() {
        assertTrue(MctgPaperModule.evaluateServerNativeTerrainAllowed(false, true, false, true),
                "Disabled CDN always permits native MC terrain");
        assertTrue(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, false, false, true),
                "cdnRequired=false MUST symmetrically permit client-initiated native fallback even when WS tunnel is active");
        assertTrue(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, false, true, true),
                "cdnRequired=false permits exempt player fallback");
        assertTrue(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, false, false, false),
                "Outage with cdnRequired=false permits native fallback");
        assertFalse(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, true, false, true),
                "Active healthy CDN with cdnRequired=true MUST deny native terrain fail-closed");
        assertFalse(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, true, true, true),
                "Active healthy CDN with cdnRequired=true owns terrain delivery");
        assertFalse(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, true, false, false),
                "Outage with cdnRequired=true denies non-exempt player");
        assertTrue(MctgPaperModule.evaluateServerNativeTerrainAllowed(true, true, true, false),
                "Outage with cdnRequired=true permits fallback-exempt player");

        PaperMctgConfig cfg = new PaperMctgConfig();
        cfg.cdnFallbackPermission = "vss.cdn.fallback";
        cfg.cdnFallbackGroups = List.of("vip");
        Player normal = mock(Player.class);
        when(normal.getName()).thenReturn("Steve");
        when(normal.getUniqueId()).thenReturn(UUID.randomUUID());
        assertFalse(MctgPaperModule.isFallbackExempt(cfg, normal));

        Player vip = mock(Player.class);
        when(vip.getName()).thenReturn("Alex");
        when(vip.getUniqueId()).thenReturn(UUID.randomUUID());
        when(vip.hasPermission("group.vip")).thenReturn(true);
        assertTrue(MctgPaperModule.isFallbackExempt(cfg, vip));
    }

    @Test
    void v22TunnelAuthenticatesWithMutualHmacAndServesV22RegionStoreBlobs(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.tunnelMode = MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE;
        cfg.tunnelSharedSecret = "paper-v22-shared-secret-32-bytes";
        var id = new CdnIdentity("mctg", "lobby-paper", "world-v22", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L)) {
            V22Codec.ColumnPayload col = V22Codec.ColumnPayload.allAir(2, 3, -4, 19, true);
            V22Codec.EncodedBlob blob = V22Codec.encodeDelta(col, 3);
            var put = store.putDelta(DIM_OVERWORLD, 2, 3, blob);
            assertTrue(put.writtenOrChanged());

            var client = mock(HttpClient.class);
            var httpBuilder = mock(HttpClient.Builder.class, RETURNS_SELF);
            var dial = mock(WebSocket.Builder.class, RETURNS_SELF);
            when(httpBuilder.build()).thenReturn(client);
            when(client.newWebSocketBuilder()).thenReturn(dial);

            var responses = new LinkedBlockingQueue<TunnelWireCodec.Frame>();
            var authed = new CompletableFuture<String>();

            when(dial.buildAsync(any(), any())).thenAnswer(call -> {
                WebSocket.Listener listener = call.getArgument(1);
                var ws = mock(WebSocket.class);
                when(ws.sendBinary(any(), eq(true))).thenAnswer(write -> {
                    ByteBuffer payload = write.getArgument(0);
                    byte[] bytes = new byte[payload.remaining()];
                    payload.get(bytes);
                    var frame = TunnelWireCodec.decode(bytes);
                    if (frame instanceof TunnelWireCodec.HelloAuth hello) {
                        String ackNonce = "bridge-nonce-1";
                        String cdnUrl = "https://cdn.v22.example";
                        String ackHmac = TunnelWireCodec.computeHelloAckHmacHex(
                                cfg.tunnelSecretBytes(), hello.identity(), hello.nonce(), ackNonce,
                                true, cdnUrl, true);
                        byte[] ackBytes = TunnelWireCodec.encode(new TunnelWireCodec.HelloAck(
                                true, "ok", ackNonce, ackHmac, cdnUrl, true));
                        listener.onBinary(ws, ByteBuffer.wrap(ackBytes), true);
                        // Request existing delta blob + nonexistent blob (O(1) RAM miss)
                        listener.onBinary(ws, ByteBuffer.wrap(TunnelWireCodec.encode(
                                new TunnelWireCodec.BlobReq(10L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 2, 3, blob.hash64()))), true);
                        listener.onBinary(ws, ByteBuffer.wrap(TunnelWireCodec.encode(
                                new TunnelWireCodec.BlobReq(11L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 99, 99, 123456789L))), true);
                    } else {
                        responses.add(frame);
                    }
                    return CompletableFuture.completedFuture(ws);
                });
                return CompletableFuture.completedFuture(ws);
            });

            try (var factory = mockStatic(HttpClient.class)) {
                factory.when(HttpClient::newBuilder).thenReturn(httpBuilder);
                try (var tunnel = new SubServerTunnelService(cfg, id, store, "vss-mctg Paper test")) {
                    tunnel.setOnAuthenticatedListener((url, req) -> authed.complete(url + "|" + req));
                    tunnel.start();
                    assertEquals("https://cdn.v22.example|true", authed.get(5, TimeUnit.SECONDS));
                    assertTrue(tunnel.isConnected());

                    TunnelWireCodec.Frame f1 = responses.poll(5, TimeUnit.SECONDS);
                    TunnelWireCodec.Frame f2 = responses.poll(5, TimeUnit.SECONDS);
                    assertNotNull(f1);
                    assertNotNull(f2);
                    List<TunnelWireCodec.Frame> got = List.of(f1, f2);
                    var hit = got.stream()
                            .filter(f -> f instanceof TunnelWireCodec.BlobResp)
                            .map(f -> (TunnelWireCodec.BlobResp) f)
                            .findFirst().orElseThrow();
                    assertEquals(10L, hit.requestId());
                    assertEquals(blob.hash64(), hit.hash64());
                    assertArrayEquals(blob.wireBytes(), hit.wireBytes());

                    var miss = got.stream()
                            .filter(f -> f instanceof TunnelWireCodec.BlobNotFound)
                            .map(f -> (TunnelWireCodec.BlobNotFound) f)
                            .findFirst().orElseThrow();
                    assertEquals(11L, miss.requestId());
                    assertFalse(miss.overloaded());
                }
            }
        }
    }

    @Test
    void publisherFailClosedAntiXrayTwoBeatFlushAnd64Compaction(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.compactDeltaThreshold = 4; // low threshold for fast unit test verification
        cfg.publishIntervalSec = 0;    // manual beat flush

        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");
        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(
                     store, new V22BaseCompactor(store, 4, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.publicationNamespace()).thenReturn(
                    new SubServerTunnelService.PublicationNamespace(store.currentEpoch(), id));
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of("minecraft:overworld", "off"));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(Blocks.DIAMOND_ORE), () -> policy, () -> {})) {

                // Stale epoch capture MUST fail closed
                var stalePolicy = new MctgSubServerConfig.PublishedPolicySnapshot(
                        id, store.currentEpoch() + 99L, Map.of("minecraft:overworld", "off"));
                assertFalse(pub.encodeAndCommitDetached(
                        stalePolicy, DIM_OVERWORLD, 0, 0, -4, 19, true, List.of(), false));

                // All-air 0-section column commits cleanly (no CLEARED tombstone special case!)
                assertTrue(pub.encodeAndCommitDetached(
                        policy, DIM_OVERWORLD, 0, 0, -4, 19, true, List.of(), false));

                // Commit 3 more columns in region (0,0) -> reaches compactDeltaThreshold=4 -> triggers compaction!
                BlockState[] blocks = new BlockState[4096];
                Arrays.fill(blocks, Blocks.AIR.defaultBlockState());
                blocks[0] = Blocks.STONE.defaultBlockState();
                String[] biomes = new String[64];
                Arrays.fill(biomes, "minecraft:plains");
                var sec = List.of(new PaperYBandPublisher.DetachedSection(0, blocks, biomes, null, null));

                for (int cx = 1; cx <= 3; cx++) {
                    assertTrue(pub.encodeAndCommitDetached(
                            policy, DIM_OVERWORLD, cx, 0, -4, 19, true, sec, false));
                }

                // Beat 1 broadcasts all 4 Deltas AND triggers post-beat compaction at threshold=4
                List<BridgeControlWire.Beat15sUpdate> beat1 = pipeline.flushReadyBeat();
                assertEquals(1, beat1.size());
                assertEquals(4, beat1.getFirst().deltas().size());
                assertEquals(0, beat1.getFirst().merges().size());

                // Wait for async post-beat compaction to finish
                assertTrue(pipeline.awaitIdle(5_000L), "Post-beat compaction should finish cleanly");
                BridgeControlWire.RegionSnap snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snap);
                assertNotEquals(0L, snap.baseHash64(), "Compaction at threshold=4 must produce non-zero Base hash");
                assertEquals(0, snap.deltaIndices().length, "All 4 active deltas must be absorbed into Base");

                // Beat 2 broadcasts the BaseMergeItem with all 4 absorbed delta hashes
                List<BridgeControlWire.Beat15sUpdate> beat2 = pipeline.flushReadyBeat();
                assertEquals(1, beat2.size());
                assertEquals(0, beat2.getFirst().deltas().size());
                assertEquals(1, beat2.getFirst().merges().size());
                assertEquals(snap.baseHash64(), beat2.getFirst().merges().getFirst().newBaseHash64());
                assertEquals(4, beat2.getFirst().merges().getFirst().absorbedIndices().length);
            }
        }
    }

    @Test
    void baselineChunkingAndBeatSpatialCullingRespectPlayerViewAndSizeCaps() {
        assertTrue(MctgPaperModule.BEAT_CULL_MARGIN_CHUNKS >= MctgPaperModule.SENT_REGION_RETENTION_MARGIN_CHUNKS + 8,
                "Beat push margin MUST cover every chunk inside every retained sentBaseRegion (no turnaround blind ring)");
        List<BridgeControlWire.RegionSnap> snaps = new ArrayList<>();
        for (int rx = 0; rx < 10; rx++) {
            snaps.add(new BridgeControlWire.RegionSnap(rx, 0, 100L + rx, new short[0], new long[0]));
        }
        var batches = MctgPaperModule.chunkBaselineBatches(DIM_OVERWORLD, snaps);
        assertEquals(1, batches.size());
        assertEquals(10, batches.getFirst().regions().size());

        // Beat spatial culling: player at chunk (0, 0) with radius 32 (margin 40 => limit 72)
        var nearDelta = new BridgeControlWire.DeltaItem(10, -20, 111L);
        var farDelta = new BridgeControlWire.DeltaItem(200, 200, 222L);
        var nearMerge = new BridgeControlWire.BaseMergeItem(1, 0, 0L, 333L, new short[]{0}, new long[]{111L});
        var farMerge = new BridgeControlWire.BaseMergeItem(20, 20, 0L, 444L, new short[]{0}, new long[]{222L});

        var beat = new BridgeControlWire.Beat15sUpdate(
                DIM_OVERWORLD, List.of(nearDelta, farDelta), List.of(nearMerge, farMerge));
        var view = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 0, 0, 32, 0, 0);

        var culled = MctgPaperModule.cullAndChunkBeatForView(beat, view);
        assertEquals(1, culled.size());
        assertEquals(List.of(nearDelta), culled.getFirst().deltas());
        assertEquals(List.of(nearMerge), culled.getFirst().merges());

        // Wrong dimension returns empty
        var otherDimView = new MctgPaperModule.PlayerViewState(
                CdnUrlSchema.encodeDimensionKey("minecraft:the_nether"), 0, 0, 64, 0, 0);
        assertTrue(MctgPaperModule.cullAndChunkBeatForView(beat, otherDimView).isEmpty());
    }

    @Test
    void identitySwitchIsolatesStorageDirectoriesAndNeverDeletesOldIdentityCache(@TempDir Path baseDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.tunnelMode = MctgSubServerConfig.TunnelMode.DISABLED;
        var id1 = new CdnIdentity("mctg", "lobby-paper", "world-1", 1L, "1111111111111111");
        var id2 = new CdnIdentity("mctg", "lobby-paper", "world-1", 1L, "2222222222222222");

        try (var store = cfg.createRegionStore(baseDir, id1);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "");
             var tunnel = new SubServerTunnelService(cfg, id1, store, "vss-mctg Paper test")) {
            tunnel.setOnIdentitySwitchedListener(pipeline::clearPendingAndReadyOnEpochChange);

            Path id1Dir = store.rootDir();
            assertEquals(baseDir.resolve(id1.localStorageDirectoryName()), id1Dir);
            long epoch1 = store.currentEpoch();

            V22Codec.EncodedBlob blob = V22Codec.encodeDelta(
                    V22Codec.ColumnPayload.allAir(2, 3, -4, 19, true), 3);
            assertTrue(store.putDelta(epoch1, DIM_OVERWORLD, 2, 3, blob).writtenOrChanged());
            Path id1BlobPath = store.deltaFilePath(DIM_OVERWORLD, 2, 3, blob.hash64());
            assertTrue(id1BlobPath.startsWith(id1Dir));
            assertTrue(Files.isRegularFile(id1BlobPath), "id1 delta blob must exist in id1 isolated dir");

            // Runtime identity rotation switches to isolated id2 directory WITHOUT deleting id1 files!
            long epoch2 = pipeline.switchIdentity(id2);
            assertTrue(tunnel.rotateIdentityAndReconnect(id2));
            assertTrue(epoch2 > epoch1);
            assertEquals(baseDir.resolve(id2.localStorageDirectoryName()), store.rootDir());
            assertNotEquals(id1Dir, store.rootDir());
            assertNull(store.snapshotRegion(DIM_OVERWORLD, 0, 0), "New isolated identity dir must start clean");
            assertTrue(Files.isDirectory(id1Dir), "Old identity directory MUST NOT be deleted");
            assertTrue(Files.isRegularFile(id1BlobPath), "Old identity .v22c blob MUST remain intact on disk");
        }
    }

    @Test
    void incrementalBaselineAvoidsElytraResendStormAndTurnaroundHasNoBlindRing(@TempDir Path storeDir) throws Exception {
        try (var store = new V22RegionStore(storeDir, 600L)) {
            for (int rz = -3; rz <= 3; rz++) {
                for (int rx = -3; rx <= 3; rx++) {
                    int cx = rx << 4;
                    int cz = rz << 4;
                    var blob = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, cz, -4, 19, true), 3);
                    assertTrue(store.putDelta(DIM_OVERWORLD, cx, cz, blob).writtenOrChanged());
                }
            }

            // Initial baseline at (0, 0) with radius 32 covers rx in [-2..2], rz in [-2..2] = 25 regions
            var view = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 0, 0, 32, 0, 0);
            List<BridgeControlWire.RegionSnap> initial = MctgPaperModule.collectIncrementalBaselineSnaps(store, view);
            assertEquals(25, initial.size());

            // Crossing one 16x16 border east to (16, 0) must send ONLY the 5 newly entered regions (rx == 3)
            view.updatePosition(16, 0, 1, 0);
            List<BridgeControlWire.RegionSnap> strip = MctgPaperModule.collectIncrementalBaselineSnaps(store, view);
            assertEquals(5, strip.size(), "Crossing 16x16 border must send O(R) strip, never resending O(R^2)");
            assertTrue(strip.stream().allMatch(s -> s.regionX() == 3));

            // Farthest west edge of retained region rx=-2 is cx=-32 (distance 48 from player at cx=16).
            // Beat15sUpdate MUST still deliver updates there so turning around has zero blind ring!
            assertTrue(view.sentBaseRegions.contains(MctgPaperModule.packRegionKey(-2, 0)));
            var edgeDelta = new BridgeControlWire.DeltaItem(-32, 0, 999L);
            var edgeBeat = new BridgeControlWire.Beat15sUpdate(DIM_OVERWORLD, List.of(edgeDelta), List.of());
            var pushed = MctgPaperModule.cullAndChunkBeatForView(edgeBeat, view);
            assertEquals(1, pushed.size());
            assertEquals(List.of(edgeDelta), pushed.getFirst().deltas());

            // Flying far east to (160, 0) prunes far-west regions; turning back to (0, 0) cleanly resends them
            view.updatePosition(160, 0, 10, 0);
            MctgPaperModule.collectIncrementalBaselineSnaps(store, view);
            assertFalse(view.sentBaseRegions.contains(MctgPaperModule.packRegionKey(-2, 0)));

            view.updatePosition(0, 0, 0, 0);
            List<BridgeControlWire.RegionSnap> returned = MctgPaperModule.collectIncrementalBaselineSnaps(store, view);
            assertTrue(returned.stream().anyMatch(s -> s.regionX() == -2 && s.regionZ() == 0),
                    "Pruned region must be re-sent cleanly when player turns around");
        }
    }

    @Test
    void stationaryPlayerAdvancesOnDemandScanPast45ChunksUntilComplete(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.diskConvertEnabled = true;
        cfg.diskConvertMaxDistanceChunks = 64;
        cfg.terrainGenEnabled = false;
        cfg.onDemandMaxTilesPerPlayerPerSec = 64; // wave 1 capped at 64 tiles (~28 chunks < 45 chunks)
        cfg.diskReadThreads = 1;
        cfg.lodGenerateThreads = 1;
        cfg.terrainGenThreads = 1;

        UUID playerId = UUID.randomUUID();
        var farthestScheduledDist = new java.util.concurrent.atomic.AtomicInteger(0);
        var scheduledTiles = java.util.concurrent.ConcurrentHashMap.<OnDemandLodScheduler.TileCoord>newKeySet();
        var publishedBitmaps = new java.util.concurrent.ConcurrentHashMap<Long, long[]>();

        try (var store = new V22RegionStore(storeDir, 600L)) {
            OnDemandLodScheduler.PlatformBackend stubBackend = new OnDemandLodScheduler.PlatformBackend() {
                @Override
                public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                    scheduledTiles.add(tile);
                    int dist = Math.max(Math.abs(tile.centerChunkX()), Math.abs(tile.centerChunkZ()));
                    farthestScheduledDist.accumulateAndGet(dist, Math::max);
                    markTilePublishedInStore(store, publishedBitmaps, dimKey, tile);
                    return TileProbeResult.ALREADY_PUBLISHED;
                }

                @Override
                public int convertTileFromDisk(String dimKey, OnDemandLodScheduler.TileCoord tile,
                                               java.util.concurrent.Executor ex,
                                               java.util.function.BooleanSupplier c) {
                    return 0;
                }

                @Override
                public int generateTileTerrain(String dimKey, OnDemandLodScheduler.TileCoord tile,
                                               OnDemandLodScheduler.TerrainGenMode mode,
                                               java.util.concurrent.Executor ex,
                                               java.util.function.BooleanSupplier y,
                                               java.util.function.BooleanSupplier c) {
                    return 0;
                }

                @Override public int activeNativeGenerationCount() { return 0; }
                @Override public double currentServerMspt() { return 5.0; }
                @Override public boolean isPlayerNearTile(UUID pid, String dk, int cx, int cz, int maxD) {
                    return playerId.equals(pid);
                }
            };

            try (var svc = new PaperOnDemandLodService(
                    null, cfg, store, null, null, () -> null, () -> null, () -> {}, stubBackend)) {
                var view = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 0, 0, 64, 0, 0);

                // Wave 1: player is stationary at (0, 0), plenty of tiles remain -> pendingScanComplete MUST stay false
                MctgPaperModule.advanceOnDemandScanForView(playerId, view, svc);
                assertFalse(view.pendingScanComplete(),
                        "Stationary player MUST NOT mark scan complete after initial 64-tile wave");

                // Simulate periodic 20-tick progression while player NEVER moves from (0, 0)
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                while (!view.pendingScanComplete() && System.nanoTime() < deadline) {
                    MctgPaperModule.advanceOnDemandScanForView(playerId, view, svc);
                    Thread.sleep(50);
                }
                assertTrue(view.pendingScanComplete(), "Stationary scan should eventually cover entire radius");
                assertTrue(farthestScheduledDist.get() > 45,
                        "Stationary player scan MUST advance past 45 chunks (reached " + farthestScheduledDist.get() + ")");
                assertTrue(scheduledTiles.size() > 64,
                        "Stationary player MUST cover tiles beyond the initial 64-tile cap (covered " + scheduledTiles.size() + ")");
            }
        }
    }

    @Test
    void cooldownUnpublishedTilesDoNotPrematurelyCompleteStationaryScanAndRetryAfterExpiry(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.onDemandLodEnabled = true;
        cfg.diskConvertEnabled = true;
        cfg.diskConvertMaxDistanceChunks = 16;
        cfg.terrainGenEnabled = false;
        cfg.onDemandMaxTilesPerPlayerPerSec = 32;
        cfg.diskReadThreads = 1;
        cfg.lodGenerateThreads = 1;
        cfg.terrainGenThreads = 1;

        UUID playerId = UUID.randomUUID();
        var flakyTile = new OnDemandLodScheduler.TileCoord(0, 0, 0, 0); // chunks [0..7] x [0..7]
        var flakyAttempts = new java.util.concurrent.atomic.AtomicInteger(0);
        var publishedBitmaps = new java.util.concurrent.ConcurrentHashMap<Long, long[]>();

        try (var store = new V22RegionStore(storeDir, 600L)) {
            OnDemandLodScheduler.PlatformBackend stubBackend = new OnDemandLodScheduler.PlatformBackend() {
                @Override
                public TileProbeResult probeTile(String dimKey, OnDemandLodScheduler.TileCoord tile) {
                    return TileProbeResult.EXISTS_ON_DISK;
                }

                @Override
                public int convertTileFromDisk(String dimKey, OnDemandLodScheduler.TileCoord tile,
                                               java.util.concurrent.Executor ex,
                                               java.util.function.BooleanSupplier c) {
                    if (tile.equals(flakyTile) && flakyAttempts.incrementAndGet() == 1) {
                        // Simulate transient disk read failure on attempt #1 -> enters scheduler cooldown
                        return 0;
                    }
                    markTilePublishedInStore(store, publishedBitmaps, dimKey, tile);
                    return 64;
                }

                @Override
                public int generateTileTerrain(String dimKey, OnDemandLodScheduler.TileCoord tile,
                                               OnDemandLodScheduler.TerrainGenMode mode,
                                               java.util.concurrent.Executor ex,
                                               java.util.function.BooleanSupplier y,
                                               java.util.function.BooleanSupplier c) {
                    return 0;
                }

                @Override public int activeNativeGenerationCount() { return 0; }
                @Override public double currentServerMspt() { return 5.0; }
                @Override public boolean isPlayerNearTile(UUID pid, String dk, int cx, int cz, int maxD) {
                    return playerId.equals(pid);
                }
            };

            // Use real OnDemandLodScheduler with short 250ms cooldown to test expiry deterministically
            var schedCtor = OnDemandLodScheduler.class.getDeclaredConstructor(
                    OnDemandLodScheduler.Config.class,
                    OnDemandLodScheduler.PlatformBackend.class,
                    long.class,
                    long.class);
            schedCtor.setAccessible(true);
            OnDemandLodScheduler shortCooldownScheduler = schedCtor.newInstance(
                    cfg.toOnDemandConfig(), stubBackend, TimeUnit.MILLISECONDS.toNanos(250L), 10L);

            try (var svc = new PaperOnDemandLodService(
                    null, cfg, store, null, null, () -> null, () -> null, () -> {},
                    stubBackend, null, shortCooldownScheduler)) {
                var view = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 0, 0, 12, 0, 0);

                // Wave 1: schedules all tiles; flakyTile fails attempt #1 and enters 250ms cooldown while others publish
                MctgPaperModule.advanceOnDemandScanForView(playerId, view, svc);

                long waitFirstFail = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((flakyAttempts.get() < 1 || svc.status().inFlightDiskTiles() > 0 || svc.status().pendingDiskTiles() > 0)
                        && System.nanoTime() < waitFirstFail) {
                    Thread.sleep(10);
                }
                assertEquals(1, flakyAttempts.get(), "Flaky tile should have attempted and entered cooldown");

                // While flakyTile is in cooldown, candidateCount == 0, BUT unpublished tile still exists!
                var coolingStep = svc.scheduleAroundPlayerStep(playerId, DIM_OVERWORLD, 0, 0, 12);
                assertEquals(0, coolingStep.candidateCount());
                assertTrue(coolingStep.hasUnpublishedCoolingDown(),
                        "Step MUST report unpublished tile waiting in cooldown");

                MctgPaperModule.advanceOnDemandScanForView(playerId, view, svc);
                assertFalse(view.pendingScanComplete(),
                        "Stationary player MUST NOT mark pendingScanComplete=true while unpublished tiles are cooling down");
                assertTrue(view.isCooldownRetryThrottled(System.nanoTime()),
                        "Cooldown-only state should activate periodic retry throttle");

                // Wait for 250ms cooldown to expire, then advance scan WITHOUT moving player
                Thread.sleep(300);
                long retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!view.pendingScanComplete() && System.nanoTime() < retryDeadline) {
                    MctgPaperModule.advanceOnDemandScanForView(playerId, view, svc);
                    Thread.sleep(25);
                }
                assertEquals(2, flakyAttempts.get(), "Flaky tile MUST be retried after cooldown expires");
                assertEquals(-1L, PaperOnDemandLodService.computePublishedTileMask(store, DIM_OVERWORLD, flakyTile),
                        "Flaky tile must be fully published after retry");
                assertTrue(view.pendingScanComplete(),
                        "pendingScanComplete MUST become true once ALL in-radius tiles are genuinely published");
            }
        }
    }

    @Test
    void delayedUnloadSnapshotNeverOverwritesNewerLiveBuildAndCleansUpTracking(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            // Pause the single unloadAsyncExecutor worker on (99, 99)'s overflow disk write (outside captureLocks)
            // so 1,025 enqueues immediately fill the 1,024-capacity ArrayBlockingQueue and evict (10, 10)!
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                String[] biomes = new String[64];
                Arrays.fill(biomes, "minecraft:plains");

                BlockState[] oldDirtBlocks = new BlockState[4096];
                Arrays.fill(oldDirtBlocks, Blocks.AIR.defaultBlockState());
                oldDirtBlocks[0] = Blocks.DIRT.defaultBlockState();
                var oldDirtSec = List.of(new PaperYBandPublisher.DetachedSection(0, oldDirtBlocks, biomes, null, null));

                BlockState[] newDiamondBlocks = new BlockState[4096];
                Arrays.fill(newDiamondBlocks, Blocks.AIR.defaultBlockState());
                newDiamondBlocks[0] = Blocks.DIAMOND_BLOCK.defaultBlockState();
                var newDiamondSec = List.of(new PaperYBandPublisher.DetachedSection(0, newDiamondBlocks, biomes, null, null));

                // 1. Occupy single-threaded unloadAsyncExecutor with unrelated chunk (99, 99) so (5, 6) stays queued
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                // 2. Chunk (5, 6) unloads with OLD DIRT snapshot -> sits queued in unloadAsyncExecutor
                long oldUnloadSeq = pub.nextCaptureSeq();
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 5, 6, -4, 19, true, oldDirtSec, oldUnloadSeq));

                // 3. Chunk (5, 6) reloads & player builds NEW DIAMOND_BLOCK before old unload snapshot is processed!
                pub.markDirtyDim(DIM_OVERWORLD, 5, 6);
                assertTrue(pub.encodeAndCommitDetached(
                        policy, DIM_OVERWORLD, 5, 6, -4, 19, true, newDiamondSec, false));
                var snapAfterLive = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snapAfterLive);
                assertEquals(1, snapAfterLive.deltaHashes64().length);
                long newDiamondHash = snapAfterLive.deltaHashes64()[0];

                // 4. Release unloadAsyncExecutor so the stale queued DIRT unload snapshot executes
                releaseBlocker.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pub.pendingUnloadCountEntriesForTest() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(15);
                }
                assertTrue(pipeline.awaitIdle(5_000L));

                // 5. Verify stale unload snapshot was DISCARDED (DIAMOND_BLOCK preserved) and tracking maps cleaned up!
                var snapAfterUnloadDrain = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snapAfterUnloadDrain);
                assertEquals(1, snapAfterUnloadDrain.deltaHashes64().length);
                assertEquals(newDiamondHash, snapAfterUnloadDrain.deltaHashes64()[0],
                        "Delayed stale unload snapshot MUST NEVER overwrite newer live build!");
                assertEquals(0, pub.pendingUnloadCountEntriesForTest(),
                        "pendingUnloadCounts must drain back to 0");
                assertEquals(0, pub.trackedCaptureSeqEntriesForTest(),
                        "latestColumnCaptureSeq must clean up with zero unbounded memory leak");
            }
        }
    }

    @Test
    void concurrentMarkDirtyAndUnloadSubmitNeverWipesFreshDirtyTodo(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        // Sub-probe A: markDirtyDim enters pipeline.markDirty while an unload task is queued for the same column.
        // Under the same per-column lock stripe, the unload task MUST wait until markDirtyDim finishes and then
        // abort on the bumped captureSeq — NEVER wiping the newly queued dirty todo!
        try (var store = new V22RegionStore(storeDir.resolve("caseA"), 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var markDirtyCalled = new java.util.concurrent.CountDownLatch(1);
            var releaseMarkDirty = new java.util.concurrent.CountDownLatch(1);
            var staleSubmitCalled = new java.util.concurrent.atomic.AtomicBoolean(false);

            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                } else if (key.chunkX() == 5 && key.chunkZ() == 6) {
                    staleSubmitCalled.set(true);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            doAnswer(inv -> {
                Object res = inv.callRealMethod(); // (5, 6) is now in dirtyQueue!
                int cx = inv.getArgument(1);
                int cz = inv.getArgument(2);
                if (cx == 5 && cz == 6) {
                    markDirtyCalled.countDown();
                    releaseMarkDirty.await(5, TimeUnit.SECONDS);
                }
                return res;
            }).when(pipelineSpy).markDirty(eq(DIM_OVERWORLD), eq(5), eq(6));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 5, 6, -4, 19, true, List.of(), pub.nextCaptureSeq()));

                // Start markDirtyDim on another thread; it pauses right after pipeline.markDirty while still holding lock
                var markDirtyDone = CompletableFuture.runAsync(() -> pub.markDirtyDim(DIM_OVERWORLD, 5, 6));
                assertTrue(markDirtyCalled.await(5, TimeUnit.SECONDS));

                // Release unloadAsyncExecutor so stale UnloadTask(5,6) runs NOW while markDirtyDim is paused
                releaseBlocker.countDown();
                Thread.sleep(60);
                assertFalse(staleSubmitCalled.get(),
                        "Stale UnloadTask MUST NOT slip in and submitCapturedColumn while markDirtyDim is in flight");

                releaseMarkDirty.countDown();
                markDirtyDone.get(5, TimeUnit.SECONDS);

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pub.pendingUnloadCountEntriesForTest() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertFalse(staleSubmitCalled.get(),
                        "Stale UnloadTask MUST abort after markDirtyDim bumped captureSeq");
                List<V22PublishPipeline.ColumnKey> polled = pipeline.pollDirtyBatch(16, null);
                assertTrue(polled.contains(new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 5, 6)),
                        "Fresh dirty todo for (5,6) MUST remain intact in dirtyQueue (0 lost todos)");
            }
        }

        // Sub-probe B: UnloadTask acquires the per-column lock first and is inside submitCapturedColumn when
        // markDirtyDim arrives concurrently. markDirtyDim MUST serialize behind UnloadTask and preserve the dirty todo!
        try (var store = new V22RegionStore(storeDir.resolve("caseB"), 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            var unloadInSubmit = new java.util.concurrent.CountDownLatch(1);
            var releaseUnloadSubmit = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 5 && key.chunkZ() == 6) {
                    Object res = inv.callRealMethod();
                    unloadInSubmit.countDown();
                    releaseUnloadSubmit.await(5, TimeUnit.SECONDS);
                    return res;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 5, 6, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(unloadInSubmit.await(5, TimeUnit.SECONDS));

                // Launch concurrent markDirtyDim while UnloadTask is still inside submitCapturedColumn
                var markDirtyDone = CompletableFuture.runAsync(() -> pub.markDirtyDim(DIM_OVERWORLD, 5, 6));
                Thread.sleep(50);
                assertFalse(markDirtyDone.isDone(),
                        "markDirtyDim MUST serialize behind in-flight UnloadTask submit on the same column lock");

                releaseUnloadSubmit.countDown();
                markDirtyDone.get(5, TimeUnit.SECONDS);
                assertTrue(pipeline.awaitIdle(5_000L));

                List<V22PublishPipeline.ColumnKey> polled = pipeline.pollDirtyBatch(16, null);
                assertTrue(polled.contains(new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 5, 6)),
                        "Concurrent markDirtyDim MUST survive after UnloadTask finishes (never wiped by submitCapturedColumn)");
            }
        }
    }

    @Test
    void overflowDirectUnloadCommitSerializedWithLiveEditNeverRevertsNewBuild(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");

        BlockState[] oldDirtBlocks = new BlockState[4096];
        Arrays.fill(oldDirtBlocks, Blocks.AIR.defaultBlockState());
        oldDirtBlocks[0] = Blocks.DIRT.defaultBlockState();
        var oldDirtSec = List.of(new PaperYBandPublisher.DetachedSection(0, oldDirtBlocks, biomes, null, null));

        BlockState[] newDiamondBlocks = new BlockState[4096];
        Arrays.fill(newDiamondBlocks, Blocks.AIR.defaultBlockState());
        newDiamondBlocks[0] = Blocks.DIAMOND_BLOCK.defaultBlockState();
        var newDiamondSec = List.of(new PaperYBandPublisher.DetachedSection(0, newDiamondBlocks, biomes, null, null));

        long expectedDiamondHash = V22Codec.encodeDelta(
                PaperYBandPublisher.buildColumnPayload(7, 8, -4, 19, true, newDiamondSec), 3).hash64();

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            var overflowWindowReached = new java.util.concurrent.CountDownLatch(1);
            var releaseOverflowWindow = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);

            // Simulate saturated encode queue: submitCapturedColumn returns false, forcing overflow encodeAndCommitDirect!
            // Pause right as submitCapturedColumn returns false (the exact window before encodeAndCommitDirect)
            // while a concurrent live edit attempts to commit DIAMOND_BLOCK to the same column (7, 8).
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 7 && key.chunkZ() == 8) {
                    overflowWindowReached.countDown();
                    releaseOverflowWindow.await(5, TimeUnit.SECONDS);
                    return false;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Enqueue old DIRT unload snapshot for (7, 8); pauses at the submitCapturedColumn==false boundary
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 7, 8, -4, 19, true, oldDirtSec, pub.nextCaptureSeq()));
                assertTrue(overflowWindowReached.await(5, TimeUnit.SECONDS));

                // 2. Concurrent live edit tries to commit NEW DIAMOND_BLOCK right in the middle of overflow fallback!
                var liveCommitFuture = CompletableFuture.supplyAsync(() ->
                        pub.encodeAndCommitDetached(policy, DIM_OVERWORLD, 7, 8, -4, 19, true, newDiamondSec, false));
                Thread.sleep(60);
                assertFalse(liveCommitFuture.isDone(),
                        "Live commit MUST serialize against overflow direct unload commit under the same column lock");

                // 3. Release overflow unload fallback: old DIRT commits first under lock, then live DIAMOND commits after!
                releaseOverflowWindow.countDown();
                assertTrue(liveCommitFuture.get(5, TimeUnit.SECONDS));

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pub.pendingUnloadCountEntriesForTest() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }

                // 4. Final state in V22RegionStore MUST be NEW DIAMOND_BLOCK (never reverted to OLD DIRT!)
                var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snap);
                assertEquals(1, snap.deltaHashes64().length);
                assertEquals(expectedDiamondHash, snap.deltaHashes64()[0],
                        "Overflow direct unload commit MUST NEVER overwrite newer live build!");
                assertEquals(0, pub.pendingUnloadCountEntriesForTest());
                assertEquals(0, pub.trackedCaptureSeqEntriesForTest());
            }
        }
    }

    @Test
    void crossDimensionClientViewSyncRejectedWithoutPoisoningSentBaseRegions(@TempDir Path storeDir) throws Exception {
        String dimNether = CdnUrlSchema.encodeDimensionKey("minecraft:the_nether");

        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var globalSched = mock(io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getServer()).thenReturn(server);
        when(server.getGlobalRegionScheduler()).thenReturn(globalSched);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(globalSched).execute(eq(plugin), any(Runnable.class));

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.maxClientRequestedDistanceChunks = 128;

        try (var store = new V22RegionStore(storeDir, 600L)) {
            assertTrue(store.putDelta(DIM_OVERWORLD, 0, 0,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3)).writtenOrChanged());
            assertTrue(store.putDelta(dimNether, 0, 0,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, 0, 15, false), 3)).writtenOrChanged());

            var module = new MctgPaperModule(plugin);
            var fCfg = MctgPaperModule.class.getDeclaredField("config");
            fCfg.setAccessible(true);
            fCfg.set(module, cfg);
            var fStore = MctgPaperModule.class.getDeclaredField("regionStore");
            fStore.setAccessible(true);
            fStore.set(module, store);
            var fViews = MctgPaperModule.class.getDeclaredField("playerViews");
            fViews.setAccessible(true);
            @SuppressWarnings("unchecked")
            var views = (Map<UUID, MctgPaperModule.PlayerViewState>) fViews.get(module);

            // Player has ALREADY teleported to Nether, but a stale in-flight Overworld ClientViewSync arrives!
            org.bukkit.World netherWorld = mock(org.bukkit.World.class);
            when(netherWorld.getKey()).thenReturn(org.bukkit.NamespacedKey.minecraft("the_nether"));
            UUID playerId = UUID.randomUUID();
            Player player = mock(Player.class);
            when(player.getUniqueId()).thenReturn(playerId);
            when(player.isOnline()).thenReturn(true);
            when(player.getWorld()).thenReturn(netherWorld);
            when(player.getLocation()).thenReturn(new org.bukkit.Location(netherWorld, 8, 64, 8));

            List<BridgeControlWire.ControlMessage> sent = new ArrayList<>();
            doAnswer(inv -> {
                sent.add(BridgeControlWire.decode(inv.getArgument(2)));
                return null;
            }).when(player).sendPluginMessage(eq(plugin), eq(BridgeControlWire.CHANNEL_LOD_SYNC), any(byte[].class));

            // 1. Stale Overworld ClientViewSync MUST be dropped without sending baselines or poisoning sentBaseRegions
            byte[] staleOverworldSync = BridgeControlWire.encode(
                    new BridgeControlWire.ClientViewSync(DIM_OVERWORLD, 64));
            module.handleInboundSyncMessage(player, staleOverworldSync);
            assertTrue(sent.isEmpty(), "Cross-dimension ClientViewSync MUST NOT emit any RegionBaselineBatch");
            assertNull(views.get(playerId), "Cross-dimension ClientViewSync MUST NOT poison playerViews/sentBaseRegions");

            // 2. Also reject raw ResourceLocation mismatch ("minecraft:overworld")
            module.handleInboundSyncMessage(player,
                    BridgeControlWire.encode(new BridgeControlWire.ClientViewSync("minecraft:overworld", 64)));
            assertTrue(sent.isEmpty());
            assertNull(views.get(playerId));

            // 3. Matching Nether ClientViewSync (encoded or raw) MUST succeed and deliver Nether baseline cleanly
            module.handleInboundSyncMessage(player,
                    BridgeControlWire.encode(new BridgeControlWire.ClientViewSync(dimNether, 64)));
            assertEquals(1, sent.size());
            var batch = assertInstanceOf(BridgeControlWire.RegionBaselineBatch.class, sent.getFirst());
            assertEquals(dimNether, batch.dimKey());
            assertEquals(1, batch.regions().size());
            assertNotNull(views.get(playerId));
            assertTrue(views.get(playerId).sentBaseRegions.contains(MctgPaperModule.packRegionKey(0, 0)));

            // 4. ClientViewSync(dimNether, 0) force-reset clears sentBaseRegions (including (0,0)) so next expansion re-sends!
            sent.clear();
            module.handleInboundSyncMessage(player,
                    BridgeControlWire.encode(new BridgeControlWire.ClientViewSync(dimNether, 0)));
            assertTrue(views.get(playerId).sentBaseRegions.isEmpty(),
                    "ClientViewSync(dim, 0) MUST clear sentBaseRegions on Paper");
            module.handleInboundSyncMessage(player,
                    BridgeControlWire.encode(new BridgeControlWire.ClientViewSync(dimNether, 64)));
            assertEquals(1, sent.size(),
                    "Immediate expansion ClientViewSync(dim, 64) after radius=0 reset MUST re-push RegionBaselineBatch(0,0)");
        }
    }

    @Test
    void passThroughPublishedChunkLoadAndUnloadProducesZeroDirtyOrUnloadWrites(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish chunk (0, 0) in V22RegionStore (simulating already-compacted Base / published terrain)
            assertTrue(store.putDelta(DIM_OVERWORLD, 0, 0,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3)).writtenOrChanged());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Pass-through load of already-published chunk (0, 0) with isNewChunk=false: ZERO dirty enqueue!
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 0, 0, false),
                        "Pass-through load of already-published chunk MUST NOT enqueue dirty");
                assertEquals(0, pipeline.pendingDirtyCount());
                // Unload of unchanged pass-through chunk MUST NOT capture/write .v22c!
                assertFalse(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 0, 0),
                        "Unchanged pass-through chunk MUST NOT trigger pre-unload capture/re-encode");

                // 2. First load of unpublished chunk (1, 0): MUST seed & capture on early unload
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 1, 0, false),
                        "First load of unpublished chunk MUST enqueue initial seed");
                assertEquals(1, pipeline.pendingDirtyCount());
                assertTrue(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 1, 0),
                        "Unpublished pending seed MUST capture on early unload");

                // 3. Freshly generated chunk (isNewChunk=true) MUST seed & capture even if slot already existed
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 0, 0, true));
                assertTrue(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 0, 0));

                // 4. Real block mutation via markDirtyDim MUST capture on unload, then reset cleanly
                pub.markDirtyDim(DIM_OVERWORLD, 0, 0);
                assertTrue(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 0, 0),
                        "Real block edit MUST trigger pre-unload capture");
                assertFalse(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 0, 0),
                        "Second unload without further edits MUST NOT re-encode");
            }
        }
    }

    @Test
    void leavesDecayAndWorldHandlerDirtyEventsPropagateToPublisherWithoutBreakingPassThrough(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish chunks (3, 4) and (5, 5)
            assertTrue(store.putDelta(DIM_OVERWORLD, 3, 4,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(3, 4, -4, 19, true), 3)).writtenOrChanged());
            assertTrue(store.putDelta(DIM_OVERWORLD, 5, 5,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(5, 5, -4, 19, true), 3)).writtenOrChanged());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var module = new MctgPaperModule(mock(org.bukkit.plugin.java.JavaPlugin.class));
                var fPub = MctgPaperModule.class.getDeclaredField("publisher");
                fPub.setAccessible(true);
                fPub.set(module, pub);

                // Wire PaperWorldHandler -> MctgPaperModule.onExternalDirtyColumn (as LSSPaperPlugin does)
                var tracker = new dev.vox.lss.common.tracking.DirtyColumnTracker();
                var worldHandler = new dev.vox.lss.paper.PaperWorldHandler(null, tracker);
                worldHandler.setAdditionalDirtyListener(module::onExternalDirtyColumn);

                // Fire LeavesDecayEvent at block (50, 70, 68) -> chunk (3, 4) through PaperWorldHandler
                org.bukkit.World mockWorld = mock(org.bukkit.World.class);
                when(mockWorld.getKey()).thenReturn(org.bukkit.NamespacedKey.minecraft("overworld"));
                org.bukkit.block.Block leafBlock = mock(org.bukkit.block.Block.class);
                when(leafBlock.getWorld()).thenReturn(mockWorld);
                when(leafBlock.getX()).thenReturn(50);
                when(leafBlock.getZ()).thenReturn(68);
                var decayEvent = new org.bukkit.event.block.LeavesDecayEvent(leafBlock);

                var handleMethod = dev.vox.lss.paper.PaperWorldHandler.class
                        .getDeclaredMethod("handleUpdateEvent", org.bukkit.event.Event.class);
                handleMethod.setAccessible(true);
                handleMethod.invoke(worldHandler, decayEvent);

                List<V22PublishPipeline.ColumnKey> polled = pipeline.pollDirtyBatch(16, null);
                assertTrue(polled.contains(new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 3, 4)),
                        "LeavesDecayEvent via PaperWorldHandler MUST enqueue chunk (3,4) in CDN pipeline");
                assertTrue(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 3, 4),
                        "LeavesDecayEvent MUST set mutatedLiveChunks so early unload captures decayed leaves");

                // Untouched already-published chunk (5, 5) still retains zero-edit pass-through optimization!
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 5, 5, false));
                assertFalse(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 5, 5));
            }
        }
    }

    @Test
    void unloadQueueEvictionAt1024MarksColumnForForcedReseedUntilCommitted(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish (10, 10) so normal pass-through markLoadedDim would skip it
            assertTrue(store.putDelta(DIM_OVERWORLD, 10, 10,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(10, 10, -4, 19, true), 3)).writtenOrChanged());

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            // Pause the single unloadAsyncExecutor worker on (99, 99)'s overflow disk write (outside captureLocks)
            // so 1,025 enqueues immediately fill the 1,024-capacity ArrayBlockingQueue and evict (10, 10)!
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Hold single worker thread busy on (99, 99)
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                // 2. Enqueue (10, 10) at head of 1,024-capacity queue, then push 1,024 more tasks to evict (10, 10)
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 1000 + i, 0, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }

                // 3. Evicted (10, 10) MUST be marked for forced reseed even though it is already published!
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "Evicted unload snapshot MUST be recorded in evictedPendingReseedChunks");
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 10, 10, false),
                        "Next pass-through load of evicted column MUST force reseed even when already published");
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "Reseed flag MUST persist until a new version actually commits");

                // 4. Once a new version commits, the reseed flag is cleared and pass-through returns to 0-write!
                String[] biomes = new String[64];
                Arrays.fill(biomes, "minecraft:plains");
                BlockState[] stoneBlocks = new BlockState[4096];
                Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
                stoneBlocks[0] = Blocks.STONE.defaultBlockState();
                assertTrue(pub.encodeAndCommitDetached(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true,
                        List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null)),
                        false));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "Successful commit MUST clear evictedPendingReseedChunks marker");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 10, 10, false),
                        "Subsequent pass-through load after reseed commit should skip cleanly again");

                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void overflowDirectDiskWriteOn00DoesNotBlockGameplayMarkDirtyOnSameStripe640(@TempDir Path storeDir)
            throws Exception {
        // Confirm (0, 0) and (64, 0) collide on the exact same 64-way captureLocks stripe!
        var key00 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 0, 0);
        var key640 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 64, 0);
        assertEquals(key00.hashCode() & 63, key640.hashCode() & 63,
                "Test precondition: (0,0) and (64,0) must hash to the same 64-way stripe");

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            var directWriteEntered = new java.util.concurrent.CountDownLatch(1);
            var releaseDirectWrite = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);

            // Force (0, 0) unload into overflow encodeAndCommitDirect, then pause inside disk write
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 0 && key.chunkZ() == 0) {
                    return false;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 0 && col.chunkZ() == 0) {
                    directWriteEntered.countDown();
                    releaseDirectWrite.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 0, 0, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(directWriteEntered.await(5, TimeUnit.SECONDS),
                        "Background unload worker should enter overflow encodeAndCommitDirect on (0,0)");

                // While (0,0) is paused inside overflow Zstd/disk write, gameplay thread marks same-stripe (64,0)
                // AND even (0,0) itself dirty — NEITHER may block on disk I/O!
                CompletableFuture<Void> mark640 = CompletableFuture.runAsync(
                        () -> pub.markDirtyDim(DIM_OVERWORLD, 64, 0));
                CompletableFuture<Void> mark00 = CompletableFuture.runAsync(
                        () -> pub.markDirtyDim(DIM_OVERWORLD, 0, 0));

                assertDoesNotThrow(() -> mark640.get(500, TimeUnit.MILLISECONDS),
                        "Gameplay markDirty on same-stripe (64,0) MUST NOT block while (0,0) runs overflow disk write!");
                assertDoesNotThrow(() -> mark00.get(500, TimeUnit.MILLISECONDS),
                        "Gameplay markDirty on (0,0) MUST NOT block while (0,0) runs overflow disk write!");

                releaseDirectWrite.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pub.pendingUnloadCountEntriesForTest() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                List<V22PublishPipeline.ColumnKey> polled = pipeline.pollDirtyBatch(16, null);
                assertTrue(polled.contains(key640));
                assertTrue(polled.contains(key00),
                        "Live markDirty arriving during (0,0) overflow write MUST remain in dirtyQueue to supersede it");
            }
        }
    }

    @Test
    void identitySnapshotAtomicPairingPreventsTornIdentityAndGenerationAcrossConcurrentRotations() throws Exception {
        var module = new MctgPaperModule(mock(org.bukkit.plugin.java.JavaPlugin.class));
        CdnIdentity initial = new CdnIdentity("mctg", "lobby-paper", "world-1", 1L, String.format("%016x", 1L));
        var fSnap = MctgPaperModule.class.getDeclaredField("currentIdentitySnapshot");
        fSnap.setAccessible(true);
        fSnap.set(module, new MctgPaperModule.IdentitySnapshot(initial, 1L));

        var done = new java.util.concurrent.atomic.AtomicBoolean(false);
        var tornError = new java.util.concurrent.atomic.AtomicReference<String>(null);

        // Writer rotates identity & generation together 2,000 times via publishRotatedIdentitySnapshot
        var writer = CompletableFuture.runAsync(() -> {
            for (long g = 2L; g <= 2001L; g++) {
                CdnIdentity next = new CdnIdentity("mctg", "lobby-paper", "world-1", 1L, String.format("%016x", g));
                module.publishRotatedIdentitySnapshot(next);
            }
            done.set(true);
        });

        // Reader 1: Configuration-phase Netty hook reading module::identitySnapshot
        var cfgReader = CompletableFuture.runAsync(() -> {
            byte[] regBytes = BridgeControlWire.CHANNEL_IDENTITY_CONFIG.getBytes(StandardCharsets.UTF_8);
            while (!done.get() && tornError.get() == null) {
                var handler = new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(module::identitySnapshot);
                var ch = new EmbeddedChannel();
                ch.pipeline().addLast("vssmctg_paper_cfg_id", handler);
                try {
                    ch.writeInbound(new ServerboundCustomPayloadPacket(
                            new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                                    Unpooled.wrappedBuffer(regBytes))));
                    ch.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
                    var custom = (ClientboundCustomPayloadPacket) ch.readOutbound();
                    var dp = (DiscardedPayload) custom.payload();
                    byte[] raw = new byte[dp.data().readableBytes()];
                    dp.data().readBytes(raw);
                    var msg = (BridgeControlWire.CanonicalIdentityMsg) BridgeControlWire.decode(raw);
                    String expectedHash = String.format("%016x", msg.switchGeneration());
                    if (!expectedHash.equals(msg.identity().policyHash())) {
                        tornError.compareAndSet(null,
                                "Torn Config packet: policyHash=" + msg.identity().policyHash()
                                        + " vs gen=" + msg.switchGeneration());
                    }
                } finally {
                    ch.finishAndReleaseAll();
                }
            }
        });

        // Reader 2: Play-phase identitySnapshot() reader
        var playReader = CompletableFuture.runAsync(() -> {
            while (!done.get() && tornError.get() == null) {
                var snap = module.identitySnapshot();
                if (snap != null) {
                    String expectedHash = String.format("%016x", snap.switchGeneration());
                    if (!expectedHash.equals(snap.identity().policyHash())) {
                        tornError.compareAndSet(null,
                                "Torn Play snapshot: policyHash=" + snap.identity().policyHash()
                                        + " vs gen=" + snap.switchGeneration());
                    }
                }
            }
        });

        writer.get(10, TimeUnit.SECONDS);
        cfgReader.get(10, TimeUnit.SECONDS);
        playReader.get(10, TimeUnit.SECONDS);
        assertNull(tornError.get(), "Atomic IdentitySnapshot must NEVER emit torn (oldIdentity, newGen) pairs");
        assertEquals(2001L, module.identitySnapshot().switchGeneration());
        assertEquals(String.format("%016x", 2001L), module.identitySnapshot().identity().policyHash());
    }

    @Test
    void crossChannelSuspendedOverflowDirectWriteNeverOverwritesNewerEncodePoolCommit(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");

        BlockState[] oldDirtBlocks = new BlockState[4096];
        Arrays.fill(oldDirtBlocks, Blocks.AIR.defaultBlockState());
        oldDirtBlocks[0] = Blocks.DIRT.defaultBlockState();
        var oldDirtSec = List.of(new PaperYBandPublisher.DetachedSection(0, oldDirtBlocks, biomes, null, null));

        BlockState[] newDiamondBlocks = new BlockState[4096];
        Arrays.fill(newDiamondBlocks, Blocks.AIR.defaultBlockState());
        newDiamondBlocks[0] = Blocks.DIAMOND_BLOCK.defaultBlockState();
        var newDiamondSec = List.of(new PaperYBandPublisher.DetachedSection(0, newDiamondBlocks, biomes, null, null));

        V22Codec.ColumnPayload diamondPayload = PaperYBandPublisher.buildColumnPayload(
                4, 5, -4, 19, true, newDiamondSec);
        long expectedDiamondHash = V22Codec.encodeDelta(diamondPayload, 3).hash64();

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            var v1OverflowTriggered = new java.util.concurrent.atomic.AtomicBoolean(false);
            var v1SuspendedBeforeWrite = new java.util.concurrent.CountDownLatch(1);
            var releaseV1Write = new java.util.concurrent.CountDownLatch(1);
            var v1DirectReturned = new java.util.concurrent.atomic.AtomicReference<Boolean>(null);
            var pipelineSpy = spy(pipeline);

            // Force V1 (first submitCapturedColumn on (4,5)) into overflow encodeAndCommitDirectWithOrder
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 4 && key.chunkZ() == 5 && v1OverflowTriggered.compareAndSet(false, true)) {
                    return false;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            // Suspend V1 inside encodeAndCommitDirectWithOrder right BEFORE V22PublishPipeline writes to store
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 4 && col.chunkZ() == 5) {
                    v1SuspendedBeforeWrite.countDown();
                    releaseV1Write.await(5, TimeUnit.SECONDS);
                    boolean res = (Boolean) inv.callRealMethod();
                    v1DirectReturned.set(res);
                    return res;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. V1 old DIRT unload snapshot reserves commitOrder_V1 and suspends inside overflow direct write
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 4, 5, -4, 19, true, oldDirtSec, pub.nextCaptureSeq()));
                assertTrue(v1SuspendedBeforeWrite.await(5, TimeUnit.SECONDS),
                        "V1 overflow direct write should be suspended before store.putDelta");

                // 2. While V1 is suspended, chunk (4,5) reloads & player builds V2 DIAMOND_BLOCK, which submits
                //    through encodePool (bypassing directCommitLockFor!) and commits V2 first!
                pub.markDirtyDim(DIM_OVERWORLD, 4, 5);
                var key45 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 4, 5);
                long v2Order = pipelineSpy.reserveLiveCommitOrder(key45);
                assertTrue(pipelineSpy.submitCapturedColumn(policy.catalogEpoch(), key45, diamondPayload, v2Order));
                assertTrue(pipeline.awaitIdle(5_000L), "V2 encodePool commit must finish while V1 is suspended");

                var snapBeforeV1Resumes = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snapBeforeV1Resumes);
                assertEquals(expectedDiamondHash, snapBeforeV1Resumes.deltaHashes64()[0]);

                // 3. Release suspended V1 overflow direct write -> MUST be rejected by commitOrder gate!
                releaseV1Write.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pub.pendingUnloadCountEntriesForTest() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals(Boolean.FALSE, v1DirectReturned.get(),
                        "Stale V1 overflow direct write MUST return false when superseded by V2 encodePool commit");

                // 4. Verify disk store AND 15s Beat broadcast both preserve V2 DIAMOND_BLOCK (0 revert to V1!)
                var snapAfterV1 = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
                assertNotNull(snapAfterV1);
                assertEquals(1, snapAfterV1.deltaHashes64().length);
                assertEquals(expectedDiamondHash, snapAfterV1.deltaHashes64()[0],
                        "Cross-channel suspended V1 direct write MUST NEVER overwrite newer V2 encodePool commit!");

                List<BridgeControlWire.Beat15sUpdate> beats = pipeline.flushReadyBeat();
                assertEquals(1, beats.size());
                assertEquals(1, beats.getFirst().deltas().size());
                assertEquals(expectedDiamondHash, beats.getFirst().deltas().getFirst().colHash64());
            }
        }
    }

    @Test
    void blockStateIdentityMatchesCanonicalTableAndLivePackRunsOffGameplayThread(@TempDir Path storeDir)
            throws Exception {
        // 1. O(1) PaperIdentityTables lookup matches canonicalOf byte-for-byte
        assertEquals("minecraft:air", PaperYBandPublisher.blockStateIdentity(null));
        for (BlockState st : List.of(
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                Blocks.OAK_LOG.defaultBlockState(),
                Blocks.REDSTONE_ORE.defaultBlockState().setValue(net.minecraft.world.level.block.RedStoneOreBlock.LIT, true))) {
            assertEquals(dev.vox.lss.paper.PaperIdentityTables.canonicalOf(st),
                    PaperYBandPublisher.blockStateIdentity(st));
        }

        // 2. scheduleLivePackAsync runs buildColumnPayload + submitCapturedColumn strictly off gameplay thread
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L)) {
            var mockPipeline = mock(V22PublishPipeline.class);
            var packThread = new CompletableFuture<String>();
            when(mockPipeline.reserveLiveCommitOrder(any(V22PublishPipeline.ColumnKey.class))).thenReturn(42L);
            when(mockPipeline.submitCapturedColumn(anyLong(), any(), any(), eq(42L), anyLong())).thenAnswer(inv -> {
                packThread.complete(Thread.currentThread().getName());
                return true;
            });

            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());
            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, mockPipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var key = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 3, 4);
                var snap = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 3, 4, -4, 19, true, List.of(), pub.nextCaptureSeq());
                String caller = Thread.currentThread().getName();
                assertTrue(pub.scheduleLivePackAsync(key, snap, true, true));

                String worker = packThread.get(5, TimeUnit.SECONDS);
                assertNotEquals(caller, worker, "Live column packing MUST NOT execute on gameplay thread");
                assertTrue(worker.startsWith("vss-mctg-paper-live-pack-"),
                        "Expected dedicated live-pack worker thread, got: " + worker);
            }
        }
    }

    @Test
    void beatBroadcastPlanSkipsDisjointSharesSingleEncodeAcrossEnclosingAndCullsPartial() {
        var dNear = new BridgeControlWire.DeltaItem(2, 3, 111L);
        var dFar = new BridgeControlWire.DeltaItem(120, 0, 222L);
        var mNear = new BridgeControlWire.BaseMergeItem(0, 0, 0L, 333L, new short[]{0}, new long[]{111L});
        var beat = new BridgeControlWire.Beat15sUpdate(DIM_OVERWORLD, List.of(dNear, dFar), List.of(mNear));

        var plan = new MctgPaperModule.BeatBroadcastPlan(beat);

        // 1. Disjoint player far away -> O(1) empty skip
        var disjointView = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 500, 500, 32, 31, 31);
        assertTrue(plan.encodeForView(disjointView).isEmpty());

        // 2. Two players both fully enclosing the beat -> share the EXACT same byte[] reference (1 encode!)
        var hub1 = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 60, 0, 128, 3, 0);
        var hub2 = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 64, 4, 128, 4, 0);
        List<byte[]> enc1 = plan.encodeForView(hub1);
        List<byte[]> enc2 = plan.encodeForView(hub2);
        assertEquals(1, enc1.size());
        assertEquals(1, enc2.size());
        assertSame(enc1.getFirst(), enc2.getFirst(),
                "Fully enclosing players MUST share the exact same lazily-encoded byte[] slice");

        // 3. Partially overlapping player sees ONLY near items (dNear + mNear), excluding dFar
        var partialView = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 0, 0, 32, 0, 0);
        List<byte[]> encPartial = plan.encodeForView(partialView);
        assertEquals(1, encPartial.size());
        assertNotSame(enc1.getFirst(), encPartial.getFirst());
        var decoded = assertInstanceOf(BridgeControlWire.Beat15sUpdate.class,
                BridgeControlWire.decode(encPartial.getFirst()));
        assertEquals(List.of(dNear), decoded.deltas());
        assertEquals(1, decoded.merges().size());
        var gotMerge = decoded.merges().getFirst();
        assertEquals(mNear.regionX(), gotMerge.regionX());
        assertEquals(mNear.regionZ(), gotMerge.regionZ());
        assertEquals(mNear.newBaseHash64(), gotMerge.newBaseHash64());
        assertArrayEquals(mNear.absorbedIndices(), gotMerge.absorbedIndices());
        assertArrayEquals(mNear.absorbedHashes64(), gotMerge.absorbedHashes64());
    }

    @Test
    void explosionAndMultiBlockDirtyEventsDeduplicatePerChunk() throws Exception {
        var pub = mock(PaperYBandPublisher.class);
        var module = new MctgPaperModule(mock(org.bukkit.plugin.java.JavaPlugin.class));
        var fPub = MctgPaperModule.class.getDeclaredField("publisher");
        fPub.setAccessible(true);
        fPub.set(module, pub);

        var level = mock(ServerLevel.class);
        when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        var craftWorld = mock(org.bukkit.craftbukkit.CraftWorld.class);
        when(craftWorld.getHandle()).thenReturn(level);

        // Build 300 exploded blocks across only 2 chunks: (2, 3) and (3, 3)
        List<org.bukkit.block.Block> exploded = new ArrayList<>(300);
        for (int i = 0; i < 300; i++) {
            var b = mock(org.bukkit.block.Block.class);
            when(b.getWorld()).thenReturn(craftWorld);
            int cx = (i < 200) ? 2 : 3;
            when(b.getX()).thenReturn((cx << 4) + (i & 15));
            when(b.getZ()).thenReturn((3 << 4) + ((i >> 4) & 15));
            exploded.add(b);
        }

        module.markBlocksDirtyDeduplicated(exploded);

        verify(pub, times(1)).markDirty(level, 2, 3);
        verify(pub, times(1)).markDirty(level, 3, 3);
        verifyNoMoreInteractions(pub);
    }

    private static synchronized void markTilePublishedInStore(
            V22RegionStore store,
            Map<Long, long[]> bitmapsByRegion,
            String dimKey,
            OnDemandLodScheduler.TileCoord tile) {
        int rx16 = tile.baseRegionX16();
        int rz16 = tile.baseRegionZ16();
        long rk = MctgPaperModule.packRegionKey(rx16, rz16);
        long[] bitmap = bitmapsByRegion.computeIfAbsent(rk, k -> new long[4]);
        int minCx = tile.minChunkX();
        int minCz = tile.minChunkZ();
        for (int dz = 0; dz < 8; dz++) {
            for (int dx = 0; dx < 8; dx++) {
                int localIdx = CdnUrlSchema.localChunkIndex(minCx + dx, minCz + dz);
                bitmap[localIdx >>> 6] |= (1L << (localIdx & 63));
            }
        }
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[256];
        for (int i = 0; i < 256; i++) {
            if ((bitmap[i >>> 6] & (1L << (i & 63))) != 0L) {
                cols[i] = V22Codec.BaseColumn.ALL_AIR;
            }
        }
        var base = new V22Codec.BasePayload(rx16, rz16, -4, 19, true, bitmap, List.of(), cols);
        var blob = V22Codec.encodeBase(base, 1);
        try {
            store.putBaseDirect(store.currentEpoch(), dimKey, rx16, rz16, blob, bitmap);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void unloadAsyncOffloadsQueueFullDirectCommitOffGameplayThread(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L)) {
            var mockPipeline = mock(V22PublishPipeline.class);
            var directCommitThread = new CompletableFuture<String>();
            // Simulate saturated pipeline queue: submitCapturedColumn returns false, forcing overflow fallback
            when(mockPipeline.reserveLiveCommitOrder(any(V22PublishPipeline.ColumnKey.class))).thenReturn(1L);
            when(mockPipeline.submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong())).thenReturn(false);
            when(mockPipeline.encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong())).thenAnswer(inv -> {
                directCommitThread.complete(Thread.currentThread().getName());
                return true;
            });

            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());
            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, mockPipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var snap = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 5, 6, -4, 19, true, List.of());

                String callerThread = Thread.currentThread().getName();
                pub.enqueueUnloadAsync(snap);

                String workerThread = directCommitThread.get(5, TimeUnit.SECONDS);
                assertNotEquals(callerThread, workerThread,
                        "Queue-full unload Zstd/disk fallback MUST NEVER run synchronously on gameplay thread");
                assertTrue(workerThread.startsWith("vss-mctg-paper-unload-async"),
                        "Expected dedicated unload async worker thread, got: " + workerThread);
            }
        }
    }

    @Test
    void paperMctgAdminCommandsEnforcePermissionsStatusAndResume(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.isConnected()).thenReturn(true);
            var pub = new PaperYBandPublisher(null, cfg, store, pipeline, tunnel, Set.of(), () -> null, () -> {});
            var module = new MctgPaperModule(mock(org.bukkit.plugin.java.JavaPlugin.class));
            for (var entry : Map.of(
                    "config", cfg,
                    "regionStore", store,
                    "pipeline", pipeline,
                    "tunnel", tunnel,
                    "publisher", pub).entrySet()) {
                var f = MctgPaperModule.class.getDeclaredField(entry.getKey());
                f.setAccessible(true);
                f.set(module, entry.getValue());
            }

            var ctor = PaperCommands.class.getDeclaredConstructor(Supplier.class, Supplier.class, Supplier.class);
            ctor.setAccessible(true);
            var commands = ctor.newInstance(
                    (Supplier<?>) () -> null,
                    (Supplier<?>) PaperConfig::new,
                    (Supplier<?>) () -> module);

            List<String> deniedMsgs = new ArrayList<>();
            CommandSender pleb = mock(CommandSender.class);
            doAnswer(inv -> { deniedMsgs.add(inv.getArgument(0)); return null; }).when(pleb).sendMessage(anyString());
            assertTrue(commands.onCommand(pleb, null, "lsslod", new String[]{"mctg", "status"}));
            assertTrue(deniedMsgs.getFirst().contains("Permission denied"));

            List<String> opMsgs = new ArrayList<>();
            CommandSender op = mock(CommandSender.class);
            when(op.isOp()).thenReturn(true);
            doAnswer(inv -> { opMsgs.add(inv.getArgument(0)); return null; }).when(op).sendMessage(anyString());
            assertTrue(commands.onCommand(op, null, "lsslod", new String[]{"mctg", "status"}));
            assertTrue(opMsgs.getFirst().contains("vss-mctg Paper: enabled=true"));
            assertTrue(opMsgs.getFirst().contains("intervalSec=15"));
            assertTrue(opMsgs.getFirst().contains("compactThreshold=64"));
        }
    }

    @Test
    void sameKeyWorldReplacementRequiresMatchingMaskAndEpoch(@TempDir Path storeDir) throws Exception {
        var settings = mock(PaperConfig.class);
        when(settings.xrayObfuscation()).thenReturn("auto");
        var manager = PaperXrayMaskManager.class;
        var activate = manager.getDeclaredMethod("activate", dev.vox.lss.common.config.ServerConfigBase.class);
        activate.setAccessible(true);
        var deactivate = manager.getDeclaredMethod("deactivate", manager);
        deactivate.setAccessible(true);
        var owner = activate.invoke(null, settings);

        var biomeReg = new MappedRegistry<Biome>(Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
        var plains = new Biome.BiomeBuilder()
                .hasPrecipitation(true).temperature(0.8f).downfall(0.4f)
                .specialEffects(new BiomeSpecialEffects.Builder()
                        .waterColor(4159204).waterFogColor(329011).fogColor(12638463).skyColor(7907327).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY).build();
        Registry.register(biomeReg, ResourceKey.create(Registries.BIOME, Biomes.PLAINS.location()), plains);
        var regAccess = mock(net.minecraft.core.RegistryAccess.class);
        when(regAccess.registryOrThrow(Registries.BIOME)).thenReturn(biomeReg);

        var masked = mock(ServerLevel.class);
        when(masked.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(masked.registryAccess()).thenReturn(regAccess);
        var worldCfg = mock(io.papermc.paper.configuration.WorldConfiguration.class);
        worldCfg.anticheat = mock(io.papermc.paper.configuration.WorldConfiguration.Anticheat.class);
        worldCfg.anticheat.antiXray = mock(io.papermc.paper.configuration.WorldConfiguration.Anticheat.AntiXray.class);
        worldCfg.anticheat.antiXray.enabled = true;
        worldCfg.anticheat.antiXray.maxBlockHeight = 64;
        worldCfg.anticheat.antiXray.hiddenBlocks = List.of(Blocks.DIAMOND_ORE);
        when(masked.paperConfig()).thenReturn(worldCfg);

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var cfg = new PaperMctgConfig();
            cfg.enabled = true;
            var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");
            var tunnel = mock(SubServerTunnelService.class);
            when(tunnel.publicationNamespace()).thenReturn(
                    new SubServerTunnelService.PublicationNamespace(store.currentEpoch(), id));
            // Policy says "off", but level actually has Anti-Xray enabled -> MUST FAIL CLOSED!
            var mismatchedPolicy = new MctgSubServerConfig.PublishedPolicySnapshot(
                    id, store.currentEpoch(), Map.of("minecraft:overworld", "off"));
            var verifyTriggered = new java.util.concurrent.atomic.AtomicBoolean(false);
            var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(),
                    () -> mismatchedPolicy, () -> verifyTriggered.set(true));

            assertNull(pub.verifyActivePolicyForLevel(masked),
                    "Mismatched Anti-Xray fingerprint MUST fail closed and return null!");
            assertTrue(verifyTriggered.get(), "Mismatch MUST trigger policy refresh!");
        } finally {
            deactivate.invoke(null, owner);
        }
    }

    @Test
    void sendSyncBootstrapPrecedesWithCanonicalIdentityAcrossPolicyRotation() throws Exception {
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var globalSched = mock(io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getServer()).thenReturn(server);
        when(server.getGlobalRegionScheduler()).thenReturn(globalSched);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(globalSched).execute(eq(plugin), any(Runnable.class));

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.maxConcurrentStreamsPerPlayer = 12;
        var tunnel = mock(SubServerTunnelService.class);
        when(tunnel.effectiveCdnBaseUrl()).thenReturn("https://cdn.v22.example");
        when(tunnel.effectiveCdnRequired()).thenReturn(true);

        var idV1 = new CdnIdentity("mctg", "lobby-paper", "world-1", 1L, "1111111111111111");
        var idV2 = new CdnIdentity("mctg", "lobby-paper", "world-1", 1L, "2222222222222222");

        var module = new MctgPaperModule(plugin);
        var fCfg = MctgPaperModule.class.getDeclaredField("config");
        fCfg.setAccessible(true);
        fCfg.set(module, cfg);
        var fTun = MctgPaperModule.class.getDeclaredField("tunnel");
        fTun.setAccessible(true);
        fTun.set(module, tunnel);
        var fPol = MctgPaperModule.class.getDeclaredField("publishedPolicy");
        fPol.setAccessible(true);
        fPol.set(module, new MctgSubServerConfig.PublishedPolicySnapshot(idV1, 1L, Map.of()));
        var fSnap = MctgPaperModule.class.getDeclaredField("currentIdentitySnapshot");
        fSnap.setAccessible(true);
        fSnap.set(module, new MctgPaperModule.IdentitySnapshot(idV1, 1L));

        List<BridgeControlWire.ControlMessage> sent = new ArrayList<>();
        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        doAnswer(inv -> {
            assertEquals(BridgeControlWire.CHANNEL_LOD_SYNC, inv.getArgument(1));
            sent.add(BridgeControlWire.decode(inv.getArgument(2)));
            return null;
        }).when(player).sendPluginMessage(eq(plugin), eq(BridgeControlWire.CHANNEL_LOD_SYNC), any(byte[].class));

        // 1. Initial bootstrap (gen=1, idV1): MUST send CanonicalIdentityMsg BEFORE SyncBootstrap
        module.sendSyncBootstrapToPlayer(player);
        assertEquals(2, sent.size());
        var idMsg1 = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, sent.get(0));
        var bootMsg1 = assertInstanceOf(BridgeControlWire.SyncBootstrap.class, sent.get(1));
        assertEquals(idV1, idMsg1.identity());
        assertEquals(1L, idMsg1.switchGeneration());
        assertEquals(idV1, bootMsg1.identity());
        assertEquals(1L, bootMsg1.switchGeneration());
        assertEquals("https://cdn.v22.example", bootMsg1.cdnBaseUrl());
        assertEquals(12, bootMsg1.maxConcurrentStreams());
        assertTrue(bootMsg1.cdnRequired());

        // 2. Simulate live Anti-Xray policy rotation (idV1 -> idV2, gen=2) via atomic snapshot publication
        sent.clear();
        fPol.set(module, new MctgSubServerConfig.PublishedPolicySnapshot(idV2, 2L, Map.of()));
        module.publishRotatedIdentitySnapshot(idV2);
        module.sendSyncBootstrapToPlayer(player);

        assertEquals(2, sent.size());
        var idMsg2 = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, sent.get(0));
        var bootMsg2 = assertInstanceOf(BridgeControlWire.SyncBootstrap.class, sent.get(1));
        assertEquals(idV2, idMsg2.identity());
        assertEquals(2L, idMsg2.switchGeneration());
        assertEquals(idV2, bootMsg2.identity());
        assertEquals(2L, bootMsg2.switchGeneration());
    }

    @Test
    void staleLivePackSubmissionNeverClearsNewerEvictedUnloadReseedMarker(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish (10, 10) so normal pass-through markLoadedDim would skip it unless reseed is active
            assertTrue(store.putDelta(DIM_OVERWORLD, 10, 10,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(10, 10, -4, 19, true), 3)).writtenOrChanged());

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var staleSubmitDone = new java.util.concurrent.CountDownLatch(1);
            var freshSubmitDone = new java.util.concurrent.CountDownLatch(1);
            var submitCount = new java.util.concurrent.atomic.AtomicInteger();

            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                boolean ok = (boolean) inv.callRealMethod();
                if (ok && key.chunkX() == 10 && key.chunkZ() == 10) {
                    if (submitCount.incrementAndGet() == 1) {
                        staleSubmitDone.countDown();
                    } else {
                        freshSubmitDone.countDown();
                    }
                }
                return ok;
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Hold unloadAsyncExecutor worker on (99, 99)
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                // 2. Capture an OLDER live snapshot for (10, 10), then capture & evict a NEWER unload snapshot for (10, 10)
                var key10 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 10, 10);
                long olderLiveSeq = pub.nextCaptureSeq();
                var olderLiveSnap = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, List.of(), olderLiveSeq);

                long newerUnloadSeq = pub.nextCaptureSeq();
                assertTrue(newerUnloadSeq > olderLiveSeq);
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, List.of(), newerUnloadSeq));
                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 2000 + i, 0, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }

                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10));
                assertEquals(newerUnloadSeq, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 10, 10));
                assertFalse(pub.isEvictedPendingReseedForTest("minecraft_the_nether", 10, 10),
                        "Evicted reseed tracking MUST remain isolated per dimension");

                // 3. Now the OLDER live-pack task finishes, submits AND commits to disk:
                //    Because olderLiveSeq < newerUnloadSeq, it MUST NOT wipe the newer evicted reseed marker!
                assertTrue(pub.scheduleLivePackAsync(key10, olderLiveSnap, true, true));
                assertTrue(staleSubmitDone.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "Stale live-pack disk commit (seq=" + olderLiveSeq + ") MUST NOT clear newer evicted unload marker (minRequiredSeq=" + newerUnloadSeq + ")!");
                assertEquals(newerUnloadSeq, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 10, 10));
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 10, 10, false),
                        "Reloading (10, 10) after stale live commit MUST still force reseed");

                // 4. Once a genuinely newer live snapshot (freshLiveSeq >= newerUnloadSeq) commits, marker clears!
                long freshLiveSeq = pub.nextCaptureSeq();
                assertTrue(freshLiveSeq > newerUnloadSeq);
                var freshLiveSnap = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, List.of(), freshLiveSeq);
                assertTrue(pub.scheduleLivePackAsync(key10, freshLiveSnap, true, true));
                assertTrue(freshSubmitDone.await(5, TimeUnit.SECONDS));
                long clearDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10)
                        && System.nanoTime() < clearDeadline) {
                    Thread.sleep(5);
                }
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "Newer submission (seq=" + freshLiveSeq + ") MUST clear evicted reseed marker");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 10, 10, false),
                        "Pass-through optimization MUST resume once newer version committed");

                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void cauldronLevelChangeMarksChunkDirtyWhilePreservingPassThroughOptimization(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish both (6, 7) and untouched (8, 8)
            assertTrue(store.putDelta(DIM_OVERWORLD, 6, 7,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(6, 7, -4, 19, true), 3)).writtenOrChanged());
            assertTrue(store.putDelta(DIM_OVERWORLD, 8, 8,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(8, 8, -4, 19, true), 3)).writtenOrChanged());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var module = new MctgPaperModule(mock(org.bukkit.plugin.java.JavaPlugin.class));
                var fPub = MctgPaperModule.class.getDeclaredField("publisher");
                fPub.setAccessible(true);
                fPub.set(module, pub);

                var level = mock(ServerLevel.class);
                when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
                var craftWorld = mock(org.bukkit.craftbukkit.CraftWorld.class);
                when(craftWorld.getHandle()).thenReturn(level);

                var cauldronBlock = mock(org.bukkit.block.Block.class);
                when(cauldronBlock.getWorld()).thenReturn(craftWorld);
                when(cauldronBlock.getX()).thenReturn((6 << 4) + 3);
                when(cauldronBlock.getZ()).thenReturn((7 << 4) + 5);

                var event = mock(org.bukkit.event.block.CauldronLevelChangeEvent.class);
                when(event.getBlock()).thenReturn(cauldronBlock);
                module.onCauldronLevelChange(event);

                var dirty = pipeline.pollDirtyBatch(16, null);
                assertEquals(List.of(new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 6, 7)), dirty,
                        "CauldronLevelChangeEvent MUST mark the cauldron's chunk dirty for delta publishing");
                assertTrue(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 6, 7),
                        "Chunk dirtied by CauldronLevelChangeEvent MUST remain eligible for pre-unload capture");

                // Untouched pre-published chunk (8, 8) still pays zero pass-through cost
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 8, 8, false),
                        "Unchanged pre-published chunk MUST still skip pass-through re-encoding");
                assertFalse(pub.consumeUnloadCaptureEligibility(DIM_OVERWORLD, 8, 8),
                        "Unchanged pre-published chunk MUST still skip pre-unload capture");
            }
        }
    }

    @Test
    void nullIdentitySnapshotNeverFallsBackToTornPublishedPolicyAndGeneration() throws Exception {
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var globalSched = mock(io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getServer()).thenReturn(server);
        when(server.getGlobalRegionScheduler()).thenReturn(globalSched);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(globalSched).execute(eq(plugin), any(Runnable.class));

        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var tunnel = mock(SubServerTunnelService.class);
        when(tunnel.effectiveCdnBaseUrl()).thenReturn("https://cdn.v22.example");
        when(tunnel.effectiveCdnRequired()).thenReturn(true);

        var idB = new CdnIdentity("mctg", "lobby-paper", "world-b", 1L, "bbbbbbbbbbbbbbbb");
        var idC = new CdnIdentity("mctg", "lobby-paper", "world-c", 1L, "cccccccccccccccc");

        var module = new MctgPaperModule(plugin);
        var fCfg = MctgPaperModule.class.getDeclaredField("config");
        fCfg.setAccessible(true);
        fCfg.set(module, cfg);
        var fTun = MctgPaperModule.class.getDeclaredField("tunnel");
        fTun.setAccessible(true);
        fTun.set(module, tunnel);
        var fPol = MctgPaperModule.class.getDeclaredField("publishedPolicy");
        fPol.setAccessible(true);
        var fGen = MctgPaperModule.class.getDeclaredField("switchGeneration");
        fGen.setAccessible(true);
        var fSnap = MctgPaperModule.class.getDeclaredField("currentIdentitySnapshot");
        fSnap.setAccessible(true);

        // Simulate mid-rotation state: publishedPolicy holds idB and switchGeneration is 99,
        // while atomic currentIdentitySnapshot is null.
        fPol.set(module, new MctgSubServerConfig.PublishedPolicySnapshot(idB, 2L, Map.of()));
        ((java.util.concurrent.atomic.AtomicLong) fGen.get(module)).set(99L);
        fSnap.set(module, null);

        assertNull(module.identitySnapshot(),
                "identitySnapshot() MUST NOT synthesize a torn (publishedPolicy, switchGeneration) pair when currentIdentitySnapshot is null");
        assertNull(module.identity());

        // Configuration-phase Netty hook MUST skip sending any CanonicalIdentityMsg before FinishConfiguration
        // EVEN AFTER the client registers CHANNEL_IDENTITY_CONFIG, because currentIdentitySnapshot is null!
        byte[] regBytes = BridgeControlWire.CHANNEL_IDENTITY_CONFIG.getBytes(StandardCharsets.UTF_8);
        var channel = new EmbeddedChannel();
        channel.pipeline().addLast("vssmctg_paper_cfg_id",
                new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(module::identitySnapshot));
        channel.writeInbound(new ServerboundCustomPayloadPacket(
                new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                        Unpooled.wrappedBuffer(regBytes))));
        channel.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
        Object firstOutbound = channel.readOutbound();
        assertSame(ClientboundFinishConfigurationPacket.INSTANCE, firstOutbound,
                "When currentIdentitySnapshot is null, Config hook MUST pass FinishConfiguration through with ZERO identity hint");
        assertNull(channel.readOutbound());
        channel.finishAndReleaseAll();

        // Play-phase SyncBootstrap MUST send ZERO frames while currentIdentitySnapshot is null
        List<BridgeControlWire.ControlMessage> sent = new ArrayList<>();
        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        doAnswer(inv -> {
            sent.add(BridgeControlWire.decode(inv.getArgument(2)));
            return null;
        }).when(player).sendPluginMessage(eq(plugin), eq(BridgeControlWire.CHANNEL_LOD_SYNC), any(byte[].class));

        module.sendSyncBootstrapToPlayer(player);
        assertTrue(sent.isEmpty(),
                "Play-phase SyncBootstrap MUST send zero frames while currentIdentitySnapshot is null");

        // Once atomic IdentitySnapshot is published for idC (gen=100), both Config and Play emit exact paired (idC, 100)
        var published = module.publishRotatedIdentitySnapshot(idC);
        assertNotNull(published);
        assertEquals(idC, published.identity());
        assertEquals(100L, published.switchGeneration());
        assertEquals(published, module.identitySnapshot());

        var channelAfter = new EmbeddedChannel();
        channelAfter.pipeline().addLast("vssmctg_paper_cfg_id",
                new PaperIdentityConfigurationHook.ConfigIdentityChannelHandler(module::identitySnapshot));
        channelAfter.writeInbound(new ServerboundCustomPayloadPacket(
                new DiscardedPayload(ResourceLocation.parse("minecraft:register"),
                        Unpooled.wrappedBuffer(regBytes))));
        channelAfter.writeOutbound(ClientboundFinishConfigurationPacket.INSTANCE);
        var cfgPkt = assertInstanceOf(ClientboundCustomPayloadPacket.class, channelAfter.readOutbound());
        var cfgPayload = assertInstanceOf(DiscardedPayload.class, cfgPkt.payload());
        var cfgMsg = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class,
                BridgeControlWire.decode(io.netty.buffer.ByteBufUtil.getBytes(cfgPayload.data())));
        assertEquals(idC, cfgMsg.identity());
        assertEquals(100L, cfgMsg.switchGeneration());
        assertSame(ClientboundFinishConfigurationPacket.INSTANCE, channelAfter.readOutbound());
        channelAfter.finishAndReleaseAll();

        module.sendSyncBootstrapToPlayer(player);
        assertEquals(2, sent.size());
        var idMsg = assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, sent.get(0));
        var bootMsg = assertInstanceOf(BridgeControlWire.SyncBootstrap.class, sent.get(1));
        assertEquals(idC, idMsg.identity());
        assertEquals(100L, idMsg.switchGeneration());
        assertEquals(idC, bootMsg.identity());
        assertEquals(100L, bootMsg.switchGeneration());
    }

    @Test
    void evictedReseedMarkerSurvivesPoolAcceptFollowedByDiskIoFailureAndClearsOnlyAfterTrueDiskCommit(
            @TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish (10, 10) as all-air so normal pass-through markLoadedDim would skip it unless reseed is active
            assertTrue(store.putDelta(DIM_OVERWORLD, 10, 10,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(10, 10, -4, 19, true), 3)).writtenOrChanged());

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var failedAttemptAccepted = new java.util.concurrent.CountDownLatch(1);
            var recoveredAttemptAccepted = new java.util.concurrent.CountDownLatch(1);
            var acceptCount = new java.util.concurrent.atomic.AtomicInteger();

            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                boolean accepted = (boolean) inv.callRealMethod();
                if (accepted && key.chunkX() == 10 && key.chunkZ() == 10) {
                    if (acceptCount.incrementAndGet() == 1) {
                        failedAttemptAccepted.countDown();
                    } else {
                        recoveredAttemptAccepted.countDown();
                    }
                }
                return accepted;
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Hold unloadAsyncExecutor worker on (99, 99) and evict (10, 10) at the 1,024 queue cap
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                long evictedSeq = pub.nextCaptureSeq();
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, List.of(), evictedSeq));
                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 3000 + i, 0, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10));
                assertEquals(evictedSeq, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 10, 10));

                // 2. Sabotage the Overworld delta directory so encodePool's store.putDelta throws IOException!
                Path dimDir = store.rootDir().resolve(DIM_OVERWORLD);
                Path dimBackup = store.rootDir().resolve(DIM_OVERWORLD + ".bak");
                Files.move(dimDir, dimBackup);
                Files.writeString(dimDir, "sabotaged-not-a-directory");

                String[] biomes = new String[64];
                Arrays.fill(biomes, "minecraft:plains");
                BlockState[] stoneBlocks = new BlockState[4096];
                Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
                stoneBlocks[0] = Blocks.STONE.defaultBlockState();
                var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

                // 3. Submit a newer reseed snapshot: submitCapturedColumn returns TRUE (accepted into encodePool),
                //    but subsequent disk write throws IOException -> storage halts and marker MUST NOT be cleared!
                var key10 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 10, 10);
                var failingReseedSnap = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, stoneSec, pub.nextCaptureSeq());
                assertTrue(pub.scheduleLivePackAsync(key10, failingReseedSnap, true, true));
                assertTrue(failedAttemptAccepted.await(5, TimeUnit.SECONDS),
                        "New reseed task must be accepted by pipeline.submitCapturedColumn before hitting disk error");
                assertTrue(pipeline.awaitIdle(5_000L));
                assertTrue(pub.isStorageWriteHalted(),
                        "Disk IOException inside encodePool MUST halt storage writes");
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "Evicted reseed marker MUST survive when submitCapturedColumn returned true but disk write threw IOException!");

                // 4. Restore disk & resume publishing -> reloading (10, 10) MUST STILL force reseed!
                Files.deleteIfExists(dimDir);
                Files.move(dimBackup, dimDir);
                assertTrue(pub.resumePublishing());
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 10, 10, false),
                        "After resumePublishing(), reloading evicted column whose prior disk write failed MUST still force reseed!");
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10));

                // 5. Fresh reseed snapshot now commits truly to disk -> ColumnCommitListener clears marker & restores pass-through!
                var recoveredReseedSnap = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 10, 10, -4, 19, true, stoneSec, pub.nextCaptureSeq());
                assertTrue(pub.scheduleLivePackAsync(key10, recoveredReseedSnap, true, true));
                assertTrue(recoveredAttemptAccepted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isStorageWriteHalted());
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 10, 10),
                        "True disk commit via ColumnCommitListener MUST clear evicted reseed marker");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 10, 10, false),
                        "Subsequent pass-through load MUST return to zero-rewrite skip once true disk commit succeeded");

                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void evictedReseedOverflowBeyond65536SpillsLosslesslyToTier2WhilePreservingNeighborPassThrough(
            @TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish first Tier-1 chunk (0,0), Tier-2 overflow chunks (65536..65539, 0) in region (4096,0),
            // AND unaffected sibling chunk (65540, 0) in the EXACT SAME Tier-2 region (4096,0)!
            for (int cx : new int[]{0, 65536, 65537, 65538, 65539, 65540}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, 0,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, 0, -4, 19, true), 3)).writtenOrChanged());
            }

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Fill Tier 1 to exact cap (65,536 chunks: (0,0) .. (65535,0))
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, i + 1L);
                }
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES, pub.evictedTier1SizeForTest());
                assertEquals(0, pub.evictedTier2RegionCountForTest());
                assertEquals(0, pub.evictedTier3DimCountForTest());

                // 2. Inject 4 more evicted chunks (65,537th .. 65,540th) into region (4096, 0)
                for (int cx = 65536; cx <= 65539; cx++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, cx, 0, cx + 1L);
                }
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES, pub.evictedTier1SizeForTest(),
                        "Tier 1 MUST remain strictly bounded at 65,536 without dropping existing entries");
                assertEquals(1, pub.evictedTier2RegionCountForTest(),
                        "Overflow chunks in same 16x16 region MUST compact into a single Tier-2 256-bit RegionReseedState");
                assertEquals(0, pub.evictedTier3DimCountForTest());

                // 3. First Tier-1 chunk (0,0) MUST NOT be silently dropped!
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 0, 0),
                        "First Tier-1 evicted chunk MUST survive overflow beyond 65,536");
                assertEquals(1L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 0, 0));
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 0, 0, false),
                        "Reloading first Tier-1 chunk MUST still trigger forced reseed");

                // 4. All 65,537th..65,540th overflow chunks MUST retain independent per-slot thresholds & forced reseed eligibility
                for (int cx = 65536; cx <= 65539; cx++) {
                    assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, cx, 0),
                            "Overflow chunk (" + cx + ",0) MUST be tracked in Tier 2");
                    assertEquals(cx + 1L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, cx, 0));
                    assertTrue(pub.markLoadedDim(DIM_OVERWORLD, cx, 0, false),
                            "Reloading Tier-2 overflow chunk (" + cx + ",0) MUST trigger forced reseed");
                }

                // 5. Unaffected sibling chunk (65540, 0) in the EXACT SAME Tier-2 region (4096,0) MUST stay 0-rewrite!
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65540, 0),
                        "Unaffected neighbor in same 16x16 Tier-2 region MUST NOT falsely flag for reseed");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 65540, 0, false),
                        "Unaffected published neighbor in same Tier-2 region MUST retain zero-rewrite pass-through");
                assertFalse(pub.isEvictedPendingReseedForTest("minecraft_the_nether", 65536, 0),
                        "Tier-2 tracking MUST remain isolated per dimension");

                // 6. Tier-3 fail-safe: fill remaining Tier-2 regions (at z=16, distinct rx16) then overflow 1 more
                for (int r = 0; r < PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS - 1; r++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, r * 16, 16, 70_000L + r);
                }
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS, pub.evictedTier2RegionCountForTest());
                assertEquals(0, pub.evictedTier3DimCountForTest());

                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16, 999_999L);
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS, pub.evictedTier2RegionCountForTest(),
                        "Tier 2 MUST stay strictly bounded at MAX_EVICTED_RESEED_REGIONS (4,096)");
                assertEquals(1, pub.evictedTier3DimCountForTest(),
                        "Exhausting both Tier 1 & Tier 2 MUST activate Tier-3 per-dimension fail-safe floor");
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16));
                assertEquals(999_999L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, -16, -16));
                assertFalse(pub.isEvictedPendingReseedForTest("minecraft_the_nether", -16, -16),
                        "Tier-3 fail-safe floor MUST remain isolated per dimension");
            }
        }
    }

    @Test
    void tier2EvictedReseedClearsExactBitOnlyAfterQualifyingDiskCommitWithoutAffectingSiblings(
            @TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish sibling Tier-2 chunks (65536,0) and (65537,0) in region (4096,0)
            for (int cx : new int[]{65536, 65537}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, 0,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, 0, -4, 19, true), 3)).writtenOrChanged());
            }

            var submittedCounts = new java.util.concurrent.atomic.AtomicInteger();
            var latch1 = new java.util.concurrent.CountDownLatch(1);
            var latch2 = new java.util.concurrent.CountDownLatch(1);
            var latch3 = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                boolean ok = (boolean) inv.callRealMethod();
                if (ok) {
                    int n = submittedCounts.incrementAndGet();
                    if (n == 1) latch1.countDown();
                    else if (n == 2) latch2.countDown();
                    else if (n == 3) latch3.countDown();
                }
                return ok;
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Fill Tier 1 to exact cap (65,536 entries)
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, 1L);
                }
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES, pub.evictedTier1SizeForTest());

                // 2. Capture staleSeq BEFORE recording 65,537th & 65,538th chunks into Tier 2
                long staleSeq = pub.nextCaptureSeq();
                long evictedSeqA = pub.nextCaptureSeq();
                long evictedSeqB = pub.nextCaptureSeq();
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0, evictedSeqA);
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 65537, 0, evictedSeqB);
                assertEquals(1, pub.evictedTier2RegionCountForTest());
                assertEquals(evictedSeqA, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 65536, 0));
                assertEquals(evictedSeqB, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 65537, 0));

                String[] biomes = new String[64];
                Arrays.fill(biomes, "minecraft:plains");
                BlockState[] stoneBlocks = new BlockState[4096];
                Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
                stoneBlocks[0] = Blocks.STONE.defaultBlockState();
                var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

                var keyA = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 65536, 0);
                var keyB = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 65537, 0);

                // 3. Stale captureSeq (< minRequiredCaptureSeq) true disk commit MUST NOT clear Tier-2 bit!
                var staleSnapA = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 65536, 0, -4, 19, true, stoneSec, staleSeq);
                assertTrue(pub.scheduleLivePackAsync(keyA, staleSnapA, true, true));
                assertTrue(latch1.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0),
                        "Stale captureSeq (" + staleSeq + ") disk commit MUST NOT clear Tier-2 bit (minRequired=" + evictedSeqB + ")!");
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 65536, 0, false));

                // 4. Qualifying captureSeq (>= minRequiredCaptureSeq) true disk commit for (65536,0)
                //    MUST clear ONLY (65536,0) bit without touching sibling (65537,0)!
                long freshSeqA = pub.nextCaptureSeq();
                assertTrue(freshSeqA >= evictedSeqB);
                var freshSnapA = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 65536, 0, -4, 19, true, stoneSec, freshSeqA);
                assertTrue(pub.scheduleLivePackAsync(keyA, freshSnapA, true, true));
                assertTrue(latch2.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0),
                        "Qualifying true disk commit MUST clear exact Tier-2 bit for (65536,0)");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 65536, 0, false),
                        "Cleared Tier-2 chunk MUST resume zero-rewrite pass-through");

                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65537, 0),
                        "Clearing (65536,0) MUST NOT affect pending sibling (65537,0) in same Tier-2 region!");
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 65537, 0, false));
                assertEquals(1, pub.evictedTier2RegionCountForTest());

                // 5. Qualifying true disk commit for last remaining sibling (65537,0) MUST clear bit & remove empty region entry
                long freshSeqB = pub.nextCaptureSeq();
                var freshSnapB = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 65537, 0, -4, 19, true, stoneSec, freshSeqB);
                assertTrue(pub.scheduleLivePackAsync(keyB, freshSnapB, true, true));
                assertTrue(latch3.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65537, 0));
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 65537, 0, false));
                assertEquals(0, pub.evictedTier2RegionCountForTest(),
                        "Tier-2 RegionReseedState MUST be removed once all 256 dirty bits are cleared");
            }
        }
    }

    @Test
    void markLoadedDimInterleavedWithPendingUnloadNeverMissesEvictionYetSkipsCleanUnload(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            for (int cx : new int[]{20, 21}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, 20,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, 20, -4, 19, true), 3)).writtenOrChanged());
            }

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var cleanUnloadDone = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                boolean ok = (boolean) inv.callRealMethod();
                if (key.chunkX() == 21 && key.chunkZ() == 20) {
                    cleanUnloadDone.countDown();
                }
                return ok;
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Clean unload completes without eviction -> subsequent markLoadedDim stays zero-rewrite pass-through!
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 21, 20, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(cleanUnloadDone.await(5, TimeUnit.SECONDS));
                long cleanDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pub.pendingUnloadCountEntriesForTest() > 0 && System.nanoTime() < cleanDeadline) {
                    Thread.sleep(5);
                }
                assertEquals(0, pub.pendingUnloadCountEntriesForTest());
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 21, 20));
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 21, 20, false),
                        "After clean UnloadTask completion (no eviction), markLoadedDim MUST keep zero-rewrite pass-through");

                // 2. Hold unloadAsyncExecutor worker on (99,99), enqueue (20,20) so pendingUnloadCounts contains (20,20)
                //    BEFORE eviction has happened (needsEvictedReseed == false right now!).
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 20, 20, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 20, 20),
                        "Precondition: (20,20) is queued in pendingUnloadCounts, not yet evicted");

                // markLoadedDim MUST observe pendingUnloadCounts BEFORE needsEvictedReseed and schedule reseed
                // so a concurrent/imminent eviction can NEVER be missed!
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 20, 20, false),
                        "markLoadedDim while UnloadTask is pending MUST NOT take fast-path false skip");
                assertEquals(List.of(new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 20, 20)),
                        pipeline.pollDirtyBatch(16, null),
                        "markLoadedDim MUST enqueue (20,20) dirty to prevent losing an imminent eviction");

                // Even if 1,024 subsequent unloads now evict (20,20), reseed marker is ALSO recorded!
                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 4000 + i, 0, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 20, 20));
                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void tier2PerSlotIsolationAndPreEvictionInFlightCommitAbsorption(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            for (int cx : new int[]{65536, 65537}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, 0,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, 0, -4, 19, true), 3)).writtenOrChanged());
            }
            assertTrue(store.putDelta(DIM_OVERWORLD, 30, 16,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(30, 16, -4, 19, true), 3)).writtenOrChanged());

            var pauseA = new java.util.concurrent.CountDownLatch(1);
            var aReachedSubmit = new java.util.concurrent.CountDownLatch(1);
            var aSubmitted = new java.util.concurrent.CountDownLatch(1);
            var pause30 = new java.util.concurrent.CountDownLatch(1);
            var c30ReachedSubmit = new java.util.concurrent.CountDownLatch(1);
            var c30Submitted = new java.util.concurrent.CountDownLatch(1);
            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);

            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                if (key.chunkX() == 65536 && key.chunkZ() == 0) {
                    aReachedSubmit.countDown();
                    pauseA.await(5, TimeUnit.SECONDS);
                    boolean ok = (boolean) inv.callRealMethod();
                    aSubmitted.countDown();
                    return ok;
                } else if (key.chunkX() == 30 && key.chunkZ() == 16) {
                    c30ReachedSubmit.countDown();
                    pause30.await(5, TimeUnit.SECONDS);
                    boolean ok = (boolean) inv.callRealMethod();
                    c30Submitted.countDown();
                    return ok;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            BlockState[] stoneBlocks = new BlockState[4096];
            Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
            stoneBlocks[0] = Blocks.STONE.defaultBlockState();
            var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // === Part A: Tier-2 per-slot isolation (sibling B's higher seq & 600 orders NEVER disturb sibling A) ===
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, 1L);
                }

                long seqAEvicted = pub.nextCaptureSeq();
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0, seqAEvicted);
                long seqAReseed = pub.nextCaptureSeq();
                assertTrue(seqAReseed > seqAEvicted);

                // Register A's qualifying commitOrder (captured BEFORE sibling B's higher eviction!) and pause before disk write
                var keyA = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 65536, 0);
                var snapA = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 65536, 0, -4, 19, true, stoneSec, seqAReseed);
                assertTrue(pub.scheduleLivePackAsync(keyA, snapA, true, true));
                assertTrue(aReachedSubmit.await(5, TimeUnit.SECONDS));

                // Now evict sibling B (65537, 0) in the SAME Tier-2 region (4096,0) at a MUCH higher captureSeq (> seqAReseed),
                // and flood 600 qualifying commit orders on sibling B (far exceeding the old shared 512 region FIFO)!
                long seqBEvicted = pub.nextCaptureSeq();
                assertTrue(seqBEvicted > seqAReseed);
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 65537, 0, seqBEvicted);
                assertEquals(seqAEvicted, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 65536, 0),
                        "Sibling B's higher eviction seq MUST NOT raise sibling A's per-slot threshold!");
                assertEquals(seqBEvicted, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, 65537, 0));

                for (int i = 0; i < 600; i++) {
                    // Simulate 600 stale commits on sibling B (captureSeq < seqBEvicted): never clears B and never affects A!
                    pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 65537, 0, 100_000L + i, seqBEvicted - 1L);
                }

                // Release A's paused commit (seqAReseed < seqBEvicted): MUST still clear A's Tier-2 bit!
                pauseA.countDown();
                assertTrue(aSubmitted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0),
                        "A's qualifying commit (seqAReseed=" + seqAReseed + ") MUST clear A's Tier-2 bit despite sibling B having higher seq (" + seqBEvicted + ") and 600 registered orders!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 65536, 0, false));
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65537, 0),
                        "Sibling B MUST remain pending reseed!");

                // === Part B: Pre-eviction in-flight live commit absorption ===
                // Hold unloadAsyncExecutor busy on (99,99), enqueue older UnloadTask for (30,16) (NOT evicted yet).
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                long olderUnloadSeq30 = pub.nextCaptureSeq();
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 30, 16, -4, 19, true, List.of(), olderUnloadSeq30));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 30, 16));

                // Register NEWER live capture for (30, 16) BEFORE the older UnloadTask is evicted, pause before disk write!
                var key30 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 30, 16);
                long newerLiveSeq30 = pub.nextCaptureSeq();
                assertTrue(newerLiveSeq30 > olderUnloadSeq30);
                var newerSnap30 = new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 30, 16, -4, 19, true, stoneSec, newerLiveSeq30);
                assertTrue(pub.scheduleLivePackAsync(key30, newerSnap30, true, true));
                assertTrue(c30ReachedSubmit.await(5, TimeUnit.SECONDS));

                // NOW evict the older UnloadTask for (30, 16) -> must absorb newerSnap30's in-flight commitOrder!
                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 5000 + i, 16, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 30, 16),
                        "Evicted older UnloadTask for (30,16) MUST record reseed marker");

                // Release newerSnap30 so it finishes true disk commit -> absorbed order MUST clear the reseed marker!
                pause30.countDown();
                assertTrue(c30Submitted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 30, 16),
                        "Pre-eviction registered newer live commit MUST be absorbed and clear reseed marker upon true disk commit!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 30, 16, false),
                        "(30,16) MUST immediately resume zero-rewrite pass-through after absorbed commit lands");

                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void tier3OverflowRecoversZeroRewritePassThroughAfterQualifyingDiskCommitAndReTriggersOnReEviction(
            @TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            for (int cx : new int[]{-16, -17}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, -16,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, -16, -4, 19, true), 3)).writtenOrChanged());
            }

            var submittedCount = new java.util.concurrent.atomic.AtomicInteger();
            var latchStale = new java.util.concurrent.CountDownLatch(1);
            var latchFresh1 = new java.util.concurrent.CountDownLatch(1);
            var latchFresh2 = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                boolean ok = (boolean) inv.callRealMethod();
                if (ok) {
                    int n = submittedCount.incrementAndGet();
                    if (n == 1) latchStale.countDown();
                    else if (n == 2) latchFresh1.countDown();
                    else if (n == 3) latchFresh2.countDown();
                }
                return ok;
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            BlockState[] stoneBlocks = new BlockState[4096];
            Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
            stoneBlocks[0] = Blocks.STONE.defaultBlockState();
            var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Exhaust Tier 1 (65,536) and Tier 2 (4,096 distinct regions)
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, 1L);
                }
                for (int r = 0; r < PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS; r++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, r * 16, 16, 2L);
                }
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES, pub.evictedTier1SizeForTest());
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS, pub.evictedTier2RegionCountForTest());
                assertEquals(0, pub.evictedTier3DimCountForTest());

                // 2. Overflow (-16, -16) into Tier 3
                long staleSeq = pub.nextCaptureSeq();
                long evictedSeq1 = pub.nextCaptureSeq();
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16, evictedSeq1);
                assertEquals(1, pub.evictedTier3DimCountForTest());
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16));
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, -16, -16, false));

                var keyTarget = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, -16, -16);

                // 3. Stale commit (< evictedSeq1) MUST NOT satisfy Tier 3!
                assertTrue(pub.scheduleLivePackAsync(keyTarget, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, -16, -16, -4, 19, true, stoneSec, staleSeq), true, true));
                assertTrue(latchStale.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16),
                        "Stale commit MUST NOT mark Tier-3 column as satisfied");

                // 4. Qualifying true disk commit (>= evictedSeq1) MUST recover zero-rewrite pass-through for (-16,-16)!
                long freshSeq1 = pub.nextCaptureSeq();
                assertTrue(freshSeq1 >= evictedSeq1);
                assertTrue(pub.scheduleLivePackAsync(keyTarget, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, -16, -16, -4, 19, true, stoneSec, freshSeq1), true, true));
                assertTrue(latchFresh1.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16),
                        "Qualifying disk commit MUST add (-16,-16) to Tier-3 satisfiedPackedCoords");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, -16, -16, false),
                        "Satisfied Tier-3 column MUST immediately recover markLoadedDim == false zero-rewrite pass-through!");
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -17, -16),
                        "Unsatisfied column (-17,-16) in Tier-3 dimension MUST still require reseed");

                // 5. Re-evicting (-16,-16) into Tier 3 MUST remove it from satisfiedPackedCoords and re-trigger reseed!
                long evictedSeq2 = pub.nextCaptureSeq();
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16, evictedSeq2);
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16),
                        "Re-evicted column in Tier-3 dimension MUST re-trigger forced reseed");
                assertTrue(pub.markLoadedDim(DIM_OVERWORLD, -16, -16, false));

                // 6. Second qualifying disk commit (>= evictedSeq2) recovers zero-rewrite pass-through again!
                long freshSeq2 = pub.nextCaptureSeq();
                assertTrue(pub.scheduleLivePackAsync(keyTarget, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, -16, -16, -4, 19, true, stoneSec, freshSeq2), true, true));
                assertTrue(latchFresh2.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -16, -16));
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, -16, -16, false));
            }
        }
    }

    @Test
    void markLoadedDimNeverShortCircuitsPendingUnloadUnderConcurrentChmChurn(@TempDir Path storeDir) throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            assertTrue(store.putDelta(DIM_OVERWORLD, 40, 40,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(40, 40, -4, 19, true), 3)).writtenOrChanged());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var fPending = PaperYBandPublisher.class.getDeclaredField("pendingUnloadCounts");
                fPending.setAccessible(true);
                @SuppressWarnings("unchecked")
                var pendingMap = (java.util.concurrent.ConcurrentHashMap<V22PublishPipeline.ColumnKey, Integer>) fPending.get(pub);

                var targetKey = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 40, 40);
                pendingMap.put(targetKey, 1);

                // Churn ConcurrentHashMap CounterCells concurrently on 4 threads while targetKey NEVER leaves pendingMap!
                var stop = new java.util.concurrent.atomic.AtomicBoolean(false);
                List<Thread> churners = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    int tid = t;
                    Thread th = new Thread(() -> {
                        int n = 0;
                        while (!stop.get()) {
                            var k = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 10_000 + tid * 1024 + (n & 1023), 40);
                            pendingMap.put(k, 1);
                            pendingMap.remove(k);
                            n++;
                        }
                    });
                    th.start();
                    churners.add(th);
                }

                try {
                    for (int i = 0; i < 2000; i++) {
                        assertTrue(pub.markLoadedDim(DIM_OVERWORLD, 40, 40, false),
                                "markLoadedDim MUST NEVER skip a column present in pendingUnloadCounts (iter=" + i + ")");
                        if ((i & 31) == 31) {
                            pipeline.pollDirtyBatch(64, null);
                        }
                    }
                } finally {
                    stop.set(true);
                    for (Thread th : churners) {
                        th.join(5_000L);
                    }
                }
            }
        }
    }

    @Test
    void unloadCommitTrackerThreeInterleavingsAllClearOrSkipEvictedMarkerAccurately(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            for (int cx : new int[]{50, 51, 52}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, 50,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, 50, -4, 19, true), 3)).writtenOrChanged());
            }

            var blockerStarted = new java.util.concurrent.CountDownLatch(1);
            var releaseBlocker = new java.util.concurrent.CountDownLatch(1);
            var c50Submitted = new java.util.concurrent.CountDownLatch(1);
            var c52Reached = new java.util.concurrent.CountDownLatch(1);
            var c52Release = new java.util.concurrent.CountDownLatch(1);
            var c52Submitted = new java.util.concurrent.CountDownLatch(1);

            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == 99 && key.chunkZ() == 99) {
                    return false;
                }
                if (key.chunkX() == 50 && key.chunkZ() == 50) {
                    boolean ok = (boolean) inv.callRealMethod();
                    c50Submitted.countDown();
                    return ok;
                }
                if (key.chunkX() == 52 && key.chunkZ() == 50) {
                    c52Reached.countDown();
                    c52Release.await(5, TimeUnit.SECONDS);
                    boolean ok = (boolean) inv.callRealMethod();
                    c52Submitted.countDown();
                    return ok;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());
            doAnswer(inv -> {
                V22Codec.ColumnPayload col = inv.getArgument(2);
                if (col.chunkX() == 99 && col.chunkZ() == 99) {
                    blockerStarted.countDown();
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).encodeAndCommitDirectWithOrder(anyLong(), anyString(), any(), anyLong(), anyLong());

            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            BlockState[] stoneBlocks = new BlockState[4096];
            Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
            stoneBlocks[0] = Blocks.STONE.defaultBlockState();
            var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // Hold unloadAsyncExecutor worker on (99,99)
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 99, 99, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

                // === Interleaving 1: Commit-before-evict (newer snapshot commits on disk BEFORE older UnloadTask is evicted) ===
                long seq50Old = pub.nextCaptureSeq();
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 50, 50, -4, 19, true, List.of(), seq50Old));

                var key50 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 50, 50);
                long seq50New = pub.nextCaptureSeq();
                assertTrue(pub.scheduleLivePackAsync(key50, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 50, 50, -4, 19, true, stoneSec, seq50New), true, true));
                assertTrue(c50Submitted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));

                // Now push 1,024 unloads to evict older (50,50): MUST see maxCommittedCaptureSeq >= seq50Old and skip marking!
                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 6000 + i, 50, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 50, 50),
                        "When newer snapshot already committed on disk before older unload eviction, reseed marker MUST be skipped!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 50, 50, false));

                // === Interleaving 2: Exact concurrent race between recordEvictedPendingReseed and onColumnCommittedToDisk ===
                var fPending = PaperYBandPublisher.class.getDeclaredField("pendingUnloadCounts");
                fPending.setAccessible(true);
                @SuppressWarnings("unchecked")
                var pendingMap = (java.util.concurrent.ConcurrentHashMap<V22PublishPipeline.ColumnKey, Integer>) fPending.get(pub);
                var fTrackers = PaperYBandPublisher.class.getDeclaredField("unloadCommitTrackers");
                fTrackers.setAccessible(true);
                @SuppressWarnings("unchecked")
                var trackerMap = (java.util.concurrent.ConcurrentHashMap<V22PublishPipeline.ColumnKey, java.util.concurrent.atomic.AtomicLong>) fTrackers.get(pub);
                var key51 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 51, 50);

                for (int iter = 0; iter < 200; iter++) {
                    pendingMap.put(key51, 1);
                    trackerMap.put(key51, new java.util.concurrent.atomic.AtomicLong(0L));
                    long evictSeq = 1000L + iter * 10L;
                    long newerSeq = evictSeq + 5L;
                    long order = 500_000L + iter;

                    var barrier = new java.util.concurrent.CyclicBarrier(2);
                    Thread tEvict = new Thread(() -> {
                        try {
                            barrier.await();
                            pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 51, 50, evictSeq);
                        } catch (Exception ignored) {}
                    });
                    Thread tCommit = new Thread(() -> {
                        try {
                            barrier.await();
                            pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 51, 50, order, newerSeq);
                        } catch (Exception ignored) {}
                    });
                    tEvict.start();
                    tCommit.start();
                    tEvict.join(5_000L);
                    tCommit.join(5_000L);

                    assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 51, 50),
                            "Concurrent evict + qualifying disk commit MUST NEVER leak a stale reseed marker (iter=" + iter + ")");
                    pendingMap.remove(key51);
                    trackerMap.remove(key51);
                }

                // === Interleaving 3: Evict-before-commit (registered before eviction, commits after eviction) ===
                long seq52Old = pub.nextCaptureSeq();
                pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 52, 50, -4, 19, true, List.of(), seq52Old));
                var key52 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 52, 50);
                long seq52New = pub.nextCaptureSeq();
                assertTrue(pub.scheduleLivePackAsync(key52, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, 52, 50, -4, 19, true, stoneSec, seq52New), true, true));
                assertTrue(c52Reached.await(5, TimeUnit.SECONDS));

                for (int i = 0; i < 1024; i++) {
                    pub.enqueueUnloadAsync(new PaperYBandPublisher.CapturedColumn(
                            policy, DIM_OVERWORLD, 8000 + i, 50, -4, 19, true, List.of(), pub.nextCaptureSeq()));
                }
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 52, 50));

                c52Release.countDown();
                assertTrue(c52Submitted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 52, 50),
                        "Evict-before-commit MUST clear reseed marker once newer snapshot lands on disk");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 52, 50, false));

                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void tier3PerCoordMinSeqPreventsSiblingEvictionFromCancelingRegisteredQualifyingCommit(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            for (int cx : new int[]{-20, -21}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, -20,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, -20, -4, 19, true), 3)).writtenOrChanged());
            }

            var aReached = new java.util.concurrent.CountDownLatch(1);
            var aRelease = new java.util.concurrent.CountDownLatch(1);
            var aSubmitted = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == -20 && key.chunkZ() == -20) {
                    aReached.countDown();
                    aRelease.await(5, TimeUnit.SECONDS);
                    boolean ok = (boolean) inv.callRealMethod();
                    aSubmitted.countDown();
                    return ok;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            BlockState[] stoneBlocks = new BlockState[4096];
            Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
            stoneBlocks[0] = Blocks.STONE.defaultBlockState();
            var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Exhaust Tier 1 (65,536) and Tier 2 (4,096 distinct regions)
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, 1L);
                }
                for (int r = 0; r < PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS; r++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, r * 16, 16, 2L);
                }

                // 2. Column A (-20, -20) overflows into Tier 3 at seq=10, then registers qualifying reseed at seq=11
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -20, -20, 10L);
                assertEquals(1, pub.evictedTier3DimCountForTest());
                assertEquals(10L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, -20, -20));

                var keyA = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, -20, -20);
                assertTrue(pub.scheduleLivePackAsync(keyA, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, -20, -20, -4, 19, true, stoneSec, 11L), true, true));
                assertTrue(aReached.await(5, TimeUnit.SECONDS));

                // 3. Column B (-21, -20) in SAME dimension overflows into Tier 3 at higher seq=12!
                //    MUST NOT raise Column A's per-coordinate threshold or delete Column A's seq=11 order!
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -21, -20, 12L);
                assertEquals(10L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, -20, -20),
                        "Column B's Tier-3 eviction (seq=12) MUST NOT raise Column A's per-coord minRequiredSeq (10)!");
                assertEquals(12L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, -21, -20));

                // 4. Release Column A's seq=11 commit to disk -> MUST satisfy Column A & restore zero-rewrite pass-through!
                aRelease.countDown();
                assertTrue(aSubmitted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -20, -20),
                        "Column A's seq=11 disk commit MUST satisfy Column A despite Column B's seq=12 Tier-3 eviction!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, -20, -20, false),
                        "Column A MUST immediately recover markLoadedDim == false zero-rewrite pass-through!");
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -21, -20),
                        "Column B MUST still require reseed!");
            }
        }
    }

    @Test
    void unloadCommitTrackerRetains64InFlightOrdersSoEarliestDiskCommitStillSkipsStaleEviction(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            assertTrue(store.putDelta(DIM_OVERWORLD, 60, 60,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(60, 60, -4, 19, true), 3)).writtenOrChanged());

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                var fPending = PaperYBandPublisher.class.getDeclaredField("pendingUnloadCounts");
                fPending.setAccessible(true);
                @SuppressWarnings("unchecked")
                var pendingMap = (java.util.concurrent.ConcurrentHashMap<V22PublishPipeline.ColumnKey, Integer>) fPending.get(pub);
                var fTrackers = PaperYBandPublisher.class.getDeclaredField("unloadCommitTrackers");
                fTrackers.setAccessible(true);
                @SuppressWarnings("unchecked")
                var trackerMap = (java.util.concurrent.ConcurrentHashMap<V22PublishPipeline.ColumnKey, java.util.concurrent.atomic.AtomicLong>) fTrackers.get(pub);

                var key60 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 60, 60);
                pendingMap.put(key60, 1);
                trackerMap.put(key60, new java.util.concurrent.atomic.AtomicLong(0L));

                // Even after 1,100+ live submissions, the earliest qualifying commit landing on disk advances
                // maxCommittedCaptureSeq with zero bounded order maps!
                pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 60, 60, 1001L, 200L);

                // Older unload (seq=100L <= 200L) is then evicted -> MUST skip marking stale reseed!
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 60, 60, 100L);
                pendingMap.remove(key60);
                trackerMap.remove(key60);

                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 60, 60),
                        "Earliest qualifying disk commit MUST advance maxCommittedCaptureSeq and prevent stale eviction marker!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 60, 60, false),
                        "Column satisfied by earliest qualifying disk commit MUST remain zero-rewrite pass-through");
            }
        }
    }

    @Test
    void tier3CoordOverflowRaisingFloorPreservesSiblingExactThresholdAndRegisteredOrder(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            assertTrue(store.putDelta(DIM_OVERWORLD, -30, -30,
                    V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(-30, -30, -4, 19, true), 3)).writtenOrChanged());

            var aReached = new java.util.concurrent.CountDownLatch(1);
            var aRelease = new java.util.concurrent.CountDownLatch(1);
            var aSubmitted = new java.util.concurrent.CountDownLatch(1);
            var pipelineSpy = spy(pipeline);
            doAnswer(inv -> {
                V22PublishPipeline.ColumnKey key = inv.getArgument(1);
                if (key.chunkX() == -30 && key.chunkZ() == -30) {
                    aReached.countDown();
                    aRelease.await(5, TimeUnit.SECONDS);
                    boolean ok = (boolean) inv.callRealMethod();
                    aSubmitted.countDown();
                    return ok;
                }
                return inv.callRealMethod();
            }).when(pipelineSpy).submitCapturedColumn(anyLong(), any(), any(), anyLong(), anyLong());

            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            BlockState[] stoneBlocks = new BlockState[4096];
            Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
            stoneBlocks[0] = Blocks.STONE.defaultBlockState();
            var stoneSec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipelineSpy, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Exhaust Tier 1 (65,536) and Tier 2 (4,096 distinct regions)
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, 1L);
                }
                for (int r = 0; r < PaperYBandPublisher.MAX_EVICTED_RESEED_REGIONS; r++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, r * 16, 16, 2L);
                }

                // 2. Insert oldest high-threshold Tier-3 entry (-1000,-1000 -> 500_000L) FIRST,
                //    then sibling Column A (-30,-30 -> 10L) and register A's qualifying commit at seq=11L!
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -1000, -1000, 500_000L);
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -30, -30, 10L);

                var keyA = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, -30, -30);
                assertTrue(pub.scheduleLivePackAsync(keyA, new PaperYBandPublisher.CapturedColumn(
                        policy, DIM_OVERWORLD, -30, -30, -4, 19, true, stoneSec, 11L), true, true));
                assertTrue(aReached.await(5, TimeUnit.SECONDS));

                // 3. Fill remaining 65,534 slots of Tier-3 coordMinRequiredSeq (total 65,536) + 1 more to evict (-1000,-1000)
                //    and raise overflowFloorMinSeq to 500_000L!
                for (int i = 0; i < 65_534; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -2000 - i, -2000, 20L);
                }
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, -99_999, -99_999, 25L);

                // Evicted (-1000,-1000) now inherits overflowFloorMinSeq=500_000L,
                // while sibling Column A (-30,-30) MUST KEEP its exact threshold 10L (NOT overridden by 500_000L)!
                assertEquals(500_000L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, -1000, -1000));
                assertEquals(10L, pub.evictedMinCaptureSeqForTest(DIM_OVERWORLD, -30, -30),
                        "Raising overflowFloorMinSeq MUST NOT override exact coordMinRequiredSeq of sibling Column A!");

                // 4. Release Column A's seq=11L commit -> MUST NOT have been pruned and MUST restore zero-rewrite pass-through!
                aRelease.countDown();
                assertTrue(aSubmitted.await(5, TimeUnit.SECONDS));
                assertTrue(pipeline.awaitIdle(5_000L));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, -30, -30),
                        "Sibling Column A's registered seq=11L order MUST survive overflowFloorMinSeq=500_000L and satisfy A on disk commit!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, -30, -30, false),
                        "Column A MUST immediately recover zero-rewrite pass-through after disk commit!");
            }
        }
    }

    @Test
    void tier1AndTier2ClearAfter1100ConsecutiveStagedSubmissionsWithZeroOrderCap(@TempDir Path storeDir)
            throws Exception {
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        var id = new CdnIdentity("mctg", "paper", "world", 1L, "abcdef0123456789");

        try (var store = new V22RegionStore(storeDir, 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var tunnel = mock(SubServerTunnelService.class);
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), Map.of());

            // Pre-publish Tier-1 target (0, 0) and Tier-2 target (65536, 0)
            for (int cx : new int[]{0, 65536}) {
                assertTrue(store.putDelta(DIM_OVERWORLD, cx, 0,
                        V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(cx, 0, -4, 19, true), 3)).writtenOrChanged());
            }

            try (var pub = new PaperYBandPublisher(
                    null, cfg, store, pipeline, tunnel, Set.of(), () -> policy, () -> {})) {
                // 1. Fill Tier 1 (0..65535, 0) and spill (65536, 0) into Tier 2 with unloadCommitTrackers empty
                for (int i = 0; i < PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES; i++) {
                    pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, i, 0, 10L);
                }
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0, 10L);
                assertEquals(PaperYBandPublisher.MAX_EVICTED_RESEED_ENTRIES, pub.evictedTier1SizeForTest());
                assertEquals(1, pub.evictedTier2RegionCountForTest());
                assertEquals(0, pub.pendingUnloadCountEntriesForTest());

                // 2. Submit 1,100 consecutive live snapshots (> old 1,024 cap!) for Tier-1 (0, 0) AND Tier-2 (65536, 0)
                //    through the REAL V22PublishPipeline carrying sourceSeq end-to-end!
                var keyT1 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 0, 0);
                var keyT2 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 65536, 0);
                var airPayloadT1 = V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true);
                var airPayloadT2 = V22Codec.ColumnPayload.allAir(65536, 0, -4, 19, true);

                // First verify stale sourceSeq (9L < 10L) never clears even after 1,100 commits
                pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 0, 0, 1L, 9L);
                pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 65536, 0, 2L, 9L);
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 0, 0));
                assertTrue(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0));

                // Now push 1,100 consecutive submissions through V22PublishPipeline (overwriting stagedCaptures repeatedly)
                // with sourceSeq = 20L .. 1119L; wait for real disk commit -> BOTH Tier 1 & Tier 2 clear cleanly!
                for (int i = 0; i < 1100; i++) {
                    long ord1 = pipeline.reserveLiveCommitOrder(keyT1);
                    pipeline.submitCapturedColumn(store.currentEpoch(), keyT1, airPayloadT1, ord1, 20L + i);
                    long ord2 = pipeline.reserveLiveCommitOrder(keyT2);
                    pipeline.submitCapturedColumn(store.currentEpoch(), keyT2, airPayloadT2, ord2, 20L + i);
                }
                assertTrue(pipeline.awaitIdle(10_000L));

                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 0, 0),
                        "Tier-1 column MUST clear cleanly via sourceSeq after 1,100 consecutive staged overwrites!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 0, 0, false),
                        "Cleared Tier-1 column MUST resume zero-rewrite pass-through");

                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0),
                        "Tier-2 slot MUST clear cleanly via sourceSeq after 1,100 consecutive staged overwrites!");
                assertFalse(pub.markLoadedDim(DIM_OVERWORLD, 65536, 0, false),
                        "Cleared Tier-2 column MUST resume zero-rewrite pass-through");
                assertEquals(0, pub.evictedTier2RegionCountForTest());

                // 3. Also explicitly verify delayed 1st order (order=1, sourceSeq=20L) arriving AFTER 1,100 higher
                //    order numbers still clears newly re-evicted Tier 1 & Tier 2 markers with zero order map!
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 0, 0, 15L);
                pub.recordEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0, 15L);
                pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 0, 0, 1L, 20L);
                pub.onColumnCommittedToDiskForTest(DIM_OVERWORLD, 65536, 0, 1L, 20L);
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 0, 0));
                assertFalse(pub.isEvictedPendingReseedForTest(DIM_OVERWORLD, 65536, 0));
                assertEquals(0, pub.evictedTier2RegionCountForTest());
            }
        }
    }

    @Test
    void auditServerFixesOpFallbackDualEngineExclusionReconnectDedupRespawnAndAsyncPackDrain(
            @TempDir Path storeDir) throws Exception {
        // 1. S-P0-5: PaperMctgConfig.cdnFallbackAllowOps + per-player effectiveCdnRequired + dual-engine exclusion
        var cfg = new PaperMctgConfig();
        cfg.enabled = true;
        cfg.cdnRequired = true;
        cfg.cdnFallbackAllowOps = true;
        PaperMctgConfig parsedCfg = PaperMctgConfig.fromYaml(cfg.toYaml());
        assertTrue(parsedCfg.cdnFallbackAllowOps, "cdn_fallback_allow_ops MUST round-trip through YAML");

        Player regularPlayer = mock(Player.class);
        UUID regularUuid = UUID.randomUUID();
        when(regularPlayer.getUniqueId()).thenReturn(regularUuid);
        when(regularPlayer.getName()).thenReturn("RegularSteve");
        when(regularPlayer.isOp()).thenReturn(false);

        Player opPlayer = mock(Player.class);
        UUID opUuid = UUID.randomUUID();
        when(opPlayer.getUniqueId()).thenReturn(opUuid);
        when(opPlayer.getName()).thenReturn("AdminAlex");
        when(opPlayer.isOp()).thenReturn(true);

        assertFalse(MctgPaperModule.isFallbackExempt(parsedCfg, regularPlayer));
        assertTrue(MctgPaperModule.isFallbackExempt(parsedCfg, opPlayer));
        assertTrue(PaperPlayerSyncManager.computeEffectiveCdnRequired(parsedCfg, true, regularPlayer),
                "Regular player MUST receive effectiveCdnRequired=true in SyncBootstrap");
        assertFalse(PaperPlayerSyncManager.computeEffectiveCdnRequired(parsedCfg, true, opPlayer),
                "OP player with cdn_fallback_allow_ops=true MUST receive effectiveCdnRequired=false in SyncBootstrap");

        try {
            dev.vox.lss.paper.PaperRequestProcessingService.configureMctgCdnBypass(true);
            assertTrue(dev.vox.lss.paper.PaperRequestProcessingService.isMctgLegacyStoreBypassed());
        } finally {
            dev.vox.lss.paper.PaperRequestProcessingService.resetMctgCdnBypass();
        }
        assertFalse(dev.vox.lss.paper.PaperRequestProcessingService.isMctgLegacyStoreBypassed());

        // 2. S-P1-2: Same-identity tunnel reconnect preserves sentBaseRegions; stationary scan & PlayerRespawnEvent align view
        var id1 = new CdnIdentity("mctg", "paper-audit", "world-audit", 1L, "policy0001");
        var idSnapRef = new java.util.concurrent.atomic.AtomicReference<>(
                new MctgPaperModule.IdentitySnapshot(id1, 1L));
        var tunMock = mock(SubServerTunnelService.class);
        when(tunMock.effectiveCdnBaseUrl()).thenReturn("https://cdn.example.com");
        when(tunMock.effectiveCdnRequired()).thenReturn(true);

        var views = new java.util.concurrent.ConcurrentHashMap<UUID, MctgPaperModule.PlayerViewState>();
        try (var store = new V22RegionStore(storeDir.resolve("sync-store"), 600L)) {
            var syncMgr = new PaperPlayerSyncManager(
                    null, views, () -> parsedCfg, () -> store, () -> tunMock, () -> null, idSnapRef::get, p -> true);

            var view = new MctgPaperModule.PlayerViewState(DIM_OVERWORLD, 0, 0, 128, 0, 0);
            view.sentBaseRegions.add(0x00000001_00000002L);
            views.put(regularUuid, view);

            // First SyncBootstrap send populates lastSentBootstraps & resets pre-bootstrap state once
            syncMgr.sendSyncBootstrapToPlayer(regularPlayer, false);
            view.sentBaseRegions.add(0x00000003_00000004L);

            // Transient WS tunnel reconnect with identical (id1, gen=1, url, streams, cdnReq) -> MUST NOT clear sentBaseRegions!
            syncMgr.sendSyncBootstrapToPlayer(regularPlayer, false);
            assertEquals(1, view.sentBaseRegions.size(),
                    "Same-identity tunnel reconnect MUST preserve sentBaseRegions and avoid bootstrap storm");

            // Generation bump (gen 1 -> 2) -> MUST clear sentBaseRegions and update state!
            idSnapRef.set(new MctgPaperModule.IdentitySnapshot(id1, 2L));
            syncMgr.sendSyncBootstrapToPlayer(regularPlayer, false);
            assertTrue(view.sentBaseRegions.isEmpty(),
                    "Identity/switchGeneration change MUST reset sentBaseRegions for clean re-bootstrap");

            // Stationary incremental baseline cadence fires every 2nd periodic refresh (~40 ticks)
            assertFalse(view.shouldRunStationaryBaselineScan());
            assertTrue(view.shouldRunStationaryBaselineScan());

            // PlayerRespawnEvent: same-world respawn clears sentBaseRegions & aligns new coordinates; cross-world removes stale view
            org.bukkit.World overworldBukkit = mock(org.bukkit.World.class);
            when(overworldBukkit.getKey()).thenReturn(org.bukkit.NamespacedKey.minecraft("overworld"));
            org.bukkit.Location bedLoc = new org.bukkit.Location(overworldBukkit, 320.0, 65.0, -160.0); // chunk (20, -10)
            view.sentBaseRegions.add(99L);
            syncMgr.onPlayerRespawn(regularPlayer, bedLoc);
            assertTrue(view.sentBaseRegions.isEmpty(), "Same-world respawn MUST clear sentBaseRegions");
            assertEquals(20, view.chunkX());
            assertEquals(-10, view.chunkZ());

            org.bukkit.World netherBukkit = mock(org.bukkit.World.class);
            when(netherBukkit.getKey()).thenReturn(org.bukkit.NamespacedKey.minecraft("the_nether"));
            org.bukkit.Location respawnAnchorLoc = new org.bukkit.Location(netherBukkit, 16.0, 70.0, 16.0);
            syncMgr.onPlayerRespawn(regularPlayer, respawnAnchorLoc);
            assertFalse(views.containsKey(regularUuid),
                    "Cross-world respawn MUST purge stale dimension PlayerViewState until new world's ClientViewSync");
        }

        // 3. S-P0-2 & S-P1-5: Off-thread lazy section expansion on livePackExecutor + graceful close() drain
        try (var store = new V22RegionStore(storeDir.resolve("drain-store"), 600L);
             var pipeline = new V22PublishPipeline(store, new V22BaseCompactor(store, 64, 3), 3, 0, 1, "")) {
            var policy = new MctgSubServerConfig.PublishedPolicySnapshot(id1, store.currentEpoch(), Map.of());
            var pub = new PaperYBandPublisher(null, parsedCfg, store, pipeline, tunMock, Set.of(), () -> policy, () -> {});

            String[] biomes = new String[64];
            Arrays.fill(biomes, "minecraft:plains");
            BlockState[] stoneBlocks = new BlockState[4096];
            Arrays.fill(stoneBlocks, Blocks.AIR.defaultBlockState());
            stoneBlocks[0] = Blocks.STONE.defaultBlockState();
            var sec = List.of(new PaperYBandPublisher.DetachedSection(0, stoneBlocks, biomes, null, null));

            var packThreadName = new java.util.concurrent.atomic.AtomicReference<String>();
            var task0Started = new java.util.concurrent.CountDownLatch(1);
            var releaseTask0 = new java.util.concurrent.CountDownLatch(1);

            var key0 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 0, 0);
            var key1 = new V22PublishPipeline.ColumnKey(DIM_OVERWORLD, 1, 0);

            assertTrue(pub.scheduleLivePackAsync(key0, new PaperYBandPublisher.CapturedColumn(
                    policy, DIM_OVERWORLD, 0, 0, -4, 19, true, null, 1L, () -> {
                        packThreadName.set(Thread.currentThread().getName());
                        task0Started.countDown();
                        try {
                            releaseTask0.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                        return sec;
                    }), true, false));
            assertTrue(task0Started.await(3, TimeUnit.SECONDS));
            assertTrue(packThreadName.get().contains("live-pack"),
                    "Lazy section expansion MUST execute on background livePackExecutor, never on gameplay/region thread");

            assertTrue(pub.scheduleLivePackAsync(key1, new PaperYBandPublisher.CapturedColumn(
                    policy, DIM_OVERWORLD, 1, 0, -4, 19, true, null, 2L, () -> sec), true, false));

            Thread closer = new Thread(pub::close, "test-paper-pub-closer");
            closer.start();
            Thread.sleep(60);
            releaseTask0.countDown();
            closer.join(5_000L);
            assertFalse(closer.isAlive(), "PaperYBandPublisher.close() MUST complete bounded graceful drain");

            assertTrue(pipeline.awaitIdle(3_000L));
            var snap = store.snapshotRegion(DIM_OVERWORLD, 0, 0);
            assertNotNull(snap);
            assertEquals(2, snap.deltaIndices().length,
                    "Both in-flight (0,0) and queued (1,0) live pack tasks MUST survive close() drain");
        }

        // 4. S-P1-1: PaperFarPlayerRichBroadcaster O(N) pre-encoded slice assembly
        var actions = new dev.vox.lss.common.farplayers.FarPlayerRichWire.ActionVisualState(
                (byte) 0, true, false, false, false, true, false, false, false, 0x7F, false, false, 0, 0, false);
        var slots = new dev.vox.lss.common.farplayers.FarPlayerRichWire.PortableItemAppearance[
                dev.vox.lss.common.farplayers.FarPlayerRichWire.EQUIPMENT_SLOTS];
        Arrays.fill(slots, dev.vox.lss.common.farplayers.FarPlayerRichWire.PortableItemAppearance.EMPTY);
        var eq = new dev.vox.lss.common.farplayers.FarPlayerRichWire.EquipmentPayload(
                dev.vox.lss.common.farplayers.FarPlayerRichWire.EquipmentProfile.PAPER_PORTABLE, 1, null, slots);
        List<byte[]> slices = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            var entry = new dev.vox.lss.common.farplayers.FarPlayerRichWire.RichPlayerEntry(
                    UUID.randomUUID(), "PaperP" + i, i * 16.0, 64.0, 0.0, 0f, 0f, 0f, 0f,
                    actions, eq, 0, null, List.of());
            byte[] single = dev.vox.lss.common.farplayers.FarPlayerRichWire.encode(
                    new dev.vox.lss.common.farplayers.FarPlayerRichWire.RichBatchFrame(0, 0L, 0, 1, List.of(entry)));
            slices.add(Arrays.copyOfRange(single, 13, single.length));
        }
        List<byte[]> frames = PaperFarPlayerRichBroadcaster.assemblePreEncodedFrames(
                7, 999L, slices, dev.vox.lss.common.farplayers.FarPlayerRichWire.MAX_FRAME_BYTES);
        assertEquals(1, frames.size());
        var decoded = dev.vox.lss.common.farplayers.FarPlayerRichWire.decode(frames.getFirst());
        assertEquals(7, decoded.rosterEpoch());
        assertEquals(999L, decoded.serverTick());
        assertEquals(3, decoded.entries().size());
    }
}
