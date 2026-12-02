package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.wire.IdentityCodec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * High-throughput v22 off-thread decoder and synchronous Voxy ingester:
 * <ul>
 *   <li>Ingests full-height 16×16 {@code .v22r} Bases (resolving the shared dictionary ONCE per region)
 *       and 1×1 {@code .v22c} Deltas (where 0 sections naturally clears the full column);</li>
 *   <li>Uses 256-slot {@code lvl=0 WorldSection}-aligned ({@code cx >> 1, cz >> 1}) striped locks for
 *       concurrent multi-column ingest without races;</li>
 *   <li>Zero-allocation air sections and optional zero-{@code PalettedContainer} direct {@code Mapper} fill;</li>
 *   <li>Reflective backpressure probes for Voxy mesh generation, {@code savingService}, and {@code ingestService}.</li>
 * </ul>
 */
public final class BandAwareVoxyIngester implements CdnLodFetcher.V22Sink, AutoCloseable {
    private static final int MAX_DECODE_QUEUE_DEPTH = 64;
    static final long MAX_QUEUED_DECODE_BYTES = 64L * 1024L * 1024L;
    /** Soft/hard Voxy mesh-generation queue watermarks (below Voxy's 300 subdivision-freeze threshold). */
    static final int VOXY_RENDER_GEN_SOFT_CAP = 180;
    static final int VOXY_RENDER_GEN_HARD_CAP = 240;
    /** Soft/hard Voxy RocksDB/section savingService queue watermarks (C-P0-5). */
    static final int VOXY_SAVING_SOFT_CAP = 800;
    static final int VOXY_SAVING_HARD_CAP = 1_500;
    /** Soft/hard Voxy native VoxelIngestService queue watermarks (C-P0-5). */
    static final int VOXY_INGEST_SOFT_CAP = 512;
    static final int VOXY_INGEST_HARD_CAP = 1_024;
    private static final long VOXY_SOFT_CAP_YIELD_NANOS = 1_500_000L;
    private static final long VOXY_HARD_CAP_SLICE_NANOS = 2_000_000L;
    static final long VOXY_HARD_CAP_MAX_WAIT_NANOS = 50_000_000L;
    private static final int COLUMN_LOCK_STRIPES = 256;
    /**
     * 2D Morton (Z-order) traversal of a 16×16 Base region so each 2×2 {@code lvl=0},
     * 4×4 {@code lvl=1}, and 8×8 {@code lvl=2} Voxy octree quadrant finishes consecutively
     * before moving to the next, minimizing half-written node rebuild thrashing.
     */
    static final int[] BASE_MORTON_ORDER = buildBaseMortonOrder();
    static final int MAX_BLOCK_MEMO_ENTRIES = 65_536;

    static int[] buildBaseMortonOrder() {
        int[] order = new int[V22Codec.COLUMNS_PER_BASE];
        for (int m = 0; m < V22Codec.COLUMNS_PER_BASE; m++) {
            int lx = (m & 1) | ((m & 4) >>> 1) | ((m & 16) >>> 2) | ((m & 64) >>> 3);
            int lz = ((m & 2) >>> 1) | ((m & 8) >>> 2) | ((m & 32) >>> 3) | ((m & 128) >>> 4);
            order[m] = (lz << CdnUrlSchema.BASE_REGION_SHIFT) | lx;
        }
        return order;
    }
    private static final int BLOCK_MEMO_GENERATION_CAP = MAX_BLOCK_MEMO_ENTRIES / 2;
    /**
     * Exact Voxy empty-section mapping ID ({@code Mapper.airWithLight(15) == 0x0F00_0000_0000_0000L}):
     * matches {@code ActiveSectionTracker}'s newly initialized {@code WorldSection} fill and {@code Mipper.mip}
     * L1..L4 output so untouched high-sky sections produce {@code didStateChange == false} (0 RocksDB writes)
     * while clearing overwritten blocks back to daylight {@code sky=15}.
     */
    static final long VOXY_SKY_LIT_AIR_ID = 0x0F00_0000_0000_0000L;
    static final int VOXY_VOXELIZED_SECTION_TOTAL_LONGS = 4096 + 512 + 64 + 8 + 1;
    static final int VOXY_STD_MAX_BLOCK_ID = 0xFFFFF; // 20-bit Voxy block ID
    static final int VOXY_STD_MAX_BIOME_ID = 0x1FF;   // 9-bit Voxy biome ID

    @FunctionalInterface
    interface DirectIdComposer {
        long compose(byte light, int blockId, int biomeId) throws Throwable;
    }

    record DirectMapperHandles(
            MethodHandle blockStateToId,
            MethodHandle biomeHolderToId,
            MethodHandle biomeValueToId,
            DirectIdComposer idComposer,
            boolean standardBitLayoutVerified
    ) {
        DirectMapperHandles(
                MethodHandle blockStateToId,
                MethodHandle biomeHolderToId,
                MethodHandle biomeValueToId,
                DirectIdComposer idComposer) {
            this(blockStateToId, biomeHolderToId, biomeValueToId, idComposer, false);
        }

        int mapBlockState(Object mapper, BlockState state) throws Throwable {
            return (int) blockStateToId.invoke(mapper, state);
        }

        int mapBiome(Object mapper, Holder<Biome> holder) throws Throwable {
            if (biomeHolderToId != null) {
                return (int) biomeHolderToId.invoke(mapper, holder);
            }
            return (int) biomeValueToId.invoke(mapper, holder.value());
        }
    }

    /** Per-Base (or per-Delta) Voxy Mapper IDs resolved once per dictionary instead of per column. */
    record PreMappedDictionary(
            int[] blockIds,
            int[] biomeIds,
            int airMapperId,
            int fallbackStoneMapperId,
            int defaultBiomeMapperId
    ) {}

    static PreMappedDictionary preMapDictionary(
            DirectMapperHandles dm,
            Object mapper,
            BlockState[] resolvedBlocks,
            Holder<Biome>[] resolvedBiomes,
            Holder<Biome> defaultBiome) throws Throwable {
        return preMapDictionary(
                dm,
                mapper,
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                resolvedBlocks,
                resolvedBiomes,
                defaultBiome,
                null,
                null);
    }

    static PreMappedDictionary preMapDictionary(
            DirectMapperHandles dm,
            Object mapper,
            BlockState[] resolvedBlocks,
            Holder<Biome>[] resolvedBiomes,
            Holder<Biome> defaultBiome,
            boolean[] usedAsBlock,
            boolean[] usedAsBiome) throws Throwable {
        return preMapDictionary(
                dm,
                mapper,
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                resolvedBlocks,
                resolvedBiomes,
                defaultBiome,
                usedAsBlock,
                usedAsBiome);
    }

    static PreMappedDictionary preMapDictionary(
            DirectMapperHandles dm,
            Object mapper,
            BlockState airState,
            BlockState fallbackStoneState,
            BlockState[] resolvedBlocks,
            Holder<Biome>[] resolvedBiomes,
            Holder<Biome> defaultBiome) throws Throwable {
        return preMapDictionary(
                dm,
                mapper,
                airState,
                fallbackStoneState,
                resolvedBlocks,
                resolvedBiomes,
                defaultBiome,
                null,
                null);
    }

    static PreMappedDictionary preMapDictionary(
            DirectMapperHandles dm,
            Object mapper,
            BlockState airState,
            BlockState fallbackStoneState,
            BlockState[] resolvedBlocks,
            Holder<Biome>[] resolvedBiomes,
            Holder<Biome> defaultBiome,
            boolean[] usedAsBlock,
            boolean[] usedAsBiome) throws Throwable {
        int airId = dm.mapBlockState(mapper, airState);
        int fallbackStoneId = dm.mapBlockState(mapper, fallbackStoneState);
        int defaultBiomeId = dm.mapBiome(mapper, defaultBiome);
        int[] blockIds = new int[resolvedBlocks.length];
        for (int i = 0; i < resolvedBlocks.length; i++) {
            if (usedAsBlock == null || (i < usedAsBlock.length && usedAsBlock[i])) {
                blockIds[i] = dm.mapBlockState(mapper, resolvedBlocks[i]);
            } else {
                blockIds[i] = fallbackStoneId;
            }
        }
        int[] biomeIds = new int[resolvedBiomes.length];
        for (int i = 0; i < resolvedBiomes.length; i++) {
            if (usedAsBiome == null || (i < usedAsBiome.length && usedAsBiome[i])) {
                biomeIds[i] = dm.mapBiome(mapper, resolvedBiomes[i]);
            } else {
                biomeIds[i] = defaultBiomeId;
            }
        }
        return new PreMappedDictionary(blockIds, biomeIds, airId, fallbackStoneId, defaultBiomeId);
    }

    record VoxyCoreHandles(
            MethodHandle worldIdentifierOf,
            MethodHandle worldIdGetOrCreateEngine,
            MethodHandle instGetOrCreateWithRef,
            MethodHandle engineIsLive,
            MethodHandle engineMarkActive,
            MethodHandle engineReleaseRef,
            MethodHandle engineGetMapper,
            MethodHandle voxyGetInstance,
            MethodHandle voxyIsIngestEnabled,
            MethodHandle voxelizedCreateEmpty,
            MethodHandle voxelizedSetPos,
            MethodHandle voxelizedZero,
            MethodHandle voxelizedSetNonAirCount,
            MethodHandle voxelizedGetNonAirCount,
            MethodHandle voxelizedGetSectionArray,
            MethodHandle convertSection,
            MethodHandle mipSection,
            MethodHandle worldUpdaterInsert,
            Class<?> lightingSupplierClass,
            MethodHandle lightHelperSupplyMh,
            MethodHandle engineAcquireLvl,
            MethodHandle worldSectionGetNonEmptyChildren,
            MethodHandle worldSectionRelease,
            DirectMapperHandles directMapper
    ) {}

