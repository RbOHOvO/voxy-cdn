package dev.vox.lss.velocity;

import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.PlayerChannelRegisterEvent;
import com.velocitypowered.api.event.player.configuration.PlayerConfigurationEvent;
import com.velocitypowered.api.event.player.configuration.PlayerFinishConfigurationEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.ChannelRegistrar;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.ServerInfo;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.TunnelWireCodec;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.store.ZstdRuntime;
import dev.vox.lss.common.wire.IdentityDictionary;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification for the stateless v22 {@code :velocity-bridge} module:
 * <ul>
 *   <li>CI YAML smoke contract ({@code BridgeConfig.fromYaml}, {@code clusterId}, {@code tunnel_shared_secret})</li>
 *   <li>Live {@link SubServerTunnelService} &lt;-&gt; {@link BridgeOriginServer} mutual HMAC handshake &amp; config push</li>
 *   <li>Plain HTTP/1.1 {@code /v22/health}, {@code .v22r} Base, {@code .v22c} Delta, {@code HEAD}, {@code 304},
 *       zero Zstd decompression on Bridge, and optional {@code X-MCTG-Origin-Secret} protection</li>
 *   <li>Active {@link CdnIdentity} verification ({@code 404 no-store} vs {@code 503 no-store})</li>
 *   <li>32-way concurrent {@code SingleFlightCoalescer} collapse &amp; {@code Semaphore} concurrency gate</li>
 *   <li>Tunnel replay nonce defense, per-server secret isolation, and 4 KiB pre-auth frame cap</li>
 *   <li>Velocity 3.4 zero-interception passthrough guarantee &amp; stateless Configuration-phase identity hint</li>
 * </ul>
 */
class VelocityBridgeEndToEndTest {

    private static final class TestSubConfig extends MctgSubServerConfig {
        @Override
        public String toYaml() {
            StringBuilder sb = new StringBuilder();
            appendBaseYaml(sb);
            return sb.toString();
        }
    }

    private static HttpClient newPlainHttpClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    private static V22Codec.EncodedSection sampleSection(int secY, String blockId, IdentityDictionary dict) {
        String[] blocks = new String[4096];
        Arrays.fill(blocks, "minecraft:air");
        blocks[0] = blockId;
        blocks[4095] = "minecraft:stone";
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        byte[] bl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
        byte[] sl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
        Arrays.fill(sl, (byte) 0xFF);
        return V22Codec.packSection(secY, blocks, "minecraft:air"::equals, s -> s, biomes, bl, sl, dict);
    }

    @Test
    void ciSmokeYamlLoadOrCreateAndSecretIsolation(@TempDir Path tempDir) throws Exception {
        // Exact CI smoke test contract from .github/workflows/build.yml (L60-61)
        BridgeConfig smoke = BridgeConfig.fromYaml(
                "cluster_id: ci_smoke\ntunnel_shared_secret: 0123456789abcdef\n");
        assertEquals("ci_smoke", smoke.clusterId);
        smoke.validateOrThrow();

        // Round-trip persistence via loadOrCreate
        Path cfgFile = tempDir.resolve("config.yml");
        BridgeConfig created = BridgeConfig.loadOrCreate(cfgFile);
        assertTrue(Files.isRegularFile(cfgFile));
        created.validateOrThrow();
        BridgeConfig reloaded = BridgeConfig.loadOrCreate(cfgFile);
        assertEquals(created.tunnelSharedSecret, reloaded.tunnelSharedSecret);

        // Per-server dedicated tunnel_secret NEVER falls back to tunnel_shared_secret
        String customYaml = """
                cluster_id: "prod"
                cdn_public_base_url: "https://cdn.vox.dev/"
                tunnel_shared_secret: "cluster-shared-secret-012345"
                sub_servers:
                  Survival-1:
                    tunnel_secret: "dedicated-surv1-secret-999999"
                  lobby:
                    tunnel_secret: ""
                """;
        BridgeConfig parsed = BridgeConfig.fromYaml(customYaml);
        parsed.validateOrThrow();
        assertEquals("https://cdn.vox.dev", parsed.cdnPublicBaseUrl);
        assertFalse(parsed.allowDynamicSharedSecretRegistration,
                "Explicit sub_servers should default allowDynamicSharedSecretRegistration to false");
        assertArrayEquals(
                "dedicated-surv1-secret-999999".getBytes(StandardCharsets.UTF_8),
                parsed.resolveInboundTunnelSecret("survival-1").orElseThrow());
        assertArrayEquals(
                "cluster-shared-secret-012345".getBytes(StandardCharsets.UTF_8),
                parsed.resolveInboundTunnelSecret("lobby").orElseThrow());
        assertTrue(parsed.resolveInboundTunnelSecret("unlisted-server").isEmpty());

        // Invalid configs fail closed
        BridgeConfig badUrl = BridgeConfig.fromYaml("cdn_public_base_url: \"ftp://bad\"\ntunnel_shared_secret: 0123456789abcdef\n");
        assertThrows(IllegalStateException.class, badUrl::validateOrThrow);
        BridgeConfig shortSecret = BridgeConfig.fromYaml("tunnel_shared_secret: \"short\"\n");
        assertThrows(IllegalStateException.class, shortSecret::validateOrThrow);
    }

    @Test
    void endToEndSubServerTunnelBaseAndDeltaPullsZeroZstdAndOriginSecret(@TempDir Path tempDir) throws Exception {
        String sharedSecret = "v22-shared-tunnel-secret-0123456789";
        BridgeConfig cfg = new BridgeConfig();
        cfg.clusterId = "mctg";
        cfg.cdnPublicBaseUrl = "https://edge.example.net/";
        cfg.cdnRequired = false;
        cfg.tunnelSharedSecret = sharedSecret;
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);

