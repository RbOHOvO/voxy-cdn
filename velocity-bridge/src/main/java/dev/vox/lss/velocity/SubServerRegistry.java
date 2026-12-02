package dev.vox.lss.velocity;

import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.SingleFlightCoalescer;
import dev.vox.lss.common.cdn.TokenBucketRateLimiter;
import dev.vox.lss.common.cdn.TunnelWireCodec;
import dev.vox.lss.common.cdn.V22Codec;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stateless v22 registry of live authenticated backend sub-servers connected to Velocity Bridge
 * over persistent multiplexed binary WebSocket reverse tunnels.
 *
 * <p>Zero terrain catalog, zero reconnect replay state machine, zero Zstd decompression, and
 * zero player permission/coordinate tracking: Bridge validates active {@link CdnIdentity} scope,
 * coalesces concurrent misses with {@link SingleFlightCoalescer}, enforces bounded per-backend
 * concurrency and global/per-server in-flight byte budgets, reassembles {@code 256 KiB}
 * {@link TunnelWireCodec.BlobChunk} slices, and emits {@link TunnelWireCodec.BlobCancel} immediately
 * on 10s pull timeout, byte-budget rejection, or HTTP subscriber disconnect.
 */
public final class SubServerRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger(SubServerRegistry.class);
    private static final byte[] EMPTY_BYTES = new byte[0];
    static final long DEFAULT_ORIGIN_PULL_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_PENDING_TUNNEL_REQS = 2048;
    private static final int MAX_PER_IP_LIMITERS = 8_192;
    private static final long PER_IP_IDLE_EVICT_NANOS = TimeUnit.MINUTES.toNanos(10);

    public static final class BackendOverloadedException extends RuntimeException {
        public BackendOverloadedException(String message) {
            super(message, null, false, false);
        }

        public BackendOverloadedException(Throwable cause) {
            super("Backend tunnel write failed", cause, false, false);
        }
    }

    public record PinnedNamespace(NamespaceState namespace, ConnectionSession session) {}

    public enum NamespaceLookupStatus {
        NOT_REGISTERED_OR_MISMATCHED,
        TUNNEL_UNAVAILABLE,
        READY
    }

    public record NamespaceResolution(
            NamespaceLookupStatus status,
            NamespaceState namespace,
            PinnedNamespace pinned
    ) {}

    public enum BlobOriginStatus {
        FOUND,
        NOT_FOUND
    }

    public record BlobOriginFetch(BlobOriginStatus status, byte[] wireBytes) {
        public static final BlobOriginFetch NOT_FOUND = new BlobOriginFetch(BlobOriginStatus.NOT_FOUND, null);

        public static BlobOriginFetch found(byte[] wireBytes) {
            return new BlobOriginFetch(BlobOriginStatus.FOUND, wireBytes);
        }
    }

    public record BlobLookupKey(byte kind, String dimKey, int x, int z, long hash64) {}

    record OriginPullSubscription(CompletableFuture<BlobOriginFetch> future, Runnable unsubscribeOnDisconnect) {}

    static final class CoalescedPullTracker {
        private final AtomicInteger activeSubscribers = new AtomicInteger(0);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private volatile Runnable cancelAction;

        boolean trySubscribe() {
            if (finished.get()) {
                return false;
            }
            activeSubscribers.incrementAndGet();
            if (finished.get()) {
                activeSubscribers.decrementAndGet();
                return false;
            }
            return true;
        }

        void bindCancelAction(Runnable action) {
            this.cancelAction = action;
            if (!finished.get() && activeSubscribers.get() <= 0 && finished.compareAndSet(false, true)) {
                action.run();
            }
        }

        void unsubscribeOnDisconnect() {
            if (finished.get()) {
                return;
            }
            if (activeSubscribers.decrementAndGet() <= 0 && finished.compareAndSet(false, true)) {
                Runnable action = this.cancelAction;
                if (action != null) {
                    action.run();
                }
            }
        }

        void markFinished() {
            finished.set(true);
        }
    }

    public static final class PendingRequest {
        final long requestId;
        final NamespaceState namespace;
        final byte expectedKind;
        final long expectedHash64;
        private final CompletableFuture<TunnelWireCodec.Frame> future;
        private final long deadlineNanos;
        final AtomicBoolean completedOrCancelled = new AtomicBoolean(false);

        // Guarded by synchronized(this) during BlobChunk reassembly:
        int totalLength = -1;
        int nextChunkIndex = 0;
        int nextByteOffset = 0;
        byte[] assemblyBuf;
        long reservedBudgetBytes = 0L;

        PendingRequest(
                long requestId,
                NamespaceState namespace,
                byte expectedKind,
                long expectedHash64,
                CompletableFuture<TunnelWireCodec.Frame> future,
                long deadlineNanos) {
            this.requestId = requestId;
            this.namespace = namespace;
            this.expectedKind = expectedKind;
            this.expectedHash64 = expectedHash64;
            this.future = future;
            this.deadlineNanos = deadlineNanos;
        }

        public CompletableFuture<TunnelWireCodec.Frame> future() {
            return future;
        }

        public long deadlineNanos() {
            return deadlineNanos;
        }

        synchronized long detachBudgetAndDiscardAssembly() {
            this.assemblyBuf = null;
            long held = this.reservedBudgetBytes;
            this.reservedBudgetBytes = 0L;
            return held;
        }
    }

    private static final class PerIpBucket {
        final TokenBucketRateLimiter limiter;
        volatile long configuredBps;
        volatile long lastAccessNanos;

        PerIpBucket(long bps, long nowNanos) {
            this.limiter = new TokenBucketRateLimiter(bps);
            this.configuredBps = bps;
            this.lastAccessNanos = nowNanos;
        }

        void ensureRate(long bps, long nowNanos) {
            if (configuredBps != bps) {
                synchronized (this) {
                    if (configuredBps != bps) {
                        limiter.reconfigure(bps);
                        configuredBps = bps;
                    }
                }
            }
            if (nowNanos - lastAccessNanos >= TimeUnit.MILLISECONDS.toNanos(250)) {
                lastAccessNanos = nowNanos;
            }
        }
    }

    public static final class ConnectionSession {
        public final long generation;
        public final NamespaceState namespace;
        public final Channel channel;
        public final ConcurrentHashMap<Long, PendingRequest> pending = new ConcurrentHashMap<>();
        final ConcurrentHashMap<BlobLookupKey, CoalescedPullTracker> pullTrackers = new ConcurrentHashMap<>();
        public final SingleFlightCoalescer<BlobLookupKey, BlobOriginFetch> blobCoalescer =
                new SingleFlightCoalescer<>(256);
        public final Semaphore originPullPermits;
        private volatile int configuredPermits;

        ConnectionSession(long generation, NamespaceState namespace, Channel channel, int maxConcurrentPulls) {
            this.generation = generation;
            this.namespace = namespace;
            this.channel = channel;
            int safePermits = Math.max(1, maxConcurrentPulls);
            this.configuredPermits = safePermits;
            this.originPullPermits = new Semaphore(safePermits);
        }

        public int inFlightPullCount() {
            return Math.max(0, configuredPermits - originPullPermits.availablePermits());
        }

        synchronized void adjustPermitCeiling(int newMaxPermits) {
            int safe = Math.max(1, newMaxPermits);
            int delta = safe - configuredPermits;
            if (delta > 0) {
                originPullPermits.release(delta);
                configuredPermits = safe;
            } else if (delta < 0) {
                int drained = 0;
                while (drained < -delta && originPullPermits.tryAcquire()) {
                    drained++;
                }
                configuredPermits -= drained;
            }
        }

        void failAllPending(SubServerRegistry owner, String reason) {
            var ex = new BackendOverloadedException(reason);
            for (var it = pending.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                it.remove();
                PendingRequest pr = e.getValue();
                pr.completedOrCancelled.set(true);
                long held = pr.detachBudgetAndDiscardAssembly();
                owner.releaseOriginByteBudget(pr.namespace, held);
                pr.future().completeExceptionally(ex);
            }
        }
    }

    public static final class NamespaceState {
        public final String serverId;
        public final CdnIdentity identity;
        public volatile ConnectionSession activeSession;
        public final AtomicLong originRequestsSent = new AtomicLong();
        public final AtomicLong originBytesServed = new AtomicLong();
        public final AtomicLong notFoundResponses = new AtomicLong();
        public final AtomicLong inFlightBytes = new AtomicLong();

        NamespaceState(String serverId, CdnIdentity identity) {
            this.serverId = serverId;
            this.identity = identity;
        }

        public boolean isConnected() {
            ConnectionSession s = activeSession;
            return s != null && s.channel != null && s.channel.isActive();
        }
    }

    private static final class BackendState {
        volatile NamespaceState currentNamespace;
    }

    private final BridgeConfig initialConfig;
    private volatile BridgeConfig.RuntimeSnapshot runtimeSnapshot;
    private volatile boolean snapshotReloaded = false;
    private final TokenBucketRateLimiter globalOriginLimiter;
    private final ScheduledExecutorService scheduler;
    private final Logger logger;

    private final ConcurrentHashMap<String, BackendState> backends = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> consumedHelloNonces = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PerIpBucket> perIpBuckets = new ConcurrentHashMap<>();
    private final AtomicLong globalInFlightBytes = new AtomicLong(0L);
    private final AtomicLong connGenSeq = new AtomicLong(1L);
    private final AtomicLong reqSeq = new AtomicLong(1L);
    private final AtomicBoolean timeoutSweeperStarted = new AtomicBoolean(false);
    volatile long originPullTimeoutNanos = DEFAULT_ORIGIN_PULL_TIMEOUT_NANOS;

    public SubServerRegistry(BridgeConfig config, ScheduledExecutorService scheduler) {
        this(config, scheduler, LOGGER);
    }

    public SubServerRegistry(BridgeConfig config, ScheduledExecutorService scheduler, Logger logger) {
        this.initialConfig = config;
        this.runtimeSnapshot = config.toRuntimeSnapshot();
        this.scheduler = scheduler;
        this.logger = logger != null ? logger : LOGGER;
        this.globalOriginLimiter = new TokenBucketRateLimiter(runtimeSnapshot.globalOriginBytesPerSec());
    }

    public BridgeConfig.RuntimeSnapshot runtimeSnapshot() {
        return runtimeSnapshot;
    }

    public long globalInFlightBytes() {
        return globalInFlightBytes.get();
    }

    long effectiveGlobalMaxInFlightBytes() {
        if (!snapshotReloaded && initialConfig != null) {
            return Math.max(V22Codec.HEADER_BYTES, initialConfig.globalMaxInFlightOriginBytes);
        }
        return runtimeSnapshot.globalMaxInFlightOriginBytes();
    }

    long effectivePerServerMaxInFlightBytes() {
        if (!snapshotReloaded && initialConfig != null) {
            return Math.max(V22Codec.HEADER_BYTES, initialConfig.perServerMaxInFlightOriginBytes);
        }
        return runtimeSnapshot.perServerMaxInFlightOriginBytes();
    }

    long effectivePerIpBytesPerSec() {
        if (!snapshotReloaded && initialConfig != null) {
            return Math.max(0L, initialConfig.effectivePerIpBytesPerSec());
        }
        return runtimeSnapshot.perIpOriginBytesPerSec();
    }

    private BridgeConfig.RuntimeSnapshot effectiveAuthorizationSnapshot() {
        BridgeConfig.RuntimeSnapshot snap = this.runtimeSnapshot;
        if (snapshotReloaded || initialConfig == null) {
            return snap;
        }
        if (initialConfig.allowDynamicSharedSecretRegistration == snap.allowDynamicSharedSecretRegistration()
                && initialConfig.subServers == snap.subServers()
                && String.valueOf(initialConfig.dynamicServerIdPrefix).equals(snap.dynamicServerIdPrefix())
                && String.valueOf(initialConfig.clusterId).equals(snap.clusterId())) {
            return snap;
        }
        return initialConfig.toRuntimeSnapshot();
    }

    /**
     * Returns the effective static {@code origin_secret} bytes: uses the atomic reloaded
     * {@link BridgeConfig.RuntimeSnapshot} once reloaded, while remaining sensitive to direct
     * in-place {@code config.originSecret} mutation in single-config unit tests.
     */
    byte[] effectiveOriginSecretUtf8() {
        BridgeConfig.RuntimeSnapshot snap = this.runtimeSnapshot;
        if (snapshotReloaded || initialConfig == null) {
            return snap.originSecretUtf8();
        }
        String live = initialConfig.originSecret;
        if (live == null || live.isEmpty()) {
            return EMPTY_BYTES;
        }
        if (live.equals(snap.originSecret())) {
            return snap.originSecretUtf8();
        }
        return live.getBytes(StandardCharsets.UTF_8);
    }

    boolean tryAcquireOriginByteBudget(NamespaceState ns, long bytes) {
        if (bytes <= 0L) {
            return true;
        }
        long globalCap = effectiveGlobalMaxInFlightBytes();
        long serverCap = effectivePerServerMaxInFlightBytes();
        if (bytes > globalCap || (ns != null && bytes > serverCap)) {
            return false;
        }
        while (true) {
            long curGlobal = globalInFlightBytes.get();
            if (curGlobal + bytes > globalCap) {
                return false;
            }
            if (globalInFlightBytes.compareAndSet(curGlobal, curGlobal + bytes)) {
                break;
            }
        }
        if (ns != null) {
            while (true) {
                long curServer = ns.inFlightBytes.get();
                if (curServer + bytes > serverCap) {
                    globalInFlightBytes.addAndGet(-bytes);
                    return false;
                }
                if (ns.inFlightBytes.compareAndSet(curServer, curServer + bytes)) {
                    break;
                }
            }
        }
        return true;
    }

    void releaseOriginByteBudget(NamespaceState ns, long bytes) {
        if (bytes <= 0L) {
            return;
        }
        if (ns != null) {
            ns.inFlightBytes.addAndGet(-bytes);
        }
        globalInFlightBytes.addAndGet(-bytes);
    }

    boolean isOriginByteBudgetSaturated(NamespaceState ns) {
        if (globalInFlightBytes.get() >= effectiveGlobalMaxInFlightBytes()) {
            return true;
        }
        return ns != null && ns.inFlightBytes.get() >= effectivePerServerMaxInFlightBytes();
    }

    /**
     * Enforces optional per-IP untrusted origin rate limiting. Trusted CDN requests that already
     * passed {@code X-MCTG-Origin-Secret} verification MUST NOT call this method.
     */
    boolean tryAcquireUntrustedPerIpBytes(InetSocketAddress remoteAddr, int bytes) {
        long bps = effectivePerIpBytesPerSec();
        if (bps <= 0L || bytes <= 0 || remoteAddr == null) {
            return true;
        }
        long now = System.nanoTime();
        if (perIpBuckets.size() > MAX_PER_IP_LIMITERS) {
            perIpBuckets.entrySet().removeIf(e -> now - e.getValue().lastAccessNanos > PER_IP_IDLE_EVICT_NANOS);
            if (perIpBuckets.size() > MAX_PER_IP_LIMITERS) {
                return false;
            }
        }
        String ipKey = remoteAddr.getAddress() != null
                ? remoteAddr.getAddress().getHostAddress()
                : remoteAddr.getHostString();
        PerIpBucket bucket = perIpBuckets.computeIfAbsent(ipKey, ignored -> new PerIpBucket(bps, now));
        bucket.ensureRate(bps, now);
        return bucket.limiter.tryAcquire(bytes);
    }

    /** Atomically publishes an immutable reloaded config snapshot and updates live limits. */
    public synchronized void applyRuntimeSnapshot(BridgeConfig.RuntimeSnapshot next) {
        if (next == null) return;
        this.runtimeSnapshot = next;
        this.snapshotReloaded = true;
        if (next.perIpOriginBytesPerSec() <= 0L) {
            perIpBuckets.clear();
        }
        reconfigureRuntimeLimits(next.globalOriginBytesPerSec(), next.maxConcurrentOriginPullsPerServer());
    }

    public TokenBucketRateLimiter globalOriginLimiter() {
        return globalOriginLimiter;
    }

    public synchronized void reconfigureRuntimeLimits(long globalOriginBps, int maxConcurrentPullsPerServer) {
        globalOriginLimiter.reconfigure(Math.max(0L, globalOriginBps));
        for (BackendState b : backends.values()) {
            NamespaceState ns = b.currentNamespace;
            ConnectionSession s = ns == null ? null : ns.activeSession;
            if (s != null) {
                s.adjustPermitCeiling(maxConcurrentPullsPerServer);
            }
        }
    }

    /** Atomically verifies single-use nonce freshness for an inbound {@code HelloAuth}. */
    public boolean consumeHelloNonce(String serverId, String nonce, long nowSec) {
        if (nonce == null || nonce.isEmpty() || nonce.length() > 128) return false;
        if (consumedHelloNonces.size() > 16_384) {
            consumedHelloNonces.entrySet().removeIf(e -> e.getValue() < nowSec);
            if (consumedHelloNonces.size() > 16_384) return false;
        }
        String key = serverId + ":" + nonce;
        return consumedHelloNonces.putIfAbsent(key, nowSec + 300L) == null;
    }

    private static ChannelFuture writeFrame(Channel ch, TunnelWireCodec.Frame frame) {
        return ch.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(TunnelWireCodec.encode(frame))));
    }

    static void sendBlobCancelQuietly(ConnectionSession session, long reqId) {
        if (session == null || session.channel == null || !session.channel.isActive()) {
            return;
        }
        try {
            writeFrame(session.channel, new TunnelWireCodec.BlobCancel(reqId));
        } catch (RuntimeException ignored) {
        }
    }

    /** Registers an authenticated backend tunnel and replies with a mutually signed {@code HelloAck}. */
    public ConnectionSession registerTunnel(TunnelWireCodec.HelloAuth hello, Channel channel, byte[] secret) {
        CdnIdentity identity = hello.identity();
        ConnectionSession next;
        ConnectionSession displaced;
        synchronized (this) {
            BridgeConfig.RuntimeSnapshot snap = this.runtimeSnapshot;
            String ackNonce = TunnelWireCodec.randomNonce(16);
            String cdnBaseUrl = BridgeConfig.stripTrailingSlash(
                    snap.cdnPublicBaseUrl() == null ? "" : snap.cdnPublicBaseUrl());
            boolean cdnReq = snap.cdnRequired();
            String ackMac = TunnelWireCodec.computeHelloAckHmacHex(
                    secret, identity, hello.nonce(), ackNonce, true, cdnBaseUrl, cdnReq);
            var ack = new TunnelWireCodec.HelloAck(true, "ok", ackNonce, ackMac, cdnBaseUrl, cdnReq);

            BackendState backend = backends.get(identity.serverId());
            NamespaceState previous = backend == null ? null : backend.currentNamespace;
            boolean rotated = previous != null && !previous.identity.equals(identity);
            NamespaceState ns = (previous == null || rotated)
                    ? new NamespaceState(identity.serverId(), identity)
                    : previous;

            next = new ConnectionSession(
                    connGenSeq.incrementAndGet(),
                    ns,
                    channel,
                    snap.maxConcurrentOriginPullsPerServer());

            ChannelFuture ackWrite = writeFrame(channel, ack);
            ackWrite.addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            if (ackWrite.isDone() && !ackWrite.isSuccess()) {
                throw new IllegalStateException("Failed to enqueue tunnel HelloAck", ackWrite.cause());
            }

            displaced = previous == null ? null : previous.activeSession;
            if (rotated) {
                previous.activeSession = null;
            }
            ns.activeSession = next;
            if (backend == null) {
                backend = new BackendState();
                backend.currentNamespace = ns;
                backends.put(identity.serverId(), backend);
            } else {
                backend.currentNamespace = ns;
            }
        }
        channel.closeFuture().addListener(closed -> unregisterTunnel(next));
        if (displaced != null && displaced.channel != channel) {
            displaced.failAllPending(this, "Superseded by newer backend tunnel");
            displaced.channel.close();
        }
        logger.info("vss-mctg tunnel connected: server={} worldHash12={} incarnation={} policy={}",
                identity.serverId(), identity.worldHash12(), identity.incarnation(), identity.policyHash());
        return next;
    }

    public void unregisterTunnel(ConnectionSession session) {
        if (session == null) return;
        synchronized (this) {
            if (session.namespace.activeSession == session) {
                session.namespace.activeSession = null;
            }
        }
        session.failAllPending(this, "Sub-server tunnel closed");
    }

    public Optional<NamespaceState> byServerId(String serverId) {
        if (serverId == null || serverId.isBlank()) return Optional.empty();
        BackendState st = backends.get(serverId.trim().toLowerCase(Locale.ROOT));
        return st == null ? Optional.empty() : Optional.ofNullable(st.currentNamespace);
    }

    public Map<String, NamespaceState> allBackends() {
        Map<String, NamespaceState> snap = new HashMap<>();
        backends.forEach((id, st) -> {
            NamespaceState ns = st.currentNamespace;
            if (ns != null) snap.put(id, ns);
        });
        return Map.copyOf(snap);
    }

    /**
     * Distinguishes unauthorized/stale-identity namespaces ({@code 404 no-store}) from authorized
     * sub-servers whose reverse tunnel is not yet connected or reconnecting ({@code 503 Retry-After: 2 + no-store}).
     */
    public NamespaceResolution resolveNamespace(
            String clusterId, String serverId, String worldHash12,
            long incarnation, String policyHash, int schemaVersion) {
        NamespaceState st = byServerId(serverId).orElse(null);
        if (st == null) {
            BridgeConfig.RuntimeSnapshot snap = effectiveAuthorizationSnapshot();
            if (snap.clusterId().equals(clusterId)
                    && schemaVersion == V22Codec.FORMAT_VERSION
                    && snap.isServerAuthorized(serverId)) {
                return new NamespaceResolution(NamespaceLookupStatus.TUNNEL_UNAVAILABLE, null, null);
            }
            return new NamespaceResolution(NamespaceLookupStatus.NOT_REGISTERED_OR_MISMATCHED, null, null);
        }
        CdnIdentity id = st.identity;
        if (id == null
                || !id.clusterId().equals(clusterId)
                || !id.worldHash12().equals(worldHash12)
                || id.incarnation() != incarnation
                || !id.policyHash().equals(policyHash)
                || id.schemaVersion() != schemaVersion) {
            return new NamespaceResolution(NamespaceLookupStatus.NOT_REGISTERED_OR_MISMATCHED, null, null);
        }
        ConnectionSession session = st.activeSession;
        if (session == null || session.channel == null || !session.channel.isActive()) {
            return new NamespaceResolution(NamespaceLookupStatus.TUNNEL_UNAVAILABLE, st, null);
        }
        return new NamespaceResolution(NamespaceLookupStatus.READY, st, new PinnedNamespace(st, session));
    }

    /** Handles inbound post-auth {@code BlobResp}, {@code BlobChunk}, and {@code BlobNotFound} frames. */
    public void onTunnelFrame(ConnectionSession session, TunnelWireCodec.Frame frame) {
        if (session == null || session.namespace.activeSession != session) {
            return;
        }
        if (frame instanceof TunnelWireCodec.BlobResp resp) {
            PendingRequest pr = session.pending.remove(resp.requestId());
            if (pr == null || !pr.completedOrCancelled.compareAndSet(false, true)) {
                return;
            }
            long staleHeld = pr.detachBudgetAndDiscardAssembly();
            releaseOriginByteBudget(pr.namespace, staleHeld);
            int byteLen = resp.wireBytes().length;
            if (!tryAcquireOriginByteBudget(pr.namespace, byteLen)) {
                pr.future().completeExceptionally(
                        new BackendOverloadedException("Origin in-flight byte budget exceeded"));
                return;
            }
            // Release assembly reservation immediately before completing future so HTTP outbound slot
            // acquires its own write-buffer reservation without LIFO CompletableFuture double-counting.
            releaseOriginByteBudget(pr.namespace, byteLen);
            pr.future().complete(resp);
        } else if (frame instanceof TunnelWireCodec.BlobChunk chunk) {
            handleInboundBlobChunk(session, chunk);
        } else if (frame instanceof TunnelWireCodec.BlobNotFound nf) {
            PendingRequest pr = session.pending.remove(nf.requestId());
            if (pr == null || !pr.completedOrCancelled.compareAndSet(false, true)) {
                return;
            }
            long held = pr.detachBudgetAndDiscardAssembly();
            releaseOriginByteBudget(pr.namespace, held);
            if (nf.overloaded()) {
                pr.future().completeExceptionally(new BackendOverloadedException("Sub-server overloaded"));
            } else {
                pr.future().complete(nf);
            }
        }
    }

    private void handleInboundBlobChunk(ConnectionSession session, TunnelWireCodec.BlobChunk chunk) {
        PendingRequest pr = session.pending.get(chunk.requestId());
        if (pr == null || pr.completedOrCancelled.get()) {
            return;
        }

        byte[] completedBytes = null;
        long completedHash = 0L;
        RuntimeException fatalFailure = null;
        boolean sendCancel = false;
        long budgetToRelease = 0L;

        synchronized (pr) {
            if (pr.completedOrCancelled.get()) {
                return;
            }
            int declaredTotal = chunk.totalLength();
            byte[] slice = chunk.chunkBytes();
            if (declaredTotal < V22Codec.HEADER_BYTES || declaredTotal > V22Codec.MAX_WIRE_BYTES) {
                session.pending.remove(chunk.requestId(), pr);
                pr.completedOrCancelled.set(true);
                budgetToRelease = pr.detachBudgetAndDiscardAssembly();
                sendCancel = !chunk.isLast();
                fatalFailure = new IllegalStateException("BlobChunk totalLength out of bounds: " + declaredTotal);
            } else if (pr.assemblyBuf == null) {
                if (chunk.chunkIndex() != 0 || chunk.byteOffset() != 0 || slice.length < V22Codec.HEADER_BYTES) {
                    session.pending.remove(chunk.requestId(), pr);
                    pr.completedOrCancelled.set(true);
                    sendCancel = !chunk.isLast();
                    fatalFailure = new IllegalStateException("Out-of-order initial BlobChunk");
                } else if (chunk.hash64() != pr.expectedHash64 || !isValidV22HeaderSlice(slice, pr.expectedKind, pr.expectedHash64)) {
                    // Reject corrupt/hash-mismatched chunk #0 BEFORE allocating a multi-MiB assembly buffer!
                    session.pending.remove(chunk.requestId(), pr);
                    pr.completedOrCancelled.set(true);
                    if (!chunk.isLast()) {
                        sendBlobCancelQuietly(session, chunk.requestId());
                    }
                    pr.future().complete(new TunnelWireCodec.BlobNotFound(chunk.requestId(), false));
                    return;
                } else if (!tryAcquireOriginByteBudget(pr.namespace, declaredTotal)) {
                    session.pending.remove(chunk.requestId(), pr);
                    pr.completedOrCancelled.set(true);
                    sendCancel = !chunk.isLast();
                    fatalFailure = new BackendOverloadedException("Origin in-flight byte budget exceeded");
                } else {
                    pr.totalLength = declaredTotal;
                    pr.reservedBudgetBytes = declaredTotal;
                    pr.assemblyBuf = new byte[declaredTotal];
                }
            }

            if (fatalFailure == null) {
                if (chunk.hash64() != pr.expectedHash64
                        || declaredTotal != pr.totalLength
                        || chunk.chunkIndex() != pr.nextChunkIndex
                        || chunk.byteOffset() != pr.nextByteOffset
                        || pr.nextByteOffset + slice.length > pr.totalLength) {
                    session.pending.remove(chunk.requestId(), pr);
                    pr.completedOrCancelled.set(true);
                    budgetToRelease = pr.detachBudgetAndDiscardAssembly();
                    sendCancel = !chunk.isLast();
                    fatalFailure = new IllegalStateException("Contiguous BlobChunk sequence violation");
                } else {
                    System.arraycopy(slice, 0, pr.assemblyBuf, pr.nextByteOffset, slice.length);
                    pr.nextChunkIndex++;
                    pr.nextByteOffset += slice.length;
                    if (chunk.isLast()) {
                        session.pending.remove(chunk.requestId(), pr);
                        pr.completedOrCancelled.set(true);
                        if (pr.nextByteOffset != pr.totalLength) {
                            budgetToRelease = pr.detachBudgetAndDiscardAssembly();
                            fatalFailure = new IllegalStateException("Final BlobChunk truncated before totalLength");
                        } else {
                            completedBytes = pr.assemblyBuf;
                            pr.assemblyBuf = null;
                            budgetToRelease = pr.reservedBudgetBytes;
                            pr.reservedBudgetBytes = 0L;
                            completedHash = pr.expectedHash64;
                        }
                    }
                }
            }
        }

        if (budgetToRelease > 0L) {
            releaseOriginByteBudget(pr.namespace, budgetToRelease);
        }
        if (sendCancel) {
            sendBlobCancelQuietly(session, chunk.requestId());
        }
        if (fatalFailure != null) {
            pr.future().completeExceptionally(fatalFailure);
        } else if (completedBytes != null) {
            pr.future().complete(new TunnelWireCodec.BlobResp(chunk.requestId(), completedHash, completedBytes));
        }
    }

    private boolean isValidV22HeaderSlice(byte[] slice, byte expectedKind, long expectedHash64) {
        try {
            V22Codec.BlobHeader hdr = V22Codec.peekHeader(slice);
            return hdr.kind() == expectedKind && hdr.hash64() == expectedHash64;
        } catch (RuntimeException bad) {
            logger.warn("Rejecting corrupt v22 BlobChunk header: {}", bad.getMessage());
            return false;
        }
    }

    /**
     * Fetches an immutable {@code .v22r} Base or {@code .v22c} Delta blob from the pinned backend,
     * coalescing concurrent misses for the exact same key and gating backend concurrency via {@link Semaphore}.
     */
    OriginPullSubscription fetchBlobForOriginWithCancellation(
            PinnedNamespace pinned, byte kind, String dimKey, int x, int z, long hash64) {
        if (pinned == null || hash64 == 0L || dimKey == null || dimKey.isEmpty()) {
            return new OriginPullSubscription(CompletableFuture.completedFuture(BlobOriginFetch.NOT_FOUND), () -> {});
        }
        NamespaceState st = pinned.namespace();
        ConnectionSession session = pinned.session();
        if (session == null || st.activeSession != session || !session.channel.isActive()) {
            return new OriginPullSubscription(
                    CompletableFuture.failedFuture(new BackendOverloadedException("Backend tunnel offline")),
                    () -> {});
        }
        if (isOriginByteBudgetSaturated(st)) {
            return new OriginPullSubscription(
                    CompletableFuture.failedFuture(
                            new BackendOverloadedException("Origin in-flight byte budget saturated")),
                    () -> {});
        }

        BlobLookupKey key = new BlobLookupKey(kind, dimKey, x, z, hash64);
        CoalescedPullTracker tracker = session.pullTrackers.compute(key, (k, existing) -> {
            if (existing != null && existing.trySubscribe()) {
                return existing;
            }
            var fresh = new CoalescedPullTracker();
            fresh.trySubscribe();
            return fresh;
        });

        CompletableFuture<BlobOriginFetch> coalesced = session.blobCoalescer.execute(key, () -> {
            if (!session.originPullPermits.tryAcquire()) {
                return CompletableFuture.failedFuture(
                        new BackendOverloadedException("Origin pull concurrency gate saturated"));
            }
            boolean asyncArmed = false;
            try {
                CompletableFuture<TunnelWireCodec.Frame> reqFuture = requestOverTunnel(
                        st, session, kind, hash64, tracker,
                        reqId -> new TunnelWireCodec.BlobReq(reqId, kind, dimKey, x, z, hash64));
                asyncArmed = true;
                return reqFuture.whenComplete((ignored, err) -> session.originPullPermits.release())
                        .thenApply(frame -> {
                            if (frame instanceof TunnelWireCodec.BlobResp resp) {
                                byte[] bytes = resp.wireBytes();
                                if (resp.hash64() != hash64) {
                                    logger.warn("Rejecting hash-mismatched BlobResp from '{}'", st.serverId);
                                    st.notFoundResponses.incrementAndGet();
                                    return BlobOriginFetch.NOT_FOUND;
                                }
                                // O(1) 19-byte plaintext VML2 header check ONLY — zero Zstd decompression!
                                try {
                                    V22Codec.BlobHeader hdr = V22Codec.peekHeader(bytes);
                                    if (hdr.kind() != kind || hdr.hash64() != hash64) {
                                        logger.warn("Rejecting malformed v22 header from '{}'", st.serverId);
                                        st.notFoundResponses.incrementAndGet();
                                        return BlobOriginFetch.NOT_FOUND;
                                    }
                                } catch (RuntimeException badHeader) {
                                    logger.warn("Rejecting corrupt v22 blob from '{}': {}",
                                            st.serverId, badHeader.getMessage());
                                    st.notFoundResponses.incrementAndGet();
                                    return BlobOriginFetch.NOT_FOUND;
                                }
                                if (!globalOriginLimiter.tryAcquire(bytes.length)) {
                                    throw new BackendOverloadedException("Global origin upload cap exceeded");
                                }
                                st.originBytesServed.addAndGet(bytes.length);
                                return BlobOriginFetch.found(bytes);
                            }
                            st.notFoundResponses.incrementAndGet();
                            return BlobOriginFetch.NOT_FOUND;
                        });
            } finally {
                if (!asyncArmed) {
                    session.originPullPermits.release();
                }
            }
        });

        AtomicBoolean callerUnsubscribed = new AtomicBoolean(false);
        coalesced.whenComplete((res, err) -> {
            tracker.markFinished();
            session.pullTrackers.remove(key, tracker);
            callerUnsubscribed.set(true);
        });
        Runnable onDisconnect = () -> {
            if (callerUnsubscribed.compareAndSet(false, true)) {
                tracker.unsubscribeOnDisconnect();
            }
        };
        return new OriginPullSubscription(coalesced, onDisconnect);
    }

    private CompletableFuture<TunnelWireCodec.Frame> requestOverTunnel(
            NamespaceState st,
            ConnectionSession session,
            byte expectedKind,
            long expectedHash64,
            CoalescedPullTracker tracker,
            java.util.function.LongFunction<TunnelWireCodec.Frame> reqBuilder) {
        if (st.activeSession != session || !session.channel.isActive()) {
            return CompletableFuture.failedFuture(new BackendOverloadedException("Backend tunnel offline"));
        }
        if (session.pending.size() >= MAX_PENDING_TUNNEL_REQS) {
            return CompletableFuture.failedFuture(new BackendOverloadedException("Pending tunnel requests full"));
        }
        long timeoutNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(25), originPullTimeoutNanos);
        ensureTimeoutSweeperArmed(timeoutNanos);
        long reqId = reqSeq.getAndIncrement();
        CompletableFuture<TunnelWireCodec.Frame> future = new CompletableFuture<>();
        PendingRequest entry = new PendingRequest(
                reqId, st, expectedKind, expectedHash64, future, System.nanoTime() + timeoutNanos);
        // Release assembly byte budget automatically once reqFuture finishes so downstream HTTP slots own their own write budget
        future.whenComplete((res, err) -> {
            long held = entry.detachBudgetAndDiscardAssembly();
            releaseOriginByteBudget(st, held);
        });
        session.pending.put(reqId, entry);
        if (st.activeSession != session || !session.channel.isActive()) {
            if (session.pending.remove(reqId, entry)) {
                entry.completedOrCancelled.set(true);
            }
            return CompletableFuture.failedFuture(new BackendOverloadedException("Backend tunnel closed"));
        }
        st.originRequestsSent.incrementAndGet();
        writeFrame(session.channel, reqBuilder.apply(reqId)).addListener(wf -> {
            if (!wf.isSuccess()) {
                if (session.pending.remove(reqId, entry) && entry.completedOrCancelled.compareAndSet(false, true)) {
                    long held = entry.detachBudgetAndDiscardAssembly();
                    releaseOriginByteBudget(st, held);
                    future.completeExceptionally(new BackendOverloadedException(wf.cause()));
                }
            }
        });
        if (tracker != null) {
            tracker.bindCancelAction(() -> cancelPendingRequest(session, reqId, entry,
                    "All HTTP subscribers disconnected"));
        }
        return future;
    }

    private void cancelPendingRequest(
            ConnectionSession session,
            long reqId,
            PendingRequest entry,
            String reason) {
        if (session.pending.remove(reqId, entry) && entry.completedOrCancelled.compareAndSet(false, true)) {
            long held = entry.detachBudgetAndDiscardAssembly();
            releaseOriginByteBudget(entry.namespace, held);
            sendBlobCancelQuietly(session, reqId);
            entry.future().completeExceptionally(new BackendOverloadedException(reason));
        }
    }

    private void ensureTimeoutSweeperArmed(long timeoutNanos) {
        long sweepPeriodMs = Math.clamp(TimeUnit.NANOSECONDS.toMillis(timeoutNanos) / 2L, 25L, 1_000L);
        if (timeoutSweeperStarted.compareAndSet(false, true)) {
            try {
                scheduler.scheduleAtFixedRate(
                        this::sweepExpiredPendingRequests, sweepPeriodMs, sweepPeriodMs, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
            }
        }
    }

    void sweepExpiredPendingRequests() {
        long nowNanos = System.nanoTime();
        for (BackendState backend : backends.values()) {
            NamespaceState ns = backend.currentNamespace;
            ConnectionSession session = ns == null ? null : ns.activeSession;
            if (session == null || session.pending.isEmpty()) continue;
            for (var e : session.pending.entrySet()) {
                PendingRequest pr = e.getValue();
                if (nowNanos - pr.deadlineNanos() >= 0L
                        && session.pending.remove(e.getKey(), pr)
                        && pr.completedOrCancelled.compareAndSet(false, true)) {
                    long held = pr.detachBudgetAndDiscardAssembly();
                    releaseOriginByteBudget(pr.namespace, held);
                    sendBlobCancelQuietly(session, pr.requestId);
                    pr.future().completeExceptionally(
                            new BackendOverloadedException("Backend tunnel request timed out"));
                }
            }
        }
    }
}
