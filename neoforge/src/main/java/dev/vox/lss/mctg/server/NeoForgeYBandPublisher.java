package dev.vox.lss.mctg.server;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.CpuAffinityBinder;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.compat.AntiXrayCompat;
import dev.vox.lss.networking.server.IdentityTables;
import dev.vox.lss.networking.server.XrayMaskFilter;
import dev.vox.lss.networking.server.XrayMaskManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * NeoForge server-side v22 full-height column publisher feeding {@link V22PublishPipeline} and
 * {@link V22RegionStore}.
 *
 * <ul>
 *   <li>Extracts live chunks with Create copycat projection and fail-closed Anti-Xray masking;</li>
 *   <li>Packs and Zstd-compresses full-height {@code .v22c} Deltas off-thread (0 sections = all-air);</li>
 *   <li>Delegates two-beat 15s publication &amp; 64-delta Base compaction to {@link V22PublishPipeline}.</li>
 * </ul>
 */
public final class NeoForgeYBandPublisher implements AutoCloseable {
    record DetachedSection(
            int sectionY,
            BlockState[] blocks,     // 4096 states, or null if all-air
            String[] biomes,         // 64 biome keys
            byte[] blockLight,
            byte[] skyLight
    ) {}

    record RawSectionCopy(
            int sectionY,
            PalettedContainer<BlockState> statesCopy, // null if all-air
            PalettedContainerRO<Holder<Biome>> biomesCopy,
            Map<BlockPos, BlockState> copycatOverrides,
            byte[] blockLight,
            byte[] skyLight
    ) {}

    record RawColumnCapture(
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<RawSectionCopy> rawSections,
            Registry<Biome> biomeRegistry
    ) {}

    @FunctionalInterface
    interface PolicyCaptureScheduler {
        boolean captureAndSchedule(
                MctgSubServerConfig.PublishedPolicySnapshot snap,
                XrayMaskManager.MaskEntry mask);
    }

    private static final int PACK_LOCK_STRIPES = 64;
    private static final int DEFAULT_PACK_QUEUE_CAPACITY = 4096;
    private static final int MAX_REJECTED_UNLOAD_RESEED = 16_384;

    private final MctgServerConfig config;
    private final V22RegionStore store;
    private final V22PublishPipeline pipeline;
    private final SubServerTunnelService tunnel;
    private final Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy;
    private final Map<String, ServerLevel> levelsByDimKey = new ConcurrentHashMap<>();
    private final Set<V22PublishPipeline.ColumnKey> pendingDirtyLive = ConcurrentHashMap.newKeySet();
    private final Set<V22PublishPipeline.ColumnKey> mutatedLiveChunks = ConcurrentHashMap.newKeySet();
    private final Set<V22PublishPipeline.ColumnKey> rejectedUnloadReseedChunks = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<V22PublishPipeline.ColumnKey, Long> latestDetachedSeq = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<V22PublishPipeline.ColumnKey, Integer> pendingDetachedCounts = new ConcurrentHashMap<>();
    private final AtomicLong captureSeqGen = new AtomicLong(0L);
    private final Object[] packLocks = new Object[PACK_LOCK_STRIPES];
    private final Object[] directCommitLocks = new Object[PACK_LOCK_STRIPES];
    private final ThreadPoolExecutor packExecutor;
    private volatile boolean acceptingNewTasks = true;
    private volatile boolean closed;
    volatile boolean forceOverflowDirectWriteForTest;
    volatile Consumer<V22PublishPipeline.ColumnKey> beforePackSubmitHookForTest;
    volatile Consumer<V22PublishPipeline.ColumnKey> beforeOverflowDirectWriteHookForTest;

    public NeoForgeYBandPublisher(
            MctgServerConfig config,
            V22RegionStore store,
            V22PublishPipeline pipeline,
            SubServerTunnelService tunnel,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy) {
        this(config, store, pipeline, tunnel, publishedPolicy, DEFAULT_PACK_QUEUE_CAPACITY);
    }

