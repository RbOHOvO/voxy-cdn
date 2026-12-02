package dev.vox.lss.common.cdn;

import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.common.wire.WireFormatException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression tests for {@code S-P0-3} ({@link CdnUrlSchema} safe query-string stripping)
 * and {@code S-P0-4} ({@link TunnelWireCodec} {@code 256 KiB} {@code BlobChunk} + {@code BlobCancel}
 * framing, zero-secondary-copy header writers, {@link SubServerTunnelService} streaming slicing,
 * {@code Heartbeat} priority preemption between slices, pre-read {@code Files.size} quota gating,
 * and immediate {@code BlobCancel} mid-stream abort).
 */
class CdnUrlSchemaAndTunnelHardeningTest {

    private static final String DIM_OVERWORLD = CdnUrlSchema.encodeDimensionKey("minecraft:overworld");

    private static final class TestSubConfig extends MctgSubServerConfig {
        @Override
        public String toYaml() {
            StringBuilder sb = new StringBuilder();
            appendBaseYaml(sb);
            return sb.toString();
        }
    }

    @Test
    void cdnUrlSchemaStripsQueryStringsSafelyWhileRejectingFragmentsTraversalAndControlChars() {
        CdnIdentity id = new CdnIdentity("mctg", "survival-1", "world-uuid-q", 4L, "0123456789abcdef");
        long baseHash = 0xCAFE_BABE_1234_5678L;
        long deltaHash = 0xDEAD_BEEF_8765_4321L;
        String basePath = CdnUrlSchema.basePath(id, "minecraft:overworld", -2, 7, baseHash);
        String deltaPath = CdnUrlSchema.deltaPath(id, "minecraft:the_nether", -31, 113, deltaHash);

        // 1. Huawei Cloud CDN Type-A/B/C auth queries, empty '?', and probe parameters parse cleanly
        assertEquals(new CdnUrlSchema.HealthRoute(),
                CdnUrlSchema.parse("/v22/health?probe=huawei&ts=1700000000").orElseThrow());
        assertEquals(new CdnUrlSchema.HealthRoute(),
                CdnUrlSchema.parse("/v22/health?").orElseThrow());

        var parsedBase = assertInstanceOf(CdnUrlSchema.BaseRoute.class,
                CdnUrlSchema.parse(basePath + "?auth_key=1700000000-0-0-deadbeef&edge=cn-east-3").orElseThrow());
        assertEquals("mctg", parsedBase.clusterId());
        assertEquals("survival-1", parsedBase.serverId());
        assertEquals(-2, parsedBase.regionX());
        assertEquals(7, parsedBase.regionZ());
        assertEquals(baseHash, parsedBase.hash64());
        assertEquals(Xxh3Hash64.toHex16(baseHash), parsedBase.hashHex16());

        var parsedDelta = assertInstanceOf(CdnUrlSchema.DeltaRoute.class,
                CdnUrlSchema.parse(deltaPath + "?sign=abcdef&t=65ab12cd&path=/mirror/a..b").orElseThrow());
        assertEquals(-31, parsedDelta.chunkX());
        assertEquals(113, parsedDelta.chunkZ());
        assertEquals(deltaHash, parsedDelta.hash64());
        assertEquals(Xxh3Hash64.toHex16(deltaHash), parsedDelta.hashHex16());

        // 2. Fragments (#), control chars, whitespace, non-ASCII, path '..', backslashes MUST still be rejected
        assertTrue(CdnUrlSchema.parse(basePath + "#frag").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?auth=1#frag").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?auth=1\r\nX-Injected:1").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?auth=1 with space").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?auth=\u0000").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?auth=\u007F").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?auth=非ASCII").isEmpty());
        assertTrue(CdnUrlSchema.parse("/v22/../v22/health?probe=1").isEmpty());
        assertTrue(CdnUrlSchema.parse("/v22/health\\bad?probe=1").isEmpty());
        assertTrue(CdnUrlSchema.parse("?onlyquery=1").isEmpty());
        assertTrue(CdnUrlSchema.parse(basePath + "?" + "a".repeat(5000)).isEmpty());
    }

    @Test
    void tunnelWireCodecBlobChunkBlobCancelAndZeroCopyHeaderParity() {
        byte[] samplePayload = new byte[600_000];
        new Random(0x22C0DEC0L).nextBytes(samplePayload);
        long reqId = 0x55AA_1122_3344_7788L;
        long hash64 = 0x1122_3344_5566_7788L;

        // 1. BlobCancel round-trip & slice decode
        var cancel = new TunnelWireCodec.BlobCancel(reqId);
        byte[] cancelWire = TunnelWireCodec.encode(cancel);
        assertEquals(10, cancelWire.length);
        assertEquals(cancel, TunnelWireCodec.decode(cancelWire));

        byte[] paddedCancel = new byte[30];
        System.arraycopy(cancelWire, 0, paddedCancel, 7, cancelWire.length);
        assertEquals(cancel, TunnelWireCodec.decode(paddedCancel, 7, cancelWire.length));

        // 2. BlobChunk 256 KiB slicing + byte-for-byte parity with writeBlobChunkHeader
        long expectedFramedSum = TunnelWireCodec.computeTotalChunkedFrameBytes(samplePayload.length);
        long actualFramedSum = 0L;
        byte[] reassembled = new byte[samplePayload.length];
        int chunkIdx = 0;
        for (int off = 0; off < samplePayload.length; off += TunnelWireCodec.BLOB_CHUNK_BYTES, chunkIdx++) {
            int len = Math.min(TunnelWireCodec.BLOB_CHUNK_BYTES, samplePayload.length - off);
            boolean isLast = (off + len == samplePayload.length);
            byte[] slice = Arrays.copyOfRange(samplePayload, off, off + len);

            var chunkRecord = new TunnelWireCodec.BlobChunk(
                    reqId, hash64, samplePayload.length, chunkIdx, off, isLast, slice);
            byte[] encodedViaRecord = TunnelWireCodec.encode(chunkRecord);

            int hdrSize = TunnelWireCodec.blobChunkHeaderSize(samplePayload.length, chunkIdx, off, len);
            byte[] zeroCopyFrame = new byte[hdrSize + len];
            int afterHdr = TunnelWireCodec.writeBlobChunkHeader(
                    zeroCopyFrame, 0, reqId, hash64, samplePayload.length, chunkIdx, off, isLast, len);
            assertEquals(hdrSize, afterHdr);
            System.arraycopy(slice, 0, zeroCopyFrame, hdrSize, len);

            assertArrayEquals(encodedViaRecord, zeroCopyFrame,
                    "writeBlobChunkHeader must produce bit-identical bytes to TunnelWireCodec.encode");
            actualFramedSum += zeroCopyFrame.length;

            var decoded = assertInstanceOf(TunnelWireCodec.BlobChunk.class, TunnelWireCodec.decode(zeroCopyFrame));
            assertEquals(reqId, decoded.requestId());
            assertEquals(hash64, decoded.hash64());
            assertEquals(samplePayload.length, decoded.totalLength());
            assertEquals(chunkIdx, decoded.chunkIndex());
            assertEquals(off, decoded.byteOffset());
            assertEquals(isLast, decoded.isLast());
            assertArrayEquals(slice, decoded.chunkBytes());
            System.arraycopy(decoded.chunkBytes(), 0, reassembled, decoded.byteOffset(), decoded.chunkBytes().length);
        }
        assertEquals(3, chunkIdx);
        assertEquals(expectedFramedSum, actualFramedSum);
        assertArrayEquals(samplePayload, reassembled);

        // 3. writeBlobRespHeader parity
        byte[] smallResp = Arrays.copyOf(samplePayload, 4096);
        byte[] expectedResp = TunnelWireCodec.encode(new TunnelWireCodec.BlobResp(reqId, hash64, smallResp));
        int respHdr = TunnelWireCodec.blobRespHeaderSize(smallResp.length);
        byte[] directResp = new byte[TunnelWireCodec.blobRespEncodedSize(smallResp.length)];
        assertEquals(respHdr, TunnelWireCodec.writeBlobRespHeader(directResp, 0, reqId, hash64, smallResp.length));
        System.arraycopy(smallResp, 0, directResp, respHdr, smallResp.length);
        assertArrayEquals(expectedResp, directResp);

        // 4. Invalid BlobChunk boundary checks
        assertThrows(IllegalArgumentException.class, () -> new TunnelWireCodec.BlobChunk(
                1L, 0L, 100, 0, 0, true, new byte[100])); // zero hash
        assertThrows(IllegalArgumentException.class, () -> new TunnelWireCodec.BlobChunk(
                1L, hash64, 100, 0, 0, true, new byte[50])); // isLast=true before totalLength
        assertThrows(IllegalArgumentException.class, () -> new TunnelWireCodec.BlobChunk(
                1L, hash64, 100, 0, 0, false, new byte[100])); // isLast=false at totalLength
        assertThrows(IllegalArgumentException.class, () -> new TunnelWireCodec.BlobChunk(
                1L, hash64, 500_000, 0, 0, false, new byte[TunnelWireCodec.BLOB_CHUNK_BYTES + 1])); // > 256 KiB
        assertThrows(WireFormatException.class, () -> TunnelWireCodec.decode(new byte[]{22, 99, 0}));
    }

    @Test
    void subServerTunnelStreams256KiBSlicesPreemptsHeartbeatAndAbortsImmediatelyOnBlobCancel(
            @TempDir Path tempDir) throws Exception {
        String secretStr = "0123456789abcdef_chunk_cancel_sec";
        byte[] secretBytes = secretStr.getBytes(StandardCharsets.UTF_8);
        CdnIdentity id = new CdnIdentity("mctg", "surv-chunk", "world-chunk", 1L, "0123456789abcdef");

        // Build an incompressible > 650 KiB .v22r Base (3 slices: 256 KiB + 256 KiB + remainder)
        V22Codec.EncodedBlob largeBase = buildIncompressibleBaseBlob(700_000);
        assertTrue(largeBase.wireBytes().length > 2 * TunnelWireCodec.BLOB_CHUNK_BYTES,
                "Test Base must span >= 3 chunks (got " + largeBase.wireBytes().length + " B)");
        long[] bitmap = new long[]{-1L, -1L, -1L, -1L};

        try (V22RegionStore store = V22RegionStore.open(tempDir.resolve("store"), id, 600L);
             ServerSocket mockBridge = new ServerSocket()) {
            store.putBaseDirect(DIM_OVERWORLD, 0, 0, largeBase, bitmap);

            mockBridge.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = mockBridge.getLocalPort();

            CompletableFuture<Socket> bridgeSockFut = new CompletableFuture<>();
            Thread acceptThread = new Thread(() -> {
                try {
                    Socket sock = mockBridge.accept();
                    sock.setSoTimeout(5_000);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();
                    performServerWsHandshake(in, out);
                    var hello = (TunnelWireCodec.HelloAuth) TunnelWireCodec.decode(readMaskedWsBinaryFrame(in));
                    String ackNonce = TunnelWireCodec.randomNonce(16);
                    String ackMac = TunnelWireCodec.computeHelloAckHmacHex(
                            secretBytes, hello.identity(), hello.nonce(), ackNonce, true, "http://cdn.local", true);
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, "http://cdn.local", true)));
                    bridgeSockFut.complete(sock);
                } catch (Throwable t) {
                    bridgeSockFut.completeExceptionally(t);
                }
            });
            acceptThread.setDaemon(true);
            acceptThread.start();

