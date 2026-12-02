package dev.vox.lss.mctg.client;

import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.mixin.VoxyStoragePathMixin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class VoxyVelocityLifecycleBridgeTest {

    // Mirrors Voxy 0.2.15-beta+: no VoxyClientInstance.isInGame static field,
    // public getStorageBasePath(), and IVoxyRenderSystemHolder-style holder.
    public static class ModernVoxyInstance {
        public void shutdown() {}
    }

    public static class ModernVoxyCommon {
        static ModernVoxyInstance instance;
        static boolean available = true;
        public static ModernVoxyInstance getInstance() { return instance; }
        public static void shutdownInstance() { instance = null; }
        public static void createInstance() { instance = new ModernVoxyClientInstance(Path.of("/tmp/.voxy/saves/mctg_test")); }
        public static boolean isAvailable() { return available; }
    }

    public static class ModernVoxyClientInstance extends ModernVoxyInstance {
        private final Path basePath;
        ModernVoxyClientInstance(Path basePath) { this.basePath = basePath; }
        public Path getStorageBasePath() { return basePath; }
    }

    public static class ModernClientSessionEvents {
        public static boolean inSession = false;
    }

    public static class SampleVoxyConfig {
        public static final SampleVoxyConfig CONFIG = new SampleVoxyConfig();
        public boolean enabled = true;
        public boolean ingestEnabled = true;
    }

    public interface ModernRenderHolder {
        Object voxy$getRenderSystem();
        void voxy$shutdownRenderer();
        void voxy$createRenderer();
        static ModernRenderHolder getNullableHolder() { return ModernRenderHolderImpl.CURRENT; }
    }

    public static class ModernRenderHolderImpl implements ModernRenderHolder {
        static ModernRenderHolderImpl CURRENT;
        Object renderer = new Object();
        int shutdownCalls;
        int createCalls;

        @Override public Object voxy$getRenderSystem() { return renderer; }
        @Override public void voxy$shutdownRenderer() { shutdownCalls++; renderer = null; }
        @Override public void voxy$createRenderer() { createCalls++; renderer = new Object(); }
    }

    // Mirrors Rung-2 IGetVoxyRenderSystem in Voxy 0.2.15-beta
    public interface Rung2RenderSystemHolder {
        Object getVoxyRenderSystem();
        void shutdownRenderer();
        void createRenderer();
        static Rung2RenderSystemHolder getNullableHolder() { return Rung2HolderImpl.CURRENT; }
    }

    public static class Rung2HolderImpl implements Rung2RenderSystemHolder {
        static Rung2HolderImpl CURRENT;
        Object renderer = new Object();
        int shutdownCalls;
        int createCalls;

        @Override public Object getVoxyRenderSystem() { return renderer; }
        @Override public void shutdownRenderer() { shutdownCalls++; renderer = null; }
        @Override public void createRenderer() { createCalls++; renderer = new Object(); }
    }

    // Mirrors legacy Voxy 0.2.9-alpha: has isInGame static field, private basePath field,
    // and IGetVoxyRenderSystem-style holder.
    public static class LegacyVoxyInstance {}

    public static class LegacyVoxyCommon {
        static LegacyVoxyInstance instance;
        public static LegacyVoxyInstance getInstance() { return instance; }
        public static void shutdownInstance() { instance = null; }
        public static void createInstance() { instance = new LegacyVoxyClientInstance(Path.of("/tmp/.voxy/saves/mctg_legacy")); }
    }

    public static class LegacyVoxyClientInstance extends LegacyVoxyInstance {
        public static boolean isInGame = false;
        private final Path basePath;
        LegacyVoxyClientInstance(Path basePath) { this.basePath = basePath; }
    }

    public interface LegacyRenderHolder {
        void shutdownRenderer();
    }

    @Test
    void backgroundCloseReleasesOnlyItsOwnLevelAndQuarantinesItsOwnFailedDirectory() throws Exception {
        var paths = new VoxyCacheDirectories();
        var a = new CdnIdentity("cluster", "a", "world", 1, "policy");
        String old = paths.directory(a);
        Object level = new Object();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            assertTrue(paths.closeDetached(old, level, () -> {
                entered.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("close not released");
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                throw new IllegalStateException("simulated close error");
            }));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertTrue(paths.isClosingLevel(level));
            assertFalse(paths.isClosingLevel(new Object()));
            String fresh = paths.directory(a);
            assertNotEquals(old, fresh);
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (paths.isClosingLevel(level) && System.nanoTime() < deadline) Thread.sleep(5);
            assertFalse(paths.isClosingLevel(level));
            assertTrue(paths.unavailable(old));
            assertFalse(paths.unavailable(fresh));
            assertEquals(fresh, paths.directory(a));
        } finally {
            release.countDown();
        }
    }

    @Test
    void backendWithoutIdentityGetsIsolatedStorageUntilConfigurationArrives(@TempDir Path gameDir) {
        try {
            VoxyVelocityLifecycleBridge.onConfigurationStart();
            Path provisional = VoxyVelocityLifecycleBridge.multiplayerCachePath(gameDir);
            assertNotNull(provisional);
            assertEquals(provisional, VoxyVelocityLifecycleBridge.multiplayerCachePath(gameDir));
            VoxyVelocityLifecycleBridge.onConfigurationStart();
            assertNotEquals(provisional, VoxyVelocityLifecycleBridge.multiplayerCachePath(gameDir));
            var id = new CdnIdentity("cluster", "backend", "world", 1, "policy");
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1));
            assertEquals(VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(gameDir, id),
                    VoxyVelocityLifecycleBridge.multiplayerCachePath(gameDir));
        } finally {
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
        assertNull(VoxyVelocityLifecycleBridge.multiplayerCachePath(gameDir));
    }

    @Test
    void resetDuringRetirementAbandonsTheOldCacheAndStopsNewDecodeReservations() {
        var id = new CdnIdentity("cluster", "reset", "world", 1, "policy");
        try (var ingester = new BandAwareVoxyIngester()) {
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(id, 1));
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(new Object());
            assertFalse(ingester.hasDecodeCapacity());
            assertNull(ingester.tryReserveDecodeTicket(new byte[]{1}, false));
            assertFalse(VoxyVelocityLifecycleBridge.resetActiveCache());
            assertNotEquals(id.localStorageDirectoryName(), VoxyVelocityLifecycleBridge.storageDirectory(id));
        } finally {
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(null);
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void closingCacheOnlyRotatesWhenReusedAndUnknownFailureStartsANewNamespace() {
        var paths = new VoxyCacheDirectories();
        var a = new CdnIdentity("cluster", "a", "world", 1, "policy");
        var b = new CdnIdentity("cluster", "b", "world", 1, "policy");
        String first = paths.directory(a);
        String other = paths.directory(b);
        assertTrue(paths.beginDetachedClose(first, a));
        assertTrue(paths.unavailable(first));
        assertTrue(paths.isClosingLevel(a));
        assertFalse(paths.isClosingLevel(b));
        assertFalse(paths.isClosingLevel(null));
        paths.finishDetachedClose(first, true);
        assertFalse(paths.isClosingLevel(a));
        assertEquals(first, paths.directory(a));

        assertTrue(paths.beginDetachedClose(first, a));
        String second = paths.directory(a);
        assertNotEquals(first, second);
        assertEquals(other, paths.directory(b));
        assertTrue(paths.beginDetachedClose(second, b));
        assertFalse(paths.beginDetachedClose(other, null));
        paths.finishDetachedClose(first, false);
        paths.finishDetachedClose(second, false);
        String third = paths.directory(a);
        assertNotEquals(second, third);
        assertEquals(third, paths.directory(a));
        assertFalse(paths.unavailable(third));

        paths.quarantine(null);
        assertTrue(paths.unavailable(third));
        assertTrue(paths.unavailable(other));
        String freshA = paths.directory(a);
        assertNotEquals(freshA, paths.directory(b));
        assertFalse(paths.unavailable(freshA));
        assertEquals(freshA, paths.directory(a));
    }

    @Test
    void resolvesModernVoxy0215WithoutIsInGameField() throws Throwable {
        ModernVoxyCommon.instance = null;
        ModernRenderHolderImpl holder = new ModernRenderHolderImpl();
        ModernRenderHolderImpl.CURRENT = holder;

        VoxyVelocityLifecycleBridge.ResolvedVoxyHandles h = VoxyVelocityLifecycleBridge.resolveVoxyHandles(
                ModernVoxyCommon.class,
                ModernVoxyInstance.class,
                ModernVoxyClientInstance.class,
                ModernRenderHolder.class,
                null);

        assertNotNull(h);
        assertNull(h.isInGameField(), "Modern Voxy 0.2.15+ omits VoxyClientInstance.isInGame");
        assertNotNull(h.isAvailable());
        assertNotNull(h.getStorageBasePath());
        assertEquals(ModernRenderHolder.class, h.rendererHolderClass());
        assertNotNull(h.rendererHolderStaticGet());
        assertNotNull(h.rendererShutdown());
        assertNotNull(h.rendererGet());
        assertNotNull(h.rendererCreate());

        h.createInstance().invoke();
        Object inst = h.getInstance().invoke();
        assertNotNull(inst);
        assertEquals(Path.of("/tmp/.voxy/saves/mctg_test"), (Path) h.getStorageBasePath().invoke(inst));

        Object resolvedHolder = h.rendererHolderStaticGet().invoke();
        assertSame(holder, resolvedHolder);
        h.rendererShutdown().invoke(resolvedHolder);
        assertEquals(1, holder.shutdownCalls);
        assertNull(h.rendererGet().invoke(resolvedHolder));
        h.rendererCreate().invoke(resolvedHolder);
        assertEquals(1, holder.createCalls);
        assertNotNull(h.rendererGet().invoke(resolvedHolder));

        h.shutdownInstance().invoke();
        assertNull(h.getInstance().invoke());
    }

    @Test
    void resolvesLegacyVoxyWithIsInGameAndPrivateBasePath() throws Throwable {
        LegacyVoxyCommon.instance = null;
        LegacyVoxyClientInstance.isInGame = false;

        VoxyVelocityLifecycleBridge.ResolvedVoxyHandles h = VoxyVelocityLifecycleBridge.resolveVoxyHandles(
                LegacyVoxyCommon.class,
                LegacyVoxyInstance.class,
                LegacyVoxyClientInstance.class,
                null,
                LegacyRenderHolder.class);

        assertNotNull(h);
        assertNotNull(h.isInGameField());
        assertNull(h.getStorageBasePath());
        assertNotNull(h.basePathField());
        assertEquals(LegacyRenderHolder.class, h.rendererHolderClass());
        assertNotNull(h.rendererShutdown());

        h.createInstance().invoke();
        h.isInGameField().setBoolean(null, true);
        assertTrue(LegacyVoxyClientInstance.isInGame);
        Object inst = h.getInstance().invoke();
        assertEquals(Path.of("/tmp/.voxy/saves/mctg_legacy"), h.basePathField().get(inst));
        h.shutdownInstance().invoke();
        assertNull(h.getInstance().invoke());
    }

    @Test
    void resolvesAvailabilityConfigAndRung2ClientSessionEventsHandles() throws Throwable {
        ModernVoxyCommon.available = false;
        ModernClientSessionEvents.inSession = false;
        Rung2HolderImpl rung2Holder = new Rung2HolderImpl();
        Rung2HolderImpl.CURRENT = rung2Holder;

        VoxyVelocityLifecycleBridge.ResolvedVoxyHandles h = VoxyVelocityLifecycleBridge.resolveVoxyHandles(
                ModernVoxyCommon.class,
                ModernVoxyInstance.class,
                ModernVoxyClientInstance.class,
                null,
                Rung2RenderSystemHolder.class,
                ModernClientSessionEvents.class);

        assertFalse((boolean) h.isAvailable().invoke(), "isAvailable() must reflect VoxyCommon.isAvailable()");
        ModernVoxyCommon.available = true;
        assertTrue((boolean) h.isAvailable().invoke());

        assertNotNull(h.inSessionField(), "Must resolve Voxy 0.2.15+ ClientSessionEvents.inSession");
        h.inSessionField().setBoolean(null, true);
        assertTrue(ModernClientSessionEvents.inSession);

        // Verify Rung-2 IGetVoxyRenderSystem handles are fully populated (not null!)
        assertEquals(Rung2RenderSystemHolder.class, h.rendererHolderClass());
        assertNotNull(h.rendererHolderStaticGet());
        assertNotNull(h.rendererGet());
        assertNotNull(h.rendererShutdown());
        assertNotNull(h.rendererCreate());
        Object holder = h.rendererHolderStaticGet().invoke();
        assertSame(rung2Holder, holder);
        h.rendererShutdown().invoke(holder);
        assertNull(h.rendererGet().invoke(holder));
        h.rendererCreate().invoke(holder);
        assertNotNull(h.rendererGet().invoke(holder));
        assertEquals(1, rung2Holder.shutdownCalls);
        assertEquals(1, rung2Holder.createCalls);

        // Verify VoxyConfig.CONFIG.enabled and ingestEnabled reflective handles
        VoxyVelocityLifecycleBridge.ResolvedVoxyConfigHandles cfg =
                VoxyVelocityLifecycleBridge.resolveVoxyConfigHandles(SampleVoxyConfig.class);
        SampleVoxyConfig.CONFIG.enabled = true;
        SampleVoxyConfig.CONFIG.ingestEnabled = true;
        assertTrue(cfg.isEnabled());
        assertTrue(cfg.isIngestEnabled());
        SampleVoxyConfig.CONFIG.enabled = false;
        SampleVoxyConfig.CONFIG.ingestEnabled = false;
        assertFalse(cfg.isEnabled());
        assertFalse(cfg.isIngestEnabled());
    }

    @Test
    void timedOutShutdownWorkerNeverClearsNewerOpenedVoxyDirName(@TempDir Path dir) throws Exception {
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);

        try {
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(dir.resolve("mctg_srvA"));
            assertEquals("mctg_srvA", VoxyVelocityLifecycleBridge.openedVoxyDirName());

            boolean finishedFast = VoxyVelocityLifecycleBridge.runShutdownBounded(() -> {
                workerEntered.countDown();
                releaseWorker.await(15, TimeUnit.SECONDS);
            }, null, 35L);

            assertTrue(workerEntered.await(2, TimeUnit.SECONDS));
            assertFalse(finishedFast, "Slow shutdown must time out cleanly without interrupting worker");
            assertTrue(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest());

            // Simulate new session opening mctg_srvB before old timed-out worker exits
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(dir.resolve("mctg_srvB"));
            assertEquals("mctg_srvB", VoxyVelocityLifecycleBridge.openedVoxyDirName());

            releaseWorker.countDown();
            assertTrue(VoxyVelocityLifecycleBridge.awaitActiveShutdownBounded(2_000L));
            assertFalse(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest());
            assertEquals("mctg_srvB", VoxyVelocityLifecycleBridge.openedVoxyDirName(),
                    "Old timed-out shutdown finally MUST NOT clobber newer session's openedVoxyDirName!");
        } finally {
            releaseWorker.countDown();
            VoxyVelocityLifecycleBridge.awaitActiveShutdownBounded(2_000L);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void wipeCanonicalVoxyStorageDeletesNestedStorageAndSyncFile(@TempDir Path gameDir) throws Exception {
        CdnIdentity id = new CdnIdentity("cluster", "srv1", "w1", 1L, "pol1", CdnIdentity.CURRENT_SCHEMA_VERSION);
        Path canonical = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(gameDir, id);
        assertNotNull(canonical);
        Path storage = canonical.resolve("storage");
        Files.createDirectories(storage);
        Files.write(storage.resolve("000001.sst"), "sst".getBytes(StandardCharsets.UTF_8));
        Files.write(canonical.resolve("v22-sync.bin"), "sync".getBytes(StandardCharsets.UTF_8));

        assertTrue(VoxyVelocityLifecycleBridge.wipeCanonicalVoxyStorage(gameDir, id));
        assertFalse(Files.exists(canonical), "Canonical Voxy directory and nested RocksDB files must be deleted");
    }

    @Test
    void deferredLoginDuringSlowShutdownWakesAtomicallyAndClearsOnReconfig() throws Exception {
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch resumeFired = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger resumeCount = new java.util.concurrent.atomic.AtomicInteger();
        VoxyVelocityLifecycleBridge.setDeferredLoginResumeHookForTest(() -> {
            resumeCount.incrementAndGet();
            resumeFired.countDown();
        });
        try {
            boolean fast = VoxyVelocityLifecycleBridge.runShutdownBounded(() -> {
                workerEntered.countDown();
                releaseWorker.await(15, TimeUnit.SECONDS);
            }, null, 30L);
            assertFalse(fast);
            assertTrue(workerEntered.await(2, TimeUnit.SECONDS));

            // Call onBeforeClientLogin while shutdown is still running -> must latch deferred login
            assertTimeout(java.time.Duration.ofMillis(500), () -> {
                VoxyVelocityLifecycleBridge.onBeforeClientLogin();
                assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());
            });
            assertTrue(VoxyVelocityLifecycleBridge.isLoginDeferredForTest());

            // Release slow shutdown worker -> atomic handoff MUST fire resume hook once
            releaseWorker.countDown();
            assertTrue(resumeFired.await(2, TimeUnit.SECONDS), "Deferred login resume MUST fire when shutdown finishes");
            assertEquals(1, resumeCount.get());
            assertTrue(VoxyVelocityLifecycleBridge.awaitActiveShutdownBounded(2_000L));

            // Subsequent onConfigurationStart clears deferred flag; calling onBeforeClientLogin after shutdown
            // is idle must NOT re-arm deferred login.
            VoxyVelocityLifecycleBridge.onConfigurationStart();
            assertFalse(VoxyVelocityLifecycleBridge.isLoginDeferredForTest());
            VoxyVelocityLifecycleBridge.onBeforeClientLogin();
            assertFalse(VoxyVelocityLifecycleBridge.isLoginDeferredForTest());
        } finally {
            releaseWorker.countDown();
            VoxyVelocityLifecycleBridge.awaitActiveShutdownBounded(2_000L);
            VoxyVelocityLifecycleBridge.setDeferredLoginResumeHookForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void openedVoxyDirNameFalsePositiveClearsWhenLiveVoxyInstanceIsAbsent(@TempDir Path gameDir) {
        CdnIdentity id = new CdnIdentity("cluster", "srvB", "wB", 1L, "polB", CdnIdentity.CURRENT_SCHEMA_VERSION);
        Path canonical = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(gameDir, id);
        try {
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(canonical);
            VoxyVelocityLifecycleBridge.setLiveInstanceOverrideForTest(true);
            assertTrue(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(id));

            // Simulate VoxyClientInstance failing to open (e.g. transient RocksDB LOCK) after getBasePath() ran
            VoxyVelocityLifecycleBridge.setLiveInstanceOverrideForTest(false);
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(id),
                    "Stale optimistic openedVoxyDirName MUST NOT mask null VoxyCommon.getInstance()");
            assertNull(VoxyVelocityLifecycleBridge.openedVoxyDirName(),
                    "False-positive cached dir name must be cleared to enable auto-recovery");
        } finally {
            VoxyVelocityLifecycleBridge.setLiveInstanceOverrideForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void playPhaseCanonicalIdentitySwapResetsOldFetcherSessionBeforeNewBootstrap(@TempDir Path dir) {
        CdnIdentity srvA = new CdnIdentity("cluster", "srvA", "wA", 1L, "polA", CdnIdentity.CURRENT_SCHEMA_VERSION);
        CdnIdentity srvB = new CdnIdentity("cluster", "srvB", "wB", 1L, "polB", CdnIdentity.CURRENT_SCHEMA_VERSION);
        VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(false);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
             CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve(i.localStorageDirectoryName() + ".bin"))) {
            byte[] bootA = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvA, 1L, "http://127.0.0.1:18080", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootA);
            assertTrue(fetcher.hasActiveSession());
            assertEquals(srvA, VoxyVelocityLifecycleBridge.activeIdentity());

            // Play-phase CanonicalIdentityMsg with higher generation for rotated/new identity MUST stop old session
            byte[] idMsgB = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.CanonicalIdentityMsg(srvB, 2L));
            MctgClientNetBridge.routeBridgeControl(fetcher, idMsgB);
            assertFalse(fetcher.hasActiveSession(),
                    "Old CDN fetcher session MUST be stopped when Play-phase CanonicalIdentityMsg switches identity");
            assertEquals(srvB, VoxyVelocityLifecycleBridge.activeIdentity());

            // Subsequent SyncBootstrap for srvB cleanly establishes the new session
            byte[] bootB = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvB, 2L, "http://127.0.0.1:18080", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootB);
            assertTrue(fetcher.hasActiveSession());
            assertEquals(srvB, VoxyVelocityLifecycleBridge.activeIdentity());
        } finally {
            VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    public static final class StubRenderSystemVrsa {}

    public interface StubVoxyRenderSystemAccess {
        StubRenderSystemVrsa voxy$getRenderSystem();
        void voxy$shutdownRenderer();
        void voxy$createRenderer();
        static StubRenderSystemVrsa getNullable() { return null; }
    }

    public static final class StubRenderResourceReuse {
        static final java.util.concurrent.atomic.AtomicInteger cleared = new java.util.concurrent.atomic.AtomicInteger();
        public static void clearResources() {
            cleared.incrementAndGet();
        }
    }

    @Test
    void voxyRenderSystemAccessHolderAndRenderResourceReuseResolveCleanly() throws Throwable {
        StubRenderResourceReuse.cleared.set(0);
        VoxyVelocityLifecycleBridge.ResolvedVoxyHandles h = VoxyVelocityLifecycleBridge.resolveVoxyHandlesWithCandidates(
                ModernVoxyCommon.class,
                ModernVoxyInstance.class,
                ModernVoxyClientInstance.class,
                new Class<?>[]{null, StubVoxyRenderSystemAccess.class, null},
                ModernClientSessionEvents.class,
                StubRenderResourceReuse.class);
        assertEquals(StubVoxyRenderSystemAccess.class, h.rendererHolderClass(),
                "VoxyRenderSystemAccess must be matched when IVoxyRenderSystemHolder is absent");
        assertNotNull(h.rendererShutdown());
        assertNotNull(h.rendererGet());
        assertNotNull(h.rendererCreate());
        assertNotNull(h.rendererStaticGet(), "static getNullable() on VoxyRenderSystemAccess must resolve");
        assertNotNull(h.renderResourceClear(), "RenderResourceReuse.clearResources() must resolve");
        h.renderResourceClear().invokeExact();
        assertEquals(1, StubRenderResourceReuse.cleared.get());
    }

    @Test
    void failedTimedOutShutdownPreventsAwaitAndCacheWipeFromReportingSuccess() throws Exception {
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        try {
            boolean fast = VoxyVelocityLifecycleBridge.runShutdownBounded(() -> {
                workerEntered.countDown();
                releaseWorker.await(15, TimeUnit.SECONDS);
                throw new IllegalStateException("simulated RocksDB close failure");
            }, null, 25L);
            assertFalse(fast, "Slow shutdown must time out");
            assertTrue(workerEntered.await(2, TimeUnit.SECONDS));
            assertTrue(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest());

            // Release worker so it fails while another caller is awaiting completion
            Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(30L);
                } catch (InterruptedException ignored) {
                }
                releaseWorker.countDown();
            });
            releaser.start();

            assertFalse(VoxyVelocityLifecycleBridge.awaitActiveShutdownBounded(2_000L),
                    "awaitActiveShutdownBounded MUST return false when the awaited shutdown worker threw");
            assertFalse(VoxyVelocityLifecycleBridge.isShutdownInProgressForTest(),
                    "Barrier must clear after worker exits");
            assertTrue(VoxyVelocityLifecycleBridge.isLastShutdownFailedForTest(),
                    "Failed shutdown must latch lastShutdownFailed");
            assertFalse(VoxyVelocityLifecycleBridge.shutdownVoxyForCacheWipe(500L),
                    "shutdownVoxyForCacheWipe MUST refuse wipe after a failed Voxy shutdown");
        } finally {
            releaseWorker.countDown();
            VoxyVelocityLifecycleBridge.awaitActiveShutdownBounded(2_000L);
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void atomicInstanceSnapshotRejectsStaleInstanceDuringRapidABASwitch() {
        CdnIdentity srvA = new CdnIdentity("cluster", "srvA", "wA", 1L, "polA", CdnIdentity.CURRENT_SCHEMA_VERSION);
        CdnIdentity srvB = new CdnIdentity("cluster", "srvB", "wB", 1L, "polB", CdnIdentity.CURRENT_SCHEMA_VERSION);
        Object instA = new Object();
        Object instB = new Object();
        try {
            VoxyVelocityLifecycleBridge.publishInstanceSnapshotForTest(instB, srvB.localStorageDirectoryName());
            assertTrue(VoxyVelocityLifecycleBridge.isOpenedSnapshotAlignedForTest(instB, srvB));
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedSnapshotAlignedForTest(instA, srvA),
                    "Captured instA must NEVER appear aligned when live snapshot holds instB");
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedSnapshotAlignedForTest(instB, srvA),
                    "instB opened on dirB must NEVER appear aligned with srvA");
            assertFalse(VoxyVelocityLifecycleBridge.isInstanceAlignedWith(instA, srvB),
                    "Non-matching captured instance must be rejected even when dirName matches");
            assertTrue(VoxyVelocityLifecycleBridge.isInstanceAlignedWith(instB, srvB));
        } finally {
            VoxyVelocityLifecycleBridge.publishInstanceSnapshotForTest(null, null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void sameIdentitySyncBootstrapEnforcesGenerationUpgradeDowngradeAndUrlSwap(@TempDir Path dir) {
        CdnIdentity srvA = new CdnIdentity("cluster", "srvA", "wA", 1L, "polA", CdnIdentity.CURRENT_SCHEMA_VERSION);
        CdnIdentity srvB = new CdnIdentity("cluster", "srvB", "wB", 1L, "polB", CdnIdentity.CURRENT_SCHEMA_VERSION);
        VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(false);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
             CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve(i.localStorageDirectoryName() + ".bin"))) {
            byte[] bootA3 = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvA, 3L, "http://127.0.0.1:18083", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootA3);
            assertEquals(3L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());
            assertTrue(fetcher.statusSummary().contains("18083"));

            // Downgrade on SAME identity (A, gen=1, oldUrl) MUST be rejected!
            byte[] bootA1Stale = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvA, 1L, "http://127.0.0.1:18081", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootA1Stale);
            assertEquals(3L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());
            assertTrue(fetcher.statusSummary().contains("18083"),
                    "Stale lower-generation SyncBootstrap for same identity MUST NOT replace active URL");

            // Upgrade on SAME identity (A, gen=5, same URL) MUST advance activeSwitchGeneration to 5!
            byte[] bootA5SameUrl = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvA, 5L, "http://127.0.0.1:18083", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootA5SameUrl);
            assertEquals(5L, VoxyVelocityLifecycleBridge.activeSwitchGeneration(),
                    "Higher-generation SyncBootstrap for same identity MUST advance bridge generation");

            // Now stale (B, gen=4) MUST be rejected because active generation is 5!
            byte[] bootB4Stale = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvB, 4L, "http://127.0.0.1:18084", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootB4Stale);
            assertEquals(srvA, VoxyVelocityLifecycleBridge.activeIdentity(),
                    "Stale (B,4) MUST be rejected after same-identity upgrade to (A,5)");
            assertEquals(5L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());

            // Direct fetcher downgrade check (bypassing bridge) must also reject gen=4 < active=5 AND gen=0 < active=5!
            fetcher.onSyncBootstrap(new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(
                    srvA, 4L, "http://127.0.0.1:18084", 4, true));
            assertTrue(fetcher.statusSummary().contains("18083"),
                    "CdnLodFetcher.onSyncBootstrap must independently reject stale generation downgrade");

            byte[] bootA0Stale = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvA, 0L, "http://127.0.0.1:18080", 4, false));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootA0Stale);
            assertEquals(5L, VoxyVelocityLifecycleBridge.activeSwitchGeneration(),
                    "gen=0 SyncBootstrap MUST be rejected by bridge when active generation > 0");
            assertTrue(fetcher.statusSummary().contains("18083"));

            fetcher.onSyncBootstrap(new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(
                    srvA, 0L, "http://127.0.0.1:18080", 4, false));
            assertTrue(fetcher.statusSummary().contains("18083"),
                    "CdnLodFetcher.onSyncBootstrap must also reject gen=0 downgrade when active generation > 0");

            // Higher-generation URL change on same identity (A, gen=6, newUrl) MUST be applied!
            byte[] bootA6NewUrl = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(srvA, 6L, "http://127.0.0.1:18086", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, bootA6NewUrl);
            assertEquals(6L, VoxyVelocityLifecycleBridge.activeSwitchGeneration());
            assertTrue(fetcher.statusSummary().contains("18086"));
        } finally {
            VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void playPhasePolicyRotationPreservesCdnRequiredGateDuringBootstrapGap(@TempDir Path dir) {
        CdnIdentity pol1 = new CdnIdentity("cluster", "srvA", "wA", 1L, "pol1", CdnIdentity.CURRENT_SCHEMA_VERSION);
        CdnIdentity pol2 = new CdnIdentity("cluster", "srvA", "wA", 1L, "pol2", CdnIdentity.CURRENT_SCHEMA_VERSION);
        VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(false);
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester();
             CdnLodFetcher fetcher = new CdnLodFetcher(ingester, i -> dir.resolve(i.localStorageDirectoryName() + ".bin"))) {
            byte[] boot1 = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(pol1, 1L, "http://127.0.0.1:18080", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, boot1);
            assertTrue(MctgClientNetBridge.shouldBlockLegacyTerrainRequestsForFetcher(fetcher));

            // Identity frame arrives 1 tick before new SyncBootstrap during live Anti-Xray policy rotation:
            byte[] idMsg2 = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.CanonicalIdentityMsg(pol2, 2L));
            MctgClientNetBridge.routeBridgeControl(fetcher, idMsg2);
            assertFalse(fetcher.hasActiveSession());
            assertTrue(MctgClientNetBridge.isPendingRotationCdnRequiredGateForTest());
            assertTrue(MctgClientNetBridge.shouldBlockLegacyTerrainRequestsForFetcher(fetcher),
                    "cdnRequired gate MUST remain active across the 1-tick gap between CanonicalIdentityMsg and SyncBootstrap");

            // New SyncBootstrap with cdnRequired=false + unreachable/invalid URL cleanly hands off,
            // lifting the pending gate so outage fallback can unblock legacy terrain when cdnRequired=false
            byte[] boot2 = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(pol2, 2L, "ftp://invalid-scheme", 4, false));
            MctgClientNetBridge.routeBridgeControl(fetcher, boot2);
            assertFalse(MctgClientNetBridge.isPendingRotationCdnRequiredGateForTest());
            assertFalse(MctgClientNetBridge.shouldBlockLegacyTerrainRequestsForFetcher(fetcher));

            // Re-arm pending gate via another rotation and confirm full disconnect/reconfig clears it
            byte[] boot3 = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.SyncBootstrap(pol2, 3L, "http://127.0.0.1:18080", 4, true));
            MctgClientNetBridge.routeBridgeControl(fetcher, boot3);
            byte[] idMsg4 = dev.vox.lss.common.cdn.BridgeControlWire.encode(
                    new dev.vox.lss.common.cdn.BridgeControlWire.CanonicalIdentityMsg(pol1, 4L));
            MctgClientNetBridge.routeBridgeControl(fetcher, idMsg4);
            assertTrue(MctgClientNetBridge.isPendingRotationCdnRequiredGateForTest());
            MctgClientNetBridge.onBackendTransitionStart();
            assertFalse(MctgClientNetBridge.isPendingRotationCdnRequiredGateForTest());
        } finally {
            MctgClientNetBridge.clearPendingRotationGateForTest();
            VoxyVelocityLifecycleBridge.setVoxyRuntimeUsableForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    public static class StubVoxyClientOverridesShutdown extends ModernVoxyClientInstance {
        StubVoxyClientOverridesShutdown(Path p) { super(p); }
        @Override public void shutdown() {}
    }

    @Test
    void poisonedDirectorySurvivesCreateReturnAndPendingRetirementBlocksLoginAndCreate(@TempDir Path dir) throws Throwable {
        CdnIdentity srvA = new CdnIdentity("cluster", "srvA", "wA", 1L, "polA", CdnIdentity.CURRENT_SCHEMA_VERSION);
        Path canonicalA = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, srvA);
        try {
            // 1. Failing shutdown poisons that specific canonical dir for the JVM lifetime even after createReturn
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(canonicalA);
            assertFalse(VoxyVelocityLifecycleBridge.runShutdownBounded(
                    () -> { throw new RuntimeException("simulated close failure"); }, null, 2_000L));
            assertTrue(VoxyVelocityLifecycleBridge.isCanonicalPathPoisoned(canonicalA));
            assertTrue(VoxyVelocityLifecycleBridge.isDirectoryPoisoned(srvA));

            // Subsequent createReturn must NOT un-poison the failed RocksDB directory!
            VoxyVelocityLifecycleBridge.onNativeVoxyCreateReturn();
            assertTrue(VoxyVelocityLifecycleBridge.isCanonicalPathPoisoned(canonicalA),
                    "Poisoned directory MUST survive onNativeVoxyCreateReturn for JVM lifetime");
            assertFalse(VoxyVelocityLifecycleBridge.shutdownVoxyForCacheWipe(500L),
                    "Cache wipe must remain blocked while active/unattributed directory is poisoned");

            // 2. instancePendingRetirement activates admission barrier and defers login + native createInstance
            Object staleInst = new Object();
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(staleInst);
            assertTrue(VoxyVelocityLifecycleBridge.isTransitionBarrierActive());
            assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer(),
                    "Native createInstance() MUST be cancelled/deferred while old instance is pending retirement");
            assertTrue(VoxyVelocityLifecycleBridge.isLoginDeferredForTest());

            // 3. clientOverridesShutdown detection distinguishes VoxyClientInstance overriding shutdown()
            var hNoOverride = VoxyVelocityLifecycleBridge.resolveVoxyHandlesWithCandidates(
                    ModernVoxyCommon.class, ModernVoxyInstance.class, ModernVoxyClientInstance.class,
                    new Class<?>[]{StubVoxyRenderSystemAccess.class}, null, null);
            assertFalse(hNoOverride.clientOverridesShutdown());
            var hWithOverride = VoxyVelocityLifecycleBridge.resolveVoxyHandlesWithCandidates(
                    ModernVoxyCommon.class, ModernVoxyInstance.class, StubVoxyClientOverridesShutdown.class,
                    new Class<?>[]{StubVoxyRenderSystemAccess.class}, null, null);
            assertTrue(hWithOverride.clientOverridesShutdown());
        } finally {
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(null);
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }
    @Test
    void nativeReloadTimeoutKeepsBarrierAndQueuesRetirementAfterLastDecode() throws Exception {
        CdnIdentity id = new CdnIdentity("cluster", "reload", "world", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(Path.of(id.localStorageDirectoryName()));
        CountDownLatch decodeEntered = new CountDownLatch(1);
        CountDownLatch releaseDecode = new CountDownLatch(1);
        var renderQueue = new LinkedBlockingQueue<Runnable>();
        Object oldInstance = new Object();
        Thread renderThread = Thread.currentThread();
        try (BandAwareVoxyIngester ingester = new BandAwareVoxyIngester()) {
            ingester.voxyWriteOverrideForTest = ignored -> {
                decodeEntered.countDown();
                try {
                    assertTrue(releaseDecode.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                return CdnLodFetcher.IngestOutcome.APPLIED;
            };
            var blob = V22Codec.encodeDelta(V22Codec.ColumnPayload.allAir(0, 0, -4, 19, true), 3);
            assertTrue(ingester.submitDelta(0, id, "minecraft_overworld", 0, 0,
                    blob.hash64(), blob.wireBytes(), () -> true, outcome -> {}));
            assertTrue(decodeEntered.await(2, TimeUnit.SECONDS));

            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(oldInstance);
            Runnable retire = () -> {
                assertSame(renderThread, Thread.currentThread());
                assertTrue(ingester.awaitIdle(25));
                assertTrue(VoxyVelocityLifecycleBridge.isTransitionBarrierActive());
                assertTrue(VoxyVelocityLifecycleBridge.clearRetirementIfInstanceLeft(null));
            };
            assertEquals(0, VoxyVelocityLifecycleBridge.runNativeReloadWhenReady(
                    () -> ingester.awaitIdle(5),
                    () -> ingester.runWhenIdle(() -> renderQueue.add(retire)),
                    () -> fail("Timed-out reload must leave the renderer and instance alone")));
            assertTrue(renderQueue.isEmpty());
            assertTrue(VoxyVelocityLifecycleBridge.hasPendingInstanceShutdown());
            assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());

            releaseDecode.countDown();
            Runnable idleContinuation = renderQueue.poll(2, TimeUnit.SECONDS);
            assertNotNull(idleContinuation);
            assertTrue(VoxyVelocityLifecycleBridge.isTransitionBarrierActive());
            idleContinuation.run();
            assertFalse(VoxyVelocityLifecycleBridge.hasPendingInstanceShutdown());
        } finally {
            releaseDecode.countDown();
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void nativeShutdownExceptionReopensFreshCacheAndKeepsOldLockUntouched(@TempDir Path dir) throws Exception {
        CdnIdentity identity = new CdnIdentity("cluster", "no-return", "world", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        Path canonical = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, identity);
        Path lock = Files.createDirectories(canonical.resolve("storage")).resolve("LOCK");
        Files.createFile(lock);
        try {
            assertTrue(VoxyVelocityLifecycleBridge.canWipeWithoutVoxyBindings(false));
            assertFalse(VoxyVelocityLifecycleBridge.canWipeWithoutVoxyBindings(true));
            assertTrue(VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(identity, 1L));
            VoxyVelocityLifecycleBridge.startNativeShutdown(new Object(), identity.localStorageDirectoryName());
            assertTrue(VoxyVelocityLifecycleBridge.isTransitionBarrierActive());

            assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());
            assertFalse(VoxyVelocityLifecycleBridge.isCanonicalPathPoisoned(canonical));
            VoxyVelocityLifecycleBridge.onNativeVoxyShutdownFailed();
            assertFalse(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());
            Path replacement = VoxyVelocityLifecycleBridge.cachePath(dir, identity);
            assertNotEquals(canonical, replacement);
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(canonical);
            assertFalse(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(identity));
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(replacement);
            assertTrue(VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(identity));
            assertTrue(VoxyVelocityLifecycleBridge.isCanonicalPathPoisoned(canonical));
            assertTrue(VoxyVelocityLifecycleBridge.shutdownVoxyForCacheWipe(50));
            assertTrue(VoxyVelocityLifecycleBridge.wipeCanonicalVoxyStorage(dir, identity));
            assertFalse(MctgClientNetBridge.createResetBridge().canWipeVoxyStorage(canonical));
            assertTrue(Files.exists(lock));
        } finally {
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void cleanupExceptionAfterStorageClosesAllowsLaterWipe(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("mctg_closed");
        try {
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(path);
            assertFalse(VoxyVelocityLifecycleBridge.runShutdownBounded(() -> {}, () -> {
                throw new IllegalStateException("session flag write failed");
            }, 2_000L));
            assertFalse(VoxyVelocityLifecycleBridge.isCanonicalPathPoisoned(path));
            assertTrue(VoxyVelocityLifecycleBridge.canWipeVoxyStorage(path));
        } finally {
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
        }
    }

    @Test
    void normalShutdownAllowsWipeWithoutWorldOpenOrFreeHooks(@TempDir Path dir) throws Exception {
        CdnIdentity id = new CdnIdentity("cluster", "close", "world", 1L, "policy", CdnIdentity.CURRENT_SCHEMA_VERSION);
        Path canonical = VoxyVelocityLifecycleBridge.computeCanonicalVoxyPath(dir, id);
        Files.createDirectories(canonical.resolve("storage"));
        try (var input = getClass().getResourceAsStream("/lss.neoforge.mixins.json")) {
            assertNotNull(input);
            String mixins = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(mixins.contains("VoxyWorldOpeningMixin"), "A throwing createWorld must leave no opening marker");
            assertFalse(mixins.contains("VoxyWorldStorageMixin"));
            VoxyVelocityLifecycleBridge.startNativeShutdown(new Object(), id.localStorageDirectoryName());
            assertFalse(VoxyVelocityLifecycleBridge.canWipeVoxyStorage(canonical));
            VoxyVelocityLifecycleBridge.onNativeVoxyShutdownComplete();
            assertFalse(VoxyVelocityLifecycleBridge.isCanonicalPathPoisoned(canonical));
            assertTrue(VoxyVelocityLifecycleBridge.wipeCanonicalVoxyStorage(dir, id));
            assertFalse(Files.exists(canonical));
        } finally {
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
        }
    }

    @Test
    void loginPathHooksContainFailuresAndAcceptPoisonedReturnPath(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("mctg_quarantined");
        var redirect = VoxyStoragePathMixin.class.getDeclaredMethod(
                "vssmctg$canonicalStorageBasePath", CallbackInfoReturnable.class);
        var record = VoxyStoragePathMixin.class.getDeclaredMethod(
                "vssmctg$recordResolvedVoxyBasePath", CallbackInfoReturnable.class);
        redirect.setAccessible(true);
        record.setAccessible(true);
        try {
            VoxyVelocityLifecycleBridge.poisonStorage(path.getFileName().toString());
            var result = new CallbackInfoReturnable<>("getBasePath", true, path);
            redirect.invoke(null, result);
            record.invoke(null, result);
            assertEquals(path, result.getReturnValue());
            var broken = new CallbackInfoReturnable<Path>("getBasePath", false) {
                @Override public Path getReturnValue() { throw new IllegalStateException("path unavailable"); }
            };
            assertDoesNotThrow(() -> { record.invoke(null, broken); });
        } finally {
            VoxyVelocityLifecycleBridge.clearLastShutdownFailedForTest();
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void failedDetachRetainsRetirementAndDefersNativeSessionStartUntilTheOldInstanceLeaves() {
        Object old = new Object();
        VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(old);
        try {
            assertFalse(VoxyVelocityLifecycleBridge.clearRetirementIfInstanceLeft(old));
            assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());
            assertTrue(VoxyVelocityLifecycleBridge.hasPendingInstanceShutdown());
            assertTrue(VoxyVelocityLifecycleBridge.clearRetirementIfInstanceLeft(new Object()));
            assertFalse(VoxyVelocityLifecycleBridge.isTransitionBarrierActive());
        } finally {
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

    @Test
    void overrideIncludingAnInheritedRuntimeOverrideRequiresRenderThreadEvenWithCacheClearHook() throws Throwable {
        var holders = new Class<?>[]{StubVoxyRenderSystemAccess.class};
        var base = VoxyVelocityLifecycleBridge.resolveVoxyHandlesWithCandidates(
                ModernVoxyCommon.class, ModernVoxyInstance.class, ModernVoxyClientInstance.class,
                holders, null, StubRenderResourceReuse.class);
        var override = VoxyVelocityLifecycleBridge.resolveVoxyHandlesWithCandidates(
                ModernVoxyCommon.class, ModernVoxyInstance.class, StubVoxyClientOverridesShutdown.class,
                holders, null, StubRenderResourceReuse.class);
        assertNotNull(override.renderResourceClear());
        var withOverride = new StubVoxyClientOverridesShutdown(Path.of("overrides"));
        assertTrue(VoxyVelocityLifecycleBridge.canShutdownOffRenderThread(
                base, new ModernVoxyClientInstance(Path.of("base")), ModernVoxyInstance.class));
        assertFalse(VoxyVelocityLifecycleBridge.canShutdownOffRenderThread(
                override, withOverride, ModernVoxyInstance.class));
        assertFalse(VoxyVelocityLifecycleBridge.canShutdownOffRenderThread(
                base, withOverride, ModernVoxyInstance.class));
    }

    @Test
    void alignedRendererSurvivesRepeatedEnsureCalls() throws Throwable {
        var handles = VoxyVelocityLifecycleBridge.resolveVoxyHandles(ModernVoxyCommon.class,
                ModernVoxyInstance.class, ModernVoxyClientInstance.class, ModernRenderHolder.class, null);
        var holder = new ModernRenderHolderImpl();
        Runnable unexpectedReload = () -> fail("An accessible holder does not need allChanged()");
        handles.ensureRenderer(holder, null, unexpectedReload);
        assertEquals(0, holder.createCalls);
        holder.renderer = null;
        handles.ensureRenderer(holder, null, unexpectedReload);
        handles.ensureRenderer(holder, null, unexpectedReload);
        assertEquals(1, holder.createCalls);
    }

    public static class DetachingVoxyCommon extends ModernVoxyCommon {
        public static void shutdownInstance() {
            var retiring = instance;
            instance = null;
            retiring.shutdown();
        }
    }

    @Test
    void clientOverrideDispatchesOnlyItsSuperCallAndReleasesGlOnCaller() throws Throwable {
        var render = Thread.currentThread();
        var storageThread = new java.util.concurrent.CompletableFuture<Thread>();
        var releaseStorage = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var nestedHandoff = new java.util.concurrent.CompletableFuture<Boolean>();
        var glThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var live = new StubVoxyClientOverridesShutdown(Path.of("mctg_async")) {
            @Override public void shutdown() {
                assertTrue(VoxyVelocityLifecycleBridge.tryCloseDetachedStorage(this, () -> {
                    storageThread.complete(Thread.currentThread());
                    try {
                        nestedHandoff.complete(VoxyVelocityLifecycleBridge.tryCloseInheritedStorage(
                                this, () -> {}));
                        releaseStorage.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                }));
                glThread.set(Thread.currentThread());
            }
        };
        var handles = VoxyVelocityLifecycleBridge.resolveVoxyHandles(DetachingVoxyCommon.class,
                ModernVoxyInstance.class, StubVoxyClientOverridesShutdown.class, null, null);
        assertTrue(handles.clientOverridesShutdown());
        long closes = VoxyVelocityLifecycleBridge.detachedCloses();
        ModernVoxyCommon.instance = live;
        try {
            new VoxyVelocityLifecycleBridge.DetachedClose(handles, live, "mctg_async", null, false)
                    .run(handles::shutdownAndVerifyInstanceLeft);
            var worker = storageThread.get(2, TimeUnit.SECONDS);
            assertNotSame(render, worker);
            assertEquals("vss-mctg-voxy-cache-close", worker.getName());
            assertTrue(worker.isDaemon());
            assertSame(render, glThread.get());
            assertFalse(nestedHandoff.get(2, TimeUnit.SECONDS));
            assertEquals(1, finished.getCount());
            assertEquals(closes + 1, VoxyVelocityLifecycleBridge.detachedCloses());
            assertNull(handles.liveInstance());
        } finally {
            ModernVoxyCommon.instance = null;
            releaseStorage.countDown();
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS));
    }

    @Test
    void unmatchedOverrideKeepsInheritedCloseOnRenderThread() throws Throwable {
        var render = Thread.currentThread();
        var live = new StubVoxyClientOverridesShutdown(Path.of("mctg_unmatched")) {
            @Override public void shutdown() {
                assertFalse(VoxyVelocityLifecycleBridge.tryCloseInheritedStorage(this,
                        () -> fail("An unmatched override must complete synchronously")));
                assertSame(render, Thread.currentThread());
            }
        };
        var handles = VoxyVelocityLifecycleBridge.resolveVoxyHandles(
                DetachingVoxyCommon.class, ModernVoxyInstance.class, StubVoxyClientOverridesShutdown.class, null, null);
        ModernVoxyCommon.instance = live;
        try {
            new VoxyVelocityLifecycleBridge.DetachedClose(handles, live, "mctg_unmatched", null, false)
                    .run(handles::shutdownAndVerifyInstanceLeft);
            assertNull(handles.liveInstance());
        } finally {
            ModernVoxyCommon.instance = null;
        }
    }

    public static class ImportingVoxyCommon extends ModernVoxyCommon {
        public static void shutdownInstance() {
            instance.shutdown();
            instance = null;
        }
    }

    @Test
    void storageStaysOnCallerIfVendorStillOwnsTheSingleton() throws Throwable {
        var live = new StubVoxyClientOverridesShutdown(Path.of("mctg_attached")) {
            @Override public void shutdown() {
                assertFalse(VoxyVelocityLifecycleBridge.tryCloseDetachedStorage(this, () -> {}));
            }
        };
        var handles = VoxyVelocityLifecycleBridge.resolveVoxyHandles(ImportingVoxyCommon.class,
                ModernVoxyInstance.class, StubVoxyClientOverridesShutdown.class, null, null);
        ModernVoxyCommon.instance = live;
        long closes = VoxyVelocityLifecycleBridge.detachedCloses();
        try {
            new VoxyVelocityLifecycleBridge.DetachedClose(handles, live, "mctg_attached", null, false)
                    .run(handles::shutdownAndVerifyInstanceLeft);
            assertNull(handles.liveInstance());
            assertEquals(closes, VoxyVelocityLifecycleBridge.detachedCloses());
        } finally {
            ModernVoxyCommon.instance = null;
        }
    }

    public static class StuckVoxyCommon extends ImportingVoxyCommon {
        public static void shutdownInstance() {}
    }

    @Test
    void publicGetterCanRetireAnImportAndDetectAnInstanceThatStayedLive() throws Throwable {
        var importing = VoxyVelocityLifecycleBridge.resolveVoxyHandles(ImportingVoxyCommon.class,
                ModernVoxyInstance.class, ModernVoxyClientInstance.class, null, null);
        var stuck = VoxyVelocityLifecycleBridge.resolveVoxyHandles(StuckVoxyCommon.class,
                ModernVoxyInstance.class, ModernVoxyClientInstance.class, null, null);
        var live = new ModernVoxyInstance() {
            int importerRefs = 1;
            @Override public void shutdown() { importerRefs--; }
        };
        ModernVoxyCommon.instance = live;
        VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(live);
        try {
            assertNull(importing.rawInstanceGetter());
            assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());
            assertSame(live, importing.liveInstance());
            assertThrows(IllegalStateException.class, stuck::shutdownAndVerifyInstanceLeft);
            assertTrue(VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer());
            importing.shutdownAndVerifyInstanceLeft();
            assertEquals(0, live.importerRefs);
            assertNull(importing.liveInstance());
            assertTrue(VoxyVelocityLifecycleBridge.clearRetirementIfInstanceLeft(importing.liveInstance()));
        } finally {
            ModernVoxyCommon.instance = null;
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(null);
        }
    }

    @Test
    void cachedDirectoryAlignmentStillChecksCapturedInstanceAndRetirement() {
        Object before = new Object();
        Object after = new Object();
        String expected = "mctg_cached";
        try {
            VoxyVelocityLifecycleBridge.publishInstanceSnapshotForTest(before, expected);
            assertTrue(VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(before, expected));
            assertFalse(VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(before, "mctg_other"));
            VoxyVelocityLifecycleBridge.publishInstanceSnapshotForTest(after, expected);
            assertFalse(VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(before, expected));
            assertTrue(VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(after, expected));
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(after);
            assertFalse(VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(after, expected));
        } finally {
            VoxyVelocityLifecycleBridge.setInstancePendingRetirementForTest(null);
            VoxyVelocityLifecycleBridge.onDisconnect();
        }
    }

}