    NeoForgeYBandPublisher(
            MctgServerConfig config,
            V22RegionStore store,
            V22PublishPipeline pipeline,
            SubServerTunnelService tunnel,
            Supplier<MctgSubServerConfig.PublishedPolicySnapshot> publishedPolicy,
            int packQueueCapacity) {
        this.config = config;
        this.store = store;
        this.pipeline = pipeline;
        this.tunnel = tunnel;
        this.publishedPolicy = publishedPolicy;
        for (int i = 0; i < PACK_LOCK_STRIPES; i++) {
            this.packLocks[i] = new Object();
            this.directCommitLocks[i] = new Object();
        }

        int threads = Math.clamp(config.lodGenerateThreads, 1, 32);
        int queueCap = Math.max(1, packQueueCapacity);
        var tf = CpuAffinityBinder.newPinnedThreadFactory(
                "vss-mctg-v22-pack", config.lodGenerateCpuCores, Thread.NORM_PRIORITY - 1, true, null);
        this.packExecutor = new ThreadPoolExecutor(
                threads, threads, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(queueCap), tf);
    }

    public V22PublishPipeline pipeline() {
        return pipeline;
    }

    public boolean isStorageWriteHalted() {
        return pipeline.isStorageWriteHalted();
    }

    public boolean resumePublishing() {
        return pipeline.resumePublishing();
    }

    public void setStorageErrorListener(Consumer<String> listener) {
        pipeline.setStorageErrorListener(listener);
    }

    /** Seeds a newly loaded chunk only if it is not yet published (or if it already has unsaved modifications). */
    public void markLoaded(ServerLevel level, int cx, int cz) {
        if (closed || isStorageWriteHalted() || level == null || !config.enabled) return;
        String dimKey = encodeDimKey(level);
        if (dimKey == null) return;
        levelsByDimKey.put(dimKey, level);
        markLoadedDim(dimKey, cx, cz);
    }

    void markLoadedDim(String dimKey, int cx, int cz) {
        if (closed || isStorageWriteHalted() || dimKey == null || !config.enabled) return;
        V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        if (rejectedUnloadReseedChunks.contains(key) || !isColumnPublished(dimKey, cx, cz)) {
            synchronized (packLockFor(key)) {
                boolean recoverRejectedUnload = rejectedUnloadReseedChunks.contains(key);
                if (recoverRejectedUnload || !isColumnPublished(dimKey, cx, cz)) {
                    if (pendingDetachedCounts.containsKey(key)) {
                        latestDetachedSeq.put(key, captureSeqGen.incrementAndGet());
                    }
                    pendingDirtyLive.add(key);
                    if (recoverRejectedUnload) {
                        mutatedLiveChunks.add(key);
                    }
                    pipeline.markDirty(dimKey, cx, cz);
                }
            }
        }
    }

    public void markDirty(ServerLevel level, int cx, int cz) {
        if (closed || isStorageWriteHalted() || level == null || !config.enabled) return;
        String dimKey = encodeDimKey(level);
        if (dimKey == null) return;
        levelsByDimKey.put(dimKey, level);
        markDirtyDim(dimKey, cx, cz);
    }

    void markDirtyDim(String dimKey, int cx, int cz) {
        if (closed || isStorageWriteHalted() || dimKey == null || !config.enabled) return;
        V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        synchronized (packLockFor(key)) {
            if (pendingDetachedCounts.containsKey(key)) {
                latestDetachedSeq.put(key, captureSeqGen.incrementAndGet());
            }
            pendingDirtyLive.add(key);
            mutatedLiveChunks.add(key);
            pipeline.markDirty(dimKey, cx, cz);
        }
    }

    /**
     * Synchronously detaches an immutable section snapshot on the server main thread right before
     * chunk unload (when the chunk has pending dirty modifications) and hands palette packing +
     * Zstd compression to background workers — never running Zstd or disk I/O on the main thread.
     */
    public boolean captureBeforeUnload(ServerLevel level, LevelChunk chunk) {
        if (!acceptingNewTasks || closed || isStorageWriteHalted() || level == null || chunk == null || !config.enabled) {
            return false;
        }
        String dimKey = encodeDimKey(level);
        if (dimKey == null) return false;
        ChunkPos pos = chunk.getPos();
        V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(dimKey, pos.x, pos.z);
        boolean wasMutated = mutatedLiveChunks.remove(key);
        boolean wasPendingSeed = pendingDirtyLive.remove(key);
        boolean hadRejectedUnload = rejectedUnloadReseedChunks.contains(key);
        if (!wasMutated && !hadRejectedUnload
                && !(wasPendingSeed && !isColumnPublished(dimKey, pos.x, pos.z))) {
            return false;
        }
        String dimension = level.dimension().location().toString();
        try {
            boolean[] scheduled = {false};
            captureWithPublishedPolicy(dimension, XrayMaskManager.terminalEntryForActive(level), (snap, mask) -> {
                scheduled[0] = detachAndSchedule(level, key, chunk, snap, mask, false);
            });
            if (!scheduled[0] && !closed && !isStorageWriteHalted()) {
                synchronized (packLockFor(key)) {
                    rememberRejectedUnloadForReseedLocked(key);
                }
            }
            return scheduled[0];
        } catch (RejectedExecutionException saturated) {
            synchronized (packLockFor(key)) {
                rememberRejectedUnloadForReseedLocked(key);
            }
            LSSLogger.warn("vss-mctg: unload pack queue full at c(" + pos.x + "," + pos.z + "); marked for reseed on next load");
            return false;
        } catch (RuntimeException invalidCapture) {
            LSSLogger.warn("vss-mctg: skipping unload v22 column capture: " + invalidCapture.getMessage());
            return false;
        }
    }

