package dev.vox.lss.velocity;

import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.SingleFlightCoalescer;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.TunnelWireCodec;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeadersFactory;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocket13FrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketFrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stateless v22 Netty HTTP/1.1 + WebSocket origin handler running on Bridge's dedicated worker pool.
 *
 * <ul>
 *   <li>{@code GET /v22/health} → {@code 200 OK} ({@code Accept-Ranges: none}, {@code Cache-Control: no-store})</li>
 *   <li>{@code GET} {@code .v22r} / {@code .v22c} → priority {@code X-MCTG-Origin-Secret} verification
 *       (exempting trusted CDN origin nodes from per-IP rate-bucket {@code 429}), active/authorized
 *       {@code CdnIdentity} scope check ({@code 503 Retry-After: 2} when tunnel not yet connected vs
 *       {@code 404 no-store} on stale identity / unauthorized server), {@code SingleFlightCoalescer} +
 *       concurrency &amp; byte-budget gates, {@code Accept-Ranges: none}, and {@code channel.isWritable()}
 *       outbound backpressure</li>
 *   <li>{@code WS /v22/tunnel} → 4 KiB pre-auth frame cap, absolute 15s handshake deadline,
 *       mutual HMAC {@code HelloAuth}/{@code HelloAck}, bidirectional {@code Heartbeat} + 60s
 *       post-auth read-idle zombie watchdog, {@code 256 KiB} {@code BlobChunk} zero-secondary-copy
 *       decoding, and immediate {@code BlobCancel} on timeout or HTTP client disconnect</li>
 * </ul>
 */
public final class BridgeOriginHttpHandler extends SimpleChannelInboundHandler<Object> {
    private static final Logger LOGGER = LoggerFactory.getLogger(BridgeOriginHttpHandler.class);

    public static final String TUNNEL_PATH = SubServerTunnelService.TUNNEL_PATH;
    public static final String HEADER_ORIGIN_SECRET = "X-MCTG-Origin-Secret";
    public static final String HEADER_ORIGIN_MARKER = "X-MCTG-Origin";

    private static final int MAX_PRE_AUTH_WS_FRAME_BYTES = TunnelWireCodec.PRE_AUTH_MAX_FRAME_BYTES;
    private static final int MAX_PIPELINED_RESPONSES = 32;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final byte[] OK_UTF8 = "ok".getBytes(StandardCharsets.UTF_8);

    private static final AsciiString HEADER_ORIGIN_SECRET_ASCII = AsciiString.cached(HEADER_ORIGIN_SECRET);
    private static final AsciiString HEADER_ORIGIN_MARKER_ASCII = AsciiString.cached(HEADER_ORIGIN_MARKER);
    private static final AsciiString ORIGIN_MARKER_VALUE = AsciiString.cached("1");
    private static final AsciiString CONTENT_OCTET_STREAM = AsciiString.cached("application/octet-stream");
    private static final AsciiString CONTENT_TEXT_UTF8 = AsciiString.cached("text/plain; charset=utf-8");
    private static final AsciiString CACHE_NO_STORE = AsciiString.cached("no-store");
    private static final AsciiString CACHE_IMMUTABLE = AsciiString.cached("public, max-age=31536000, immutable");

    private static final HttpHeadersFactory UNVALIDATED_HEADERS =
            DefaultHttpHeadersFactory.headersFactory().withValidation(false);
    private static final HttpHeadersFactory UNVALIDATED_TRAILERS =
            DefaultHttpHeadersFactory.trailersFactory().withValidation(false);

    private final class ResponseSlot {
        final boolean keepAlive;
        FullHttpResponse readyResponse;
        volatile Runnable onDisconnectCancel;
        SubServerRegistry.NamespaceState budgetNamespace;
        long heldOutboundBytes;
        final AtomicBoolean budgetReleased = new AtomicBoolean(false);

        ResponseSlot(boolean keepAlive) {
            this.keepAlive = keepAlive;
        }

        void bindOutboundBudget(SubServerRegistry.NamespaceState ns, long bytes) {
            this.budgetNamespace = ns;
            this.heldOutboundBytes = bytes;
        }

        void releaseOutboundBudgetOnce() {
            if (heldOutboundBytes > 0L && budgetReleased.compareAndSet(false, true)) {
                subServers.releaseOriginByteBudget(budgetNamespace, heldOutboundBytes);
            }
        }

