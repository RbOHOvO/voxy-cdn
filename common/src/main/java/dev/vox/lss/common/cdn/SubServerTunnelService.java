package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * <b>v22 Chain [Stage 5/7 — Dual-Queue Priority WS Tunnel]</b>: Upstream {@link V22RegionStore} blob reads &larr;&rarr;
 * downstream Velocity {@code BridgeOriginHttpHandler} stateless zero-copy origin proxy (pure JDK 21, zero Netty).
 * <ul>
 *   <li><b>Lock-Order DAG</b>: lifecycle {@code stateLock} strictly follows
 *       {@code stateLock -> {ConnectionState.sendLock (leaf), namespaceLock.writeLock -> RegionEntry.lock -> commitLogLock}};
 *       {@code ws.sendBinary}, {@code readBlobBytes}, and callbacks execute outside both {@code stateLock} and {@code sendLock}.</li>
 *   <li><b>Invariants</b>: {@code controlSendQueue} ({@code +64 KiB} dedicated headroom for {@code Heartbeat}/{@code BlobNotFound}/{@code HelloAuth})
 *       strictly preempts {@code dataSendQueue} ({@code 32 MiB} backlog cap, {@code 64 MiB} idle single-frame);
 *       {@code dialGeneration} + 45s read watchdog guarantee deadlock-free reconnect &amp; zero-delete {@link V22RegionStore#switchIdentity}.</li>
 * </ul>
 */
public final class SubServerTunnelService implements AutoCloseable {
    public static final String TUNNEL_PATH = "/v22/tunnel";
    static final long MAX_PENDING_OUTBOUND_BYTES = 32L * 1024L * 1024L;
    /** Dedicated 64 KiB headroom reserved exclusively for tiny control frames (Heartbeat / BlobNotFound / HelloAuth). */
    static final long MAX_PENDING_CONTROL_BYTES = 64L * 1024L;
    static final long DEFAULT_READ_IDLE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(45);
    private static final int MAX_DISK_READ_QUEUE = 256;
    private static final int MAX_CANCELLED_REQ_HISTORY = 4_096;
    private static final long CANCELLED_HISTORY_TTL_NANOS = TimeUnit.SECONDS.toNanos(60);

    public record PublicationNamespace(long epoch, CdnIdentity identity) {}

    enum QuotaReserveStatus {
        RESERVED,
        OVERLOADED,
        CANCELLED_OR_CLOSED
    }

    static final class ChunkedBlobStream {
        final long requestId;
        final long hash64;
        final int totalLength;
        final Runnable abortAction;
        volatile FileChannel channel;
        int nextChunkIndex = 0;
        int nextByteOffset = 0;
        /** Remaining pre-reserved framed bytes not yet transferred into a {@link ConnectionState.QueuedFrame}; guarded by {@code sendLock}. */
        long unallocatedReservedBytes;
        volatile boolean aborted = false;

        ChunkedBlobStream(
                long requestId,
                long hash64,
                int totalLength,
                long totalReservedBytes,
                Runnable abortAction) {
            this.requestId = requestId;
            this.hash64 = hash64;
            this.totalLength = totalLength;
            this.unallocatedReservedBytes = totalReservedBytes;
            this.abortAction = abortAction;
        }

        boolean bindChannel(FileChannel ch) {
            this.channel = ch;
            if (aborted) {
                closeChannelQuietly();
                return false;
            }
            return true;
        }

        void closeChannelQuietly() {
            FileChannel ch = this.channel;
            this.channel = null;
            if (ch != null) {
                try {
                    ch.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    static final class ConnectionState {
        record QueuedFrame(
                byte[] payload,
                boolean priorityControl,
                long requestId,
                ChunkedBlobStream parentStream,
                Runnable abortAction
        ) {
            QueuedFrame(byte[] payload, boolean priorityControl, Runnable abortAction) {
                this(payload, priorityControl, 0L, null, abortAction);
            }
        }

        final WebSocket ws;
        final OutboundWsListener listener;
        final String helloNonce;
        final CdnIdentity handshakeIdentity;
        final long handshakeEpoch;
        final AtomicLong lastInboundNanos;
        final Object sendLock = new Object();
        final AtomicLong pendingBytes = new AtomicLong(0L);
        final AtomicLong pendingControlBytes = new AtomicLong(0L);
        final ArrayDeque<QueuedFrame> controlSendQueue = new ArrayDeque<>();
        final ArrayDeque<QueuedFrame> dataSendQueue = new ArrayDeque<>();
        final ConcurrentHashMap<Long, ChunkedBlobStream> activeStreams = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Long> cancelledReqIds = new ConcurrentHashMap<>();
        boolean sendPumpActive = false;
        volatile boolean authenticated = false;
        volatile boolean retired = false;
        volatile ScheduledFuture<?> handshakeTimeout;
        volatile Consumer<ChunkedBlobStream> nextChunkDispatcher;
        volatile BiConsumer<Long, Integer> afterChunkSentHookForTest;

        ConnectionState(
                WebSocket ws,
                OutboundWsListener listener,
                String helloNonce,
                CdnIdentity handshakeIdentity,
                long handshakeEpoch,
                long nowNanos) {
            this.ws = ws;
            this.listener = listener;
            this.helloNonce = helloNonce;
            this.handshakeIdentity = handshakeIdentity;
            this.handshakeEpoch = handshakeEpoch;
            this.lastInboundNanos = new AtomicLong(nowNanos);
        }

        void touchInbound(long nowNanos) {
            lastInboundNanos.set(nowNanos);
        }

        boolean isCancelled(long reqId) {
            return reqId != 0L && cancelledReqIds.containsKey(reqId);
        }

        void cancelBlobRequest(long reqId, long nowNanos) {
            if (reqId == 0L) return;
            if (cancelledReqIds.size() >= MAX_CANCELLED_REQ_HISTORY) {
                cancelledReqIds.entrySet().removeIf(e -> nowNanos - e.getValue() > CANCELLED_HISTORY_TTL_NANOS);
                if (cancelledReqIds.size() >= MAX_CANCELLED_REQ_HISTORY) {
                    cancelledReqIds.clear();
                }
            }
            cancelledReqIds.put(reqId, nowNanos);

            ChunkedBlobStream cancelledStream;
            synchronized (sendLock) {
                var it = dataSendQueue.iterator();
                while (it.hasNext()) {
                    QueuedFrame qf = it.next();
                    if (qf.requestId() == reqId) {
                        it.remove();
                        pendingBytes.addAndGet(-qf.payload().length);
                    }
                }
                cancelledStream = activeStreams.remove(reqId);
                if (cancelledStream != null) {
                    cancelledStream.aborted = true;
                    long rem = cancelledStream.unallocatedReservedBytes;
                    cancelledStream.unallocatedReservedBytes = 0L;
                    if (rem > 0L) {
                        pendingBytes.addAndGet(-rem);
                    }
                }
            }
            if (cancelledStream != null) {
                cancelledStream.closeChannelQuietly();
            }
        }

        static boolean isPriorityControlFrame(TunnelWireCodec.Frame frame) {
            return frame instanceof TunnelWireCodec.Heartbeat
                    || frame instanceof TunnelWireCodec.BlobNotFound
                    || frame instanceof TunnelWireCodec.HelloAuth
                    || frame instanceof TunnelWireCodec.BlobCancel;
        }

        static boolean canAdmitPayloadBytes(long currentPendingBytes, int payloadBytes) {
            if (payloadBytes < 0 || payloadBytes > TunnelWireCodec.MAX_FRAME_BYTES) {
                return false;
            }
            if (currentPendingBytes <= 0L) {
                return true; // Idle queue admits a single legal frame up to MAX_FRAME_BYTES (~64 MiB)!
            }
            return currentPendingBytes + payloadBytes <= MAX_PENDING_OUTBOUND_BYTES;
        }

        static boolean canAdmitStreamTotalBytes(long currentPendingBytes, long totalFramedBytes) {
            if (totalFramedBytes <= 0L || totalFramedBytes > V22Codec.MAX_WIRE_BYTES + 65_536L) {
                return false;
            }
            if (currentPendingBytes <= 0L) {
                return true; // Idle queue admits a single legal stream up to MAX_WIRE_BYTES (~64 MiB)!
            }
            return currentPendingBytes + totalFramedBytes <= MAX_PENDING_OUTBOUND_BYTES;
        }

        static boolean canAdmitControlPayloadBytes(long currentPendingControlBytes, int payloadBytes) {
            if (payloadBytes < 0 || payloadBytes > TunnelWireCodec.PRE_AUTH_MAX_FRAME_BYTES) {
                return false;
            }
            return currentPendingControlBytes + payloadBytes <= MAX_PENDING_CONTROL_BYTES;
        }

        QuotaReserveStatus tryReserveSingleFrameBytes(long reqId, int encodedBytes) {
            synchronized (sendLock) {
                if (retired || isCancelled(reqId) || ws.isOutputClosed() || ws.isInputClosed()) {
                    return QuotaReserveStatus.CANCELLED_OR_CLOSED;
                }
                if (!canAdmitPayloadBytes(pendingBytes.get(), encodedBytes)) {
                    return QuotaReserveStatus.OVERLOADED;
                }
                pendingBytes.addAndGet(encodedBytes);
                return QuotaReserveStatus.RESERVED;
            }
        }

        void releaseReservedBytes(long bytes) {
            if (bytes > 0L) {
                synchronized (sendLock) {
                    pendingBytes.addAndGet(-bytes);
                }
            }
        }

        boolean enqueuePreReservedDataFrame(long reqId, byte[] payload, Runnable abortAction) {
            QueuedFrame toStartNow = null;
            synchronized (sendLock) {
                if (retired || isCancelled(reqId) || ws.isOutputClosed() || ws.isInputClosed()) {
                    pendingBytes.addAndGet(-payload.length);
                    return false;
                }
                dataSendQueue.addLast(new QueuedFrame(payload, false, reqId, null, abortAction));
                if (!sendPumpActive) {
                    sendPumpActive = true;
                    toStartNow = pollNextFrameLocked();
                }
            }
            if (toStartNow != null) {
                drainSendPump(toStartNow);
            }
            return true;
        }

        QuotaReserveStatus tryReserveChunkedStream(
                long reqId,
                long hash64,
                int totalLength,
                long totalFramedBytes,
                Runnable abortAction,
                ChunkedBlobStream[] outStream) {
            synchronized (sendLock) {
                if (retired || isCancelled(reqId) || ws.isOutputClosed() || ws.isInputClosed()) {
                    return QuotaReserveStatus.CANCELLED_OR_CLOSED;
                }
                if (!canAdmitStreamTotalBytes(pendingBytes.get(), totalFramedBytes)) {
                    return QuotaReserveStatus.OVERLOADED;
                }
                pendingBytes.addAndGet(totalFramedBytes);
                ChunkedBlobStream stream = new ChunkedBlobStream(
                        reqId, hash64, totalLength, totalFramedBytes, abortAction);
                activeStreams.put(reqId, stream);
                outStream[0] = stream;
                return QuotaReserveStatus.RESERVED;
            }
        }

        boolean enqueueStreamChunk(ChunkedBlobStream stream, byte[] chunkFramePayload) {
            QueuedFrame toStartNow = null;
            boolean abortedNow = false;
            synchronized (sendLock) {
                if (retired || stream.aborted || isCancelled(stream.requestId)
                        || ws.isOutputClosed() || ws.isInputClosed()) {
                    stream.aborted = true;
                    activeStreams.remove(stream.requestId, stream);
                    long rem = stream.unallocatedReservedBytes;
                    stream.unallocatedReservedBytes = 0L;
                    if (rem > 0L) {
                        pendingBytes.addAndGet(-rem);
                    }
                    abortedNow = true;
                } else {
                    stream.unallocatedReservedBytes -= chunkFramePayload.length;
                    dataSendQueue.addLast(new QueuedFrame(
                            chunkFramePayload, false, stream.requestId, stream, stream.abortAction));
                    if (!sendPumpActive) {
                        sendPumpActive = true;
                        toStartNow = pollNextFrameLocked();
                    }
                }
            }
            if (abortedNow) {
                stream.closeChannelQuietly();
                return false;
            }
            if (toStartNow != null) {
                drainSendPump(toStartNow);
            }
            return true;
        }

        void abortStreamAndReleaseRemaining(ChunkedBlobStream stream) {
            if (stream == null) return;
            synchronized (sendLock) {
                stream.aborted = true;
                activeStreams.remove(stream.requestId, stream);
                long rem = stream.unallocatedReservedBytes;
                stream.unallocatedReservedBytes = 0L;
                if (rem > 0L) {
                    pendingBytes.addAndGet(-rem);
                }
            }
            stream.closeChannelQuietly();
        }

        boolean sendFrame(TunnelWireCodec.Frame frame, Runnable abortAction) {
            if (retired || ws.isOutputClosed() || ws.isInputClosed()) {
                return false;
            }
            byte[] payload = TunnelWireCodec.encode(frame);
            return sendEncodedPayload(payload, isPriorityControlFrame(frame), abortAction);
        }

        boolean sendEncodedPayload(byte[] payload, Runnable abortAction) {
            return sendEncodedPayload(payload, false, abortAction);
        }

        boolean sendEncodedPayload(byte[] payload, boolean priorityControl, Runnable abortAction) {
            QueuedFrame toStartNow = null;
            synchronized (sendLock) {
                if (retired || ws.isOutputClosed() || ws.isInputClosed()) {
                    return false;
                }
                if (priorityControl) {
                    if (!canAdmitControlPayloadBytes(pendingControlBytes.get(), payload.length)) {
                        return false;
                    }
                    pendingControlBytes.addAndGet(payload.length);
                    controlSendQueue.addLast(new QueuedFrame(payload, true, abortAction));
                } else {
                    if (!canAdmitPayloadBytes(pendingBytes.get(), payload.length)) {
                        return false;
                    }
                    pendingBytes.addAndGet(payload.length);
                    dataSendQueue.addLast(new QueuedFrame(payload, false, abortAction));
                }
                if (!sendPumpActive) {
                    sendPumpActive = true;
                    toStartNow = pollNextFrameLocked();
                }
            }
            if (toStartNow != null) {
                drainSendPump(toStartNow);
            }
            return true;
        }

        private QueuedFrame pollNextFrameLocked() {
            // Strictly prioritize controlSendQueue (Heartbeat / BlobNotFound / HelloAuth) ahead of queued terrain blobs!
            QueuedFrame ctrl = controlSendQueue.pollFirst();
            if (ctrl != null) {
                return ctrl;
            }
            while (!dataSendQueue.isEmpty()) {
                QueuedFrame next = dataSendQueue.pollFirst();
                if (next.requestId() != 0L && isCancelled(next.requestId())) {
                    pendingBytes.addAndGet(-next.payload().length);
                    continue;
                }
                return next;
            }
            return null;
        }

        private void drainSendPump(QueuedFrame initial) {
            QueuedFrame current = initial;
            while (current != null) {
                final QueuedFrame frame = current;
                CompletableFuture<WebSocket> sendFuture;
                try {
                    if (retired || ws.isOutputClosed() || ws.isInputClosed()) {
                        finishFrameAndPollNext(frame, new IllegalStateException("WebSocket closed"));
                        return;
                    }
                    sendFuture = ws.sendBinary(ByteBuffer.wrap(frame.payload()), true);
                } catch (Throwable syncThrow) {
                    finishFrameAndPollNext(frame, syncThrow);
                    return;
                }

                // Iterative fast-path when sendBinary completes immediately (zero stack growth)
                if (sendFuture.isDone()) {
                    Throwable syncErr = null;
                    if (sendFuture.isCompletedExceptionally()) {
                        try {
                            sendFuture.join();
                        } catch (Throwable t) {
                            syncErr = t;
                        }
                    }
                    current = finishFrameAndPollNext(frame, syncErr);
                    continue;
                }

                // Async handoff: 0 = registering, 1 = caller returned, 2 = completed concurrently during registration.
                // Store err BEFORE compareAndSet(0, 2) so volatile release -> failed-CAS acquire establishes happens-before!
                final AtomicInteger handoff = new AtomicInteger(0);
                final Throwable[] inlineErr = new Throwable[1];
                sendFuture.whenComplete((res, err) -> {
                    inlineErr[0] = err;
                    if (handoff.compareAndSet(0, 2)) {
                        return;
                    }
                    QueuedFrame next = finishFrameAndPollNext(frame, err);
                    if (next != null) {
                        drainSendPump(next);
                    }
                });
                if (handoff.compareAndSet(0, 1)) {
                    return;
                }
                current = finishFrameAndPollNext(frame, inlineErr[0]);
            }
        }

        private QueuedFrame finishFrameAndPollNext(QueuedFrame finished, Throwable err) {
            if (finished.priorityControl()) {
                pendingControlBytes.addAndGet(-finished.payload().length);
            } else {
                pendingBytes.addAndGet(-finished.payload().length);
            }
            List<ChunkedBlobStream> streamsToClose = null;
            if (err != null) {
                synchronized (sendLock) {
                    streamsToClose = clearPendingQueuesLocked();
                    sendPumpActive = false;
                }
                closeStreamsOutsideLock(streamsToClose);
                if (!retired && finished.abortAction() != null) {
                    finished.abortAction().run();
                }
                return null;
            }

            ChunkedBlobStream finishedStream = finished.parentStream();
            int completedChunkIdx = -1;
            boolean scheduleMore = false;
            boolean closeCompletedStream = false;
            if (finishedStream != null) {
                completedChunkIdx = finishedStream.nextChunkIndex - 1;
                if (finishedStream.nextByteOffset >= finishedStream.totalLength) {
                    activeStreams.remove(finishedStream.requestId, finishedStream);
                    closeCompletedStream = true;
                } else if (retired || finishedStream.aborted || isCancelled(finishedStream.requestId)) {
                    abortStreamAndReleaseRemaining(finishedStream);
                } else {
                    scheduleMore = true;
                }
            }

            BiConsumer<Long, Integer> testHook = this.afterChunkSentHookForTest;
            if (testHook != null && finishedStream != null && completedChunkIdx >= 0) {
                testHook.accept(finishedStream.requestId, completedChunkIdx);
                if (scheduleMore && (retired || finishedStream.aborted || isCancelled(finishedStream.requestId))) {
                    abortStreamAndReleaseRemaining(finishedStream);
                    scheduleMore = false;
                }
            }

            if (closeCompletedStream) {
                finishedStream.closeChannelQuietly();
            } else if (scheduleMore) {
                Consumer<ChunkedBlobStream> disp = this.nextChunkDispatcher;
                if (disp != null) {
                    disp.accept(finishedStream);
                }
            }

            QueuedFrame next;
            synchronized (sendLock) {
                if (retired || ws.isOutputClosed() || ws.isInputClosed()) {
                    streamsToClose = clearPendingQueuesLocked();
                    sendPumpActive = false;
                    next = null;
                } else {
                    next = pollNextFrameLocked();
                    if (next == null) {
                        sendPumpActive = false;
                    }
                }
            }
            closeStreamsOutsideLock(streamsToClose);
            return next;
        }

        private List<ChunkedBlobStream> clearPendingQueuesLocked() {
            while (!controlSendQueue.isEmpty()) {
                QueuedFrame dropped = controlSendQueue.pollFirst();
                pendingControlBytes.addAndGet(-dropped.payload().length);
            }
            while (!dataSendQueue.isEmpty()) {
                QueuedFrame dropped = dataSendQueue.pollFirst();
                pendingBytes.addAndGet(-dropped.payload().length);
            }
            if (activeStreams.isEmpty()) {
                return null;
            }
            List<ChunkedBlobStream> toClose = new ArrayList<>(activeStreams.size());
            for (ChunkedBlobStream s : activeStreams.values()) {
                s.aborted = true;
                long rem = s.unallocatedReservedBytes;
                s.unallocatedReservedBytes = 0L;
                if (rem > 0L) {
                    pendingBytes.addAndGet(-rem);
                }
                toClose.add(s);
            }
            activeStreams.clear();
            return toClose;
        }

        private static void closeStreamsOutsideLock(List<ChunkedBlobStream> streams) {
            if (streams == null) return;
            for (ChunkedBlobStream s : streams) {
                s.closeChannelQuietly();
            }
        }

        boolean isOpen() {
            return !retired && !ws.isOutputClosed() && !ws.isInputClosed();
        }

        void retire() {
            retired = true;
            authenticated = false;
            List<ChunkedBlobStream> streamsToClose;
            synchronized (sendLock) {
                streamsToClose = clearPendingQueuesLocked();
            }
            closeStreamsOutsideLock(streamsToClose);
            ScheduledFuture<?> f = handshakeTimeout;
            if (f != null) {
                f.cancel(false);
                handshakeTimeout = null;
            }
            try {
                ws.abort();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private final MctgSubServerConfig config;
    private final V22RegionStore store;
    private final String logPrefix;
    private final LongSupplier nanoClock;
    private volatile long readIdleTimeoutNanos;

    private volatile CdnIdentity identity;
    private volatile String negotiatedCdnBaseUrl = "";
    private volatile boolean negotiatedCdnRequired;
    private volatile BiConsumer<String, Boolean> onAuthenticatedListener;
    private volatile Runnable onIdentitySwitchedListener;

    private final ExecutorService orderedExecutor;
    private final ThreadPoolExecutor diskReadPool;
    private final ExecutorService chunkStreamExecutor;
    private final ScheduledThreadPoolExecutor scheduler;
    private final HttpClient jdkHttp;

    private final Object stateLock = new Object();
    private volatile ConnectionState activeConnection;
    private volatile ScheduledFuture<?> pendingRetryTask;
    private final AtomicBoolean dialInProgress = new AtomicBoolean(false);
    private final AtomicLong dialGeneration = new AtomicLong(1L);
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public SubServerTunnelService(MctgSubServerConfig config, CdnIdentity initialIdentity, V22RegionStore store) {
        this(config, initialIdentity, store, "vss-mctg sub-server", System::nanoTime, DEFAULT_READ_IDLE_TIMEOUT_NANOS);
    }

    public SubServerTunnelService(
            MctgSubServerConfig config,
            CdnIdentity initialIdentity,
            V22RegionStore store,
            String logPrefix) {
        this(config, initialIdentity, store, logPrefix, System::nanoTime, DEFAULT_READ_IDLE_TIMEOUT_NANOS);
    }

    SubServerTunnelService(
            MctgSubServerConfig config,
            CdnIdentity initialIdentity,
            V22RegionStore store,
            String logPrefix,
            LongSupplier nanoClock,
            long readIdleTimeoutNanos) {
        this.config = Objects.requireNonNull(config, "config");
        this.identity = Objects.requireNonNull(initialIdentity, "initialIdentity");
        this.store = Objects.requireNonNull(store, "store");
        this.logPrefix = (logPrefix == null || logPrefix.isBlank()) ? "vss-mctg sub-server" : logPrefix;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.readIdleTimeoutNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(100), readIdleTimeoutNanos);
        this.negotiatedCdnRequired = config.cdnRequired;

        this.orderedExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vss-mctg-tunnel-ord");
            t.setDaemon(true);
            return t;
        });
        int readThreads = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 2, 8);
        this.diskReadPool = new ThreadPoolExecutor(
                readThreads, readThreads, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(MAX_DISK_READ_QUEUE),
                r -> {
                    Thread t = new Thread(r, "vss-mctg-tunnel-read");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.chunkStreamExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "vss-mctg-tunnel-stream");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "vss-mctg-tunnel-sched");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);
        this.jdkHttp = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .build();
    }

    /** Invoked with {@code (effectiveCdnBaseUrl, effectiveCdnRequired)} whenever tunnel auth succeeds. */
    public void setOnAuthenticatedListener(BiConsumer<String, Boolean> listener) {
        this.onAuthenticatedListener = listener;
    }

    /** Optional hook invoked right after {@link #rotateIdentityAndReconnect} switches {@link V22RegionStore}. */
    public void setOnIdentitySwitchedListener(Runnable listener) {
        this.onIdentitySwitchedListener = listener;
    }

    ConnectionState activeConnectionForTest() {
        return activeConnection;
    }

    static long computeReconnectDelaySec(int failureCount) {
        int clampedExp = Math.clamp(failureCount - 1, 0, 5);
        return Math.min(60L, 3L * (1L << clampedExp));
    }

    public String effectiveCdnBaseUrl() {
        if (config.cdnPublicBaseUrl != null && !config.cdnPublicBaseUrl.isBlank()) {
            return config.cdnPublicBaseUrl.trim();
        }
        return negotiatedCdnBaseUrl;
    }

    public boolean effectiveCdnRequired() {
        return negotiatedCdnRequired;
    }

    public boolean isConnected() {
        ConnectionState c = activeConnection;
        return c != null && c.authenticated && c.isOpen();
    }

    public PublicationNamespace publicationNamespace() {
        return new PublicationNamespace(store.currentEpoch(), identity);
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (config.tunnelMode == MctgSubServerConfig.TunnelMode.DISABLED) {
            return;
        }
        connectToBridge();
        long watchdogPeriodMs = Math.clamp(TimeUnit.NANOSECONDS.toMillis(readIdleTimeoutNanos) / 3L, 50L, 15_000L);
        scheduler.scheduleWithFixedDelay(
                this::sendHeartbeatAndCheckWatchdog, watchdogPeriodMs, watchdogPeriodMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Switches {@link CdnIdentity} into a clean isolated directory via {@link V22RegionStore#switchIdentity}
     * (never deleting old identity files!), resets dial state without deadlocking, and reconnects immediately.
     */
    public boolean rotateIdentityAndReconnect(CdnIdentity nextIdentity) {
        if (nextIdentity == null) return false;
        Runnable switchedHook;
        synchronized (stateLock) {
            ConnectionState cur = activeConnection;
            if (nextIdentity.equals(identity) && cur != null && cur.handshakeEpoch == store.currentEpoch()) {
                return true;
            }
            activeConnection = null;
            if (cur != null) {
                cur.retire();
            }
            ScheduledFuture<?> retry = pendingRetryTask;
            if (retry != null) {
                retry.cancel(false);
                pendingRetryTask = null;
            }
            try {
                store.switchIdentity(nextIdentity);
            } catch (Exception ioFailure) {
                LSSLogger.error("Failed switching V22RegionStore identity directory", ioFailure);
                return false;
            }
            identity = nextIdentity;
            dialGeneration.incrementAndGet();
            dialInProgress.set(false);
            consecutiveFailures.set(0);
            switchedHook = this.onIdentitySwitchedListener;
            if (started.get() && !closed.get() && config.tunnelMode == MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE) {
                scheduler.execute(this::connectToBridge);
            }
        }
        if (switchedHook != null) {
            try {
                switchedHook.run();
            } catch (Throwable t) {
                LSSLogger.warn(logPrefix + ": onIdentitySwitchedListener error: " + t.getMessage());
            }
        }
        return true;
    }

    private void connectToBridge() {
        if (closed.get() || config.tunnelMode == MctgSubServerConfig.TunnelMode.DISABLED) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(config.bridgeTunnelUrl);
        } catch (IllegalArgumentException badUri) {
            LSSLogger.error(logPrefix + ": invalid bridge_tunnel_url: " + config.bridgeTunnelUrl);
            return;
        }
        if (!dialInProgress.compareAndSet(false, true)) {
            return;
        }
        long myDialGen = dialGeneration.get();
        OutboundWsListener listener = new OutboundWsListener(myDialGen);
        jdkHttp.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .buildAsync(uri, listener)
                .whenComplete((ws, err) -> {
                    // Always clear dialInProgress on completion so subsequent reconnects/rotations never deadlock!
                    if (myDialGen == dialGeneration.get()) {
                        dialInProgress.set(false);
                    }
                    if (err != null || ws == null) {
                        if (myDialGen == dialGeneration.get() && !closed.get()) {
                            logConnectFailure(uri, err);
                            listener.scheduleReconnectFromFailure();
                        }
                        return;
                    }
                    ConnectionState conn;
                    synchronized (stateLock) {
                        if (closed.get() || myDialGen != dialGeneration.get()) {
                            try { ws.abort(); } catch (RuntimeException ignored) {}
                            return;
                        }
                        conn = new ConnectionState(
                                ws,
                                listener,
                                TunnelWireCodec.randomNonce(16),
                                identity,
                                store.currentEpoch(),
                                nanoClock.getAsLong());
                        final ConnectionState boundConn = conn;
                        boundConn.nextChunkDispatcher = stream -> scheduleNextStreamChunk(boundConn, stream);
                        listener.bind(conn);
                    }
                    if (listener.disconnectHandled.get()) {
                        conn.retire();
                        return;
                    }
                    long nowSec = Instant.now().getEpochSecond();
                    String hmac = TunnelWireCodec.computeHelloHmacHex(
                            config.tunnelSecretBytes(), conn.handshakeIdentity, nowSec, conn.helloNonce);
                    conn.handshakeTimeout = scheduler.schedule(() -> {
                        if (!conn.authenticated && !conn.retired) {
                            LSSLogger.warn(logPrefix + ": tunnel handshake timed out after 10s; reconnecting");
                            listener.abortAndReconnect();
                        }
                    }, 10, TimeUnit.SECONDS);
                    conn.sendFrame(
                            new TunnelWireCodec.HelloAuth(conn.handshakeIdentity, nowSec, conn.helloNonce, hmac),
                            listener::abortAndReconnect);
                });
    }

    private void logConnectFailure(URI uri, Throwable err) {
        Throwable root = err;
        while (root instanceof CompletionException && root.getCause() != null) {
            root = root.getCause();
        }
        String detail = root == null ? "unknown error" : (root.getClass().getSimpleName() + ": " + root.getMessage());
        String hint = "";
        boolean is404 = (root instanceof WebSocketHandshakeException wse
                && wse.getResponse() != null && wse.getResponse().statusCode() == 404);
        if (is404 || uri.getPath() != null && uri.getPath().contains("/v1/tunnel")) {
            hint = " [Hint: v22 Velocity Bridge listens on '" + TUNNEL_PATH
                    + "' — legacy '/v1/tunnel' was removed in v22; check bridge_tunnel_url]";
        }
        LSSLogger.warn(logPrefix + ": failed connecting to Velocity Bridge at " + uri + " (" + detail + ")" + hint);
    }

    private void sendHeartbeatAndCheckWatchdog() {
        ConnectionState conn = activeConnection;
        if (conn == null || !conn.authenticated || !conn.isOpen()) {
            return;
        }
        long idleNanos = nanoClock.getAsLong() - conn.lastInboundNanos.get();
        if (idleNanos > readIdleTimeoutNanos) {
            LSSLogger.warn(logPrefix + ": tunnel read watchdog expired ("
                    + TimeUnit.NANOSECONDS.toSeconds(idleNanos) + "s idle); reconnecting");
            conn.listener.abortAndReconnect();
            return;
        }
        conn.sendFrame(new TunnelWireCodec.Heartbeat(System.currentTimeMillis()), conn.listener::abortAndReconnect);
    }

    private void handleDecodedFrame(OutboundWsListener listener, ConnectionState conn, byte[] raw) {
        if (conn == null || conn.retired || closed.get()) {
            return;
        }
        conn.touchInbound(nanoClock.getAsLong());
        TunnelWireCodec.Frame decoded;
        try {
            decoded = TunnelWireCodec.decode(raw);
        } catch (RuntimeException badFrame) {
            LSSLogger.warn(logPrefix + ": malformed tunnel frame from Bridge (" + badFrame.getMessage() + "); reconnecting");
            listener.abortAndReconnect();
            return;
        }

        if (!conn.authenticated) {
            if (!(decoded instanceof TunnelWireCodec.HelloAck ack)) {
                LSSLogger.warn(logPrefix + ": unexpected pre-auth frame from Bridge; closing tunnel");
                listener.abortAndReconnect();
                return;
            }
            if (!ack.accepted()) {
                LSSLogger.warn(logPrefix + ": Velocity Bridge rejected tunnel HelloAuth: " + ack.message());
                listener.abortAndReconnect();
                return;
            }
            if (!TunnelWireCodec.verifyHelloAckHmac(
                    config.tunnelSecretBytes(), conn.handshakeIdentity, conn.helloNonce, ack)) {
                LSSLogger.warn(logPrefix + ": HelloAck HMAC verification failed (check tunnel_shared_secret!); closing tunnel");
                listener.abortAndReconnect();
                return;
            }
            ScheduledFuture<?> hsTimer = conn.handshakeTimeout;
            if (hsTimer != null) {
                hsTimer.cancel(false);
                conn.handshakeTimeout = null;
            }
            synchronized (stateLock) {
                if (closed.get() || conn.retired
                        || !conn.handshakeIdentity.equals(identity)
                        || conn.handshakeEpoch != store.currentEpoch()) {
                    listener.abortAndReconnect();
                    return;
                }
                conn.authenticated = true;
                consecutiveFailures.set(0);
                this.negotiatedCdnBaseUrl = ack.cdnPublicBaseUrl();
                this.negotiatedCdnRequired = ack.cdnRequired();
                ConnectionState prev = activeConnection;
                activeConnection = conn;
                if (prev != null && prev != conn) {
                    prev.retire();
                }
            }
            LSSLogger.info(logPrefix + " v22 tunnel authenticated with Velocity Bridge (server="
                    + conn.handshakeIdentity.serverId() + ", cdn=" + effectiveCdnBaseUrl() + ")");
            BiConsumer<String, Boolean> cb = onAuthenticatedListener;
            if (cb != null) {
                try {
                    cb.accept(effectiveCdnBaseUrl(), effectiveCdnRequired());
                } catch (Throwable t) {
                    LSSLogger.warn(logPrefix + ": onAuthenticatedListener error: " + t.getMessage());
                }
            }
            return;
        }

        if (activeConnection != conn) {
            return;
        }
        if (decoded instanceof TunnelWireCodec.Heartbeat) {
            // Inbound heartbeat echo already refreshed lastInboundNanos above.
            return;
        }
        if (decoded instanceof TunnelWireCodec.BlobCancel cancel) {
            conn.cancelBlobRequest(cancel.requestId(), nanoClock.getAsLong());
            return;
        }
        if (decoded instanceof TunnelWireCodec.BlobReq req) {
            handleBlobReq(listener, conn, req);
        }
    }

    private void handleBlobReq(OutboundWsListener listener, ConnectionState conn, TunnelWireCodec.BlobReq req) {
        if (conn.isCancelled(req.requestId())) {
            return;
        }
        if (conn.handshakeEpoch != store.currentEpoch()
                || !store.isBlobAvailableInRam(req.kind(), req.dimKey(), req.x(), req.z(), req.hash64())) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            return;
        }
        try {
            diskReadPool.execute(() -> serveBlobReqOnDiskPool(listener, conn, req));
        } catch (RejectedExecutionException overloaded) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), true), listener::abortAndReconnect);
        }
    }

    private void serveBlobReqOnDiskPool(
            OutboundWsListener listener,
            ConnectionState conn,
            TunnelWireCodec.BlobReq req) {
        if (conn.retired || activeConnection != conn || closed.get() || conn.isCancelled(req.requestId())) {
            return;
        }
        if (conn.handshakeEpoch != store.currentEpoch()
                || !store.isBlobAvailableInRam(req.kind(), req.dimKey(), req.x(), req.z(), req.hash64())) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            return;
        }
        String normDim;
        try {
            normDim = CdnUrlSchema.normalizeDimSegment(req.dimKey());
        } catch (IllegalArgumentException badDim) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            return;
        }
        Path p = (req.kind() == V22Codec.KIND_BASE)
                ? store.baseFilePath(normDim, req.x(), req.z(), req.hash64())
                : store.deltaFilePath(normDim, req.x(), req.z(), req.hash64());

        // Pre-validate size BEFORE reading file bytes or allocating buffers!
        long fileSize;
        try {
            fileSize = Files.size(p);
        } catch (NoSuchFileException missing) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            return;
        } catch (IOException ioe) {
            LSSLogger.warn(logPrefix + ": failed statting v22 blob " + p.getFileName() + ": " + ioe.getMessage());
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            return;
        }
        if (fileSize < V22Codec.HEADER_BYTES || fileSize > V22Codec.MAX_WIRE_BYTES) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            return;
        }
        int totalLen = (int) fileSize;

        // Fast single-frame path for blobs <= 256 KiB (zero secondary copy: read directly into framed byte[])
        if (totalLen <= TunnelWireCodec.BLOB_CHUNK_BYTES) {
            int hdrLen = TunnelWireCodec.blobRespHeaderSize(totalLen);
            int encodedLen = hdrLen + totalLen;
            QuotaReserveStatus status = conn.tryReserveSingleFrameBytes(req.requestId(), encodedLen);
            if (status == QuotaReserveStatus.OVERLOADED) {
                conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), true), listener::abortAndReconnect);
                return;
            }
            if (status != QuotaReserveStatus.RESERVED) {
                return;
            }
            byte[] framePayload = new byte[encodedLen];
            TunnelWireCodec.writeBlobRespHeader(framePayload, 0, req.requestId(), req.hash64(), totalLen);
            boolean readOk = false;
            try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
                if (ch.size() == totalLen
                        && readFullyAt(ch, framePayload, hdrLen, totalLen, 0L)
                        && conn.handshakeEpoch == store.currentEpoch()
                        && store.isBlobAvailableInRam(req.kind(), req.dimKey(), req.x(), req.z(), req.hash64())) {
                    readOk = true;
                }
            } catch (IOException ignored) {
            }
            if (!readOk) {
                conn.releaseReservedBytes(encodedLen);
                if (!conn.isCancelled(req.requestId())) {
                    conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
                }
                return;
            }
            conn.enqueuePreReservedDataFrame(req.requestId(), framePayload, listener::abortAndReconnect);
            return;
        }

        // Streaming 256 KiB BlobChunk path for blobs > 256 KiB:
        // Reserves full outbound quota upfront, allocates only one ~256 KiB slice at a time,
        // lets Heartbeat/BlobNotFound preempt between every slice, and aborts immediately on BlobCancel(reqId).
        long totalFramedBytes = TunnelWireCodec.computeTotalChunkedFrameBytes(totalLen);
        ChunkedBlobStream[] holder = new ChunkedBlobStream[1];
        QuotaReserveStatus status = conn.tryReserveChunkedStream(
                req.requestId(), req.hash64(), totalLen, totalFramedBytes, listener::abortAndReconnect, holder);
        if (status == QuotaReserveStatus.OVERLOADED) {
            conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), true), listener::abortAndReconnect);
            return;
        }
        if (status != QuotaReserveStatus.RESERVED) {
            return;
        }
        ChunkedBlobStream stream = holder[0];
        FileChannel ch = null;
        try {
            ch = FileChannel.open(p, StandardOpenOption.READ);
            if (ch.size() != totalLen
                    || conn.handshakeEpoch != store.currentEpoch()
                    || !store.isBlobAvailableInRam(req.kind(), req.dimKey(), req.x(), req.z(), req.hash64())) {
                ch.close();
                conn.abortStreamAndReleaseRemaining(stream);
                if (!conn.isCancelled(req.requestId())) {
                    conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
                }
                return;
            }
            if (!stream.bindChannel(ch)) {
                conn.abortStreamAndReleaseRemaining(stream);
                return;
            }
        } catch (IOException ioe) {
            if (ch != null) {
                try { ch.close(); } catch (IOException ignored) {}
            }
            conn.abortStreamAndReleaseRemaining(stream);
            if (!conn.isCancelled(req.requestId())) {
                conn.sendFrame(new TunnelWireCodec.BlobNotFound(req.requestId(), false), listener::abortAndReconnect);
            }
            return;
        }

        produceAndEnqueueNextChunk(conn, stream, true);
    }

    private void scheduleNextStreamChunk(ConnectionState conn, ChunkedBlobStream stream) {
        if (closed.get() || conn.retired || stream.aborted || conn.isCancelled(stream.requestId)) {
            conn.abortStreamAndReleaseRemaining(stream);
            return;
        }
        try {
            chunkStreamExecutor.execute(() -> produceAndEnqueueNextChunk(conn, stream, false));
        } catch (RejectedExecutionException closedPool) {
            conn.abortStreamAndReleaseRemaining(stream);
        }
    }

    private void produceAndEnqueueNextChunk(
            ConnectionState conn,
            ChunkedBlobStream stream,
            boolean firstChunk) {
        if (closed.get() || conn.retired || stream.aborted || conn.isCancelled(stream.requestId)) {
            conn.abortStreamAndReleaseRemaining(stream);
            return;
        }
        FileChannel ch = stream.channel;
        if (ch == null) {
            conn.abortStreamAndReleaseRemaining(stream);
            return;
        }
        int chunkIdx = stream.nextChunkIndex;
        int byteOff = stream.nextByteOffset;
        int remaining = stream.totalLength - byteOff;
        if (remaining <= 0) {
            conn.abortStreamAndReleaseRemaining(stream);
            return;
        }
        int sliceLen = Math.min(TunnelWireCodec.BLOB_CHUNK_BYTES, remaining);
        boolean isLast = (byteOff + sliceLen == stream.totalLength);
        int hdrLen = TunnelWireCodec.blobChunkHeaderSize(stream.totalLength, chunkIdx, byteOff, sliceLen);
        byte[] framePayload = new byte[hdrLen + sliceLen];
        TunnelWireCodec.writeBlobChunkHeader(
                framePayload, 0, stream.requestId, stream.hash64,
                stream.totalLength, chunkIdx, byteOff, isLast, sliceLen);
        boolean readOk = false;
        try {
            readOk = readFullyAt(ch, framePayload, hdrLen, sliceLen, byteOff);
        } catch (IOException ignored) {
        }
        if (!readOk || conn.handshakeEpoch != store.currentEpoch()) {
            conn.abortStreamAndReleaseRemaining(stream);
            if (!conn.isCancelled(stream.requestId) && conn.listener != null) {
                conn.sendFrame(new TunnelWireCodec.BlobNotFound(stream.requestId, false),
                        conn.listener::abortAndReconnect);
            }
            return;
        }
        stream.nextChunkIndex = chunkIdx + 1;
        stream.nextByteOffset = byteOff + sliceLen;
        conn.enqueueStreamChunk(stream, framePayload);
    }

    private static boolean readFullyAt(
            FileChannel ch, byte[] dest, int destOffset, int length, long fileOffset) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(dest, destOffset, length);
        long pos = fileOffset;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, pos);
            if (n < 0) {
                return false;
            }
            pos += n;
        }
        return true;
    }

    final class OutboundWsListener implements WebSocket.Listener {
        private final long dialGen;
        private final ByteArrayOutputStream accum = new ByteArrayOutputStream(256);
        final AtomicBoolean disconnectHandled = new AtomicBoolean(false);
        private volatile ConnectionState conn;

        OutboundWsListener(long dialGen) {
            this.dialGen = dialGen;
        }

        void bind(ConnectionState conn) {
            this.conn = conn;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            ConnectionState c = this.conn;
            if (c != null) c.touchInbound(nanoClock.getAsLong());
            return WebSocket.Listener.super.onPing(webSocket, message);
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            ConnectionState c = this.conn;
            if (c != null) c.touchInbound(nanoClock.getAsLong());
            return WebSocket.Listener.super.onPong(webSocket, message);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            ConnectionState c = this.conn;
            if (c != null) {
                c.touchInbound(nanoClock.getAsLong());
            }
            int maxAllowed = (c != null && c.authenticated)
                    ? TunnelWireCodec.MAX_FRAME_BYTES
                    : TunnelWireCodec.PRE_AUTH_MAX_FRAME_BYTES;

            if (last && accum.size() == 0) {
                if (chunk.length > maxAllowed) {
                    abortAndReconnect();
                    return null;
                }
                dispatchOrdered(c, chunk);
                ws.request(1);
                return null;
            }
            if (accum.size() + chunk.length > maxAllowed) {
                accum.reset();
                abortAndReconnect();
                return null;
            }
            accum.writeBytes(chunk);
            if (last) {
                byte[] full = accum.toByteArray();
                accum.reset();
                dispatchOrdered(c, full);
            }
            ws.request(1);
            return null;
        }

        private void dispatchOrdered(ConnectionState c, byte[] raw) {
            if (c == null || closed.get()) return;
            try {
                orderedExecutor.execute(() -> handleDecodedFrame(this, c, raw));
            } catch (RejectedExecutionException ignored) {
            }
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            scheduleReconnectFromFailure();
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            LSSLogger.warn(logPrefix + ": WebSocket tunnel error: " + error.getMessage());
            scheduleReconnectFromFailure();
        }

        void abortAndReconnect() {
            ConnectionState c = this.conn;
            if (c != null) {
                c.retire();
            }
            scheduleReconnectFromFailure();
        }

        void scheduleReconnectFromFailure() {
            if (!disconnectHandled.compareAndSet(false, true)) {
                return;
            }
            ConnectionState c = this.conn;
            synchronized (stateLock) {
                if (c != null) {
                    c.retire();
                    if (activeConnection == c) {
                        activeConnection = null;
                    }
                }
                if (dialGen != dialGeneration.get()) {
                    return; // Superseded by rotateIdentityAndReconnect
                }
                dialInProgress.set(false);
                if (!closed.get() && config.tunnelMode == MctgSubServerConfig.TunnelMode.REVERSE_TO_BRIDGE) {
                    int fails = consecutiveFailures.incrementAndGet();
                    long delaySec = computeReconnectDelaySec(fails);
                    pendingRetryTask = scheduler.schedule(SubServerTunnelService.this::connectToBridge, delaySec, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (stateLock) {
            dialGeneration.incrementAndGet();
            dialInProgress.set(false);
            ScheduledFuture<?> retry = pendingRetryTask;
            if (retry != null) {
                retry.cancel(false);
                pendingRetryTask = null;
            }
            ConnectionState cur = activeConnection;
            activeConnection = null;
            if (cur != null) {
                cur.retire();
            }
        }
        scheduler.shutdownNow();
        orderedExecutor.shutdownNow();
        diskReadPool.shutdownNow();
        chunkStreamExecutor.shutdownNow();
        jdkHttp.shutdownNow();
    }
}