    private boolean isColumnPublished(String dimKey, int cx, int cz) {
        return store.hasPublishedColumn(dimKey, cx, cz);
    }

    private void dropDirtyFlagsAndRelease(V22PublishPipeline.ColumnKey key) {
        pendingDirtyLive.remove(key);
        mutatedLiveChunks.remove(key);
        pipeline.releaseUnscheduled(key, false);
    }

    public void onServerTick(MinecraftServer server) {
        if (isStorageWriteHalted()) return;
        if (server != null) {
            for (ServerLevel lvl : server.getAllLevels()) {
                String dk = encodeDimKey(lvl);
                if (dk != null) levelsByDimKey.put(dk, lvl);
            }
        }
        List<V22PublishPipeline.ColumnKey> batch = pipeline.pollDirtyBatch(
                config.dirtyPublishBudgetPerTick,
                key -> {
                    ServerLevel level = levelsByDimKey.get(key.dimKey());
                    return level != null && XrayMaskManager.isTerminalForActive(level);
                });
        if (batch.isEmpty()) return;

        for (int i = 0; i < batch.size(); i++) {
            V22PublishPipeline.ColumnKey key = batch.get(i);
            ServerLevel level = levelsByDimKey.get(key.dimKey());
            LevelChunk chunk = level == null ? null : level.getChunkSource().getChunkNow(key.chunkX(), key.chunkZ());
            if (chunk == null) {
                dropDirtyFlagsAndRelease(key);
                continue;
            }
            if (!captureAndSchedule(level, key, chunk)) {
                pipeline.releaseUnscheduled(key, true);
                for (int j = i + 1; j < batch.size(); j++) {
                    pipeline.releaseUnscheduled(batch.get(j), true);
                }
                break;
            }
        }
    }

    private boolean captureAndSchedule(ServerLevel level, V22PublishPipeline.ColumnKey key, LevelChunk chunk) {
        String dimension = level.dimension().location().toString();
        return captureAndSchedulePolled(
                dimension,
                XrayMaskManager.terminalEntryForActive(level),
                key,
                (snap, mask) -> detachAndSchedule(level, key, chunk, snap, mask, true));
    }

    boolean captureAndSchedulePolled(
            String dimension,
            Optional<XrayMaskManager.MaskEntry> terminal,
            V22PublishPipeline.ColumnKey key,
            PolicyCaptureScheduler scheduler) {
        boolean[] cleared = {false, false};
        try {
            boolean[] scheduled = {false};
            if (!captureWithPublishedPolicy(dimension, terminal, (snap, mask) -> {
                cleared[0] = pendingDirtyLive.remove(key);
                cleared[1] = mutatedLiveChunks.remove(key);
                scheduled[0] = scheduler.captureAndSchedule(snap, mask);
            })) {
                pipeline.releaseUnscheduled(key, true);
                return true;
            }
            if (!scheduled[0]) {
                if (cleared[0]) pendingDirtyLive.add(key);
                if (cleared[1]) mutatedLiveChunks.add(key);
            }
            return scheduled[0];
        } catch (RejectedExecutionException saturated) {
            pendingDirtyLive.add(key);
            if (cleared[1]) {
                mutatedLiveChunks.add(key);
            }
            return false;
        } catch (RuntimeException invalidCapture) {
            dropDirtyFlagsAndRelease(key);
            LSSLogger.warn("vss-mctg: skipping v22 column capture: " + invalidCapture.getMessage());
            return true;
        }
    }