        void discard() {
            Runnable cancel = this.onDisconnectCancel;
            this.onDisconnectCancel = null;
            if (cancel != null) {
                cancel.run();
            }
            if (readyResponse != null) {
                readyResponse.release();
                readyResponse = null;
            }
            releaseOutboundBudgetOnce();
        }
    }

    private final SubServerRegistry subServers;
    private final long preAuthHandshakeTimeoutMillis;
    private final long postAuthReadIdleMillis;

    private final Deque<ResponseSlot> responseQueue = new ArrayDeque<>();
    private boolean overflowClosing = false;
    private boolean flushScheduled = false;
    private SubServerRegistry.ConnectionSession authenticatedSession;
    private ScheduledFuture<?> preAuthDeadlineFuture;

    public BridgeOriginHttpHandler(BridgeConfig config, SubServerRegistry subServers) {
        this(config, subServers,
                BridgeOriginServer.DEFAULT_PRE_AUTH_HANDSHAKE_TIMEOUT_MS,
                BridgeOriginServer.DEFAULT_POST_AUTH_READ_IDLE_MS);
    }

    BridgeOriginHttpHandler(
            BridgeConfig config,
            SubServerRegistry subServers,
            long preAuthHandshakeTimeoutMillis,
            long postAuthReadIdleMillis) {
        this.subServers = subServers;
        this.preAuthHandshakeTimeoutMillis = Math.max(50L, preAuthHandshakeTimeoutMillis);
        this.postAuthReadIdleMillis = Math.max(50L, postAuthReadIdleMillis);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof FullHttpRequest req) {
            // S-P2-1: Verify X-MCTG-Origin-Secret FIRST so authenticated CDN origin nodes are
            // exempted from per-IP rate-bucket throttling (preventing false 429s on CDN PoP IPs).
            byte[] expectedSecret = subServers.effectiveOriginSecretUtf8();
            boolean secretConfigured = expectedSecret.length > 0;
            boolean secretMatched = false;
            if (secretConfigured) {
                String provided = req.headers().get(HEADER_ORIGIN_SECRET_ASCII);
                secretMatched = provided != null
                        && !provided.isEmpty()
                        && MessageDigest.isEqual(expectedSecret, provided.getBytes(StandardCharsets.UTF_8));
            }
            handleHttp(ctx, req, secretConfigured, secretConfigured && secretMatched);
        } else if (msg instanceof WebSocketFrame frame) {
            handleWebSocket(ctx, frame);
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (authenticatedSession == null) {
            synchronized (responseQueue) {
                if (!ctx.channel().isWritable()) {
                    if (ctx.channel().config().isAutoRead()) {
                        ctx.channel().config().setAutoRead(false);
                    }
                } else if (ctx.channel().isActive()) {
                    flushReadyHeadOnLoopLocked(ctx);
                }
            }
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
            armPreAuthHandshakeDeadline(ctx);
            return;
        }
        if (evt instanceof IdleStateEvent idle) {
            if (authenticatedSession == null) {
                ctx.close();
                return;
            }
            if (idle.state() == IdleState.READER_IDLE) {
                SubServerRegistry.ConnectionSession zombie = authenticatedSession;
                authenticatedSession = null;
                LOGGER.warn("vss-mctg: closing zombie backend tunnel for '{}' after {}ms read idle",
                        zombie.namespace.serverId, postAuthReadIdleMillis);
                subServers.unregisterTunnel(zombie);
                ctx.close();
                return;
            }
        }
        super.userEventTriggered(ctx, evt);
    }