        CdnIdentity survId = new CdnIdentity("mctg", "survival-1", "world-surv-uuid", 3L, "0123456789abcdef", 22);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        try (V22RegionStore store = new V22RegionStore(tempDir.resolve("store"), 600L)) {
            HttpClient http = newPlainHttpClient();
            try {
            InetSocketAddress bound = originServer.startDedicatedListener();
            int port = bound.getPort();
            String baseHttp = "http://127.0.0.1:" + port;

            // Populate 1 Zstd-compressed .v22r Base (region 2, -1) and 2 .v22c Deltas (1 normal, 1 all-air)
            IdentityDictionary baseDict = new IdentityDictionary();
            V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
            long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
            int localIdx = CdnUrlSchema.localChunkIndex(33, -15);
            bitmap[localIdx >>> 6] |= (1L << (localIdx & 63));
            cols[localIdx] = new V22Codec.BaseColumn(List.of(sampleSection(4, "minecraft:diamond_block", baseDict)));
            V22Codec.EncodedBlob baseBlob = V22Codec.encodeBase(
                    new V22Codec.BasePayload(2, -1, -4, 19, true, bitmap, baseDict.entries(), cols), 3);
            assertEquals(V22Codec.CODEC_ZSTD, baseBlob.codec());
            store.putBaseDirect(dimKey, 2, -1, baseBlob, bitmap);

            IdentityDictionary deltaDict = new IdentityDictionary();
            V22Codec.EncodedSection deltaSec = sampleSection(5, "minecraft:gold_block", deltaDict);
            V22Codec.EncodedBlob deltaBlob = V22Codec.encodeDelta(new V22Codec.ColumnPayload(
                    33, -15, -4, 19, true, deltaDict.entries(),
                    List.of(deltaSec)), 3);
            assertEquals(V22Codec.CODEC_ZSTD, deltaBlob.codec());
            store.putDelta(dimKey, 33, -15, deltaBlob);

            V22Codec.EncodedBlob airDeltaBlob = V22Codec.encodeDelta(
                    V22Codec.ColumnPayload.allAir(34, -15, -4, 19, true), 3);
            store.putDelta(dimKey, 34, -15, airDeltaBlob);

            // Connect real SubServerTunnelService (JDK 21 WebSocket, zero Netty in :common)
            TestSubConfig subCfg = new TestSubConfig();
            subCfg.clusterId = "mctg";
            subCfg.serverId = "survival-1";
            subCfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH;
            subCfg.tunnelSharedSecret = sharedSecret;
            subCfg.cdnPublicBaseUrl = "";
            subCfg.cdnRequired = true;

            CountDownLatch authLatch = new CountDownLatch(1);
            try (SubServerTunnelService tunnel = new SubServerTunnelService(subCfg, survId, store, "test")) {
                tunnel.setOnAuthenticatedListener((url, req) -> authLatch.countDown());
                tunnel.start();
                assertTrue(authLatch.await(5, TimeUnit.SECONDS), "SubServerTunnelService should authenticate");
                assertTrue(tunnel.isConnected());
                assertEquals("https://edge.example.net", tunnel.effectiveCdnBaseUrl());
                assertFalse(tunnel.effectiveCdnRequired());

                // 1. /v22/health -> 200 OK + no-store
                HttpResponse<String> healthResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + CdnUrlSchema.PATH_HEALTH)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, healthResp.statusCode());
                assertEquals("ok", healthResp.body());
                assertEquals("no-store", healthResp.headers().firstValue("Cache-Control").orElse(""));

                // 2. Disable ZstdRuntime on the JVM to prove Bridge performs ZERO Zstd decompression!
                ZstdRuntime.ProviderMode prevMode = ZstdRuntime.effectiveMode();
                try {
                    ZstdRuntime.configure(ZstdRuntime.ProviderMode.DISABLED);
                    assertFalse(ZstdRuntime.status().available());

                    String basePath = CdnUrlSchema.basePath(survId, dimKey, 2, -1, baseBlob.hash64());
                    HttpResponse<byte[]> baseResp = http.send(
                            HttpRequest.newBuilder(URI.create(baseHttp + basePath)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, baseResp.statusCode());
                    assertEquals("public, max-age=31536000, immutable",
                            baseResp.headers().firstValue("Cache-Control").orElse(""));
                    assertEquals("\"" + baseBlob.hashHex16() + "\"",
                            baseResp.headers().firstValue("ETag").orElse(""));
                    assertArrayEquals(baseBlob.wireBytes(), baseResp.body());

                    // 304 Not Modified on matching If-None-Match
                    HttpResponse<byte[]> notModResp = http.send(
                            HttpRequest.newBuilder(URI.create(baseHttp + basePath))
                                    .header("If-None-Match", "\"" + baseBlob.hashHex16() + "\"")
                                    .GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(304, notModResp.statusCode());
                    assertEquals(0, notModResp.body().length);

                    // HEAD returns exact Content-Length with empty body
                    HttpResponse<byte[]> headResp = http.send(
                            HttpRequest.newBuilder(URI.create(baseHttp + basePath))
                                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, headResp.statusCode());
                    assertEquals(0, headResp.body().length);
                    assertEquals(String.valueOf(baseBlob.wireBytes().length),
                            headResp.headers().firstValue("Content-Length").orElse(""));

                    // .v22c Delta & 0-section all-air Delta
                    String deltaPath = CdnUrlSchema.deltaPath(survId, dimKey, 33, -15, deltaBlob.hash64());
                    HttpResponse<byte[]> deltaResp = http.send(
                            HttpRequest.newBuilder(URI.create(baseHttp + deltaPath)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, deltaResp.statusCode());
                    assertArrayEquals(deltaBlob.wireBytes(), deltaResp.body());

                    String airPath = CdnUrlSchema.deltaPath(survId, dimKey, 34, -15, airDeltaBlob.hash64());
                    HttpResponse<byte[]> airResp = http.send(
                            HttpRequest.newBuilder(URI.create(baseHttp + airPath)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, airResp.statusCode());
                    assertArrayEquals(airDeltaBlob.wireBytes(), airResp.body());
                } finally {
                    ZstdRuntime.configure(prevMode);
                }

                // Decode fetched bytes with Zstd restored to prove end-to-end integrity
                V22Codec.BasePayload decodedBase = V22Codec.decodeBase(baseBlob.wireBytes(), baseBlob.hash64());
                assertEquals(1, decodedBase.presentColumnCount());
                V22Codec.ColumnPayload decodedAir = V22Codec.decodeDelta(airDeltaBlob.wireBytes(), airDeltaBlob.hash64());
                assertTrue(decodedAir.sections().isEmpty());

                // 3. Optional X-MCTG-Origin-Secret enforcement
                cfg.originSecret = "cdn-origin-secret-xyz";
                String deltaPath = CdnUrlSchema.deltaPath(survId, dimKey, 33, -15, deltaBlob.hash64());
                HttpResponse<String> forbiddenResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + deltaPath)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, forbiddenResp.statusCode());
                assertEquals("no-store", forbiddenResp.headers().firstValue("Cache-Control").orElse(""));

                // /v22/health stays accessible for local health checks
                assertEquals(200, http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + CdnUrlSchema.PATH_HEALTH)).GET().build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode());

                HttpResponse<byte[]> authorizedResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + deltaPath))
                                .header(BridgeOriginHttpHandler.HEADER_ORIGIN_SECRET, "cdn-origin-secret-xyz")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, authorizedResp.statusCode());
                cfg.originSecret = "";

                // 4. Anti-penetration & strict cache-control on errors
                long reqsBeforeInvalid = registry.byServerId("survival-1").orElseThrow().originRequestsSent.get();
                CdnIdentity wrongPolicyId = new CdnIdentity("mctg", "survival-1", "world-surv-uuid", 3L, "ffffffffffffffff", 22);
                HttpResponse<byte[]> wrongPolicyResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp
                                + CdnUrlSchema.deltaPath(wrongPolicyId, dimKey, 33, -15, deltaBlob.hash64()))).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(404, wrongPolicyResp.statusCode());
                assertEquals("no-store", wrongPolicyResp.headers().firstValue("Cache-Control").orElse(""));
                assertEquals(reqsBeforeInvalid, registry.byServerId("survival-1").orElseThrow().originRequestsSent.get(),
                        "Mismatched CdnIdentity must never send a BlobReq to sub-server");

                // Missing hash on active namespace -> 404 no-store
                HttpResponse<byte[]> missingBlobResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp
                                + CdnUrlSchema.deltaPath(survId, dimKey, 33, -15, 0x1122334455667788L))).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(404, missingBlobResp.statusCode());
                assertEquals("no-store", missingBlobResp.headers().firstValue("Cache-Control").orElse(""));

                // Query parameters stripped cleanly (Huawei Cloud CDN auth/probe compatibility) & Accept-Ranges: none
                HttpResponse<byte[]> queryResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + deltaPath + "?auth_key=1700000000-0-0-abc&foo=1")).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, queryResp.statusCode());
                assertEquals("none", queryResp.headers().firstValue("Accept-Ranges").orElse(""));
                assertArrayEquals(deltaBlob.wireBytes(), queryResp.body());

                // Traversal path rejected with 404 no-store; POST rejected with 405 no-store
                HttpResponse<String> badPathResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + "/v22/bad_route?foo=1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, badPathResp.statusCode());
                assertEquals("no-store", badPathResp.headers().firstValue("Cache-Control").orElse(""));

                HttpResponse<String> postResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp + deltaPath))
                                .POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(405, postResp.statusCode());
                assertEquals("no-store", postResp.headers().firstValue("Cache-Control").orElse(""));
            }

            // 5. Once tunnel closes, matching registered namespace returns 503 Retry-After: 2 + no-store
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (registry.byServerId("survival-1").orElseThrow().isConnected() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            String deltaPath = CdnUrlSchema.deltaPath(survId, dimKey, 33, -15, deltaBlob.hash64());
            HttpResponse<String> offlineResp = http.send(
                    HttpRequest.newBuilder(URI.create(baseHttp + deltaPath)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, offlineResp.statusCode());
            assertEquals("2", offlineResp.headers().firstValue("Retry-After").orElse(""));
            assertEquals("no-store", offlineResp.headers().firstValue("Cache-Control").orElse(""));
            } finally {
                http.shutdownNow();
            }
        } finally {
            originServer.close();
            sched.shutdownNow();
        }
    }

    @Test
    void singleFlightCoalescingAndSemaphoreConcurrencyGate() throws Exception {
        String secretStr = "coalesce-gate-secret-0123456789ab";
        byte[] secretBytes = secretStr.getBytes(StandardCharsets.UTF_8);
        BridgeConfig cfg = new BridgeConfig();
        cfg.clusterId = "mctg";
        cfg.tunnelSharedSecret = secretStr;
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;
        cfg.maxConcurrentOriginPullsPerServer = 2;

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);

        CdnIdentity id = new CdnIdentity("mctg", "game-1", "world-game", 1L, "abcdef0123456789", 22);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        V22Codec.EncodedBlob blob1 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(1, 1, -4, 19, true), 3);
        V22Codec.EncodedBlob blob2 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(2, 1, -4, 19, true), 3);
        V22Codec.EncodedBlob blob3 = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(3, 1, -4, 19, true), 3);

        AtomicInteger blob1Pulls = new AtomicInteger();
        CountDownLatch blob1Arrived = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        CountDownLatch twoHeldArrived = new CountDownLatch(2);
        CountDownLatch acked = new CountDownLatch(1);

        var httpExec = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .executor(httpExec)
                .build();
        WebSocket ws = null;
        try {
            int port = originServer.startDedicatedListener().getPort();
            String baseHttp = "http://127.0.0.1:" + port;
            URI wsUri = URI.create("ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH);

            ws = http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
                private final ByteArrayOutputStream acc = new ByteArrayOutputStream();

                @Override
                public void onOpen(WebSocket webSocket) {
                    long now = Instant.now().getEpochSecond();
                    String nonce = TunnelWireCodec.randomNonce(16);
                    String mac = TunnelWireCodec.computeHelloHmacHex(secretBytes, id, now, nonce);
                    byte[] hello = TunnelWireCodec.encode(new TunnelWireCodec.HelloAuth(id, now, nonce, mac));
                    webSocket.sendBinary(ByteBuffer.wrap(hello), true);
                    webSocket.request(1);
                }

                @Override
                public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                    byte[] chunk = new byte[data.remaining()];
                    data.get(chunk);
                    acc.writeBytes(chunk);
                    if (last) {
                        byte[] full = acc.toByteArray();
                        acc.reset();
                        TunnelWireCodec.Frame f = TunnelWireCodec.decode(full);
                        if (f instanceof TunnelWireCodec.HelloAck ack && ack.accepted()) {
                            acked.countDown();
                        } else if (f instanceof TunnelWireCodec.BlobReq req) {
                            CompletableFuture.runAsync(() -> {
                                try {
                                    if (req.x() == 1) {
                                        blob1Pulls.incrementAndGet();
                                        blob1Arrived.countDown();
                                        twoHeldArrived.countDown();
                                        releaseHold.await(5, TimeUnit.SECONDS);
                                        byte[] resp = TunnelWireCodec.encode(
                                                new TunnelWireCodec.BlobResp(req.requestId(), blob1.hash64(), blob1.wireBytes()));
                                        synchronized (webSocket) {
                                            webSocket.sendBinary(ByteBuffer.wrap(resp), true).join();
                                        }
                                    } else if (req.x() == 2) {
                                        twoHeldArrived.countDown();
                                        releaseHold.await(5, TimeUnit.SECONDS);
                                        byte[] resp = TunnelWireCodec.encode(
                                                new TunnelWireCodec.BlobResp(req.requestId(), blob2.hash64(), blob2.wireBytes()));
                                        synchronized (webSocket) {
                                            webSocket.sendBinary(ByteBuffer.wrap(resp), true).join();
                                        }
                                    } else if (req.x() == 3) {
                                        byte[] resp = TunnelWireCodec.encode(
                                                new TunnelWireCodec.BlobResp(req.requestId(), blob3.hash64(), blob3.wireBytes()));
                                        synchronized (webSocket) {
                                            webSocket.sendBinary(ByteBuffer.wrap(resp), true).join();
                                        }
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            });
                        }
                    }
                    webSocket.request(1);
                    return null;
                }
            }).join();

            assertTrue(acked.await(3, TimeUnit.SECONDS));

            // Fire 32 concurrent GETs for blob1 + 1 GET for blob2 (occupying both Semaphore permits!)
            String url1 = baseHttp + CdnUrlSchema.deltaPath(id, dimKey, 1, 1, blob1.hash64());
            String url2 = baseHttp + CdnUrlSchema.deltaPath(id, dimKey, 2, 1, blob2.hash64());
            String url3 = baseHttp + CdnUrlSchema.deltaPath(id, dimKey, 3, 1, blob3.hash64());

            List<CompletableFuture<HttpResponse<byte[]>>> fanout = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                fanout.add(http.sendAsync(
                        HttpRequest.newBuilder(URI.create(url1)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray()));
            }
            CompletableFuture<HttpResponse<byte[]>> secondSlot = http.sendAsync(
                    HttpRequest.newBuilder(URI.create(url2)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertTrue(blob1Arrived.await(3, TimeUnit.SECONDS));
            assertTrue(twoHeldArrived.await(3, TimeUnit.SECONDS));

            // Wait until ALL 31 remaining concurrent GETs have joined SingleFlightCoalescer (1 owner + 31 waiters)
            var coalescer = registry.byServerId("game-1").orElseThrow().activeSession.blobCoalescer;
            long coalesceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coalescer.coalescedHits() < 31 && System.nanoTime() < coalesceDeadline) {
                Thread.sleep(10);
            }
            assertEquals(31, coalescer.coalescedHits(),
                    "All 31 follower GETs must enter SingleFlightCoalescer before releasing hold");

            // 3rd distinct blob pull hits saturated Semaphore(2) -> fast 503 no-store!
            HttpResponse<byte[]> thirdOverflow = http.send(
                    HttpRequest.newBuilder(URI.create(url3)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(503, thirdOverflow.statusCode());
            assertEquals("no-store", thirdOverflow.headers().firstValue("Cache-Control").orElse(""));
            assertEquals("1", thirdOverflow.headers().firstValue("Retry-After").orElse(""));

            // Release held requests: all 32 coalesced callers succeed with 1 backend pull!
            releaseHold.countDown();
            for (var fut : fanout) {
                HttpResponse<byte[]> r = fut.get(5, TimeUnit.SECONDS);
                assertEquals(200, r.statusCode());
                assertArrayEquals(blob1.wireBytes(), r.body());
            }
            assertEquals(200, secondSlot.get(5, TimeUnit.SECONDS).statusCode());
            assertEquals(1, blob1Pulls.get(), "32 concurrent misses must coalesce into exactly 1 BlobReq");

            // Permits cleanly released -> url3 now succeeds with 200 OK!
            HttpResponse<byte[]> thirdAfterRelease = http.send(
                    HttpRequest.newBuilder(URI.create(url3)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, thirdAfterRelease.statusCode());
            assertArrayEquals(blob3.wireBytes(), thirdAfterRelease.body());
            assertEquals(0, registry.byServerId("game-1").orElseThrow().activeSession.inFlightPullCount());

            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        } finally {
            releaseHold.countDown();
            if (ws != null) {
                try { ws.abort(); } catch (RuntimeException ignored) {}
            }
            http.shutdownNow();
            httpExec.shutdownNow();
            originServer.close();
            sched.shutdownNow();
        }
    }

    @Test
    void tunnelMutualHmacReplayAndPreAuthFrameCapSecurity() throws Exception {
        BridgeConfig cfg = BridgeConfig.fromYaml("""
                cluster_id: "mctg"
                tunnel_shared_secret: "cluster-shared-secret-012345"
                sub_servers:
                  locked-1:
                    tunnel_secret: "dedicated-locked1-secret-9999"
                """);
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;

        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);
        CdnIdentity lockedId = new CdnIdentity("mctg", "locked-1", "world-locked", 1L, "0123456789abcdef", 22);

        HttpClient http = newPlainHttpClient();
        try {
            int port = originServer.startDedicatedListener().getPort();
            URI wsUri = URI.create("ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH);

            // 1. Dedicated backend attempting to authenticate with cluster_shared_secret MUST be rejected!
            CompletableFuture<TunnelWireCodec.HelloAck> badSecretAck = new CompletableFuture<>();
            long now = Instant.now().getEpochSecond();
            String badNonce = TunnelWireCodec.randomNonce(16);
            String wrongMac = TunnelWireCodec.computeHelloHmacHex(
                    cfg.tunnelSecretBytes(), lockedId, now, badNonce);
            byte[] wrongHello = TunnelWireCodec.encode(new TunnelWireCodec.HelloAuth(lockedId, now, badNonce, wrongMac));
            connectAndReadFirstAck(http, wsUri, wrongHello, badSecretAck);
            assertFalse(badSecretAck.get(3, TimeUnit.SECONDS).accepted());

            // 2. Valid dedicated secret succeeds once, but replaying the exact same HelloAuth fails!
            String replayNonce = TunnelWireCodec.randomNonce(16);
            byte[] dedicatedSecret = "dedicated-locked1-secret-9999".getBytes(StandardCharsets.UTF_8);
            String validMac = TunnelWireCodec.computeHelloHmacHex(dedicatedSecret, lockedId, now, replayNonce);
            byte[] validHello = TunnelWireCodec.encode(new TunnelWireCodec.HelloAuth(lockedId, now, replayNonce, validMac));

            CompletableFuture<TunnelWireCodec.HelloAck> firstAck = new CompletableFuture<>();
            WebSocket validWs = connectAndReadFirstAck(http, wsUri, validHello, firstAck);
            assertTrue(firstAck.get(3, TimeUnit.SECONDS).accepted());

            CompletableFuture<TunnelWireCodec.HelloAck> replayAck = new CompletableFuture<>();
            connectAndReadFirstAck(http, wsUri, validHello, replayAck);
            assertFalse(replayAck.get(3, TimeUnit.SECONDS).accepted(), "Replayed HelloAuth nonce must be rejected");
            validWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();

            // 3. Pre-auth frame > 4096 bytes closes immediately
            CountDownLatch oversizedClosed = new CountDownLatch(1);
            WebSocket oversizedWs = http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    oversizedClosed.countDown();
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    oversizedClosed.countDown();
                }
            }).join();
            oversizedWs.sendBinary(ByteBuffer.wrap(new byte[5000]), true);
            assertTrue(oversizedClosed.await(3, TimeUnit.SECONDS), "Pre-auth >4 KiB WS frame must drop connection");
        } finally {
            http.shutdownNow();
            originServer.close();
            sched.shutdownNow();
        }
    }

    private static WebSocket connectAndReadFirstAck(
            HttpClient http,
            URI wsUri,
            byte[] helloFrame,
            CompletableFuture<TunnelWireCodec.HelloAck> outAck) {
        return http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
            private final ByteArrayOutputStream acc = new ByteArrayOutputStream();

            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.sendBinary(ByteBuffer.wrap(helloFrame), true);
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                byte[] b = new byte[data.remaining()];
                data.get(b);
                acc.writeBytes(b);
                if (last) {
                    TunnelWireCodec.Frame f = TunnelWireCodec.decode(acc.toByteArray());
                    acc.reset();
                    if (f instanceof TunnelWireCodec.HelloAck ack) {
                        outAck.complete(ack);
                    }
                }
                webSocket.request(1);
                return null;
            }
        }).join();
    }

    @Test
    void velocityPluginZeroInterceptionStatelessConfigHintAndAdminCommands(@TempDir Path tempDir) throws Exception {
        // 1. Verify VssMctgVelocityPlugin declares ZERO PluginMessageEvent or PlayerFinishConfigurationEvent subscribers!
        for (Method m : VssMctgVelocityPlugin.class.getDeclaredMethods()) {
            if (m.isAnnotationPresent(Subscribe.class)) {
                for (Class<?> param : m.getParameterTypes()) {
                    assertNotEquals(PluginMessageEvent.class, param,
                            "VssMctgVelocityPlugin must NOT intercept PluginMessageEvent");
                    assertNotEquals(PlayerFinishConfigurationEvent.class, param,
                            "VssMctgVelocityPlugin must NOT override sub-server identity at PlayerFinishConfigurationEvent");
                }
            }
        }

        // Write config binding ephemeral port 0
        BridgeConfig initCfg = new BridgeConfig();
        initCfg.clusterId = "mctg";
        initCfg.cdnPublicBaseUrl = "https://cdn.example.org";
        initCfg.dedicatedOriginHost = "127.0.0.1";
        initCfg.dedicatedOriginPort = 0;
        Files.writeString(tempDir.resolve("config.yml"), initCfg.toYaml(), StandardCharsets.UTF_8);

        AtomicInteger registeredChannelCalls = new AtomicInteger();
        AtomicReference<SimpleCommand> capturedCmd = new AtomicReference<>();

        ChannelRegistrar registrar = (ChannelRegistrar) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{ChannelRegistrar.class},
                (p, m, a) -> {
                    if ("register".equals(m.getName())) registeredChannelCalls.incrementAndGet();
                    return null;
                });

        CommandMeta dummyMeta = (CommandMeta) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{CommandMeta.class}, (p, m, a) -> null);
        CommandMeta.Builder metaBuilder = (CommandMeta.Builder) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{CommandMeta.Builder.class},
                (p, m, a) -> "build".equals(m.getName()) ? dummyMeta : p);
        CommandManager cmdManager = (CommandManager) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{CommandManager.class},
                (p, m, a) -> {
                    if ("metaBuilder".equals(m.getName())) return metaBuilder;
                    if ("register".equals(m.getName()) && a != null && a.length >= 2 && a[1] instanceof SimpleCommand sc) {
                        capturedCmd.set(sc);
                    }
                    return null;
                });

        ProxyServer proxy = (ProxyServer) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{ProxyServer.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getChannelRegistrar" -> registrar;
                    case "getCommandManager" -> cmdManager;
                    default -> null;
                });

        VssMctgVelocityPlugin plugin = new VssMctgVelocityPlugin(
                proxy, LoggerFactory.getLogger("PluginTest"), tempDir);
        try {
            plugin.onProxyInit(new ProxyInitializeEvent());
            assertEquals(0, registeredChannelCalls.get(),
                    "Bridge must register ZERO channels in ChannelRegistrar for zero-copy passthrough");
            assertNotNull(capturedCmd.get());

            // Register a live EmbeddedChannel backend in SubServerRegistry
            CdnIdentity survId = new CdnIdentity("mctg", "survival-1", "world-abc", 2L, "0123456789abcdef", 22);
            EmbeddedChannel backendCh = new EmbeddedChannel();
            plugin.subServersForTest().registerTunnel(
                    new TunnelWireCodec.HelloAuth(survId, Instant.now().getEpochSecond(),
                            TunnelWireCodec.randomNonce(16), "0".repeat(64)),
                    backendCh,
                    plugin.configForTest().tunnelSecretBytes());

            // Vanilla client (has NOT registered vssmctg:identity_cfg) receives nothing in Configuration phase
            ConcurrentHashMap<String, byte[]> sentMessages = new ConcurrentHashMap<>();
            Player vanillaPlayer = mockPlayer(UUID.randomUUID(), sentMessages);
            ServerConnection survConn = mockServerConnection("survival-1");
            plugin.onPlayerConfiguration(new PlayerConfigurationEvent(vanillaPlayer, survConn));
            assertTrue(sentMessages.isEmpty(), "Unmodded client must never receive custom Configuration payloads");

            // Modded client declaring vssmctg:identity_cfg receives plaintext CanonicalIdentityMsg
            Player moddedPlayer = mockPlayer(UUID.randomUUID(), sentMessages);
            ChannelIdentifier idCfg = MinecraftChannelIdentifier.from(BridgeControlWire.CHANNEL_IDENTITY_CONFIG);
            plugin.onPlayerChannelRegister(new PlayerChannelRegisterEvent(moddedPlayer, List.of(idCfg)));
            plugin.onPlayerConfiguration(new PlayerConfigurationEvent(moddedPlayer, survConn));
            byte[] rawIdentity = sentMessages.get(BridgeControlWire.CHANNEL_IDENTITY_CONFIG);
            assertNotNull(rawIdentity);
            BridgeControlWire.ControlMessage decoded = BridgeControlWire.decode(rawIdentity);
            assertInstanceOf(BridgeControlWire.CanonicalIdentityMsg.class, decoded);
            assertEquals(survId, ((BridgeControlWire.CanonicalIdentityMsg) decoded).identity());

            plugin.onDisconnect(new DisconnectEvent(moddedPlayer, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN));
            sentMessages.clear();
            plugin.onPlayerConfiguration(new PlayerConfigurationEvent(moddedPlayer, survConn));
            assertTrue(sentMessages.isEmpty(), "DisconnectEvent must clean up channel registration tracking");

            // Exercise admin commands: status, limits, reload
            List<String> replies = new ArrayList<>();
            invokeAdminCommand(capturedCmd.get(), new String[]{"status"}, replies);
            assertTrue(replies.getLast().contains("survival-1"));
            invokeAdminCommand(capturedCmd.get(), new String[]{"limits", "100000", "32"}, replies);
            assertEquals(32, plugin.configForTest().maxConcurrentOriginPullsPerServer);
            invokeAdminCommand(capturedCmd.get(), new String[]{"reload"}, replies);
            assertTrue(replies.getLast().contains("Reloaded vss-mctg v22 Bridge config"));

            backendCh.close();
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
        }
    }

    private static Player mockPlayer(UUID uuid, ConcurrentHashMap<String, byte[]> outMessages) {
        return (Player) Proxy.newProxyInstance(
                VelocityBridgeEndToEndTest.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (p, m, a) -> {
                    if ("getUniqueId".equals(m.getName())) return uuid;
                    if ("sendPluginMessage".equals(m.getName()) && a != null && a.length == 2 && a[1] instanceof byte[] b) {
                        outMessages.put(((ChannelIdentifier) a[0]).getId(), b);
                        return true;
                    }
                    if ("equals".equals(m.getName())) return p == a[0];
                    if ("hashCode".equals(m.getName())) return System.identityHashCode(p);
                    return Optional.empty();
                });
    }

    private static ServerConnection mockServerConnection(String serverName) {
        ServerInfo info = new ServerInfo(serverName, new InetSocketAddress("127.0.0.1", 25565));
        return (ServerConnection) Proxy.newProxyInstance(
                VelocityBridgeEndToEndTest.class.getClassLoader(),
                new Class<?>[]{ServerConnection.class},
                (p, m, a) -> "getServerInfo".equals(m.getName()) ? info : Optional.empty());
    }

    private static void invokeAdminCommand(SimpleCommand cmd, String[] args, List<String> outReplies) {
        CommandSource src = (CommandSource) Proxy.newProxyInstance(
                VelocityBridgeEndToEndTest.class.getClassLoader(),
                new Class<?>[]{CommandSource.class},
                (p, m, a) -> {
                    if ("hasPermission".equals(m.getName())) return true;
                    if ("sendMessage".equals(m.getName()) && a != null && a.length >= 1 && a[0] instanceof Component c) {
                        outReplies.add(c.toString());
                    }
                    return null;
                });
        SimpleCommand.Invocation inv = (SimpleCommand.Invocation) Proxy.newProxyInstance(
                VelocityBridgeEndToEndTest.class.getClassLoader(),
                new Class<?>[]{SimpleCommand.Invocation.class},
                (p, m, a) -> switch (m.getName()) {
                    case "source" -> src;
                    case "arguments" -> args;
                    case "alias" -> "mctgbridge";
                    default -> null;
                });
        assertTrue(cmd.hasPermission(inv));
        cmd.execute(inv);
    }

    @Test
    void emptyTunnelSecretPreservesRandomSecretAndLegacyV21KeysLoadSafely(@TempDir Path tempDir) throws Exception {
        // Empty string and YAML tilde null MUST NOT blank out the auto-generated secret or crash validateOrThrow
        BridgeConfig emptySec = BridgeConfig.fromYaml("cluster_id: empty_test\ntunnel_shared_secret: \"\"\n");
        assertTrue(emptySec.tunnelSharedSecret.length() >= 16);
        assertEquals("", emptySec.originSecret, "Default origin_secret MUST be empty for out-of-box plain HTTP");
        emptySec.validateOrThrow();

        BridgeConfig tildeSec = BridgeConfig.fromYaml("cluster_id: tilde_test\ntunnel_shared_secret: ~\n");
        assertTrue(tildeSec.tunnelSharedSecret.length() >= 16);
        tildeSec.validateOrThrow();

        // loadOrCreate persists the auto-generated secret back to config.yml when blank in file
        Path cfgFile = tempDir.resolve("config.yml");
        Files.writeString(cfgFile, "cluster_id: blank_disk\ntunnel_shared_secret: \"\"\n", StandardCharsets.UTF_8);
        BridgeConfig loaded = BridgeConfig.loadOrCreate(cfgFile);
        loaded.validateOrThrow();
        BridgeConfig reloaded = BridgeConfig.loadOrCreate(cfgFile);
        assertEquals(loaded.tunnelSharedSecret, reloaded.tunnelSharedSecret);

        // Legacy v21 keys load cleanly (logging migration WARN) without crashing
        BridgeConfig legacy = BridgeConfig.fromYaml("""
                cluster_id: legacy
                auth_mode: SIGNED_TYPE_A
                tls_enabled: true
                listener_mode: SHARED_MC_PORT
                origin_secret: "legacy-origin-header"
                tunnel_shared_secret: "0123456789abcdef"
                """);
        legacy.validateOrThrow();
        assertEquals("legacy-origin-header", legacy.originSecret);
    }

    @Test
    void rateLimitedLargeV22rOverdraftSucceedsInsteadOfPermanent503(@TempDir Path tempDir) throws Exception {
        String secret = "overdraft-secret-0123456789abcdef";
        BridgeConfig cfg = new BridgeConfig();
        cfg.clusterId = "mctg";
        cfg.tunnelSharedSecret = secret;
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;
        cfg.globalOriginUploadKbps = 64L; // 8 KB/s -> burstBytes = 64 KiB

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);

        CdnIdentity id = new CdnIdentity("mctg", "overdraft-1", "world-od", 1L, "0123456789abcdef", 22);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        // Build an incompressible > 100 KiB .v22r Base blob (> 64 KiB burstBytes!)
        IdentityDictionary dict = new IdentityDictionary();
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        java.util.Random rng = new java.util.Random(0x5EEDBEEFL);
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        for (int idx = 0; idx < 40; idx++) {
            bitmap[idx >>> 6] |= (1L << (idx & 63));
            byte[] bl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
            byte[] sl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
            rng.nextBytes(bl);
            rng.nextBytes(sl);
            V22Codec.EncodedSection sec = V22Codec.packSection(
                    0, (String[]) null, "minecraft:air"::equals, s -> s, biomes, bl, sl, dict);
            cols[idx] = new V22Codec.BaseColumn(List.of(sec));
        }
        V22Codec.EncodedBlob largeBase = V22Codec.encodeBase(
                new V22Codec.BasePayload(0, 0, -4, 19, true, bitmap, dict.entries(), cols), 1);
        assertTrue(largeBase.wireBytes().length > registry.globalOriginLimiter().burstBytes(),
                "Test .v22r blob (" + largeBase.wireBytes().length + " B) must exceed burstBytes ("
                        + registry.globalOriginLimiter().burstBytes() + " B)");

        try (V22RegionStore store = new V22RegionStore(tempDir.resolve("store"), 600L)) {
            HttpClient http = newPlainHttpClient();
            try {
            store.putBaseDirect(dimKey, 0, 0, largeBase, bitmap);
            int port = originServer.startDedicatedListener().getPort();
            String baseHttp = "http://127.0.0.1:" + port;

            TestSubConfig subCfg = new TestSubConfig();
            subCfg.clusterId = "mctg";
            subCfg.serverId = "overdraft-1";
            subCfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH;
            subCfg.tunnelSharedSecret = secret;
            CountDownLatch authed = new CountDownLatch(1);
            try (SubServerTunnelService tunnel = new SubServerTunnelService(subCfg, id, store, "test")) {
                tunnel.setOnAuthenticatedListener((u, r) -> authed.countDown());
                tunnel.start();
                assertTrue(authed.await(5, TimeUnit.SECONDS));

                String url = baseHttp + CdnUrlSchema.basePath(id, dimKey, 0, 0, largeBase.hash64());
                // First pull MUST succeed via single-object overdraft (200 OK), NOT permanent 503!
                HttpResponse<byte[]> first = http.send(
                        HttpRequest.newBuilder(URI.create(url)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, first.statusCode(),
                        "Large .v22r exceeding burstBytes MUST succeed via overdraft when bucket is not in debt");
                assertArrayEquals(largeBase.wireBytes(), first.body());

                // Immediate second pull while bucket is in negative debt MUST be rejected with 503
                HttpResponse<byte[]> second = http.send(
                        HttpRequest.newBuilder(URI.create(url)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(503, second.statusCode(),
                        "Immediate follow-up pull while rate-limiter is in overdraft debt MUST return 503");
                assertEquals("no-store", second.headers().firstValue("Cache-Control").orElse(""));
            }
            } finally {
                http.shutdownNow();
            }
        } finally {
            originServer.close();
            sched.shutdownNow();
        }
    }

    @Test
    void preAuthNonBinaryFrameClosesAbsoluteDeadlineEnforcedAndPostAuthHeartbeatAndZombieWatchdog() throws Exception {
        String secret = "watchdog-secret-0123456789abcdef";
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        BridgeConfig cfg = new BridgeConfig();
        cfg.clusterId = "mctg";
        cfg.tunnelSharedSecret = secret;
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);
        originServer.preAuthHandshakeTimeoutMillis = 250L;
        originServer.postAuthReadIdleMillis = 350L;

        CdnIdentity id = new CdnIdentity("mctg", "zombie-1", "world-z", 1L, "0123456789abcdef", 22);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

        HttpClient http = newPlainHttpClient();
        try {
            int port = originServer.startDedicatedListener().getPort();
            String baseHttp = "http://127.0.0.1:" + port;
            URI wsUri = URI.create("ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH);

            // 1. Pre-auth TextWebSocketFrame MUST immediately close the connection
            CountDownLatch textClosed = new CountDownLatch(1);
            WebSocket textWs = http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
                @Override public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
                    textClosed.countDown(); return null;
                }
                @Override public void onError(WebSocket w, Throwable err) { textClosed.countDown(); }
            }).join();
            textWs.sendText("unauthorized-text-frame", true);
            assertTrue(textClosed.await(3, TimeUnit.SECONDS),
                    "Unauthenticated non-binary WS frame MUST close connection immediately");

            // 2. Unauthenticated WS sending WS Ping frames MUST STILL be closed by absolute handshake deadline
            CountDownLatch deadlineClosed = new CountDownLatch(1);
            WebSocket pingWs = http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
                @Override public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
                    deadlineClosed.countDown(); return null;
                }
                @Override public void onError(WebSocket w, Throwable err) { deadlineClosed.countDown(); }
            }).join();
            long endPing = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            while (deadlineClosed.getCount() > 0 && System.nanoTime() < endPing) {
                try {
                    pingWs.sendPing(ByteBuffer.wrap(new byte[]{1})).join();
                } catch (RuntimeException ignored) {
                    break;
                }
                Thread.sleep(60);
            }
            assertTrue(deadlineClosed.await(2, TimeUnit.SECONDS),
                    "Absolute pre-auth handshake deadline MUST close unauthenticated WS even if it sends Pings");

            // 3. Authenticated tunnel: bidirectional Heartbeat echo + post-auth read-idle zombie disconnect!
            CompletableFuture<TunnelWireCodec.HelloAck> ackFut = new CompletableFuture<>();
            CompletableFuture<Long> hbEchoFut = new CompletableFuture<>();
            CountDownLatch zombieClosed = new CountDownLatch(1);

            WebSocket authedWs = http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
                private final ByteArrayOutputStream acc = new ByteArrayOutputStream();

                @Override
                public void onOpen(WebSocket w) {
                    long now = Instant.now().getEpochSecond();
                    String nonce = TunnelWireCodec.randomNonce(16);
                    String mac = TunnelWireCodec.computeHelloHmacHex(secretBytes, id, now, nonce);
                    w.sendBinary(ByteBuffer.wrap(TunnelWireCodec.encode(
                            new TunnelWireCodec.HelloAuth(id, now, nonce, mac))), true);
                    w.request(1);
                }

                @Override
                public CompletionStage<?> onBinary(WebSocket w, ByteBuffer data, boolean last) {
                    byte[] chunk = new byte[data.remaining()];
                    data.get(chunk);
                    acc.writeBytes(chunk);
                    if (last) {
                        TunnelWireCodec.Frame f = TunnelWireCodec.decode(acc.toByteArray());
                        acc.reset();
                        if (f instanceof TunnelWireCodec.HelloAck ack) {
                            ackFut.complete(ack);
                        } else if (f instanceof TunnelWireCodec.Heartbeat hb) {
                            hbEchoFut.complete(hb.epochMillis());
                        }
                    }
                    w.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
                    zombieClosed.countDown();
                    return null;
                }

                @Override
                public void onError(WebSocket w, Throwable err) {
                    zombieClosed.countDown();
                }
            }).join();

            assertTrue(ackFut.get(3, TimeUnit.SECONDS).accepted());
            // Send Heartbeat and verify bidirectional Heartbeat reply
            long pingTs = 1712345678901L;
            authedWs.sendBinary(ByteBuffer.wrap(TunnelWireCodec.encode(new TunnelWireCodec.Heartbeat(pingTs))), true).join();
            assertEquals(pingTs, hbEchoFut.get(3, TimeUnit.SECONDS),
                    "Bridge MUST reply with matching Heartbeat frame to keep bidirectional watchdog alive");

            // Now stay silent > postAuthReadIdleMillis (350ms): Bridge MUST close zombie tunnel & unregister!
            assertTrue(zombieClosed.await(3, TimeUnit.SECONDS),
                    "Bridge MUST close half-open zombie backend tunnel after post-auth read idle timeout");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (registry.byServerId("zombie-1").orElseThrow().isConnected() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(registry.byServerId("zombie-1").orElseThrow().isConnected(),
                    "Zombie session must be unregistered on read-idle close");

            // Subsequent HTTP pull fails fast with 503 instead of hanging for 10s timeout
            long t0 = System.nanoTime();
            HttpResponse<String> fastFail = http.send(
                    HttpRequest.newBuilder(URI.create(baseHttp + CdnUrlSchema.deltaPath(id, dimKey, 0, 0, 0x1234L)))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, fastFail.statusCode());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2_000L);
        } finally {
            http.shutdownNow();
            originServer.close();
            sched.shutdownNow();
        }
    }

    @Test
    void concurrentReloadPublishesImmutableSnapshotsWithoutRaces(@TempDir Path tempDir) throws Exception {
        BridgeConfig initCfg = new BridgeConfig();
        initCfg.clusterId = "mctg";
        initCfg.cdnPublicBaseUrl = "https://cdn-v1.example.org";
        initCfg.originSecret = "";
        initCfg.dedicatedOriginHost = "127.0.0.1";
        initCfg.dedicatedOriginPort = 0;
        Path cfgFile = tempDir.resolve("config.yml");
        Files.writeString(cfgFile, initCfg.toYaml(), StandardCharsets.UTF_8);

        ChannelRegistrar registrar = (ChannelRegistrar) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ChannelRegistrar.class}, (p, m, a) -> null);
        CommandMeta dummyMeta = (CommandMeta) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{CommandMeta.class}, (p, m, a) -> null);
        CommandMeta.Builder metaBuilder = (CommandMeta.Builder) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{CommandMeta.Builder.class},
                (p, m, a) -> "build".equals(m.getName()) ? dummyMeta : p);
        CommandManager cmdManager = (CommandManager) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{CommandManager.class},
                (p, m, a) -> "metaBuilder".equals(m.getName()) ? metaBuilder : null);
        ProxyServer proxy = (ProxyServer) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ProxyServer.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getChannelRegistrar" -> registrar;
                    case "getCommandManager" -> cmdManager;
                    default -> null;
                });

        VssMctgVelocityPlugin plugin = new VssMctgVelocityPlugin(
                proxy, LoggerFactory.getLogger("ReloadRaceTest"), tempDir);
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicReference<Throwable> readerError = new AtomicReference<>();

        HttpClient http = newPlainHttpClient();
        try {
            plugin.onProxyInit(new ProxyInitializeEvent());
            int port = plugin.originServerForTest().boundAddress().getPort();
            String healthUrl = "http://127.0.0.1:" + port + CdnUrlSchema.PATH_HEALTH;

            // Concurrent reader threads hammering runtimeSnapshot(), subServers map, and HTTP endpoint
            List<Thread> readers = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                Thread t = new Thread(() -> {
                    while (running.get()) {
                        try {
                            BridgeConfig.RuntimeSnapshot snap = plugin.subServersForTest().runtimeSnapshot();
                            snap.resolveInboundTunnelSecret("srv-a");
                            snap.resolveInboundTunnelSecret("srv-b");
                            assertNotNull(snap.subServers());
                            HttpResponse<String> resp = http.send(
                                    HttpRequest.newBuilder(URI.create(healthUrl)).GET().build(),
                                    HttpResponse.BodyHandlers.ofString());
                            assertEquals(200, resp.statusCode());
                        } catch (Throwable ex) {
                            readerError.compareAndSet(null, ex);
                            break;
                        }
                    }
                });
                t.start();
                readers.add(t);
            }

            // Rapidly reload alternating configs from disk
            for (int i = 0; i < 12; i++) {
                String secret = (i % 2 == 0) ? "origin-sec-even" : "";
                String yaml = """
                        cluster_id: "mctg"
                        cdn_public_base_url: "https://cdn-iter-%d.example.org"
                        origin_secret: "%s"
                        tunnel_shared_secret: "shared-reload-secret-0123456789"
                        dedicated_origin_host: "127.0.0.1"
                        dedicated_origin_port: 0
                        max_concurrent_origin_pulls_per_server: %d
                        global_origin_upload_kbps: %d
                        sub_servers:
                          srv-a:
                            tunnel_secret: "dedicated-srv-a-secret-%04d0000"
                        """.formatted(i, secret, 16 + i, i * 1000L, i);
                Files.writeString(cfgFile, yaml, StandardCharsets.UTF_8);
                plugin.reloadConfigFromDisk();
            }

            running.set(false);
            for (Thread t : readers) {
                t.join(3000);
            }
            assertNull(readerError.get(), "Concurrent reload MUST NOT cause reader exceptions");

            BridgeConfig.RuntimeSnapshot finalSnap = plugin.subServersForTest().runtimeSnapshot();
            assertEquals("https://cdn-iter-11.example.org", finalSnap.cdnPublicBaseUrl());
            assertEquals("", finalSnap.originSecret());
            assertEquals(27, finalSnap.maxConcurrentOriginPullsPerServer());
            assertEquals(11_000L, finalSnap.globalOriginUploadKbps());
            assertThrows(UnsupportedOperationException.class,
                    () -> finalSnap.subServers().put("mutate", new BridgeConfig.SubServerEndpoint("mutate", "")),
                    "Reloaded snapshot subServers map MUST be immutable");
        } finally {
            running.set(false);
            http.shutdownNow();
            plugin.onProxyShutdown(new ProxyShutdownEvent());
        }
    }

    @Test
    void blobRespZeroSecondaryCopyDecodingHandlesLargeFramesAndMalformedBoundaries() {
        // 1. Multi-MiB BlobResp (2 MiB) decoded directly from both heap and direct ByteBufs matches TunnelWireCodec
        byte[] largeWire = new byte[2 * 1024 * 1024 + 37];
        new java.util.Random(0xB10B22L).nextBytes(largeWire);
        long reqId = 0x1234_5678_9ABC_DEF0L;
        long hash64 = 0xCAFE_BABE_DEAD_BEEFL;
        byte[] encodedLarge = TunnelWireCodec.encode(new TunnelWireCodec.BlobResp(reqId, hash64, largeWire));

        ByteBuf heapBuf = Unpooled.wrappedBuffer(encodedLarge);
        try {
            TunnelWireCodec.BlobResp decoded = BridgeOriginHttpHandler.decodeBlobRespDirectly(heapBuf);
            assertEquals(reqId, decoded.requestId());
            assertEquals(hash64, decoded.hash64());
            assertArrayEquals(largeWire, decoded.wireBytes());
            assertEquals(0, heapBuf.readableBytes());
        } finally {
            heapBuf.release();
        }

        ByteBuf directBuf = Unpooled.directBuffer(encodedLarge.length);
        try {
            directBuf.writeBytes(encodedLarge);
            TunnelWireCodec.BlobResp decoded = BridgeOriginHttpHandler.decodeBlobRespDirectly(directBuf);
            assertEquals(reqId, decoded.requestId());
            assertEquals(hash64, decoded.hash64());
            assertArrayEquals(largeWire, decoded.wireBytes());
            assertEquals(0, directBuf.readableBytes());
        } finally {
            directBuf.release();
        }
        assertEquals(0, directBuf.refCnt());

        // 2. Exact minimum boundary (HEADER_BYTES = 19)
        byte[] minWire = new byte[V22Codec.HEADER_BYTES];
        Arrays.fill(minWire, (byte) 0x5A);
        byte[] encodedMin = TunnelWireCodec.encode(new TunnelWireCodec.BlobResp(7L, 99L, minWire));
        ByteBuf minBuf = Unpooled.wrappedBuffer(encodedMin);
        try {
            TunnelWireCodec.BlobResp decodedMin = BridgeOriginHttpHandler.decodeBlobRespDirectly(minBuf);
            assertEquals(7L, decodedMin.requestId());
            assertEquals(99L, decodedMin.hash64());
            assertArrayEquals(minWire, decodedMin.wireBytes());
        } finally {
            minBuf.release();
        }

        // 3. Malformed boundaries MUST throw WireFormatException without allocating oversized buffers
        // 3a. Truncated header (< 18 bytes)
        assertInvalidBlobResp(new byte[]{TunnelWireCodec.VERSION, TunnelWireCodec.TYPE_BLOB_RESP, 1, 2, 3});
        // 3b. Truncated VarInt
        ByteBuf truncVarInt = Unpooled.buffer();
        truncVarInt.writeByte(TunnelWireCodec.VERSION).writeByte(TunnelWireCodec.TYPE_BLOB_RESP)
                .writeLong(1L).writeLong(2L).writeByte(0x80);
        assertThrows(dev.vox.lss.common.wire.WireFormatException.class,
                () -> BridgeOriginHttpHandler.decodeBlobRespDirectly(truncVarInt));
        truncVarInt.release();
        // 3c. Overlong (>5-byte) VarInt
        ByteBuf wideVarInt = Unpooled.buffer();
        wideVarInt.writeByte(TunnelWireCodec.VERSION).writeByte(TunnelWireCodec.TYPE_BLOB_RESP)
                .writeLong(1L).writeLong(2L).writeBytes(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 1});
        assertThrows(dev.vox.lss.common.wire.WireFormatException.class,
                () -> BridgeOriginHttpHandler.decodeBlobRespDirectly(wideVarInt));
        wideVarInt.release();
        // 3d. Negative VarInt (-1 = 5-byte 0xFF 0xFF 0xFF 0xFF 0x0F)
        ByteBuf negVarInt = Unpooled.buffer();
        negVarInt.writeByte(TunnelWireCodec.VERSION).writeByte(TunnelWireCodec.TYPE_BLOB_RESP)
                .writeLong(1L).writeLong(2L).writeBytes(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x0F});
        assertThrows(dev.vox.lss.common.wire.WireFormatException.class,
                () -> BridgeOriginHttpHandler.decodeBlobRespDirectly(negVarInt));
        negVarInt.release();
        // 3e. Declared length < HEADER_BYTES
        ByteBuf tooShort = Unpooled.buffer();
        tooShort.writeByte(TunnelWireCodec.VERSION).writeByte(TunnelWireCodec.TYPE_BLOB_RESP)
                .writeLong(1L).writeLong(2L).writeByte(10).writeBytes(new byte[10]);
        assertThrows(dev.vox.lss.common.wire.WireFormatException.class,
                () -> BridgeOriginHttpHandler.decodeBlobRespDirectly(tooShort));
        tooShort.release();
        // 3f. Declared length > remaining (truncated body — must fail BEFORE allocating 50 MiB!)
        ByteBuf truncBody = Unpooled.buffer();
        truncBody.writeByte(TunnelWireCodec.VERSION).writeByte(TunnelWireCodec.TYPE_BLOB_RESP)
                .writeLong(1L).writeLong(2L);
        dev.vox.lss.common.wire.WireBytes.Writer varW = new dev.vox.lss.common.wire.WireBytes.Writer(8);
        varW.writeVarInt(50 * 1024 * 1024);
        truncBody.writeBytes(varW.toByteArray()).writeBytes(new byte[32]);
        assertThrows(dev.vox.lss.common.wire.WireFormatException.class,
                () -> BridgeOriginHttpHandler.decodeBlobRespDirectly(truncBody));
        truncBody.release();
        // 3g. Trailing garbage bytes after valid BlobResp
        byte[] withTrailing = Arrays.copyOf(encodedMin, encodedMin.length + 1);
        withTrailing[withTrailing.length - 1] = 0x7F;
        assertInvalidBlobResp(withTrailing);
        // 3h. Zero hash64 rejected
        byte[] zeroHash = encodedMin.clone();
        Arrays.fill(zeroHash, 10, 18, (byte) 0);
        assertInvalidBlobResp(zeroHash);

        // 4. EmbeddedChannel decodeTunnelWsFrame: wrong version emits CloseWebSocketFrame(1002) & closes;
        //    pre-auth > 4 KiB BlobResp closes immediately; post-auth valid BlobResp decodes via fast path.
        EmbeddedChannel chVer = new EmbeddedChannel(new io.netty.channel.ChannelInboundHandlerAdapter());
        BinaryWebSocketFrame badVerFrame = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[]{21, TunnelWireCodec.TYPE_BLOB_RESP}));
        try {
            assertNull(BridgeOriginHttpHandler.decodeTunnelWsFrame(chVer.pipeline().firstContext(), badVerFrame, true));
            Object outbound = chVer.readOutbound();
            assertInstanceOf(CloseWebSocketFrame.class, outbound);
            assertEquals(1002, ((CloseWebSocketFrame) outbound).statusCode());
            ((CloseWebSocketFrame) outbound).release();
            assertFalse(chVer.isActive());
        } finally {
            badVerFrame.release();
            chVer.finishAndReleaseAll();
        }

        EmbeddedChannel chPreAuth = new EmbeddedChannel(new io.netty.channel.ChannelInboundHandlerAdapter());
        BinaryWebSocketFrame bigPreAuth = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(encodedLarge));
        try {
            assertNull(BridgeOriginHttpHandler.decodeTunnelWsFrame(chPreAuth.pipeline().firstContext(), bigPreAuth, false));
            assertFalse(chPreAuth.isActive(), "Pre-auth oversized BlobResp must close connection immediately");
        } finally {
            bigPreAuth.release();
            chPreAuth.finishAndReleaseAll();
        }

        EmbeddedChannel chPostAuth = new EmbeddedChannel(new io.netty.channel.ChannelInboundHandlerAdapter());
        BinaryWebSocketFrame bigPostAuth = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(encodedLarge));
        try {
            TunnelWireCodec.Frame f = BridgeOriginHttpHandler.decodeTunnelWsFrame(
                    chPostAuth.pipeline().firstContext(), bigPostAuth, true);
            assertInstanceOf(TunnelWireCodec.BlobResp.class, f);
            assertArrayEquals(largeWire, ((TunnelWireCodec.BlobResp) f).wireBytes());
            assertTrue(chPostAuth.isActive());
        } finally {
            bigPostAuth.release();
            chPostAuth.finishAndReleaseAll();
        }
    }

    private static void assertInvalidBlobResp(byte[] raw) {
        ByteBuf b = Unpooled.wrappedBuffer(raw);
        try {
            assertThrows(dev.vox.lss.common.wire.WireFormatException.class,
                    () -> BridgeOriginHttpHandler.decodeBlobRespDirectly(b));
        } finally {
            b.release();
        }
    }

    @Test
    void preConnectWindow503RetryAfter2QueryStrippingAcceptRangesNoneAndStale404() throws Exception {
        BridgeConfig cfg = BridgeConfig.fromYaml("""
                cluster_id: "mctg"
                cdn_public_base_url: "https://cdn.example.com"
                tunnel_shared_secret: "pre-connect-secret-0123456789"
                allow_dynamic_shared_secret_registration: false
                sub_servers:
                  survival-1:
                    tunnel_secret: ""
                """);
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);
        HttpClient http = newPlainHttpClient();
        try {
            int port = originServer.startDedicatedListener().getPort();
            String baseHttp = "http://127.0.0.1:" + port;
            String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

            // 1. Authorized sub-server 'survival-1' BEFORE tunnel HelloAuth (st == null):
            //    MUST return 503 Service Unavailable + Retry-After: 2 + Cache-Control: no-store (NEVER 404!)
            CdnIdentity survId = new CdnIdentity("mctg", "survival-1", "world-surv", 3L, "0123456789abcdef", 22);
            String survPath = CdnUrlSchema.basePath(survId, dimKey, 0, 0, 0xABCDEF0123456789L);
            HttpResponse<String> preConnectResp = http.send(
                    HttpRequest.newBuilder(URI.create(baseHttp + survPath + "?auth_key=huawei123")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, preConnectResp.statusCode(),
                    "Configured sub-server before initial tunnel HelloAuth MUST return 503, never 404");
            assertEquals("2", preConnectResp.headers().firstValue("Retry-After").orElse(""));
            assertEquals("no-store", preConnectResp.headers().firstValue("Cache-Control").orElse(""));

            // 2. Unauthorized sub-server 'rogue-srv' (not in sub_servers, dynamic=false) -> 404 no-store
            CdnIdentity rogueId = new CdnIdentity("mctg", "rogue-srv", "world-surv", 3L, "0123456789abcdef", 22);
            HttpResponse<String> rogueResp = http.send(
                    HttpRequest.newBuilder(URI.create(baseHttp
                            + CdnUrlSchema.basePath(rogueId, dimKey, 0, 0, 0xABCDEF0123456789L))).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, rogueResp.statusCode());
            assertEquals("no-store", rogueResp.headers().firstValue("Cache-Control").orElse(""));

            // 3. Wrong clusterId for 'survival-1' -> 404 no-store
            CdnIdentity wrongCluster = new CdnIdentity("othercluster", "survival-1", "world-surv", 3L, "0123456789abcdef", 22);
            HttpResponse<String> wrongClusterResp = http.send(
                    HttpRequest.newBuilder(URI.create(baseHttp
                            + CdnUrlSchema.basePath(wrongCluster, dimKey, 0, 0, 0xABCDEF0123456789L))).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, wrongClusterResp.statusCode());
            assertEquals("no-store", wrongClusterResp.headers().firstValue("Cache-Control").orElse(""));

            // 4. Health check with query string returns 200 OK + Accept-Ranges: none + Cache-Control: no-store
            HttpResponse<String> healthQuery = http.send(
                    HttpRequest.newBuilder(URI.create(baseHttp + "/v22/health?probe=huawei&v=1")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, healthQuery.statusCode());
            assertEquals("none", healthQuery.headers().firstValue("Accept-Ranges").orElse(""));
            assertEquals("no-store", healthQuery.headers().firstValue("Cache-Control").orElse(""));

            // 5. Once 'survival-1' registers at incarnation=3, old incarnation=2 returns 404 no-store
            EmbeddedChannel liveBackend = new EmbeddedChannel();
            try {
                registry.registerTunnel(
                        new TunnelWireCodec.HelloAuth(survId, Instant.now().getEpochSecond(),
                                TunnelWireCodec.randomNonce(16), "0".repeat(64)),
                        liveBackend,
                        cfg.tunnelSecretBytes());
                CdnIdentity staleIncId = new CdnIdentity("mctg", "survival-1", "world-surv", 2L, "0123456789abcdef", 22);
                HttpResponse<String> staleResp = http.send(
                        HttpRequest.newBuilder(URI.create(baseHttp
                                + CdnUrlSchema.basePath(staleIncId, dimKey, 0, 0, 0xABCDEF0123456789L))).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, staleResp.statusCode());
                assertEquals("no-store", staleResp.headers().firstValue("Cache-Control").orElse(""));
            } finally {
                liveBackend.finishAndReleaseAll();
            }
        } finally {
            http.shutdownNow();
            originServer.close();
            sched.shutdownNow();
        }
    }

    @Test
    void chunked256KiBStreamingEndToEndTimeoutAndDisconnectBlobCancelAndByteBudget503(
            @TempDir Path tempDir) throws Exception {
        // 1. Direct & heap ByteBuf zero-secondary-copy decoding for BlobChunk
        byte[] sampleSlice = new byte[TunnelWireCodec.BLOB_CHUNK_BYTES];
        new java.util.Random(0xC4004L).nextBytes(sampleSlice);
        var chunkObj = new TunnelWireCodec.BlobChunk(42L, 0xBEEF_1234L, 600_000, 0, 0, false, sampleSlice);
        byte[] encodedChunk = TunnelWireCodec.encode(chunkObj);
        ByteBuf directChunkBuf = Unpooled.directBuffer(encodedChunk.length);
        try {
            directChunkBuf.writeBytes(encodedChunk);
            var decChunk = BridgeOriginHttpHandler.decodeBlobChunkDirectly(directChunkBuf);
            assertEquals(42L, decChunk.requestId());
            assertEquals(600_000, decChunk.totalLength());
            assertFalse(decChunk.isLast());
            assertArrayEquals(sampleSlice, decChunk.chunkBytes());
            assertEquals(0, directChunkBuf.readableBytes());
        } finally {
            directChunkBuf.release();
        }

        // 2. Live E2E > 650 KiB (3 x 256 KiB BlobChunk) pull + Range header ignored with Accept-Ranges: none
        String secret = "chunk-e2e-secret-0123456789abcdef";
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        BridgeConfig cfg = new BridgeConfig();
        cfg.clusterId = "mctg";
        cfg.tunnelSharedSecret = secret;
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);

        CdnIdentity id = new CdnIdentity("mctg", "chunk-srv", "world-chunk", 1L, "0123456789abcdef", 22);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        V22Codec.EncodedBlob multiChunkBase = buildLargeIncompressibleBase(700_000);
        assertTrue(multiChunkBase.wireBytes().length > 2 * TunnelWireCodec.BLOB_CHUNK_BYTES);
        long[] fullBitmap = new long[]{-1L, -1L, -1L, -1L};

        try (V22RegionStore store = new V22RegionStore(tempDir.resolve("store"), 600L)) {
            store.putBaseDirect(dimKey, 0, 0, multiChunkBase, fullBitmap);
            HttpClient http = newPlainHttpClient();
            try {
                int port = originServer.startDedicatedListener().getPort();
                String baseHttp = "http://127.0.0.1:" + port;

                TestSubConfig subCfg = new TestSubConfig();
                subCfg.clusterId = "mctg";
                subCfg.serverId = "chunk-srv";
                subCfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH;
                subCfg.tunnelSharedSecret = secret;
                CountDownLatch authed = new CountDownLatch(1);
                try (SubServerTunnelService tunnel = new SubServerTunnelService(subCfg, id, store, "test-chunk")) {
                    tunnel.setOnAuthenticatedListener((u, r) -> authed.countDown());
                    tunnel.start();
                    assertTrue(authed.await(5, TimeUnit.SECONDS));

                    String basePath = CdnUrlSchema.basePath(id, dimKey, 0, 0, multiChunkBase.hash64());
                    HttpResponse<byte[]> resp = http.send(
                            HttpRequest.newBuilder(URI.create(baseHttp + basePath + "?auth_key=huawei-sig"))
                                    .header("Range", "bytes=0-1023")
                                    .GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, resp.statusCode());
                    assertEquals("none", resp.headers().firstValue("Accept-Ranges").orElse(""));
                    assertArrayEquals(multiChunkBase.wireBytes(), resp.body());

                    long settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (registry.globalInFlightBytes() != 0L && System.nanoTime() < settleDeadline) {
                        Thread.sleep(10);
                    }
                    assertEquals(0L, registry.globalInFlightBytes(),
                            "Global in-flight byte budget must return to 0 after HTTP response write completes");
                }

                // 3. Controlled WS backend: verify (a) per-server byte budget overload -> 503 Retry-After: 1 + BlobCancel,
                //    (b) HTTP client disconnect -> immediate BlobCancel, and (c) origin timeout -> 503 + BlobCancel!
                CdnIdentity ctrlId = new CdnIdentity("mctg", "ctrl-srv", "world-ctrl", 1L, "abcdef0123456789", 22);
                URI wsUri = URI.create("ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH);

                CountDownLatch ctrlAcked = new CountDownLatch(1);
                ConcurrentHashMap<Long, TunnelWireCodec.BlobReq> receivedReqs = new ConcurrentHashMap<>();
                ConcurrentHashMap<Long, CountDownLatch> cancelLatches = new ConcurrentHashMap<>();
                CountDownLatch firstBudgetReqLatch = new CountDownLatch(1);
                CountDownLatch secondBudgetReqLatch = new CountDownLatch(1);
                CountDownLatch disconnectReqLatch = new CountDownLatch(1);
                CountDownLatch timeoutReqLatch = new CountDownLatch(1);
                AtomicInteger reqOrder = new AtomicInteger(0);
                long[] reqIdsByStep = new long[4];

                WebSocket ws = http.newWebSocketBuilder().buildAsync(wsUri, new WebSocket.Listener() {
                    private final ByteArrayOutputStream acc = new ByteArrayOutputStream();

                    @Override
                    public void onOpen(WebSocket w) {
                        long now = Instant.now().getEpochSecond();
                        String nonce = TunnelWireCodec.randomNonce(16);
                        String mac = TunnelWireCodec.computeHelloHmacHex(secretBytes, ctrlId, now, nonce);
                        w.sendBinary(ByteBuffer.wrap(TunnelWireCodec.encode(
                                new TunnelWireCodec.HelloAuth(ctrlId, now, nonce, mac))), true);
                        w.request(1);
                    }

                    @Override
                    public CompletionStage<?> onBinary(WebSocket w, ByteBuffer data, boolean last) {
                        byte[] b = new byte[data.remaining()];
                        data.get(b);
                        acc.writeBytes(b);
                        if (last) {
                            TunnelWireCodec.Frame f = TunnelWireCodec.decode(acc.toByteArray());
                            acc.reset();
                            if (f instanceof TunnelWireCodec.HelloAck ack && ack.accepted()) {
                                ctrlAcked.countDown();
                            } else if (f instanceof TunnelWireCodec.BlobReq req) {
                                int step = reqOrder.getAndIncrement();
                                reqIdsByStep[step] = req.requestId();
                                receivedReqs.put(req.requestId(), req);
                                cancelLatches.computeIfAbsent(req.requestId(), ignored -> new CountDownLatch(1));
                                // Send ONLY chunk #0 (256 KiB out of ~700 KiB) and hold!
                                byte[] slice0 = Arrays.copyOfRange(
                                        multiChunkBase.wireBytes(), 0, TunnelWireCodec.BLOB_CHUNK_BYTES);
                                var chunk0 = new TunnelWireCodec.BlobChunk(
                                        req.requestId(), req.hash64(), multiChunkBase.wireBytes().length,
                                        0, 0, false, slice0);
                                synchronized (w) {
                                    w.sendBinary(ByteBuffer.wrap(TunnelWireCodec.encode(chunk0)), true).join();
                                }
                                if (step == 0) firstBudgetReqLatch.countDown();
                                else if (step == 1) secondBudgetReqLatch.countDown();
                                else if (step == 2) disconnectReqLatch.countDown();
                                else if (step == 3) timeoutReqLatch.countDown();
                            } else if (f instanceof TunnelWireCodec.BlobCancel cancel) {
                                cancelLatches.computeIfAbsent(cancel.requestId(), ignored -> new CountDownLatch(1))
                                        .countDown();
                            }
                        }
                        w.request(1);
                        return null;
                    }
                }).join();

                try {
                    assertTrue(ctrlAcked.await(3, TimeUnit.SECONDS));

                    // (a) Byte budget overload: cap per-server budget to allow 1 x ~700 KiB Base, NOT 2 concurrent!
                    int blobLen = multiChunkBase.wireBytes().length;
                    cfg.perServerMaxInFlightOriginBytes = blobLen + 32_768L;

                    V22Codec.EncodedBlob secondLargeBase = buildLargeIncompressibleBase(680_000, 1, 0);
                    String urlBase1 = baseHttp + CdnUrlSchema.basePath(ctrlId, dimKey, 0, 0, multiChunkBase.hash64());
                    String urlBase2 = baseHttp + CdnUrlSchema.basePath(ctrlId, dimKey, 1, 0, secondLargeBase.hash64());
                    // Wait — chunk0 uses multiChunkBase header, so for step 1 send matching secondLargeBase chunk0?
                    // Even simpler: if cfg.perServerMaxInFlightOriginBytes = blobLen + 32_768L, step 0 holds blobLen bytes in assembly!
                    // When urlBase2 arrives, step 1 doesn't even need a different blob if we pull region (1, 0) with multiChunkBase.hash64()!
                    // (V22Codec header only checks kind + hash64, not regionX/Z!)
                    String urlBase2SameHash = baseHttp + CdnUrlSchema.basePath(ctrlId, dimKey, 1, 0, multiChunkBase.hash64());

                    CompletableFuture<HttpResponse<byte[]>> heldPull1 = http.sendAsync(
                            HttpRequest.newBuilder(URI.create(urlBase1)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertTrue(firstBudgetReqLatch.await(3, TimeUnit.SECONDS));
                    long waitBudgetHold = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (registry.globalInFlightBytes() < blobLen && System.nanoTime() < waitBudgetHold) {
                        Thread.sleep(10);
                    }
                    assertEquals(blobLen, registry.globalInFlightBytes());

                    // Concurrent 2nd ~700 KiB pull exceeds perServerMaxInFlightOriginBytes -> fast 503 Retry-After: 1 + BlobCancel!
                    HttpResponse<byte[]> overloadedPull2 = http.send(
                            HttpRequest.newBuilder(URI.create(urlBase2SameHash)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertTrue(secondBudgetReqLatch.await(3, TimeUnit.SECONDS));
                    assertEquals(503, overloadedPull2.statusCode());
                    assertEquals("1", overloadedPull2.headers().firstValue("Retry-After").orElse(""));
                    assertEquals("no-store", overloadedPull2.headers().firstValue("Cache-Control").orElse(""));
                    assertTrue(cancelLatches.get(reqIdsByStep[1]).await(3, TimeUnit.SECONDS),
                            "Byte-budget rejection MUST immediately send BlobCancel(reqId) to sub-server!");

                    // Finish remaining chunks for heldPull1 -> succeeds with 200 OK & frees budget!
                    long reqId0 = reqIdsByStep[0];
                    sendRemainingChunksOverWs(ws, reqId0, multiChunkBase.hash64(), multiChunkBase.wireBytes());
                    HttpResponse<byte[]> donePull1 = heldPull1.get(5, TimeUnit.SECONDS);
                    assertEquals(200, donePull1.statusCode());
                    assertArrayEquals(multiChunkBase.wireBytes(), donePull1.body());
                    cfg.perServerMaxInFlightOriginBytes = BridgeConfig.DEFAULT_PER_SERVER_MAX_INFLIGHT_ORIGIN_BYTES;

                    // (b) HTTP client disconnect mid-pull -> Bridge immediately sends BlobCancel(reqId) & frees budget!
                    String path3 = CdnUrlSchema.basePath(ctrlId, dimKey, 2, 0, multiChunkBase.hash64());
                    try (java.net.Socket rawHttp = new java.net.Socket("127.0.0.1", port)) {
                        String rawGet = "GET " + path3 + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n";
                        rawHttp.getOutputStream().write(rawGet.getBytes(StandardCharsets.US_ASCII));
                        rawHttp.getOutputStream().flush();
                        assertTrue(disconnectReqLatch.await(3, TimeUnit.SECONDS));
                    } // Closes TCP socket immediately while pull is waiting for Chunks 1..2!
                    assertTrue(cancelLatches.get(reqIdsByStep[2]).await(3, TimeUnit.SECONDS),
                            "HTTP client disconnect MUST immediately send BlobCancel(reqId) over WS tunnel!");
                    long freeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (registry.globalInFlightBytes() != 0L && System.nanoTime() < freeDeadline) {
                        Thread.sleep(10);
                    }
                    assertEquals(0L, registry.globalInFlightBytes());

                    // (c) Origin pull timeout -> Bridge sweeps expired request, returns 503 Retry-After: 1, and sends BlobCancel(reqId)!
                    registry.originPullTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(150);
                    String urlBase4 = baseHttp + CdnUrlSchema.basePath(ctrlId, dimKey, 3, 0, multiChunkBase.hash64());
                    CompletableFuture<HttpResponse<String>> timedOutFut = http.sendAsync(
                            HttpRequest.newBuilder(URI.create(urlBase4)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertTrue(timeoutReqLatch.await(3, TimeUnit.SECONDS));
                    // Trigger sweeper past 150ms deadline
                    Thread.sleep(200);
                    registry.sweepExpiredPendingRequests();
                    HttpResponse<String> timedOutResp = timedOutFut.get(3, TimeUnit.SECONDS);
                    assertEquals(503, timedOutResp.statusCode());
                    assertEquals("1", timedOutResp.headers().firstValue("Retry-After").orElse(""));
                    assertEquals("no-store", timedOutResp.headers().firstValue("Cache-Control").orElse(""));
                    assertTrue(cancelLatches.get(reqIdsByStep[3]).await(3, TimeUnit.SECONDS),
                            "Origin pull timeout MUST immediately send BlobCancel(reqId) to sub-server!");
                    assertEquals(0L, registry.globalInFlightBytes());
                } finally {
                    try { ws.abort(); } catch (RuntimeException ignored) {}
                }
            } finally {
                http.shutdownNow();
            }
        } finally {
            originServer.close();
            sched.shutdownNow();
        }
    }

    @Test
    void trustedOriginSecretExemptsCdnNodesFromPerIp429RateLimiterAndSlowSocketBackpressures(
            @TempDir Path tempDir) throws Exception {
        String secret = "perip-cdn-secret-0123456789abcdef";
        BridgeConfig cfg = new BridgeConfig();
        cfg.clusterId = "mctg";
        cfg.tunnelSharedSecret = secret;
        cfg.dedicatedOriginHost = "127.0.0.1";
        cfg.dedicatedOriginPort = 0;
        cfg.perIpRateBytesPerSec = 2_048L; // 2 KiB/s -> burst = 64 KiB

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        SubServerRegistry registry = new SubServerRegistry(cfg, sched);
        BridgeOriginServer originServer = new BridgeOriginServer(cfg, registry);
        originServer.writeLowWaterMarkBytes = 8 * 1024;
        originServer.writeHighWaterMarkBytes = 16 * 1024;

        CdnIdentity id = new CdnIdentity("mctg", "perip-1", "world-pip", 1L, "0123456789abcdef", 22);
        String dimKey = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");
        V22Codec.EncodedBlob base100k = buildLargeIncompressibleBase(100_000);
        assertTrue(base100k.wireBytes().length > 64 * 1024);
        long[] bitmap = new long[]{-1L, -1L, -1L, -1L};

        try (V22RegionStore store = new V22RegionStore(tempDir.resolve("store"), 600L)) {
            store.putBaseDirect(dimKey, 0, 0, base100k, bitmap);
            HttpClient http = newPlainHttpClient();
            try {
                int port = originServer.startDedicatedListener().getPort();
                String baseHttp = "http://127.0.0.1:" + port;

                TestSubConfig subCfg = new TestSubConfig();
                subCfg.clusterId = "mctg";
                subCfg.serverId = "perip-1";
                subCfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + BridgeOriginHttpHandler.TUNNEL_PATH;
                subCfg.tunnelSharedSecret = secret;
                CountDownLatch authed = new CountDownLatch(1);
                try (SubServerTunnelService tunnel = new SubServerTunnelService(subCfg, id, store, "test-perip")) {
                    tunnel.setOnAuthenticatedListener((u, r) -> authed.countDown());
                    tunnel.start();
                    assertTrue(authed.await(5, TimeUnit.SECONDS));

                    String basePath = CdnUrlSchema.basePath(id, dimKey, 0, 0, base100k.hash64());
                    String url = baseHttp + basePath;

                    // 1. Untrusted direct mode (originSecret == ""): 1st >64 KiB pull overdrafts (200 OK),
                    //    2nd immediate pull from same IP is throttled with 429 Too Many Requests + no-store!
                    HttpResponse<byte[]> untrusted1 = http.send(
                            HttpRequest.newBuilder(URI.create(url)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, untrusted1.statusCode());

                    HttpResponse<String> untrusted2 = http.send(
                            HttpRequest.newBuilder(URI.create(url)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(429, untrusted2.statusCode(),
                            "Untrusted direct IP exceeding per-IP rate bucket MUST receive 429 Too Many Requests");
                    assertEquals("1", untrusted2.headers().firstValue("Retry-After").orElse(""));
                    assertEquals("no-store", untrusted2.headers().firstValue("Cache-Control").orElse(""));

                    // 2. Enable originSecret (Huawei Cloud CDN custom header):
                    //    - Missing/wrong X-MCTG-Origin-Secret -> 403 Forbidden + no-store
                    //    - Valid X-MCTG-Origin-Secret from the EXACT SAME IP (even while bucket is in debt!)
                    //      bypasses per-IP rate limiting completely -> 8 consecutive pulls all return 200 OK!
                    cfg.originSecret = "huawei-cdn-origin-secret-2026";

                    HttpResponse<String> wrongSec = http.send(
                            HttpRequest.newBuilder(URI.create(url))
                                    .header(BridgeOriginHttpHandler.HEADER_ORIGIN_SECRET, "wrong-secret")
                                    .GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(403, wrongSec.statusCode());
                    assertEquals("no-store", wrongSec.headers().firstValue("Cache-Control").orElse(""));

                    for (int i = 0; i < 8; i++) {
                        HttpResponse<byte[]> trustedPull = http.send(
                                HttpRequest.newBuilder(URI.create(url + "?cdn_seq=" + i))
                                        .header(BridgeOriginHttpHandler.HEADER_ORIGIN_SECRET, "huawei-cdn-origin-secret-2026")
                                        .GET().build(),
                                HttpResponse.BodyHandlers.ofByteArray());
                        assertEquals(200, trustedPull.statusCode(),
                                "Trusted CDN origin pull #" + i + " MUST bypass per-IP 429 rate bucket");
                        assertArrayEquals(base100k.wireBytes(), trustedPull.body());
                    }

                    // 3. Slow pipelining TCP client hitting WRITE_BUFFER_WATER_MARK (!channel.isWritable())
                    //    drains cleanly once socket reads resume without leaking globalInFlightBytes!
                    try (java.net.Socket slowSock = new java.net.Socket()) {
                        slowSock.setReceiveBufferSize(8 * 1024);
                        slowSock.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
                        slowSock.setSoTimeout(5_000);
                        String reqText = "GET " + basePath + " HTTP/1.1\r\n"
                                + "Host: 127.0.0.1\r\n"
                                + BridgeOriginHttpHandler.HEADER_ORIGIN_SECRET + ": huawei-cdn-origin-secret-2026\r\n"
                                + "Connection: close\r\n\r\n";
                        slowSock.getOutputStream().write(reqText.getBytes(StandardCharsets.US_ASCII));
                        slowSock.getOutputStream().flush();
                        byte[] drained = slowSock.getInputStream().readAllBytes();
                        assertTrue(drained.length > base100k.wireBytes().length);
                    }
                    long drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (registry.globalInFlightBytes() != 0L && System.nanoTime() < drainDeadline) {
                        Thread.sleep(10);
                    }
                    assertEquals(0L, registry.globalInFlightBytes());
                }
            } finally {
                http.shutdownNow();
            }
        } finally {
            originServer.close();
            sched.shutdownNow();
        }
    }

    private static void sendRemainingChunksOverWs(
            WebSocket ws, long reqId, long hash64, byte[] fullWire) {
        int chunkIdx = 1;
        for (int off = TunnelWireCodec.BLOB_CHUNK_BYTES; off < fullWire.length;
             off += TunnelWireCodec.BLOB_CHUNK_BYTES, chunkIdx++) {
            int len = Math.min(TunnelWireCodec.BLOB_CHUNK_BYTES, fullWire.length - off);
            boolean isLast = (off + len == fullWire.length);
            byte[] slice = Arrays.copyOfRange(fullWire, off, off + len);
            var ch = new TunnelWireCodec.BlobChunk(reqId, hash64, fullWire.length, chunkIdx, off, isLast, slice);
            synchronized (ws) {
                ws.sendBinary(ByteBuffer.wrap(TunnelWireCodec.encode(ch)), true).join();
            }
        }
    }

    private static V22Codec.EncodedBlob buildLargeIncompressibleBase(int minWireBytes) {
        return buildLargeIncompressibleBase(minWireBytes, 0, 0);
    }

    private static V22Codec.EncodedBlob buildLargeIncompressibleBase(int minWireBytes, int rx, int rz) {
        IdentityDictionary dict = new IdentityDictionary();
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        java.util.Random rng = new java.util.Random(0x7E57_B10BL ^ ((long) rx << 16) ^ rz);
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        int colsNeeded = Math.clamp((minWireBytes / 4096) + 2, 1, 256);
        int secsPerCol = Math.max(1, (minWireBytes / (colsNeeded * 4096)) + 1);
        for (int idx = 0; idx < colsNeeded; idx++) {
            bitmap[idx >>> 6] |= (1L << (idx & 63));
            List<V22Codec.EncodedSection> secs = new ArrayList<>(secsPerCol);
            for (int sy = 0; sy < secsPerCol; sy++) {
                byte[] bl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
                byte[] sl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
                rng.nextBytes(bl);
                rng.nextBytes(sl);
                secs.add(V22Codec.packSection(sy, (String[]) null, "minecraft:air"::equals, s -> s, biomes, bl, sl, dict));
            }
            cols[idx] = new V22Codec.BaseColumn(secs);
        }
        return V22Codec.encodeBase(new V22Codec.BasePayload(rx, rz, -4, 31, true, bitmap, dict.entries(), cols), 1);
    }
}
