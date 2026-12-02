package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Coordinates canonical multi-line Voxy storage isolation, zero-reflection fast-path DB alignment
 * checks, and deadlock-free Velocity sub-server transitions for {@code vss-mctg} v22.
 */
public final class VoxyVelocityLifecycleBridge {
    private static final long FAILED_SWITCH_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final Object HEADLESS_INSTANCE_SENTINEL = new Object();

    private enum CycleOutcome {
        ALIGNED,
        DEFERRED_IDLE,
        FAILED
    }

    private record OpenedVoxySnapshot(Object instance, String dirName, long epoch) {}

    static final class ShutdownCompletion {
        final long generation;
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean succeeded;
        volatile Throwable failure;

        ShutdownCompletion(long generation) {
            this.generation = generation;
        }
    }

    private static volatile CdnIdentity activeIdentity;
    private static volatile String pendingBackendDirectory;
    private static volatile long activeSwitchGeneration;
    private static volatile long lastFailedSwitchNanos;
    private static final Object shutdownStateLock = new Object();
    private static final AtomicBoolean shutdownInProgress = new AtomicBoolean(false);
    private static final AtomicLong shutdownGeneration = new AtomicLong(0L);
    private static final AtomicLong lifecycleEpoch = new AtomicLong(0L);
    private static final AtomicInteger bridgeTransitionBarrierDepth = new AtomicInteger(0);
    private static final AtomicReference<OpenedVoxySnapshot> openedVoxySnapshot = new AtomicReference<>(null);
    private static ShutdownCompletion activeShutdownCompletion;
    private static volatile boolean lastShutdownFailed;
    private static volatile VoxyCacheDirectories cacheDirectories = new VoxyCacheDirectories();
    // Published by the multiplayer path hook. Only directories that hook can redirect on
    // the next login may be reopened while an earlier physical directory is still closing.
    private static volatile Path selectedMultiplayerPath;
    private static final AtomicLong detachedCloses = new AtomicLong();
    record DetachedClose(ResolvedVoxyHandles handles, Object instance, String directory, Level level,
                         boolean inherited) {
        void run(ThrowingRunnable shutdown) throws Throwable {
            if (handles.liveInstance() != instance) {
                throw new IllegalStateException("Voxy instance changed before shutdown");
            }
            detachedClose.set(this);
            try {
                shutdown.run();
            } finally {
                detachedClose.remove();
            }
        }
    }
    private static final ThreadLocal<DetachedClose> detachedClose = new ThreadLocal<>();
    private record PendingRetirement(Object instance, Level initialLevel, boolean rebuildCurrentWorld) {}
    private record NativeShutdown(Object instance, String dirName, Thread owner) {}
    private static long nextRetirementRetryNanos;
    private static volatile PendingRetirement instancePendingRetirement;
    private static volatile boolean loginDeferredDuringShutdown;
    private static volatile NativeShutdown nativeShutdownToken;
    private static final ThreadLocal<Boolean> IN_BRIDGE_SHUTDOWN_WORKER = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final AtomicBoolean reflectUnavailableWarned = new AtomicBoolean(false);
    private static final AtomicBoolean unavailableOrDisabledLogged = new AtomicBoolean(false);

    private static volatile Boolean voxyUsableOverrideForTest;
    private static volatile Boolean voxyVanillaIngestOverrideForTest;
    private static volatile Boolean liveInstanceOverrideForTest;
    private static volatile Runnable deferredLoginResumeHookForTest;

    private VoxyVelocityLifecycleBridge() {}

    public static CdnIdentity activeIdentity() {
        return activeIdentity;
    }

    public static long activeSwitchGeneration() {
        return activeSwitchGeneration;
    }

    public static long lifecycleEpoch() {
        return lifecycleEpoch.get();
    }

    public static String openedVoxyDirName() {
        OpenedVoxySnapshot snap = openedVoxySnapshot.get();
        return snap == null ? null : snap.dirName();
    }

    public static boolean isTransitionBarrierActive() {
        return shutdownInProgress.get()
                || bridgeTransitionBarrierDepth.get() > 0
                || instancePendingRetirement != null
                || isNativeShutdownActive();
    }

    public static boolean isCanonicalPathPoisoned(Path canonicalPath) {
        return canonicalPath != null && canonicalPath.getFileName() != null
                && cacheDirectories.unavailable(canonicalPath.getFileName().toString());
    }

    static String storageDirectory(CdnIdentity identity) {
        return cacheDirectories.directory(identity);
    }

    static boolean isDirectoryPoisoned(CdnIdentity identity) {
        return identity != null && cacheDirectories.unavailable(identity.localStorageDirectoryName());
    }

    private static boolean isNativeShutdownActive() {
        return nativeShutdownToken != null;
    }

    static void startNativeShutdown(Object instance, String dirName) {
        synchronized (shutdownStateLock) {
            nativeShutdownToken = new NativeShutdown(instance, dirName, Thread.currentThread());
            lifecycleEpoch.incrementAndGet();
            clearOpenedVoxyPath();
        }
    }

    private static void finishNativeShutdown(NativeShutdown token, boolean returned) {
        boolean resume;
        PendingRetirement retirement = null;
        Minecraft mc = null;
        synchronized (VoxyVelocityLifecycleBridge.class) {
            synchronized (shutdownStateLock) {
                if (nativeShutdownToken != token) return;
                boolean left = nativeInstanceHasLeft(token.instance());
                if (!returned || !left) poisonStorage(token.dirName());
                if (!left) {
                    mc = Minecraft.getInstance();
                    retirement = beginRetirement(token.instance(), mc, true);
                }
                nativeShutdownToken = null;
                lifecycleEpoch.incrementAndGet();
                resume = loginDeferredDuringShutdown;
            }
        }
        if (retirement != null) {
            scheduleRetirementWhenIdle(mc, retirement);
        } else if (resume) {
            resumeAfterShutdown(true);
        }
    }

