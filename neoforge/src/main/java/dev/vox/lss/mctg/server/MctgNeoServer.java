package dev.vox.lss.mctg.server;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.vox.lss.common.Brand;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.MctgTerrainPolicy;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22PreloadCoordinator;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.cdn.V22ServerSyncHelper;
import dev.vox.lss.common.store.RegistryFingerprint;
import dev.vox.lss.config.LSSServerConfig;
import dev.vox.lss.networking.server.IdentityTables;
import dev.vox.lss.networking.server.LSSServerNetworking;
import dev.vox.lss.networking.server.RequestProcessingService;
import dev.vox.lss.networking.server.XrayMaskManager;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.level.PistonEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.event.RegisterConfigurationTasksEvent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Top-level NeoForge server lifecycle coordinator for {@code vss-mctg} v22.
 *
 * <ul>
 *   <li>Owns {@link V22RegionStore}, {@link V22BaseCompactor} (64-delta threshold),
 *       {@link V22PublishPipeline} (two-beat 15s), {@link SubServerTunnelService} (JDK WebSocket),
 *       {@link NeoForgeYBandPublisher}, and {@link NeoForgeOnDemandLodService};</li>
 *   <li>Pushes {@link BridgeControlWire.CanonicalIdentityMsg}, {@link BridgeControlWire.SyncBootstrap},
 *       {@link BridgeControlWire.RegionBaselineBatch}, and spatially culled {@link BridgeControlWire.Beat15sUpdate}
 *       directly over {@link BridgeControlWire#CHANNEL_LOD_SYNC};</li>
 *   <li>Monitors Anti-Xray terminal policy fingerprint and rotates {@link CdnIdentity} fail-closed if changed.</li>
 * </ul>
 */
public final class MctgNeoServer {
    static final int SENT_REGION_HYSTERESIS_CHUNKS = 48;
    static final int BEAT_PUSH_MARGIN_CHUNKS = 64;

    static final class PlayerSyncView extends NeoForgePlayerSyncTracker.PlayerSyncView {}

    private static volatile MctgServerConfig config;
    private static volatile MctgServerConfig preparedConfig;
    private static volatile boolean hasStartedOnce;
    private static volatile String registryContentFingerprint;
    private static volatile MctgSubServerConfig.PublishedPolicySnapshot publishedPolicy;
    private static volatile V22RegionStore regionStore;
    private static volatile V22PublishPipeline publishPipeline;
    private static volatile SubServerTunnelService tunnel;
    private static volatile NeoForgeYBandPublisher publisher;
    private static volatile NeoForgeOnDemandLodService onDemandService;
    private static volatile NeoForgeFarPlayerRichBroadcaster farPlayerBroadcaster;
    private static volatile MinecraftServer activeServer;
    private static volatile Consumer<NeoForgeYBandPublisher> testReseedHook;
    private static final AtomicLong switchGeneration = new AtomicLong(1L);
    private static final NeoForgePlayerSyncTracker playerSync = new NeoForgePlayerSyncTracker();
    private static final Map<ResourceKey<Level>, Set<Long>> loadedChunks = new ConcurrentHashMap<>();
    private static long serverTicks = 0L;

    private MctgNeoServer() {}

    public static MctgServerConfig config() { return config; }

    public static boolean isActiveForDirtyTracking() {
        MctgServerConfig cfg = config;
        return cfg != null && cfg.enabled && publisher != null;
    }

    static void applyLegacyBypassPolicy(MctgServerConfig cfg) {
        if (cfg != null && cfg.enabled && cfg.cdnRequired) {
            boolean hasFallback = cfg.cdnFallbackAllowOps
                    || (cfg.cdnFallbackPlayers != null && !cfg.cdnFallbackPlayers.isEmpty())
                    || (cfg.cdnFallbackGroups != null && !cfg.cdnFallbackGroups.isEmpty());
            RequestProcessingService.configureMctgCdnBypass(true, !hasFallback);
        } else {
            RequestProcessingService.resetMctgCdnBypass();
        }
    }

    public static long currentSwitchGeneration() {
        return switchGeneration.get();
    }

    public static CdnIdentity currentIdentity() {
        var snap = publishedPolicy;
        return snap == null ? null : snap.identity();
    }

    public static void onRegisterConfigurationTasks(RegisterConfigurationTasksEvent event) {
        if (config != null && config.enabled && publishedPolicy != null) {
            event.register(new MctgIdentityConfigurationTask(event.getListener()));
        }
    }

    public static void onServerStarting(ServerStartingEvent event) {
        prepareServerConfig(event.getServer());
    }

    public static void onBeforePlainServerStarted(ServerStartedEvent event) {
        prepareServerConfig(event.getServer());
    }

    public static synchronized void prepareServerConfig(MinecraftServer server) {
        Path yamlPath = FMLPaths.CONFIGDIR.get().resolve("vss-mctg-server.yaml");
        if (server != null && !server.isDedicatedServer() && !Boolean.getBoolean("lss.test.integratedServer")) {
            dev.vox.lss.common.store.ZstdRuntime.configureFromYamlFileIfPresent(yamlPath);
            return;
        }
        if (preparedConfig != null) {
            return;
        }
        var previousZstdMode = dev.vox.lss.common.store.ZstdRuntime.effectiveMode();
        MctgServerConfig cfg = MctgServerConfig.loadOrCreate(yamlPath);
        dev.vox.lss.common.store.ZstdRuntime.configure(cfg.zstdProvider);
        var currentZstdMode = dev.vox.lss.common.store.ZstdRuntime.effectiveMode();
        if (hasStartedOnce && previousZstdMode != currentZstdMode) {
            LSSLogger.info("vss-mctg: zstd_provider changed from " + previousZstdMode + " to " + currentZstdMode);
        }
        hasStartedOnce = true;
        preparedConfig = cfg;
        applyLegacyBypassPolicy(cfg);
    }

    private static synchronized MctgServerConfig consumePreparedServerConfig(MinecraftServer server) {
        if (preparedConfig == null) {
            prepareServerConfig(server);
        }
        MctgServerConfig cfg = preparedConfig;
        preparedConfig = null;
        return cfg;
    }

    public static void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        activeServer = server;
        if (!server.isDedicatedServer() && !Boolean.getBoolean("lss.test.integratedServer")) {
            return;
        }
        MctgServerConfig cfg = consumePreparedServerConfig(server);
        config = cfg;
        applyLegacyBypassPolicy(cfg);
        if (!cfg.enabled) {
            MctgTerrainPolicy.resetServerNativeTerrainAllowance();
            LSSLogger.info("vss-mctg NeoForge server module disabled in config");
            return;
        }

        String regContentFp = computeRegistryContentFingerprint(server);
        registryContentFingerprint = regContentFp;
        var masks = captureTerminalMasks(server);
        CdnIdentity id = buildIdentity(cfg, regContentFp, masks);

        Path storeDir = server.getWorldPath(LevelResource.ROOT).resolve("vss-mctg-v22");
        V22RegionStore store = cfg.createRegionStore(storeDir, id);
        V22BaseCompactor compactor = new V22BaseCompactor(store, cfg.compactDeltaThreshold, cfg.zstdCompressionLevel);
        V22PublishPipeline pipe = new V22PublishPipeline(
                store, compactor, cfg.zstdCompressionLevel, cfg.publishIntervalSec,
                cfg.lodGenerateThreads, cfg.lodGenerateCpuCores);
        pipe.setBeatListener(beat -> server.execute(() -> playerSync.broadcastBeat15s(server, beat)));

        regionStore = store;
        publishPipeline = pipe;
        publishedPolicy = new MctgSubServerConfig.PublishedPolicySnapshot(id, store.currentEpoch(), masks);

        SubServerTunnelService tun = new SubServerTunnelService(cfg, id, store, "vss-mctg NeoForge");
        tun.setOnIdentitySwitchedListener(pipe::clearPendingAndReadyOnEpochChange);
        tun.setOnAuthenticatedListener((cdnUrl, cdnReq) -> server.execute(() -> pushBootstrapToAllOnline(server)));
        tunnel = tun;

        NeoForgeYBandPublisher pub = new NeoForgeYBandPublisher(cfg, store, pipe, tun, () -> publishedPolicy);
        pub.setStorageErrorListener(message -> server.execute(() -> {
            var detail = Component.literal(message).withStyle(net.minecraft.ChatFormatting.RED);
            var status = Component.literal("LOD publishing paused").withStyle(net.minecraft.ChatFormatting.GOLD);
            for (var player : server.getPlayerList().getPlayers()) {
                player.sendSystemMessage(detail);
                player.displayClientMessage(status, true);
            }
        }));
        publisher = pub;

        NeoForgeOnDemandLodService od = new NeoForgeOnDemandLodService(
                server, cfg, store, tun, pub, () -> publishedPolicy);
        onDemandService = od;

        farPlayerBroadcaster = new NeoForgeFarPlayerRichBroadcaster(cfg);

        MctgTerrainPolicy.setServerNativeTerrainAllowance(playerUuid -> {
            if (!cfg.enabled) return true;
            MinecraftServer srv = activeServer;
            if (srv == null) return false;
            ServerPlayer sp = srv.getPlayerList().getPlayer(playerUuid);
            SubServerTunnelService activeTun = tunnel;
            boolean effectiveCdnReq = activeTun != null ? activeTun.effectiveCdnRequired() : cfg.cdnRequired;
            return MctgNeoPermissions.isNativeFallbackAllowed(cfg, effectiveCdnReq, sp);
        });

        tun.start();
        seedLoadedChunks(server, pub);
        LSSServerNetworking.flushPendingMctgLoadSeeds(server);

        LSSLogger.info("vss-mctg NeoForge v22 server started: identity=" + id.cdnNamespace()
                + ", tunnelMode=" + cfg.tunnelMode
                + ", publishIntervalSec=" + cfg.publishIntervalSec
                + ", compactDeltaThreshold=" + cfg.compactDeltaThreshold
                + ", onDemandLod=" + cfg.onDemandLodEnabled
                + ", terrainGenMode=" + cfg.terrainGenMode);
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        preparedConfig = null;
        publishedPolicy = null;
        activeServer = null;
        testReseedHook = null;
        loadedChunks.clear();
        playerSync.clear();
        MctgTerrainPolicy.resetServerNativeTerrainAllowance();
        RequestProcessingService.resetMctgCdnBypass();
        if (onDemandService != null) { onDemandService.close(); onDemandService = null; }
        if (publisher != null) { publisher.close(); publisher = null; }
        if (publishPipeline != null) { publishPipeline.close(); publishPipeline = null; }
        if (tunnel != null) { tunnel.close(); tunnel = null; }
        farPlayerBroadcaster = null;
        if (regionStore != null) { regionStore.close(); regionStore = null; }
    }

    public static boolean resumePublishing(MinecraftServer server) {
        NeoForgeYBandPublisher pub = publisher;
        if (pub == null || !pub.resumePublishing()) return false;
        reseedLoadedChunksOrTestHook(server, pub);
        LSSLogger.info("vss-mctg: v22 LOD publishing resumed by administrator; reseeded loaded chunks.");
        return true;
    }

    private static void reseedLoadedChunksOrTestHook(MinecraftServer server, NeoForgeYBandPublisher pub) {
        if (server != null) {
            seedLoadedChunks(server, pub);
        } else {
            var hook = testReseedHook;
            if (hook != null) hook.accept(pub);
        }
    }

    public static String statusSummary() {
        NeoForgeYBandPublisher pub = publisher;
        SubServerTunnelService tun = tunnel;
        String base = MctgSubServerConfig.formatStatusSummary(
                "vss-mctg v22", config,
                pub != null && pub.isStorageWriteHalted(),
                tun != null && tun.isConnected(),
                regionStore);
        NeoForgeOnDemandLodService od = onDemandService;
        return od != null ? (base + ", " + od.formatStatus()) : base;
    }

    public static void onRegisterCommands(RegisterCommandsEvent event) {
        registerMctgCommands(event.getDispatcher());
    }

    static void registerMctgCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal(Brand.serverCommand())
                        .requires(src -> src.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.literal("mctg")
                                .requires(src -> src.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                .then(Commands.literal("resume")
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            MinecraftServer srv = src.getServer() != null ? src.getServer() : activeServer;
                                            if (resumePublishing(srv)) {
                                                src.sendSuccess(() -> Component.literal(
                                                        "vss-mctg: v22 LOD publishing resumed and loaded chunks reseeded."),
                                                        src.getServer() != null);
                                                return Command.SINGLE_SUCCESS;
                                            }
                                            src.sendFailure(Component.literal(
                                                    "vss-mctg: v22 LOD publishing could not resume (not halted or inactive)."));
                                            return 0;
                                        }))
                                .then(Commands.literal("status")
                                        .executes(ctx -> {
                                            ctx.getSource().sendSuccess(() -> Component.literal(statusSummary()), false);
                                            return Command.SINGLE_SUCCESS;
                                        }))
                                .then(Commands.literal("backfill")
                                        .then(Commands.literal("start")
                                                .executes(ctx -> executeBackfillStart(ctx.getSource(), null))
                                                .then(Commands.argument("target", StringArgumentType.greedyString())
                                                        .executes(ctx -> executeBackfillStart(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "target")))))
                                        .then(Commands.literal("stop")
                                                .executes(ctx -> executePreloadStop(ctx.getSource())))
                                        .then(Commands.literal("status")
                                                .executes(ctx -> executePreloadStatus(ctx.getSource()))))
                                .then(Commands.literal("pregen")
                                        .then(Commands.literal("start")
                                                .then(Commands.argument("radiusChunks",
                                                                IntegerArgumentType.integer(1, V22PreloadCoordinator.MAX_PREGEN_RADIUS_CHUNKS))
                                                        .executes(ctx -> executePregenStart(
                                                                ctx.getSource(),
                                                                IntegerArgumentType.getInteger(ctx, "radiusChunks"),
                                                                null, null))
                                                        .then(Commands.argument("centerChunkX",
                                                                        IntegerArgumentType.integer(-1_875_000, 1_875_000))
                                                                .then(Commands.argument("centerChunkZ",
                                                                                IntegerArgumentType.integer(-1_875_000, 1_875_000))
                                                                        .executes(ctx -> executePregenStart(
                                                                                ctx.getSource(),
                                                                                IntegerArgumentType.getInteger(ctx, "radiusChunks"),
                                                                                IntegerArgumentType.getInteger(ctx, "centerChunkX"),
                                                                                IntegerArgumentType.getInteger(ctx, "centerChunkZ")))))))
                                        .then(Commands.literal("stop")
                                                .executes(ctx -> executePreloadStop(ctx.getSource())))
                                        .then(Commands.literal("status")
                                                .executes(ctx -> executePreloadStatus(ctx.getSource())))))
        );
    }

    private static int executeBackfillStart(CommandSourceStack src, String dimTarget) {
        NeoForgeOnDemandLodService od = onDemandService;
        if (od == null) {
            src.sendFailure(Component.literal("vss-mctg: v22 CDN on-demand LOD service is not active."));
            return 0;
        }
        ServerLevel fallback = resolveSourceLevel(src);
        V22PreloadCoordinator.StartResult res = (dimTarget == null || dimTarget.isBlank())
                ? od.startBackfill(fallback, false)
                : od.startBackfillByDimName(dimTarget, fallback);
        if (res.started()) {
            src.sendSuccess(() -> Component.literal("vss-mctg: " + res.message()), src.getServer() != null);
            return Command.SINGLE_SUCCESS;
        }
        src.sendFailure(Component.literal("vss-mctg: " + res.message()));
        return 0;
    }

    private static int executePregenStart(
            CommandSourceStack src, int radiusChunks, Integer centerChunkX, Integer centerChunkZ) {
        NeoForgeOnDemandLodService od = onDemandService;
        if (od == null) {
            src.sendFailure(Component.literal("vss-mctg: v22 CDN on-demand LOD service is not active."));
            return 0;
        }
        ServerLevel level = resolveSourceLevel(src);
        int cx;
        int cz;
        if (centerChunkX != null && centerChunkZ != null) {
            cx = centerChunkX;
            cz = centerChunkZ;
        } else if (src.getEntity() != null) {
            ChunkPos cp = src.getEntity().chunkPosition();
            cx = cp.x;
            cz = cp.z;
        } else if (level != null) {
            BlockPos spawn = level.getSharedSpawnPos();
            cx = spawn.getX() >> 4;
            cz = spawn.getZ() >> 4;
        } else {
            cx = 0;
            cz = 0;
        }
        V22PreloadCoordinator.StartResult res = od.startPregen(level, cx, cz, radiusChunks);
        if (res.started()) {
            src.sendSuccess(() -> Component.literal("vss-mctg: " + res.message()), src.getServer() != null);
            return Command.SINGLE_SUCCESS;
        }
        src.sendFailure(Component.literal("vss-mctg: " + res.message()));
        return 0;
    }

    private static int executePreloadStop(CommandSourceStack src) {
        NeoForgeOnDemandLodService od = onDemandService;
        if (od == null) {
            src.sendFailure(Component.literal("vss-mctg: v22 CDN on-demand LOD service is not active."));
            return 0;
        }
        V22PreloadCoordinator.StartResult res = od.stopPreload();
        if (res.started()) {
            src.sendSuccess(() -> Component.literal("vss-mctg: " + res.message()), src.getServer() != null);
            return Command.SINGLE_SUCCESS;
        }
        src.sendFailure(Component.literal("vss-mctg: " + res.message()));
        return 0;
    }

    private static int executePreloadStatus(CommandSourceStack src) {
        NeoForgeOnDemandLodService od = onDemandService;
        if (od == null) {
            src.sendFailure(Component.literal("vss-mctg: v22 CDN on-demand LOD service is not active."));
            return 0;
        }
        src.sendSuccess(() -> Component.literal("vss-mctg: " + od.preloadStatusDetailed()), false);
        return Command.SINGLE_SUCCESS;
    }

    private static ServerLevel resolveSourceLevel(CommandSourceStack src) {
        try {
            ServerLevel lvl = src.getLevel();
            if (lvl != null) return lvl;
        } catch (Throwable ignored) {
        }
        MinecraftServer srv = src.getServer() != null ? src.getServer() : activeServer;
        return srv != null ? srv.overworld() : null;
    }

    static void bindStateForTest(
            MctgServerConfig cfg,
            V22RegionStore store,
            V22PublishPipeline pipe,
            SubServerTunnelService tun,
            NeoForgeYBandPublisher pub,
            Consumer<NeoForgeYBandPublisher> reseedHook,
            MctgSubServerConfig.PublishedPolicySnapshot policy) {
        config = cfg;
        regionStore = store;
        publishPipeline = pipe;
        tunnel = tun;
        publisher = pub;
        testReseedHook = reseedHook;
        publishedPolicy = policy;
    }

    static void bindOnDemandServiceForTest(NeoForgeOnDemandLodService od) {
        onDemandService = od;
    }

    static void clearStateForTest() {
        config = null;
        preparedConfig = null;
        regionStore = null;
        publishPipeline = null;
        tunnel = null;
        publisher = null;
        onDemandService = null;
        testReseedHook = null;
        activeServer = null;
        publishedPolicy = null;
        playerSync.clear();
        RequestProcessingService.resetMctgCdnBypass();
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        long tick = ++serverTicks;
        if (tick % 100 == 0 && config != null && config.enabled) {
            checkAndRotateXrayIdentityIfChanged(server);
        }
        if (tick % 40 == 0 && config != null && config.enabled && regionStore != null) {
            playerSync.pushIncrementalBaselinesForOnlinePlayers(server, regionStore);
        }
        NeoForgeYBandPublisher pub = publisher;
        if (pub != null) pub.onServerTick(server);
        NeoForgeOnDemandLodService od = onDemandService;
        if (od != null) od.onServerTick(server);
        NeoForgeFarPlayerRichBroadcaster fp = farPlayerBroadcaster;
        if (fp != null) fp.onServerTick(server);
    }

    private static void invalidateOnDemandChunk(ServerLevel level, int cx, int cz) {
        NeoForgeOnDemandLodService od = onDemandService;
        if (od != null && level != null) {
            od.invalidateChunk(level, cx, cz);
        }
    }

    public static void onChunkDirty(ServerLevel level, int cx, int cz) {
        NeoForgeYBandPublisher pub = publisher;
        if (pub != null && level != null) {
            pub.markDirty(level, cx, cz);
        }
        invalidateOnDemandChunk(level, cx, cz);
    }

    public static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var pos = event.getChunk().getPos();
            recordChunkLoad(level.dimension(), pos.toLong());
            NeoForgeYBandPublisher pub = publisher;
            if (pub != null) {
                pub.markLoaded(level, pos.x, pos.z);
            }
            invalidateOnDemandChunk(level, pos.x, pos.z);
        }
    }

    public static void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var chunkAccess = event.getChunk();
            var pos = chunkAccess.getPos();
            NeoForgeYBandPublisher pub = publisher;
            if (pub != null && chunkAccess instanceof LevelChunk levelChunk) {
                pub.captureBeforeUnload(level, levelChunk);
            }
            recordChunkUnload(level.dimension(), pos.toLong());
        }
    }

    private static void markBlockPosDirty(net.minecraft.world.level.LevelAccessor levelAccess, BlockPos pos) {
        if (levelAccess instanceof ServerLevel level) {
            onChunkDirty(level, pos.getX() >> 4, pos.getZ() >> 4);
        }
    }

    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        markBlockPosDirty(event.getLevel(), event.getPos());
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        markBlockPosDirty(event.getLevel(), event.getPos());
    }

    public static void onFluidPlaceBlock(BlockEvent.FluidPlaceBlockEvent event) {
        markBlockPosDirty(event.getLevel(), event.getPos());
    }

    public static void onPistonPost(PistonEvent.Post event) {
        if (event.getLevel() instanceof ServerLevel level) {
            int cx = event.getPos().getX() >> 4;
            int cz = event.getPos().getZ() >> 4;
            onChunkDirty(level, cx, cz);
            var moved = event.getPos().relative(event.getDirection(), 12);
            int mcx = moved.getX() >> 4;
            int mcz = moved.getZ() >> 4;
            if (mcx != cx || mcz != cz) {
                onChunkDirty(level, mcx, mcz);
            }
        }
    }

    @FunctionalInterface
    interface ChunkCoordConsumer {
        void accept(int cx, int cz);
    }

    static void forEachUniqueAffectedChunk(List<BlockPos> affected, ChunkCoordConsumer consumer) {
        if (affected == null || affected.isEmpty()) return;
        boolean hasFirst = false;
        long firstChunk = 0L;
        LongOpenHashSet seenChunks = null;
        for (int i = 0, n = affected.size(); i < n; i++) {
            BlockPos pos = affected.get(i);
            if (pos == null) continue;
            int cx = pos.getX() >> 4;
            int cz = pos.getZ() >> 4;
            long packed = ChunkPos.asLong(cx, cz);
            if (!hasFirst) {
                hasFirst = true;
                firstChunk = packed;
                consumer.accept(cx, cz);
            } else if (packed != firstChunk) {
                if (seenChunks == null) {
                    seenChunks = new LongOpenHashSet(8);
                    seenChunks.add(firstChunk);
                }
                if (seenChunks.add(packed)) {
                    consumer.accept(cx, cz);
                }
            }
        }
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var affected = event.getAffectedBlocks();
            if (!affected.isEmpty()) {
                forEachUniqueAffectedChunk(affected, (cx, cz) -> onChunkDirty(level, cx, cz));
            }
        }
    }

    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            playerSync.onPlayerLoggedIn(
                    sp, config, currentIdentity(), switchGeneration.get(), tunnel, onDemandService);
        }
    }

    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        playerSync.onPlayerLoggedOut(event.getEntity().getUUID(), onDemandService, farPlayerBroadcaster);
    }

    public static void onPlayerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            playerSync.onPlayerChangedDimension(
                    sp, config, currentIdentity(), switchGeneration.get(), tunnel, onDemandService);
        }
    }

    public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            playerSync.onPlayerRespawn(
                    sp, config, currentIdentity(), switchGeneration.get(), tunnel, regionStore, onDemandService);
        }
    }

    public static void onClientBridgeControl(Player player, byte[] data) {
        playerSync.onClientBridgeControl(player, data, config, regionStore, onDemandService);
    }

    private static void pushBootstrapToAllOnline(MinecraftServer server) {
        playerSync.pushBootstrapToAllOnline(
                server, config, currentIdentity(), switchGeneration.get(), tunnel);
    }

    static List<BridgeControlWire.RegionSnap> collectUnsentBaselineRegions(
            V22RegionStore store,
            String dimKey,
            int centerCx,
            int centerCz,
            int radiusChunks,
            Set<Long> sentBaseRegions) {
        return V22ServerSyncHelper.collectUnsentBaselineRegions(
                store, dimKey, centerCx, centerCz, Math.max(16, radiusChunks), sentBaseRegions);
    }

    static void pruneOutOfWindowSentRegions(Set<Long> sentBaseRegions, int playerCx, int playerCz, int desiredRadiusChunks) {
        V22ServerSyncHelper.pruneOutOfWindowSentRegions(
                sentBaseRegions, playerCx, playerCz, Math.max(16, desiredRadiusChunks), SENT_REGION_HYSTERESIS_CHUNKS);
    }

    static boolean isBeatDeltaInRange(int playerCx, int playerCz, int desiredRadiusChunks, int deltaCx, int deltaCz) {
        return V22ServerSyncHelper.isBeatDeltaInRange(
                playerCx, playerCz, Math.max(16, desiredRadiusChunks), BEAT_PUSH_MARGIN_CHUNKS, deltaCx, deltaCz);
    }

    static boolean isBeatMergeInRange(int playerCx, int playerCz, int desiredRadiusChunks, int regionX, int regionZ) {
        return V22ServerSyncHelper.isBeatMergeInRange(
                playerCx, playerCz, Math.max(16, desiredRadiusChunks), BEAT_PUSH_MARGIN_CHUNKS, regionX, regionZ);
    }

    static List<List<BridgeControlWire.RegionSnap>> sliceBaselineRegions(
            String dimKey, List<BridgeControlWire.RegionSnap> regions, int maxWireBytes) {
        List<BridgeControlWire.RegionBaselineBatch> batches =
                V22ServerSyncHelper.sliceBaselineBatches(dimKey, regions, maxWireBytes);
        if (batches.isEmpty()) return List.of();
        List<List<BridgeControlWire.RegionSnap>> result = new ArrayList<>(batches.size());
        for (BridgeControlWire.RegionBaselineBatch b : batches) {
            result.add(b.regions());
        }
        return result;
    }

    static List<byte[]> encodeBeatSlices(
            String dimKey,
            List<BridgeControlWire.DeltaItem> deltas,
            List<BridgeControlWire.BaseMergeItem> merges,
            int maxWireBytes) {
        return V22ServerSyncHelper.encodeBeatSlices(dimKey, deltas, merges, maxWireBytes);
    }

    private static void checkAndRotateXrayIdentityIfChanged(MinecraftServer server) {
        var masks = captureTerminalMasks(server);
        var previous = publishedPolicy;
        if (previous != null && masks.equals(previous.xrayFingerprintsByDimension())) return;
        MctgServerConfig cfg = config;
        if (cfg == null || regionStore == null || registryContentFingerprint == null) return;
        CdnIdentity nextId = buildIdentity(cfg, registryContentFingerprint, masks);
        rotateIdentityToIsolatedDir(nextId, masks, server);
    }

    /**
     * Switches active v22 publication to {@code nextId}'s isolated storage directory WITHOUT
     * deleting any previous identity directory or cached {@code .v22r}/{@code .v22c} files.
     */
    static boolean rotateIdentityToIsolatedDir(
            CdnIdentity nextId,
            Map<String, String> masks,
            MinecraftServer server) {
        V22RegionStore store = regionStore;
        V22PublishPipeline pipe = publishPipeline;
        if (nextId == null || store == null) return false;
        publishedPolicy = null;
        if (tunnel != null) {
            if (!tunnel.rotateIdentityAndReconnect(nextId)) {
                return false;
            }
            if (pipe != null) {
                pipe.clearPendingAndReadyOnEpochChange();
            }
        } else {
            try {
                if (pipe != null) {
                    pipe.switchIdentity(nextId);
                } else {
                    store.switchIdentity(nextId);
                }
            } catch (IOException e) {
                LSSLogger.error("vss-mctg: failed switching isolated V22RegionStore directory on Anti-Xray rotation", e);
                return false;
            }
        }
        switchGeneration.incrementAndGet();
        publishedPolicy = new MctgSubServerConfig.PublishedPolicySnapshot(nextId, store.currentEpoch(), masks);
        playerSync.resetAllForPolicyRotation();
        if (server != null) {
            pushBootstrapToAllOnline(server);
        }
        if (publisher != null) {
            publisher.resumePublishing();
            reseedLoadedChunksOrTestHook(server, publisher);
        }
        LSSLogger.warn("vss-mctg: Anti-Xray terminal policy changed; rotated v22 CDN namespace to " + nextId.cdnNamespace());
        return true;
    }

    private static CdnIdentity buildIdentity(MctgServerConfig cfg, String regContentFp, Map<String, String> masks) {
        return buildIdentity(cfg, regContentFp, masks, LSSServerConfig.CONFIG.xrayObfuscation());
    }

    static CdnIdentity buildIdentity(MctgServerConfig cfg, String regContentFp, Map<String, String> masks, String xrayObfuscation) {
        String policyHash = CdnIdentity.computePolicyHash(
                "neoforge:" + masks,
                xrayObfuscation,
                cfg.enableCreateCopycatProjection,
                cfg.effectiveRegistryScopeForPolicyHash(regContentFp));
        return new CdnIdentity(
                cfg.clusterId, cfg.serverId, cfg.worldUid, cfg.incarnation,
                policyHash, CdnIdentity.CURRENT_SCHEMA_VERSION);
    }

    static void recordChunkLoad(ResourceKey<Level> dimension, long pos) {
        loadedChunks.computeIfAbsent(dimension, ignored -> ConcurrentHashMap.newKeySet()).add(pos);
    }

    static void recordChunkUnload(ResourceKey<Level> dimension, long pos) {
        var positions = loadedChunks.get(dimension);
        if (positions != null) positions.remove(pos);
    }

    static boolean isChunkLoaded(ResourceKey<Level> dimension, long pos) {
        var positions = loadedChunks.get(dimension);
        return positions != null && positions.contains(pos);
    }

    static void reseedDimension(ResourceKey<Level> dimension, LongConsumer markDirty) {
        loadedChunks.getOrDefault(dimension, Set.of()).forEach(markDirty::accept);
    }

    private static void seedLoadedChunks(MinecraftServer server, NeoForgeYBandPublisher pub) {
        for (ServerLevel level : server.getAllLevels()) {
            reseedDimension(level.dimension(), pos -> pub.markDirty(level, ChunkPos.getX(pos), ChunkPos.getZ(pos)));
        }
    }

    private static Map<String, String> captureTerminalMasks(MinecraftServer server) {
        var masks = new TreeMap<String, String>();
        for (ServerLevel level : server.getAllLevels()) {
            var entry = XrayMaskManager.terminalEntryForActive(level);
            if (entry != null) masks.put(level.dimension().location().toString(), maskFingerprint(entry.orElse(null)));
        }
        return masks;
    }

    static String maskFingerprint(XrayMaskManager.MaskEntry entry) {
        return entry == null ? "off" : entry.sourceLabel() + ":" + entry.kind() + ":" + Long.toHexString(entry.mask().fingerprint());
    }

    private static String computeRegistryContentFingerprint(MinecraftServer server) {
        List<String> blockIds = new ArrayList<>();
        for (String s : IdentityTables.blockIdentities()) {
            if (s != null) blockIds.add(s);
        }
        List<String> biomeIds = new ArrayList<>();
        var biomeReg = server.registryAccess().registryOrThrow(Registries.BIOME);
        biomeReg.keySet().forEach(k -> biomeIds.add(k.toString()));
        return RegistryFingerprint.contentOf(blockIds, biomeIds);
    }
}
