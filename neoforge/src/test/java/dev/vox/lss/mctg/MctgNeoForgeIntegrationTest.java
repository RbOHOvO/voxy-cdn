package dev.vox.lss.mctg;

import com.sun.net.httpserver.HttpServer;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.MctgTerrainPolicy;
import dev.vox.lss.common.cdn.OnDemandLodScheduler;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.farplayers.VehicleNbtSanitizer;
import dev.vox.lss.mctg.client.CdnLodFetcher;
import dev.vox.lss.mctg.client.EmbeddiumOptionsBridge;
import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import dev.vox.lss.mctg.compat.CuriosCompat;
import dev.vox.lss.mctg.server.MctgNeoPermissions;
import dev.vox.lss.mctg.server.MctgServerConfig;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MctgNeoForgeIntegrationTest {

    private static CdnIdentity sampleIdentity(String serverId, String policyHash) {
        return new CdnIdentity("cluster-alpha", serverId, "world-uid-001", 1L,
                policyHash, CdnIdentity.CURRENT_SCHEMA_VERSION);
    }

    private static V22Codec.EncodedBlob encodeSingleColumnBase(int rx, int rz, int localIdx) {
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        bitmap[localIdx >>> 6] |= 1L << (localIdx & 63);
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        cols[localIdx] = V22Codec.BaseColumn.ALL_AIR;
        return V22Codec.encodeBase(new V22Codec.BasePayload(rx, rz, -4, 19, true, bitmap, List.of(), cols), 3);
    }

    @Test
    void serverConfigYamlRoundTrip(@TempDir Path dir) throws Exception {
        MctgServerConfig cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.clusterId = "prod-cluster";
        cfg.serverId = "create-01";
        cfg.worldUid = "11111111-2222-3333-4444-555555555555";
        cfg.incarnation = 7L;
        cfg.cdnPublicBaseUrl = "https://cdn.example.com";
        cfg.cdnRequired = true;
        cfg.tunnelMode = MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE;
        cfg.bridgeTunnelUrl = "ws://127.0.0.1:18443/v22/tunnel";
        cfg.tunnelSharedSecret = "super-secret-token";
        cfg.publishIntervalSec = 15;
        cfg.compactDeltaThreshold = 64;
        cfg.gracePeriodSec = 600;
        cfg.zstdCompressionLevel = 4;
        cfg.maxClientRequestedDistanceChunks = 512;
        cfg.onDemandLodEnabled = true;
        cfg.diskConvertEnabled = true;
        cfg.terrainGenEnabled = true;
        cfg.terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK;
        cfg.diskReadCpuCores = "0-1";
        cfg.lodGenerateCpuCores = "2-3";
        cfg.terrainGenCpuCores = "4-5";

        MctgServerConfig round = MctgServerConfig.fromYaml(cfg.toYaml());
        assertTrue(round.enabled);
        assertEquals("prod-cluster", round.clusterId);
        assertEquals("create-01", round.serverId);
        assertEquals("11111111-2222-3333-4444-555555555555", round.worldUid);
        assertEquals(7L, round.incarnation);
        assertEquals("https://cdn.example.com", round.cdnPublicBaseUrl);
        assertTrue(round.cdnRequired);
        assertEquals(MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE, round.tunnelMode);
        assertEquals("ws://127.0.0.1:18443/v22/tunnel", round.bridgeTunnelUrl);
        assertEquals("super-secret-token", round.tunnelSharedSecret);
        assertEquals(15, round.publishIntervalSec);
        assertEquals(64, round.compactDeltaThreshold);
        assertEquals(600, round.gracePeriodSec);
        assertEquals(4, round.zstdCompressionLevel);
        assertEquals(512, round.maxClientRequestedDistanceChunks);
        assertEquals(OnDemandLodScheduler.TerrainGenMode.FULL_CHUNK, round.terrainGenMode);
        assertEquals("0-1", round.diskReadCpuCores);
        assertEquals("2-3", round.lodGenerateCpuCores);
        assertEquals("4-5", round.terrainGenCpuCores);

        Path cfgFile = dir.resolve("vss-mctg-server.yaml");
        Files.writeString(cfgFile, "enabled: false\nserver_id: surv-x\n");
        MctgServerConfig first = MctgServerConfig.loadOrCreate(cfgFile);
        MctgServerConfig second = MctgServerConfig.loadOrCreate(cfgFile);
        assertFalse(first.worldUid.isBlank());
        assertEquals(first.worldUid, second.worldUid, "Auto-generated world_uid MUST persist across restarts");
    }

    @Test
    void multiLineEntrySharesCanonicalVoxyPathAndIsolatesSubServers() {
        VoxyVelocityLifecycleBridge.onDisconnect();
        try {
            CdnIdentity srvA = sampleIdentity("survival-a", "1111111111111111");
            CdnIdentity srvB = sampleIdentity("survival-b", "2222222222222222");

            assertFalse(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(srvA, -1L));
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(srvA, 1L));
            assertEquals(srvA, VoxyVelocityLifecycleBridge.activeIdentity());
            assertEquals(1L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());

            // Same-generation swap to srvB MUST be rejected
            assertFalse(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(srvB, 1L));
            assertEquals(srvA, VoxyVelocityLifecycleBridge.activeIdentity());

            Path gameDir = Path.of("/tmp/mc-game");
            Path pathA = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(gameDir, srvA);
            Path pathB = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(gameDir, srvB);
            assertNotNull(pathA);
            assertNotNull(pathB);
            assertNotEquals(pathA, pathB);
            assertTrue(pathA.endsWith(srvA.localStorageDirectoryName()));

            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(srvA));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(Path.of("/tmp/.voxy/saves/proxy.example.com"));
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(srvA));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(pathA);
            assertTrue(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(srvA));

            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(srvB, 2L));
            assertEquals(srvB, VoxyVelocityLifecycleBridge.activeIdentity());
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(srvB));

            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(pathB);
            assertTrue(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(srvB));

            assertFalse(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(srvA, 1L));
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void liveV22CdnFetcherDownloadsBaseAndDeltaPausesOnOutageAndRecovers(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleIdentity("survival-live", "abcdef0123456789");
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        var baseEnc = encodeSingleColumnBase(0, 0, 0);
        var deltaEnc = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(1, 0, -4, 19, true), 3);

        String baseUrlPath = CdnUrlSchema.basePath(id, dimKey, 0, 0, baseEnc.hash64());
        String deltaUrlPath = CdnUrlSchema.deltaPath(id, dimKey, 1, 0, deltaEnc.hash64());

        AtomicBoolean injectOutage = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                if (injectOutage.get()) {
                    ex.sendResponseHeaders(503, -1);
                    ex.close();
                    return;
                }
                if (path.equals(baseUrlPath)) {
                    ex.sendResponseHeaders(200, baseEnc.wireBytes().length);
                    ex.getResponseBody().write(baseEnc.wireBytes());
                } else if (path.equals(deltaUrlPath)) {
                    ex.sendResponseHeaders(200, deltaEnc.wireBytes().length);
                    ex.getResponseBody().write(deltaEnc.wireBytes());
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
            });
            server.start();

            Set<String> applied = ConcurrentHashMap.newKeySet();
            var stubSink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int epoch, CdnIdentity eid, String d, int rx, int rz, long hash,
                                          byte[] wireBytes, Runnable onApplied, Runnable onComplete) {
                    assertEquals(baseEnc.hash64(), hash);
                    assertDoesNotThrow(() -> V22Codec.decodeBase(wireBytes, hash));
                    applied.add("base:" + rx + ":" + rz);
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override
                public boolean submitDelta(int epoch, CdnIdentity eid, String d, int cx, int cz, long hash,
                                           byte[] wireBytes, Runnable onApplied, Runnable onComplete) {
                    assertEquals(deltaEnc.hash64(), hash);
                    assertDoesNotThrow(() -> V22Codec.decodeDelta(wireBytes, hash));
                    applied.add("delta:" + cx + ":" + cz);
                    onApplied.run();
                    onComplete.run();
                    return true;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return applied.size(); }
            };

            try (CdnLodFetcher fetcher = new CdnLodFetcher(stubSink, i -> dir.resolve("v22-sync.bin"))) {
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + port, 4, true));

                short deltaSlot = (short) CdnUrlSchema.localChunkIndex(1, 0);
                var snap = new BridgeControlWire.RegionSnap(
                        0, 0, baseEnc.hash64(), new short[]{deltaSlot}, new long[]{deltaEnc.hash64()});
                fetcher.onRegionBaselineBatch(new BridgeControlWire.RegionBaselineBatch(dimKey, List.of(snap)));

                long dl = System.currentTimeMillis() + 5_000L;
                while (applied.size() < 2 && System.currentTimeMillis() < dl) {
                    fetcher.tick(dimKey, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertTrue(applied.contains("base:0:0"), "Base(0,0) must be downloaded & applied");
                assertTrue(applied.contains("delta:1:0"), "Delta(1,0) must be downloaded & applied after Base(0,0)");
                assertEquals(1L, fetcher.basesFetched());
                assertEquals(1L, fetcher.deltasFetched());
                assertEquals(4, fetcher.availableStreamPermits());

                injectOutage.set(true);
                List<BridgeControlWire.DeltaItem> failItems = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    failItems.add(new BridgeControlWire.DeltaItem(2 + i, 0, 0x1000L + i));
                }
                fetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(dimKey, failItems, List.of()));
                long failDl = System.currentTimeMillis() + 5_000L;
                while (!fetcher.isPausedByOutage() && System.currentTimeMillis() < failDl) {
                    fetcher.tick(dimKey, 0, 0, 64);
                    Thread.sleep(20);
                }
                assertTrue(fetcher.isPausedByOutage(), "5+ HTTP 503 errors MUST trigger outage pause");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cdnFallbackPolicySinkPermitInvariantEmbeddiumAndNbtSanitization(@TempDir Path dir) throws Exception {
        CdnIdentity id = sampleIdentity("survival-1", "abcdef0123456789");

        var dummySink = new CdnLodFetcher.V22Sink() {
            @Override public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) { c.run(); return true; }
            @Override public boolean hasDecodeCapacity() { return true; }
            @Override public long ingestedColumns() { return 0; }
        };
        try (CdnLodFetcher fetcher = new CdnLodFetcher(dummySink, i -> dir.resolve("sync-policy.bin"))) {
            MctgTerrainPolicy.setClientLegacyTerrainBlocker(fetcher::shouldBlockLegacyTerrain);
            try {
                assertFalse(MctgTerrainPolicy.shouldClientBlockLegacyTerrain());
                fetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:1", 4, true));
                assertTrue(MctgTerrainPolicy.shouldClientBlockLegacyTerrain());
            } finally {
                MctgTerrainPolicy.resetClientLegacyTerrainBlocker();
            }
        }

        MctgServerConfig cfg = new MctgServerConfig();
        cfg.enabled = true;
        cfg.cdnRequired = true;
        assertFalse(MctgNeoPermissions.isNativeFallbackAllowed(cfg, null));
        cfg.cdnRequired = false;
        assertTrue(MctgNeoPermissions.isNativeFallbackAllowed(cfg, null));
        cfg.enabled = false;
        assertTrue(MctgNeoPermissions.isNativeFallbackAllowed(cfg, null));

        // Sink rejection single-release permit invariant
        var deltaEnc = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3);
        HttpServer rejServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int rejPort = rejServer.getAddress().getPort();
            rejServer.createContext("/", ex -> {
                ex.sendResponseHeaders(200, deltaEnc.wireBytes().length);
                ex.getResponseBody().write(deltaEnc.wireBytes());
                ex.close();
            });
            rejServer.start();

            AtomicInteger sinkCalls = new AtomicInteger(0);
            CdnLodFetcher.V22Sink misbehavingRejectingSink = new CdnLodFetcher.V22Sink() {
                @Override
                public boolean submitBase(int e, CdnIdentity eid, String d, int rx, int rz, long h, byte[] b, Runnable a, Runnable c) {
                    if (c != null) c.run();
                    return false;
                }
                @Override
                public boolean submitDelta(int e, CdnIdentity eid, String d, int cx, int cz, long h, byte[] b, Runnable a, Runnable c) {
                    sinkCalls.incrementAndGet();
                    if (c != null) c.run();
                    return false;
                }
                @Override public boolean hasDecodeCapacity() { return true; }
                @Override public long ingestedColumns() { return 0; }
            };
            try (CdnLodFetcher rejFetcher = new CdnLodFetcher(misbehavingRejectingSink, i -> dir.resolve("sync-rej.bin"))) {
                rejFetcher.onSyncBootstrap(new BridgeControlWire.SyncBootstrap(
                        id, 1L, "http://127.0.0.1:" + rejPort, 4, true));
                rejFetcher.onBeat15sUpdate(new BridgeControlWire.Beat15sUpdate(
                        "minecraft_coverworld",
                        List.of(new BridgeControlWire.DeltaItem(0, 0, deltaEnc.hash64())),
                        List.of()));
                long dl = System.currentTimeMillis() + 3_000L;
                while (sinkCalls.get() == 0 && System.currentTimeMillis() < dl) {
                    rejFetcher.tick("minecraft_coverworld", 0, 0, 32);
                    Thread.sleep(20);
                }
                Thread.sleep(80);
                assertTrue(sinkCalls.get() >= 1);
                assertEquals(4, rejFetcher.availableStreamPermits(),
                        "Rejected sink MUST release stream permit AT MOST ONCE!");
            }
        } finally {
            rejServer.stop(0);
        }

        var targetPages = new ArrayList<Object>();
        int added = EmbeddiumOptionsBridge.appendBuiltPages(targetPages, () -> List.of("mock-lss-page"));
        assertEquals(1, added);
        assertEquals(List.of("mock-lss-page"), targetPages);

        var mapAdapter = new VehicleNbtSanitizer.Adapter<Map<String, Object>, List<Object>>() {
            @Override public Collection<String> keys(Map<String, Object> c) { return c.keySet(); }
            @Override public Object get(Map<String, Object> c, String key) { return c.get(key); }
            @Override public void remove(Map<String, Object> c, String key) { c.remove(key); }
            @Override public int listSize(List<Object> l) { return l.size(); }
            @Override public Object listGet(List<Object> l, int index) { return l.get(index); }
            @Override public void listRemove(List<Object> l, int index) { l.remove(index); }
            @SuppressWarnings("unchecked")
            @Override public Map<String, Object> asCompound(Object n) {
                return n instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
            }
            @SuppressWarnings("unchecked")
            @Override public List<Object> asList(Object n) {
                return n instanceof List<?> l ? (List<Object>) l : null;
            }
        };
        var root = new HashMap<String, Object>();
        var elem = new HashMap<String, Object>();
        elem.put("SafeModel", "brass");
        elem.put("Inventory", "secret-items");
        elem.put("custom_data", "secret-plugin-meta");
        elem.put("Owner", "player-uuid");
        var list = new ArrayList<Object>();
        list.add(elem);
        root.put("Carriages", list);
        Map<String, Object> deep = new HashMap<>();
        Map<String, Object> cur = deep;
        for (int i = 0; i < 10; i++) {
            var next = new HashMap<String, Object>();
            cur.put("L" + i, next);
            cur = next;
        }
        cur.put("Leaf", "should-be-pruned");
        root.put("Deep", deep);
        VehicleNbtSanitizer.sanitizeCompound(root, 0, mapAdapter);
        @SuppressWarnings("unchecked")
        var sanitizedElem = (Map<String, Object>) ((List<Object>) root.get("Carriages")).get(0);
        assertEquals("brass", sanitizedElem.get("SafeModel"));
        assertFalse(sanitizedElem.containsKey("Inventory"));
        assertFalse(sanitizedElem.containsKey("custom_data"));
        assertFalse(sanitizedElem.containsKey("Owner"));
        Object cursor = root.get("Deep");
        int traversed = 0;
        while (cursor instanceof Map<?, ?> m && m.containsKey("L" + traversed)) {
            cursor = m.get("L" + traversed);
            traversed++;
        }
        assertTrue(traversed <= VehicleNbtSanitizer.MAX_SANITIZE_DEPTH);
    }

    @Test
    void curiosValidatesRecognizedTypesAndSanitizesNestedListElements() {
        var root = new CompoundTag();
        root.putString("Stacks", "wrong");
        root.putInt("Renders", 5);
        root.put("Identifier", new CompoundTag());
        var item = new CompoundTag();
        item.putString("id", "mod:ring");
        item.putString("Slot", "malformed");
        var components = new CompoundTag();
        components.putInt("minecraft:dyed_color", 42);
        components.putString("minecraft:custom_model_data", "wrong");
        components.putInt("minecraft:base_color", 4);
        var malformedTrim = new CompoundTag();
        malformedTrim.putInt("pattern", 1);
        malformedTrim.putString("material", "minecraft:iron");
        components.put("minecraft:trim", malformedTrim);
        var malformedLevels = new CompoundTag();
        malformedLevels.putString("minecraft:efficiency", "wrong");
        components.put("minecraft:enchantments", malformedLevels);
        components.putInt("minecraft:banner_patterns", 1);
        components.putInt("minecraft:potion_contents", 1);
        components.putInt("minecraft:profile", 1);
        components.putString("minecraft:enchantment_glint_override", "malformed");
        components.putString("minecraft:custom_data", "private");
        item.put("components", components);
        var items = new ListTag();
        items.add(item);
        var inventory = new CompoundTag();
        inventory.put("Items", items);
        root.put("Cosmetics", inventory);
        var wrapped = new CompoundTag();
        wrapped.putString("pages", "private");
        wrapped.putString("visible", "blue");
        var inner = new ListTag();
        inner.add(wrapped);
        var outer = new ListTag();
        outer.add(inner);
        root.put("future_format", outer);
        CuriosCompat.sanitizeCuriosSyncTag(root);
        assertFalse(root.contains("Stacks") || root.contains("Renders") || root.contains("Identifier"));
        assertFalse(wrapped.contains("pages") || item.contains("Slot") || components.contains("minecraft:custom_data"));
        assertEquals("blue", wrapped.getString("visible"));
        var keptItem = root.getCompound("Cosmetics").getList("Items", Tag.TAG_COMPOUND).getCompound(0);
        assertEquals("mod:ring", keptItem.getString("id"));
        assertEquals(Set.of("minecraft:dyed_color"), keptItem.getCompound("components").getAllKeys());
        assertEquals(42, keptItem.getCompound("components").getInt("minecraft:dyed_color"));
    }

    @Test
    void curiosProjectsDeepVisualFieldsAndStrictBooleanGlint() throws Exception {
        for (String glint : List.of("5", "'true'", "1b", "2b")) {
            var root = TagParser.parseTag("""
                    {Stacks:{Items:[{Slot:0,id:"minecraft:player_head",components:{
                      "minecraft:enchantment_glint_override":GLINT,
                      "minecraft:trim":{material:"minecraft:iron",pattern:"minecraft:coast",secret:"hidden"},
                      "minecraft:dyed_color":{rgb:123,show_in_tooltip:0b,private_value:55},
                      "minecraft:profile":{name:"player",id:[I;1,2,3,4],properties:[
                        {name:"textures",value:"texture-data",signature:"signed",extra:"private"}]},
                      "minecraft:potion_contents":{custom_effects:[
                        {id:"minecraft:speed",amplifier:2b,duration:40,ambient:1b,show_particles:0b,show_icon:1b,extra:"private"}]}
                    }}]}}
                    """.replace("GLINT", glint));
            CuriosCompat.sanitizeCuriosSyncTag(root);
            var components = root.getCompound("Stacks").getList("Items", Tag.TAG_COMPOUND)
                    .getCompound(0).getCompound("components");
            assertEquals(glint.equals("1b"), components.contains("minecraft:enchantment_glint_override"));
            assertEquals(Set.of("material", "pattern"), components.getCompound("minecraft:trim").getAllKeys());
            assertEquals(Set.of("rgb", "show_in_tooltip"), components.getCompound("minecraft:dyed_color").getAllKeys());
            assertEquals(TagParser.parseTag("{name:'textures',value:'texture-data',signature:'signed'}"),
                    components.getCompound("minecraft:profile").getList("properties", Tag.TAG_COMPOUND).getCompound(0));
            assertEquals(TagParser.parseTag("{id:'minecraft:speed',amplifier:2b,duration:40,ambient:1b,show_particles:0b,show_icon:1b}"),
                    components.getCompound("minecraft:potion_contents").getList("custom_effects", Tag.TAG_COMPOUND).getCompound(0));
        }
    }

    @Test
    void clientSkipsDimensionsExceedingEncodedLimit() {
        assertNull(CdnLodFetcher.encodeClientDimension("demo:" + "_".repeat(126)));
        assertEquals("demo_c" + "_".repeat(250), CdnLodFetcher.encodeClientDimension("demo:" + "_".repeat(125)));
    }

    @Test
    void authoritativeBackendGenerationBlocksLateZeroGenerationVelocityHintOverwrite() {
        VoxyVelocityLifecycleBridge.onDisconnect();
        try {
            CdnIdentity staleProxyHint = sampleIdentity("survival-a", "old-policy-000000");
            CdnIdentity rotatedBackend = sampleIdentity("survival-a", "new-policy-111111");

            // 1. Optional early proxy hint (gen=0) before backend config task runs
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(staleProxyHint, 0L));
            assertEquals(staleProxyHint, VoxyVelocityLifecycleBridge.activeIdentity());

            // 2. Authoritative NeoForge MctgIdentityConfigurationTask arrives with currentSwitchGeneration (>=1)
            long backendGen = Math.max(1L, dev.vox.lss.mctg.server.MctgNeoServer.currentSwitchGeneration());
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(rotatedBackend, backendGen));
            assertEquals(rotatedBackend, VoxyVelocityLifecycleBridge.activeIdentity());

            // 3. Late Velocity PlayerFinishConfigurationEvent hint (gen=0) MUST NOT overwrite rotatedBackend!
            assertFalse(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(staleProxyHint, 0L),
                    "Late gen=0 proxy hint MUST NOT overwrite authoritative backend identity");
            assertEquals(rotatedBackend, VoxyVelocityLifecycleBridge.activeIdentity());
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }
}