    private void armPreAuthHandshakeDeadline(ChannelHandlerContext ctx) {
        cancelPreAuthDeadline();
        if (authenticatedSession != null || !ctx.channel().isActive()) {
            return;
        }
        preAuthDeadlineFuture = ctx.executor().schedule(() -> {
            if (authenticatedSession == null && ctx.channel().isActive()) {
                LOGGER.warn("vss-mctg: closing unauthenticated WS connection after {}ms handshake deadline",
                        preAuthHandshakeTimeoutMillis);
                ctx.close();
            }
        }, preAuthHandshakeTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    private void cancelPreAuthDeadline() {
        ScheduledFuture<?> f = preAuthDeadlineFuture;
        if (f != null) {
            f.cancel(false);
            preAuthDeadlineFuture = null;
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cancelPreAuthDeadline();
        synchronized (responseQueue) {
            flushScheduled = false;
            responseQueue.forEach(ResponseSlot::discard);
            responseQueue.clear();
        }
        if (authenticatedSession != null) {
            subServers.unregisterTunnel(authenticatedSession);
            authenticatedSession = null;
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ctx.close();
    }

    private ResponseSlot reserveResponseSlotOrEnqueueOverflow(ChannelHandlerContext ctx, boolean keepAlive) {
        synchronized (responseQueue) {
            if (overflowClosing) {
                return null;
            }
            if (responseQueue.size() >= MAX_PIPELINED_RESPONSES) {
                overflowClosing = true;
                ctx.channel().config().setAutoRead(false);
                ResponseSlot terminal = new ResponseSlot(false);
                FullHttpResponse tooMany = buildTextResponse(
                        HttpResponseStatus.TOO_MANY_REQUESTS, "Too many pipelined requests", CACHE_NO_STORE);
                tooMany.headers().set(HttpHeaderNames.RETRY_AFTER, "1");
                terminal.readyResponse = tooMany;
                responseQueue.addLast(terminal);
                scheduleOrFlushReadyHeadLocked(ctx);
                return null;
            }
            ResponseSlot slot = new ResponseSlot(keepAlive);
            responseQueue.addLast(slot);
            if (responseQueue.size() >= MAX_PIPELINED_RESPONSES || !ctx.channel().isWritable()) {
                ctx.channel().config().setAutoRead(false);
            }
            return slot;
        }
    }

    private void completeResponseSlot(ChannelHandlerContext ctx, ResponseSlot slot, FullHttpResponse resp) {
        slot.onDisconnectCancel = null;
        if (!ctx.channel().isActive()) {
            resp.release();
            slot.releaseOutboundBudgetOnce();
            synchronized (responseQueue) {
                if (responseQueue.remove(slot)) slot.discard();
            }
            return;
        }
        synchronized (responseQueue) {
            if (!ctx.channel().isActive() || !responseQueue.contains(slot)) {
                resp.release();
                slot.releaseOutboundBudgetOnce();
                if (responseQueue.remove(slot)) slot.discard();
                return;
            }
            slot.readyResponse = resp;
            scheduleOrFlushReadyHeadLocked(ctx);
        }
    }

    private void scheduleOrFlushReadyHeadLocked(ChannelHandlerContext ctx) {
        if (ctx.executor().inEventLoop()) {
            flushReadyHeadOnLoopLocked(ctx);
            return;
        }
        if (!flushScheduled) {
            flushScheduled = true;
            try {
                ctx.executor().execute(() -> {
                    synchronized (responseQueue) {
                        flushScheduled = false;
                        if (!ctx.channel().isActive()) {
                            responseQueue.forEach(ResponseSlot::discard);
                            responseQueue.clear();
                            return;
                        }
                        flushReadyHeadOnLoopLocked(ctx);
                    }
                });
            } catch (RejectedExecutionException closedLoop) {
                flushScheduled = false;
                responseQueue.forEach(ResponseSlot::discard);
                responseQueue.clear();
            }
        }
    }

    private void flushReadyHeadOnLoopLocked(ChannelHandlerContext ctx) {
        while (!responseQueue.isEmpty() && responseQueue.peekFirst().readyResponse != null) {
            ResponseSlot peek = responseQueue.peekFirst();
            // Respect WRITE_BUFFER_WATER_MARK backpressure: never pile unbounded multi-MiB responses
            // into ChannelOutboundBuffer on a slow/unwritable keep-alive socket; channelWritabilityChanged
            // resumes draining automatically as soon as TCP drains below the low-water mark.
            if (!ctx.channel().isWritable() && peek.keepAlive) {
                if (ctx.channel().config().isAutoRead()) {
                    ctx.channel().config().setAutoRead(false);
                }
                return;
            }

            ResponseSlot head = responseQueue.pollFirst();
            FullHttpResponse r = head.readyResponse;
            head.readyResponse = null;
            r.headers().set(HttpHeaderNames.CONNECTION,
                    head.keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
            try {
                var write = ctx.writeAndFlush(r);
                write.addListener(f -> head.releaseOutboundBudgetOnce());
                if (!head.keepAlive) {
                    write.addListener(ChannelFutureListener.CLOSE);
                }
            } catch (RuntimeException failure) {
                head.releaseOutboundBudgetOnce();
                ReferenceCountUtil.safeRelease(r);
                ctx.close();
                throw failure;
            }
            if (!head.keepAlive) {
                while (!responseQueue.isEmpty()) {
                    responseQueue.removeFirst().discard();
                }
                break;
            }
        }
        if (!overflowClosing
                && responseQueue.size() <= MAX_PIPELINED_RESPONSES / 2
                && ctx.channel().isActive()
                && ctx.channel().isWritable()
                && !ctx.channel().config().isAutoRead()) {
            ctx.channel().config().setAutoRead(true);
        }
    }

    private void handleHttp(
            ChannelHandlerContext ctx,
            FullHttpRequest req,
            boolean secretConfigured,
            boolean trustedCdnOrigin) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        ResponseSlot slot = reserveResponseSlotOrEnqueueOverflow(ctx, keepAlive);
        if (slot == null) {
            return;
        }
        if (!req.decoderResult().isSuccess()) {
            completeResponseSlot(ctx, slot, buildTextResponse(HttpResponseStatus.BAD_REQUEST, "Bad request", CACHE_NO_STORE));
            return;
        }
        if (!HttpMethod.GET.equals(req.method()) && !HttpMethod.HEAD.equals(req.method())) {
            completeResponseSlot(ctx, slot, buildTextResponse(
                    HttpResponseStatus.METHOD_NOT_ALLOWED, "Method not allowed", CACHE_NO_STORE));
            return;
        }
        boolean headOnly = HttpMethod.HEAD.equals(req.method());

        Optional<CdnUrlSchema.ParsedRoute> routeOpt = CdnUrlSchema.parse(req.uri());
        if (routeOpt.isEmpty()) {
            completeResponseSlot(ctx, slot, buildTextResponse(HttpResponseStatus.NOT_FOUND, "Not found", CACHE_NO_STORE));
            return;
        }

        switch (routeOpt.get()) {
            case CdnUrlSchema.HealthRoute ignored -> completeResponseSlot(
                    ctx, slot, buildResponse(HttpResponseStatus.OK, CONTENT_TEXT_UTF8, OK_UTF8, CACHE_NO_STORE, null, headOnly));
            case CdnUrlSchema.BaseRoute br -> dispatchBlobPull(
                    ctx, req, slot, headOnly, secretConfigured, trustedCdnOrigin,
                    br.clusterId(), br.serverId(), br.worldHash12(), br.incarnation(), br.policyHash(), br.schemaVersion(),
                    V22Codec.KIND_BASE, br.dimKey(), br.regionX(), br.regionZ(), br.hash64(), br.hashHex16());
            case CdnUrlSchema.DeltaRoute dr -> dispatchBlobPull(
                    ctx, req, slot, headOnly, secretConfigured, trustedCdnOrigin,
                    dr.clusterId(), dr.serverId(), dr.worldHash12(), dr.incarnation(), dr.policyHash(), dr.schemaVersion(),
                    V22Codec.KIND_DELTA, dr.dimKey(), dr.chunkX(), dr.chunkZ(), dr.hash64(), dr.hashHex16());
        }
    }

    private int responseQueueDepth() {
        synchronized (responseQueue) {
            return responseQueue.size();
        }
    }

    private void dispatchBlobPull(
            ChannelHandlerContext ctx,
            FullHttpRequest req,
            ResponseSlot slot,
            boolean headOnly,
            boolean secretConfigured,
            boolean trustedCdnOrigin,
            String clusterId,
            String serverId,
            String worldHash12,
            long incarnation,
            String policyHash,
            int schemaVersion,
            byte kind,
            String dimKey,
            int x,
            int z,
            long hash64,
            String hashHex16) {
        if (secretConfigured && !trustedCdnOrigin) {
            completeResponseSlot(ctx, slot, buildTextResponse(
                    HttpResponseStatus.FORBIDDEN, "Forbidden origin", CACHE_NO_STORE));
            return;
        }

        InetSocketAddress untrustedRemoteIp = null;
        if (!trustedCdnOrigin && ctx.channel().remoteAddress() instanceof InetSocketAddress isa) {
            untrustedRemoteIp = isa;
            if (!subServers.tryAcquireUntrustedPerIpBytes(untrustedRemoteIp, 1)) {
                completeResponseSlot(ctx, slot, tooManyRequestsPerIp());
                return;
            }
        }

        // Fast-fail excess pipelined pulls on an already-congested (!isWritable) HTTP socket
        if (!ctx.channel().isWritable() && responseQueueDepth() > 1) {
            ctx.channel().config().setAutoRead(false);
            completeResponseSlot(ctx, slot, overloaded());
            return;
        }

        SubServerRegistry.NamespaceResolution resolved = subServers.resolveNamespace(
                clusterId, serverId, worldHash12, incarnation, policyHash, schemaVersion);
        if (resolved.status() == SubServerRegistry.NamespaceLookupStatus.NOT_REGISTERED_OR_MISMATCHED) {
            completeResponseSlot(ctx, slot, buildBinaryResponse(
                    HttpResponseStatus.NOT_FOUND, EMPTY_BYTES, CACHE_NO_STORE, null, true));
            return;
        }
        if (resolved.status() == SubServerRegistry.NamespaceLookupStatus.TUNNEL_UNAVAILABLE
                || resolved.status() != SubServerRegistry.NamespaceLookupStatus.READY
                || resolved.pinned() == null) {
            completeResponseSlot(ctx, slot, tunnelUnavailable());
            return;
        }

        String etag = "\"" + hashHex16 + "\"";
        String ifNoneMatch = req.headers().get(HttpHeaderNames.IF_NONE_MATCH);
        SubServerRegistry.NamespaceState targetNs = resolved.pinned().namespace();
        final InetSocketAddress finalUntrustedIp = untrustedRemoteIp;

        SubServerRegistry.OriginPullSubscription sub =
                subServers.fetchBlobForOriginWithCancellation(resolved.pinned(), kind, dimKey, x, z, hash64);
        slot.onDisconnectCancel = sub.unsubscribeOnDisconnect();
        if (!ctx.channel().isActive()) {
            slot.discard();
            return;
        }

        sub.future().whenComplete((fetch, err) -> {
            slot.onDisconnectCancel = null;
            if (err != null) {
                completeResponseSlot(ctx, slot, backendFailure(err));
            } else if (fetch.status() != SubServerRegistry.BlobOriginStatus.FOUND) {
                completeResponseSlot(ctx, slot, buildBinaryResponse(
                        HttpResponseStatus.NOT_FOUND, EMPTY_BYTES, CACHE_NO_STORE, null, true));
            } else if (ifNoneMatch != null && ifNoneMatch.equals(etag)) {
                completeResponseSlot(ctx, slot, buildBinaryResponse(
                        HttpResponseStatus.NOT_MODIFIED, EMPTY_BYTES, CACHE_IMMUTABLE, etag, true));
            } else {
                byte[] wireBytes = fetch.wireBytes();
                if (finalUntrustedIp != null && !headOnly && wireBytes.length > 1) {
                    if (!subServers.tryAcquireUntrustedPerIpBytes(finalUntrustedIp, wireBytes.length - 1)) {
                        completeResponseSlot(ctx, slot, tooManyRequestsPerIp());
                        return;
                    }
                }
                if (!headOnly && wireBytes.length > 0) {
                    if (!subServers.tryAcquireOriginByteBudget(targetNs, wireBytes.length)) {
                        completeResponseSlot(ctx, slot, overloaded());
                        return;
                    }
                    slot.bindOutboundBudget(targetNs, wireBytes.length);
                }
                completeResponseSlot(ctx, slot, buildBinaryResponse(
                        HttpResponseStatus.OK, wireBytes, CACHE_IMMUTABLE, etag, headOnly));
            }
        });
    }

    private void handleWebSocket(ChannelHandlerContext ctx, WebSocketFrame frame) {
        TunnelWireCodec.Frame decoded = decodeTunnelWsFrame(ctx, frame, authenticatedSession != null);
        if (decoded == null) {
            return;
        }

        if (authenticatedSession == null) {
            BridgeConfig.RuntimeSnapshot snap = subServers.runtimeSnapshot();
            if (!(decoded instanceof TunnelWireCodec.HelloAuth hello)
                    || !hello.identity().clusterId().equals(snap.clusterId())) {
                rejectTunnelAuth(ctx, "Cluster mismatch");
                return;
            }
            Optional<byte[]> secretOpt = snap.resolveInboundTunnelSecret(hello.identity().serverId());
            if (secretOpt.isEmpty()) {
                rejectTunnelAuth(ctx, "Server not authorized");
                return;
            }
            byte[] secret = secretOpt.get();
            long nowSec = Instant.now().getEpochSecond();
            if (!TunnelWireCodec.verifyHelloHmac(secret, hello, nowSec, 60L)
                    || !subServers.consumeHelloNonce(hello.identity().serverId(), hello.nonce(), nowSec)) {
                rejectTunnelAuth(ctx, "Auth failed");
                return;
            }

            cancelPreAuthDeadline();
            promotePostAuthWsLimits(ctx, postAuthReadIdleMillis);
            authenticatedSession = subServers.registerTunnel(hello, ctx.channel(), secret);
            return;
        }

        if (decoded instanceof TunnelWireCodec.Heartbeat hb) {
            byte[] pong = TunnelWireCodec.encode(new TunnelWireCodec.Heartbeat(hb.epochMillis()));
            ctx.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(pong)));
            return;
        }
        if (decoded instanceof TunnelWireCodec.BlobResp
                || decoded instanceof TunnelWireCodec.BlobChunk
                || decoded instanceof TunnelWireCodec.BlobNotFound) {
            subServers.onTunnelFrame(authenticatedSession, decoded);
            return;
        }
        ctx.close();
    }

    static TunnelWireCodec.Frame decodeTunnelWsFrame(
            ChannelHandlerContext ctx, WebSocketFrame frame, boolean authenticated) {
        if (!(frame instanceof BinaryWebSocketFrame bin)) {
            // Never allow non-binary WS frames (e.g. TextWebSocketFrame) to keep an unauthenticated
            // tunnel alive or reset idle timers; close immediately.
            if (!authenticated || frame instanceof TextWebSocketFrame) {
                ctx.close();
            }
            return null;
        }
        ByteBuf buf = bin.content();
        int readable = buf.readableBytes();
        if (!authenticated && readable > MAX_PRE_AUTH_WS_FRAME_BYTES) {
            ctx.close();
            return null;
        }
        if (readable < 2 || readable > TunnelWireCodec.MAX_FRAME_BYTES) {
            if (readable >= 1) {
                int ver = buf.getUnsignedByte(buf.readerIndex());
                if (ver != TunnelWireCodec.VERSION) {
                    closeVersionMismatch(ctx, ver);
                    return null;
                }
            }
            ctx.close();
            return null;
        }
        int rIdx = buf.readerIndex();
        int ver = buf.getUnsignedByte(rIdx);
        if (ver != TunnelWireCodec.VERSION) {
            closeVersionMismatch(ctx, ver);
            return null;
        }
        int type = buf.getUnsignedByte(rIdx + 1);
        if (type == TunnelWireCodec.TYPE_BLOB_RESP) {
            // Zero-secondary-copy fast path for BlobResp: read header directly from Netty ByteBuf
            // and allocate wireBytes[] exactly ONCE.
            try {
                return decodeBlobRespDirectly(buf);
            } catch (RuntimeException e) {
                ctx.close();
                return null;
            }
        }
        if (type == TunnelWireCodec.TYPE_BLOB_CHUNK) {
            // Zero-secondary-copy fast path for 256 KiB BlobChunk slices: allocate chunkBytes[] ONCE.
            try {
                return decodeBlobChunkDirectly(buf);
            } catch (RuntimeException e) {
                ctx.close();
                return null;
            }
        }
        byte[] bytes = new byte[readable];
        buf.readBytes(bytes);
        try {
            return TunnelWireCodec.decode(bytes);
        } catch (RuntimeException e) {
            ctx.close();
            return null;
        }
    }

    /**
     * Decodes a {@link TunnelWireCodec.BlobResp} directly out of a Netty {@link ByteBuf} with a single
     * {@code byte[len]} allocation for {@code wireBytes}, enforcing identical bounds and trailing-byte
     * invariants as {@link TunnelWireCodec#decode(byte[])}.
     */
    static TunnelWireCodec.BlobResp decodeBlobRespDirectly(ByteBuf buf) {
        int readable = buf.readableBytes();
        if (readable < 2 || readable > TunnelWireCodec.MAX_FRAME_BYTES) {
            throw new WireFormatException("Tunnel frame length invalid: " + readable);
        }
        int ver = buf.readUnsignedByte();
        if (ver != TunnelWireCodec.VERSION) {
            throw new WireFormatException("Unsupported tunnel version: " + ver);
        }
        int type = buf.readUnsignedByte();
        if (type != TunnelWireCodec.TYPE_BLOB_RESP) {
            throw new WireFormatException("Unexpected tunnel frame type: " + type);
        }
        if (buf.readableBytes() < 16) {
            throw new WireFormatException("Truncated BlobResp header");
        }
        long reqId = buf.readLong();
        long hash64 = buf.readLong();
        if (hash64 == 0L) {
            throw new WireFormatException("BlobResp hash64 must be non-zero");
        }
        int len = readVarIntCount(buf);
        if (len < V22Codec.HEADER_BYTES || len > V22Codec.MAX_WIRE_BYTES || len != buf.readableBytes()) {
            throw new WireFormatException("BlobResp wireBytes length mismatch: declared="
                    + len + ", remaining=" + buf.readableBytes());
        }
        byte[] wireBytes = new byte[len];
        buf.readBytes(wireBytes);
        try {
            return new TunnelWireCodec.BlobResp(reqId, hash64, wireBytes);
        } catch (IllegalArgumentException badArg) {
            throw new WireFormatException(badArg.getMessage());
        }
    }

    /**
     * Decodes a {@link TunnelWireCodec.BlobChunk} directly out of a Netty {@link ByteBuf} with a single
     * {@code byte[chunkLen]} allocation.
     */
    static TunnelWireCodec.BlobChunk decodeBlobChunkDirectly(ByteBuf buf) {
        int readable = buf.readableBytes();
        if (readable < 2 || readable > TunnelWireCodec.MAX_FRAME_BYTES) {
            throw new WireFormatException("Tunnel frame length invalid: " + readable);
        }
        int ver = buf.readUnsignedByte();
        if (ver != TunnelWireCodec.VERSION) {
            throw new WireFormatException("Unsupported tunnel version: " + ver);
        }
        int type = buf.readUnsignedByte();
        if (type != TunnelWireCodec.TYPE_BLOB_CHUNK) {
            throw new WireFormatException("Unexpected tunnel frame type: " + type);
        }
        if (buf.readableBytes() < 16) {
            throw new WireFormatException("Truncated BlobChunk header");
        }
        long reqId = buf.readLong();
        long hash64 = buf.readLong();
        if (hash64 == 0L) {
            throw new WireFormatException("BlobChunk hash64 must be non-zero");
        }
        int totalLen = readVarIntCount(buf);
        int chunkIdx = readVarIntCount(buf);
        int byteOff = readVarIntCount(buf);
        if (!buf.isReadable()) {
            throw new WireFormatException("Truncated BlobChunk isLast flag");
        }
        int lastFlag = buf.readUnsignedByte();
        if (lastFlag != 0 && lastFlag != 1) {
            throw new WireFormatException("Invalid BlobChunk isLast flag: " + lastFlag);
        }
        int chunkLen = readVarIntCount(buf);
        if (chunkLen <= 0 || chunkLen > TunnelWireCodec.BLOB_CHUNK_BYTES || chunkLen != buf.readableBytes()) {
            throw new WireFormatException("BlobChunk chunkBytes length mismatch: declared="
                    + chunkLen + ", remaining=" + buf.readableBytes());
        }
        byte[] chunkBytes = new byte[chunkLen];
        buf.readBytes(chunkBytes);
        try {
            return new TunnelWireCodec.BlobChunk(reqId, hash64, totalLen, chunkIdx, byteOff, lastFlag == 1, chunkBytes);
        } catch (IllegalArgumentException badArg) {
            throw new WireFormatException(badArg.getMessage());
        }
    }

    private static int readVarIntCount(ByteBuf buf) {
        int value = 0;
        for (int i = 0; i < WireBytes.MAX_VARINT_BYTES; i++) {
            if (!buf.isReadable()) {
                throw new WireFormatException("Truncated VarInt in tunnel frame");
            }
            int b = buf.readUnsignedByte();
            value |= (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                if (value < 0) {
                    throw new WireFormatException("Negative VarInt length: " + value);
                }
                return value;
            }
        }
        throw new WireFormatException("VarInt wider than " + WireBytes.MAX_VARINT_BYTES + " bytes");
    }

    private static void closeVersionMismatch(ChannelHandlerContext ctx, int receivedVer) {
        String reason = "Tunnel version mismatch: expected " + TunnelWireCodec.VERSION
                + ", received " + receivedVer;
        ctx.writeAndFlush(new CloseWebSocketFrame(1002, reason))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private static void rejectTunnelAuth(ChannelHandlerContext ctx, String reason) {
        byte[] ack = TunnelWireCodec.encode(TunnelWireCodec.HelloAck.rejected(reason));
        ctx.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(ack)))
                .addListener(ChannelFutureListener.CLOSE);
    }

    static void promotePostAuthWsLimits(ChannelHandlerContext ctx, long readIdleMillis) {
        var pipeline = ctx.pipeline();
        if (pipeline.get("mctg-idle") != null) {
            pipeline.replace("mctg-idle", "mctg-idle",
                    new IdleStateHandler(readIdleMillis, 0L, 0L, TimeUnit.MILLISECONDS));
        }
        if (pipeline.get("mctg-ws-agg") != null) {
            pipeline.replace("mctg-ws-agg", "mctg-ws-agg",
                    new WebSocketFrameAggregator(TunnelWireCodec.MAX_FRAME_BYTES));
        }
        ChannelHandler wsDec = pipeline.get(WebSocketFrameDecoder.class);
        if (wsDec != null) {
            pipeline.replace(wsDec, "wsdecoder",
                    new WebSocket13FrameDecoder(true, false, TunnelWireCodec.MAX_FRAME_BYTES, false));
        }
    }

    private static FullHttpResponse backendFailure(Throwable cause) {
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof SubServerRegistry.BackendOverloadedException
                || cause instanceof SingleFlightCoalescer.CoalescerOverloadedException) {
            return overloaded();
        }
        return buildBinaryResponse(HttpResponseStatus.BAD_GATEWAY, EMPTY_BYTES, CACHE_NO_STORE, null, true);
    }