    /**
     * Reflective reader for Voxy's {@code RenderGenerationService.getTaskCount()} across:
     * <ul>
     *   <li>Voxy 0.2.18+ {@code IVoxyRenderSystemHolder}: {@code static getNullableHolder()} +
     *       instance {@code voxy$getRenderSystem()} (plus {@code mc.levelRenderer} fallback);</li>
     *   <li>Voxy 0.2.15-beta / 0.2.9 {@code IGetVoxyRenderSystem}: {@code static getNullable()} or
     *       instance {@code getVoxyRenderSystem()} / {@code voxy$getRenderSystem()}.</li>
     * </ul>
     */
    record RenderQueueProbe(
            Class<?> holderClass,
            MethodHandle staticGetRenderSystem,
            MethodHandle staticGetHolder,
            MethodHandle instanceGetRenderSystem,
            MethodHandle renderSystemGetRenderGen,
            MethodHandle renderGenGetTaskCount,
            Class<?> renderGenClass,
            MethodHandle renderSystemGetBackend,
            ConcurrentHashMap<Class<?>, BackendRenderGenAccessor> backendAccessorCache
    ) {
        record BackendRenderGenAccessor(
                MethodHandle intermediateGetter,
                MethodHandle renderGenGetter,
                MethodHandle taskCountGetter,
                Class<?> requiredRenderGenType
        ) {
            static final BackendRenderGenAccessor NONE = new BackendRenderGenAccessor(null, null, null, null);
        }

        RenderQueueProbe(
                Class<?> holderClass,
                MethodHandle staticGetRenderSystem,
                MethodHandle staticGetHolder,
                MethodHandle instanceGetRenderSystem,
                MethodHandle renderSystemGetRenderGen,
                MethodHandle renderGenGetTaskCount) {
            this(holderClass, staticGetRenderSystem, staticGetHolder,
                    instanceGetRenderSystem, renderSystemGetRenderGen, renderGenGetTaskCount, null, null, null);
        }

        RenderQueueProbe(
                Class<?> holderClass,
                MethodHandle staticGetRenderSystem,
                MethodHandle staticGetHolder,
                MethodHandle instanceGetRenderSystem,
                MethodHandle renderSystemGetRenderGen,
                MethodHandle renderGenGetTaskCount,
                Class<?> renderGenClass) {
            this(holderClass, staticGetRenderSystem, staticGetHolder,
                    instanceGetRenderSystem, renderSystemGetRenderGen, renderGenGetTaskCount,
                    renderGenClass, null, null);
        }

        int readTaskCount(Supplier<Object> fallbackHolderSupplier) {
            boolean directAvailable = renderSystemGetRenderGen != null && renderGenGetTaskCount != null;
            boolean backendAvailable = renderSystemGetBackend != null && renderGenClass != null && backendAccessorCache != null;
            if (!directAvailable && !backendAvailable) {
                return 0;
            }
            try {
                Object rs = null;
                if (staticGetRenderSystem != null) {
                    try {
                        rs = staticGetRenderSystem.invoke();
                    } catch (Throwable ignored) {
                    }
                }
                if (rs == null && instanceGetRenderSystem != null) {
                    Object holder = null;
                    if (staticGetHolder != null) {
                        try {
                            holder = staticGetHolder.invoke();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (holder == null && holderClass != null && fallbackHolderSupplier != null) {
                        Object candidate = fallbackHolderSupplier.get();
                        if (holderClass.isInstance(candidate)) {
                            holder = candidate;
                        }
                    }
                    if (holder != null) {
                        rs = instanceGetRenderSystem.invoke(holder);
                    }
                }
                if (rs == null) {
                    return 0;
                }
                if (directAvailable) {
                    Object rg = renderSystemGetRenderGen.invoke(rs);
                    if (rg == null) {
                        return 0;
                    }
                    if (renderGenClass != null && !renderGenClass.isInstance(rg)) {
                        return 0;
                    }
                    return Math.max(0, (int) renderGenGetTaskCount.invoke(rg));
                }
                Object backend = renderSystemGetBackend.invoke(rs);
                if (backend == null) {
                    return 0;
                }
                BackendRenderGenAccessor acc = backendAccessorCache.computeIfAbsent(
                        backend.getClass(),
                        cls -> resolveBackendRenderGenAccessor(cls, renderGenClass));
                if (acc == BackendRenderGenAccessor.NONE || acc.renderGenGetter() == null || acc.taskCountGetter() == null) {
                    return 0;
                }
                Object owner = acc.intermediateGetter() != null ? acc.intermediateGetter().invoke(backend) : backend;
                if (owner == null) {
                    return 0;
                }
                Object rg = acc.renderGenGetter().invoke(owner);
                if (rg == null) {
                    return 0;
                }
                if (acc.requiredRenderGenType() != null && !acc.requiredRenderGenType().isInstance(rg)) {
                    return 0;
                }
                return Math.max(0, (int) acc.taskCountGetter().invoke(rg));
            } catch (Throwable ignored) {
                return 0;
            }
        }
    }

    /**
     * Independent reflective reader for {@code VoxyInstance.savingService.getTaskCount()} and
     * {@code VoxyInstance.getIngestService().getTaskCount()} across Voxy 0.2.9 / 0.2.15 / 0.2.18+ (C-P0-5).
     */
    record InstanceQueueProbe(
            MethodHandle staticGetInstance,
            MethodHandle getSavingService,
            MethodHandle savingTaskCount,
            MethodHandle getIngestService,
            MethodHandle ingestTaskCount
    ) {
        int readSavingTaskCount() {
            if (staticGetInstance == null || getSavingService == null || savingTaskCount == null) {
                return 0;
            }
            try {
                Object inst = staticGetInstance.invoke();
                if (inst == null) return 0;
                Object svc = getSavingService.invoke(inst);
                return svc == null ? 0 : Math.max(0, (int) savingTaskCount.invoke(svc));
            } catch (Throwable ignored) {
                return 0;
            }
        }

        int readIngestTaskCount() {
            if (staticGetInstance == null || getIngestService == null || ingestTaskCount == null) {
                return 0;
            }
            try {
                Object inst = staticGetInstance.invoke();
                if (inst == null) return 0;
                Object svc = getIngestService.invoke(inst);
                return svc == null ? 0 : Math.max(0, (int) ingestTaskCount.invoke(svc));
            } catch (Throwable ignored) {
                return 0;
            }
        }
    }

    private record LightSupplierBinding(LightHelper helper, Object proxy) {}

    private static final int MAX_TRACKED_IDENTITIES = 64;

    private static final class IdentityYBounds {
        final ConcurrentHashMap<String, int[]> byDim = new ConcurrentHashMap<>();
        volatile int[] overflow;
    }

    private static final int DIRECT_VERIFY_DISABLED = -1;
    private static final int DIRECT_VERIFY_UNTESTED = 0;
    private static final int DIRECT_VERIFY_OK = 1;
    private static final int DIRECT_VERIFY_IN_PROGRESS = 2;
    private static final int MAX_PENDING_IDLE_CALLBACKS = 8;

    private final Object[] columnLocks = new Object[COLUMN_LOCK_STRIPES];
    private final ArrayBlockingQueue<Runnable> decodeQueue = new ArrayBlockingQueue<>(MAX_DECODE_QUEUE_DEPTH);
    private final ThreadPoolExecutor decodePool;
    private final AtomicLong queuedDecodeBytes = new AtomicLong(0L);
    private final AtomicInteger reservedQueueSlots = new AtomicInteger(0);
    private final AtomicInteger activeAndQueuedTasks = new AtomicInteger(0);
    private final Object drainMonitor = new Object();
    private final List<Runnable> pendingIdleCallbacks = new ArrayList<>(4);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    static final class GenerationalMemo<K, V> {
        private final int generationCap;
        private final Object rotateLock = new Object();
        private volatile ConcurrentHashMap<K, V> primary = new ConcurrentHashMap<>();
        private volatile ConcurrentHashMap<K, V> secondary = new ConcurrentHashMap<>();

        GenerationalMemo(int generationCap) {
            this.generationCap = Math.max(1, generationCap);
        }

        V get(K key) {
            V hit = primary.get(key);
            if (hit != null) {
                return hit;
            }
            hit = secondary.get(key);
            if (hit != null) {
                put(key, hit);
            }
            return hit;
        }

        void put(K key, V value) {
            ConcurrentHashMap<K, V> cur = primary;
            if (cur.size() >= generationCap) {
                synchronized (rotateLock) {
                    cur = primary;
                    if (cur.size() >= generationCap) {
                        secondary = cur;
                        cur = new ConcurrentHashMap<>();
                        primary = cur;
                    }
                }
            }
            cur.putIfAbsent(key, value);
        }

        int totalApproxSize() {
            return primary.size() + secondary.size();
        }
    }

    private record BiomeMemoCache(
            Registry<Biome> registry,
            Holder<Biome> fallback,
            GenerationalMemo<String, Holder<Biome>> memo
    ) {}

    private static final class DirectFillScratch {
        int[] localBlockIds = new int[64];
        long[] localBlockShifted = new long[64];
        final int[] biomeIds64 = new int[64];
        final long[] biomeShifted64 = new long[64];

        void ensureLocalPaletteCapacity(int palLen) {
            if (localBlockIds.length < palLen) {
                int next = Math.max(palLen, localBlockIds.length << 1);
                localBlockIds = new int[next];
                localBlockShifted = new long[next];
            }
        }
    }

    private static final ThreadLocal<DirectFillScratch> DIRECT_FILL_SCRATCH =
            ThreadLocal.withInitial(DirectFillScratch::new);

    private final GenerationalMemo<String, BlockState> blockMemo =
            new GenerationalMemo<>(BLOCK_MEMO_GENERATION_CAP);
    private final Object biomeMemoLock = new Object();
    private volatile BiomeMemoCache biomeMemoCache;
    private final ConcurrentHashMap<CdnIdentity, IdentityYBounds> yBoundsByIdentity = new ConcurrentHashMap<>();
    private final IdentityYBounds nullIdentityYBounds = new IdentityYBounds();
    private final AtomicLong pacingNanos = new AtomicLong();
    private final AtomicLong ingestedColumns = new AtomicLong();
    private final AtomicLong skippedVanillaLoadedColumns = new AtomicLong();
    private final AtomicLong decodeRejected = new AtomicLong();
    private final AtomicBoolean zstdUnavailableWarned = new AtomicBoolean(false);
    // Like Voxy's VoxelIngestService, we rely on insertUpdate reading section[] synchronously
    // without retaining the VoxelizedSection. Regular builds never write either air template.
    private final ThreadLocal<V22Codec.DecodeScratch> decodeScratch = ThreadLocal.withInitial(V22Codec.DecodeScratch::new);
    private final ThreadLocal<Object> threadLocalVoxelizedSection = new ThreadLocal<>();
    private final ThreadLocal<Object> threadLocalSkyLitAirSection = new ThreadLocal<>();
    private final ThreadLocal<Object> threadLocalZeroSection = new ThreadLocal<>();
    private final ThreadLocal<Object> threadLocalCanarySection = new ThreadLocal<>();
    private final ThreadLocal<LightSupplierBinding> threadLocalLightBinding = new ThreadLocal<>();
    /**
     * 4-state canary verification machine:
     * {@code 0} = untested, {@code 2} = single-worker canary in progress,
     * {@code 1} = verified exact match vs {@code WorldConversionFactory.convert}, {@code -1} = disabled fallback.
     */
    private final AtomicInteger directMapperVerificationState = new AtomicInteger(DIRECT_VERIFY_UNTESTED);
    /**
     * Independent 4-state verification machine for full-4681 uniform mip skip:
     * {@code 0} = untested, {@code 2} = single-worker mip verification in progress,
     * {@code 1} = verified uniform L1..L4 match, {@code -1} = always invoke native {@code mipSection()}.
     */
    private final AtomicInteger uniformMipSkipState = new AtomicInteger(DIRECT_VERIFY_UNTESTED);

    int uniformMipSkipStateForTest() {
        return uniformMipSkipState.get();
    }

    int directMapperVerificationStateForTest() {
        return directMapperVerificationState.get();
    }

    /**
     * Pure concurrency-safe state transition helper shared by production direct-section ingestion and
     * unit tests:
     * <ul>
     *   <li>At most ONE worker transitions {@code UNTESTED(0) -> IN_PROGRESS(2)} to run the canary;</li>
     *   <li>Concurrent workers observing {@code IN_PROGRESS(2)} or {@code DISABLED(-1)} return {@code false}
     *       and fall back to {@code WorldConversionFactory.convert};</li>
     *   <li>On completion, direct output is committed ONLY when state is explicitly {@code OK(1)} (or
     *       {@code CAS(IN_PROGRESS, OK)} succeeds) — never via an {@code else} branch covering {@code -1}.</li>
     * </ul>
     */
    static final int DIRECT_ATTEMPT_FALLBACK = 0;
    static final int DIRECT_ATTEMPT_FAST_OK = 1;
    static final int DIRECT_ATTEMPT_CLAIMED_CANARY = 2;

    int beginDirectSectionAttempt() {
        int state = directMapperVerificationState.get();
        if (state == DIRECT_VERIFY_OK) {
            return DIRECT_ATTEMPT_FAST_OK;
        }
        if (state == DIRECT_VERIFY_UNTESTED
                && directMapperVerificationState.compareAndSet(DIRECT_VERIFY_UNTESTED, DIRECT_VERIFY_IN_PROGRESS)) {
            return DIRECT_ATTEMPT_CLAIMED_CANARY;
        }
        return DIRECT_ATTEMPT_FALLBACK;
    }

    boolean finishDirectSectionAttempt(int attemptMode, boolean canaryMatched) {
        if (attemptMode == DIRECT_ATTEMPT_CLAIMED_CANARY) {
            if (canaryMatched) {
                return directMapperVerificationState.compareAndSet(DIRECT_VERIFY_IN_PROGRESS, DIRECT_VERIFY_OK);
            }
            directMapperVerificationState.compareAndSet(DIRECT_VERIFY_IN_PROGRESS, DIRECT_VERIFY_DISABLED);
            return false;
        }
        return attemptMode == DIRECT_ATTEMPT_FAST_OK && directMapperVerificationState.get() == DIRECT_VERIFY_OK;
    }

    enum DirectCanaryResult { MATCH, MISMATCH, RETIRED, TRANSIENT_FAILURE }

    @FunctionalInterface
    interface DirectCanaryCheck {
        boolean matches() throws Throwable;
    }

    static DirectCanaryResult compareDirectCanary(BooleanSupplier targetStillActive, DirectCanaryCheck check) {
        boolean matched;
        try {
            matched = check.matches();
        } catch (Throwable failure) {
            return targetStillActive.getAsBoolean() ? DirectCanaryResult.TRANSIENT_FAILURE : DirectCanaryResult.RETIRED;
        }
        if (!targetStillActive.getAsBoolean()) {
            return DirectCanaryResult.RETIRED;
        }
        return matched ? DirectCanaryResult.MATCH : DirectCanaryResult.MISMATCH;
    }

    void releaseDirectCanary(int attemptMode) {
        if (attemptMode == DIRECT_ATTEMPT_CLAIMED_CANARY) {
            directMapperVerificationState.compareAndSet(DIRECT_VERIFY_IN_PROGRESS, DIRECT_VERIFY_UNTESTED);
        }
    }

    // OK is terminal. If retirement starts after this check, the lifecycle drain waits for this insert.
    boolean canCommitDirectSection(BooleanSupplier targetStillActive) {
        return directMapperVerificationState.get() == DIRECT_VERIFY_OK && targetStillActive.getAsBoolean();
    }

    @FunctionalInterface
    interface ColumnWriteObserver {
        void onColumnWritten(int cx, int cz, List<V22Codec.EncodedSection> sections);

        default void onColumnRangeWritten(
                int cx, int cz, int lo, int hi, List<V22Codec.EncodedSection> sections) {
            onColumnWritten(cx, cz, sections);
        }
    }

    private volatile IntSupplier epochSupplier = () -> 0;
    private volatile Consumer<String> codecUnavailableCallback;
    private volatile Function<CdnIdentity, V22ClientSyncState> syncStateResolver = ignored -> null;
    volatile Function<CdnIdentity, CdnLodFetcher.IngestOutcome> voxyWriteOverrideForTest;
    volatile int[] levelSectionBoundsOverrideForTest;
    volatile ColumnWriteObserver columnWriteObserverForTest;
    volatile Predicate<CdnIdentity> sessionReadyOverrideForTest;
    volatile IntSupplier voxyMeshQueueSupplierForTest;
    volatile IntSupplier voxySavingQueueSupplierForTest;
    volatile IntSupplier voxyIngestQueueSupplierForTest;
    volatile BiPredicate<Integer, Integer> vanillaChunkLoadedAndLitForTest;
    volatile java.util.function.LongConsumer parkNanosForTest;
    private volatile boolean voxyProbed;
    private volatile VoxyCoreHandles coreHandles;
    private volatile RenderQueueProbe renderQueueProbe;
    private volatile InstanceQueueProbe instanceQueueProbe;
    private volatile boolean directSyncMissingLogged;

    public BandAwareVoxyIngester() {
        for (int i = 0; i < COLUMN_LOCK_STRIPES; i++) {
            columnLocks[i] = new Object();
        }
        int threads = computeDefaultDecodeThreads(Runtime.getRuntime().availableProcessors());
        this.decodePool = new ThreadPoolExecutor(
                threads, threads, 30L, TimeUnit.SECONDS, decodeQueue, r -> {
            Thread t = new Thread(r, "vss-mctg-v22-decode");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
    }

    static int computeDefaultDecodeThreads(int availableProcessors) {
        return Math.clamp(availableProcessors / 8, 2, 4);
    }

    /**
     * Estimates peak in-flight memory footprint of a queued v22 task as {@code wireBytes.length + rawLength}
     * using {@link V22Codec#peekHeader(byte[])}, falling back to {@code wireBytes.length} on malformed headers
     * so corrupt payloads still reach the decoder and increment {@link #decodeRejected()}.
     */
    static long estimateDecodeMemoryBytes(byte[] wireBytes) {
        if (wireBytes == null || wireBytes.length == 0) {
            return 0L;
        }
        long total = wireBytes.length;
        try {
            V22Codec.BlobHeader hdr = V22Codec.peekHeader(wireBytes);
            long rawLen = Math.max(0L, hdr.rawLength());
            total += rawLen;
        } catch (RuntimeException ignored) {
            // Malformed header: preserve admission symmetry using wireBytes.length
        }
        return total;
    }

    @Override
    public void bindEpochSupplier(IntSupplier epochSupplier) {
        this.epochSupplier = epochSupplier == null ? () -> 0 : epochSupplier;
    }

    @Override
    public void bindCodecUnavailableCallback(Consumer<String> onCodecUnavailable) {
        this.codecUnavailableCallback = onCodecUnavailable;
    }

    @Override
    public void bindSyncStateResolver(Function<CdnIdentity, V22ClientSyncState> syncStateResolver) {
        this.syncStateResolver = syncStateResolver == null ? ignored -> null : syncStateResolver;
    }

    public void bindSyncState(V22ClientSyncState syncState) {
        this.syncStateResolver = ignored -> syncState;
    }

    @Override
    public long ingestedColumns() {
        return ingestedColumns.get();
    }

    long pacingNanos() {
        return pacingNanos.get();
    }

    String verificationSummary() {
        return "directCanary=" + verificationName(directMapperVerificationState.get())
                + " uniformMipSkip=" + verificationName(uniformMipSkipState.get());
    }

    private static String verificationName(int state) {
        return switch (state) {
            case DIRECT_VERIFY_OK -> "verified";
            case DIRECT_VERIFY_DISABLED -> "disabled";
            case DIRECT_VERIFY_IN_PROGRESS -> "checking";
            default -> "untested";
        };
    }

    public long skippedVanillaLoadedColumns() {
        return skippedVanillaLoadedColumns.get();
    }

    public long decodeRejected() {
        return decodeRejected.get();
    }

    long queuedDecodeBytes() {
        return queuedDecodeBytes.get();
    }

    @Override
    public boolean awaitIdle(long timeoutMs) {
        if (timeoutMs <= 0L) return activeAndQueuedTasks.get() == 0;
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        synchronized (drainMonitor) {
            while (activeAndQueuedTasks.get() > 0) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) {
                    return false;
                }
                long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNs));
                try {
                    drainMonitor.wait(Math.min(waitMs, 50L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    void runWhenIdle(Runnable callback) {
        if (callback == null) return;
        boolean runNow = false;
        synchronized (drainMonitor) {
            if (activeAndQueuedTasks.get() <= 0) {
                runNow = true;
            } else {
                if (pendingIdleCallbacks.size() >= MAX_PENDING_IDLE_CALLBACKS) {
                    pendingIdleCallbacks.remove(0);
                }
                pendingIdleCallbacks.add(callback);
            }
        }
        if (runNow) {
            try {
                callback.run();
            } catch (Throwable t) {
                LSSLogger.warn("vss-mctg: deferred idle callback error: " + t.getMessage());
            }
        }
    }

    private void onTaskCountReachedZero() {
        List<Runnable> callbacks = null;
        synchronized (drainMonitor) {
            drainMonitor.notifyAll();
            if (!pendingIdleCallbacks.isEmpty() && activeAndQueuedTasks.get() <= 0) {
                callbacks = new ArrayList<>(pendingIdleCallbacks);
                pendingIdleCallbacks.clear();
            }
        }
        if (callbacks != null) {
            for (Runnable r : callbacks) {
                try {
                    r.run();
                } catch (Throwable t) {
                    LSSLogger.warn("vss-mctg: deferred idle callback error: " + t.getMessage());
                }
            }
        }
    }

    int currentVoxyMeshQueueDepth() {
        IntSupplier testSup = this.voxyMeshQueueSupplierForTest;
        if (testSup != null) {
            return Math.max(0, testSup.getAsInt());
        }
        if (!this.voxyProbed) {
            ensureVoxyHandles();
        }
        RenderQueueProbe probe = this.renderQueueProbe;
        if (probe == null) {
            return 0;
        }
        return probe.readTaskCount(() -> {
            Minecraft mc = Minecraft.getInstance();
            return mc != null ? mc.levelRenderer : null;
        });
    }

    int currentVoxySavingQueueDepth() {
        IntSupplier testSup = this.voxySavingQueueSupplierForTest;
        if (testSup != null) {
            return Math.max(0, testSup.getAsInt());
        }
        if (!this.voxyProbed) {
            ensureVoxyHandles();
        }
        InstanceQueueProbe probe = this.instanceQueueProbe;
        return probe == null ? 0 : probe.readSavingTaskCount();
    }

    int currentVoxyIngestQueueDepth() {
        IntSupplier testSup = this.voxyIngestQueueSupplierForTest;
        if (testSup != null) {
            return Math.max(0, testSup.getAsInt());
        }
        if (!this.voxyProbed) {
            ensureVoxyHandles();
        }
        InstanceQueueProbe probe = this.instanceQueueProbe;
        return probe == null ? 0 : probe.readIngestTaskCount();
    }

    private boolean isUnderVoxyHardCap() {
        return currentVoxyMeshQueueDepth() < VOXY_RENDER_GEN_HARD_CAP
                && currentVoxySavingQueueDepth() < VOXY_SAVING_HARD_CAP
                && currentVoxyIngestQueueDepth() < VOXY_INGEST_HARD_CAP;
    }

    private boolean isAboveVoxySoftCap() {
        return currentVoxyMeshQueueDepth() >= VOXY_RENDER_GEN_SOFT_CAP
                || currentVoxySavingQueueDepth() >= VOXY_SAVING_SOFT_CAP
                || currentVoxyIngestQueueDepth() >= VOXY_INGEST_SOFT_CAP;
    }

    @Override
    public boolean hasDecodeCapacity() {
        return !closed.get() && !VoxyVelocityLifecycleBridge.isTransitionBarrierActive()
                && reservedQueueSlots.get() < MAX_DECODE_QUEUE_DEPTH - 4
                && decodeQueue.size() < MAX_DECODE_QUEUE_DEPTH - 4
                && queuedDecodeBytes.get() < MAX_QUEUED_DECODE_BYTES
                && isUnderVoxyHardCap();
    }

    @Override
    public int recommendedMaxConcurrentStreams(long sessionAgeMs, int serverMaxStreams) {
        int capped = Math.clamp(serverMaxStreams, 1, 6);
        if (!isUnderVoxyHardCap()) {
            return 1;
        }
        if (isAboveVoxySoftCap()) {
            return Math.min(capped, 2);
        }
        if (sessionAgeMs < 2_500L) {
            return Math.min(capped, 2);
        }
        if (sessionAgeMs < 6_000L) {
            return Math.min(capped, 4);
        }
        return capped;
    }

    @Override
    public boolean isReadyForSession(CdnIdentity expectedIdentity) {
        if (closed.get() || VoxyVelocityLifecycleBridge.isTransitionBarrierActive()) {
            return false;
        }
        Predicate<CdnIdentity> testReady = this.sessionReadyOverrideForTest;
        if (testReady != null && !testReady.test(expectedIdentity)) {
            return false;
        }
        if (expectedIdentity != null && !VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(expectedIdentity)) {
            VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(expectedIdentity);
            return false;
        }
        return true;
    }

    private final class ReservedTicket implements CdnLodFetcher.V22Sink.DecodeTicket {
        final long reservedBytes;
        private final AtomicBoolean consumedOrClosed = new AtomicBoolean(false);

        ReservedTicket(long reservedBytes) {
            this.reservedBytes = reservedBytes;
        }

        boolean tryConsumeForExecution() {
            return !closed.get() && consumedOrClosed.compareAndSet(false, true);
        }

        @Override
        public void close() {
            if (consumedOrClosed.compareAndSet(false, true)) {
                reservedQueueSlots.decrementAndGet();
                if (reservedBytes > 0L) {
                    queuedDecodeBytes.addAndGet(-reservedBytes);
                }
            }
        }
    }

    @Override
    public CdnLodFetcher.V22Sink.DecodeTicket tryReserveDecodeTicket(byte[] wireBytes, boolean allowBurstWhenEmpty) {
        if (closed.get() || wireBytes == null || wireBytes.length == 0 || !isUnderVoxyHardCap()) {
            return null;
        }
        long estBytes = estimateDecodeMemoryBytes(wireBytes);
        return tryReserveTicketBytes(estBytes, allowBurstWhenEmpty);
    }

    private ReservedTicket tryReserveTicketBytes(long bytes, boolean allowBurstWhenEmpty) {
        if (closed.get() || VoxyVelocityLifecycleBridge.isTransitionBarrierActive()) {
            return null;
        }
        while (true) {
            int curSlots = reservedQueueSlots.get();
            if (curSlots >= MAX_DECODE_QUEUE_DEPTH) {
                return null;
            }
            if (reservedQueueSlots.compareAndSet(curSlots, curSlots + 1)) {
                break;
            }
        }
        if (!tryReserveDecodeBytes(bytes, allowBurstWhenEmpty)) {
            reservedQueueSlots.decrementAndGet();
            return null;
        }
        return new ReservedTicket(bytes);
    }

    @Override
    public boolean submitBase(
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int rx16,
            int rz16,
            long expectedHash64,
            byte[] wireBytes,
            BooleanSupplier stillCurrent,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        return submitBase(
                capturedEpoch,
                expectedIdentity,
                dimKey,
                rx16,
                rz16,
                expectedHash64,
                wireBytes,
                null,
                stillCurrent,
                onOutcome);
    }

    @Override
    public boolean submitBase(
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int rx16,
            int rz16,
            long expectedHash64,
            byte[] wireBytes,
            long[] clearAbsentSlotsMask,
            BooleanSupplier stillCurrent,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        return submitBaseWithTicket(
                null,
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
    }

    @Override
    public boolean submitBaseWithTicket(
            CdnLodFetcher.V22Sink.DecodeTicket preReservedTicket,
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int rx16,
            int rz16,
            long expectedHash64,
            byte[] wireBytes,
            long[] clearAbsentSlotsMask,
            BooleanSupplier stillCurrent,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        BooleanSupplier guard = stillCurrent == null ? () -> true : stillCurrent;
        if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !guard.getAsBoolean()
                || wireBytes == null || wireBytes.length == 0) {
            if (preReservedTicket != null) preReservedTicket.close();
            return false;
        }
        long[] maskSnapshot = (clearAbsentSlotsMask != null
                && clearAbsentSlotsMask.length >= V22Codec.PRESENCE_BITMAP_LONGS)
                ? Arrays.copyOf(clearAbsentSlotsMask, V22Codec.PRESENCE_BITMAP_LONGS)
                : null;
        return submitAsyncOutcome(preReservedTicket, estimateDecodeMemoryBytes(wireBytes), true, guard, () -> {
            if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !guard.getAsBoolean()) {
                return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            V22Codec.BasePayload base;
            try {
                base = V22Codec.decodeBase(wireBytes, expectedHash64, decodeScratch.get());
            } catch (V22Codec.ZstdUnavailableWireException unavailable) {
                notifyZstdUnavailable(unavailable.getMessage());
                return CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY;
            } catch (RuntimeException bad) {
                decodeRejected.incrementAndGet();
                LSSLogger.warn("vss-mctg: dropped corrupt v22 base r(" + rx16 + "," + rz16 + "): " + bad.getMessage());
                return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            if (base.regionX() != rx16 || base.regionZ() != rz16) {
                decodeRejected.incrementAndGet();
                LSSLogger.warn("vss-mctg: dropped mismatched v22 base coords r(" + rx16 + "," + rz16 + ")");
                return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            return ingestDecodedBase(capturedEpoch, expectedIdentity, dimKey, base, maskSnapshot, guard);
        }, onOutcome);
    }

    @Override
    public CdnLodFetcher.IngestOutcome submitClearColumn(
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int cx,
            int cz,
            BooleanSupplier stillCurrent) {
        BooleanSupplier guard = stillCurrent == null ? () -> true : stillCurrent;
        return ingestSingleColumn(capturedEpoch, expectedIdentity, dimKey, cx, cz, null, guard);
    }

    @Override
    public boolean submitClearColumnAsync(
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int cx,
            int cz,
            BooleanSupplier stillCurrent,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        BooleanSupplier guard = stillCurrent == null ? () -> true : stillCurrent;
        if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !guard.getAsBoolean()) {
            return false;
        }
        return submitAsyncOutcome(null, 0L, true, guard,
                () -> submitClearColumn(capturedEpoch, expectedIdentity, dimKey, cx, cz, guard), onOutcome);
    }

    @Override
    public boolean submitDelta(
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int cx,
            int cz,
            long expectedHash64,
            byte[] wireBytes,
            BooleanSupplier stillCurrent,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        return submitDeltaWithTicket(
                null,
                capturedEpoch,
                expectedIdentity,
                dimKey,
                cx,
                cz,
                expectedHash64,
                wireBytes,
                stillCurrent,
                onOutcome);
    }

    @Override
    public boolean submitDeltaWithTicket(
            CdnLodFetcher.V22Sink.DecodeTicket preReservedTicket,
            int capturedEpoch,
            CdnIdentity expectedIdentity,
            String dimKey,
            int cx,
            int cz,
            long expectedHash64,
            byte[] wireBytes,
            BooleanSupplier stillCurrent,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        BooleanSupplier guard = stillCurrent == null ? () -> true : stillCurrent;
        if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !guard.getAsBoolean()
                || wireBytes == null || wireBytes.length == 0) {
            if (preReservedTicket != null) preReservedTicket.close();
            return false;
        }
        return submitAsyncOutcome(preReservedTicket, estimateDecodeMemoryBytes(wireBytes), false, guard, () -> {
            if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !guard.getAsBoolean()) {
                return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            V22Codec.ColumnPayload col;
            try {
                col = V22Codec.decodeDelta(wireBytes, expectedHash64, decodeScratch.get());
            } catch (V22Codec.ZstdUnavailableWireException unavailable) {
                notifyZstdUnavailable(unavailable.getMessage());
                return CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY;
            } catch (RuntimeException bad) {
                decodeRejected.incrementAndGet();
                LSSLogger.warn("vss-mctg: dropped corrupt v22 delta c(" + cx + "," + cz + "): " + bad.getMessage());
                return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            if (col.chunkX() != cx || col.chunkZ() != cz) {
                decodeRejected.incrementAndGet();
                LSSLogger.warn("vss-mctg: dropped mismatched v22 delta coords c(" + cx + "," + cz + ")");
                return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            return ingestSingleColumn(capturedEpoch, expectedIdentity, dimKey, cx, cz, col, guard);
        }, onOutcome);
    }

    private boolean submitAsyncOutcome(
            CdnLodFetcher.V22Sink.DecodeTicket preReservedTicket,
            long fallbackBytes,
            boolean allowBurstWhenEmpty,
            BooleanSupplier guard,
            java.util.function.Supplier<CdnLodFetcher.IngestOutcome> work,
            Consumer<CdnLodFetcher.IngestOutcome> onOutcome) {
        AtomicReference<CdnLodFetcher.IngestOutcome> outcomeRef =
                new AtomicReference<>(CdnLodFetcher.IngestOutcome.DROPPED_STALE);
        return submitDecodeWithTicket(preReservedTicket, fallbackBytes, allowBurstWhenEmpty, () -> {
            CdnLodFetcher.IngestOutcome res = work.get();
            if (res == CdnLodFetcher.IngestOutcome.APPLIED && !guard.getAsBoolean()) {
                res = CdnLodFetcher.IngestOutcome.DROPPED_STALE;
            }
            outcomeRef.set(res == null ? CdnLodFetcher.IngestOutcome.DROPPED_STALE : res);
        }, () -> {
            if (onOutcome != null) {
                onOutcome.accept(outcomeRef.get());
            }
        });
    }

    private void notifyZstdUnavailable(String detail) {
        if (zstdUnavailableWarned.compareAndSet(false, true)) {
            LSSLogger.warn("vss-mctg: local Zstd codec unavailable while decoding v22 blob: " + detail);
        }
        Consumer<String> cb = this.codecUnavailableCallback;
        if (cb != null) {
            cb.accept(detail);
        }
    }

    private boolean submitDecodeWithTicket(
            CdnLodFetcher.V22Sink.DecodeTicket maybeTicket,
            long fallbackBytes,
            boolean allowBurstWhenEmpty,
            Runnable work,
            Runnable onComplete) {
        if (closed.get()) {
            if (maybeTicket != null) maybeTicket.close();
            return false;
        }
        final long reservedBytes;
        if (maybeTicket instanceof ReservedTicket rt) {
            if (!rt.tryConsumeForExecution()) {
                rt.close();
                return false;
            }
            reservedBytes = rt.reservedBytes;
        } else {
            if (maybeTicket != null) {
                maybeTicket.close();
            }
            ReservedTicket fresh = tryReserveTicketBytes(fallbackBytes, allowBurstWhenEmpty);
            if (fresh == null) {
                return false;
            }
            if (!fresh.tryConsumeForExecution()) {
                fresh.close();
                return false;
            }
            reservedBytes = fresh.reservedBytes;
        }

        activeAndQueuedTasks.incrementAndGet();
        try {
            decodePool.execute(() -> {
                reservedQueueSlots.decrementAndGet();
                try {
                    work.run();
                } finally {
                    if (reservedBytes > 0L) {
                        queuedDecodeBytes.addAndGet(-reservedBytes);
                    }
                    try {
                        if (onComplete != null) {
                            try {
                                onComplete.run();
                            } catch (Throwable t) {
                                LSSLogger.warn("vss-mctg: decode onComplete error: " + t.getMessage());
                            }
                        }
                    } finally {
                        if (activeAndQueuedTasks.decrementAndGet() == 0) {
                            onTaskCountReachedZero();
                        }
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException full) {
            reservedQueueSlots.decrementAndGet();
            if (reservedBytes > 0L) {
                queuedDecodeBytes.addAndGet(-reservedBytes);
            }
            if (activeAndQueuedTasks.decrementAndGet() == 0) {
                onTaskCountReachedZero();
            }
            return false;
        }
    }

    private boolean tryReserveDecodeBytes(long size, boolean allowBurstWhenEmpty) {
        if (size <= 0L) return true;
        while (true) {
            long cur = queuedDecodeBytes.get();
            long next = cur + size;
            if (next > MAX_QUEUED_DECODE_BYTES && !(allowBurstWhenEmpty && cur == 0L)) {
                return false;
            }
            if (queuedDecodeBytes.compareAndSet(cur, next)) {
                return true;
            }
        }
    }

    private boolean shouldSkipLoadedVanillaChunk(ClientLevel level, int cx, int cz) {
        if (!VoxyVelocityLifecycleBridge.isVoxyVanillaIngestEnabled()) {
            return false;
        }
        BiPredicate<Integer, Integer> testPred = this.vanillaChunkLoadedAndLitForTest;
        if (testPred != null) {
            return testPred.test(cx, cz);
        }
        if (level == null) {
            return false;
        }
        try {
            var chunks = level.getChunkSource();
            LevelChunk chunk = chunks.getChunk(cx, cz, ChunkStatus.FULL, false);
            if (chunk == null || chunk.isEmpty()) {
                return false;
            }
            if (chunks.getChunk(cx - 1, cz, ChunkStatus.FULL, false) == null
                    || chunks.getChunk(cx + 1, cz, ChunkStatus.FULL, false) == null
                    || chunks.getChunk(cx, cz - 1, ChunkStatus.FULL, false) == null
                    || chunks.getChunk(cx, cz + 1, ChunkStatus.FULL, false) == null) {
                return false;
            }
            return isVanillaChunkLightReady(level, chunk);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isVanillaChunkLightReady(ClientLevel level, LevelChunk chunk) {
        var light = level.getLightEngine();
        boolean checkSky = level.dimensionType().hasSkyLight();
        var sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            var section = sections[i];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            SectionPos sp = SectionPos.of(chunk.getPos(), chunk.getSectionYFromSectionIndex(i));
            if (!light.lightOnInSection(sp)
                    || light.getDebugSectionType(LightLayer.BLOCK, sp)
                            != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA) {
                return false;
            }
            if (checkSky && light.getDebugSectionType(LightLayer.SKY, sp)
                    != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA) {
                return false;
            }
        }
        return true;
    }

    private record VoxyTarget(
            ClientLevel level,
            Object instance,
            Object engine,
            boolean refAcquired,
            Object mapper,
            Registry<Biome> biomeRegistry,
            Holder<Biome> defaultBiome,
            String expectedVoxyDirName,
            long lifecycleEpoch
    ) {}

    private record TargetAcquisition(VoxyTarget target, CdnLodFetcher.IngestOutcome failureOutcome) {}

    private TargetAcquisition acquireVoxyTarget(int capturedEpoch, CdnIdentity expectedIdentity, String dimKey) {
        if (closed.get() || capturedEpoch != epochSupplier.getAsInt()) {
            return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.DROPPED_STALE);
        }
        if (VoxyVelocityLifecycleBridge.isTransitionBarrierActive()) {
            return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
        }
        if (expectedIdentity != null && !VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(expectedIdentity)) {
            VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(expectedIdentity);
            return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
        }
        ensureVoxyHandles();
        VoxyCoreHandles core = this.coreHandles;
        if (core == null) {
            if (!directSyncMissingLogged) {
                directSyncMissingLogged = true;
                LSSLogger.error("vss-mctg: direct synchronous Voxy WorldUpdater handles unavailable");
            }
            return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.DROPPED_STALE);
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc == null ? null : mc.level;
        if (capturedEpoch != epochSupplier.getAsInt()) {
            return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.DROPPED_STALE);
        }
        if (level == null) {
            return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
        }
        String liveDimKey = CdnLodFetcher.encodeClientDimension(level.dimension().location().toString());
        if (!dimKey.equals(liveDimKey)) {
            return new TargetAcquisition(
                    null,
                    capturedEpoch != epochSupplier.getAsInt()
                            ? CdnLodFetcher.IngestOutcome.DROPPED_STALE
                            : CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
        }

        String expectedDirName = expectedIdentity == null ? null : VoxyVelocityLifecycleBridge.storageDirectory(expectedIdentity);
        Object engine = null;
        boolean refAcquired = false;
        try {
            Object worldId = core.worldIdentifierOf().invoke(level);
            if (worldId == null) {
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            // Volatile acquire edge BEFORE reading VoxyCommon.INSTANCE (which is non-volatile in Voxy).
            long acquiredLifecycleEpoch = VoxyVelocityLifecycleBridge.lifecycleEpoch();
            if (VoxyVelocityLifecycleBridge.isTransitionBarrierActive()) {
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            Object inst = core.voxyGetInstance().invoke();
            if (inst == null) {
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            if (expectedDirName != null
                    && !VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(inst, expectedDirName)) {
                VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(expectedIdentity);
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            if (VoxyVelocityLifecycleBridge.isTransitionBarrierActive()
                    || VoxyVelocityLifecycleBridge.lifecycleEpoch() != acquiredLifecycleEpoch) {
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            if (core.voxyIsIngestEnabled() != null && !((boolean) core.voxyIsIngestEnabled().invoke(inst, worldId))) {
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            if (core.instGetOrCreateWithRef() != null && core.engineReleaseRef() != null) {
                engine = core.instGetOrCreateWithRef().invoke(inst, worldId, true);
                refAcquired = (engine != null);
            } else {
                engine = core.worldIdGetOrCreateEngine().invoke(worldId);
            }
            if (engine == null || !((boolean) core.engineIsLive().invoke(engine))) {
                if (refAcquired) releaseEngineRefQuietly(core, engine);
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            // Re-verify admission barrier and lifecycle epoch AFTER acquiring the engine ref so any
            // concurrent bridge switch or native /voxy reload immediately releases the ref cleanly.
            if (VoxyVelocityLifecycleBridge.isTransitionBarrierActive()
                    || VoxyVelocityLifecycleBridge.lifecycleEpoch() != acquiredLifecycleEpoch
                    || core.voxyGetInstance().invoke() != inst
                    || (expectedDirName != null
                        && !VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(inst, expectedDirName))) {
                if (refAcquired) releaseEngineRefQuietly(core, engine);
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }
            core.engineMarkActive().invoke(engine);
            Object mapper = core.engineGetMapper().invoke(engine);
            if (mapper == null) {
                if (refAcquired) releaseEngineRefQuietly(core, engine);
                return new TargetAcquisition(null, CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
            }

            Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
            Holder<Biome> defaultBiome = biomeRegistry.getHolderOrThrow(Biomes.PLAINS);
            return new TargetAcquisition(
                    new VoxyTarget(
                            level, inst, engine, refAcquired, mapper, biomeRegistry, defaultBiome,
                            expectedDirName, acquiredLifecycleEpoch),
                    CdnLodFetcher.IngestOutcome.APPLIED);
        } catch (Throwable t) {
            if (refAcquired && engine != null) {
                releaseEngineRefQuietly(core, engine);
            }
            LSSLogger.warn("vss-mctg: failed acquiring Voxy target: " + t.getMessage());
            return new TargetAcquisition(
                    null,
                    (closed.get() || capturedEpoch != epochSupplier.getAsInt())
                            ? CdnLodFetcher.IngestOutcome.DROPPED_STALE
                            : CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);
        }
    }

    private static void releaseVoxyTarget(VoxyCoreHandles core, VoxyTarget target) {
        if (target != null && target.refAcquired()) {
            releaseEngineRefQuietly(core, target.engine());
        }
    }

    private static void releaseEngineRefQuietly(VoxyCoreHandles core, Object engine) {
        if (core != null && core.engineReleaseRef() != null && engine != null) {
            try {
                if ((boolean) core.engineIsLive().invoke(engine)) {
                    core.engineReleaseRef().invoke(engine);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private IdentityYBounds resolveIdentityYBounds(CdnIdentity identity, boolean create) {
        if (identity == null) {
            return nullIdentityYBounds;
        }
        IdentityYBounds existing = yBoundsByIdentity.get(identity);
        if (existing != null || !create) {
            return existing;
        }
        synchronized (yBoundsByIdentity) {
            existing = yBoundsByIdentity.get(identity);
            if (existing != null) {
                return existing;
            }
            if (yBoundsByIdentity.size() >= MAX_TRACKED_IDENTITIES) {
                var it = yBoundsByIdentity.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            IdentityYBounds created = new IdentityYBounds();
            yBoundsByIdentity.put(identity, created);
            return created;
        }
    }

    private int[] historicalBoundsFor(CdnIdentity identity, String dimKey) {
        if (dimKey == null || dimKey.isEmpty()) return null;
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        V22ClientSyncState sync = syncStateResolver.apply(identity);
        if (sync != null) {
            return sync.getWrittenSectionRange(normDim);
        }
        IdentityYBounds idBounds = resolveIdentityYBounds(identity, false);
        if (idBounds == null) {
            return null;
        }
        int[] mem = idBounds.byDim.get(normDim);
        if (mem == null) {
            mem = idBounds.overflow;
        }
        return mem == null ? null : new int[]{mem[0], mem[1]};
    }

    private void recordWrittenBounds(CdnIdentity identity, String dimKey, int lo, int hi) {
        if (dimKey == null || dimKey.isEmpty() || lo > hi) return;
        int clampedMin = Math.max(lo, V22Codec.VOXY_MIN_SAFE_SECTION_Y);
        int clampedMax = Math.min(hi, V22Codec.VOXY_MAX_SAFE_SECTION_Y);
        if (clampedMin > clampedMax) return;
        String normDim = CdnUrlSchema.normalizeDimSegment(dimKey);
        V22ClientSyncState sync = syncStateResolver.apply(identity);
        if (sync != null) {
            sync.recordWrittenSectionRange(normDim, clampedMin, clampedMax);
            return;
        }
        IdentityYBounds idBounds = resolveIdentityYBounds(identity, true);
        synchronized (idBounds.byDim) {
            if (idBounds.byDim.containsKey(normDim)
                    || idBounds.byDim.size() < V22ClientSyncState.MAX_WRITTEN_SECTION_BOUNDS_DIMS) {
                int[] ov = idBounds.overflow;
                idBounds.byDim.compute(normDim, (k, prev) -> {
                    if (prev == null) {
                        if (ov != null) {
                            return new int[]{Math.min(clampedMin, ov[0]), Math.max(clampedMax, ov[1])};
                        }
                        return new int[]{clampedMin, clampedMax};
                    }
                    if (clampedMin >= prev[0] && clampedMax <= prev[1]) {
                        return prev;
                    }
                    return new int[]{Math.min(prev[0], clampedMin), Math.max(prev[1], clampedMax)};
                });
            } else {
                int[] prevOv = idBounds.overflow;
                if (prevOv == null) {
                    idBounds.overflow = new int[]{clampedMin, clampedMax};
                } else if (clampedMin < prevOv[0] || clampedMax > prevOv[1]) {
                    idBounds.overflow = new int[]{
                            Math.min(prevOv[0], clampedMin), Math.max(prevOv[1], clampedMax)};
                }
            }
        }
    }

    static int[] computeClearSectionRange(
            int payloadMinSectionY, int payloadMaxSectionY, int levelMinSection, int levelMaxSectionExclusive) {
        return computeClearSectionRange(
                payloadMinSectionY, payloadMaxSectionY, levelMinSection, levelMaxSectionExclusive, null);
    }

    static int[] computeClearSectionRange(
            int payloadMinSectionY,
            int payloadMaxSectionY,
            int levelMinSection,
            int levelMaxSectionExclusive,
            int[] historicalBounds) {
        int lo = Math.max(payloadMinSectionY, V22Codec.VOXY_MIN_SAFE_SECTION_Y);
        int hi = Math.min(payloadMaxSectionY, V22Codec.VOXY_MAX_SAFE_SECTION_Y);
        int worldLo = Math.max(levelMinSection, V22Codec.VOXY_MIN_SAFE_SECTION_Y);
        int worldHi = Math.min(levelMaxSectionExclusive - 1, V22Codec.VOXY_MAX_SAFE_SECTION_Y);
        int clearLo = Math.min(lo, worldLo);
        int clearHi = Math.max(hi, worldHi);
        if (historicalBounds != null && historicalBounds.length >= 2) {
            clearLo = Math.min(clearLo, Math.max(historicalBounds[0], V22Codec.VOXY_MIN_SAFE_SECTION_Y));
            clearHi = Math.max(clearHi, Math.min(historicalBounds[1], V22Codec.VOXY_MAX_SAFE_SECTION_Y));
        }
        return new int[]{clearLo, clearHi};
    }

    private static boolean isSlotMasked(long[] mask, int idx) {
        return mask != null
                && mask.length >= V22Codec.PRESENCE_BITMAP_LONGS
                && (mask[idx >>> 6] & (1L << (idx & 63))) != 0L;
    }

    private CdnLodFetcher.IngestOutcome preflightFailureOrNull(
            int capturedEpoch, CdnIdentity expectedIdentity, BooleanSupplier stillCurrent) {
        if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean()) {
            return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
        }
        if (VoxyVelocityLifecycleBridge.isTransitionBarrierActive()) {
            return CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY;
        }
        if (expectedIdentity != null && !VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(expectedIdentity)) {
            VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(expectedIdentity);
            return CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY;
        }
        return null;
    }

    private CdnLodFetcher.IngestOutcome ingestDecodedBase(
            int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
            V22Codec.BasePayload base, long[] clearAbsentSlotsMask, BooleanSupplier stillCurrent) {
        CdnLodFetcher.IngestOutcome preflight = preflightFailureOrNull(capturedEpoch, expectedIdentity, stillCurrent);
        if (preflight != null) return preflight;
        int[] histBounds = historicalBoundsFor(expectedIdentity, dimKey);
        Function<CdnIdentity, CdnLodFetcher.IngestOutcome> testOverride = this.voxyWriteOverrideForTest;
        if (testOverride != null) {
            int[] testBounds = this.levelSectionBoundsOverrideForTest;
            int[] clearRange = computeClearSectionRange(
                    base.minSectionY(),
                    base.maxSectionY(),
                    testBounds != null ? testBounds[0] : -4,
                    testBounds != null ? testBounds[1] : 20,
                    histBounds);
            int clearLo = clearRange[0];
            int clearHi = clearRange[1];
            boolean anyColumnWork = false;
            for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                if (base.isColumnPresent(idx) || isSlotMasked(clearAbsentSlotsMask, idx)) {
                    anyColumnWork = true;
                    break;
                }
            }
            if (anyColumnWork) {
                recordWrittenBounds(expectedIdentity, dimKey, clearLo, clearHi);
            }
            CdnLodFetcher.IngestOutcome over = testOverride.apply(expectedIdentity);
            if (over == CdnLodFetcher.IngestOutcome.APPLIED && stillCurrent.getAsBoolean()) {
                int written = 0;
                ColumnWriteObserver colObserver = this.columnWriteObserverForTest;
                for (int m = 0; m < BASE_MORTON_ORDER.length; m++) {
                    int idx = BASE_MORTON_ORDER[m];
                    boolean present = base.isColumnPresent(idx);
                    if (!present && !isSlotMasked(clearAbsentSlotsMask, idx)) {
                        continue;
                    }
                    int cx = CdnUrlSchema.chunkXFromBase(base.regionX(), idx);
                    int cz = CdnUrlSchema.chunkZFromBase(base.regionZ(), idx);
                    if (shouldSkipLoadedVanillaChunk(null, cx, cz)) {
                        skippedVanillaLoadedColumns.incrementAndGet();
                        continue;
                    }
                    synchronized (columnLock(cx, cz)) {
                        if (skipVanillaColumnUnderLock(null, cx, cz)) {
                            continue;
                        }
                    }
                    List<V22Codec.EncodedSection> sections =
                            present ? base.columns()[idx].sections() : List.of();
                    if (colObserver != null) {
                        colObserver.onColumnRangeWritten(cx, cz, clearLo, clearHi, sections);
                    }
                    written++;
                }
                if (written > 0) ingestedColumns.addAndGet(written);
                return CdnLodFetcher.IngestOutcome.APPLIED;
            }
            return over == null ? CdnLodFetcher.IngestOutcome.DROPPED_STALE : over;
        }

        TargetAcquisition acq = acquireVoxyTarget(capturedEpoch, expectedIdentity, dimKey);
        if (acq.target() == null) {
            return acq.failureOutcome();
        }
        VoxyTarget target = acq.target();
        VoxyCoreHandles core = this.coreHandles;
        try {
            int[] clearRange = computeClearSectionRange(
                    base.minSectionY(),
                    base.maxSectionY(),
                    target.level().getMinSection(),
                    target.level().getMaxSection(),
                    histBounds);
            int clearLo = clearRange[0];
            int clearHi = clearRange[1];
            boolean hasSkyLight = base.hasSkyLight();
            Minecraft mc = Minecraft.getInstance();
            ColumnWriteObserver colObserver = this.columnWriteObserverForTest;

            // Defer MC block/biome resolution, contentTop table, and lvl3 octree probe until the first
            // column that is NOT skipped by loaded vanilla chunks (all-skipped Bases do zero prep work).
            boolean basePrepared = false;
            BlockState[] resolvedBlocks = null;
            Holder<Biome>[] resolvedBiomes = null;
            boolean[] usedAsBlock = null;
            boolean[] usedAsBiome = null;
            PreMappedDictionary[] regionPreMappedHolder = new PreMappedDictionary[1];
            int[] contentTopBySlot = null;
            IntUnaryOperator lvl3Lookup = null;

            BooleanSupplier targetStillActive = () -> isVoxyTargetActive(core, target);
            Runnable recordBounds = () -> recordWrittenBounds(expectedIdentity, dimKey, clearLo, clearHi);
            int written = 0;
            for (int m = 0; m < BASE_MORTON_ORDER.length; m++) {
                int idx = BASE_MORTON_ORDER[m];
                boolean present = base.isColumnPresent(idx);
                if (!present && !isSlotMasked(clearAbsentSlotsMask, idx)) continue;
                if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean()) {
                    return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
                }
                if (mc == null || !targetStillActive.getAsBoolean()) {
                    return CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY;
                }
                int cx = CdnUrlSchema.chunkXFromBase(base.regionX(), idx);
                int cz = CdnUrlSchema.chunkZFromBase(base.regionZ(), idx);
                if (shouldSkipLoadedVanillaChunk(target.level(), cx, cz)) {
                    skippedVanillaLoadedColumns.incrementAndGet();
                    continue;
                }
                if (written > 0 && (written & 7) == 0) {
                    long waited = paceBetweenBaseBatches(capturedEpoch, stillCurrent, targetStillActive);
                    if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean()) {
                        return CdnLodFetcher.IngestOutcome.DROPPED_STALE;
                    }
                    if (!targetStillActive.getAsBoolean()) {
                        return CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY;
                    }
                    // Re-check after pacing: vanilla may have finished loading/lighting this column while stalled.
                    if (waited > 0L && shouldSkipLoadedVanillaChunk(target.level(), cx, cz)) {
                        skippedVanillaLoadedColumns.incrementAndGet();
                        continue;
                    }
                }
                if (!basePrepared) {
                    List<String> dict = base.dictionary();
                    int dictSize = dict.size();
                    usedAsBlock = new boolean[dictSize];
                    usedAsBiome = new boolean[dictSize];
                    markDictionaryRolesForBase(base, usedAsBlock, usedAsBiome);
                    resolvedBlocks = resolveDictionaryBlocks(dict, usedAsBlock);
                    resolvedBiomes = resolveDictionaryBiomesCached(
                            dict, target.biomeRegistry(), target.defaultBiome(), usedAsBiome);

                    // Compute per-slot contentTop ONCE for all candidate slots and snapshot lvl3 masks.
                    contentTopBySlot = new int[V22Codec.COLUMNS_PER_BASE];
                    int minProbeSy = Integer.MAX_VALUE;
                    int maxProbeHi = Integer.MIN_VALUE;
                    for (int slot = 0; slot < V22Codec.COLUMNS_PER_BASE; slot++) {
                        boolean slotPresent = base.isColumnPresent(slot);
                        if (!slotPresent && !isSlotMasked(clearAbsentSlotsMask, slot)) continue;
                        List<V22Codec.EncodedSection> slotSecs =
                                slotPresent ? base.columns()[slot].sections() : List.of();
                        int ct = computeColumnContentTopSectionY(clearLo, clearHi, hasSkyLight, slotSecs);
                        contentTopBySlot[slot] = ct;
                        if (ct < clearHi) {
                            minProbeSy = Math.min(minProbeSy, ct + 1);
                            maxProbeHi = Math.max(maxProbeHi, clearHi);
                        }
                    }
                    lvl3Lookup = (minProbeSy <= maxProbeHi)
                            ? snapshotBaseLvl3Masks(core, target.engine(),
                                    base.regionX(), base.regionZ(), minProbeSy >> 4, maxProbeHi >> 4)
                            : null;
                    basePrepared = true;
                }
                List<V22Codec.EncodedSection> sections =
                        present ? base.columns()[idx].sections() : List.of();
                int contentTop = contentTopBySlot[idx];
                int writeHi = resolveEffectiveWriteHi(
                        clearLo, clearHi, contentTop, lvl3Lookup, (cx >> 3) & 1, (cz >> 3) & 1);
                ColumnWriteResult colOut = writeFullColumnLocked(
                        core, target, capturedEpoch, cx, cz, clearLo, writeHi, hasSkyLight,
                        sections, resolvedBlocks, resolvedBiomes, usedAsBlock, usedAsBiome,
                        regionPreMappedHolder, stillCurrent, recordBounds);
                if (colOut == ColumnWriteResult.VANILLA) {
                    continue;
                }
                if (colOut != ColumnWriteResult.WRITTEN) {
                    return colOut.outcome;
                }
                recordBounds = null; // The first written column recorded the range for the whole base.
                if (colObserver != null) {
                    colObserver.onColumnRangeWritten(cx, cz, clearLo, clearHi, sections);
                }
                written++;
            }
            if (written > 0) {
                ingestedColumns.addAndGet(written);
            }
            return stillCurrent.getAsBoolean()
                    ? CdnLodFetcher.IngestOutcome.APPLIED
                    : CdnLodFetcher.IngestOutcome.DROPPED_STALE;
        } finally {
            releaseVoxyTarget(core, target);
        }
    }

    private CdnLodFetcher.IngestOutcome ingestSingleColumn(
            int capturedEpoch, CdnIdentity expectedIdentity, String dimKey,
            int cx, int cz, V22Codec.ColumnPayload colOrNull, BooleanSupplier stillCurrent) {
        CdnLodFetcher.IngestOutcome preflight = preflightFailureOrNull(capturedEpoch, expectedIdentity, stillCurrent);
        if (preflight != null) return preflight;
        List<V22Codec.EncodedSection> sections = colOrNull == null ? List.of() : colOrNull.sections();
        int[] histBounds = historicalBoundsFor(expectedIdentity, dimKey);
        Function<CdnIdentity, CdnLodFetcher.IngestOutcome> testOverride = this.voxyWriteOverrideForTest;
        if (testOverride != null) {
            if (shouldSkipLoadedVanillaChunk(null, cx, cz)) {
                skippedVanillaLoadedColumns.incrementAndGet();
                return CdnLodFetcher.IngestOutcome.APPLIED;
            }
            int[] testBounds = this.levelSectionBoundsOverrideForTest;
            int lMin = testBounds != null ? testBounds[0] : -4;
            int lMax = testBounds != null ? testBounds[1] : 20;
            int[] clearRange = computeClearSectionRange(
                    colOrNull == null ? lMin : colOrNull.minSectionY(),
                    colOrNull == null ? lMax - 1 : colOrNull.maxSectionY(),
                    lMin, lMax, histBounds);
            recordWrittenBounds(expectedIdentity, dimKey, clearRange[0], clearRange[1]);
            CdnLodFetcher.IngestOutcome over = testOverride.apply(expectedIdentity);
            if (over == CdnLodFetcher.IngestOutcome.APPLIED && stillCurrent.getAsBoolean()) {
                synchronized (columnLock(cx, cz)) {
                    if (skipVanillaColumnUnderLock(null, cx, cz)) {
                        return CdnLodFetcher.IngestOutcome.APPLIED;
                    }
                }
                ColumnWriteObserver colObserver = this.columnWriteObserverForTest;
                if (colObserver != null) {
                    colObserver.onColumnRangeWritten(cx, cz, clearRange[0], clearRange[1], sections);
                }
                ingestedColumns.incrementAndGet();
                return CdnLodFetcher.IngestOutcome.APPLIED;
            }
            return over == null ? CdnLodFetcher.IngestOutcome.DROPPED_STALE : over;
        }

        TargetAcquisition acq = acquireVoxyTarget(capturedEpoch, expectedIdentity, dimKey);
        if (acq.target() == null) {
            return acq.failureOutcome();
        }
        VoxyTarget target = acq.target();
        VoxyCoreHandles core = this.coreHandles;
        try {
            if (shouldSkipLoadedVanillaChunk(target.level(), cx, cz)) {
                skippedVanillaLoadedColumns.incrementAndGet();
                return CdnLodFetcher.IngestOutcome.APPLIED;
            }
            int lMin = target.level().getMinSection();
            int lMax = target.level().getMaxSection();
            int[] clearRange = computeClearSectionRange(
                    colOrNull == null ? lMin : colOrNull.minSectionY(),
                    colOrNull == null ? lMax - 1 : colOrNull.maxSectionY(),
                    lMin, lMax, histBounds);
            int lo = clearRange[0];
            int hi = clearRange[1];
            boolean hasSkyLight = colOrNull == null
                    ? target.level().dimensionType().hasSkyLight()
                    : colOrNull.hasSkyLight();
            int contentTop = computeColumnContentTopSectionY(lo, hi, hasSkyLight, sections);
            IntUnaryOperator lvl3Lookup = (contentTop < hi)
                    ? snapshotBaseLvl3Masks(core, target.engine(),
                            cx >> 4, cz >> 4, (contentTop + 1) >> 4, hi >> 4)
                    : null;
            int writeHi = resolveEffectiveWriteHi(
                    lo, hi, contentTop, lvl3Lookup, (cx >> 3) & 1, (cz >> 3) & 1);
            BlockState[] resolvedBlocks;
            Holder<Biome>[] resolvedBiomes;
            boolean[] usedAsBlock = null;
            boolean[] usedAsBiome = null;
            if (colOrNull == null) {
                resolvedBlocks = new BlockState[0];
                @SuppressWarnings("unchecked")
                Holder<Biome>[] emptyBiomes = (Holder<Biome>[]) new Holder<?>[0];
                resolvedBiomes = emptyBiomes;
            } else {
                List<String> dict = colOrNull.dictionary();
                int dictSize = dict.size();
                usedAsBlock = new boolean[dictSize];
                usedAsBiome = new boolean[dictSize];
                markDictionaryRolesForSections(sections, usedAsBlock, usedAsBiome);
                resolvedBlocks = resolveDictionaryBlocks(dict, usedAsBlock);
                resolvedBiomes = resolveDictionaryBiomesCached(
                        dict, target.biomeRegistry(), target.defaultBiome(), usedAsBiome);
            }
            ColumnWriteResult out = writeFullColumnLocked(
                    core, target, capturedEpoch, cx, cz, lo, writeHi,
                    hasSkyLight, sections, resolvedBlocks, resolvedBiomes, usedAsBlock, usedAsBiome,
                    null, stillCurrent, () -> recordWrittenBounds(expectedIdentity, dimKey, lo, hi));
            if (out == ColumnWriteResult.WRITTEN) {
                ColumnWriteObserver colObserver = this.columnWriteObserverForTest;
                if (colObserver != null) {
                    colObserver.onColumnRangeWritten(cx, cz, lo, hi, sections);
                }
                ingestedColumns.incrementAndGet();
            }
            return out.outcome;
        } finally {
            releaseVoxyTarget(core, target);
        }
    }

    /**
     * Computes the highest sectionY that must be written for this column's own content and top-surface
     * sky lighting in sky-lit dimensions (all encoded sections plus 1 sky-lit air cap section above
     * {@code maxNonAirSy}), clamped to {@code [lo, hi]}. Non-skylight dimensions ({@code hasSkyLight == false})
     * return {@code hi} directly because Voxy initializes unwritten sections to {@code sky=15} rather than
     * {@code sky=0}.
     */
    static int computeColumnContentTopSectionY(
            int lo, int hi, boolean hasSkyLight, List<V22Codec.EncodedSection> sections) {
        if (lo > hi || !hasSkyLight) return hi;
        int maxNonAirSy = findMaxNonAirSectionY(sections);
        int maxEncodedSy = (sections == null || sections.isEmpty())
                ? Integer.MIN_VALUE
                : sections.get(sections.size() - 1).sectionY();
        int needed = lo;
        if (maxEncodedSy != Integer.MIN_VALUE) {
            needed = Math.max(needed, maxEncodedSy);
        }
        if (maxNonAirSy != Integer.MIN_VALUE) {
            needed = (int) Math.max(needed, Math.min((long) hi, (long) maxNonAirSy + 1L));
        }
        return Math.clamp(needed, lo, hi);
    }

    /**
     * Uses Voxy's octree {@code lvl=3} {@code nonEmptyChildren} bitmasks (where each bit covers an
     * {@code 8×8×8} section cube) to skip untouched high-altitude empty sky bands above
     * {@code contentTopSy} while still wiping up to the ceiling of any octant that actually holds
     * existing blocks in Voxy (e.g. demolished sky-towers or shrunk-world leftovers). Falls back to
     * {@code hi} whenever {@code lvl3MaskByBandY16} is unavailable or reports {@code < 0}.
     */
    static int resolveEffectiveWriteHi(
            int lo, int hi, int contentTopSy,
            IntUnaryOperator lvl3MaskByBandY16, int localSubX8, int localSubZ8) {
        if (lo > hi) return hi;
        int clampedContentTop = Math.clamp(contentTopSy, lo, hi);
        if (clampedContentTop >= hi || lvl3MaskByBandY16 == null) {
            return hi;
        }
        int minY8 = (clampedContentTop + 1) >> 3;
        int maxY8 = hi >> 3;
        for (int y8 = maxY8; y8 >= minY8; y8--) {
            int m3 = lvl3MaskByBandY16.applyAsInt(y8 >> 1);
            if (m3 < 0) {
                return hi;
            }
            int childBit = (localSubX8 & 1) | ((y8 & 1) << 2) | ((localSubZ8 & 1) << 1);
            if ((m3 & (1 << childBit)) != 0) {
                return Math.clamp((y8 << 3) + 7, clampedContentTop, hi);
            }
        }
        return clampedContentTop;
    }

    private static IntUnaryOperator snapshotBaseLvl3Masks(
            VoxyCoreHandles core, Object engine, int rx16, int rz16, int minBandY16, int maxBandY16) {
        if (core == null) return null;
        return probeOctreeLvl3Masks(
                core.engineAcquireLvl(),
                core.worldSectionGetNonEmptyChildren(),
                core.worldSectionRelease(),
                engine, rx16, rz16, minBandY16, maxBandY16);
    }

    static IntUnaryOperator probeOctreeLvl3Masks(
            MethodHandle engineAcquireLvl,
            MethodHandle worldSectionGetNonEmptyChildren,
            MethodHandle worldSectionRelease,
            Object engine, int rx16, int rz16, int minBandY16, int maxBandY16) {
        if (engine == null || minBandY16 > maxBandY16
                || engineAcquireLvl == null
                || worldSectionGetNonEmptyChildren == null
                || worldSectionRelease == null) {
            return null;
        }
        int count = maxBandY16 - minBandY16 + 1;
        if (count <= 0 || count > 64) {
            return null;
        }
        int[] masks = new int[count];
        try {
            int cachedBandY32 = Integer.MIN_VALUE;
            int cachedMask4 = 0;
            for (int bandY16 = maxBandY16; bandY16 >= minBandY16; bandY16--) {
                int bandY32 = bandY16 >> 1;
                if (bandY32 != cachedBandY32) {
                    Object sec4 = engineAcquireLvl.invoke(engine, 4, rx16 >> 1, bandY32, rz16 >> 1);
                    if (sec4 == null) return null;
                    try {
                        cachedMask4 = ((byte) worldSectionGetNonEmptyChildren.invoke(sec4)) & 0xFF;
                    } finally {
                        worldSectionRelease.invoke(sec4);
                    }
                    cachedBandY32 = bandY32;
                }
                int childBit16 = (rx16 & 1) | ((bandY16 & 1) << 2) | ((rz16 & 1) << 1);
                if ((cachedMask4 & (1 << childBit16)) == 0) {
                    masks[bandY16 - minBandY16] = 0;
                } else {
                    Object sec3 = engineAcquireLvl.invoke(engine, 3, rx16, bandY16, rz16);
                    if (sec3 == null) return null;
                    try {
                        masks[bandY16 - minBandY16] =
                                ((byte) worldSectionGetNonEmptyChildren.invoke(sec3)) & 0xFF;
                    } finally {
                        worldSectionRelease.invoke(sec3);
                    }
                }
            }
            return bandY16 -> (bandY16 >= minBandY16 && bandY16 <= maxBandY16)
                    ? masks[bandY16 - minBandY16] : -1;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void parkNanos(long nanos) {
        if (nanos <= 0L) return;
        pacingNanos.addAndGet(nanos);
        java.util.function.LongConsumer hook = this.parkNanosForTest;
        if (hook != null) {
            hook.accept(nanos);
        } else {
            LockSupport.parkNanos(nanos);
        }
    }

    private static boolean isVoxyTargetActive(VoxyCoreHandles core, VoxyTarget target) {
        if (VoxyVelocityLifecycleBridge.isTransitionBarrierActive()) {
            return false;
        }
        if (VoxyVelocityLifecycleBridge.lifecycleEpoch() != target.lifecycleEpoch()) {
            return false;
        }
        if (target.expectedVoxyDirName() != null
                && !VoxyVelocityLifecycleBridge.isInstanceAlignedWithDirName(
                        target.instance(), target.expectedVoxyDirName())) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level != target.level()) {
            return false;
        }
        try {
            if (core.voxyGetInstance().invoke() != target.instance()) {
                return false;
            }
            return (boolean) core.engineIsLive().invoke(target.engine());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Paces mid-Base ingestion between 8-column batches when Voxy queues cross soft or hard caps:
     * <ul>
     *   <li>Below soft cap: zero overhead;</li>
     *   <li>Soft cap..hard cap: single 1.5 ms yield;</li>
     *   <li>At/above hard cap: short 2 ms slices up to {@link #VOXY_HARD_CAP_MAX_WAIT_NANOS} (50 ms),
     *       aborting immediately once queues recover or on shutdown/instance-swap/epoch/stale cancellation.</li>
     * </ul>
     */
    long paceBetweenBaseBatches(int capturedEpoch, BooleanSupplier stillCurrent) {
        return paceBetweenBaseBatches(capturedEpoch, stillCurrent, null);
    }

    long paceBetweenBaseBatches(
            int capturedEpoch, BooleanSupplier stillCurrent, BooleanSupplier targetStillActive) {
        if (closed.get() || capturedEpoch != epochSupplier.getAsInt()
                || (stillCurrent != null && !stillCurrent.getAsBoolean())
                || VoxyVelocityLifecycleBridge.isTransitionBarrierActive()
                || (targetStillActive != null && !targetStillActive.getAsBoolean())) {
            return 0L;
        }
        if (!isAboveVoxySoftCap()) {
            return 0L;
        }
        if (isUnderVoxyHardCap()) {
            parkNanos(VOXY_SOFT_CAP_YIELD_NANOS);
            return VOXY_SOFT_CAP_YIELD_NANOS;
        }
        long waited = 0L;
        while (waited < VOXY_HARD_CAP_MAX_WAIT_NANOS
                && !closed.get()
                && capturedEpoch == epochSupplier.getAsInt()
                && (stillCurrent == null || stillCurrent.getAsBoolean())
                && !VoxyVelocityLifecycleBridge.isTransitionBarrierActive()
                && (targetStillActive == null || targetStillActive.getAsBoolean())
                && !isUnderVoxyHardCap()) {
            long slice = Math.min(VOXY_HARD_CAP_SLICE_NANOS, VOXY_HARD_CAP_MAX_WAIT_NANOS - waited);
            parkNanos(slice);
            waited += slice;
        }
        return waited;
    }

    Object acquireSkyLitAirSection(VoxyCoreHandles core) throws Throwable {
        if (core.voxelizedSetNonAirCount() == null || core.voxelizedGetSectionArray() == null) {
            return acquireZeroSection(core);
        }
        Object template = threadLocalSkyLitAirSection.get();
        if (template == null) {
            template = fillSkyLitAirVoxelized(core, core.voxelizedCreateEmpty().invoke());
            threadLocalSkyLitAirSection.set(template);
        }
        return template;
    }

    Object acquireZeroSection(VoxyCoreHandles core) throws Throwable {
        Object template = threadLocalZeroSection.get();
        if (template == null) {
            template = core.voxelizedZero().invoke(core.voxelizedCreateEmpty().invoke());
            threadLocalZeroSection.set(template);
        }
        return template;
    }

    static boolean isUniformSectionEligibleForFastFill(
            V22Codec.EncodedSection enc, int blClass, int slClass) {
        return enc != null
                && enc.blockBitsPerEntry() == 0
                && enc.biomeBitsPerEntry() == 0
                && blClass == V22Codec.LIGHT_ALL_ZERO
                && (slClass == V22Codec.LIGHT_ALL_ZERO || slClass == V22Codec.LIGHT_UNIFORM_FULL_2048);
    }

    private enum ColumnWriteResult {
        WRITTEN(CdnLodFetcher.IngestOutcome.APPLIED),
        VANILLA(CdnLodFetcher.IngestOutcome.APPLIED),
        STALE(CdnLodFetcher.IngestOutcome.DROPPED_STALE),
        RETRY(CdnLodFetcher.IngestOutcome.RETRYABLE_NOT_READY);

        final CdnLodFetcher.IngestOutcome outcome;

        ColumnWriteResult(CdnLodFetcher.IngestOutcome outcome) {
            this.outcome = outcome;
        }
    }

    Object columnLock(int cx, int cz) {
        return columnLocks[columnStripe(cx, cz)];
    }

    private boolean skipVanillaColumnUnderLock(ClientLevel level, int cx, int cz) {
        if (!shouldSkipLoadedVanillaChunk(level, cx, cz)) {
            return false;
        }
        skippedVanillaLoadedColumns.incrementAndGet();
        return true;
    }

    private ColumnWriteResult writeFullColumnLocked(
            VoxyCoreHandles core,
            VoxyTarget target,
            int capturedEpoch,
            int cx,
            int cz,
            int lo,
            int hi,
            boolean hasSkyLight,
            List<V22Codec.EncodedSection> sections,
            BlockState[] resolvedBlocks,
            Holder<Biome>[] resolvedBiomes,
            boolean[] usedAsBlock,
            boolean[] usedAsBiome,
            PreMappedDictionary[] regionPreMappedHolder,
            BooleanSupplier stillCurrent,
            Runnable recordBounds) {
        Object lock = columnLock(cx, cz);
        synchronized (lock) {
            if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean()) {
                return ColumnWriteResult.STALE;
            }
            if (!isVoxyTargetActive(core, target)) {
                return ColumnWriteResult.RETRY;
            }
            if (skipVanillaColumnUnderLock(target.level(), cx, cz)) {
                return ColumnWriteResult.VANILLA;
            }
            if (recordBounds != null) recordBounds.run();
            int maxNonAirSy = findMaxNonAirSectionY(sections);
            // C-P1-6: Iterate bottom-up (lo -> hi) so content sections populate BEFORE upper solid sections
            // are cleared to air; mid-column cancellation never leaves a dark air shaft or prematurely clears
            // top-of-column octree nonEmptyChildren bits!
            int cursor = 0;
            int nSec = sections.size();
            while (cursor < nSec && sections.get(cursor).sectionY() < lo) {
                cursor++;
            }
            try {
                IdMap<Holder<Biome>> biomeIdMap = null;
                BooleanSupplier targetStillActive = () -> isVoxyTargetActive(core, target);
                PreMappedDictionary localMappedDict =
                        regionPreMappedHolder != null ? regionPreMappedHolder[0] : null;
                boolean directCapable = core.directMapper() != null
                        && core.voxelizedSetNonAirCount() != null
                        && core.voxelizedGetSectionArray() != null
                        && resolvedBlocks.length > 0;

                for (int sy = lo; sy <= hi; sy++) {
                    if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean()) {
                        return ColumnWriteResult.STALE;
                    }
                    if (!isVoxyTargetActive(core, target)) {
                        return ColumnWriteResult.RETRY;
                    }
                    while (cursor < nSec && sections.get(cursor).sectionY() < sy) {
                        cursor++;
                    }
                    V22Codec.EncodedSection enc =
                            (cursor < nSec && sections.get(cursor).sectionY() == sy)
                                    ? sections.get(cursor++)
                                    : null;
                    if (enc == null) {
                        Object template = (hasSkyLight && (maxNonAirSy == Integer.MIN_VALUE || sy > maxNonAirSy))
                                ? acquireSkyLitAirSection(core)
                                : acquireZeroSection(core);
                        core.voxelizedSetPos().invoke(template, cx, sy, cz);
                        core.worldUpdaterInsert().invoke(target.engine(), template);
                        continue;
                    }
                    // Single-pass 8-byte-stride light classification per section (zero redundant 2KB scans).
                    int blClass = V22Codec.classifyLightArray(enc.blockLight());
                    int slClass = V22Codec.classifyLightArray(enc.skyLight());
                    boolean blEmpty = (blClass == V22Codec.LIGHT_ALL_ZERO);
                    boolean slEmpty = (slClass == V22Codec.LIGHT_ALL_ZERO);
                    if (shouldWriteSkyLitAirClassified(hasSkyLight, sy, maxNonAirSy, enc, blClass, slClass)) {
                        Object skyLit = acquireSkyLitAirSection(core);
                        core.voxelizedSetPos().invoke(skyLit, cx, sy, cz);
                        core.worldUpdaterInsert().invoke(target.engine(), skyLit);
                        continue;
                    }
                    if (enc.nonEmptyBlockCount() == 0 && blEmpty && slEmpty) {
                        Object zeroed = acquireZeroSection(core);
                        core.voxelizedSetPos().invoke(zeroed, cx, sy, cz);
                        core.worldUpdaterInsert().invoke(target.engine(), zeroed);
                        continue;
                    }
                    Object vs = acquireVoxelizedSection(core);
                    core.voxelizedSetPos().invoke(vs, cx, sy, cz);
                    Object converted = null;
                    int directAttempt = directCapable ? beginDirectSectionAttempt() : DIRECT_ATTEMPT_FALLBACK;
                    if (directAttempt != DIRECT_ATTEMPT_FALLBACK) {
                        boolean claimedUniformMipVerify = false;
                        boolean directReady = false;
                        try {
                            DirectMapperHandles dm = core.directMapper();
                            if (localMappedDict == null) {
                                localMappedDict = preMapDictionary(
                                        dm, target.mapper(), resolvedBlocks, resolvedBiomes, target.defaultBiome(),
                                        usedAsBlock, usedAsBiome);
                                if (regionPreMappedHolder != null) {
                                    regionPreMappedHolder[0] = localMappedDict;
                                }
                            }
                            long[] dstArr = (long[]) core.voxelizedGetSectionArray().invokeExact(vs);
                            if (directAttempt == DIRECT_ATTEMPT_FAST_OK
                                    && isUniformSectionEligibleForFastFill(enc, blClass, slClass)) {
                                int airId = localMappedDict.airMapperId();
                                int uniformBlockId = firstMappedId(
                                        enc.blockPaletteDictIndices(), localMappedDict.blockIds(), airId);
                                int uniformBiomeId = firstMappedId(enc.biomePaletteDictIndices(),
                                        localMappedDict.biomeIds(), localMappedDict.defaultBiomeMapperId());
                                byte uniformLight = (slClass == V22Codec.LIGHT_UNIFORM_FULL_2048)
                                        ? (byte) 0x0F : (byte) 0x00;
                                long mappedId = composeDirectId(
                                        dm, uniformLight, uniformBlockId, uniformBiomeId, airId);
                                int nonAir = (uniformBlockId != airId) ? 4096 : 0;
                                core.voxelizedSetNonAirCount().invokeExact(vs, nonAir);
                                boolean canSkipMip = nonAir == 4096
                                        && dstArr.length == VOXY_VOXELIZED_SECTION_TOTAL_LONGS;
                                int mipState = uniformMipSkipState.get();
                                if (canSkipMip && mipState == DIRECT_VERIFY_OK) {
                                    Arrays.fill(dstArr, mappedId);
                                    directReady = true;
                                } else if (canSkipMip && mipState == DIRECT_VERIFY_UNTESTED
                                        && uniformMipSkipState.compareAndSet(
                                                DIRECT_VERIFY_UNTESTED, DIRECT_VERIFY_IN_PROGRESS)) {
                                    claimedUniformMipVerify = true;
                                    Arrays.fill(dstArr, mappedId);
                                    if (biomeIdMap == null) {
                                        biomeIdMap = target.biomeRegistry().asHolderIdMap();
                                    }
                                    Object canary = core.voxelizedCreateEmpty().invoke();
                                    core.voxelizedSetPos().invoke(canary, cx, sy, cz);
                                    converted = convertSection(core, target, canary, enc,
                                            resolvedBlocks, resolvedBiomes, biomeIdMap, blEmpty, slEmpty);
                                    core.mipSection().invoke(converted, target.mapper());
                                    if (!targetStillActive.getAsBoolean()) {
                                        uniformMipSkipState.compareAndSet(DIRECT_VERIFY_IN_PROGRESS, DIRECT_VERIFY_UNTESTED);
                                        return ColumnWriteResult.RETRY;
                                    }
                                    long[] reference = (long[]) core.voxelizedGetSectionArray().invokeExact(converted);
                                    directReady = uniformMipMatchesNative(dstArr, nonAir, reference,
                                            readNonAirCount(core, converted));
                                    uniformMipSkipState.compareAndSet(DIRECT_VERIFY_IN_PROGRESS,
                                            directReady ? DIRECT_VERIFY_OK : DIRECT_VERIFY_DISABLED);
                                    claimedUniformMipVerify = false;
                                } else if (!canSkipMip) {
                                    // Uniform air is ineligible for mip skipping but retains its native-mip path.
                                    Arrays.fill(dstArr, 0, 4096, mappedId);
                                    core.mipSection().invoke(vs, target.mapper());
                                    directReady = true;
                                }
                                // A solid candidate without a verified full match uses native convert + mip.
                            } else {
                                int nonAir = fillSectionArrayDirect(
                                        dstArr, enc, localMappedDict.blockIds(),
                                        localMappedDict.fallbackStoneMapperId(), localMappedDict.airMapperId(),
                                        localMappedDict.biomeIds(), localMappedDict.defaultBiomeMapperId(),
                                        dm.idComposer(), dm.standardBitLayoutVerified());
                                core.voxelizedSetNonAirCount().invokeExact(vs, nonAir);
                                DirectCanaryResult canaryResult = DirectCanaryResult.MATCH;
                                if (directAttempt == DIRECT_ATTEMPT_CLAIMED_CANARY) {
                                    if (biomeIdMap == null) {
                                        biomeIdMap = target.biomeRegistry().asHolderIdMap();
                                    }
                                    Object canary = acquireVoxelizedSection(core, threadLocalCanarySection);
                                    core.voxelizedSetPos().invoke(canary, cx, sy, cz);
                                    IdMap<Holder<Biome>> canaryBiomeIds = biomeIdMap;
                                    canaryResult = compareDirectCanary(targetStillActive, () -> verifyDirectAgainstConvertOnce(
                                            core, target, canary, enc, resolvedBlocks, resolvedBiomes, canaryBiomeIds,
                                            blEmpty, slEmpty, dstArr, nonAir));
                                }
                                if (canaryResult == DirectCanaryResult.MATCH) {
                                    core.mipSection().invoke(vs, target.mapper());
                                }
                                if (canaryResult == DirectCanaryResult.RETIRED || !targetStillActive.getAsBoolean()) {
                                    releaseDirectCanary(directAttempt);
                                    return ColumnWriteResult.RETRY;
                                }
                                if (canaryResult == DirectCanaryResult.TRANSIENT_FAILURE) {
                                    releaseDirectCanary(directAttempt);
                                } else {
                                    directReady = finishDirectSectionAttempt(
                                            directAttempt, canaryResult == DirectCanaryResult.MATCH);
                                }
                            }
                        } catch (Throwable directFailure) {
                            if (claimedUniformMipVerify) {
                                uniformMipSkipState.compareAndSet(DIRECT_VERIFY_IN_PROGRESS, DIRECT_VERIFY_UNTESTED);
                            }
                            releaseDirectCanary(directAttempt);
                            if (!targetStillActive.getAsBoolean()) {
                                return ColumnWriteResult.RETRY;
                            }
                            converted = null; // Transient conversion/mip failure: try the normal path.
                        }
                        if (directReady && canCommitDirectSection(targetStillActive)) {
                            core.worldUpdaterInsert().invoke(target.engine(), vs);
                            continue;
                        }
                    }
                    if (!targetStillActive.getAsBoolean()) {
                        return ColumnWriteResult.RETRY;
                    }
                    if (converted == null) {
                        if (biomeIdMap == null) {
                            biomeIdMap = target.biomeRegistry().asHolderIdMap();
                        }
                        converted = convertSection(core, target, vs, enc,
                                resolvedBlocks, resolvedBiomes, biomeIdMap, blEmpty, slEmpty);
                        core.mipSection().invoke(converted, target.mapper());
                    }
                    if (!targetStillActive.getAsBoolean()) {
                        return ColumnWriteResult.RETRY;
                    }
                    core.worldUpdaterInsert().invoke(target.engine(), converted);
                }
                if (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean()) {
                    return ColumnWriteResult.STALE;
                }
                return isVoxyTargetActive(core, target)
                        ? ColumnWriteResult.WRITTEN
                        : ColumnWriteResult.RETRY;
            } catch (Throwable t) {
                LSSLogger.warn("vss-mctg: v22 Voxy ingest error at c(" + cx + "," + cz + "): " + t.getMessage());
                return (closed.get() || capturedEpoch != epochSupplier.getAsInt() || !stillCurrent.getAsBoolean())
                        ? ColumnWriteResult.STALE
                        : ColumnWriteResult.RETRY;
            }
        }
    }

    private static int firstMappedId(int[] palette, int[] ids, int fallback) {
        if (palette == null || palette.length == 0 || palette[0] < 0 || palette[0] >= ids.length) {
            return fallback;
        }
        return ids[palette[0]];
    }

    private static Integer readNonAirCount(VoxyCoreHandles core, Object section) throws Throwable {
        if (core.voxelizedGetNonAirCount() == null) {
            return null;
        }
        return (int) core.voxelizedGetNonAirCount().invokeExact(section);
    }

    static boolean uniformMipMatchesNative(
            long[] candidate, int nonAirCount, long[] reference, Integer referenceNonAirCount) {
        return candidate.length == VOXY_VOXELIZED_SECTION_TOTAL_LONGS
                && reference.length == VOXY_VOXELIZED_SECTION_TOTAL_LONGS
                && (referenceNonAirCount == null || nonAirCount == referenceNonAirCount)
                && Arrays.equals(candidate, reference);
    }

    Object acquireVoxelizedSection(VoxyCoreHandles core) throws Throwable {
        return acquireVoxelizedSection(core, threadLocalVoxelizedSection);
    }

    private static Object acquireVoxelizedSection(VoxyCoreHandles core, ThreadLocal<Object> scratch) throws Throwable {
        Object section = scratch.get();
        if (section == null) {
            section = core.voxelizedCreateEmpty().invoke();
            scratch.set(section);
        }
        return section;
    }

    private boolean verifyDirectAgainstConvertOnce(
            VoxyCoreHandles core, VoxyTarget target, Object canary, V22Codec.EncodedSection enc,
            BlockState[] resolvedBlocks, Holder<Biome>[] resolvedBiomes, IdMap<Holder<Biome>> biomeIdMap,
            boolean blEmpty, boolean slEmpty, long[] directArr, int nonAirCount) throws Throwable {
        Object converted = convertSection(core, target, canary, enc,
                resolvedBlocks, resolvedBiomes, biomeIdMap, blEmpty, slEmpty);
        long[] reference = (long[]) core.voxelizedGetSectionArray().invokeExact(converted);
        Integer referenceNonAir = readNonAirCount(core, converted);
        return directArr.length >= 4096 && reference.length >= 4096
                && Arrays.equals(directArr, 0, 4096, reference, 0, 4096)
                && (referenceNonAir == null || nonAirCount == referenceNonAir);
    }

    private Object convertSection(
            VoxyCoreHandles core, VoxyTarget target, Object section, V22Codec.EncodedSection enc,
            BlockState[] resolvedBlocks, Holder<Biome>[] resolvedBiomes, IdMap<Holder<Biome>> biomeIdMap,
            boolean blEmpty, boolean slEmpty) throws Throwable {
        DataLayer bl = !blEmpty && enc.blockLight() != null ? new DataLayer(enc.blockLight()) : null;
        DataLayer sl = !slEmpty && enc.skyLight() != null ? new DataLayer(enc.skyLight()) : null;
        PalettedContainer<BlockState> blocks = buildBlockContainer(enc, resolvedBlocks);
        PalettedContainer<Holder<Biome>> biomes = buildBiomeContainer(
                enc, resolvedBiomes, biomeIdMap, target.defaultBiome());
        LightSupplierBinding lightBinding = acquireLightBinding(core);
        lightBinding.helper().set(bl, sl);
        try {
            return core.convertSection().invoke(section, target.mapper(), blocks, biomes, lightBinding.proxy());
        } finally {
            lightBinding.helper().clear();
        }
    }

    static long composeStandardVoxyId(byte light, int blockId, int biomeId) {
        long lightBits = Byte.toUnsignedLong(light) << 56;
        if (blockId == 0) {
            return lightBits;
        }
        return lightBits
                | (Integer.toUnsignedLong(biomeId) << 47)
                | (Integer.toUnsignedLong(blockId) << 27);
    }

    private static long composeDirectId(
            DirectMapperHandles dm, byte light, int blockId, int biomeId, int airId) throws Throwable {
        if (dm.standardBitLayoutVerified()
                && airId == 0
                && (blockId & ~VOXY_STD_MAX_BLOCK_ID) == 0
                && (biomeId & ~VOXY_STD_MAX_BIOME_ID) == 0) {
            return composeStandardVoxyId(light, blockId, biomeId);
        }
        return dm.idComposer().compose(light, blockId, biomeId);
    }

    /**
     * Zero-{@code PalettedContainer} / zero-{@code DataLayer} direct {@code lvl=0} section filler (C-P2-1):
     * unpacks 4096 block palette entries, 64 biome palette entries, and 2048-byte light nibble arrays directly
     * into {@code dstSection[0..4095]} and returns {@code lvl0NonAirCount}.
     */
    static int fillSectionArrayDirect(
            long[] dstSection,
            V22Codec.EncodedSection enc,
            int[] dictBlockIds,
            int fallbackStoneBlockId,
            int airBlockId,
            int[] dictBiomeIds,
            int defaultBiomeId,
            DirectIdComposer composer) throws Throwable {
        return fillSectionArrayDirect(
                dstSection, enc, dictBlockIds, fallbackStoneBlockId, airBlockId,
                dictBiomeIds, defaultBiomeId, composer, false);
    }

    static int fillSectionArrayDirect(
            long[] dstSection,
            V22Codec.EncodedSection enc,
            int[] dictBlockIds,
            int fallbackStoneBlockId,
            int airBlockId,
            int[] dictBiomeIds,
            int defaultBiomeId,
            DirectIdComposer composer,
            boolean standardBitLayoutVerified) throws Throwable {
        if (dstSection == null || dstSection.length < 4096) {
            throw new IllegalArgumentException("dstSection must hold at least 4096 entries");
        }
        DirectFillScratch scratch = DIRECT_FILL_SCRATCH.get();
        boolean uniformBiome = (enc.biomeBitsPerEntry() == 0);
        int uniformBiomeId = defaultBiomeId;
        int[] biomeGrid64 = scratch.biomeIds64;
        boolean biomesInStdRange = true;
        if (uniformBiome) {
            int[] bPal = enc.biomePaletteDictIndices();
            if (bPal != null && bPal.length > 0 && bPal[0] >= 0 && bPal[0] < dictBiomeIds.length) {
                uniformBiomeId = dictBiomeIds[bPal[0]];
            }
            biomesInStdRange = (uniformBiomeId & ~VOXY_STD_MAX_BIOME_ID) == 0;
        } else {
            biomesInStdRange = unpackBiomeIds64Into(
                    biomeGrid64,
                    enc.biomeBitsPerEntry(),
                    enc.biomePaletteDictIndices(),
                    enc.biomeStorageLongs(),
                    dictBiomeIds,
                    defaultBiomeId);
        }

        byte[] rawBl = enc.blockLight();
        byte[] rawSl = enc.skyLight();
        boolean hasBl = rawBl != null && rawBl.length >= 2048;
        boolean hasSl = rawSl != null && rawSl.length >= 2048;

        int blockBits = enc.blockBitsPerEntry();
        int[] blockPal = enc.blockPaletteDictIndices();
        long[] blockLongs = enc.blockStorageLongs();

        if (blockBits == 0) {
            int uniformBlockId = (blockPal.length > 0 && blockPal[0] >= 0 && blockPal[0] < dictBlockIds.length)
                    ? dictBlockIds[blockPal[0]]
                    : airBlockId;
            boolean isNonAir = uniformBlockId != airBlockId;
            boolean useStd = standardBitLayoutVerified
                    && airBlockId == 0
                    && biomesInStdRange
                    && (uniformBlockId & ~VOXY_STD_MAX_BLOCK_ID) == 0;
            if (useStd) {
                if (uniformBlockId == 0) {
                    fillUniformAirWithLightStd(dstSection, rawBl, hasBl, rawSl, hasSl);
                } else if (uniformBiome) {
                    long bb = (((long) uniformBiomeId) << 47) | (((long) uniformBlockId) << 27);
                    fillUniformBlockUniformBiomeStd(dstSection, bb, rawBl, hasBl, rawSl, hasSl);
                } else {
                    long blockShifted = ((long) uniformBlockId) << 27;
                    long[] biomeShifted = scratch.biomeShifted64;
                    for (int i = 0; i < 64; i++) {
                        biomeShifted[i] = (((long) biomeGrid64[i]) << 47) | blockShifted;
                    }
                    fillUniformBlockMultiBiomeStd(dstSection, biomeShifted, rawBl, hasBl, rawSl, hasSl);
                }
            } else if (uniformBiome) {
                for (int idx = 0; idx < 4096; idx++) {
                    byte light = readPackedLightByte(rawBl, hasBl, rawSl, hasSl, idx);
                    dstSection[idx] = composer.compose(light, uniformBlockId, uniformBiomeId);
                }
            } else {
                for (int idx = 0; idx < 4096; idx++) {
                    int biomeId = biomeGrid64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)];
                    byte light = readPackedLightByte(rawBl, hasBl, rawSl, hasSl, idx);
                    dstSection[idx] = composer.compose(light, uniformBlockId, biomeId);
                }
            }
            return isNonAir ? 4096 : 0;
        }

        if (blockBits < 0 || blockBits > 64) {
            throw new IllegalArgumentException("Invalid blockBitsPerEntry: " + blockBits);
        }
        int valuesPerLong = 64 / blockBits;
        int expectedLongs = (4096 + valuesPerLong - 1) / valuesPerLong;
        if (blockLongs == null || blockLongs.length != expectedLongs) {
            throw new IllegalArgumentException("Invalid blockStorageLongs length");
        }
        int palLen = blockPal.length;
        scratch.ensureLocalPaletteCapacity(palLen);
        int[] localBlockIds = scratch.localBlockIds;
        boolean blocksInStdRange = (fallbackStoneBlockId & ~VOXY_STD_MAX_BLOCK_ID) == 0;
        for (int p = 0; p < palLen; p++) {
            int dIdx = blockPal[p];
            int bid = (dIdx >= 0 && dIdx < dictBlockIds.length) ? dictBlockIds[dIdx] : fallbackStoneBlockId;
            localBlockIds[p] = bid;
            if ((bid & ~VOXY_STD_MAX_BLOCK_ID) != 0) {
                blocksInStdRange = false;
            }
        }
        long mask = blockBits == 64 ? -1L : ((1L << blockBits) - 1L);
        boolean useStd = standardBitLayoutVerified && airBlockId == 0 && blocksInStdRange && biomesInStdRange;
        if (useStd) {
            long[] localBlockShifted = scratch.localBlockShifted;
            for (int p = 0; p < palLen; p++) {
                int bid = localBlockIds[p];
                localBlockShifted[p] = bid == 0 ? 0L : (((long) bid) << 27);
            }
            long fallbackShifted = fallbackStoneBlockId == 0 ? 0L : (((long) fallbackStoneBlockId) << 27);
            if (uniformBiome) {
                long uBiomeBits = ((long) uniformBiomeId) << 47;
                return fillPalettedUniformBiomeStd(
                        dstSection, blockLongs, expectedLongs, valuesPerLong, blockBits, mask,
                        localBlockShifted, palLen, fallbackShifted, uBiomeBits,
                        rawBl, hasBl, rawSl, hasSl);
            }
            long[] biomeShifted = scratch.biomeShifted64;
            for (int i = 0; i < 64; i++) {
                biomeShifted[i] = ((long) biomeGrid64[i]) << 47;
            }
            return fillPalettedMultiBiomeStd(
                    dstSection, blockLongs, expectedLongs, valuesPerLong, blockBits, mask,
                    localBlockShifted, palLen, fallbackShifted, biomeShifted,
                    rawBl, hasBl, rawSl, hasSl);
        }

        int nonAir = 0;
        int idx = 0;
        for (int w = 0; w < expectedLongs; w++) {
            long word = blockLongs[w];
            int limit = Math.min(valuesPerLong, 4096 - idx);
            for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                int pIdx = (int) (word & mask);
                int blockId = (pIdx >= 0 && pIdx < palLen) ? localBlockIds[pIdx] : fallbackStoneBlockId;
                if (blockId != airBlockId) {
                    nonAir++;
                }
                int biomeId = uniformBiome
                        ? uniformBiomeId
                        : biomeGrid64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)];
                byte light = readPackedLightByte(rawBl, hasBl, rawSl, hasSl, idx);
                dstSection[idx] = composer.compose(light, blockId, biomeId);
            }
        }
        return nonAir;
    }

    private static void fillUniformAirWithLightStd(
            long[] dst, byte[] rawBl, boolean hasBl, byte[] rawSl, boolean hasSl) {
        if (!hasBl && !hasSl) {
            Arrays.fill(dst, 0, 4096, 0L);
        } else if (!hasBl) {
            for (int i = 0; i < 2048; i++) {
                int s = rawSl[i] & 0xFF;
                int base = i << 1;
                dst[base] = ((long) (s & 0x0F)) << 56;
                dst[base + 1] = ((long) (s >>> 4)) << 56;
            }
        } else if (!hasSl) {
            for (int i = 0; i < 2048; i++) {
                int b = rawBl[i] & 0xFF;
                int base = i << 1;
                dst[base] = ((long) ((b & 0x0F) << 4)) << 56;
                dst[base + 1] = ((long) (b & 0xF0)) << 56;
            }
        } else {
            for (int i = 0; i < 2048; i++) {
                int b = rawBl[i] & 0xFF;
                int s = rawSl[i] & 0xFF;
                int base = i << 1;
                dst[base] = ((long) ((s & 0x0F) | ((b & 0x0F) << 4))) << 56;
                dst[base + 1] = ((long) ((s >>> 4) | (b & 0xF0))) << 56;
            }
        }
    }

    private static void fillUniformBlockUniformBiomeStd(
            long[] dst, long blockBiomeBits, byte[] rawBl, boolean hasBl, byte[] rawSl, boolean hasSl) {
        if (!hasBl && !hasSl) {
            Arrays.fill(dst, 0, 4096, blockBiomeBits);
        } else if (!hasBl) {
            for (int i = 0; i < 2048; i++) {
                int s = rawSl[i] & 0xFF;
                int base = i << 1;
                dst[base] = blockBiomeBits | (((long) (s & 0x0F)) << 56);
                dst[base + 1] = blockBiomeBits | (((long) (s >>> 4)) << 56);
            }
        } else if (!hasSl) {
            for (int i = 0; i < 2048; i++) {
                int b = rawBl[i] & 0xFF;
                int base = i << 1;
                dst[base] = blockBiomeBits | (((long) ((b & 0x0F) << 4)) << 56);
                dst[base + 1] = blockBiomeBits | (((long) (b & 0xF0)) << 56);
            }
        } else {
            for (int i = 0; i < 2048; i++) {
                int b = rawBl[i] & 0xFF;
                int s = rawSl[i] & 0xFF;
                int base = i << 1;
                dst[base] = blockBiomeBits | (((long) ((s & 0x0F) | ((b & 0x0F) << 4))) << 56);
                dst[base + 1] = blockBiomeBits | (((long) ((s >>> 4) | (b & 0xF0))) << 56);
            }
        }
    }

    private static void fillUniformBlockMultiBiomeStd(
            long[] dst, long[] blockBiomeShifted64, byte[] rawBl, boolean hasBl, byte[] rawSl, boolean hasSl) {
        if (!hasBl && !hasSl) {
            for (int idx = 0; idx < 4096; idx++) {
                dst[idx] = blockBiomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)];
            }
        } else if (!hasBl) {
            for (int idx = 0; idx < 4096; idx++) {
                int s = rawSl[idx >> 1] & 0xFF;
                int sky = (idx & 1) == 0 ? (s & 0x0F) : (s >>> 4);
                dst[idx] = blockBiomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)]
                        | (((long) sky) << 56);
            }
        } else if (!hasSl) {
            for (int idx = 0; idx < 4096; idx++) {
                int b = rawBl[idx >> 1] & 0xFF;
                int blk = (idx & 1) == 0 ? ((b & 0x0F) << 4) : (b & 0xF0);
                dst[idx] = blockBiomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)]
                        | (((long) blk) << 56);
            }
        } else {
            for (int idx = 0; idx < 4096; idx++) {
                int half = idx >> 1;
                int b = rawBl[half] & 0xFF;
                int s = rawSl[half] & 0xFF;
                int light = (idx & 1) == 0
                        ? ((s & 0x0F) | ((b & 0x0F) << 4))
                        : ((s >>> 4) | (b & 0xF0));
                dst[idx] = blockBiomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)]
                        | (((long) light) << 56);
            }
        }
    }

    private static int fillPalettedUniformBiomeStd(
            long[] dst, long[] blockLongs, int expectedLongs, int valuesPerLong, int blockBits, long mask,
            long[] localBlockShifted, int palLen, long fallbackShifted, long uBiomeBits,
            byte[] rawBl, boolean hasBl, byte[] rawSl, boolean hasSl) {
        int nonAir = 0;
        int idx = 0;
        if (!hasBl && !hasSl) {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = uBiomeBits | blkBits;
                    } else {
                        dst[idx] = 0L;
                    }
                }
            }
        } else if (!hasBl) {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    int s = rawSl[idx >> 1] & 0xFF;
                    long lightBits = ((long) ((idx & 1) == 0 ? (s & 0x0F) : (s >>> 4))) << 56;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = lightBits | uBiomeBits | blkBits;
                    } else {
                        dst[idx] = lightBits;
                    }
                }
            }
        } else if (!hasSl) {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    int b = rawBl[idx >> 1] & 0xFF;
                    long lightBits = ((long) ((idx & 1) == 0 ? ((b & 0x0F) << 4) : (b & 0xF0))) << 56;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = lightBits | uBiomeBits | blkBits;
                    } else {
                        dst[idx] = lightBits;
                    }
                }
            }
        } else {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    int half = idx >> 1;
                    int b = rawBl[half] & 0xFF;
                    int s = rawSl[half] & 0xFF;
                    long lightBits = ((long) ((idx & 1) == 0
                            ? ((s & 0x0F) | ((b & 0x0F) << 4))
                            : ((s >>> 4) | (b & 0xF0)))) << 56;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = lightBits | uBiomeBits | blkBits;
                    } else {
                        dst[idx] = lightBits;
                    }
                }
            }
        }
        return nonAir;
    }

    private static int fillPalettedMultiBiomeStd(
            long[] dst, long[] blockLongs, int expectedLongs, int valuesPerLong, int blockBits, long mask,
            long[] localBlockShifted, int palLen, long fallbackShifted, long[] biomeShifted64,
            byte[] rawBl, boolean hasBl, byte[] rawSl, boolean hasSl) {
        int nonAir = 0;
        int idx = 0;
        if (!hasBl && !hasSl) {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = biomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)] | blkBits;
                    } else {
                        dst[idx] = 0L;
                    }
                }
            }
        } else if (!hasBl) {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    int s = rawSl[idx >> 1] & 0xFF;
                    long lightBits = ((long) ((idx & 1) == 0 ? (s & 0x0F) : (s >>> 4))) << 56;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = lightBits
                                | biomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)]
                                | blkBits;
                    } else {
                        dst[idx] = lightBits;
                    }
                }
            }
        } else if (!hasSl) {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    int b = rawBl[idx >> 1] & 0xFF;
                    long lightBits = ((long) ((idx & 1) == 0 ? ((b & 0x0F) << 4) : (b & 0xF0))) << 56;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = lightBits
                                | biomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)]
                                | blkBits;
                    } else {
                        dst[idx] = lightBits;
                    }
                }
            }
        } else {
            for (int w = 0; w < expectedLongs; w++) {
                long word = blockLongs[w];
                int limit = Math.min(valuesPerLong, 4096 - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= blockBits) {
                    int pIdx = (int) (word & mask);
                    long blkBits = (pIdx >= 0 && pIdx < palLen) ? localBlockShifted[pIdx] : fallbackShifted;
                    int half = idx >> 1;
                    int b = rawBl[half] & 0xFF;
                    int s = rawSl[half] & 0xFF;
                    long lightBits = ((long) ((idx & 1) == 0
                            ? ((s & 0x0F) | ((b & 0x0F) << 4))
                            : ((s >>> 4) | (b & 0xF0)))) << 56;
                    if (blkBits != 0L) {
                        nonAir++;
                        dst[idx] = lightBits
                                | biomeShifted64[((idx >> 10) << 4) | (((idx >> 6) & 3) << 2) | ((idx >> 2) & 3)]
                                | blkBits;
                    } else {
                        dst[idx] = lightBits;
                    }
                }
            }
        }
        return nonAir;
    }

    private static boolean unpackBiomeIds64Into(
            int[] out,
            int bits,
            int[] palDictIndices,
            long[] rawLongs,
            int[] dictBiomeIds,
            int defaultBiomeId) {
        if (bits == 0) {
            int fill = (palDictIndices != null && palDictIndices.length > 0
                    && palDictIndices[0] >= 0 && palDictIndices[0] < dictBiomeIds.length)
                    ? dictBiomeIds[palDictIndices[0]]
                    : defaultBiomeId;
            Arrays.fill(out, fill);
            return (fill & ~VOXY_STD_MAX_BIOME_ID) == 0;
        }
        if (bits < 0 || bits > 64) {
            throw new IllegalArgumentException("Invalid biomeBitsPerEntry: " + bits);
        }
        int valuesPerLong = 64 / bits;
        int expectedLongs = (64 + valuesPerLong - 1) / valuesPerLong;
        if (rawLongs == null || rawLongs.length != expectedLongs) {
            throw new IllegalArgumentException("Invalid biomeStorageLongs length");
        }
        long mask = bits == 64 ? -1L : ((1L << bits) - 1L);
        boolean allInStdRange = true;
        int idx = 0;
        for (int w = 0; w < expectedLongs; w++) {
            long word = rawLongs[w];
            int limit = Math.min(valuesPerLong, 64 - idx);
            for (int sub = 0; sub < limit; sub++, idx++, word >>>= bits) {
                int pIdx = (int) (word & mask);
                int biomeId = defaultBiomeId;
                if (palDictIndices != null && pIdx >= 0 && pIdx < palDictIndices.length) {
                    int dIdx = palDictIndices[pIdx];
                    if (dIdx >= 0 && dIdx < dictBiomeIds.length) {
                        biomeId = dictBiomeIds[dIdx];
                    }
                }
                out[idx] = biomeId;
                if ((biomeId & ~VOXY_STD_MAX_BIOME_ID) != 0) {
                    allInStdRange = false;
                }
            }
        }
        return allInStdRange;
    }

    private static byte readPackedLightByte(byte[] rawBl, boolean hasBl, byte[] rawSl, boolean hasSl, int idx) {
        int block = 0;
        if (hasBl) {
            int b = rawBl[idx >> 1] & 0xFF;
            block = (idx & 1) == 0 ? (b & 0x0F) : ((b >>> 4) & 0x0F);
        }
        int sky = 0;
        if (hasSl) {
            int b = rawSl[idx >> 1] & 0xFF;
            sky = (idx & 1) == 0 ? (b & 0x0F) : ((b >>> 4) & 0x0F);
        }
        return (byte) (sky | (block << 4));
    }

    /**
     * Determines whether section {@code sy} should be written as zero-allocation {@code skyLight=15, blockLight=0}
     * air ({@link #VOXY_SKY_LIT_AIR_ID}) rather than dark {@code vs.zero()} ({@code skyLight=0}).
     */
    static boolean shouldWriteSkyLitAir(
            boolean hasSkyLight,
            int sy,
            int maxNonAirSy,
            V22Codec.EncodedSection enc) {
        if (enc == null) {
            return hasSkyLight && (maxNonAirSy == Integer.MIN_VALUE || sy > maxNonAirSy);
        }
        if (enc.nonEmptyBlockCount() > 0) {
            return false;
        }
        int blClass = V22Codec.classifyLightArray(enc.blockLight());
        if (blClass != V22Codec.LIGHT_ALL_ZERO) {
            return false;
        }
        int slClass = V22Codec.classifyLightArray(enc.skyLight());
        return shouldWriteSkyLitAirClassified(hasSkyLight, sy, maxNonAirSy, enc, blClass, slClass);
    }

    private static boolean shouldWriteSkyLitAirClassified(
            boolean hasSkyLight,
            int sy,
            int maxNonAirSy,
            V22Codec.EncodedSection enc,
            int blClass,
            int slClass) {
        if (enc.nonEmptyBlockCount() > 0 || blClass != V22Codec.LIGHT_ALL_ZERO) {
            return false;
        }
        if (slClass == V22Codec.LIGHT_UNIFORM_FULL_2048) {
            return true;
        }
        if (slClass == V22Codec.LIGHT_ALL_ZERO) {
            return hasSkyLight && (maxNonAirSy == Integer.MIN_VALUE || sy > maxNonAirSy);
        }
        return false;
    }

    static boolean isLightArrayAllZero(byte[] raw) {
        return V22Codec.isLightArrayAllZero(raw);
    }

    static boolean isUniformFullSkyLight(byte[] raw) {
        return V22Codec.isUniformFullSkyLight(raw);
    }

    static void fillSkyLitAirSectionArray(long[] sectionData) {
        Arrays.fill(sectionData, VOXY_SKY_LIT_AIR_ID);
    }

    private static Object fillSkyLitAirVoxelized(VoxyCoreHandles core, Object vs) throws Throwable {
        if (core.voxelizedSetNonAirCount() != null && core.voxelizedGetSectionArray() != null) {
            core.voxelizedSetNonAirCount().invokeExact(vs, 0);
            long[] arr = (long[]) core.voxelizedGetSectionArray().invokeExact(vs);
            fillSkyLitAirSectionArray(arr);
            return vs;
        }
        return core.voxelizedZero().invoke(vs);
    }

    /**
     * Aligns per-column lock stripes to Voxy {@code lvl=0 WorldSection} coordinates ({@code cx >> 1, cz >> 1})
     * so all 4 chunk columns sharing a {@code 32×32×32} {@code WorldSection} serialize on one stripe (C-P1-3).
     */
    static int columnStripe(int cx, int cz) {
        int sx = cx >> 1;
        int sz = cz >> 1;
        int h = sx * 0x9E3779B9 ^ Integer.rotateLeft(sz * 0x85EBCA6B, 13);
        return (h ^ (h >>> 16)) & (COLUMN_LOCK_STRIPES - 1);
    }

    static void markDictionaryRolesForBase(
            V22Codec.BasePayload base, boolean[] usedAsBlock, boolean[] usedAsBiome) {
        V22Codec.BaseColumn[] cols = base.columns();
        for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
            if (!base.isColumnPresent(idx)) continue;
            V22Codec.BaseColumn col = cols[idx];
            if (col != null) {
                markDictionaryRolesForSections(col.sections(), usedAsBlock, usedAsBiome);
            }
        }
    }

    static void markDictionaryRolesForSections(
            List<V22Codec.EncodedSection> sections, boolean[] usedAsBlock, boolean[] usedAsBiome) {
        if (sections == null || sections.isEmpty()) return;
        int blockLen = usedAsBlock.length;
        int biomeLen = usedAsBiome.length;
        for (int i = 0, n = sections.size(); i < n; i++) {
            V22Codec.EncodedSection sec = sections.get(i);
            int[] bp = sec.blockPaletteDictIndices();
            if (bp != null) {
                for (int dIdx : bp) {
                    if (dIdx >= 0 && dIdx < blockLen) {
                        usedAsBlock[dIdx] = true;
                    }
                }
            }
            int[] bio = sec.biomePaletteDictIndices();
            if (bio != null) {
                for (int dIdx : bio) {
                    if (dIdx >= 0 && dIdx < biomeLen) {
                        usedAsBiome[dIdx] = true;
                    }
                }
            }
        }
    }

    private BlockState[] resolveDictionaryBlocks(List<String> dict, boolean[] usedAsBlock) {
        if (dict.isEmpty()) return new BlockState[0];
        BlockState[] out = new BlockState[dict.size()];
        for (int i = 0; i < dict.size(); i++) {
            if (usedAsBlock == null || (i < usedAsBlock.length && usedAsBlock[i])) {
                out[i] = resolveBlockState(dict.get(i));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Holder<Biome>[] resolveDictionaryBiomesCached(
            List<String> dict, Registry<Biome> registry, Holder<Biome> fallback, boolean[] usedAsBiome) {
        if (dict.isEmpty()) return new Holder[0];
        Holder<Biome>[] out = new Holder[dict.size()];
        GenerationalMemo<String, Holder<Biome>> memo = acquireBiomeMemoForRegistry(registry, fallback);
        for (int i = 0; i < dict.size(); i++) {
            if (usedAsBiome == null || (i < usedAsBiome.length && usedAsBiome[i])) {
                String id = dict.get(i);
                Holder<Biome> cached = memo.get(id);
                if (cached == null) {
                    cached = resolveBiome(id, registry, fallback);
                    memo.put(id, cached);
                }
                out[i] = cached;
            }
        }
        return out;
    }

    private GenerationalMemo<String, Holder<Biome>> acquireBiomeMemoForRegistry(
            Registry<Biome> registry, Holder<Biome> fallback) {
        BiomeMemoCache cur = this.biomeMemoCache;
        if (cur != null && cur.registry() == registry && cur.fallback() == fallback) {
            return cur.memo();
        }
        synchronized (biomeMemoLock) {
            cur = this.biomeMemoCache;
            if (cur != null && cur.registry() == registry && cur.fallback() == fallback) {
                return cur.memo();
            }
            GenerationalMemo<String, Holder<Biome>> fresh = new GenerationalMemo<>(1024);
            this.biomeMemoCache = new BiomeMemoCache(registry, fallback, fresh);
            return fresh;
        }
    }

    static int findMaxNonAirSectionY(List<V22Codec.EncodedSection> sections) {
        if (sections == null || sections.isEmpty()) {
            return Integer.MIN_VALUE;
        }
        for (int i = sections.size() - 1; i >= 0; i--) {
            V22Codec.EncodedSection s = sections.get(i);
            if (s.nonEmptyBlockCount() > 0) {
                return s.sectionY();
            }
        }
        return Integer.MIN_VALUE;
    }

    private LightSupplierBinding acquireLightBinding(VoxyCoreHandles core) {
        LightSupplierBinding binding = threadLocalLightBinding.get();
        if (binding == null) {
            LightHelper helper = new LightHelper();
            Object proxy = MethodHandleProxies.asInterfaceInstance(
                    core.lightingSupplierClass(), core.lightHelperSupplyMh().bindTo(helper));
            binding = new LightSupplierBinding(helper, proxy);
            threadLocalLightBinding.set(binding);
        }
        return binding;
    }

    static PalettedContainer<BlockState> buildBlockContainer(
            V22Codec.EncodedSection enc,
            BlockState[] dictBlocks) {
        return buildPalettedContainer(
                Block.BLOCK_STATE_REGISTRY,
                PalettedContainer.Strategy.SECTION_STATES,
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                enc.blockBitsPerEntry(),
                enc.blockPaletteDictIndices(),
                enc.blockStorageLongs(),
                dictBlocks,
                BlockState::isAir);
    }

    static PalettedContainer<Holder<Biome>> buildBiomeContainer(
            V22Codec.EncodedSection enc,
            Holder<Biome>[] dictBiomes,
            IdMap<Holder<Biome>> biomeIdMap,
            Holder<Biome> defaultBiome) {
        return buildPalettedContainer(
                biomeIdMap,
                PalettedContainer.Strategy.SECTION_BIOMES,
                defaultBiome,
                defaultBiome,
                enc.biomeBitsPerEntry(),
                enc.biomePaletteDictIndices(),
                enc.biomeStorageLongs(),
                dictBiomes,
                b -> b == defaultBiome);
    }

    static <T> PalettedContainer<T> buildPalettedContainer(
            IdMap<T> idMap,
            PalettedContainer.Strategy strategy,
            T defaultEntry,
            T invalidIndexFallback,
            int bits,
            int[] palDictIndices,
            long[] rawLongs,
            T[] dictEntries,
            java.util.function.Predicate<T> skipAsDefault) {
        if (bits == 0) {
            T fill = defaultEntry;
            if (palDictIndices.length > 0 && palDictIndices[0] >= 0 && palDictIndices[0] < dictEntries.length) {
                T candidate = dictEntries[palDictIndices[0]];
                if (candidate != null) {
                    fill = candidate;
                }
            }
            return new PalettedContainer<>(idMap, fill, strategy);
        }
        int totalSize = strategy.size();
        if (bits < 0 || bits > 64) {
            throw new IllegalArgumentException("Invalid bitsPerEntry: " + bits);
        }
        int valuesPerLong = 64 / bits;
        int expectedLongs = (totalSize + valuesPerLong - 1) / valuesPerLong;
        if (rawLongs == null || rawLongs.length != expectedLongs) {
            throw new IllegalArgumentException("Invalid storageLongs length: "
                    + (rawLongs == null ? -1 : rawLongs.length) + " != " + expectedLongs);
        }
        int edgeBits = strategy == PalettedContainer.Strategy.SECTION_BIOMES ? 2 : 4;
        int edgeMask = (1 << edgeBits) - 1;
        int yShift = edgeBits << 1;
        PalettedContainer<T> container = new PalettedContainer<>(idMap, defaultEntry, strategy);
        long mask = bits == 64 ? -1L : ((1L << bits) - 1L);
        container.acquire();
        try {
            int idx = 0;
            for (int w = 0; w < expectedLongs; w++) {
                long word = rawLongs[w];
                int limit = Math.min(valuesPerLong, totalSize - idx);
                for (int sub = 0; sub < limit; sub++, idx++, word >>>= bits) {
                    int pIdx = (int) (word & mask);
                    T val = invalidIndexFallback;
                    if (pIdx >= 0 && pIdx < palDictIndices.length) {
                        int dIdx = palDictIndices[pIdx];
                        if (dIdx >= 0 && dIdx < dictEntries.length && dictEntries[dIdx] != null) {
                            val = dictEntries[dIdx];
                        }
                    }
                    if (!skipAsDefault.test(val)) {
                        container.getAndSetUnchecked(
                                idx & edgeMask, (idx >> yShift) & edgeMask, (idx >> edgeBits) & edgeMask, val);
                    }
                }
            }
        } finally {
            container.release();
        }
        return container;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private BlockState resolveBlockState(String identity) {
        BlockState cached = blockMemo.get(identity);
        if (cached != null) return cached;
        BlockState resolved;
        try {
            IdentityCodec.ParsedIdentity parsed = IdentityCodec.parse(identity);
            ResourceLocation rl = ResourceLocation.tryParse(parsed.name());
            if (rl == null) {
                resolved = Blocks.STONE.defaultBlockState();
            } else {
                Block block = BuiltInRegistries.BLOCK.getOptional(rl).orElse(null);
                if (block == null) {
                    resolved = Blocks.STONE.defaultBlockState();
                } else {
                    BlockState state = block.defaultBlockState();
                    for (var entry : parsed.properties()) {
                        Property prop = block.getStateDefinition().getProperty(entry.getKey());
                        if (prop != null) {
                            var valOpt = prop.getValue(entry.getValue());
                            if (valOpt.isPresent()) {
                                state = state.setValue(prop, (Comparable) valOpt.get());
                            }
                        }
                    }
                    resolved = state;
                }
            }
        } catch (RuntimeException e) {
            resolved = Blocks.STONE.defaultBlockState();
        }
        blockMemo.put(identity, resolved);
        return resolved;
    }

    private static Holder<Biome> resolveBiome(String id, Registry<Biome> registry, Holder<Biome> fallback) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl == null) return fallback;
        return registry.getHolder(ResourceKey.create(Registries.BIOME, rl))
                .map(h -> (Holder<Biome>) h).orElse(fallback);
    }

    /** Zero-boxing reusable lighting supplier bound once per decode thread to Voxy's ILightingSupplier. */
    public static final class LightHelper {
        private DataLayer bl;
        private DataLayer sl;

        LightHelper() {
        }

        void set(DataLayer bl, DataLayer sl) {
            this.bl = bl;
            this.sl = sl;
        }

        void clear() {
            this.bl = null;
            this.sl = null;
        }

        DataLayer blockLightForTest() {
            return bl;
        }

        DataLayer skyLightForTest() {
            return sl;
        }

        public byte supply(int x, int y, int z) {
            int block = bl == null ? 0 : Math.min(15, bl.get(x, y, z));
            int sky = sl == null ? 0 : Math.min(15, sl.get(x, y, z));
            return (byte) (sky | (block << 4));
        }
    }

    private static Class<?> classOrNull(String fqcn) {
        try {
            return Class.forName(fqcn);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static MethodHandle unreflectStaticZeroArg(
            MethodHandles.Lookup lk, Class<?> owner, String methodName, Class<?> minReturnType) {
        try {
            Method m = owner.getMethod(methodName);
            if (Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 0
                    && minReturnType.isAssignableFrom(m.getReturnType())) {
                return lk.unreflect(m).asType(MethodType.methodType(Object.class));
            }
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
        }
        return null;
    }

    private static MethodHandle unreflectVirtualZeroArg(
            MethodHandles.Lookup lk, Class<?> owner, Class<?> minReturnType, String... candidateNames) {
        for (String name : candidateNames) {
            try {
                Method m = owner.getMethod(name);
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 0
                        && minReturnType.isAssignableFrom(m.getReturnType())) {
                    return lk.unreflect(m).asType(MethodType.methodType(Object.class, Object.class));
                }
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }
        return null;
    }

    private record ServiceQueueHandles(MethodHandle getter, MethodHandle taskCount, Class<?> requiredRuntimeType) {}

    private static ServiceQueueHandles tryBindServiceField(Field f, String... countMethodNames) {
        return tryBindServiceField(f, null, countMethodNames);
    }

    private static ServiceQueueHandles tryBindServiceField(
            Field f, Class<?> concreteTypeFallback, String... countMethodNames) {
        if (f == null || Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
            return null;
        }
        Class<?> requiredRuntimeType = null;
        MethodHandle taskCount = findIntZeroArgVirtual(f.getType(), countMethodNames);
        if (taskCount == null
                && concreteTypeFallback != null
                && f.getType().isAssignableFrom(concreteTypeFallback)) {
            taskCount = findIntZeroArgVirtual(concreteTypeFallback, countMethodNames);
            if (taskCount != null) {
                requiredRuntimeType = concreteTypeFallback;
            }
        }
        if (taskCount == null) {
            return null;
        }
        try {
            if (Modifier.isPublic(f.getModifiers()) && Modifier.isPublic(f.getDeclaringClass().getModifiers())) {
                try {
                    MethodHandle getter = MethodHandles.publicLookup().unreflectGetter(f)
                            .asType(MethodType.methodType(Object.class, Object.class));
                    return new ServiceQueueHandles(getter, taskCount, requiredRuntimeType);
                } catch (IllegalAccessException ignored) {
                }
            }
            f.setAccessible(true);
            MethodHandle getter = MethodHandles.lookup().unreflectGetter(f)
                    .asType(MethodType.methodType(Object.class, Object.class));
            return new ServiceQueueHandles(getter, taskCount, requiredRuntimeType);
        } catch (IllegalAccessException | java.lang.reflect.InaccessibleObjectException | SecurityException ignored) {
            return null;
        }
    }

    private static ServiceQueueHandles resolveServiceQueueHandles(
            MethodHandles.Lookup lk,
            Class<?> voxyInstanceCls,
            String[] fieldNames,
            String simpleTypeNameHint,
            String... getterNames) {
        final String[] countMethodNames = {"getTaskCount", "getQueuedTaskCount", "getRemainingTaskCount"};
        try {
            for (String mName : getterNames) {
                try {
                    Method m = voxyInstanceCls.getMethod(mName);
                    if (!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0
                            && m.getReturnType() != void.class && !m.getReturnType().isPrimitive()) {
                        MethodHandle taskCount = findIntZeroArgVirtual(m.getReturnType(), countMethodNames);
                        if (taskCount != null) {
                            MethodHandle getter = lk.unreflect(m)
                                    .asType(MethodType.methodType(Object.class, Object.class));
                            return new ServiceQueueHandles(getter, taskCount, null);
                        }
                    }
                } catch (NoSuchMethodException | IllegalAccessException ignored) {
                }
            }
            if (fieldNames != null) {
                for (String fieldName : fieldNames) {
                    ServiceQueueHandles bound = tryBindServiceField(
                            findFieldInHierarchy(voxyInstanceCls, fieldName), countMethodNames);
                    if (bound != null) {
                        return bound;
                    }
                }
            }
            if (simpleTypeNameHint != null) {
                for (Class<?> c = voxyInstanceCls; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers())
                                && !f.getType().isPrimitive()
                                && simpleTypeNameHint.equals(f.getType().getSimpleName())) {
                            ServiceQueueHandles bound = tryBindServiceField(f, countMethodNames);
                            if (bound != null) {
                                return bound;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static InstanceQueueProbe resolveInstanceQueueProbe(Class<?> voxyCommonCls, Class<?> voxyInstanceCls) {
        if (voxyCommonCls == null || voxyInstanceCls == null) {
            return null;
        }
        MethodHandles.Lookup lk = MethodHandles.publicLookup();
        MethodHandle staticGetInst = unreflectStaticZeroArg(lk, voxyCommonCls, "getInstance", voxyInstanceCls);
        if (staticGetInst == null) {
            return null;
        }
        ServiceQueueHandles saving = resolveServiceQueueHandles(
                lk, voxyInstanceCls,
                new String[]{"savingService", "sectionSavingService", "saver"},
                "SectionSavingService",
                "getSavingService", "savingService", "getSectionSavingService");
        ServiceQueueHandles ingest = resolveServiceQueueHandles(
                lk, voxyInstanceCls,
                new String[]{"ingestService", "voxelIngestService"},
                "VoxelIngestService",
                "getIngestService", "ingestService");
        if (saving == null && ingest == null) {
            return null;
        }
        return new InstanceQueueProbe(
                staticGetInst,
                saving == null ? null : saving.getter(),
                saving == null ? null : saving.taskCount(),
                ingest == null ? null : ingest.getter(),
                ingest == null ? null : ingest.taskCount());
    }

    private static Field findFieldInHierarchy(Class<?> startCls, String fieldName) {
        for (Class<?> c = startCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(fieldName);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static MethodHandle findIntZeroArgVirtual(Class<?> owner, String... methodNames) {
        MethodHandles.Lookup pubLk = MethodHandles.publicLookup();
        for (String name : methodNames) {
            try {
                Method m = owner.getMethod(name);
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 0
                        && m.getReturnType() == int.class) {
                    return pubLk.unreflect(m).asType(MethodType.methodType(int.class, Object.class));
                }
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }
        // JPMS-safe public super-interface / superclass walk before touching setAccessible(true):
        // handles non-public implementation classes implementing a public metrics interface.
        for (String name : methodNames) {
            MethodHandle pubIface = findPublicInterfaceIntZeroArg(pubLk, owner, name);
            if (pubIface != null) {
                return pubIface;
            }
        }
        for (String name : methodNames) {
            for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod(name);
                    if (!Modifier.isStatic(m.getModifiers())
                            && m.getParameterCount() == 0
                            && m.getReturnType() == int.class) {
                        m.setAccessible(true);
                        return MethodHandles.lookup().unreflect(m)
                                .asType(MethodType.methodType(int.class, Object.class));
                    }
                } catch (NoSuchMethodException
                         | IllegalAccessException
                         | java.lang.reflect.InaccessibleObjectException
                         | SecurityException ignored) {
                }
            }
        }
        return null;
    }

    private static MethodHandle findPublicInterfaceIntZeroArg(
            MethodHandles.Lookup pubLk, Class<?> owner, String methodName) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            if (Modifier.isPublic(c.getModifiers())) {
                try {
                    Method m = c.getMethod(methodName);
                    if (Modifier.isPublic(m.getDeclaringClass().getModifiers())
                            && !Modifier.isStatic(m.getModifiers())
                            && m.getParameterCount() == 0
                            && m.getReturnType() == int.class) {
                        return pubLk.unreflect(m).asType(MethodType.methodType(int.class, Object.class));
                    }
                } catch (NoSuchMethodException | IllegalAccessException ignored) {
                }
            }
            MethodHandle viaIface = findIntZeroArgOnInterfaces(pubLk, c.getInterfaces(), methodName);
            if (viaIface != null) {
                return viaIface;
            }
        }
        return null;
    }

    private static MethodHandle findIntZeroArgOnInterfaces(
            MethodHandles.Lookup pubLk, Class<?>[] ifaces, String methodName) {
        for (Class<?> iface : ifaces) {
            if (Modifier.isPublic(iface.getModifiers())) {
                try {
                    Method m = iface.getMethod(methodName);
                    if (Modifier.isPublic(m.getDeclaringClass().getModifiers())
                            && !Modifier.isStatic(m.getModifiers())
                            && m.getParameterCount() == 0
                            && m.getReturnType() == int.class) {
                        return pubLk.unreflect(m).asType(MethodType.methodType(int.class, Object.class));
                    }
                } catch (NoSuchMethodException | IllegalAccessException ignored) {
                }
            }
            MethodHandle deeper = findIntZeroArgOnInterfaces(pubLk, iface.getInterfaces(), methodName);
            if (deeper != null) {
                return deeper;
            }
        }
        return null;
    }

    static DirectMapperHandles resolveDirectMapperHandles(Class<?> mapperCls) {
        if (mapperCls == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lk = MethodHandles.publicLookup();
            MethodHandle blockToId = null;
            try {
                Method m = mapperCls.getMethod("getIdForBlockState", BlockState.class);
                if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == int.class) {
                    blockToId = lk.unreflect(m).asType(MethodType.methodType(int.class, Object.class, BlockState.class));
                }
            } catch (NoSuchMethodException ignored) {
            }
            if (blockToId == null) {
                return null;
            }

            MethodHandle biomeHolderToId = null;
            MethodHandle biomeValueToId = null;
            for (Method m : mapperCls.getMethods()) {
                if (!"getIdForBiome".equals(m.getName()) || Modifier.isStatic(m.getModifiers())
                        || m.getParameterCount() != 1 || m.getReturnType() != int.class) {
                    continue;
                }
                Class<?> p0 = m.getParameterTypes()[0];
                if (Holder.class.isAssignableFrom(p0)) {
                    biomeHolderToId = lk.unreflect(m).asType(MethodType.methodType(int.class, Object.class, Holder.class));
                    break;
                } else if (Biome.class.isAssignableFrom(p0)) {
                    biomeValueToId = lk.unreflect(m).asType(MethodType.methodType(int.class, Object.class, Biome.class));
                }
            }
            if (biomeHolderToId == null && biomeValueToId == null) {
                return null;
            }

            DirectIdComposer composer = null;
            for (Method m : mapperCls.getDeclaredMethods()) {
                if (!"composeMappingId".equals(m.getName()) || !Modifier.isStatic(m.getModifiers())
                        || m.getParameterCount() != 3 || m.getReturnType() != long.class) {
                    continue;
                }
                m.setAccessible(true);
                Class<?>[] pts = m.getParameterTypes();
                if (pts[0] == byte.class && pts[1] == int.class && pts[2] == int.class) {
                    MethodHandle mh = MethodHandles.lookup().unreflect(m)
                            .asType(MethodType.methodType(long.class, byte.class, int.class, int.class));
                    if ((long) mh.invokeExact((byte) 0x0F, 0, 0) == VOXY_SKY_LIT_AIR_ID) {
                        composer = (light, blockId, biomeId) -> (long) mh.invokeExact(light, blockId, biomeId);
                        break;
                    }
                } else if (pts[0] == int.class && pts[1] == int.class && pts[2] == int.class) {
                    MethodHandle mh = MethodHandles.lookup().unreflect(m)
                            .asType(MethodType.methodType(long.class, int.class, int.class, int.class));
                    if ((long) mh.invokeExact(0x0F, 0, 0) == VOXY_SKY_LIT_AIR_ID) {
                        composer = (light, blockId, biomeId) -> (long) mh.invokeExact(light & 0xFF, blockId, biomeId);
                        break;
                    }
                }
            }
            if (composer == null) {
                return null;
            }
            boolean standardLayout = verifyStandardVoxyBitLayout(composer);
            return new DirectMapperHandles(blockToId, biomeHolderToId, biomeValueToId, composer, standardLayout);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Multi-sample probe verifying whether {@code composer} matches Voxy's standard 64-bit layout:
     * {@code blockId == 0 ? ((light & 0xFFL) << 56) : (((light & 0xFFL) << 56) | (biome << 47) | (block << 27))}
     * across air + non-zero biome, MSB light, 20-bit block high bits, 9-bit biome high bits, and combinations.
     */
    static boolean verifyStandardVoxyBitLayout(DirectIdComposer composer) {
        if (composer == null) {
            return false;
        }
        try {
            final byte[] lights = {0x00, 0x0F, (byte) 0x53, (byte) 0x80, (byte) 0xA5, (byte) 0xFF, 0x00};
            final int[] blocks = {0, 0, 0, 1, VOXY_STD_MAX_BLOCK_ID, 0x80001, 0x12345};
            final int[] biomes = {0, 0, 7, 0, VOXY_STD_MAX_BIOME_ID, 0x101, 0x0AB};
            for (int i = 0; i < lights.length; i++) {
                long actual = composer.compose(lights[i], blocks[i], biomes[i]);
                long expected = composeStandardVoxyId(lights[i], blocks[i], biomes[i]);
                if (actual != expected) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static MethodHandle unreflectFieldGetter(Field f) {
        if (f == null || Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
            return null;
        }
        try {
            if (Modifier.isPublic(f.getModifiers()) && Modifier.isPublic(f.getDeclaringClass().getModifiers())) {
                try {
                    return MethodHandles.publicLookup().unreflectGetter(f)
                            .asType(MethodType.methodType(Object.class, Object.class));
                } catch (IllegalAccessException ignored) {
                }
            }
            f.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(f)
                    .asType(MethodType.methodType(Object.class, Object.class));
        } catch (IllegalAccessException | java.lang.reflect.InaccessibleObjectException | SecurityException ignored) {
            return null;
        }
    }

    private static ServiceQueueHandles findRenderGenHandlesOnClass(Class<?> ownerCls, Class<?> rgCls) {
        if (ownerCls == null || rgCls == null) {
            return null;
        }
        Field named = findFieldInHierarchy(ownerCls, "renderGen");
        if (named != null && !Modifier.isStatic(named.getModifiers())
                && !named.getType().isPrimitive()
                && (rgCls.isAssignableFrom(named.getType()) || named.getType().isAssignableFrom(rgCls))) {
            ServiceQueueHandles h = tryBindServiceField(named, rgCls, "getTaskCount", "getQueuedTaskCount");
            if (h != null) {
                return h;
            }
        }
        for (Class<?> c = ownerCls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && rgCls.isAssignableFrom(f.getType())) {
                    ServiceQueueHandles h = tryBindServiceField(f, rgCls, "getTaskCount", "getQueuedTaskCount");
                    if (h != null) {
                        return h;
                    }
                }
            }
        }
        return null;
    }

    private static RenderQueueProbe.BackendRenderGenAccessor resolveBackendRenderGenAccessor(
            Class<?> backendCls, Class<?> rgCls) {
        if (backendCls == null || rgCls == null) {
            return RenderQueueProbe.BackendRenderGenAccessor.NONE;
        }
        // Hop 1: direct renderGen field on backend (e.g. Gl46RenderBackend.renderGen)
        ServiceQueueHandles direct = findRenderGenHandlesOnClass(backendCls, rgCls);
        if (direct != null) {
            return new RenderQueueProbe.BackendRenderGenAccessor(
                    null, direct.getter(), direct.taskCount(), direct.requiredRuntimeType());
        }
        // Hop 2: nested resource container on backend (e.g. Gl41MetalRenderBackend.terrainResources.renderGen)
        Field terrainRes = findFieldInHierarchy(backendCls, "terrainResources");
        if (terrainRes != null && !Modifier.isStatic(terrainRes.getModifiers()) && !terrainRes.getType().isPrimitive()) {
            MethodHandle interGetter = unreflectFieldGetter(terrainRes);
            if (interGetter != null) {
                ServiceQueueHandles nested = findRenderGenHandlesOnClass(terrainRes.getType(), rgCls);
                if (nested != null) {
                    return new RenderQueueProbe.BackendRenderGenAccessor(
                            interGetter, nested.getter(), nested.taskCount(), nested.requiredRuntimeType());
                }
            }
        }
        return RenderQueueProbe.BackendRenderGenAccessor.NONE;
    }

    private static RenderQueueProbe resolveHolderProbe(
            MethodHandles.Lookup lk,
            Class<?> holderCls,
            Class<?> rsCls,
            MethodHandle rsGetRenderGen,
            MethodHandle rgGetTaskCount,
            Class<?> rgRequiredRuntimeType,
            MethodHandle rsGetBackend,
            String... getterNames) {
        if (holderCls == null) return null;
        MethodHandle staticGetHolder = unreflectStaticZeroArg(lk, holderCls, "getNullableHolder", holderCls);
        MethodHandle staticGetRs = unreflectStaticZeroArg(lk, holderCls, "getNullable", rsCls);
        MethodHandle instGetRs = unreflectVirtualZeroArg(lk, holderCls, rsCls, getterNames);
        if (staticGetRs == null && instGetRs == null) {
            return null;
        }
        return new RenderQueueProbe(
                holderCls, staticGetRs, staticGetHolder, instGetRs,
                rsGetRenderGen, rgGetTaskCount, rgRequiredRuntimeType,
                rsGetBackend, rsGetBackend != null ? new ConcurrentHashMap<>() : null);
    }

    static RenderQueueProbe resolveRenderQueueProbe(
            Class<?> rsCls, Class<?> rgCls, Class<?> modernHolderCls, Class<?> legacyHolderCls) {
        return resolveRenderQueueProbe(rsCls, rgCls, new Class<?>[]{modernHolderCls, legacyHolderCls});
    }

    static RenderQueueProbe resolveRenderQueueProbe(
            Class<?> rsCls, Class<?> rgCls, Class<?>... holderCandidates) {
        if (rsCls == null || rgCls == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lk = MethodHandles.publicLookup();
            ServiceQueueHandles rgHandles = findRenderGenHandlesOnClass(rsCls, rgCls);
            MethodHandle rsGetRenderGen = rgHandles == null ? null : rgHandles.getter();
            MethodHandle rgGetTaskCount = rgHandles == null ? null : rgHandles.taskCount();
            Class<?> rgRequiredRuntimeType = rgHandles == null ? rgCls : rgHandles.requiredRuntimeType();
            MethodHandle rsGetBackend = null;
            if (rgHandles == null) {
                // Voxy 0.2.15-alpha backend abstraction: VoxyRenderSystem.backend -> Gl46RenderBackend.renderGen
                // or Gl41MetalRenderBackend.terrainResources.renderGen.
                Field backendField = findFieldInHierarchy(rsCls, "backend");
                rsGetBackend = unreflectFieldGetter(backendField);
                if (rsGetBackend == null) {
                    return null;
                }
            }

            if (holderCandidates != null) {
                for (Class<?> candidate : holderCandidates) {
                    if (candidate == null) continue;
                    RenderQueueProbe probe = resolveHolderProbe(
                            lk, candidate, rsCls, rsGetRenderGen, rgGetTaskCount, rgRequiredRuntimeType,
                            rsGetBackend,
                            "voxy$getRenderSystem", "getVoxyRenderSystem", "getRenderSystem");
                    if (probe != null) {
                        return probe;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void ensureVoxyHandles() {
        if (voxyProbed) return;
        synchronized (this) {
            if (voxyProbed) return;
            try {
                this.renderQueueProbe = resolveRenderQueueProbe(
                        classOrNull("me.cortex.voxy.client.core.VoxyRenderSystem"),
                        classOrNull("me.cortex.voxy.client.core.rendering.building.RenderGenerationService"),
                        classOrNull("me.cortex.voxy.client.core.IVoxyRenderSystemHolder"),
                        classOrNull("me.cortex.voxy.client.core.VoxyRenderSystemAccess"),
                        classOrNull("me.cortex.voxy.client.core.IGetVoxyRenderSystem"));
            } catch (Throwable ignored) {
            }
            try {
                this.instanceQueueProbe = resolveInstanceQueueProbe(
                        classOrNull("me.cortex.voxy.commonImpl.VoxyCommon"),
                        classOrNull("me.cortex.voxy.commonImpl.VoxyInstance"));
            } catch (Throwable ignored) {
            }
            try {
                MethodHandles.Lookup lk = MethodHandles.publicLookup();
                Class<?> worldIdCls = Class.forName("me.cortex.voxy.commonImpl.WorldIdentifier");
                Class<?> commonCls = Class.forName("me.cortex.voxy.commonImpl.VoxyCommon");
                Class<?> instCls = Class.forName("me.cortex.voxy.commonImpl.VoxyInstance");
                Class<?> engineCls = Class.forName("me.cortex.voxy.common.world.WorldEngine");
                Class<?> mapperCls = Class.forName("me.cortex.voxy.common.world.other.Mapper");
                Class<?> voxSecCls = Class.forName("me.cortex.voxy.common.voxelization.VoxelizedSection");
                Class<?> convCls = Class.forName("me.cortex.voxy.common.voxelization.WorldConversionFactory");
                Class<?> updaterCls = Class.forName("me.cortex.voxy.common.world.WorldUpdater");
                Class<?> lightSupCls = Class.forName("me.cortex.voxy.common.voxelization.ILightingSupplier");

                MethodHandle instGetOrCreateRef = null;
                MethodHandle engineReleaseRef = null;
                try {
                    instGetOrCreateRef = lk.findVirtual(instCls, "getOrCreate",
                                    MethodType.methodType(engineCls, worldIdCls, boolean.class))
                            .asType(MethodType.methodType(Object.class, Object.class, Object.class, boolean.class));
                    engineReleaseRef = lk.findVirtual(engineCls, "releaseRef", MethodType.methodType(void.class))
                            .asType(MethodType.methodType(void.class, Object.class));
                } catch (NoSuchMethodException ignored) {
                }

                MethodHandle setNonAirCount = null;
                MethodHandle getNonAirCount = null;
                MethodHandle getSectionArray = null;
                try {
                    setNonAirCount = lk.findSetter(voxSecCls, "lvl0NonAirCount", int.class)
                            .asType(MethodType.methodType(void.class, Object.class, int.class));
                    getSectionArray = lk.findGetter(voxSecCls, "section", long[].class)
                            .asType(MethodType.methodType(long[].class, Object.class));
                } catch (NoSuchFieldException ignored) {
                }

                try {
                    getNonAirCount = lk.findGetter(voxSecCls, "lvl0NonAirCount", int.class)
                            .asType(MethodType.methodType(int.class, Object.class));
                } catch (NoSuchFieldException | IllegalAccessException ignored) {
                }

                MethodHandle engineAcquireLvl = null;
                MethodHandle wsNonEmptyChildren = null;
                MethodHandle wsRelease = null;
                try {
                    Class<?> worldSecCls = Class.forName("me.cortex.voxy.common.world.WorldSection");
                    engineAcquireLvl = lk.findVirtual(engineCls, "acquire",
                                    MethodType.methodType(worldSecCls, int.class, int.class, int.class, int.class))
                            .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class, int.class));
                    wsNonEmptyChildren = lk.findVirtual(worldSecCls, "getNonEmptyChildren",
                                    MethodType.methodType(byte.class))
                            .asType(MethodType.methodType(byte.class, Object.class));
                    wsRelease = lk.unreflect(worldSecCls.getMethod("release"))
                            .asType(MethodType.methodType(void.class, Object.class));
                } catch (Throwable ignored) {
                }

                DirectMapperHandles directMapper = resolveDirectMapperHandles(mapperCls);

                this.coreHandles = new VoxyCoreHandles(
                        lk.findStatic(worldIdCls, "of", MethodType.methodType(worldIdCls, Level.class))
                                .asType(MethodType.methodType(Object.class, Level.class)),
                        lk.findVirtual(worldIdCls, "getOrCreateEngine", MethodType.methodType(engineCls))
                                .asType(MethodType.methodType(Object.class, Object.class)),
                        instGetOrCreateRef,
                        lk.findVirtual(engineCls, "isLive", MethodType.methodType(boolean.class))
                                .asType(MethodType.methodType(boolean.class, Object.class)),
                        lk.findVirtual(engineCls, "markActive", MethodType.methodType(void.class))
                                .asType(MethodType.methodType(void.class, Object.class)),
                        engineReleaseRef,
                        lk.findVirtual(engineCls, "getMapper", MethodType.methodType(mapperCls))
                                .asType(MethodType.methodType(Object.class, Object.class)),
                        lk.findStatic(commonCls, "getInstance", MethodType.methodType(instCls))
                                .asType(MethodType.methodType(Object.class)),
                        lk.findVirtual(instCls, "isIngestEnabled", MethodType.methodType(boolean.class, worldIdCls))
                                .asType(MethodType.methodType(boolean.class, Object.class, Object.class)),
                        lk.findStatic(voxSecCls, "createEmpty", MethodType.methodType(voxSecCls))
                                .asType(MethodType.methodType(Object.class)),
                        lk.findVirtual(voxSecCls, "setPosition", MethodType.methodType(voxSecCls, int.class, int.class, int.class))
                                .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class)),
                        lk.findVirtual(voxSecCls, "zero", MethodType.methodType(voxSecCls))
                                .asType(MethodType.methodType(Object.class, Object.class)),
                        setNonAirCount,
                        getNonAirCount,
                        getSectionArray,
                        lk.findStatic(convCls, "convert", MethodType.methodType(
                                voxSecCls, voxSecCls, mapperCls, PalettedContainer.class, PalettedContainerRO.class, lightSupCls))
                                .asType(MethodType.methodType(Object.class, Object.class, Object.class,
                                        PalettedContainer.class, PalettedContainerRO.class, Object.class)),
                        lk.findStatic(convCls, "mipSection", MethodType.methodType(void.class, voxSecCls, mapperCls))
                                .asType(MethodType.methodType(void.class, Object.class, Object.class)),
                        lk.findStatic(updaterCls, "insertUpdate", MethodType.methodType(void.class, engineCls, voxSecCls))
                                .asType(MethodType.methodType(void.class, Object.class, Object.class)),
                        lightSupCls,
                        lk.findVirtual(LightHelper.class, "supply",
                                MethodType.methodType(byte.class, int.class, int.class, int.class)),
                        engineAcquireLvl,
                        wsNonEmptyChildren,
                        wsRelease,
                        directMapper
                );
                LSSLogger.info("vss-mctg: bound direct synchronous v22 Voxy WorldUpdater.insertUpdate sink"
                        + " jar=" + MctgClientNetBridge.loadedJarName()
                        + " (probes: renderGen=" + (this.renderQueueProbe != null)
                        + ", saving=" + (this.instanceQueueProbe != null && this.instanceQueueProbe.savingTaskCount() != null)
                        + ", ingest=" + (this.instanceQueueProbe != null && this.instanceQueueProbe.ingestTaskCount() != null)
                        + ", directMapper=" + (directMapper != null)
                        + ", lvl3Trim=" + (engineAcquireLvl != null && wsNonEmptyChildren != null && wsRelease != null) + ")");
            } catch (Throwable ignored) {
                // Voxy absent on client or headless unit test
            } finally {
                this.voxyProbed = true;
            }
        }
    }

    @Override
    public void close() {
        closed.set(true);
        decodePool.shutdownNow();
        synchronized (drainMonitor) {
            drainMonitor.notifyAll();
        }
    }
}