            TestSubConfig cfg = new TestSubConfig();
            cfg.enabled = true;
            cfg.clusterId = "mctg";
            cfg.serverId = "surv-chunk";
            cfg.bridgeTunnelUrl = "ws://127.0.0.1:" + port + SubServerTunnelService.TUNNEL_PATH;
            cfg.tunnelSharedSecret = secretStr;

            CountDownLatch authed = new CountDownLatch(1);
            try (SubServerTunnelService tunnel = new SubServerTunnelService(
                    cfg, id, store, "test-chunk", System::nanoTime, TimeUnit.SECONDS.toNanos(45))) {
                tunnel.setOnAuthenticatedListener((u, r) -> authed.countDown());
                tunnel.start();
                assertTrue(authed.await(5, TimeUnit.SECONDS));

                try (Socket sock = bridgeSockFut.get(5, TimeUnit.SECONDS)) {
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();
                    SubServerTunnelService.ConnectionState conn = tunnel.activeConnectionForTest();
                    assertNotNull(conn);

                    // A) Heartbeat preemption mid-stream: inject Heartbeat right after chunk #0 finishes!
                    long expectedHbTs = 1_777_888_999L;
                    conn.afterChunkSentHookForTest = (rId, chunkIdx) -> {
                        if (rId == 901L && chunkIdx == 0) {
                            conn.sendFrame(new TunnelWireCodec.Heartbeat(expectedHbTs), null);
                        }
                    };

                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(901L, V22Codec.KIND_BASE, DIM_OVERWORLD, 0, 0, largeBase.hash64())));

