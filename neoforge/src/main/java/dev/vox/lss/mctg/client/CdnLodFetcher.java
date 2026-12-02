package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import dev.vox.lss.common.cdn.V22Codec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Minimal, high-throughput plain-HTTP v22 CDN LOD fetcher for NeoForge clients.
 *
 * <ul>
 *   <li>Zero Ticket / Auth / URL-signing / Manifest-polling / TilePack-fallback / client-side sleep throttling;</li>
 *   <li>Driven strictly by server-pushed {@link BridgeControlWire.RegionBaselineBatch} and
 *       {@link BridgeControlWire.Beat15sUpdate} (with 0-byte Base fast-forward via {@link V22ClientSyncState});</li>
 *   <li>Delegates pure in-memory region/delta priority &amp; ordering state to {@link CdnClientSessionState};</li>
 *   <li>Persists sync state atomically every 10s to {@code v22-sync.bin} (zero SQLite / per-column fsync).</li>
 * </ul>
 */
public final class CdnLodFetcher implements AutoCloseable {
    static final int MAX_QUEUED_TASKS = CdnClientSessionState.MAX_QUEUED_TASKS;
    static final long MAX_STAGED_BASE_BYTES = 32L * 1024L * 1024L;
    static final long BASE_READ_HARD_TIMEOUT_MS = 30_000L;
    static final long DELTA_READ_HARD_TIMEOUT_MS = 15_000L;
    private static final long AUTH_WARN_INTERVAL_MS = 30_000L;
    private static final int READ_CHUNK_BYTES = 16 * 1024;
    private static final long SYNC_FLUSH_INTERVAL_MS = 10_000L;
    private static final long VIEW_SYNC_MIN_INTERVAL_MS = 1_000L;
    private static final int OUTAGE_FAILURE_THRESHOLD = 5;
    private static final long OUTAGE_BASE_BACKOFF_MS = 5_000L;
    private static final long OUTAGE_MAX_BACKOFF_MS = 60_000L;

    static final int MAX_TRANSIENT_404_RETRIES = 3;
    static final long[] NOT_FOUND_BACKOFF_MS = {500L, 2_000L, 8_000L};