    private static boolean nativeInstanceHasLeft(Object instance) {
        try {
            return VoxyReflect.getInstance() != instance;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Returns true when native shutdown must be cancelled and handed to render-thread retirement. */
    public static boolean shouldDeferNativeVoxyShutdown() {
        if (Boolean.TRUE.equals(IN_BRIDGE_SHUTDOWN_WORKER.get()) || !VoxyReflect.AVAILABLE) {
            return false;
        }
        synchronized (VoxyVelocityLifecycleBridge.class) {
            if (isNativeShutdownActive() || shutdownInProgress.get() || instancePendingRetirement != null) {
                return true;
            }
            Object live = VoxyReflect.getInstanceQuietly();
            if (live == null) {
                return false;
            }
            Minecraft mc = Minecraft.getInstance();
            String directory = storageDirNameOf(live, openedVoxySnapshot.get());
            startNativeShutdown(live, directory);
            boolean ready = mc != null && mc.isSameThread() && drainIngester(0L);
            boolean backgroundClose = detachableDirectory(live) != null;
            // In modern Voxy the native call must continue on the render thread through GL cleanup.
            if (ready && (!backgroundClose || VoxyReflect.HANDLES.clientOverridesShutdown())
                    && detachRenderer(mc)) return false;
            // Publish retirement before releasing the native admission barrier.
            PendingRetirement pending = beginRetirement(live, mc, false);
            synchronized (shutdownStateLock) {
                nativeShutdownToken = null;
            }
            if (ready && backgroundClose) completeDeferredInstanceRetirementOnGameThread(mc, pending);
            else scheduleRetirementWhenIdle(mc, pending);
            return true;
        }
    }

    public static void shutdownNativeSession(Runnable original) throws Throwable {
        try {
            if (shouldDeferNativeVoxyShutdown()) return;
            NativeShutdown token = nativeShutdownToken;
            if (token != null && token.owner() == Thread.currentThread()
                    && VoxyReflect.HANDLES.clientOverridesShutdown()) {
                var transition = new DetachedClose(VoxyReflect.HANDLES, token.instance(),
                        detachableDirectory(token.instance()), Minecraft.getInstance().level, false);
                transition.run(original::run);
            } else {
                original.run();
            }
        } catch (Throwable failure) {
            boolean recovered = onNativeVoxyShutdownFailed();
            if (recovered && failure instanceof RuntimeException) {
                LSSLogger.warn("vss-mctg: abandoned Voxy cache after native close failed", failure);
                return;
            }
            throw failure;
        }
        onNativeVoxyShutdownComplete();
    }

    /** Voxy's reload command must be intercepted before it touches its renderer. */
    public static Integer interceptNativeVoxyReload() {
        synchronized (VoxyVelocityLifecycleBridge.class) {
            Object live = VoxyReflect.getInstanceQuietly();
            if (live == null) {
                return null; // Let Voxy report that there is no enabled instance.
            }
            if (isTransitionBarrierActive()) {
                return 1;
            }
            Minecraft mc = Minecraft.getInstance();
            PendingRetirement pending = beginRetirement(live, mc, true);
            return runNativeReloadWhenReady(
                    () -> mc != null && mc.isSameThread() && drainIngester(0L),
                    () -> scheduleRetirementWhenIdle(mc, pending),
                    () -> completeDeferredInstanceRetirementOnGameThread(mc, pending));
        }
    }

    static int runNativeReloadWhenReady(BooleanSupplier ready, Runnable defer, BooleanSupplier retire) {
        if (!ready.getAsBoolean()) {
            defer.run();
            return 0;
        }
        return retire.getAsBoolean() ? 0 : 1;
    }

    public static void onNativeVoxyShutdownComplete() {
        if (Boolean.TRUE.equals(IN_BRIDGE_SHUTDOWN_WORKER.get())) {
            return;
        }
        NativeShutdown token = nativeShutdownToken;
        if (token != null && token.owner() == Thread.currentThread()) {
            finishNativeShutdown(token, true);
        }
    }

    public static boolean onNativeVoxyShutdownFailed() {
        if (Boolean.TRUE.equals(IN_BRIDGE_SHUTDOWN_WORKER.get())) {
            return false;
        }
        NativeShutdown token = nativeShutdownToken;
        if (token != null && token.owner() == Thread.currentThread()) {
            finishNativeShutdown(token, false);
            return token.dirName() != null && token.dirName().startsWith("mctg_");
        }
        return false;
    }

    private static boolean drainIngester(long timeoutMillis) {
        try {
            return MctgClientNetBridge.drainIngesterForLifecycleTransition(timeoutMillis);
        } catch (NoClassDefFoundError ignored) {
            return true;
        }
    }

    /**
     * Checked before native session creation.
     * Returns {@code true} (cancelling creation and deferring until shutdown/retirement finishes) when a
     * background Voxy shutdown still holds {@code RocksDB LOCK} or a prior instance is pending retirement.
     */
    public static boolean shouldBlockVoxyCreateAndDefer() {
        synchronized (shutdownStateLock) {
            if (shutdownInProgress.get() || instancePendingRetirement != null || isNativeShutdownActive()
                    || (VoxyReflect.AVAILABLE && isCurrentLevelClosing())) {
                loginDeferredDuringShutdown = true;
                return true;
            }
        }
        if (VoxyReflect.AVAILABLE && cacheDirectories.hasQuarantine()) VoxyReflect.clearClosedWorldBinding();
        return false;
    }

    /**
     * Called after native session creation.
     * Establishes a volatile publication edge for non-volatile {@code VoxyCommon.INSTANCE} and
     * atomically binds {@code (instance, actualDirName, epoch)}. Never clears JVM-lifetime poisoned
     * directory markers because {@code VoxyClientInstance.<init>} opens RocksDB lazily per dimension.
     */
    public static void onNativeVoxyCreateReturn() {
        long ep = lifecycleEpoch.incrementAndGet();
        if (!VoxyReflect.AVAILABLE) {
            return;
        }
        Object inst = VoxyReflect.getInstanceQuietly();
        if (inst != null && !shutdownInProgress.get() && instancePendingRetirement == null) {
            String dir = VoxyReflect.probeStorageDirNameOf(inst);
            if (dir != null) {
                openedVoxySnapshot.set(new OpenedVoxySnapshot(inst, dir, ep));
            }
        }
    }

    static void setVoxyRuntimeUsableForTest(Boolean usableOverride) {
        voxyUsableOverrideForTest = usableOverride;
        if (usableOverride == null) {
            unavailableOrDisabledLogged.set(false);
        }
    }

    static void setVoxyVanillaIngestEnabledForTest(Boolean ingestOverride) {
        voxyVanillaIngestOverrideForTest = ingestOverride;
    }

    static void setLiveInstanceOverrideForTest(Boolean liveOverride) {
        liveInstanceOverrideForTest = liveOverride;
    }

    static void setDeferredLoginResumeHookForTest(Runnable hook) {
        deferredLoginResumeHookForTest = hook;
    }

    static boolean isLoginDeferredForTest() {
        synchronized (shutdownStateLock) {
            return loginDeferredDuringShutdown;
        }
    }

    static boolean isLastShutdownFailedForTest() {
        return lastShutdownFailed;
    }

    static void clearLastShutdownFailedForTest() {
        lastShutdownFailed = false;
        cacheDirectories = new VoxyCacheDirectories();
        nativeShutdownToken = null;
    }

    static void setInstancePendingRetirementForTest(Object instance) {
        instancePendingRetirement = instance == null ? null : new PendingRetirement(instance, null, false);
        lifecycleEpoch.incrementAndGet();
    }

    static boolean isInstancePendingRetirementForTest() {
        return instancePendingRetirement != null;
    }

    static boolean isOpenedSnapshotAlignedForTest(Object capturedInstance, CdnIdentity expected) {
        if (capturedInstance == null || expected == null || isTransitionBarrierActive()) {
            return false;
        }
        OpenedVoxySnapshot snap = openedVoxySnapshot.get();
        return snap != null
                && snap.instance() == capturedInstance
                && storageDirectory(expected).equals(snap.dirName());
    }

    static void publishInstanceSnapshotForTest(Object instance, String dirName) {
        if (instance == null || dirName == null) {
            openedVoxySnapshot.set(null);
        } else {
            openedVoxySnapshot.set(new OpenedVoxySnapshot(instance, dirName, lifecycleEpoch.incrementAndGet()));
        }
    }

    private static boolean hasLiveVoxyInstance() {
        Boolean override = liveInstanceOverrideForTest;
        if (override != null) {
            return override;
        }
        return !VoxyReflect.VOXY_CLASS_PRESENT || VoxyReflect.hasLiveInstance();
    }

    /**
     * Returns {@code true} iff Voxy is installed, {@code VoxyCommon.isAvailable()} reports graphics/runtime
     * readiness, and {@code VoxyConfig.CONFIG.enabled} is {@code true}.
     *
     * <p>{@code VoxyConfig} is resolved strictly lazily AFTER {@code VoxyCommon.isAvailable()} returns
     * {@code true} so loading {@code VoxyConfig} early never poisons Voxy's static initializer.
     */
    public static boolean isVoxyRuntimeUsable() {
        Boolean override = voxyUsableOverrideForTest;
        if (override != null) {
            return override;
        }
        if (!VoxyReflect.AVAILABLE) {
            logUnavailableOnce("Voxy mod / reflective lifecycle bridge is not present");
            return false;
        }
        if (!VoxyReflect.isCommonAvailable()) {
            logUnavailableOnce("VoxyCommon.isAvailable() returned false");
            return false;
        }
        if (!VoxyReflect.isConfigEnabled()) {
            logUnavailableOnce("VoxyConfig.CONFIG.enabled is false");
            return false;
        }
        unavailableOrDisabledLogged.set(false);
        return true;
    }

    /**
     * Returns {@code true} iff Voxy is active and {@code VoxyConfig.CONFIG.ingestEnabled} is {@code true}
     * (meaning Voxy's own {@code VoxelIngestService} ingests loaded client vanilla chunks).
     */
    public static boolean isVoxyVanillaIngestEnabled() {
        Boolean override = voxyVanillaIngestOverrideForTest;
        if (override != null) {
            return override;
        }
        return VoxyReflect.AVAILABLE
                && VoxyReflect.isCommonAvailable()
                && VoxyReflect.isConfigIngestEnabled();
    }

    private static void logUnavailableOnce(String reason) {
        if (unavailableOrDisabledLogged.compareAndSet(false, true)) {
            LSSLogger.info("vss-mctg: suspending CDN LOD sync & Voxy instance lifecycle (" + reason + ")");
        }
    }

    /** Pure deterministic storage path computation (testable headlessly without Minecraft). */
    public static Path computeCanonicalVoxyPath(Path gameDir, CdnIdentity identity) {
        if (gameDir == null || identity == null) return null;
        return gameDir.resolve(".voxy").resolve("saves").resolve(identity.localStorageDirectoryName()).toAbsolutePath();
    }

    static Path cachePath(Path gameDir, CdnIdentity identity) {
        if (gameDir == null || identity == null) return null;
        return gameDir.resolve(".voxy").resolve("saves").resolve(storageDirectory(identity)).toAbsolutePath();
    }

    /**
     * Atomically accepts a canonical identity update if its {@code switchGeneration} is valid:
     * rejects negative generations, stale generations ({@code < activeSwitchGeneration}), and
     * same-generation identity swaps.
     */
    public static synchronized boolean acceptCanonicalIdentity(CdnIdentity identity, long switchGeneration) {
        if (identity == null || switchGeneration < 0L) return false;
        if (switchGeneration > 0L) {
            if (switchGeneration < activeSwitchGeneration) {
                return false;
            }
            if (switchGeneration == activeSwitchGeneration && activeIdentity != null
                    && !activeIdentity.equals(identity)) {
                return false;
            }
            activeIdentity = identity;
            activeSwitchGeneration = switchGeneration;
            lastFailedSwitchNanos = 0L;
            return true;
        }
        if (activeIdentity != null && activeSwitchGeneration > 0L && !activeIdentity.equals(identity)) {
            return false;
        }
        activeIdentity = identity;
        lastFailedSwitchNanos = 0L;
        return true;
    }

    /**
     * Records a candidate base directory from {@code VoxyStoragePathMixin}.
     *
     * <p>When the live Voxy runtime is present ({@code VoxyReflect.AVAILABLE}), construction-time
     * {@code getBasePath()} is only a candidate and CANNOT prove which instance actually opened the DB;
     * alignment is always bound atomically to the live {@code VoxyClientInstance} object via
     * {@link #isInstanceAlignedWith(Object, CdnIdentity)}. In headless unit tests without Voxy on the
     * classpath, records a synthetic sentinel snapshot for deterministic testing.
     */
    public static void noteOpenedVoxyPath(Path basePath) {
        if (basePath == null) return;
        if (VoxyReflect.VOXY_CLASS_PRESENT) {
            return;
        }
        Path fileName = basePath.getFileName();
        String dirName = fileName != null ? fileName.toString() : basePath.toString();
        openedVoxySnapshot.set(new OpenedVoxySnapshot(
                HEADLESS_INSTANCE_SENTINEL, dirName, lifecycleEpoch.incrementAndGet()));
    }

    private static void clearOpenedVoxyPath() {
        openedVoxySnapshot.set(null);
    }

    /**
     * Atomically verifies that {@code capturedInstance} is still the live Voxy instance and its actual
     * storage base directory matches {@code expected}. Probing reads the path directly from
     * {@code capturedInstance} and updates {@link #openedVoxySnapshot} via CAS so an older worker can
     * never overwrite a newer instance's binding during rapid A -&gt; B -&gt; A switches.
     */
    public static boolean isInstanceAlignedWith(Object capturedInstance, CdnIdentity expected) {
        return expected != null && isInstanceAlignedWithDirName(capturedInstance, storageDirectory(expected));
    }

    public static boolean isInstanceAlignedWithDirName(Object capturedInstance, String want) {
        if (want == null || isTransitionBarrierActive()) {
            return false;
        }
        if (!VoxyReflect.AVAILABLE) {
            OpenedVoxySnapshot snap = openedVoxySnapshot.get();
            if (snap == null || !want.equals(snap.dirName())) {
                return false;
            }
            if (capturedInstance != null && snap.instance() != HEADLESS_INSTANCE_SENTINEL
                    && snap.instance() != capturedInstance) {
                return false;
            }
            if (!hasLiveVoxyInstance()) {
                openedVoxySnapshot.compareAndSet(snap, null);
                return false;
            }
            return !isTransitionBarrierActive();
        }
        if (capturedInstance == null) {
            return false;
        }
        OpenedVoxySnapshot snap = openedVoxySnapshot.get();
        if (snap != null && snap.instance() == capturedInstance) {
            if (!want.equals(snap.dirName()) || isTransitionBarrierActive()) {
                return false;
            }
            if (VoxyReflect.getInstanceQuietly() != capturedInstance) {
                openedVoxySnapshot.compareAndSet(snap, null);
                return false;
            }
            return true;
        }
        long ep = lifecycleEpoch.get();
        if (VoxyReflect.getInstanceQuietly() != capturedInstance) {
            return false;
        }
        String actualDir = VoxyReflect.probeStorageDirNameOf(capturedInstance);
        if (actualDir == null) {
            return false;
        }
        if (!isTransitionBarrierActive()
                && lifecycleEpoch.get() == ep
                && VoxyReflect.getInstanceQuietly() == capturedInstance) {
            openedVoxySnapshot.compareAndSet(snap, new OpenedVoxySnapshot(capturedInstance, actualDir, ep));
        }
        return want.equals(actualDir)
                && !isTransitionBarrierActive()
                && VoxyReflect.getInstanceQuietly() == capturedInstance;
    }

    /**
     * Fast-path alignment check verifying the currently live Voxy instance matches {@code expected}'s
     * canonical directory via atomic {@code (instance, actualDirName, epoch)} binding.
     */
    public static boolean isOpenedVoxyAlignedWith(CdnIdentity expected) {
        if (expected == null || isTransitionBarrierActive()) return false;
        if (!VoxyReflect.AVAILABLE) {
            return isInstanceAlignedWith(null, expected);
        }
        Object liveInst = VoxyReflect.getInstanceQuietly();
        if (liveInst == null) {
            clearOpenedVoxyPath();
            return false;
        }
        return isInstanceAlignedWith(liveInst, expected);
    }

    /**
     * Ensures the live {@code VoxyClientInstance} is opened on {@code expected}'s canonical
     * directory. If Play-phase identity arrived after Voxy opened a fallback directory, safely
     * cycles Voxy on the game thread into the canonical path.
     */
    public static void ensureVoxyAlignedOnGameThread(CdnIdentity expected) {
        if (expected == null || isOpenedVoxyAlignedWith(expected)) {
            return;
        }
        if (!VoxyReflect.AVAILABLE) {
            if (reflectUnavailableWarned.compareAndSet(false, true)) {
                LSSLogger.warn("vss-mctg: cannot align Voxy DB to canonical '"
                        + expected.localStorageDirectoryName() + "' because Voxy reflective bridge is unavailable");
            }
            return;
        }
        if (!isVoxyRuntimeUsable() || isTransitionBarrierActive() || isCurrentLevelClosing()) {
            return;
        }
        long lastFail = lastFailedSwitchNanos;
        if (lastFail != 0L && (System.nanoTime() - lastFail) < FAILED_SWITCH_COOLDOWN_NANOS) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null || mc.getSingleplayerServer() != null) return;
            Runnable switchAction = () -> {
                synchronized (VoxyVelocityLifecycleBridge.class) {
                    if (mc.level == null || !expected.equals(activeIdentity)) return;
                    if (!isVoxyRuntimeUsable() || shutdownInProgress.get() || instancePendingRetirement != null) return;
                    if (isOpenedVoxyAlignedWith(expected)) return;
                    long now = System.nanoTime();
                    if (lastFailedSwitchNanos != 0L && (now - lastFailedSwitchNanos) < FAILED_SWITCH_COOLDOWN_NANOS) {
                        return;
                    }
                    Object live = VoxyReflect.getInstanceQuietly();
                    if (live != null && detachableDirectory(live) == null) {
                        // A skipped path mixin or a replay owns this path. Cycling cannot redirect it.
                        lastFailedSwitchNanos = now;
                        return;
                    }
                    LSSLogger.info("vss-mctg: switching Voxy DB from '" + openedVoxyDirName()
                            + "' to '" + storageDirectory(expected) + "'");
                    CycleOutcome outcome = cycleVoxyInstanceToCanonicalDir();
                    if (outcome == CycleOutcome.ALIGNED || isOpenedVoxyAlignedWith(expected)) {
                        lastFailedSwitchNanos = 0L;
                    } else if (outcome == CycleOutcome.FAILED) {
                        lastFailedSwitchNanos = System.nanoTime();
                    }
                }
            };
            if (mc.isSameThread()) {
                switchAction.run();
            } else {
                mc.execute(switchAction);
            }
        } catch (Throwable t) {
            lastFailedSwitchNanos = System.nanoTime();
            LSSLogger.warn("vss-mctg: deferred Voxy DB realignment failed: " + t.getMessage());
        }
    }