                    List<TunnelWireCodec.Frame> req901Frames = new ArrayList<>();
                    int hbPosition = -1;
                    byte[] assembled = new byte[largeBase.wireBytes().length];
                    while (true) {
                        TunnelWireCodec.Frame f = TunnelWireCodec.decode(readMaskedWsBinaryFrame(in));
                        req901Frames.add(f);
                        if (f instanceof TunnelWireCodec.Heartbeat hb && hb.epochMillis() == expectedHbTs) {
                            hbPosition = req901Frames.size() - 1;
                        } else if (f instanceof TunnelWireCodec.BlobChunk ch && ch.requestId() == 901L) {
                            assertTrue(ch.chunkBytes().length <= TunnelWireCodec.BLOB_CHUNK_BYTES);
                            System.arraycopy(ch.chunkBytes(), 0, assembled, ch.byteOffset(), ch.chunkBytes().length);
                            if (ch.isLast()) {
                                break;
                            }
                        }
                    }
                    conn.afterChunkSentHookForTest = null;
                    assertArrayEquals(largeBase.wireBytes(), assembled);
                    assertEquals(1, hbPosition,
                            "Priority Heartbeat queued after Chunk 0 MUST transmit immediately at index 1 ahead of Chunk 1!");
                    assertEquals(0L, conn.pendingBytes.get());
                    assertTrue(conn.activeStreams.isEmpty());