    boolean captureWithPublishedPolicy(
            String dimension,
            Optional<XrayMaskManager.MaskEntry> terminal,
            BiConsumer<MctgSubServerConfig.PublishedPolicySnapshot, XrayMaskManager.MaskEntry> capture) {
        var snap = publishedPolicy.get();
        if (snap == null || terminal == null) return false;
        if (tunnel != null) {
            var namespace = tunnel.publicationNamespace();
            if (namespace == null || snap.catalogEpoch() != namespace.epoch()
                    || !snap.identity().equals(namespace.identity())) {
                return false;
            }
        } else if (snap.catalogEpoch() != store.currentEpoch()) {
            return false;
        }
        var mask = terminal.orElse(null);
        if (!MctgNeoServer.maskFingerprint(mask).equals(snap.xrayFingerprintsByDimension().get(dimension))) {
            return false;
        }
        capture.accept(snap, mask);
        return true;
    }

    /**
     * Captures ONLY O(1) {@link PalettedContainer#copy()} containers, cloned light byte arrays,
     * and Copycat block-entity overrides on the server main thread — deferring ALL Anti-Xray
     * masking ({@link XrayMaskFilter#mask}) and 4096-block state unpacking to {@link #packExecutor}.
     */
    static RawColumnCapture captureRawColumnSnapshot(
            ServerLevel level,
            LevelChunk chunk,
            boolean enableCopycats) {
        ChunkPos pos = chunk.getPos();
        int rawMinSy = level.getMinSection();
        boolean hasSky = level.dimensionType().hasSkyLight();
        LevelChunkSection[] sections = chunk.getSections();
        int rawMaxSy = rawMinSy + Math.max(0, sections.length - 1);
        int clampedMinSy = Math.max(V22Codec.VOXY_MIN_SAFE_SECTION_Y, Math.min(V22Codec.VOXY_MAX_SAFE_SECTION_Y, rawMinSy));
        int clampedMaxSy = Math.max(V22Codec.VOXY_MIN_SAFE_SECTION_Y, Math.min(V22Codec.VOXY_MAX_SAFE_SECTION_Y, rawMaxSy));

        var lightEngine = level.getLightEngine();
        var blockLightL = lightEngine.getLayerListener(LightLayer.BLOCK);
        var skyLightL = lightEngine.getLayerListener(LightLayer.SKY);
        var biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);

        Map<BlockPos, BlockState> copycats = enableCopycats
                ? CreateCopycatResolver.extractCopycatOverrides(chunk) : Map.of();
        Map<Integer, Map<BlockPos, BlockState>> copycatsBySy = groupBySectionY(copycats);