    /**
     * Invoked at {@code ClientPacketListener.handleLogin} {@code HEAD} on the game thread so a new
     * Play session never calls {@code VoxyCommon.createInstance()} while a previous background shutdown
     * thread still holds {@code RocksDB LOCK} or a prior Voxy instance is awaiting decode drain.
     */
    public static void onBeforeClientLogin() {
        boolean deferred = false;
        synchronized (shutdownStateLock) {
            if (hasPendingInstanceShutdown() || (cacheDirectories.hasDetachedClose() && isCurrentLevelClosing())) {
                loginDeferredDuringShutdown = true;
                deferred = true;
            }
        }
        if (deferred) {
            try {
                // Suppress Voxy's own ClientSessionEvents.inSession / isInGame login hook while RocksDB LOCK
                // is still closing or old instance is retiring; deferred resume will recreate cleanly once free.
                VoxyReflect.setInGame(true);
            } catch (Throwable ignored) {
            }
            LSSLogger.warn("vss-mctg: deferring login Voxy createInstance until prior Voxy instance finishes retiring");
        }
    }

    /**
     * Waits up to {@code timeoutMillis} for any active background Voxy shutdown worker to finish.
     * Returns {@code true} ONLY when no shutdown is in progress and any awaited shutdown succeeded
     * without throwing (so callers never wipe or reopen RocksDB after an uncertain shutdown failure).
     */
    public static boolean awaitActiveShutdownBounded(long timeoutMillis) {
        ShutdownCompletion comp;
        synchronized (shutdownStateLock) {
            if (!shutdownInProgress.get()) {
                return true;
            }
            comp = activeShutdownCompletion;
            if (comp == null) {
                return !shutdownInProgress.get();
            }
        }
        try {
            if (!comp.done.await(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS)) {
                return false;
            }
            synchronized (shutdownStateLock) {
                return comp.succeeded && !shutdownInProgress.get();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void resumeDeferredLoginCreateOnGameThread() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return;
            }
            mc.tell(() -> {
                synchronized (VoxyVelocityLifecycleBridge.class) {
                    synchronized (shutdownStateLock) {
                        if (!loginDeferredDuringShutdown || isTransitionBarrierActive() || isCurrentLevelClosing()) {
                            return;
                        }
                        loginDeferredDuringShutdown = false;
                    }
                    if (mc.level == null) {
                        try {
                            VoxyReflect.setInGame(false);
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    if (!isVoxyRuntimeUsable()) {
                        // Player IS in a world (including singleplayer), Voxy is merely disabled in config right now.
                        // Keep Voxy's inSession/isInGame flag TRUE so enabling Voxy in settings later creates an instance!
                        try {
                            VoxyReflect.setInGame(true);
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    // If Voxy already opened a live instance on the aligned directory (e.g. shutdown finished
                    // right before handleLogin ran), keep it instead of tearing down and rebuilding.
                    try {
                        if (VoxyReflect.getInstance() != null) {
                            CdnIdentity id = activeIdentity;
                            if (mc.getSingleplayerServer() != null || id == null || isOpenedVoxyAlignedWith(id)) {
                                VoxyReflect.setInGame(true);
                                return;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        VoxyReflect.setInGame(false);
                    } catch (Throwable ignored) {
                    }
                    cycleVoxyInstanceToCanonicalDir();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Called on game thread AFTER {@code ClientPacketListener.handleConfigurationStart} clears the old level. */
    public static synchronized void onConfigurationStart() {
        synchronized (shutdownStateLock) {
            loginDeferredDuringShutdown = false;
        }
        pendingBackendDirectory = "mctg_pending_" + java.util.UUID.randomUUID();
        activeIdentity = null;
        clearOpenedVoxyPath();
        activeSwitchGeneration = 0L;
        lastFailedSwitchNanos = 0L;
        retireVoxyAfterSessionEnd();
        try {
            MctgClientNetBridge.onBackendTransitionStart();
        } catch (NoClassDefFoundError ignored) {
        }
    }

    /** Called on full disconnect from server / proxy (invoked by protected {@code LSSNeoClientBootstrap}). */
    public static synchronized void onDisconnect() {
        synchronized (shutdownStateLock) {
            loginDeferredDuringShutdown = false;
        }
        pendingBackendDirectory = null;
        activeIdentity = null;
        clearOpenedVoxyPath();
        activeSwitchGeneration = 0L;
        lastFailedSwitchNanos = 0L;
        retireVoxyAfterSessionEnd();
        try {
            MctgClientNetBridge.onFullDisconnect();
        } catch (NoClassDefFoundError ignored) {
        }
    }

    /**
     * Shuts down any live Voxy renderer and instance before a {@code /lss clearcache} or {@code /lss reset}
     * directory wipe so RocksDB closes cleanly and releases {@code LOCK}.
     */
    public static synchronized boolean shutdownVoxyForCacheWipe(long timeoutMillis) {
        String selected = activeIdentity == null ? null : storageDirectory(activeIdentity);
        clearOpenedVoxyPath();
        bridgeTransitionBarrierDepth.incrementAndGet();
        lifecycleEpoch.incrementAndGet();
        try {
            if (isNativeShutdownActive() || instancePendingRetirement != null) {
                return false;
            }
            if (!VoxyReflect.AVAILABLE) {
                return canWipeWithoutVoxyBindings(VoxyReflect.VOXY_CLASS_PRESENT)
                        && awaitActiveShutdownBounded(timeoutMillis) && !activeStorageShutdownFailed();
            }
            try {
                if (!drainIngester(Math.clamp(timeoutMillis, 0L, 1_000L))) {
                    LSSLogger.warn("vss-mctg: aborting Voxy shutdown for cache wipe because decode tasks did not drain in time");
                    return false;
                }
                if (shutdownInProgress.get()) {
                    if (!awaitActiveShutdownBounded(timeoutMillis)) {
                        return false;
                    }
                }
                if (activeStorageShutdownFailed()) {
                    LSSLogger.warn("vss-mctg: refusing cache wipe because Voxy storage closure cannot be confirmed");
                    return false;
                }
                Minecraft mc = null;
                try {
                    mc = Minecraft.getInstance();
                } catch (Throwable ignored) {
                }
                if (VoxyReflect.getInstance() != null) {
                    if (!detachAndShutdownVoxyInstance(mc, Math.max(1L, timeoutMillis))) {
                        return false;
                    }
                }
                return VoxyReflect.getInstance() == null && (selected == null || !cacheDirectories.unavailable(selected));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Throwable t) {
                LSSLogger.warn("vss-mctg: failed shutting down Voxy for cache wipe: " + t.getMessage());
                return false;
            }
        } finally {
            bridgeTransitionBarrierDepth.decrementAndGet();
            lifecycleEpoch.incrementAndGet();
        }
    }

    /**
     * Deletes the canonical {@code .voxy/saves/mctg_<hash>} directory (including {@code storage/} and
     * {@code v22-sync.bin}) for {@code identity}. Must only be called AFTER {@link #shutdownVoxyForCacheWipe}.
     */
    public static synchronized boolean wipeCanonicalVoxyStorage(Path gameDir, CdnIdentity identity) {
        Path canonical = cachePath(gameDir, identity);
        if (canonical == null || !canWipeVoxyStorage(canonical)) {
            return false;
        }
        Path fn = canonical.getFileName();
        if (fn == null || !fn.toString().startsWith("mctg_")) {
            return false;
        }
        if (!Files.exists(canonical)) {
            return true;
        }
        try (Stream<Path> walk = Files.walk(canonical)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
            return !Files.exists(canonical);
        } catch (IOException e) {
            LSSLogger.warn("vss-mctg: failed wiping canonical Voxy cache at " + canonical + ": " + e.getMessage());
            return false;
        }
    }

    private static boolean activeStorageShutdownFailed() {
        return activeIdentity == null && lastShutdownFailed;
    }

    static boolean canWipeWithoutVoxyBindings(boolean classPresent) {
        return !classPresent;
    }

    // Wipes require an idle lifecycle and no live instance. A fork that opens worlds before
    // publishing its instance can race a concurrent wipe during that unpublished interval.
    public static synchronized boolean canWipeVoxyStorage(Path path) {
        return path != null && !isTransitionBarrierActive() && !isCanonicalPathPoisoned(path)
                && canWipeWithCurrentVoxyBindings();
    }

    private static boolean canWipeWithCurrentVoxyBindings() {
        if (!VoxyReflect.AVAILABLE) {
            return canWipeWithoutVoxyBindings(VoxyReflect.VOXY_CLASS_PRESENT);
        }
        try {
            return VoxyReflect.getInstance() == null;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    public static boolean wipeActiveCanonicalVoxyStorage() {
        CdnIdentity id = activeIdentity;
        if (id == null) {
            return false;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameDirectory == null) {
                return false;
            }
            return wipeCanonicalVoxyStorage(mc.gameDirectory.toPath(), id);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** A reset can discard the selected cache even if an old handle prevents a physical wipe. */
    static synchronized boolean resetActiveCache() {
        CdnIdentity identity = activeIdentity;
        if (identity == null) return false;
        String directory = storageDirectory(identity);
        if (shutdownVoxyForCacheWipe(50L) && wipeActiveCanonicalVoxyStorage()) {
            recreateVoxyAfterCacheWipe();
            return true;
        }
        cacheDirectories.quarantine(directory);
        LSSLogger.warn("vss-mctg: could not wipe " + directory + ", selecting a fresh LOD cache");
        ensureVoxyAlignedOnGameThread(identity);
        return false;
    }

    /** Recreates a clean Voxy instance &amp; renderer on the canonical path after a cache wipe. */
    public static synchronized void recreateVoxyAfterCacheWipe() {
        if (activeIdentity == null || !isVoxyRuntimeUsable() || shutdownInProgress.get()
                || instancePendingRetirement != null) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null || mc.getSingleplayerServer() != null) {
                return;
            }
            cycleVoxyInstanceToCanonicalDir();
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: failed recreating Voxy after cache wipe: " + t.getMessage());
        }
    }

    static Path syncStateFile(CdnIdentity identity) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameDirectory == null || identity == null) return null;
            Path dir = cachePath(mc.gameDirectory.toPath(), identity);
            return dir == null ? null : dir.resolve(V22ClientSyncState.DEFAULT_FILE_NAME);
        } catch (LinkageError headless) {
            return null;
        }
    }

    /** Voxy can request a multiplayer path before the managed identity frame arrives. */
    public static Path resolveDefaultMultiplayerPath(Path original) {
        if (original == null || original.getFileName() == null || activeIdentity != null || pendingBackendDirectory != null) return original;
        String name = original.getFileName().toString();
        String selected = cacheDirectories.defaultDirectory(name);
        return name.equals(selected) ? original : original.resolveSibling(selected);
    }

    static Path multiplayerCachePath(Path gameDir) {
        CdnIdentity identity = activeIdentity;
        if (identity != null) return cachePath(gameDir, identity);
        String pending = pendingBackendDirectory;
        return pending == null ? null
                : gameDir.resolve(".voxy").resolve("saves").resolve(cacheDirectories.defaultDirectory(pending)).toAbsolutePath();
    }

    public static Path resolveVoxyBasePath(Path gameDir) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getSingleplayerServer() != null) {
                return null;
            }
            return multiplayerCachePath(gameDir);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void noteSelectedMultiplayerPath(Path path) {
        selectedMultiplayerPath = path == null ? null : path.normalize();
    }

    private static String detachableDirectory(Object live) {
        Path path = VoxyReflect.probeStoragePath(live);
        Path selected = selectedMultiplayerPath;
        return path != null && path.normalize().equals(selected) && path.getFileName() != null
                ? path.getFileName().toString() : null;
    }

    private record ShutdownStep(boolean succeeded, ThrowingRunnable worker) {}
    private static final ShutdownStep DETACH_FAILED = new ShutdownStep(false, null);

    private static boolean detachAndShutdownVoxyInstance(Minecraft mc, long timeoutMillis) throws InterruptedException {
        ShutdownStep step;
        if (mc == null) {
            return false;
        }
        if (mc.isSameThread()) {
            step = detachAndPrepareOrRunOnRenderThread(mc);
        } else {
            Future<ShutdownStep> future = mc.submit(() -> {
                // This render job can start after the waiting caller's deadline. Own a fresh fence
                // and drain so work admitted after that caller returned cannot race the shutdown.
                bridgeTransitionBarrierDepth.incrementAndGet();
                lifecycleEpoch.incrementAndGet();
                try {
                    return drainIngester(0L) ? detachAndPrepareOrRunOnRenderThread(mc) : DETACH_FAILED;
                } finally {
                    bridgeTransitionBarrierDepth.decrementAndGet();
                    lifecycleEpoch.incrementAndGet();
                }
            });
            try {
                step = future.get(Math.min(Math.max(500L, timeoutMillis), 2_000L), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                future.cancel(false);
                Thread.currentThread().interrupt();
                return false;
            } catch (TimeoutException | ExecutionException | RuntimeException failure) {
                future.cancel(false);
                LSSLogger.warn("vss-mctg: failed detaching/shutting down Voxy on render thread: " + failure.getMessage());
                return false;
            }
        }
        if (step.worker() == null) return step.succeeded();
        return runShutdownBounded(step.worker(), null, timeoutMillis);
    }

    private static ShutdownStep detachAndPrepareOrRunOnRenderThread(Minecraft mc) {
        Object live = VoxyReflect.getInstanceQuietly();
        if (live == null || !detachRenderer(mc)) return DETACH_FAILED;
        boolean inherited = VoxyReflect.canShutdownOffRenderThread(live);
        var transition = new DetachedClose(VoxyReflect.HANDLES, live, detachableDirectory(live), mc.level, inherited);
        ThrowingRunnable shutdown = () -> transition.run(VoxyReflect.HANDLES::shutdownAndVerifyInstanceLeft);
        if (inherited) {
            try {
                VoxyReflect.setInGame(false);
            } catch (IllegalAccessException failure) {
                LSSLogger.warn("vss-mctg: could not clear the retiring Voxy session flag", failure);
            }
            return new ShutdownStep(false, shutdown);
        }
        // The client override owns GL cleanup. If its super call was not instrumented,
        // shutdown completes synchronously here, with the same renderer and decode fences.
        return new ShutdownStep(runShutdownOnCurrentThread(shutdown,
                () -> VoxyReflect.setInGame(false)), null);
    }

    public static boolean tryCloseDetachedStorage(Object instance, Runnable close) {
        return tryCloseStorage(instance, close, false);
    }

    public static boolean tryCloseInheritedStorage(Object instance, Runnable close) {
        return tryCloseStorage(instance, close, true);
    }

    private static boolean tryCloseStorage(Object instance, Runnable close, boolean inherited) {
        DetachedClose transition = detachedClose.get();
        if (transition == null || transition.inherited() != inherited || transition.instance() != instance
                || transition.directory() == null) return false;
        try {
            if (transition.handles().liveInstance() != null) return false;
        } catch (Throwable unavailable) {
            return false;
        }
        // Consume the handoff even at saturation. The base-method hook can run inside
        // the super call, and a detached worker never inherits this ThreadLocal.
        detachedClose.remove();
        boolean started = cacheDirectories.closeDetached(transition.directory(), transition.level(), close);
        if (started) detachedCloses.incrementAndGet();
        return started;
    }

    static long detachedCloses() {
        return detachedCloses.get();
    }

    static boolean canShutdownOffRenderThread(ResolvedVoxyHandles handles, Object instance, Class<?> baseClass) {
        try {
            return !handles.clientOverridesShutdown()
                    && instance.getClass().getMethod("shutdown").getDeclaringClass() == baseClass;
        } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
            return false;
        }
    }

    private static boolean detachRenderer(Minecraft mc) {
        if (!mc.isSameThread() || !VoxyReflect.shutdownRenderer(mc)) {
            LSSLogger.warn("vss-mctg: aborting Voxy shutdown because live renderer could not be detached");
            return false;
        }
        // ImportManager releases its WorldEngine reference when VoxyInstance.shutdown cancels the import.
        return true;
    }

    private static CycleOutcome cycleVoxyInstanceToCanonicalDir() {
        if (!isVoxyRuntimeUsable() || shutdownInProgress.get() || instancePendingRetirement != null
                || isNativeShutdownActive()) {
            return CycleOutcome.FAILED;
        }
        CdnIdentity expected = activeIdentity;
        if (expected != null && isOpenedVoxyAlignedWith(expected)) return CycleOutcome.ALIGNED;
        bridgeTransitionBarrierDepth.incrementAndGet();
        lifecycleEpoch.incrementAndGet();
        try {
            Minecraft mc = Minecraft.getInstance();
            Object old = VoxyReflect.getInstance();
            if (old != null) {
                PendingRetirement pending = beginRetirement(old, mc, true);
                if (drainIngester(0L)) {
                    completeDeferredInstanceRetirementOnGameThread(mc, pending);
                } else {
                    scheduleRetirementWhenIdle(mc, pending);
                }
                return CycleOutcome.DEFERRED_IDLE;
            }
            if (!isVoxyRuntimeUsable() || shutdownInProgress.get() || instancePendingRetirement != null) {
                return CycleOutcome.FAILED;
            }
            CdnIdentity recheckId = activeIdentity;
            if (cacheDirectories.isClosingLevel(mc.level)) {
                // Voxy caches the engine on the ClientLevel. A different level may start immediately.
                loginDeferredDuringShutdown = true;
                return CycleOutcome.DEFERRED_IDLE;
            }
            clearOpenedVoxyPath();
            if (cacheDirectories.hasQuarantine()) VoxyReflect.clearClosedWorldBinding();
            VoxyReflect.createInstance();
            Object created = VoxyReflect.getInstance();
            if (created == null) {
                VoxyReflect.setInGame(false);
                LSSLogger.info("vss-mctg: Voxy createInstance() did not produce a live instance; skipping renderer rebuild");
                return CycleOutcome.FAILED;
            }
            VoxyReflect.setInGame(true);
            long ep = lifecycleEpoch.incrementAndGet();
            String live = VoxyReflect.probeStorageDirNameOf(created);
            if (live != null) {
                openedVoxySnapshot.set(new OpenedVoxySnapshot(created, live, ep));
            }
            if (recheckId != null && !storageDirectory(recheckId).equals(live)) {
                return CycleOutcome.FAILED;
            }
            VoxyReflect.rebuildRenderer(mc);
            return CycleOutcome.ALIGNED;
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: failed cycling Voxy DB to canonical directory: " + t.getMessage());
            return CycleOutcome.FAILED;
        } finally {
            bridgeTransitionBarrierDepth.decrementAndGet();
            lifecycleEpoch.incrementAndGet();
        }
    }

    public static boolean hasPendingInstanceShutdown() {
        return instancePendingRetirement != null || nativeShutdownToken != null || shutdownInProgress.get();
    }

    private static boolean isCurrentLevelClosing() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && cacheDirectories.isClosingLevel(mc.level);
    }

    static void retryDeferredRetirementOnClientTick() {
        PendingRetirement pending = instancePendingRetirement;
        if (pending == null && loginDeferredDuringShutdown && !isTransitionBarrierActive()
                && !isCurrentLevelClosing()) {
            resumeDeferredLoginCreateOnGameThread();
        }
        if (pending == null || shutdownInProgress.get() || System.nanoTime() - nextRetirementRetryNanos < 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        synchronized (VoxyVelocityLifecycleBridge.class) {
            if (mc != null && instancePendingRetirement == pending && drainIngester(0L)) {
                completeDeferredInstanceRetirementOnGameThread(mc, pending);
            }
        }
    }

    private static PendingRetirement beginRetirement(Object instance, Minecraft mc, boolean rebuildCurrentWorld) {
        PendingRetirement pending = new PendingRetirement(instance, mc == null ? null : mc.level, rebuildCurrentWorld);
        instancePendingRetirement = pending;
        nextRetirementRetryNanos = System.nanoTime() + FAILED_SWITCH_COOLDOWN_NANOS;
        lifecycleEpoch.incrementAndGet();
        return pending;
    }

    private static void scheduleRetirementWhenIdle(Minecraft mc, PendingRetirement pending) {
        if (mc != null) {
            MctgClientNetBridge.runWhenIngesterIdle(() -> mc.tell(() -> {
                synchronized (VoxyVelocityLifecycleBridge.class) {
                    completeDeferredInstanceRetirementOnGameThread(mc, pending);
                }
            }));
        }
    }

    private static boolean completeDeferredInstanceRetirementOnGameThread(Minecraft mc, PendingRetirement pending) {
        if (instancePendingRetirement != pending || !mc.isSameThread() || shutdownInProgress.get()) {
            return false;
        }
        nextRetirementRetryNanos = System.nanoTime() + FAILED_SWITCH_COOLDOWN_NANOS;
        if (!drainIngester(0L)) {
            scheduleRetirementWhenIdle(mc, pending);
            return false;
        }
        boolean closed = true;
        try {
            if (VoxyReflect.getInstance() == pending.instance()) {
                closed = detachAndShutdownVoxyInstance(mc, 0L);
            }
            if (shutdownInProgress.get()) return true;
            if (!clearRetirementIfInstanceLeft(VoxyReflect.getInstance())) {
                return false;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable failure) {
            LSSLogger.warn("vss-mctg: deferred Voxy retirement could not be confirmed: " + failure);
            return false;
        }

        boolean loginWasDeferred;
        synchronized (shutdownStateLock) {
            loginWasDeferred = loginDeferredDuringShutdown;
            loginDeferredDuringShutdown = false;
        }
        boolean shouldRebuild = mc.level != null
                && (pending.rebuildCurrentWorld() || loginWasDeferred || mc.level != pending.initialLevel());
        if (!shouldRebuild || VoxyReflect.getInstanceQuietly() != null) {
            return closed;
        }
        try {
            VoxyReflect.setInGame(true);
        } catch (IllegalAccessException failure) {
            return false;
        }
        if (!isVoxyRuntimeUsable()) {
            return false;
        }
        return cycleVoxyInstanceToCanonicalDir() != CycleOutcome.FAILED;
    }

    static boolean clearRetirementIfInstanceLeft(Object currentInstance) {
        PendingRetirement pending = instancePendingRetirement;
        if (pending == null || currentInstance == pending.instance()) {
            return false;
        }
        instancePendingRetirement = null;
        lifecycleEpoch.incrementAndGet();
        return true;
    }

    private static void retireVoxyAfterSessionEnd() {
        if (!VoxyReflect.AVAILABLE) return;
        try {
            // Legacy Voxy checks isInGame in its disconnect tail, even when an active
            // decode forced the bridge to delay renderer detach until the next tick.
            VoxyReflect.setInGame(false);
            if (hasPendingInstanceShutdown()) return;
            Minecraft mc = Minecraft.getInstance();
            Object old = VoxyReflect.getInstance();
            if (old == null) return;
            // Fence the exact old instance even if vanilla still has its ClientLevel attached.
            PendingRetirement pending = beginRetirement(old, mc, false);
            if (mc != null && mc.isSameThread() && drainIngester(0L)) {
                completeDeferredInstanceRetirementOnGameThread(mc, pending);
            } else {
                scheduleRetirementWhenIdle(mc, pending);
            }
        } catch (Throwable failure) {
            LSSLogger.warn("vss-mctg: could not retire Voxy on switch", failure);
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Throwable;
    }

    public static boolean isShutdownInProgress() {
        return shutdownInProgress.get();
    }

    static boolean isShutdownInProgressForTest() {
        return shutdownInProgress.get();
    }

    static void poisonStorage(String dirName) {
        cacheDirectories.quarantine(dirName);
        lastShutdownFailed = true;
    }

    private static String storageDirNameOf(Object instance, OpenedVoxySnapshot snapshot) {
        if (snapshot != null && (snapshot.instance() == instance || !VoxyReflect.VOXY_CLASS_PRESENT)) {
            return snapshot.dirName();
        }
        return VoxyReflect.probeStorageDirNameOf(instance);
    }

    private static void performShutdown(
            ShutdownCompletion completion, OpenedVoxySnapshot snapshot, String directory,
            ThrowingRunnable shutdownAction, ThrowingRunnable postShutdownHook) {
        IN_BRIDGE_SHUTDOWN_WORKER.set(Boolean.TRUE);
        try {
            shutdownAction.run();
            lastShutdownFailed = false;
        } catch (Throwable failure) {
            completion.failure = failure;
            poisonStorage(directory);
            LSSLogger.error("vss-mctg: Voxy shutdown failed for " + directory, failure);
        } finally {
            try {
                if (postShutdownHook != null) postShutdownHook.run();
            } catch (Throwable cleanupFailure) {
                // A session-flag update can fail after storage has closed.
                if (completion.failure == null) completion.failure = cleanupFailure;
                LSSLogger.warn("vss-mctg: Voxy post-shutdown cleanup threw", cleanupFailure);
            } finally {
                IN_BRIDGE_SHUTDOWN_WORKER.set(Boolean.FALSE);
                completion.succeeded = completion.failure == null;
                openedVoxySnapshot.compareAndSet(snapshot, null);
                boolean shouldResumeLogin = false;
                synchronized (shutdownStateLock) {
                    if (shutdownGeneration.get() == completion.generation) {
                        shutdownInProgress.set(false);
                        activeShutdownCompletion = null;
                        shouldResumeLogin = loginDeferredDuringShutdown;
                        lifecycleEpoch.incrementAndGet();
                    }
                }
                completion.done.countDown();
                // A vendor that leaves its singleton installed after throwing is retried by
                // retryDeferredRetirementOnClientTick with backoff.
                PendingRetirement pending = instancePendingRetirement;
                if (completion.succeeded || pending == null || nativeInstanceHasLeft(pending.instance())) {
                    resumeAfterShutdown(shouldResumeLogin);
                }
            }
        }
    }

    private static boolean runShutdownOnCurrentThread(
            ThrowingRunnable shutdownAction,
            ThrowingRunnable postShutdownHook) {
        final long myGen;
        final ShutdownCompletion comp;
        synchronized (shutdownStateLock) {
            if (shutdownInProgress.get()) {
                return false;
            }
            myGen = shutdownGeneration.incrementAndGet();
            comp = new ShutdownCompletion(myGen);
            activeShutdownCompletion = comp;
            shutdownInProgress.set(true);
            lifecycleEpoch.incrementAndGet();
        }
        final OpenedVoxySnapshot snapAtStart = openedVoxySnapshot.get();
        final String shuttingDownDir = storageDirNameOf(VoxyReflect.getInstanceQuietly(), snapAtStart);
        performShutdown(comp, snapAtStart, shuttingDownDir, shutdownAction, postShutdownHook);
        return comp.succeeded;
    }

    static boolean runShutdownBounded(
            ThrowingRunnable shutdownAction,
            ThrowingRunnable postShutdownHook,
            long timeoutMillis) throws InterruptedException {
        final long myGen;
        final ShutdownCompletion comp;
        synchronized (shutdownStateLock) {
            if (shutdownInProgress.get()) {
                return false;
            }
            myGen = shutdownGeneration.incrementAndGet();
            comp = new ShutdownCompletion(myGen);
            activeShutdownCompletion = comp;
            shutdownInProgress.set(true);
            lifecycleEpoch.incrementAndGet();
        }
        final OpenedVoxySnapshot snapAtStart = openedVoxySnapshot.get();
        final String shuttingDownDir = storageDirNameOf(VoxyReflect.getInstanceQuietly(), snapAtStart);
        Thread t = new Thread(() -> performShutdown(comp, snapAtStart, shuttingDownDir, shutdownAction, postShutdownHook),
                "vss-mctg-voxy-shutdown-" + myGen);
        t.setDaemon(true);
        t.start();
        if (timeoutMillis == 0L) return comp.done.getCount() == 0 && comp.succeeded;
        boolean finished = comp.done.await(timeoutMillis, TimeUnit.MILLISECONDS);
        if (!finished) {
            // Do NOT interrupt t: VoxyInstance.shutdown() holds a non-finally StampedLock writeLock across
            // Thread.sleep(10), so interrupting would corrupt Voxy internals; instead let t finish cleanly
            // in the background and reset shutdownInProgress in its finally block.
            LSSLogger.warn("vss-mctg: Voxy shutdown (gen=" + myGen + ") exceeded " + timeoutMillis
                    + "ms deadline; holding shutdown barrier until worker exits");
            return false;
        }
        if (comp.failure != null) {
            LSSLogger.warn("vss-mctg: Voxy shutdown or session cleanup failed: " + comp.failure.getMessage());
            return false;
        }
        return comp.succeeded;
    }

    private static void resumeAfterShutdown(boolean shouldResumeLogin) {
        PendingRetirement pending = instancePendingRetirement;
        if (pending != null && VoxyReflect.AVAILABLE) {
            scheduleRetirementWhenIdle(Minecraft.getInstance(), pending);
        } else if (shouldResumeLogin) {
            Runnable resumeHook = deferredLoginResumeHookForTest;
            if (resumeHook != null) {
                resumeHook.run();
            } else {
                resumeDeferredLoginCreateOnGameThread();
            }
        }
    }

    /** Package-private resolved handle bundle so unit tests can verify modern (0.2.15+) and legacy Voxy shapes. */
    record ResolvedVoxyHandles(
            MethodHandle getInstance,
            MethodHandle rawInstanceGetter,
            MethodHandle shutdownInstance,
            MethodHandle createInstance,
            MethodHandle isAvailable,
            MethodHandle getStorageBasePath,
            Field basePathField,
            Field isInGameField,
            Field inSessionField,
            Class<?> rendererHolderClass,
            MethodHandle rendererHolderStaticGet,
            MethodHandle rendererStaticGet,
            MethodHandle rendererShutdown,
            MethodHandle rendererGet,
            MethodHandle rendererCreate,
            MethodHandle rendererSetWorld,
            MethodHandle renderResourceClear,
            boolean clientOverridesShutdown
    ) {
        private boolean hasRenderer(Object holder) throws Throwable {
            return (holder != null && rendererGet != null && rendererGet.invoke(holder) != null)
                    || (rendererStaticGet != null && rendererStaticGet.invoke() != null);
        }

        void ensureRenderer(Object holder, Level level, Runnable reloadLevelRenderer) throws Throwable {
            if (hasRenderer(holder)) return;
            if (holder == null || rendererCreate == null) {
                reloadLevelRenderer.run();
                return;
            }
            if (rendererSetWorld != null) {
                rendererSetWorld.invoke(holder, level);
                if (hasRenderer(holder)) return;
            }
            rendererCreate.invoke(holder);
        }

        void shutdownAndVerifyInstanceLeft() throws Throwable {
            Object instance = liveInstance();
            if (instance == null) return;
            // Trust normal completion. Some builds log and swallow flush/close errors in free().
            shutdownInstance.invokeExact();
            if (liveInstance() == instance) {
                throw new IllegalStateException("Voxy shutdown returned with the old instance still active");
            }
        }

        Object liveInstance() throws Throwable {
            if (rawInstanceGetter != null) return (Object) rawInstanceGetter.invokeExact();
            return (Object) getInstance.invokeExact();
        }
    }

    record ResolvedVoxyConfigHandles(
            MethodHandle configSingletonGetter,
            Field enabledField,
            MethodHandle renderingEnabledGetter,
            Field ingestEnabledField
    ) {
        boolean isEnabled() {
            try {
                Object cfg = configSingletonGetter.invoke();
                if (cfg == null) return true;
                if (enabledField != null) {
                    return enabledField.getBoolean(cfg);
                }
                if (renderingEnabledGetter != null) {
                    return (boolean) renderingEnabledGetter.invoke(cfg);
                }
                return true;
            } catch (Throwable ignored) {
                return true;
            }
        }

        boolean isIngestEnabled() {
            if (ingestEnabledField == null) {
                return false;
            }
            try {
                Object cfg = configSingletonGetter.invoke();
                return cfg != null && ingestEnabledField.getBoolean(cfg);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    static ResolvedVoxyConfigHandles resolveVoxyConfigHandles(Class<?> voxyConfigClass) throws Throwable {
        MethodHandles.Lookup lk = MethodHandles.publicLookup();
        Field configField = voxyConfigClass.getField("CONFIG");
        MethodHandle cfgGetter = lk.unreflectGetter(configField).asType(MethodType.methodType(Object.class));

        Field enabledField = null;
        try {
            Field f = voxyConfigClass.getDeclaredField("enabled");
            if (f.getType() == boolean.class) {
                f.setAccessible(true);
                enabledField = f;
            }
        } catch (NoSuchFieldException ignored) {
        }

        MethodHandle renderingEnabledMh = null;
        try {
            renderingEnabledMh = lk.findVirtual(voxyConfigClass, "isRenderingEnabled", MethodType.methodType(boolean.class))
                    .asType(MethodType.methodType(boolean.class, Object.class));
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
        }

        Field ingestEnabledField = null;
        try {
            Field f = voxyConfigClass.getDeclaredField("ingestEnabled");
            if (f.getType() == boolean.class) {
                f.setAccessible(true);
                ingestEnabledField = f;
            }
        } catch (NoSuchFieldException ignored) {
        }

        return new ResolvedVoxyConfigHandles(cfgGetter, enabledField, renderingEnabledMh, ingestEnabledField);
    }

    static ResolvedVoxyHandles resolveVoxyHandles(
            Class<?> voxyCommon,
            Class<?> voxyInstance,
            Class<?> voxyClientInstance,
            Class<?> modernRendererHolder,
            Class<?> legacyRendererHolder) throws Throwable {
        return resolveVoxyHandles(
                voxyCommon, voxyInstance, voxyClientInstance, modernRendererHolder, legacyRendererHolder, null);
    }

    static ResolvedVoxyHandles resolveVoxyHandles(
            Class<?> voxyCommon,
            Class<?> voxyInstance,
            Class<?> voxyClientInstance,
            Class<?> modernRendererHolder,
            Class<?> legacyRendererHolder,
            Class<?> clientSessionEvents) throws Throwable {
        return resolveVoxyHandlesWithCandidates(
                voxyCommon,
                voxyInstance,
                voxyClientInstance,
                new Class<?>[]{modernRendererHolder, legacyRendererHolder},
                clientSessionEvents,
                null);
    }

    static ResolvedVoxyHandles resolveVoxyHandlesWithCandidates(
            Class<?> voxyCommon,
            Class<?> voxyInstance,
            Class<?> voxyClientInstance,
            Class<?>[] rendererHolderCandidates,
            Class<?> clientSessionEvents,
            Class<?> renderResourceReuseClass) throws Throwable {
        MethodHandles.Lookup lk = MethodHandles.publicLookup();
        MethodHandle getInst = lk.findStatic(voxyCommon, "getInstance", MethodType.methodType(voxyInstance))
                .asType(MethodType.methodType(Object.class));
        MethodHandle rawInstance = null;
        try {
            rawInstance = MethodHandles.privateLookupIn(voxyCommon, MethodHandles.lookup())
                    .findStaticGetter(voxyCommon, "INSTANCE", voxyInstance)
                    .asType(MethodType.methodType(Object.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            LSSLogger.debug("vss-mctg: using public VoxyCommon.getInstance() for lifecycle reads", unavailable);
        }
        MethodHandle shutInst = lk.findStatic(voxyCommon, "shutdownInstance", MethodType.methodType(void.class));
        MethodHandle createInst = lk.findStatic(voxyCommon, "createInstance", MethodType.methodType(void.class));

        MethodHandle isAvail = null;
        try {
            isAvail = lk.findStatic(voxyCommon, "isAvailable", MethodType.methodType(boolean.class));
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
        }

        // Optional legacy static flag: present in Voxy 0.2.9-alpha, removed in Voxy 0.2.15-beta+.
        Field inGame = null;
        try {
            Field pub = voxyClientInstance.getField("isInGame");
            if (pub.getType() == boolean.class && java.lang.reflect.Modifier.isStatic(pub.getModifiers())) {
                inGame = pub;
            }
        } catch (NoSuchFieldException ignored) {
            try {
                Field decl = voxyClientInstance.getDeclaredField("isInGame");
                if (decl.getType() == boolean.class && java.lang.reflect.Modifier.isStatic(decl.getModifiers())) {
                    decl.setAccessible(true);
                    inGame = decl;
                }
            } catch (NoSuchFieldException ignored2) {
            }
        }

        // Modern Voxy 0.2.15+ session flag: ClientSessionEvents.inSession.
        Field inSession = null;
        if (clientSessionEvents != null) {
            try {
                Field decl = clientSessionEvents.getDeclaredField("inSession");
                if (decl.getType() == boolean.class && java.lang.reflect.Modifier.isStatic(decl.getModifiers())) {
                    decl.setAccessible(true);
                    inSession = decl;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }

        MethodHandle storagePathMh = null;
        Field baseField = null;
        try {
            storagePathMh = lk.findVirtual(voxyClientInstance, "getStorageBasePath", MethodType.methodType(Path.class))
                    .asType(MethodType.methodType(Path.class, Object.class));
        } catch (NoSuchMethodException olderVoxy) {
            baseField = voxyClientInstance.getDeclaredField("basePath");
            baseField.setAccessible(true);
        }

        // Optional renderer holder handles across Voxy builds:
        // Rung 1 = IVoxyRenderSystemHolder (0.2.18+ / 0.2.15-beta),
        // Rung 2 = VoxyRenderSystemAccess (0.2.15-alpha NeoForge),
        // Rung 3 = IGetVoxyRenderSystem (0.2.9 legacy).
        Class<?> holderCls = null;
        MethodHandle holderStaticGet = null;
        MethodHandle holderStaticRsGet = null;
        MethodHandle holderShutdown = null;
        MethodHandle holderGet = null;
        MethodHandle holderCreate = null;
        MethodHandle holderSetWorld = null;
        if (rendererHolderCandidates != null) {
            for (Class<?> candidate : rendererHolderCandidates) {
                if (candidate == null) continue;
                MethodHandle shut = findFirstVoidVirtual(lk, candidate, "voxy$shutdownRenderer", "shutdownRenderer");
                if (shut != null) {
                    holderCls = candidate;
                    holderShutdown = shut;
                    holderStaticGet = findOptionalStaticHolderGet(lk, candidate);
                    holderStaticRsGet = findOptionalStaticRenderSystemGet(lk, candidate);
                    holderGet = findFirstGetterVirtual(lk, candidate,
                            "voxy$getRenderSystem", "getVoxyRenderSystem", "getRenderSystem");
                    holderCreate = findFirstVoidVirtual(lk, candidate,
                            "voxy$createRenderer", "createRenderer");
                    holderSetWorld = findFirstSetWorldVirtual(lk, candidate,
                            "voxy$setWorld", "setWorld");
                    break;
                }
            }
        }

        MethodHandle renderResourceClear = null;
        if (renderResourceReuseClass != null) {
            try {
                renderResourceClear = lk.findStatic(
                        renderResourceReuseClass, "clearResources", MethodType.methodType(void.class));
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }

        boolean clientOverridesShutdown = false;
        try {
            voxyClientInstance.getDeclaredMethod("shutdown");
            clientOverridesShutdown = true;
        } catch (NoSuchMethodException ignored) {
        }

        return new ResolvedVoxyHandles(
                getInst, rawInstance, shutInst, createInst, isAvail, storagePathMh, baseField, inGame, inSession,
                holderCls, holderStaticGet, holderStaticRsGet, holderShutdown, holderGet, holderCreate,
                holderSetWorld, renderResourceClear, clientOverridesShutdown);
    }

    private static MethodHandle findOptionalStaticHolderGet(MethodHandles.Lookup lk, Class<?> holderType) {
        try {
            return lk.findStatic(holderType, "getNullableHolder", MethodType.methodType(holderType))
                    .asType(MethodType.methodType(Object.class));
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            return null;
        }
    }

    private static MethodHandle findOptionalStaticRenderSystemGet(MethodHandles.Lookup lk, Class<?> holderType) {
        try {
            var m = holderType.getMethod("getNullable");
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 0
                    && m.getReturnType() != void.class) {
                return lk.unreflect(m).asType(MethodType.methodType(Object.class));
            }
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
        }
        return null;
    }

    private static MethodHandle findFirstVoidVirtual(MethodHandles.Lookup lk, Class<?> owner, String... names) {
        for (String name : names) {
            try {
                return lk.findVirtual(owner, name, MethodType.methodType(void.class))
                        .asType(MethodType.methodType(void.class, Object.class));
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }
        return null;
    }

    private static MethodHandle findFirstGetterVirtual(MethodHandles.Lookup lk, Class<?> owner, String... names) {
        for (String name : names) {
            try {
                Class<?> rsCls = owner.getMethod(name).getReturnType();
                if (rsCls != void.class) {
                    return lk.findVirtual(owner, name, MethodType.methodType(rsCls))
                            .asType(MethodType.methodType(Object.class, Object.class));
                }
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }
        return null;
    }

    private static MethodHandle findFirstSetWorldVirtual(MethodHandles.Lookup lk, Class<?> owner, String... names) {
        for (String name : names) {
            try {
                return lk.findVirtual(owner, name, MethodType.methodType(void.class, Level.class))
                        .asType(MethodType.methodType(void.class, Object.class, Level.class));
            } catch (NoSuchMethodException | IllegalAccessException | LinkageError ignored) {
            }
        }
        return null;
    }

    /** One-time cached reflective bridge to Voxy's lifecycle API (zero per-call {@code Class.forName}). */
    private static final class VoxyReflect {
        static final boolean VOXY_CLASS_PRESENT;
        static final boolean AVAILABLE;
        private static final ResolvedVoxyHandles HANDLES;
        private static final Class<?> VOXY_INSTANCE_CLASS;
        private static volatile ResolvedVoxyConfigHandles lazyConfigHandles;
        private static volatile boolean configResolutionFailed;

        static {
            ResolvedVoxyHandles resolved = null;
            Class<?> voxyCommon = null;
            Class<?> voxyInstance = null;
            boolean present = true;
            try {
                voxyCommon = Class.forName("me.cortex.voxy.commonImpl.VoxyCommon", false,
                        VoxyVelocityLifecycleBridge.class.getClassLoader());
            } catch (ClassNotFoundException absent) {
                present = false;
            } catch (LinkageError | SecurityException broken) {
                LSSLogger.warn("vss-mctg: could not load Voxy lifecycle class: " + broken);
            }
            VOXY_CLASS_PRESENT = present;
            if (voxyCommon != null) {
                try {
                    voxyInstance = Class.forName("me.cortex.voxy.commonImpl.VoxyInstance");
                    Class<?> voxyClientInstance = Class.forName("me.cortex.voxy.client.VoxyClientInstance");
                    Class<?>[] holderCandidates = new Class<?>[]{
                            loadOptionalClass("me.cortex.voxy.client.core.IVoxyRenderSystemHolder"),
                            loadOptionalClass("me.cortex.voxy.client.core.VoxyRenderSystemAccess"),
                            loadOptionalClass("me.cortex.voxy.client.core.IGetVoxyRenderSystem")
                    };
                    Class<?> sessionEvents = loadOptionalClass("me.cortex.voxy.client.ClientSessionEvents");
                    Class<?> renderResourceReuse = loadOptionalClass(
                            "me.cortex.voxy.client.core.rendering.util.RenderResourceReuse");
                    resolved = resolveVoxyHandlesWithCandidates(
                            voxyCommon, voxyInstance, voxyClientInstance, holderCandidates, sessionEvents, renderResourceReuse);
                } catch (Throwable t) {
                    LSSLogger.warn("vss-mctg: Voxy detected, but reflective lifecycle bridge failed to initialize: " + t);
                }
            }
            AVAILABLE = resolved != null;
            HANDLES = resolved;
            VOXY_INSTANCE_CLASS = voxyInstance;
        }

        private static Class<?> loadOptionalClass(String name) {
            try {
                return Class.forName(name);
            } catch (Throwable ignored) {
                return null;
            }
        }

        static boolean isCommonAvailable() {
            if (HANDLES == null) return false;
            if (HANDLES.isAvailable() == null) return true;
            try {
                return (boolean) HANDLES.isAvailable().invokeExact();
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static ResolvedVoxyConfigHandles ensureConfigHandlesAfterAvailable() {
            ResolvedVoxyConfigHandles cached = lazyConfigHandles;
            if (cached != null || configResolutionFailed) {
                return cached;
            }
            // Guard: NEVER load VoxyConfig unless VoxyCommon.isAvailable() has already returned true!
            if (!isCommonAvailable()) {
                return null;
            }
            synchronized (VoxyReflect.class) {
                if (lazyConfigHandles != null || configResolutionFailed) {
                    return lazyConfigHandles;
                }
                try {
                    Class<?> cfgCls = Class.forName("me.cortex.voxy.client.config.VoxyConfig");
                    lazyConfigHandles = resolveVoxyConfigHandles(cfgCls);
                } catch (Throwable t) {
                    configResolutionFailed = true;
                }
                return lazyConfigHandles;
            }
        }

        static boolean isConfigEnabled() {
            ResolvedVoxyConfigHandles cfg = ensureConfigHandlesAfterAvailable();
            return cfg == null || cfg.isEnabled();
        }

        static boolean isConfigIngestEnabled() {
            ResolvedVoxyConfigHandles cfg = ensureConfigHandlesAfterAvailable();
            return cfg != null && cfg.isIngestEnabled();
        }

        static Object getInstance() throws Throwable {
            return HANDLES == null ? null : HANDLES.liveInstance();
        }

        static Object getInstanceQuietly() {
            if (HANDLES == null) return null;
            try {
                return getInstance();
            } catch (Throwable ignored) {
                return null;
            }
        }

        static boolean hasLiveInstance() {
            return getInstanceQuietly() != null;
        }

        static boolean canShutdownOffRenderThread(Object instance) {
            return HANDLES != null && VoxyVelocityLifecycleBridge.canShutdownOffRenderThread(
                    HANDLES, instance, VOXY_INSTANCE_CLASS);
        }

        // While the singleton is absent, this public lookup drops the ClientLevel identifier's
        // weak reference to its previous engine. A throwing close can leave that engine live.
        static void clearClosedWorldBinding() {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.level == null || getInstance() != null) return;
                Class<?> id = Class.forName("me.cortex.voxy.commonImpl.WorldIdentifier");
                id.getMethod("ofEngineNullable", Level.class).invoke(null, mc.level);
            } catch (ReflectiveOperationException | LinkageError ignored) {
                // Older versions may not cache an engine on the identifier.
            } catch (Throwable unavailable) {
                LSSLogger.warn("vss-mctg: could not clear the old world binding", unavailable);
            }
        }

        static void createInstance() throws Throwable {
            if (HANDLES != null) HANDLES.createInstance().invoke();
        }

        static void setInGame(boolean value) throws IllegalAccessException {
            if (HANDLES == null) return;
            if (HANDLES.isInGameField() != null) {
                HANDLES.isInGameField().setBoolean(null, value);
            }
            if (HANDLES.inSessionField() != null) {
                HANDLES.inSessionField().setBoolean(null, value);
            }
        }

        private static Object resolveRendererHolder(Minecraft mc) {
            if (HANDLES == null || HANDLES.rendererHolderClass() == null) return null;
            if (HANDLES.rendererHolderStaticGet() != null) {
                try {
                    Object holder = HANDLES.rendererHolderStaticGet().invoke();
                    if (holder != null) return holder;
                } catch (Throwable ignored) {
                }
            }
            if (mc != null && mc.levelRenderer != null
                    && HANDLES.rendererHolderClass().isInstance(mc.levelRenderer)) {
                return mc.levelRenderer;
            }
            return null;
        }

        /**
         * Detaches any active {@code VoxyRenderSystem} on the render thread and verifies that no live
         * renderer remains attached before {@code VoxyInstance.shutdown()} waits on {@code WorldEngine}
         * refcounts. Returns {@code true} iff verified detached (or no renderer is attached).
         */
        static boolean shutdownRenderer(Minecraft mc) {
            if (HANDLES == null) return false;
            Object holder = resolveRendererHolder(mc);
            if (holder != null) {
                if (HANDLES.rendererGet() == null && HANDLES.rendererStaticGet() == null) {
                    return false;
                }
                if (HANDLES.rendererShutdown() == null) {
                    try {
                        Object existing = HANDLES.rendererGet() != null ? HANDLES.rendererGet().invoke(holder) : null;
                        if (existing != null) {
                            LSSLogger.warn("vss-mctg: Voxy renderer holder has no shutdown method while renderer is live");
                            return false;
                        }
                        if (HANDLES.rendererStaticGet() != null && HANDLES.rendererStaticGet().invoke() != null) {
                            return false;
                        }
                        return true;
                    } catch (Throwable t) {
                        return false;
                    }
                }
                try {
                    HANDLES.rendererShutdown().invoke(holder);
                    if (HANDLES.rendererGet() != null && HANDLES.rendererGet().invoke(holder) != null) {
                        LSSLogger.warn("vss-mctg: Voxy renderer remained attached after shutdownRenderer()");
                        return false;
                    }
                    if (HANDLES.rendererStaticGet() != null && HANDLES.rendererStaticGet().invoke() != null) {
                        LSSLogger.warn("vss-mctg: static VoxyRenderSystem remained non-null after shutdownRenderer()");
                        return false;
                    }
                    return true;
                } catch (Throwable t) {
                    LSSLogger.warn("vss-mctg: failed shutting down Voxy renderer before DB switch: " + t.getMessage());
                    return false;
                }
            }
            try {
                if (HANDLES.rendererStaticGet() != null && HANDLES.rendererStaticGet().invoke() != null) {
                    LSSLogger.warn("vss-mctg: live VoxyRenderSystem detected without accessible holder; cannot detach safely");
                    return false;
                }
            } catch (Throwable t) {
                return false;
            }
            if (mc != null && mc.levelRenderer != null && HANDLES.rendererStaticGet() == null) {
                LSSLogger.warn("vss-mctg: cannot confirm Voxy renderer detachment without a holder or static probe");
                return false;
            }
            return true;
        }

        static void rebuildRenderer(Minecraft mc) {
            if (mc == null || mc.level == null) return;
            Object holder = resolveRendererHolder(mc);
            try {
                HANDLES.ensureRenderer(holder, mc.level, () -> {
                    if (mc.levelRenderer != null) mc.levelRenderer.allChanged();
                });
            } catch (Throwable t) {
                LSSLogger.warn("vss-mctg: failed rebuilding Voxy renderer after DB switch: " + t.getMessage());
            }
        }

        static String probeStorageDirNameOf(Object inst) {
            Path path = probeStoragePath(inst);
            return path == null || path.getFileName() == null ? null : path.getFileName().toString();
        }

        static Path probeStoragePath(Object inst) {
            if (!AVAILABLE || inst == null) return null;
            try {
                return HANDLES.getStorageBasePath() != null
                        ? (Path) HANDLES.getStorageBasePath().invoke(inst)
                        : (HANDLES.basePathField() != null ? (Path) HANDLES.basePathField().get(inst) : null);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