                    // B) Immediate BlobCancel(902L) abort after Chunk 0: remaining slices MUST NOT be sent
                    //    and pendingBytes quota MUST return cleanly to 0!
                    CountDownLatch chunk0Sent = new CountDownLatch(1);
                    CountDownLatch allowNextChunkRead = new CountDownLatch(1);
                    AtomicInteger chunksObservedFor902 = new AtomicInteger();
                    conn.afterChunkSentHookForTest = (rId, chunkIdx) -> {
                        if (rId == 902L && chunkIdx == 0) {
                            chunk0Sent.countDown();
                            try {
                                allowNextChunkRead.await(3, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    };

                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(902L, V22Codec.KIND_BASE, DIM_OVERWORLD, 0, 0, largeBase.hash64())));
                    assertTrue(chunk0Sent.await(3, TimeUnit.SECONDS));

                    // Send BlobCancel(902L) from Bridge while paused after Chunk 0, wait until cancelled, then release hook
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(new TunnelWireCodec.BlobCancel(902L)));
                    long cancelWaitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!conn.isCancelled(902L) && System.nanoTime() < cancelWaitDeadline) {
                        Thread.sleep(10);
                    }
                    assertTrue(conn.isCancelled(902L), "SubServerTunnelService must record BlobCancel(902L)");
                    allowNextChunkRead.countDown();
                    conn.afterChunkSentHookForTest = null;

                    // Send a follow-up Heartbeat/BlobNotFound probe (req 903L missing) to flush wire and prove 902L stopped at chunk 0!
                    writeUnmaskedWsBinaryFrame(out, TunnelWireCodec.encode(
                            new TunnelWireCodec.BlobReq(903L, V22Codec.KIND_DELTA, DIM_OVERWORLD, 5, 5, 0x9999L)));
                    while (true) {
                        TunnelWireCodec.Frame f = TunnelWireCodec.decode(readMaskedWsBinaryFrame(in));
                        if (f instanceof TunnelWireCodec.BlobChunk ch && ch.requestId() == 902L) {
                            chunksObservedFor902.incrementAndGet();
                        } else if (f instanceof TunnelWireCodec.BlobNotFound nf && nf.requestId() == 903L) {
                            break;
                        }
                    }
                    assertEquals(1, chunksObservedFor902.get(),
                            "Cancelled stream 902L MUST abort immediately after Chunk 0 without transmitting Chunks 1..2!");
                    assertEquals(0L, conn.pendingBytes.get(), "pendingBytes quota must be 0 after BlobCancel!");
                    assertTrue(conn.activeStreams.isEmpty(), "activeStreams must be empty after BlobCancel!");
                }
            }
        }
    }

    static V22Codec.EncodedBlob buildIncompressibleBaseBlob(int minTargetWireBytes) {
        IdentityDictionary dict = new IdentityDictionary();
        V22Codec.BaseColumn[] cols = new V22Codec.BaseColumn[V22Codec.COLUMNS_PER_BASE];
        long[] bitmap = new long[V22Codec.PRESENCE_BITMAP_LONGS];
        Random rng = new Random(0xA55E_B1E5L);
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        int sectionsPerCol = Math.max(1, (minTargetWireBytes / (256 * 4096)) + 1);
        for (int idx = 0; idx < 256; idx++) {
            bitmap[idx >>> 6] |= (1L << (idx & 63));
            List<V22Codec.EncodedSection> secs = new ArrayList<>(sectionsPerCol);
            for (int sy = 0; sy < sectionsPerCol; sy++) {
                byte[] bl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
                byte[] sl = new byte[V22Codec.LIGHT_ARRAY_BYTES];
                rng.nextBytes(bl);
                rng.nextBytes(sl);
                secs.add(V22Codec.packSection(sy, (String[]) null, "minecraft:air"::equals, s -> s, biomes, bl, sl, dict));
            }
            cols[idx] = new V22Codec.BaseColumn(Collections.unmodifiableList(secs));
        }
        return V22Codec.encodeBase(new V22Codec.BasePayload(0, 0, -4, 31, true, bitmap, dict.entries(), cols), 1);
    }

    private static void performServerWsHandshake(InputStream in, OutputStream out) throws Exception {
        ByteArrayOutputStream reqBuf = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) throw new IllegalStateException("EOF in WS handshake");
            reqBuf.write(b);
            if ((state == 0 && b == '\r') || (state == 1 && b == '\n')
                    || (state == 2 && b == '\r') || (state == 3 && b == '\n')) {
                state++;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        String req = reqBuf.toString(StandardCharsets.US_ASCII);
        String key = null;
        for (String line : req.split("\r\n")) {
            if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                key = line.substring(line.indexOf(':') + 1).trim();
                break;
            }
        }
        assertNotNull(key);
        byte[] sha1 = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
        String accept = Base64.getEncoder().encodeToString(sha1);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static byte[] readMaskedWsBinaryFrame(InputStream in) throws Exception {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) throw new IllegalStateException("EOF reading WS header");
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFFL);
        }
        byte[] mask = new byte[4];
        if (masked) {
            in.readNBytes(mask, 0, 4);
        }
        byte[] payload = in.readNBytes((int) len);
        if (payload.length != len) throw new IllegalStateException("Truncated WS frame");
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return payload;
    }

    private static void writeUnmaskedWsBinaryFrame(OutputStream out, byte[] payload) throws Exception {
        out.write(0x82);
        if (payload.length < 126) {
            out.write(payload.length);
        } else if (payload.length <= 65535) {
            out.write(126);
            out.write((payload.length >>> 8) & 0xFF);
            out.write(payload.length & 0xFF);
        } else {
            out.write(127);
            long len = payload.length;
            for (int i = 7; i >= 0; i--) {
                out.write((int) ((len >>> (8 * i)) & 0xFF));
            }
        }
        out.write(payload);
        out.flush();
    }
}