        List<RawSectionCopy> rawSections = new ArrayList<>(sections.length);
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null) continue;
            int sy = rawMinSy + i;
            if (sy < clampedMinSy || sy > clampedMaxSy) continue;
            SectionPos sp = SectionPos.of(pos.x, sy, pos.z);
            DataLayer bl = blockLightL.getDataLayerData(sp);
            DataLayer sl = hasSky ? skyLightL.getDataLayerData(sp) : null;
            byte[] blCopy = (bl != null && !bl.isEmpty()) ? bl.getData().clone() : null;
            byte[] slCopy = (sl != null && !sl.isEmpty()) ? sl.getData().clone() : null;

            boolean nonAir = !sec.hasOnlyAir();
            Map<BlockPos, BlockState> secCopycats = copycatsBySy.get(sy);
            boolean hasCopycats = secCopycats != null && !secCopycats.isEmpty();
            if (!nonAir && !hasCopycats && blCopy == null && slCopy == null) {
                continue;
            }
            PalettedContainer<BlockState> statesCopy = (nonAir || hasCopycats) ? sec.getStates().copy() : null;
            PalettedContainerRO<Holder<Biome>> biomesCopy = copyBiomes(sec.getBiomes());
            rawSections.add(new RawSectionCopy(sy, statesCopy, biomesCopy, secCopycats, blCopy, slCopy));
        }
        return new RawColumnCapture(pos.x, pos.z, clampedMinSy, clampedMaxSy, hasSky, rawSections, biomeRegistry);
    }

    static List<DetachedSection> expandRawSectionsOffThread(
            RawColumnCapture raw,
            XrayMaskManager.MaskEntry xrayMask) {
        if (raw == null || raw.rawSections().isEmpty()) {
            return List.of();
        }
        List<DetachedSection> detached = new ArrayList<>(raw.rawSections().size());
        BiomeIdentityCursor biomeCursor = new BiomeIdentityCursor();
        for (RawSectionCopy sec : raw.rawSections()) {
            BlockState[] states = null;
            if (sec.statesCopy() != null) {
                PalettedContainer<BlockState> stateCopy = sec.statesCopy();
                Map<BlockPos, BlockState> secCopycats = sec.copycatOverrides();
                if (secCopycats != null && !secCopycats.isEmpty()) {
                    for (var e : secCopycats.entrySet()) {
                        BlockPos bp = e.getKey();
                        stateCopy.set(bp.getX() & 15, bp.getY() & 15, bp.getZ() & 15, e.getValue());
                    }
                }
                LevelChunkSection workingSec = dev.vox.lss.platform.SectionConstruction.fromContainers(
                        stateCopy, sec.biomesCopy(), raw.biomeRegistry());
                if (!workingSec.hasOnlyAir()) {
                    if (xrayMask != null) {
                        LevelChunkSection baseSec = workingSec;
                        workingSec = AntiXrayCompat.callSerializing(() -> XrayMaskFilter.mask(
                                baseSec, sec.sectionY(), xrayMask.mask(), xrayMask.kind(), raw.biomeRegistry()));
                        if (workingSec == null) {
                            throw new IllegalStateException("Anti-Xray masking returned null section");
                        }
                    }
                    states = new BlockState[4096];
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                states[(y << 8) | (z << 4) | x] = workingSec.getBlockState(x, y, z);
                            }
                        }
                    }
                }
            }
            if (states == null && sec.blockLight() == null && sec.skyLight() == null) {
                continue;
            }
            String[] biomes = biomeCursor.extractSectionBiomes(sec.biomesCopy());
            detached.add(new DetachedSection(sec.sectionY(), states, biomes, sec.blockLight(), sec.skyLight()));
        }
        return detached;
    }

    private boolean detachAndSchedule(
            ServerLevel level,
            V22PublishPipeline.ColumnKey key,
            LevelChunk chunk,
            MctgSubServerConfig.PublishedPolicySnapshot snap,
            XrayMaskManager.MaskEntry xrayMask,
            boolean wasPolledFromDirtyQueue) {
        RawColumnCapture raw = captureRawColumnSnapshot(level, chunk, config.enableCreateCopycatProjection);
        return scheduleLazyDetachedPayload(
                snap.catalogEpoch(),
                key,
                raw.minSy(),
                raw.maxSy(),
                raw.hasSky(),
                () -> expandRawSectionsOffThread(raw, xrayMask),
                wasPolledFromDirtyQueue);
    }

    boolean submitDetachedUnloadSnapshotForTest(
            long capturedEpoch,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached) {
        V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        return scheduleDetachedPayload(capturedEpoch, key, minSy, maxSy, hasSky, detached, false);
    }

    boolean scheduleDetachedPolledForTest(
            long capturedEpoch,
            V22PublishPipeline.ColumnKey key,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached) {
        return scheduleDetachedPayload(capturedEpoch, key, minSy, maxSy, hasSky, detached, true);
    }

    int trackedDetachedSeqCountForTest() {
        return latestDetachedSeq.size();
    }

    int pendingDetachedTaskCountForTest() {
        return pendingDetachedCounts.size();
    }

    boolean isMutatedLiveForTest(V22PublishPipeline.ColumnKey key) {
        return mutatedLiveChunks.contains(key);
    }

    boolean isPendingDirtyLiveForTest(V22PublishPipeline.ColumnKey key) {
        return pendingDirtyLive.contains(key);
    }

    boolean isRejectedUnloadReseedPendingForTest(V22PublishPipeline.ColumnKey key) {
        return rejectedUnloadReseedChunks.contains(key);
    }

    private void rememberRejectedUnloadForReseedLocked(V22PublishPipeline.ColumnKey key) {
        if (rejectedUnloadReseedChunks.size() >= MAX_REJECTED_UNLOAD_RESEED
                && !rejectedUnloadReseedChunks.contains(key)) {
            var it = rejectedUnloadReseedChunks.iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        rejectedUnloadReseedChunks.add(key);
    }

    boolean scheduleLazyDetachedPayload(
            long capturedEpoch,
            V22PublishPipeline.ColumnKey key,
            int minSy,
            int maxSy,
            boolean hasSky,
            Supplier<List<DetachedSection>> detachedSupplier,
            boolean wasPolledFromDirtyQueue) {
        if (!acceptingNewTasks || closed || isStorageWriteHalted()) {
            return false;
        }
        final long seq = captureSeqGen.incrementAndGet();
        synchronized (packLockFor(key)) {
            try {
                packExecutor.execute(() -> runDetachedPackTask(
                        capturedEpoch, key, seq, minSy, maxSy, hasSky, detachedSupplier, wasPolledFromDirtyQueue));
            } catch (RejectedExecutionException rejected) {
                if (!wasPolledFromDirtyQueue) {
                    rememberRejectedUnloadForReseedLocked(key);
                }
                throw rejected;
            }
            // Only supersede older queued snapshots AFTER packExecutor accepted this task!
            latestDetachedSeq.merge(key, seq, Math::max);
            pendingDetachedCounts.merge(key, 1, Integer::sum);
            rejectedUnloadReseedChunks.remove(key);
        }
        return true;
    }

    private boolean scheduleDetachedPayload(
            long capturedEpoch,
            V22PublishPipeline.ColumnKey key,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached,
            boolean wasPolledFromDirtyQueue) {
        return scheduleLazyDetachedPayload(
                capturedEpoch, key, minSy, maxSy, hasSky, () -> detached, wasPolledFromDirtyQueue);
    }

    private void runDetachedPackTask(
            long capturedEpoch,
            V22PublishPipeline.ColumnKey key,
            long seq,
            int minSy,
            int maxSy,
            boolean hasSky,
            Supplier<List<DetachedSection>> detachedSupplier,
            boolean wasPolledFromDirtyQueue) {
        try {
            if (closed || isStorageWriteHalted() || isDetachedSeqSuperseded(key, seq)) {
                if (wasPolledFromDirtyQueue) {
                    synchronized (packLockFor(key)) {
                        pipeline.releaseUnscheduled(
                                key, !closed && isDetachedSeqCurrentLocked(key, seq));
                    }
                }
                return;
            }
            List<DetachedSection> detached = detachedSupplier.get();
            V22Codec.ColumnPayload payload = buildColumnPayload(
                    key.chunkX(), key.chunkZ(), minSy, maxSy, hasSky, detached);
            Consumer<V22PublishPipeline.ColumnKey> hook = beforePackSubmitHookForTest;
            if (hook != null) {
                hook.accept(key);
            }
            boolean needOverflowDirectWrite = false;
            long commitOrder = 0L;
            synchronized (packLockFor(key)) {
                if (closed || isStorageWriteHalted() || !isDetachedSeqCurrentLocked(key, seq)) {
                    if (wasPolledFromDirtyQueue) {
                        pipeline.releaseUnscheduled(
                                key, !closed && isDetachedSeqCurrentLocked(key, seq));
                    }
                    return;
                }
                commitOrder = pipeline.reserveLiveCommitOrder(key);
                boolean submitted = !forceOverflowDirectWriteForTest
                        && pipeline.submitCapturedColumn(capturedEpoch, key, payload, commitOrder);
                if (!submitted) {
                    if (wasPolledFromDirtyQueue) {
                        pipeline.releaseUnscheduled(key, isDetachedSeqCurrentLocked(key, seq));
                        pipeline.releaseReservedCommitOrder(key);
                    } else if (!closed && !isStorageWriteHalted()
                            && capturedEpoch == store.currentEpoch()
                            && isDetachedSeqCurrentLocked(key, seq)) {
                        needOverflowDirectWrite = true;
                    } else {
                        pipeline.releaseReservedCommitOrder(key);
                    }
                }
            }
            if (needOverflowDirectWrite) {
                runOverflowDirectWrite(capturedEpoch, key, seq, payload, commitOrder);
            }
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: failed packing v22 column c("
                    + key.chunkX() + "," + key.chunkZ() + "): " + t.getMessage());
            if (wasPolledFromDirtyQueue) {
                synchronized (packLockFor(key)) {
                    pipeline.releaseUnscheduled(key, false);
                }
            }
        } finally {
            finishDetachedTask(key);
        }
    }

    private void runOverflowDirectWrite(
            long capturedEpoch,
            V22PublishPipeline.ColumnKey key,
            long seq,
            V22Codec.ColumnPayload payload,
            long commitOrder) {
        boolean invokedPipelineWrite = false;
        try {
            // Serialized on a dedicated background-only lock array NEVER acquired by main-thread markDirty/markLoaded!
            synchronized (directCommitLockFor(key)) {
                synchronized (packLockFor(key)) {
                    if (closed || isStorageWriteHalted()
                            || capturedEpoch != store.currentEpoch()
                            || !isDetachedSeqCurrentLocked(key, seq)) {
                        return;
                    }
                }
                Consumer<V22PublishPipeline.ColumnKey> hook = beforeOverflowDirectWriteHookForTest;
                if (hook != null) {
                    hook.accept(key);
                }
                invokedPipelineWrite = true;
                pipeline.encodeAndCommitDirectWithOrder(
                        capturedEpoch, key.dimKey(), payload, commitOrder);
            }
        } finally {
            if (!invokedPipelineWrite) {
                pipeline.releaseReservedCommitOrder(key);
            }
        }
    }

    private Object packLockFor(V22PublishPipeline.ColumnKey key) {
        return packLocks[packStripe(key)];
    }

    private Object directCommitLockFor(V22PublishPipeline.ColumnKey key) {
        return directCommitLocks[packStripe(key)];
    }

    private boolean isDetachedSeqSuperseded(V22PublishPipeline.ColumnKey key, long seq) {
        Long latest = latestDetachedSeq.get(key);
        return latest != null && latest.longValue() > seq;
    }

    private boolean isDetachedSeqCurrentLocked(V22PublishPipeline.ColumnKey key, long seq) {
        Long latest = latestDetachedSeq.get(key);
        return latest != null && latest.longValue() == seq;
    }

    private void finishDetachedTask(V22PublishPipeline.ColumnKey key) {
        synchronized (packLockFor(key)) {
            Integer remaining = pendingDetachedCounts.computeIfPresent(
                    key, (k, v) -> v <= 1 ? null : v - 1);
            if (remaining == null) {
                latestDetachedSeq.remove(key);
            }
        }
    }

    static int packStripe(V22PublishPipeline.ColumnKey key) {
        int h = key.hashCode();
        return (h ^ (h >>> 16)) & (PACK_LOCK_STRIPES - 1);
    }

    private static final Predicate<BlockState> IS_BLOCK_AIR = st -> st == null || st.isAir();
    private static final Function<BlockState, String> BLOCK_IDENTITY_FN =
            st -> st == null ? "minecraft:air" : blockStateIdentity(st);

    /** Packs detached sections into a v22 full-height {@link V22Codec.ColumnPayload} (0 sections = all-air). */
    static V22Codec.ColumnPayload buildColumnPayload(
            int cx, int cz, int minSy, int maxSy, boolean hasSky, List<DetachedSection> detached) {
        if (detached == null || detached.isEmpty()) {
            return V22Codec.ColumnPayload.allAir(cx, cz, minSy, maxSy, hasSky);
        }
        IdentityDictionary dict = new IdentityDictionary();
        List<V22Codec.EncodedSection> encoded = new ArrayList<>(detached.size());
        for (DetachedSection ds : detached) {
            encoded.add(V22Codec.packSection(
                    ds.sectionY(),
                    ds.blocks(),
                    IS_BLOCK_AIR,
                    BLOCK_IDENTITY_FN,
                    ds.biomes(),
                    ds.blockLight(),
                    ds.skyLight(),
                    dict));
        }
        return new V22Codec.ColumnPayload(cx, cz, minSy, maxSy, hasSky, dict.entries(), encoded);
    }

    /** Direct synchronous commit used by unit tests and explicit live sync callers. */
    boolean commitColumnDirect(
            long capturedEpoch,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached) {
        if (closed || isStorageWriteHalted() || dimKey == null) {
            return false;
        }
        V22PublishPipeline.ColumnKey key = new V22PublishPipeline.ColumnKey(dimKey, cx, cz);
        final long commitOrder;
        synchronized (packLockFor(key)) {
            if (pendingDetachedCounts.containsKey(key)) {
                latestDetachedSeq.put(key, captureSeqGen.incrementAndGet());
            }
            rejectedUnloadReseedChunks.remove(key);
            commitOrder = pipeline.reserveLiveCommitOrder(key);
        }
        boolean invokedPipelineWrite = false;
        try {
            V22Codec.ColumnPayload payload = buildColumnPayload(cx, cz, minSy, maxSy, hasSky, detached);
            synchronized (directCommitLockFor(key)) {
                invokedPipelineWrite = true;
                return pipeline.encodeAndCommitDirectWithOrder(
                        capturedEpoch, dimKey, payload, commitOrder);
            }
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: failed committing on-demand v22 column c(" + cx + "," + cz + "): " + t.getMessage());
            return false;
        } finally {
            if (!invokedPipelineWrite) {
                pipeline.releaseReservedCommitOrder(key);
            }
        }
    }

    /** Cold single-column commit guarded by {@code observedLiveSeq} so cold work never overwrites live mutations. */
    boolean commitColdColumn(
            long capturedEpoch,
            String dimKey,
            int cx,
            int cz,
            int minSy,
            int maxSy,
            boolean hasSky,
            List<DetachedSection> detached,
            long observedLiveSeq) {
        try {
            V22Codec.ColumnPayload payload = buildColumnPayload(cx, cz, minSy, maxSy, hasSky, detached);
            return pipeline.encodeAndCommitColdColumn(capturedEpoch, dimKey, payload, observedLiveSeq);
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: failed committing cold v22 column c(" + cx + "," + cz + "): " + t.getMessage());
            return false;
        }
    }

    /**
     * Cold batch commit writing an entire tile/sub-region directly into a {@code .v22r} Base file
     * (zero {@code .v22c} write amplification, zero sub-64 fragmentation, live-activity-guarded).
     */
    boolean commitColdBaseBatch(
            long capturedEpoch,
            String dimKey,
            int rx16,
            int rz16,
            List<V22Codec.ColumnPayload> columns) {
        if (columns == null || columns.isEmpty()) {
            return false;
        }
        try {
            return pipeline.encodeAndCommitBaseBatch(capturedEpoch, dimKey, rx16, rz16, columns);
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: failed committing cold v22 Base batch r("
                    + rx16 + "," + rz16 + "): " + t.getMessage());
            return false;
        }
    }

    static String encodeDimKey(ServerLevel level) {
        return level == null ? null : CdnUrlSchema.tryNormalizeDimKey(level.dimension().location().toString());
    }

    static Map<Integer, Map<BlockPos, BlockState>> groupBySectionY(Map<BlockPos, BlockState> overrides) {
        if (overrides.isEmpty()) return Map.of();
        Map<Integer, Map<BlockPos, BlockState>> out = new LinkedHashMap<>();
        for (var e : overrides.entrySet()) {
            out.computeIfAbsent(e.getKey().getY() >> 4, ignored -> new LinkedHashMap<>()).put(e.getKey(), e.getValue());
        }
        return out;
    }

    static PalettedContainerRO<Holder<Biome>> copyBiomes(PalettedContainerRO<Holder<Biome>> biomes) {
        return biomes.recreate();
    }

    static String blockStateIdentity(BlockState state) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        String[] table = IdentityTables.blockIdentities();
        if (id >= 0 && id < table.length && table[id] != null) return table[id];
        return state.toString();
    }

    static final class BiomeIdentityCursor {
        private Holder<Biome> lastHolder;
        private String lastId;
        private int lookupMisses;

        String resolve(Holder<Biome> holder) {
            if (holder == lastHolder && lastId != null) {
                return lastId;
            }
            lookupMisses++;
            String resolved = biomeIdentity(holder);
            lastHolder = holder;
            lastId = resolved;
            return resolved;
        }

        String[] extractSectionBiomes(PalettedContainerRO<Holder<Biome>> biomeContainer) {
            String[] biomes = new String[64];
            if (biomeContainer == null) {
                Arrays.fill(biomes, "minecraft:plains");
                return biomes;
            }
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        biomes[(y << 4) | (z << 2) | x] = resolve(biomeContainer.get(x, y, z));
                    }
                }
            }
            return biomes;
        }

        int lookupMissesForTest() {
            return lookupMisses;
        }
    }

    static String biomeIdentity(Holder<Biome> holder) {
        if (holder == null) return "minecraft:plains";
        return holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
    }

    @Override
    public void close() {
        acceptingNewTasks = false;
        packExecutor.shutdown();
        try {
            if (!packExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                closed = true;
                packExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            closed = true;
            packExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        closed = true;
        levelsByDimKey.clear();
        pendingDirtyLive.clear();
        mutatedLiveChunks.clear();
        rejectedUnloadReseedChunks.clear();
        pendingDetachedCounts.clear();
        latestDetachedSeq.clear();
    }
}
