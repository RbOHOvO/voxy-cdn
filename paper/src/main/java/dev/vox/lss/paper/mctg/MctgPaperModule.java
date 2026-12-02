package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.LSSPermissions;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.MctgTerrainPolicy;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22BaseCompactor;
import dev.vox.lss.common.cdn.V22PublishPipeline;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.cdn.V22ServerSyncHelper;
import dev.vox.lss.common.farplayers.FarPlayerBroadcastService;
import dev.vox.lss.common.farplayers.FarPlayerRichWire;
import dev.vox.lss.common.store.RegistryFingerprint;
import dev.vox.lss.paper.PaperConfig;
import dev.vox.lss.paper.PaperIdentityTables;
import dev.vox.lss.paper.PaperXrayMaskManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.CauldronLevelChangeEvent;
import org.bukkit.event.block.FluidLevelChangeEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Paper / Folia 1.21.1 v22 lifecycle coordinator for {@code vss-mctg}.
 *
 * <p>Direct v22 architecture:
 * <ul>
 *   <li>Direct file-backed {@link V22RegionStore} + 64-threshold {@link V22BaseCompactor} +
 *       two-beat 15s {@link V22PublishPipeline} (zero SQLite, zero manifests, zero Y-bands);</li>
 *   <li>Plaintext {@link PaperIdentityConfigurationHook} before {@code ClientboundFinishConfigurationPacket}
 *       for deterministic Voxy DB alignment;</li>
 *   <li>Direct {@link BridgeControlWire#CHANNEL_LOD_SYNC} control plane: pushes {@code SyncBootstrap}
 *       on join/auth/world-change, responds to {@code ClientViewSync} with chunked {@code RegionBaselineBatch}
 *       and server-driven on-demand scheduling, and broadcasts spatially culled {@code Beat15sUpdate}s;</li>
 *   <li>Fail-closed Anti-Xray policy monitoring with atomic namespace rotation on policy change;</li>
 *   <li>Strict Folia scheduler compliance (no legacy {@code BukkitScheduler} usage).</li>
 * </ul>
 */
public final class MctgPaperModule implements Listener {
    static final int SENT_REGION_RETENTION_MARGIN_CHUNKS =
            PaperPlayerSyncManager.SENT_REGION_RETENTION_MARGIN_CHUNKS;
    static final int BEAT_CULL_MARGIN_CHUNKS =
            PaperPlayerSyncManager.BEAT_CULL_MARGIN_CHUNKS;
    static final long COOLDOWN_RETRY_THROTTLE_NANOS =
            PaperPlayerSyncManager.COOLDOWN_RETRY_THROTTLE_NANOS;

    /** Thin compatibility subclass preserving {@code MctgPaperModule.PlayerViewState} for tests. */
    static final class PlayerViewState extends PaperPlayerSyncManager.PlayerViewState {
        PlayerViewState(
                String dimKey,
                int chunkX,
                int chunkZ,
                int desiredRadiusChunks,
                int lastBaselineRx16,
                int lastBaselineRz16) {
            super(dimKey, chunkX, chunkZ, desiredRadiusChunks, lastBaselineRx16, lastBaselineRz16);
        }
    }

    /**
     * Immutable paired identity + authoritative generation snapshot ({@code switchGeneration >= 1L}),
     * published via a single {@code volatile} reference so Configuration-phase hooks and Play-phase
     * {@code SyncBootstrap} can never observe a torn {@code (oldIdentity, newGeneration)} pair.
     */
    public record IdentitySnapshot(CdnIdentity identity, long switchGeneration) {
        public IdentitySnapshot {
            switchGeneration = Math.max(1L, switchGeneration);
        }
    }

    private final JavaPlugin plugin;
    private volatile PaperMctgConfig config;
    private PaperConfig lssConfig;
    private volatile MinecraftServer nmsServer;
    private volatile MctgSubServerConfig.PublishedPolicySnapshot publishedPolicy;
    private volatile IdentitySnapshot currentIdentitySnapshot;
    private String registryFingerprint;
    private String extraHiddenFingerprint;
    private final AtomicBoolean verifyPolicy = new AtomicBoolean();
    private final AtomicLong switchGeneration = new AtomicLong(1L);

    private volatile V22RegionStore regionStore;
    private volatile V22BaseCompactor compactor;
    private volatile V22PublishPipeline pipeline;
    private volatile SubServerTunnelService tunnel;
    private volatile PaperYBandPublisher publisher;
    private volatile PaperOnDemandLodService onDemandService;
    private PluginMessageListener syncChannelListener;
    private PaperFarPlayerRichBroadcaster farPlayers;
    private ScheduledTask tickTask;
    private long tickCounter = 0L;

    private final ConcurrentHashMap<UUID, PlayerViewState> playerViews = new ConcurrentHashMap<>();
    private final PaperPlayerSyncManager syncManager;

    public MctgPaperModule(JavaPlugin plugin) {
        this.plugin = plugin;
        this.syncManager = new PaperPlayerSyncManager(
                plugin,
                this.playerViews,
                () -> this.config,
                () -> this.regionStore,
                () -> this.tunnel,
                () -> this.onDemandService,
                this::identitySnapshot,
                this::isPlayerLodEligible);
    }

    public void enable(PaperConfig lssConfig,
                       FarPlayerBroadcastService authoritativeFarPlayers,
                       Set<Block> extraHiddenXrayBlocks) {
        enable(lssConfig, null, authoritativeFarPlayers, extraHiddenXrayBlocks);
    }

    public void enable(PaperConfig lssConfig,
                       PaperMctgConfig preloadedConfig,
                       FarPlayerBroadcastService authoritativeFarPlayers,
                       Set<Block> extraHiddenXrayBlocks) {
        this.lssConfig = lssConfig;
        try {
            if (preloadedConfig != null) {
                this.config = preloadedConfig;
            } else {
                this.config = PaperMctgConfig.loadOrCreate(plugin.getDataFolder().toPath().resolve("vss-mctg-paper.yaml"));
                dev.vox.lss.common.store.ZstdRuntime.configure(this.config.zstdProvider);
            }
            if (!config.enabled) {
                MctgTerrainPolicy.resetServerNativeTerrainAllowance();
                LSSLogger.info("vss-mctg Paper module disabled in vss-mctg-paper.yaml");
                return;
            }
            MinecraftServer nms = ((CraftServer) plugin.getServer()).getServer();
            this.nmsServer = nms;
            registryFingerprint = computeRegistryContentFingerprint(nms);
            extraHiddenFingerprint = computeCanonicalHiddenBlocksFingerprint(extraHiddenXrayBlocks);
            var masks = captureMasks(nms, null, null);
            var identity = buildIdentity(masks);

            Path storeDir = plugin.getDataFolder().toPath().resolve("vss-mctg-v22");
            this.regionStore = config.createRegionStore(storeDir, identity);
            this.compactor = new V22BaseCompactor(regionStore, config.compactDeltaThreshold, config.zstdCompressionLevel);
            this.pipeline = new V22PublishPipeline(
                    regionStore,
                    compactor,
                    config.zstdCompressionLevel,
                    config.publishIntervalSec,
                    config.lodGenerateThreads,
                    config.lodGenerateCpuCores);
            this.pipeline.setBeatListener(this::broadcastBeat15s);

            publishedPolicy = new MctgSubServerConfig.PublishedPolicySnapshot(identity, regionStore.currentEpoch(), masks);
            currentIdentitySnapshot = new IdentitySnapshot(identity, switchGeneration.get());

            this.tunnel = new SubServerTunnelService(config, identity, regionStore, "vss-mctg Paper");
            this.tunnel.setOnIdentitySwitchedListener(this.pipeline::clearPendingAndReadyOnEpochChange);
            this.tunnel.setOnAuthenticatedListener((cdnUrl, cdnReq) -> syncManager.onAuthenticatedCdnUrl(cdnUrl));

            this.publisher = new PaperYBandPublisher(
                    plugin, config, regionStore, pipeline, tunnel, extraHiddenXrayBlocks,
                    () -> publishedPolicy, () -> verifyPolicy.set(true));
            this.publisher.setStorageErrorListener(message ->
                    plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                        var detail = net.kyori.adventure.text.Component.text(
                                message, net.kyori.adventure.text.format.NamedTextColor.RED);
                        var status = net.kyori.adventure.text.Component.text(
                                "LOD publishing paused", net.kyori.adventure.text.format.NamedTextColor.GOLD);
                        for (var player : Bukkit.getOnlinePlayers()) {
                            player.getScheduler().run(plugin, task -> {
                                player.sendMessage(detail);
                                player.sendActionBar(status);
                            }, null);
                        }
                    }));

            this.onDemandService = new PaperOnDemandLodService(
                    plugin, config, regionStore, tunnel, publisher,
                    () -> this.nmsServer, () -> this.publishedPolicy, () -> verifyPolicy.set(true));
            this.farPlayers = new PaperFarPlayerRichBroadcaster(plugin, config, lssConfig, authoritativeFarPlayers);

            // Install Configuration-phase plaintext v22 identity announcement BEFORE ClientboundFinishConfigurationPacket
            PaperIdentityConfigurationHook.register(this::identitySnapshot);

            // Enforce server-side CDN native terrain fallback policy (fail-closed)
            SubServerTunnelService activeTun = this.tunnel;
            MctgTerrainPolicy.setServerNativeTerrainAllowance(playerUuid -> {
                PaperMctgConfig cfg = this.config;
                if (cfg == null || !cfg.enabled) return true;
                Player p = Bukkit.getPlayer(playerUuid);
                boolean exempt = isFallbackExempt(cfg, p);
                boolean cdnReq = activeTun != null ? activeTun.effectiveCdnRequired() : cfg.cdnRequired;
                boolean cdnActive = (activeTun != null && activeTun.isConnected())
                        || (cfg.tunnelMode == MctgSubServerConfig.TunnelMode.DISABLED
                                && activeTun != null && !activeTun.effectiveCdnBaseUrl().isBlank());
                return evaluateServerNativeTerrainAllowed(cfg.enabled, cdnReq, exempt, cdnActive);
            });

            var messenger = plugin.getServer().getMessenger();
            messenger.registerOutgoingPluginChannel(plugin, FarPlayerRichWire.CHANNEL_FAR_PLAYER_RICH);
            messenger.registerOutgoingPluginChannel(plugin, BridgeControlWire.CHANNEL_LOD_SYNC);
            this.syncChannelListener = (channel, player, message) -> {
                if (!BridgeControlWire.CHANNEL_LOD_SYNC.equals(channel)) return;
                handleInboundSyncMessage(player, message);
            };
            messenger.registerIncomingPluginChannel(plugin, BridgeControlWire.CHANNEL_LOD_SYNC, this.syncChannelListener);
            plugin.getServer().getPluginManager().registerEvents(this, plugin);

            for (ServerLevel lvl : nms.getAllLevels()) {
                this.onDemandService.seedWorldLoadedChunks(lvl.getWorld());
            }

            this.tickTask = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
                long tick = ++tickCounter;
                if (verifyPolicy.getAndSet(false) || tick % 100L == 0L) {
                    refreshPolicy(nms, null, null);
                }
                if (publisher != null) {
                    publisher.onServerTick(nms);
                }
                if (tick % 20L == 0L) {
                    refreshPlayerViewsAndSchedule();
                }
                if (farPlayers != null) {
                    farPlayers.onServerTick();
                }
            }, 1L, 1L);

            tunnel.start();
            seedLoadedSpawnChunks(nms);
            LSSLogger.info("vss-mctg Paper v22 module enabled: identity=" + identity.cdnNamespace()
                    + ", tunnelMode=" + config.tunnelMode
                    + ", intervalSec=" + config.publishIntervalSec
                    + ", compactThreshold=" + config.compactDeltaThreshold
                    + ", onDemandLod=" + config.onDemandLodEnabled + "(" + config.terrainGenMode + ")");
        } catch (Throwable t) {
            disable();
            throw t;
        }
    }

    public void disable() {
        publishedPolicy = null;
        currentIdentitySnapshot = null;
        nmsServer = null;
        PaperIdentityConfigurationHook.unregister();
        syncManager.reset();
        MctgTerrainPolicy.resetServerNativeTerrainAllowance();
        HandlerList.unregisterAll(this);
        var srv = plugin != null ? plugin.getServer() : null;
        var messenger = srv != null ? srv.getMessenger() : null;
        if (messenger != null) {
            if (syncChannelListener != null) {
                messenger.unregisterIncomingPluginChannel(plugin, BridgeControlWire.CHANNEL_LOD_SYNC, syncChannelListener);
            }
            messenger.unregisterOutgoingPluginChannel(plugin, BridgeControlWire.CHANNEL_LOD_SYNC);
            messenger.unregisterOutgoingPluginChannel(plugin, FarPlayerRichWire.CHANNEL_FAR_PLAYER_RICH);
        }
        syncChannelListener = null;
        if (tickTask != null) { tickTask.cancel(); tickTask = null; }
        if (onDemandService != null) { onDemandService.close(); onDemandService = null; }
        if (publisher != null) { publisher.close(); publisher = null; }
        if (pipeline != null) { pipeline.close(); pipeline = null; }
        if (tunnel != null) { tunnel.close(); tunnel = null; }
        if (regionStore != null) { regionStore.close(); regionStore = null; }
        compactor = null;
        farPlayers = null;
    }

    /** Resumes halted LOD publishing and schedules a Folia-safe reseed of all currently loaded worlds. */
    public boolean resumePublishing() {
        PaperYBandPublisher pub = this.publisher;
        if (pub == null) return false;
        if (!pub.resumePublishing()) return false;
        MinecraftServer nms = this.nmsServer;
        if (nms == null && plugin != null && plugin.getServer() instanceof CraftServer craftServer) {
            nms = craftServer.getServer();
        }
        if (nms != null && plugin != null && plugin.getServer() != null) {
            var scheduler = plugin.getServer().getGlobalRegionScheduler();
            if (scheduler != null) {
                MinecraftServer target = nms;
                scheduler.execute(plugin, () -> {
                    for (ServerLevel level : target.getAllLevels()) {
                        seedLoadedChunks(level);
                    }
                });
            }
        }
        LSSLogger.info("vss-mctg Paper: LOD publishing resumed by administrator; reseeded loaded chunks.");
        return true;
    }

    /** Returns a concise runtime status summary suitable for {@code /lsslod mctg status}. */
    public String statusSummary() {
        PaperMctgConfig cfg = this.config;
        PaperYBandPublisher pub = this.publisher;
        SubServerTunnelService tun = this.tunnel;
        if (cfg == null || !cfg.enabled || pub == null) {
            return "vss-mctg Paper: disabled";
        }
        String base = MctgSubServerConfig.formatStatusSummary(
                "vss-mctg Paper", cfg, pub.isStorageWriteHalted(), tun != null && tun.isConnected(), this.regionStore);
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            return base + ", " + od.formatCompactStatus();
        }
        return base + ", onDemand=[enabled=" + cfg.onDemandLodEnabled + ", mode=" + cfg.terrainGenMode + "]";
    }

    /** Returns the on-demand LOD pipeline diagnostics line for {@code /lsslod diag}, or {@code null} when disabled. */
    public String onDemandDiagLineOrNull() {
        PaperMctgConfig cfg = this.config;
        if (cfg == null || !cfg.enabled) {
            return null;
        }
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            return od.formatDiagLine();
        }
        return "OnDemandLOD: enabled=" + cfg.onDemandLodEnabled + ", mode=" + cfg.terrainGenMode + " (inactive)";
    }

    public PaperOnDemandLodService onDemandService() {
        return this.onDemandService;
    }

    /**
     * Single atomic source of truth for the currently published {@code (identity, switchGeneration)} pair.
     * Returns {@code null} when publishing is suspended or mid-rotation so neither Configuration nor Play
     * hooks can ever synthesize a torn {@code (oldIdentity, newGeneration)} pair.
     */
    public IdentitySnapshot identitySnapshot() {
        return this.currentIdentitySnapshot;
    }

    public CdnIdentity identity() {
        IdentitySnapshot snap = identitySnapshot();
        return snap == null ? null : snap.identity();
    }

    /** Authoritative switch generation ({@code >= 1L}) announced in Configuration and Play identity messages. */
    public long currentSwitchGeneration() {
        IdentitySnapshot snap = this.currentIdentitySnapshot;
        return snap != null ? snap.switchGeneration() : Math.max(1L, switchGeneration.get());
    }

    /** Atomically publishes a rotated {@link IdentitySnapshot} (used on live policy rotation and unit tests). */
    IdentitySnapshot publishRotatedIdentitySnapshot(CdnIdentity nextIdentity) {
        if (nextIdentity == null) {
            this.currentIdentitySnapshot = null;
            return null;
        }
        long nextGen = switchGeneration.incrementAndGet();
        IdentitySnapshot snap = new IdentitySnapshot(nextIdentity, nextGen);
        this.currentIdentitySnapshot = snap;
        return snap;
    }

    /**
     * Authoritative server-side decision for whether native MC terrain requests are allowed:
     * <ul>
     *   <li>When CDN is disabled: always allowed;</li>
     *   <li>When {@code !cdnRequired}: allowed symmetrically (matches {@code MctgNeoPermissions},
     *       so clients whose public CDN path fails can fall back even while the internal WS tunnel is up);</li>
     *   <li>When {@code cdnRequired} and CDN is active/connected: denied fail-closed (CDN owns terrain delivery);</li>
     *   <li>When {@code cdnRequired} and CDN is down: allowed ONLY if player holds fallback exemption.</li>
     * </ul>
     */
    public static boolean evaluateServerNativeTerrainAllowed(
            boolean cdnEnabled,
            boolean cdnRequired,
            boolean playerFallbackExempt,
            boolean cdnActive) {
        if (!cdnEnabled) return true;
        if (!cdnRequired) return true;
        if (cdnActive) return false;
        return playerFallbackExempt;
    }

    public static boolean isFallbackExempt(PaperMctgConfig cfg, Player p) {
        if (cfg == null || p == null) return false;
        if (cfg.cdnFallbackAllowOps && p.isOp()) return true;
        if (cfg.isFallbackWhitelisted(p)) return true;
        if (cfg.cdnFallbackPermission != null && !cfg.cdnFallbackPermission.isBlank()
                && p.hasPermission(cfg.cdnFallbackPermission)) {
            return true;
        }
        return cfg.isFallbackGroupMatched(group -> p.hasPermission("group." + group));
    }

    /** Canonical sorted content hash of extra hidden Anti-Xray blocks. */
    public static String computeCanonicalHiddenBlocksFingerprint(Set<Block> blocks) {
        if (blocks == null || blocks.isEmpty()) return "extra:none";
        List<String> names = new ArrayList<>(blocks.size());
        for (Block b : blocks) {
            if (b != null) {
                names.add(PaperIdentityTables.canonicalOf(b.defaultBlockState()));
            }
        }
        Collections.sort(names);
        return "extra:" + String.join(",", names);
    }

    private boolean isPlayerLodEligible(Player player) {
        if (player == null || !player.isOnline()) return false;
        PaperConfig lss = this.lssConfig;
        if (lss != null && lss.requireServicePermission()) {
            return player.hasPermission(LSSPermissions.SERVICE_LSS)
                    && player.hasPermission(LSSPermissions.SERVICE_VSS);
        }
        return true;
    }

    // ---- Direct v22 BridgeControlWire.CHANNEL_LOD_SYNC control plane (delegated to PaperPlayerSyncManager) ----

    void handleInboundSyncMessage(Player player, byte[] message) {
        syncManager.handleInboundSyncMessage(player, message);
    }

    static String normalizeSyncDimKey(String rawDimKey) {
        return CdnUrlSchema.tryNormalizeDimKey(rawDimKey);
    }

    void sendSyncBootstrapToPlayer(Player player) {
        syncManager.sendSyncBootstrapToPlayer(player);
    }

    private void broadcastSyncBootstrapToOnlinePlayers() {
        syncManager.broadcastSyncBootstrapToOnlinePlayers();
    }

    private void refreshPlayerViewsAndSchedule() {
        syncManager.refreshPlayerViewsAndSchedule();
    }

    static long packRegionKey(int rx16, int rz16) {
        return CdnUrlSchema.packCoords(rx16, rz16);
    }

    static List<BridgeControlWire.RegionSnap> collectIncrementalBaselineSnaps(
            V22RegionStore store, PlayerViewState view) {
        return PaperPlayerSyncManager.collectIncrementalBaselineSnaps(store, view);
    }

    static boolean advanceOnDemandScanForView(
            UUID playerId, PlayerViewState view, PaperOnDemandLodService od) {
        return PaperPlayerSyncManager.advanceOnDemandScanForView(playerId, view, od);
    }

    void broadcastBeat15s(BridgeControlWire.Beat15sUpdate beat) {
        syncManager.broadcastBeat15s(beat);
    }

    /** Thin package-private adapter delegating to {@link V22ServerSyncHelper.BeatBroadcastPlan}. */
    static final class BeatBroadcastPlan {
        private final V22ServerSyncHelper.BeatBroadcastPlan delegate;

        BeatBroadcastPlan(BridgeControlWire.Beat15sUpdate beat) {
            this.delegate = new V22ServerSyncHelper.BeatBroadcastPlan(beat);
        }

        List<byte[]> encodeForView(PlayerViewState view) {
            if (view == null || view.desiredRadiusChunks() <= 0 || !delegate.dimKey().equals(view.dimKey())) {
                return List.of();
            }
            return delegate.packetsForPlayer(
                    view.chunkX(), view.chunkZ(), view.desiredRadiusChunks(), BEAT_CULL_MARGIN_CHUNKS);
        }
    }

    static List<BridgeControlWire.RegionBaselineBatch> chunkBaselineBatches(
            String dimKey, List<BridgeControlWire.RegionSnap> snaps) {
        return V22ServerSyncHelper.sliceBaselineBatches(dimKey, snaps);
    }

    static List<BridgeControlWire.Beat15sUpdate> cullAndChunkBeatForView(
            BridgeControlWire.Beat15sUpdate beat, PlayerViewState view) {
        return PaperPlayerSyncManager.cullAndChunkBeatForView(beat, view);
    }

    // ---- Bukkit / Paper Event Listeners ----

    private void syncPlayerOnEnter(Player player, boolean clearPrevious) {
        if (clearPrevious) {
            playerViews.remove(player.getUniqueId());
            syncManager.clearSentBootstrap(player.getUniqueId());
        }
        boolean eligible = isPlayerLodEligible(player);
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            if (clearPrevious || !eligible) {
                od.removePlayer(player.getUniqueId());
            }
            if (eligible) {
                od.updatePlayerPosition(player);
            }
        }
        if (eligible) {
            sendSyncBootstrapToPlayer(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent e) {
        syncPlayerOnEnter(e.getPlayer(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerRegisterChannel(PlayerRegisterChannelEvent e) {
        if (BridgeControlWire.CHANNEL_LOD_SYNC.equals(e.getChannel()) && isPlayerLodEligible(e.getPlayer())) {
            sendSyncBootstrapToPlayer(e.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent e) {
        syncPlayerOnEnter(e.getPlayer(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerRespawn(PlayerRespawnEvent e) {
        Player player = e.getPlayer();
        syncManager.onPlayerRespawn(player, e.getRespawnLocation());
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        playerViews.remove(uuid);
        syncManager.clearSentBootstrap(uuid);
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            od.removePlayer(uuid);
        }
        if (farPlayers != null) {
            farPlayers.onPlayerQuit(uuid);
        }
    }

    /**
     * Downstream callback invoked by {@link dev.vox.lss.paper.PaperWorldHandler} whenever any
     * configured real block/terrain mutation event fires (including {@code LeavesDecayEvent},
     * {@code BlockBurnEvent}, {@code EntityChangeBlockEvent}, custom {@code update_events}, etc.).
     * Never triggered by pass-through {@code ChunkLoadEvent}, preserving zero-edit pass-through savings.
     */
    public void onExternalDirtyColumn(String dimension, int chunkX, int chunkZ) {
        String dimKey = normalizeSyncDimKey(dimension);
        if (dimKey == null) {
            return;
        }
        PaperYBandPublisher pub = this.publisher;
        if (pub != null) {
            pub.markDirtyDim(dimKey, chunkX, chunkZ);
        }
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            od.invalidateChunk(dimKey, chunkX, chunkZ);
        }
    }

    private void markBlockDirty(org.bukkit.block.Block b) {
        if (b != null && b.getWorld() instanceof CraftWorld cw) {
            markChunkDirty(cw, b.getX() >> 4, b.getZ() >> 4);
        }
    }

    private void markChunkDirty(CraftWorld cw, int cx, int cz) {
        ServerLevel handle = cw.getHandle();
        if (publisher != null) {
            publisher.markDirty(handle, cx, cz);
        }
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            od.invalidateChunk(
                    CdnUrlSchema.encodeDimensionKey(handle.dimension().location().toString()), cx, cz);
        }
    }

    /** Single-chunk zero-allocation deduplicator shared by explosion, tree-growth, and piston handlers. */
    private final class ChunkDedupBatch {
        private CraftWorld lastCw;
        private long lastPacked;
        private boolean hasLast;
        private HashSet<Long> seenMulti;

        void mark(org.bukkit.World world, int blockX, int blockZ) {
            if (!(world instanceof CraftWorld cw)) return;
            int cx = blockX >> 4;
            int cz = blockZ >> 4;
            long packed = CdnUrlSchema.packCoords(cx, cz);
            if (hasLast && cw == lastCw) {
                if (packed == lastPacked) return;
                if (seenMulti == null) {
                    seenMulti = new HashSet<>(8);
                    seenMulti.add(lastPacked);
                }
                if (!seenMulti.add(packed)) return;
            } else {
                lastCw = cw;
                lastPacked = packed;
                hasLast = true;
                if (seenMulti != null) {
                    seenMulti.clear();
                    seenMulti.add(packed);
                }
            }
            markChunkDirty(cw, cx, cz);
        }
    }

    /** Deduplicates multi-block dirty marks (explosions / pistons / tree growth) per chunk coordinate. */
    void markBlocksDirtyDeduplicated(List<org.bukkit.block.Block> blocks) {
        if (blocks == null || blocks.isEmpty()) return;
        ChunkDedupBatch batch = new ChunkDedupBatch();
        for (int i = 0, n = blocks.size(); i < n; i++) {
            org.bukkit.block.Block b = blocks.get(i);
            if (b != null) batch.mark(b.getWorld(), b.getX(), b.getZ());
        }
    }

    private void markBlockStatesDirtyDeduplicated(List<org.bukkit.block.BlockState> states) {
        if (states == null || states.isEmpty()) return;
        ChunkDedupBatch batch = new ChunkDedupBatch();
        for (int i = 0, n = states.size(); i < n; i++) {
            org.bukkit.block.BlockState bs = states.get(i);
            if (bs != null) batch.mark(bs.getWorld(), bs.getX(), bs.getZ());
        }
    }

    private void markPistonDirtyDeduplicated(
            org.bukkit.block.Block pistonBlock,
            List<org.bukkit.block.Block> movedBlocks,
            org.bukkit.block.BlockFace dir) {
        if (pistonBlock == null) return;
        org.bukkit.World world = pistonBlock.getWorld();
        int dx = dir == null ? 0 : dir.getModX();
        int dz = dir == null ? 0 : dir.getModZ();
        ChunkDedupBatch batch = new ChunkDedupBatch();
        batch.mark(world, pistonBlock.getX(), pistonBlock.getZ());
        if (movedBlocks == null || movedBlocks.isEmpty()) {
            batch.mark(world, pistonBlock.getX() + dx, pistonBlock.getZ() + dz);
            return;
        }
        for (int i = 0, n = movedBlocks.size(); i < n; i++) {
            org.bukkit.block.Block b = movedBlocks.get(i);
            if (b == null) continue;
            batch.mark(b.getWorld(), b.getX(), b.getZ());
            batch.mark(b.getWorld(), b.getX() + dx, b.getZ() + dz);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFluidLevelChange(FluidLevelChangeEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCauldronLevelChange(CauldronLevelChangeEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent e) {
        org.bukkit.block.Block from = e.getBlock();
        org.bukkit.block.Block to = e.getToBlock();
        markBlockDirty(from);
        if (to != null && (from == null
                || (from.getX() >> 4) != (to.getX() >> 4)
                || (from.getZ() >> 4) != (to.getZ() >> 4)
                || from.getWorld() != to.getWorld())) {
            markBlockDirty(to);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockGrow(BlockGrowEvent e) { markBlockDirty(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent e) {
        markBlockStatesDirtyDeduplicated(e.getBlocks());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        markPistonDirtyDeduplicated(e.getBlock(), e.getBlocks(), e.getDirection());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        markPistonDirtyDeduplicated(e.getBlock(), e.getBlocks(), e.getDirection());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        markBlocksDirtyDeduplicated(e.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        markBlocksDirtyDeduplicated(e.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent e) {
        if (e.getWorld() instanceof CraftWorld cw) {
            int cx = e.getChunk().getX();
            int cz = e.getChunk().getZ();
            PaperOnDemandLodService od = this.onDemandService;
            if (od != null) {
                String dimKey = CdnUrlSchema.encodeDimensionKey(cw.getHandle().dimension().location().toString());
                od.recordChunkLoadEvent(dimKey, cx, cz, e.isNewChunk());
                od.invalidateChunk(dimKey, cx, cz);
            }
            if (publisher != null) {
                publisher.markLoaded(cw.getHandle(), cx, cz, e.isNewChunk());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent e) {
        if (e.getWorld() instanceof CraftWorld cw) {
            int cx = e.getChunk().getX();
            int cz = e.getChunk().getZ();
            if (publisher != null && e.isSaveChunk()) {
                publisher.captureBeforeUnload(cw.getHandle(), cx, cz);
            }
            PaperOnDemandLodService od = this.onDemandService;
            if (od != null) {
                String dimKey = CdnUrlSchema.encodeDimensionKey(cw.getHandle().dimension().location().toString());
                od.recordChunkUnloaded(dimKey, cx, cz);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(org.bukkit.event.world.WorldLoadEvent event) {
        var level = ((CraftWorld) event.getWorld()).getHandle();
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            od.seedWorldLoadedChunks(event.getWorld());
        }
        PaperXrayMaskManager.invalidateWorld(level);
        refreshPolicy(level.getServer(), level, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(org.bukkit.event.world.WorldUnloadEvent event) {
        var level = ((CraftWorld) event.getWorld()).getHandle();
        PaperOnDemandLodService od = this.onDemandService;
        if (od != null) {
            String dimKey = CdnUrlSchema.encodeDimensionKey(level.dimension().location().toString());
            od.clearWorldLoadedChunks(dimKey);
        }
        PaperXrayMaskManager.invalidateWorld(level);
        refreshPolicy(level.getServer(), null, level);
    }

    // ---- Anti-Xray policy monitoring & rotation ----

    private static Map<String, String> captureMasks(MinecraftServer server, ServerLevel loaded, ServerLevel unloaded) {
        var masks = new TreeMap<String, String>();
        for (ServerLevel level : server.getAllLevels()) {
            if (level != unloaded) {
                masks.put(level.dimension().location().toString(),
                        PaperXrayMaskManager.fingerprint(PaperXrayMaskManager.verifiedEntryForActive(level)));
            }
        }
        if (loaded != null) {
            masks.put(loaded.dimension().location().toString(),
                    PaperXrayMaskManager.fingerprint(PaperXrayMaskManager.verifiedEntryForActive(loaded)));
        }
        return masks;
    }

    private CdnIdentity buildIdentity(Map<String, String> masks) {
        var hash = CdnIdentity.computePolicyHash(
                "paper:" + masks,
                extraHiddenFingerprint,
                false,
                config.effectiveRegistryScopeForPolicyHash(registryFingerprint));
        return new CdnIdentity(config.clusterId, config.serverId, config.worldUid, config.incarnation,
                hash, CdnIdentity.CURRENT_SCHEMA_VERSION);
    }

    private synchronized void refreshPolicy(MinecraftServer server, ServerLevel loaded, ServerLevel unloaded) {
        if (tunnel == null || regionStore == null) return;
        var masks = captureMasks(server, loaded, unloaded);
        if (publishedPolicy != null && publishedPolicy.xrayFingerprintsByDimension().equals(masks)) return;
        var next = buildIdentity(masks);
        publishedPolicy = null; // Fail-closed: suspend capture until isolated identity switch completes
        currentIdentitySnapshot = null;
        if (pipeline != null) {
            try {
                pipeline.switchIdentity(next);
            } catch (IOException ioErr) {
                LSSLogger.error("vss-mctg Paper: failed switching V22RegionStore to isolated identity directory "
                        + next.localStorageDirectoryName(), ioErr);
                return;
            }
        }
        if (tunnel.rotateIdentityAndReconnect(next)) {
            publishRotatedIdentitySnapshot(next);
            publishedPolicy = new MctgSubServerConfig.PublishedPolicySnapshot(next, regionStore.currentEpoch(), masks);
            playerViews.clear();
            if (publisher != null) {
                publisher.resumePublishing();
            }
            if (loaded != null) seedLoadedChunks(loaded);
            for (ServerLevel level : server.getAllLevels()) {
                if (level != unloaded && level != loaded) seedLoadedChunks(level);
            }
            broadcastSyncBootstrapToOnlinePlayers();
            LSSLogger.warn("vss-mctg Paper: Anti-Xray policy changed; switched to isolated CDN namespace "
                    + next.cdnNamespace() + " (old identity cache preserved on disk)");
        }
    }

    private void seedLoadedChunks(ServerLevel level) {
        if (level == null || (publisher == null && onDemandService == null)) return;
        var world = level.getWorld();
        if (world == null) return;
        var loaded = world.getLoadedChunks();
        if (loaded == null) return;
        PaperOnDemandLodService od = this.onDemandService;
        PaperYBandPublisher pub = this.publisher;
        String dimKey = od != null
                ? CdnUrlSchema.encodeDimensionKey(level.dimension().location().toString())
                : null;
        for (var chunk : loaded) {
            if (chunk == null) continue;
            int cx = chunk.getX();
            int cz = chunk.getZ();
            if (od != null) {
                od.recordChunkLoaded(dimKey, cx, cz);
            }
            if (pub != null) {
                pub.markLoaded(level, cx, cz, false);
            }
        }
    }

    private void seedLoadedSpawnChunks(MinecraftServer nms) {
        if (publisher == null) return;
        for (ServerLevel lvl : nms.getAllLevels()) {
            var sp = lvl.getSharedSpawnPos();
            int scx = sp.getX() >> 4;
            int scz = sp.getZ() >> 4;
            for (int dx = -8; dx <= 8; dx++) {
                for (int dz = -8; dz <= 8; dz++) {
                    publisher.markLoaded(lvl, scx + dx, scz + dz, false);
                }
            }
        }
    }

    private static String computeRegistryContentFingerprint(MinecraftServer server) {
        List<String> blocks = Arrays.asList(PaperIdentityTables.blockIdentities());
        List<String> biomes = new ArrayList<>();
        server.registryAccess().registryOrThrow(Registries.BIOME).keySet().forEach(k -> biomes.add(k.toString()));
        return RegistryFingerprint.contentOf(blocks, biomes);
    }
}