    private static FullHttpResponse retryAfterTextResponse(
            HttpResponseStatus status, String text, String retryAfterSeconds) {
        FullHttpResponse resp = buildTextResponse(status, text, CACHE_NO_STORE);
        resp.headers().set(HttpHeaderNames.RETRY_AFTER, retryAfterSeconds);
        return resp;
    }

    private static FullHttpResponse tunnelUnavailable() {
        return retryAfterTextResponse(HttpResponseStatus.SERVICE_UNAVAILABLE, "Tunnel unavailable", "2");
    }

    private static FullHttpResponse overloaded() {
        return retryAfterTextResponse(HttpResponseStatus.SERVICE_UNAVAILABLE, "Overloaded", "1");
    }

    private static FullHttpResponse tooManyRequestsPerIp() {
        return retryAfterTextResponse(HttpResponseStatus.TOO_MANY_REQUESTS, "Per-IP origin rate limit exceeded", "1");
    }

    private static FullHttpResponse buildTextResponse(
            HttpResponseStatus status, String text, CharSequence cacheControl) {
        return buildResponse(
                status, CONTENT_TEXT_UTF8, text.getBytes(StandardCharsets.UTF_8), cacheControl, null, false);
    }

    private static FullHttpResponse buildBinaryResponse(
            HttpResponseStatus status,
            byte[] body,
            CharSequence cacheControl,
            String etag,
            boolean headOnly) {
        return buildResponse(status, CONTENT_OCTET_STREAM, body, cacheControl, etag, headOnly);
    }

    private static FullHttpResponse buildResponse(
            HttpResponseStatus status,
            AsciiString contentType,
            byte[] body,
            CharSequence cacheControl,
            String etag,
            boolean headOnly) {
        ByteBuf buf = (headOnly || body.length == 0) ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body);
        FullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, buf, UNVALIDATED_HEADERS, UNVALIDATED_TRAILERS);
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        resp.headers().set(HttpHeaderNames.CACHE_CONTROL, cacheControl);
        if (etag != null && !etag.isEmpty()) {
            resp.headers().set(HttpHeaderNames.ETAG, etag);
        }
        if (HttpResponseStatus.OK.equals(status)) {
            resp.headers().set(HttpHeaderNames.ACCEPT_RANGES, HttpHeaderValues.NONE);
            resp.headers().set(HEADER_ORIGIN_MARKER_ASCII, ORIGIN_MARKER_VALUE);
        }
        return resp;
    }
}