    private static final ScheduledExecutorService READ_TIMEOUT_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "vss-mctg-v22-read-watchdog");
                t.setDaemon(true);
                return t;
            });

    public enum IngestOutcome {
        APPLIED,
        DROPPED_STALE,
        RETRYABLE_NOT_READY
    }

    public interface V22Sink {
        interface DecodeTicket extends AutoCloseable {
            DecodeTicket UNLIMITED = () -> {};

            @Override
            void close();
        }

        default DecodeTicket tryReserveDecodeTicket(byte[] wireBytes, boolean allowBurstWhenEmpty) {
            return DecodeTicket.UNLIMITED;
        }

        default boolean submitBaseWithTicket(
                DecodeTicket ticket,
                int capturedEpoch,
                CdnIdentity expectedIdentity,
                String dimKey,
                int rx16,
                int rz16,
                long expectedHash64,
                byte[] wireBytes,
                long[] clearAbsentSlotsMask,
                BooleanSupplier stillCurrent,
                Consumer<IngestOutcome> onOutcome) {
            boolean ok = false;
            try {
                ok = submitBase(
                        capturedEpoch,
                        expectedIdentity,
                        dimKey,
                        rx16,
                        rz16,
                        expectedHash64,
                        wireBytes,
                        clearAbsentSlotsMask,
                        stillCurrent,
                        onOutcome);
                return ok;
            } finally {
                if (!ok && ticket != null) {
                    ticket.close();
                }
            }
        }

        default boolean submitDeltaWithTicket(
                DecodeTicket ticket,
                int capturedEpoch,
                CdnIdentity expectedIdentity,
                String dimKey,
                int cx,
                int cz,
                long expectedHash64,
                byte[] wireBytes,
                BooleanSupplier stillCurrent,
                Consumer<IngestOutcome> onOutcome) {
            boolean ok = false;
            try {
                ok = submitDelta(
                        capturedEpoch,
                        expectedIdentity,
                        dimKey,
                        cx,
                        cz,
                        expectedHash64,
                        wireBytes,
                        stillCurrent,
                        onOutcome);
                return ok;
            } finally {
                if (!ok && ticket != null) {
                    ticket.close();
                }
            }
        }

        default boolean submitBase(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                   int rx16, int rz16, long expectedHash64, byte[] wireBytes,
                                   Runnable onApplied, Runnable onComplete) {
            return submitBase(capturedEpoch, expectedIdentity, dimKey, rx16, rz16, expectedHash64, wireBytes,
                    () -> true,
                    outcome -> {
                        try {
                            if (outcome == IngestOutcome.APPLIED && onApplied != null) onApplied.run();
                        } finally {
                            if (onComplete != null) onComplete.run();
                        }
                    });
        }
        default boolean submitBase(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                   int rx16, int rz16, long expectedHash64, byte[] wireBytes,
                                   BooleanSupplier stillCurrent, Runnable onApplied, Runnable onComplete) {
            return submitBase(capturedEpoch, expectedIdentity, dimKey, rx16, rz16, expectedHash64, wireBytes,
                    () -> {
                        if (stillCurrent == null || stillCurrent.getAsBoolean()) {
                            if (onApplied != null) onApplied.run();
                        }
                    }, onComplete);
        }
        default boolean submitBase(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                   int rx16, int rz16, long expectedHash64, byte[] wireBytes,
                                   BooleanSupplier stillCurrent, Consumer<IngestOutcome> onOutcome) {
            AtomicBoolean applied = new AtomicBoolean(false);
            return submitBase(capturedEpoch, expectedIdentity, dimKey, rx16, rz16, expectedHash64, wireBytes,
                    stillCurrent,
                    () -> applied.set(true),
                    () -> {
                        if (onOutcome != null) {
                            onOutcome.accept(applied.get() ? IngestOutcome.APPLIED : IngestOutcome.DROPPED_STALE);
                        }
                    });
        }
        default boolean submitBase(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                   int rx16, int rz16, long expectedHash64, byte[] wireBytes,
                                   long[] clearAbsentSlotsMask,
                                   BooleanSupplier stillCurrent, Consumer<IngestOutcome> onOutcome) {
            if (clearAbsentSlotsMask != null) {
                if (onOutcome != null) {
                    onOutcome.accept(IngestOutcome.DROPPED_STALE);
                }
                return true;
            }
            return submitBase(capturedEpoch, expectedIdentity, dimKey, rx16, rz16, expectedHash64, wireBytes,
                    stillCurrent, onOutcome);
        }
        default boolean submitDelta(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                    int cx, int cz, long expectedHash64, byte[] wireBytes,
                                    Runnable onApplied, Runnable onComplete) {
            return submitDelta(capturedEpoch, expectedIdentity, dimKey, cx, cz, expectedHash64, wireBytes,
                    () -> true,
                    outcome -> {
                        try {
                            if (outcome == IngestOutcome.APPLIED && onApplied != null) onApplied.run();
                        } finally {
                            if (onComplete != null) onComplete.run();
                        }
                    });
        }
        default boolean submitDelta(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                    int cx, int cz, long expectedHash64, byte[] wireBytes,
                                    BooleanSupplier stillCurrent, Runnable onApplied, Runnable onComplete) {
            return submitDelta(capturedEpoch, expectedIdentity, dimKey, cx, cz, expectedHash64, wireBytes,
                    () -> {
                        if (stillCurrent == null || stillCurrent.getAsBoolean()) {
                            if (onApplied != null) onApplied.run();
                        }
                    }, onComplete);
        }
        default boolean submitDelta(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                    int cx, int cz, long expectedHash64, byte[] wireBytes,
                                    BooleanSupplier stillCurrent, Consumer<IngestOutcome> onOutcome) {
            AtomicBoolean applied = new AtomicBoolean(false);
            return submitDelta(capturedEpoch, expectedIdentity, dimKey, cx, cz, expectedHash64, wireBytes,
                    stillCurrent,
                    () -> applied.set(true),
                    () -> {
                        if (onOutcome != null) {
                            onOutcome.accept(applied.get() ? IngestOutcome.APPLIED : IngestOutcome.DROPPED_STALE);
                        }
                    });
        }
        default IngestOutcome submitClearColumn(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                                int cx, int cz, BooleanSupplier stillCurrent) {
            return IngestOutcome.DROPPED_STALE;
        }
        default boolean submitClearColumnAsync(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
                                               int cx, int cz, BooleanSupplier stillCurrent,
                                               Consumer<IngestOutcome> onOutcome) {
            IngestOutcome out = submitClearColumn(
                    capturedEpoch,
                    expectedIdentity,
                    dimKey,
                    cx,
                    cz,
                    stillCurrent == null ? () -> true : stillCurrent);
            if (onOutcome != null) {
                onOutcome.accept(out);
            }
            return true;
        }
        default boolean awaitIdle(long timeoutMs) {
            return true;
        }
        boolean hasDecodeCapacity();
        long ingestedColumns();
        default boolean isReadyForSession(CdnIdentity expectedIdentity) {
            return true;
        }
        default int recommendedMaxConcurrentStreams(long sessionAgeMs, int serverMaxStreams) {
            return serverMaxStreams;
        }
        default void bindEpochSupplier(IntSupplier epochSupplier) {}
        default void bindCodecUnavailableCallback(Consumer<String> onCodecUnavailable) {}
        default void bindSyncStateResolver(Function<CdnIdentity, V22ClientSyncState> syncStateResolver) {}
    }

    private record StagedBaseKey(CdnIdentity identity, String dimKey, int rx16, int rz16, long hash64) {}

    private final V22Sink sink;
    private final boolean usesVoxyCache;
    private final Function<CdnIdentity, Path> syncFileResolver;
    private final AtomicInteger globalEpoch = new AtomicInteger(1);
    private final AtomicLong totalBytesDownloaded = new AtomicLong();
    private final AtomicLong basesFetched = new AtomicLong();
    private final AtomicLong deltasFetched = new AtomicLong();
    private final AtomicLong fastForwardedBases = new AtomicLong();
    private final AtomicLong authRejectedCount = new AtomicLong();
    private final AtomicLong lastAuthWarnMs = new AtomicLong(0L);

    private final Object stagedBaseLock = new Object();
    private final LinkedHashMap<StagedBaseKey, byte[]> stagedBaseBlobs = new LinkedHashMap<>(64, 0.75f, true);
    private long stagedBaseBytes = 0L;

    // Minimal inline outage backoff (replaces 177-line CdnCircuitBreaker + /v1/health probes)
    private final Object outageLock = new Object();
    private int consecutiveFailures = 0;
    private int outageTrips = 0;
    private long pauseUntilMs = 0L;
    private volatile String lastOutageReason = "";

    private final ExecutorService httpExecutor = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "vss-mctg-v22-http");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService streamReaderExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("vss-mctg-v22-reader-", 0).factory());
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(httpExecutor)
            .build();

    LongSupplier millisClock = () -> System.nanoTime() / 1_000_000L;
    BooleanSupplier zstdAvailableSupplier = dev.vox.lss.common.store.ZstdRuntime::available;
    BooleanSupplier runtimeUsableSupplier = () -> true;
    LongSupplier registryFingerprintSupplier = () -> 0L;
    private volatile Runnable registryMismatchWipeHook;
    long baseReadTimeoutMs = BASE_READ_HARD_TIMEOUT_MS;
    long deltaReadTimeoutMs = DELTA_READ_HARD_TIMEOUT_MS;
    private volatile CdnClientSessionState currentSession;
    private volatile long sessionStartMs;
    private SessionTotals sessionStartTotals;

    private record SessionTotals(long bases, long ff, long deltas, long cols, long bytes,
                                 long pacingNanos, long detachedCloses) {}
    private volatile Predicate<byte[]> controlSender;

    public CdnLodFetcher(V22Sink sink) {
        this(sink, VoxyVelocityLifecycleBridge::syncStateFile, true);
    }

    public CdnLodFetcher(V22Sink sink, Function<CdnIdentity, Path> syncFileResolver) {
        this(sink, syncFileResolver, false);
    }

    CdnLodFetcher(V22Sink sink, Function<CdnIdentity, Path> syncFileResolver, boolean usesVoxyCache) {
        this.usesVoxyCache = usesVoxyCache;
        this.sink = sink;
        this.syncFileResolver = syncFileResolver;
        this.sink.bindEpochSupplier(this::currentEpoch);
        this.sink.bindCodecUnavailableCallback(this::reportLocalCodecUnavailable);
        this.sink.bindSyncStateResolver(expectedIdentity -> {
            CdnClientSessionState s = this.currentSession;
            if (s == null) {
                return null;
            }
            if (expectedIdentity != null && !expectedIdentity.equals(s.bootstrap.identity())) {
                return null;
            }
            return s.syncState;
        });
    }

    public void setRuntimeUsableSupplier(BooleanSupplier supplier) {
        this.runtimeUsableSupplier = supplier == null ? () -> true : supplier;
    }

    public void setRegistryFingerprintSupplier(LongSupplier supplier) {
        this.registryFingerprintSupplier = supplier == null ? () -> 0L : supplier;
    }

    public void setRegistryMismatchWipeHook(Runnable hook) {
        this.registryMismatchWipeHook = hook;
    }

    public int currentEpoch() {
        CdnClientSessionState s = currentSession;
        return s == null ? globalEpoch.get() : s.dimEpoch;
    }

    public void setControlSender(Predicate<byte[]> controlSender) {
        this.controlSender = controlSender;
    }

    public boolean hasActiveSession() {
        CdnClientSessionState s = currentSession;
        return s != null && !s.closed.get();
    }

    public boolean shouldBlockLegacyTerrain() {
        CdnClientSessionState s = currentSession;
        if (s == null || s.closed.get()) return false;
        if (!runtimeUsableSupplier.getAsBoolean()) return false;
        if (s.bootstrap.cdnRequired()) return true;
        return !isPausedByOutage();
    }

    public boolean isPausedByOutage() {
        synchronized (outageLock) {
            return pauseUntilMs > 0L && millisClock.getAsLong() < pauseUntilMs;
        }
    }

    public int availableStreamPermits() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.streamPermits.availablePermits();
    }

    public long totalBytesDownloaded() { return totalBytesDownloaded.get(); }
    public long basesFetched() { return basesFetched.get(); }
    public long deltasFetched() { return deltasFetched.get(); }
    public long fastForwardedBases() { return fastForwardedBases.get(); }

    int queueSizeForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.queueSize();
    }

    int pendingBaseCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.pendingBaseCount();
    }

    int overflowCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.overflowCount();
    }

    int overflowBaseCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.overflowBaseCount();
    }

    Long deferredDeltaHashForTest(String dimKey, int cx, int cz) {
        CdnClientSessionState s = currentSession;
        return s == null ? null : s.deferredDeltaHash(dimKey, cx, cz);
    }

    int trackedDeltaTargetCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.trackedDeltaTargetCount();
    }

    Long trackedDeltaTargetHashForTest(String dimKey, int cx, int cz) {
        CdnClientSessionState s = currentSession;
        return s == null ? null : s.trackedDeltaTargetHash(dimKey, cx, cz);
    }

    long deltaRetriesEnqueuedForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0L : s.deltaRetriesEnqueued.get();
    }

    long sinkNotReadyRetriesForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0L : s.sinkNotReadyRetries.get();
    }

    int waitingForEngineCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.waitingForEngineCount();
    }

    int waitingForEngineBaseCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.waitingForEngineBaseCount();
    }

    int waitingForEngineDeltaCountForTest() {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.waitingForEngineDeltaCount();
    }

    int inFlightDeltaCountForRegionForTest(String dimKey, int rx, int rz) {
        CdnClientSessionState s = currentSession;
        return s == null ? 0 : s.inFlightDeltaCountForRegion(dimKey, rx, rz);
    }

    Long deferredBaseHashForTest(String dimKey, int rx, int rz) {
        CdnClientSessionState s = currentSession;
        return s == null ? null : s.deferredBaseHash(dimKey, rx, rz);
    }

    long authRejectedCountForTest() {
        return authRejectedCount.get();
    }

    public V22ClientSyncState activeSyncState() {
        CdnClientSessionState s = currentSession;
        return s == null ? null : s.syncState;
    }

    private void stageBaseBlob(StagedBaseKey key, byte[] body) {
        if (key == null || body == null || body.length == 0 || body.length > MAX_STAGED_BASE_BYTES) {
            return;
        }
        synchronized (stagedBaseLock) {
            byte[] prev = stagedBaseBlobs.remove(key);
            if (prev != null) {
                stagedBaseBytes = Math.max(0L, stagedBaseBytes - prev.length);
            }
            while (!stagedBaseBlobs.isEmpty() && stagedBaseBytes + body.length > MAX_STAGED_BASE_BYTES) {
                var eldest = stagedBaseBlobs.entrySet().iterator();
                if (!eldest.hasNext()) break;
                var evicted = eldest.next();
                eldest.remove();
                stagedBaseBytes = Math.max(0L, stagedBaseBytes - evicted.getValue().length);
            }
            stagedBaseBlobs.put(key, body);
            stagedBaseBytes += body.length;
        }
    }

    private byte[] takeStagedBaseBlob(StagedBaseKey key) {
        if (key == null) return null;
        synchronized (stagedBaseLock) {
            byte[] hit = stagedBaseBlobs.remove(key);
            if (hit != null) {
                stagedBaseBytes = Math.max(0L, stagedBaseBytes - hit.length);
            }
            return hit;
        }
    }

    private void clearStagedBaseBlobs() {
        synchronized (stagedBaseLock) {
            stagedBaseBlobs.clear();
            stagedBaseBytes = 0L;
        }
    }

    private void clearStagedBaseBlobsForOtherIdentities(CdnIdentity keepIdentity) {
        synchronized (stagedBaseLock) {
            var it = stagedBaseBlobs.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (!Objects.equals(e.getKey().identity(), keepIdentity)) {
                    stagedBaseBytes = Math.max(0L, stagedBaseBytes - e.getValue().length);
                    it.remove();
                }
            }
        }
    }

    public static String encodeClientDimension(String dimension) {
        if (dimension == null || dimension.length() > 256) return null;
        try {
            return CdnUrlSchema.encodeDimensionKey(dimension);
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
    }

    public String statusSummary() {
        CdnClientSessionState s = currentSession;
        if (s == null) return "CDN v22: inactive";
        if (!runtimeUsableSupplier.getAsBoolean()) {
            return "CDN v22: SUSPENDED (Voxy unavailable or disabled)";
        }
        if (isPausedByOutage()) {
            long remSec = Math.max(0L, (pauseUntilMs - millisClock.getAsLong()) / 1000L);
            return "CDN v22: PAUSED (" + lastOutageReason + ", retry in " + remSec + "s)";
        }
        return "CDN v22: ACTIVE url=" + s.bootstrap.cdnBaseUrl()
                + " streams=" + s.inFlightStreams.get() + "/" + s.maxStreams
                + " queue=" + s.queueSize()
                + " bases=" + basesFetched.get()
                + " ff=" + fastForwardedBases.get()
                + " deltas=" + deltasFetched.get()
                + " down=" + (totalBytesDownloaded.get() / 1024L) + "KB"
                + " ingestedCols=" + sink.ingestedColumns();
    }

    private SessionTotals totals(BandAwareVoxyIngester ingester) {
        return new SessionTotals(basesFetched(), fastForwardedBases(), deltasFetched(), sink.ingestedColumns(),
                totalBytesDownloaded(), ingester.pacingNanos(), VoxyVelocityLifecycleBridge.detachedCloses());
    }

    private void startSessionSummary() {
        if (sink instanceof BandAwareVoxyIngester ingester) sessionStartTotals = totals(ingester);
    }

    private void finishSessionSummary() {
        String summary = sessionSummary();
        sessionStartTotals = null;
        if (summary != null) LSSLogger.info(summary);
    }

    synchronized String sessionSummary() {
        if (sessionStartTotals == null) return null;
        BandAwareVoxyIngester ingester = (BandAwareVoxyIngester) sink;
        SessionTotals start = sessionStartTotals;
        SessionTotals end = totals(ingester);
        long bases = end.bases - start.bases;
        long ff = end.ff - start.ff;
        long deltas = end.deltas - start.deltas;
        long cols = end.cols - start.cols;
        // A clear-column delta has no HTTP body, so it only advances the column counter.
        if (bases == 0 && deltas == 0 && ff == 0 && cols == 0) return null;
        return "vss-mctg: session summary bases=" + bases + " ff=" + ff + " deltas=" + deltas
                + " cols=" + cols + " downKB=" + ((end.bytes - start.bytes) / 1024)
                + " " + ingester.verificationSummary()
                + " pacingMs=" + TimeUnit.NANOSECONDS.toMillis(end.pacingNanos - start.pacingNanos)
                + " detachedCloses=" + (end.detachedCloses - start.detachedCloses);
    }

    public synchronized void onSyncBootstrap(BridgeControlWire.SyncBootstrap boot) {
        if (boot == null) return;
        CdnClientSessionState prev = this.currentSession;
        if (prev != null && !prev.closed.get()) {
            long prevGen = prev.activeSwitchGeneration;
            long incomingGen = boot.switchGeneration();
            if (prevGen > 0L && incomingGen < prevGen) {
                LSSLogger.warn("vss-mctg: ignored stale v22 SyncBootstrap (gen=" + incomingGen
                        + " < active=" + prevGen + ")");
                return;
            }
            if (prev.bootstrap.identity().equals(boot.identity())
                    && prev.bootstrap.cdnBaseUrl().equals(boot.cdnBaseUrl())
                    && prev.bootstrap.maxConcurrentStreams() == boot.maxConcurrentStreams()
                    && prev.bootstrap.cdnRequired() == boot.cdnRequired()) {
                if (incomingGen > prevGen) {
                    prev.activeSwitchGeneration = incomingGen;
                }
                resetOutage();
                return;
            }
        }
        int nextEpoch = globalEpoch.incrementAndGet();
        Path syncFile = syncFileResolver == null ? null : syncFileResolver.apply(boot.identity());
        boolean sameIdentity = prev != null && prev.bootstrap.identity().equals(boot.identity());
        String prevActiveDim = sameIdentity ? prev.activeDimKey : null;
        boolean prevHasPos = sameIdentity && prev.hasPlayerPos;
        int prevCx = prevHasPos ? prev.playerCx : 0;
        int prevCz = prevHasPos ? prev.playerCz : 0;
        boolean reuseInMemorySync = sameIdentity
                && !prev.syncState.isClosed()
                && Objects.equals(prev.syncState.syncFile(), syncFile);
        if (prev != null) {
            prev.closed.set(true);
            prev.resetDimension(nextEpoch, null);
            finishSessionSummary();
            if (!reuseInMemorySync) {
                prev.syncState.closeAsync();
            }
        }
        clearStagedBaseBlobsForOtherIdentities(boot.identity());
        long regFp = registryFingerprintSupplier.getAsLong();
        V22ClientSyncState syncState = reuseInMemorySync
                ? prev.syncState
                : (syncFile != null
                    ? new V22ClientSyncState(syncFile, SYNC_FLUSH_INTERVAL_MS, regFp)
                    : new V22ClientSyncState(null, 0L, regFp));
        if (reuseInMemorySync && regFp != 0L) {
            if (!syncState.bindOrVerifyRegistryFingerprint(regFp) && registryMismatchWipeHook != null) {
                registryMismatchWipeHook.run();
            }
        } else if (!reuseInMemorySync && syncState.wasInvalidatedByRegistryMismatch() && registryMismatchWipeHook != null) {
            registryMismatchWipeHook.run();
        }
        CdnClientSessionState next = new CdnClientSessionState(boot, syncState, nextEpoch);
        if (prevActiveDim != null) {
            next.activeDimKey = prevActiveDim;
        }
        if (prevHasPos) {
            next.playerCx = prevCx;
            next.playerCz = prevCz;
            next.hasPlayerPos = true;
        }
        if (!sameIdentity) {
            this.sessionStartMs = millisClock.getAsLong();
        }
        startSessionSummary();
        this.currentSession = next;
        resetOutage();
        if (!isValidHttpBaseUrl(boot.cdnBaseUrl())) {
            tripOutageImmediate("Invalid CDN base URL", 15_000L);
            LSSLogger.warn("vss-mctg: rejecting invalid v22 CDN base URL: " + boot.cdnBaseUrl());
        } else {
            LSSLogger.info("vss-mctg: v22 CDN session ready (url=" + boot.cdnBaseUrl()
                    + ", streams=" + next.maxStreams + ")");
        }
    }

    public synchronized void resetSession() {
        CdnClientSessionState prev = this.currentSession;
        if (prev != null) {
            prev.closed.set(true);
            prev.resetDimension(globalEpoch.incrementAndGet(), null);
            prev.syncState.closeAsync();
            this.currentSession = null;
            finishSessionSummary();
        }
        clearStagedBaseBlobs();
        resetOutage();
    }

    /**
     * Executes a full client cache wipe / session reset ({@code /lss clearcache} &amp; {@code /lss reset}):
     * <ol>
     *   <li>Snapshots active {@code SyncBootstrap} and authoritative {@code RegionSnap} targets;</li>
     *   <li>Cancels all in-flight/queued fetcher work, drains {@link V22Sink#awaitIdle}, and clears {@code syncState};</li>
     *   <li>Invokes {@code betweenStopAndRestart} (shutting down Voxy, deleting canonical storage + {@code v22-sync.bin},
     *       and recreating Voxy);</li>
     *   <li>Rebuilds a fresh {@link CdnClientSessionState}, replays authoritative region targets, and forces a
     *       {@code ClientViewSync} contraction+expansion re-push from the server.</li>
     * </ol>
     */
    public record ResetSnapshot(
            BridgeControlWire.SyncBootstrap bootstrap,
            long activeSwitchGeneration,
            String activeDimKey,
            boolean hasPlayerPos,
            int playerCx,
            int playerCz,
            int lastRadius,
            Map<String, List<BridgeControlWire.RegionSnap>> regionSnaps) {}

    public synchronized ResetSnapshot pauseAndDrainForReset() {
        CdnClientSessionState prev = this.currentSession;
        ResetSnapshot snapshot = snapshotOf(prev);
        int wipeEpoch = globalEpoch.incrementAndGet();
        if (prev != null) {
            prev.closed.set(true);
            prev.resetDimension(wipeEpoch, null);
            Path oldSyncFile = prev.syncState.syncFile();
            prev.syncState.clearMemory();
            prev.syncState.close();
            V22ClientSyncState.awaitPendingCloseFlush(oldSyncFile, 2_000L);
            if (oldSyncFile != null) {
                try {
                    java.nio.file.Files.deleteIfExists(oldSyncFile);
                    java.nio.file.Files.deleteIfExists(
                            oldSyncFile.resolveSibling(oldSyncFile.getFileName().toString() + ".tmp"));
                } catch (IOException ignored) {
                }
            }
            this.currentSession = null;
            finishSessionSummary();
        }
        clearStagedBaseBlobs();
        resetOutage();
        // Managed Voxy owns the drain fence immediately before renderer detach.
        if (!usesVoxyCache) sink.awaitIdle(3_000L);
        return snapshot;
    }

    private static ResetSnapshot snapshotOf(CdnClientSessionState prev) {
        return prev == null
                ? null
                : new ResetSnapshot(
                        prev.bootstrap,
                        prev.activeSwitchGeneration,
                        prev.activeDimKey,
                        prev.hasPlayerPos,
                        prev.hasPlayerPos ? prev.playerCx : 0,
                        prev.hasPlayerPos ? prev.playerCz : 0,
                        prev.lastSentViewRadius > 0 ? prev.lastSentViewRadius : 128,
                        prev.exportAuthoritativeRegionSnaps());
    }

    private boolean receiptsMatchStorage(CdnClientSessionState session) {
        if (!usesVoxyCache) return true;
        CdnIdentity identity = session.bootstrap.identity();
        if (session.receiptDirectory == null) return syncFileResolver.apply(identity) == null;
        return session.receiptDirectory.equals(VoxyVelocityLifecycleBridge.storageDirectory(identity));
    }

    private synchronized void rebindStorage(CdnClientSessionState previous) {
        if (currentSession != previous || receiptsMatchStorage(previous)) return;
        ResetSnapshot targets = snapshotOf(previous);
        resetSession();
        resumeFromResetSnapshot(targets);
    }

    public synchronized void resumeFromResetSnapshot(ResetSnapshot snapshot) {
        if (snapshot == null || snapshot.bootstrap() == null) {
            return;
        }
        int resumeEpoch = globalEpoch.incrementAndGet();
        Path syncFile = syncFileResolver == null ? null : syncFileResolver.apply(snapshot.bootstrap().identity());
        long regFp = registryFingerprintSupplier.getAsLong();
        V22ClientSyncState freshSync = syncFile != null
                ? new V22ClientSyncState(syncFile, SYNC_FLUSH_INTERVAL_MS, regFp)
                : new V22ClientSyncState(null, 0L, regFp);
        CdnClientSessionState next = new CdnClientSessionState(snapshot.bootstrap(), freshSync, resumeEpoch);
        next.activeSwitchGeneration = snapshot.activeSwitchGeneration();
        if (snapshot.activeDimKey() != null) {
            next.activeDimKey = snapshot.activeDimKey();
        }
        if (snapshot.hasPlayerPos()) {
            next.playerCx = snapshot.playerCx();
            next.playerCz = snapshot.playerCz();
            next.hasPlayerPos = true;
        }
        this.sessionStartMs = millisClock.getAsLong();
        startSessionSummary();
        this.currentSession = next;

        for (var e : snapshot.regionSnaps().entrySet()) {
            if (!e.getValue().isEmpty()) {
                next.onRegionBaselineBatch(e.getKey(), e.getValue());
            }
        }
        if (snapshot.activeDimKey() != null && runtimeUsableSupplier.getAsBoolean()) {
            sendContractionAndExpansionViewSync(next, snapshot.activeDimKey(), 0, snapshot.lastRadius());
        }
    }

    public synchronized void clearCacheAndResync(Runnable betweenStopAndRestart) {
        ResetSnapshot snapshot = pauseAndDrainForReset();
        if (betweenStopAndRestart != null) {
            betweenStopAndRestart.run();
        }
        resumeFromResetSnapshot(snapshot);
    }

    public void onRegionBaselineBatch(BridgeControlWire.RegionBaselineBatch batch) {
        CdnClientSessionState s = currentSession;
        if (s == null || s.closed.get() || batch == null) return;
        s.onRegionBaselineBatch(batch.dimKey(), batch.regions());
    }

    public void onBeat15sUpdate(BridgeControlWire.Beat15sUpdate beat) {
        CdnClientSessionState s = currentSession;
        if (s == null || s.closed.get() || beat == null) return;
        int fastForwarded = s.onBeat15sUpdate(beat.dimKey(), beat.merges(), beat.deltas());
        if (fastForwarded > 0) {
            fastForwardedBases.addAndGet(fastForwarded);
        }
    }

    public void tick(String dimKey, int playerChunkX, int playerChunkZ, int radiusChunks) {
        CdnClientSessionState s = currentSession;
        if (s == null || s.closed.get() || dimKey == null || dimKey.length() > 256) return;
        if (!runtimeUsableSupplier.getAsBoolean()) {
            return;
        }

        if (!receiptsMatchStorage(s)) {
            rebindStorage(s);
            return;
        }
        long regFp = registryFingerprintSupplier.getAsLong();
        if (regFp != 0L && s.syncState.clientRegistryFingerprint() != regFp) {
            if (!s.syncState.bindOrVerifyRegistryFingerprint(regFp)) {
                clearCacheAndResync(registryMismatchWipeHook);
                s = currentSession;
                if (s == null || s.closed.get()) return;
            }
        }

        if (!dimKey.equals(s.activeDimKey)) {
            synchronized (this) {
                if (currentSession == s && !s.closed.get()) {
                    s.ensureActiveDimension(dimKey, globalEpoch::incrementAndGet);
                }
            }
        }
        int effRadius = Math.clamp(radiusChunks <= 0 ? 128 : radiusChunks, 16, BridgeControlWire.MAX_VIEW_RADIUS_CHUNKS);
        long nowMs = millisClock.getAsLong();
        boolean sinkReady = sink.isReadyForSession(s.bootstrap.identity());
        s.onTick(playerChunkX, playerChunkZ, effRadius, sinkReady, nowMs);
        maybeSendViewSync(s, dimKey, effRadius);

        boolean zstdBlocked = false;
        if (s.codecUnavailableLatched.get()) {
            if (zstdAvailableSupplier.getAsBoolean()) {
                s.codecUnavailableLatched.set(false);
            } else {
                zstdBlocked = true;
            }
        }

        long sessionAgeMs = Math.max(0L, nowMs - this.sessionStartMs);
        int streamCap = Math.clamp(
                sink.recommendedMaxConcurrentStreams(sessionAgeMs, s.maxStreams), 1, s.maxStreams);
        while (s.inFlightStreams.get() < streamCap && sink.hasDecodeCapacity() && s.streamPermits.tryAcquire()) {
            if (s.inFlightStreams.get() >= streamCap) {
                s.streamPermits.release();
                break;
            }
            boolean clearOnly = zstdBlocked || isPausedByOutage();
            CdnClientSessionState.FetchTask task = clearOnly
                    ? s.pollNextClearColumnOnly(effRadius, millisClock.getAsLong())
                    : s.pollNextLive(effRadius, millisClock.getAsLong());
            if (task == null) {
                s.streamPermits.release();
                break;
            }
            dispatchFetch(s, task);
        }
    }

    private void sendContractionAndExpansionViewSync(
            CdnClientSessionState s, String dimKey, int contractRadius, int targetRadius) {
        Predicate<byte[]> sender = this.controlSender;
        if (sender == null) return;
        long now = millisClock.getAsLong();
        try {
            int clampedContract = contractRadius <= 0
                    ? 0
                    : Math.clamp(contractRadius, 16, BridgeControlWire.MAX_VIEW_RADIUS_CHUNKS);
            int clampedTarget = Math.clamp(targetRadius, 16, BridgeControlWire.MAX_VIEW_RADIUS_CHUNKS);
            if (clampedContract < clampedTarget) {
                sender.test(BridgeControlWire.encode(new BridgeControlWire.ClientViewSync(dimKey, clampedContract)));
            }
            if (sender.test(BridgeControlWire.encode(new BridgeControlWire.ClientViewSync(dimKey, clampedTarget)))) {
                s.lastSentViewDim = dimKey;
                s.lastSentViewRadius = clampedTarget;
                s.lastViewSyncSentMs = now;
                s.minPrunedRadiusChunks = Integer.MAX_VALUE;
                s.delta404RevalidationPending = false;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void maybeSendViewSync(CdnClientSessionState s, String dimKey, int radiusChunks) {
        Predicate<byte[]> sender = this.controlSender;
        if (sender == null) return;
        long now = millisClock.getAsLong();
        boolean sameDim = dimKey.equals(s.lastSentViewDim);
        boolean minPrunedPending = sameDim && s.minPrunedRadiusChunks < s.lastSentViewRadius;
        boolean revalPending = sameDim && s.delta404RevalidationPending;
        boolean changed = !sameDim || radiusChunks != s.lastSentViewRadius || minPrunedPending || revalPending;
        if (!changed) return;
        if (s.lastViewSyncSentMs != 0L && now - s.lastViewSyncSentMs < VIEW_SYNC_MIN_INTERVAL_MS && sameDim) {
            return;
        }
        if (minPrunedPending || revalPending) {
            int contractRadius = revalPending ? 0 : Math.min(s.minPrunedRadiusChunks, radiusChunks);
            sendContractionAndExpansionViewSync(s, dimKey, contractRadius, radiusChunks);
            return;
        }
        try {
            byte[] encoded = BridgeControlWire.encode(new BridgeControlWire.ClientViewSync(dimKey, radiusChunks));
            if (sender.test(encoded)) {
                s.lastSentViewDim = dimKey;
                s.lastSentViewRadius = radiusChunks;
                s.lastViewSyncSentMs = now;
                s.minPrunedRadiusChunks = Integer.MAX_VALUE;
                s.delta404RevalidationPending = false;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void dispatchFetch(CdnClientSessionState s, CdnClientSessionState.FetchTask task) {
        AtomicBoolean streamCounted = new AtomicBoolean(false);
        AtomicBoolean released = new AtomicBoolean(false);
        AtomicBoolean appliedFlag = new AtomicBoolean(false);
        AtomicBoolean sinkNotReadyFlag = new AtomicBoolean(false);
        AtomicBoolean retryableFlag = new AtomicBoolean(false);
        AtomicBoolean permanent404Flag = new AtomicBoolean(false);
        AtomicLong retryDelayOverrideMs = new AtomicLong(-1L);
        BooleanSupplier stillCurrent = () -> currentSession == s && receiptsMatchStorage(s) && s.isStillCurrent(task);
        BooleanSupplier sinkStillCurrent = () -> currentSession == s && receiptsMatchStorage(s) && s.isStillCurrentLockFree(task);
        Runnable releaseOnce = () -> {
            if (released.compareAndSet(false, true)) {
                long finishNow = millisClock.getAsLong();
                if (task.isBase()) {
                    s.onBaseFinished(
                            task,
                            appliedFlag.get(),
                            sinkNotReadyFlag.get(),
                            retryableFlag.get(),
                            finishNow,
                            retryDelayOverrideMs.get(),
                            permanent404Flag.get());
                } else {
                    s.onDeltaFinished(
                            task,
                            appliedFlag.get(),
                            sinkNotReadyFlag.get(),
                            retryableFlag.get(),
                            finishNow,
                            retryDelayOverrideMs.get(),
                            permanent404Flag.get());
                }
                if (streamCounted.compareAndSet(true, false)) {
                    s.inFlightStreams.decrementAndGet();
                }
                s.streamPermits.release();
            }
        };

        if (!stillCurrent.getAsBoolean()) {
            releaseOnce.run();
            return;
        }

        if (task.isClearColumn()) {
            s.inFlightStreams.incrementAndGet();
            streamCounted.set(true);
            boolean handedOff = false;
            V22ClientSyncState.RegionStateSnapshot rollbackSnap = null;
            try {
                rollbackSnap = s.snapshotRegionBeforeSinkHandoff(task);
                if (!s.tryMarkHandedToSink(task)) {
                    return;
                }
                handedOff = sink.submitClearColumnAsync(
                        task.epoch(),
                        s.bootstrap.identity(),
                        task.dimKey(),
                        task.x(),
                        task.z(),
                        sinkStillCurrent,
                        makeOutcomeConsumer(s, task, true, null,
                                appliedFlag, sinkNotReadyFlag, releaseOnce));
                if (!handedOff) {
                    if (!appliedFlag.get()) {
                        s.abortUnacceptedSinkHandoff(task, rollbackSnap);
                    }
                    sinkNotReadyFlag.set(true);
                }
            } catch (RuntimeException syncErr) {
                if (!handedOff && !appliedFlag.get() && rollbackSnap != null) {
                    s.abortUnacceptedSinkHandoff(task, rollbackSnap);
                }
                retryableFlag.set(true);
            } finally {
                if (!handedOff) {
                    releaseOnce.run();
                }
            }
            return;
        }

        if (task.isBase()) {
            StagedBaseKey stagedKey = new StagedBaseKey(
                    s.bootstrap.identity(), task.dimKey(), task.x(), task.z(), task.hash64());
            byte[] stagedBody = takeStagedBaseBlob(stagedKey);
            if (stagedBody != null) {
                s.inFlightStreams.incrementAndGet();
                streamCounted.set(true);
                try {
                    streamReaderExecutor.execute(() -> {
                        boolean handedOff = false;
                        try {
                            if (!stillCurrent.getAsBoolean()) {
                                return;
                            }
                            handedOff = handOffBodyToSink(
                                    s,
                                    task,
                                    stagedBody,
                                    stagedKey,
                                    stillCurrent,
                                    sinkStillCurrent,
                                    appliedFlag,
                                    sinkNotReadyFlag,
                                    releaseOnce);
                        } finally {
                            if (!handedOff) {
                                releaseOnce.run();
                            }
                        }
                    });
                } catch (RuntimeException execErr) {
                    stageBaseBlob(stagedKey, stagedBody);
                    sinkNotReadyFlag.set(true);
                    releaseOnce.run();
                }
                return;
            }
        }

        String path;
        HttpRequest req;
        try {
            path = task.isBase()
                    ? CdnUrlSchema.basePath(s.bootstrap.identity(), task.dimKey(), task.x(), task.z(), task.hash64())
                    : CdnUrlSchema.deltaPath(s.bootstrap.identity(), task.dimKey(), task.x(), task.z(), task.hash64());
            URI uri = URI.create(CdnUrlSchema.buildFullUrl(s.bootstrap.cdnBaseUrl(), path));
            HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(task.isBase() ? 20 : 12))
                    .GET();
            if ("http".equalsIgnoreCase(uri.getScheme())) {
                b.version(HttpClient.Version.HTTP_1_1);
            }
            req = b.build();
        } catch (RuntimeException badUrl) {
            tripOutageImmediate("Invalid CDN URL: " + badUrl.getMessage(), 15_000L);
            releaseOnce.run();
            return;
        }

        s.inFlightStreams.incrementAndGet();
        streamCounted.set(true);

        try {
            var sendFuture = httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
            task.onTransferAbandoned(() -> {
                try {
                    streamReaderExecutor.execute(() -> abortHttpTransfer(sendFuture));
                } catch (java.util.concurrent.RejectedExecutionException closed) {
                    // close() shuts down the HttpClient before its reader executor.
                }
            });
            sendFuture
                    .whenCompleteAsync((resp, err) -> {
                        boolean handedOff = false;
                        try {
                            if (sendFuture.isCancelled() || !stillCurrent.getAsBoolean()) {
                                if (resp != null) closeQuietly(resp.body());
                                return;
                            }
                            if (err != null) {
                                retryableFlag.set(true);
                                recordFailure("HTTP IO: " + err.getMessage());
                                return;
                            }
                            int sc = resp.statusCode();
                            if (sc == 200) {
                                int maxBytes = task.isBase()
                                        ? V22Codec.MAX_WIRE_BYTES
                                        : (V22Codec.MAX_DELTA_RAW_BYTES + 65_536);
                                long hardTimeoutMs = task.isBase() ? baseReadTimeoutMs : deltaReadTimeoutMs;
                                byte[] body = readAllBounded(
                                        resp.body(),
                                        resp.headers().firstValueAsLong("Content-Length").orElse(-1L),
                                        maxBytes,
                                        hardTimeoutMs, sinkStillCurrent);
                                if (body == null || !stillCurrent.getAsBoolean()) {
                                    return;
                                }
                                if (body.length == 0) {
                                    retryableFlag.set(true);
                                    recordFailure("Empty HTTP 200 body");
                                    return;
                                }
                                recordSuccess();
                                totalBytesDownloaded.addAndGet(body.length);
                                StagedBaseKey stagedKey = task.isBase()
                                        ? new StagedBaseKey(
                                                s.bootstrap.identity(),
                                                task.dimKey(),
                                                task.x(),
                                                task.z(),
                                                task.hash64())
                                        : null;
                                handedOff = handOffBodyToSink(
                                        s,
                                        task,
                                        body,
                                        stagedKey,
                                        stillCurrent,
                                        sinkStillCurrent,
                                        appliedFlag,
                                        sinkNotReadyFlag,
                                        releaseOnce);
                            } else {
                                closeQuietly(resp.body());
                                if (sc == 404) {
                                    // C-P1-2: Retry up to 3 times with 500ms / 2s / 8s backoff without resetting
                                    // consecutiveFailures or tripping outage; if a Delta exhausts 404 retries,
                                    // trigger graceful Region Base revalidation.
                                    if (task.attempt() < MAX_TRANSIENT_404_RETRIES) {
                                        retryableFlag.set(true);
                                        long delay = NOT_FOUND_BACKOFF_MS[
                                                Math.min(task.attempt(), NOT_FOUND_BACKOFF_MS.length - 1)];
                                        retryDelayOverrideMs.set(delay);
                                    } else {
                                        permanent404Flag.set(true);
                                    }
                                } else if (sc == 403 || sc == 401) {
                                    retryableFlag.set(true);
                                    warnAuthRejected(sc, path);
                                    recordFailure("HTTP " + sc + " (check origin_secret)");
                                } else if (sc >= 500 || sc == 429) {
                                    retryableFlag.set(true);
                                    recordFailure("HTTP " + sc);
                                } else if (sc >= 400) {
                                    recordFailure("HTTP " + sc);
                                }
                            }
                        } catch (IOException ioe) {
                            if (sinkStillCurrent.getAsBoolean()) {
                                retryableFlag.set(true);
                                recordFailure("Read IO: " + ioe.getMessage());
                            }
                        } finally {
                            task.onTransferAbandoned(null);
                            if (!handedOff) {
                                releaseOnce.run();
                            }
                        }
                    }, streamReaderExecutor)
                    .whenComplete((ignored, outerErr) -> {
                        if (outerErr != null) {
                            retryableFlag.set(true);
                            if (sendFuture.isDone() && !sendFuture.isCompletedExceptionally()) {
                                HttpResponse<InputStream> r = sendFuture.getNow(null);
                                if (r != null) closeQuietly(r.body());
                            }
                            releaseOnce.run();
                        }
                    });
        } catch (RuntimeException syncErr) {
            retryableFlag.set(true);
            recordFailure("Dispatch error: " + syncErr.getMessage());
            releaseOnce.run();
        }
    }

    private boolean handOffBodyToSink(
            CdnClientSessionState s,
            CdnClientSessionState.FetchTask task,
            byte[] body,
            StagedBaseKey stagedKey,
            BooleanSupplier stillCurrent,
            BooleanSupplier sinkStillCurrent,
            AtomicBoolean appliedFlag,
            AtomicBoolean sinkNotReadyFlag,
            Runnable releaseOnce) {
        // C-P1-1: Pre-reserve decode budget BEFORE tryMarkHandedToSink so local backpressure NEVER calls
        // invalidateRegionForBaseSink or dirties v22-sync.bin!
        V22Sink.DecodeTicket ticket = sink.tryReserveDecodeTicket(body, task.isBase());
        if (ticket == null) {
            if (task.isBase() && stagedKey != null && stillCurrent.getAsBoolean()) {
                stageBaseBlob(stagedKey, body);
            }
            sinkNotReadyFlag.set(true);
            return false;
        }

        long[] clearAbsentSlotsMask = task.isBase()
                ? s.syncState.copyDirtyOrAppliedSlotMask(
                        task.dimKey(), task.x(), task.z(), task.hash64())
                : null;
        V22ClientSyncState.RegionStateSnapshot rollbackSnap = s.snapshotRegionBeforeSinkHandoff(task);
        if (!s.tryMarkHandedToSink(task)) {
            ticket.close();
            return false;
        }

        boolean handedOff = false;
        try {
            if (task.isBase()) {
                handedOff = sink.submitBaseWithTicket(
                        ticket,
                        task.epoch(),
                        s.bootstrap.identity(),
                        task.dimKey(),
                        task.x(),
                        task.z(),
                        task.hash64(),
                        body,
                        clearAbsentSlotsMask,
                        sinkStillCurrent,
                        makeOutcomeConsumer(s, task, false, basesFetched,
                                appliedFlag, sinkNotReadyFlag, releaseOnce));
            } else {
                handedOff = sink.submitDeltaWithTicket(
                        ticket,
                        task.epoch(),
                        s.bootstrap.identity(),
                        task.dimKey(),
                        task.x(),
                        task.z(),
                        task.hash64(),
                        body,
                        sinkStillCurrent,
                        makeOutcomeConsumer(s, task, false, deltasFetched,
                                appliedFlag, sinkNotReadyFlag, releaseOnce));
            }
        } catch (RuntimeException submitErr) {
            ticket.close();
            if (!appliedFlag.get()) {
                s.abortUnacceptedSinkHandoff(task, rollbackSnap);
            }
            throw submitErr;
        }

        if (!handedOff) {
            ticket.close();
            if (!appliedFlag.get()) {
                s.abortUnacceptedSinkHandoff(task, rollbackSnap);
            }
            if (task.isBase() && stagedKey != null && stillCurrent.getAsBoolean()) {
                stageBaseBlob(stagedKey, body);
            }
            sinkNotReadyFlag.set(true);
        }
        return handedOff;
    }

    private Consumer<IngestOutcome> makeOutcomeConsumer(
            CdnClientSessionState session,
            CdnClientSessionState.FetchTask task,
            boolean clearColumn,
            AtomicLong fetchedCounter,
            AtomicBoolean appliedFlag,
            AtomicBoolean sinkNotReadyFlag,
            Runnable releaseOnce) {
        return outcome -> {
            if (outcome == IngestOutcome.APPLIED && currentSession == session && receiptsMatchStorage(session)) {
                boolean committed = clearColumn
                        ? session.tryCommitDeltaCleared(task)
                        : (task.isBase() ? session.tryCommitBaseApplied(task) : session.tryCommitDeltaApplied(task));
                if (committed) {
                    if (fetchedCounter != null) fetchedCounter.incrementAndGet();
                    appliedFlag.set(true);
                }
            } else if (outcome == IngestOutcome.RETRYABLE_NOT_READY) {
                sinkNotReadyFlag.set(true);
            }
            releaseOnce.run();
        };
    }

    private void reportLocalCodecUnavailable(String detail) {
        CdnClientSessionState s = currentSession;
        if (s == null || s.closed.get()) return;
        s.codecUnavailableLatched.set(true);
        tripOutageImmediate("Local Zstd unavailable: " + detail, 15_000L);
    }

    private void recordSuccess() {
        synchronized (outageLock) {
            consecutiveFailures = 0;
            outageTrips = 0;
            pauseUntilMs = 0L;
            lastOutageReason = "";
        }
    }

    private void warnAuthRejected(int sc, String path) {
        authRejectedCount.incrementAndGet();
        long now = millisClock.getAsLong();
        long prev = lastAuthWarnMs.get();
        if (prev == 0L || now - prev >= AUTH_WARN_INTERVAL_MS) {
            if (lastAuthWarnMs.compareAndSet(prev, now)) {
                LSSLogger.warn("vss-mctg: CDN returned HTTP " + sc + " for " + path
                        + " — verify Velocity Bridge origin_secret / CDN X-MCTG-Origin-Secret header configuration");
            }
        }
    }

    private void recordFailure(String reason) {
        synchronized (outageLock) {
            lastOutageReason = reason == null ? "CDN error" : reason;
            if (++consecutiveFailures >= OUTAGE_FAILURE_THRESHOLD) {
                outageTrips = Math.min(outageTrips + 1, 8);
                long delay = Math.min(OUTAGE_MAX_BACKOFF_MS, OUTAGE_BASE_BACKOFF_MS << Math.min(outageTrips - 1, 4));
                pauseUntilMs = millisClock.getAsLong() + delay;
                consecutiveFailures = 0;
            }
        }
    }

    private void tripOutageImmediate(String reason, long delayMs) {
        synchronized (outageLock) {
            lastOutageReason = reason == null ? "CDN paused" : reason;
            outageTrips = Math.min(outageTrips + 1, 8);
            pauseUntilMs = millisClock.getAsLong() + Math.max(1_000L, delayMs);
            consecutiveFailures = 0;
        }
    }

    private void resetOutage() {
        recordSuccess();
    }

    static boolean isValidHttpBaseUrl(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return false;
        try {
            URI uri = URI.create(s);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null && !uri.getHost().isBlank()
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static byte[] readAllBounded(InputStream in, long contentLength, int maxBytes) throws IOException {
        return readAllBounded(in, contentLength, maxBytes, BASE_READ_HARD_TIMEOUT_MS);
    }

    static byte[] readAllBounded(
            InputStream in, long contentLength, int maxBytes, long hardTimeoutMs) throws IOException {
        return readAllBounded(in, contentLength, maxBytes, hardTimeoutMs, () -> true);
    }

    static byte[] readAllBounded(InputStream in, long contentLength, int maxBytes, long hardTimeoutMs,
                                 BooleanSupplier stillCurrent) throws IOException {
        if (in == null) return null;
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> watchdog = null;
        if (hardTimeoutMs > 0L) {
            watchdog = READ_TIMEOUT_WATCHDOG.schedule(() -> {
                timedOut.set(true);
                closeQuietly(in);
            }, hardTimeoutMs, TimeUnit.MILLISECONDS);
        }
        try (InputStream stream = in) {
            if (contentLength > maxBytes || !stillCurrent.getAsBoolean()) return null;
            if (contentLength >= 0L) {
                int expected = (int) contentLength;
                byte[] exact = expected == 0 ? new byte[0] : new byte[expected];
                int offset = 0;
                while (offset < expected) {
                    if (!stillCurrent.getAsBoolean()) return null;
                    int n = stream.read(exact, offset, expected - offset);
                    if (timedOut.get()) {
                        throw new HttpTimeoutException(
                                "CDN body read exceeded hard timeout of " + hardTimeoutMs + "ms");
                    }
                    if (n < 0) {
                        throw new java.io.EOFException("Truncated body: " + offset + "/" + contentLength);
                    }
                    offset += n;
                }
                if (!stillCurrent.getAsBoolean()) return null;
                // Drain EOF cleanly for HTTP/1.1 keep-alive reuse AND reject trailing bytes past Content-Length
                if (stream.read() != -1) {
                    if (timedOut.get()) {
                        throw new HttpTimeoutException(
                                "CDN body read exceeded hard timeout of " + hardTimeoutMs + "ms");
                    }
                    return null;
                }
                if (timedOut.get()) {
                    throw new HttpTimeoutException(
                            "CDN body read exceeded hard timeout of " + hardTimeoutMs + "ms");
                }
                return exact;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[READ_CHUNK_BYTES];
            int total = 0;
            int n;
            while (stillCurrent.getAsBoolean() && (n = stream.read(buf)) >= 0) {
                if (timedOut.get()) {
                    throw new HttpTimeoutException(
                            "CDN body read exceeded hard timeout of " + hardTimeoutMs + "ms");
                }
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            if (timedOut.get()) {
                throw new HttpTimeoutException(
                        "CDN body read exceeded hard timeout of " + hardTimeoutMs + "ms");
            }
            return stillCurrent.getAsBoolean() ? out.toByteArray() : null;
        } catch (IOException ioe) {
            if (timedOut.get() && !(ioe instanceof HttpTimeoutException)) {
                HttpTimeoutException hte = new HttpTimeoutException(
                        "CDN body read exceeded hard timeout of " + hardTimeoutMs + "ms");
                hte.initCause(ioe);
                throw hte;
            }
            throw ioe;
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
        }
    }

    static void abortHttpTransfer(CompletableFuture<HttpResponse<InputStream>> request) {
        if (request.cancel(true) || request.isCompletedExceptionally()) return;
        HttpResponse<InputStream> response = request.getNow(null);
        if (response != null) closeQuietly(response.body());
    }

    private static void closeQuietly(InputStream is) {
        if (is != null) {
            try { is.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void close() {
        resetSession();
        V22ClientSyncState.awaitPendingCloseFlushes(2_000L);
        httpClient.shutdownNow();
        httpExecutor.shutdownNow();
        streamReaderExecutor.shutdownNow();
    }
}
