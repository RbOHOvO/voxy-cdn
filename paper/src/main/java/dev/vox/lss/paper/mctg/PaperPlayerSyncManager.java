package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.LogThrottle;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.cdn.V22ServerSyncHelper;
import dev.vox.lss.paper.FoliaSupport;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Package-private collaborator for {@link MctgPaperModule} owning the per-player v22 control plane:
 * {@link PlayerViewState} tracking, {@code ClientViewSync} validation, incremental baseline pushes,
 * stationary/moving on-demand scan progression, {@code SyncBootstrap} delivery, and spatially culled
 * 15-second {@code Beat15sUpdate} broadcasts (strictly Folia-safe, zero {@code BukkitScheduler} use).
 */
final class PaperPlayerSyncManager {
    static final int SENT_REGION_RETENTION_MARGIN_CHUNKS = 32;
    /**
     * Beat push margin must cover every chunk of every region retained in {@code sentBaseRegions}
     * ({@code SENT_REGION_RETENTION_MARGIN_CHUNKS + 8} half-region width = 40 chunks) so players
     * turning around never hit an unsynced blind ring.
     */
    static final int BEAT_CULL_MARGIN_CHUNKS = SENT_REGION_RETENTION_MARGIN_CHUNKS + 8;
    /** Throttle interval when all remaining unpublished tiles in view are temporarily in scheduler cooldown. */
    static final long COOLDOWN_RETRY_THROTTLE_NANOS = TimeUnit.SECONDS.toNanos(5L);

    record SentBootstrapState(
            CdnIdentity identity,
            long switchGen,
            String cdnUrl,
            int maxStreams,
            boolean effectiveCdnRequired) {}

    static class PlayerViewState {
        private final String dimKey;
        private volatile int chunkX;
        private volatile int chunkZ;
        private volatile int desiredRadiusChunks;
        private volatile int lastBaselineRx16;
        private volatile int lastBaselineRz16;
        private volatile int lastScanCx;
        private volatile int lastScanCz;
        private volatile boolean pendingScanComplete;
        private volatile long nextCooldownRetryNanos;
        private volatile int stationaryBaselineTickCounter;
        final Set<Long> sentBaseRegions = ConcurrentHashMap.newKeySet();

        PlayerViewState(
                String dimKey,
                int chunkX,
                int chunkZ,
                int desiredRadiusChunks,
                int lastBaselineRx16,
                int lastBaselineRz16) {
            this.dimKey = dimKey;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.desiredRadiusChunks = desiredRadiusChunks;
            this.lastBaselineRx16 = lastBaselineRx16;
            this.lastBaselineRz16 = lastBaselineRz16;
            this.lastScanCx = chunkX;
            this.lastScanCz = chunkZ;
            this.pendingScanComplete = false;
            this.nextCooldownRetryNanos = 0L;
        }

        String dimKey() { return dimKey; }
        int chunkX() { return chunkX; }
        int chunkZ() { return chunkZ; }
        int desiredRadiusChunks() { return desiredRadiusChunks; }
        int lastBaselineRx16() { return lastBaselineRx16; }
        int lastBaselineRz16() { return lastBaselineRz16; }
        int lastScanCx() { return lastScanCx; }
        int lastScanCz() { return lastScanCz; }
        boolean pendingScanComplete() { return pendingScanComplete; }
        boolean isCooldownRetryThrottled(long nowNanos) { return nextCooldownRetryNanos > nowNanos; }

        void updateFromViewSync(int cx, int cz, int radiusChunks, int rx16, int rz16) {
            this.chunkX = cx;
            this.chunkZ = cz;
            this.desiredRadiusChunks = radiusChunks;
            this.lastBaselineRx16 = rx16;
            this.lastBaselineRz16 = rz16;
            this.pendingScanComplete = false;
            this.nextCooldownRetryNanos = 0L;
        }

        void updatePosition(int cx, int cz, int rx16, int rz16) {
            this.chunkX = cx;
            this.chunkZ = cz;
            this.lastBaselineRx16 = rx16;
            this.lastBaselineRz16 = rz16;
        }

        void recordScanProgress(int scanCx, int scanCz, boolean scanComplete, long nextRetryNanos) {
            this.lastScanCx = scanCx;
            this.lastScanCz = scanCz;
            this.pendingScanComplete = scanComplete;
            this.nextCooldownRetryNanos = scanComplete ? 0L : nextRetryNanos;
        }

        void setPendingScanComplete(boolean complete) {
            this.pendingScanComplete = complete;
            if (!complete) {
                this.nextCooldownRetryNanos = 0L;
            }
        }

        void resetSentBaselineState() {
            this.sentBaseRegions.clear();
            this.pendingScanComplete = false;
            this.nextCooldownRetryNanos = 0L;
            this.stationaryBaselineTickCounter = 0;
        }

        boolean shouldRunStationaryBaselineScan() {
            return (++this.stationaryBaselineTickCounter & 1) == 0;
        }
    }

    private final JavaPlugin plugin;
    private final ConcurrentHashMap<UUID, MctgPaperModule.PlayerViewState> playerViews;
    private final ConcurrentHashMap<UUID, SentBootstrapState> lastSentBootstraps = new ConcurrentHashMap<>();
    private final Supplier<PaperMctgConfig> configSupplier;
    private final Supplier<V22RegionStore> storeSupplier;
    private final Supplier<SubServerTunnelService> tunnelSupplier;
    private final Supplier<PaperOnDemandLodService> onDemandSupplier;
    private final Supplier<MctgPaperModule.IdentitySnapshot> identitySnapshotSupplier;
    private final Predicate<Player> eligibilityCheck;
    private final LogThrottle malformedSyncLog = new LogThrottle(60_000L);
    private volatile String lastBootstrappedCdnUrl = "";

    PaperPlayerSyncManager(
            JavaPlugin plugin,
            ConcurrentHashMap<UUID, MctgPaperModule.PlayerViewState> playerViews,
            Supplier<PaperMctgConfig> configSupplier,
            Supplier<V22RegionStore> storeSupplier,
            Supplier<SubServerTunnelService> tunnelSupplier,
            Supplier<PaperOnDemandLodService> onDemandSupplier,
            Supplier<MctgPaperModule.IdentitySnapshot> identitySnapshotSupplier,
            Predicate<Player> eligibilityCheck) {
        this.plugin = plugin;
        this.playerViews = playerViews;
        this.configSupplier = configSupplier;
        this.storeSupplier = storeSupplier;
        this.tunnelSupplier = tunnelSupplier;
        this.onDemandSupplier = onDemandSupplier;
        this.identitySnapshotSupplier = identitySnapshotSupplier;
        this.eligibilityCheck = eligibilityCheck;
    }

    void reset() {
        playerViews.clear();
        lastSentBootstraps.clear();
        lastBootstrappedCdnUrl = "";
    }

    void clearSentBootstrap(UUID uuid) {
        if (uuid != null) {
            lastSentBootstraps.remove(uuid);
        }
    }

    void removePlayer(UUID uuid) {
        if (uuid != null) {
            playerViews.remove(uuid);
            lastSentBootstraps.remove(uuid);
        }
    }

    void onAuthenticatedCdnUrl(String cdnUrl) {
        String normalizedUrl = cdnUrl == null ? "" : cdnUrl.trim();
        this.lastBootstrappedCdnUrl = normalizedUrl;
        broadcastSyncBootstrapToOnlinePlayers();
    }

    void handleInboundSyncMessage(Player player, byte[] message) {
        if (player == null || message == null || !eligibilityCheck.test(player)) {
            return;
        }
        BridgeControlWire.ControlMessage decoded;
        try {
            decoded = BridgeControlWire.decode(message);
        } catch (RuntimeException bad) {
            long released = malformedSyncLog.recordAndTryAcquire(System.nanoTime() / 1_000_000L);
            if (released > 0) {
                String suffix = released > 1 ? " (+" + (released - 1) + " more suppressed)" : "";
                LSSLogger.warn("[vss-mctg] Ignoring malformed v22 sync packet from "
                        + player.getName() + ": " + bad.getMessage() + suffix);
            }
            return;
        }
        if (!(decoded instanceof BridgeControlWire.ClientViewSync viewSync)) {
            return;
        }
        PaperMctgConfig cfg = configSupplier.get();
        V22RegionStore store = storeSupplier.get();
        if (cfg == null || !cfg.enabled || store == null) {
            return;
        }
        String msgDim = CdnUrlSchema.tryNormalizeDimKey(viewSync.dimKey());
        if (msgDim == null) {
            return;
        }
        int effectiveRadius = Math.clamp(
                viewSync.desiredRadiusChunks(), 0, Math.max(16, cfg.maxClientRequestedDistanceChunks));
        runOnPlayerThread(player, () -> {
            if (!player.isOnline() || !eligibilityCheck.test(player)) {
                playerViews.remove(player.getUniqueId());
                return;
            }
            String authDim = PaperOnDemandLodService.encodeWorldDimensionKey(player.getWorld());
            if (authDim == null || authDim.isBlank() || !authDim.equals(msgDim)) {
                return;
            }
            Location loc = player.getLocation();
            int cx = loc.getBlockX() >> 4;
            int cz = loc.getBlockZ() >> 4;
            int rx16 = CdnUrlSchema.chunkToBaseCoord(cx);
            int rz16 = CdnUrlSchema.chunkToBaseCoord(cz);
            MctgPaperModule.PlayerViewState view = playerViews.compute(player.getUniqueId(), (id, existing) -> {
                if (existing != null && authDim.equals(existing.dimKey())) {
                    existing.updateFromViewSync(cx, cz, effectiveRadius, rx16, rz16);
                    return existing;
                }
                return new MctgPaperModule.PlayerViewState(authDim, cx, cz, effectiveRadius, rx16, rz16);
            });

            if (effectiveRadius > 0) {
                List<BridgeControlWire.RegionSnap> snaps = collectIncrementalBaselineSnaps(store, view);
                if (!snaps.isEmpty()) {
                    sendBaselineBatchesOnOwnerThread(player, authDim, snaps);
                }
                PaperOnDemandLodService od = onDemandSupplier.get();
                if (od != null) {
                    advanceOnDemandScanForView(player.getUniqueId(), view, od);
                }
            } else {
                view.sentBaseRegions.clear();
                view.setPendingScanComplete(true);
            }
        });
    }

    static boolean computeEffectiveCdnRequired(
            PaperMctgConfig cfg, boolean globalCdnRequired, Player player) {
        return globalCdnRequired && !MctgPaperModule.isFallbackExempt(cfg, player);
    }

    void sendSyncBootstrapToPlayer(Player player) {
        sendSyncBootstrapToPlayer(player, true);
    }

    void sendSyncBootstrapToPlayer(Player player, boolean forceSendWhenUnchanged) {
        if (player == null) return;
        MctgPaperModule.IdentitySnapshot idSnap = identitySnapshotSupplier.get();
        SubServerTunnelService tun = tunnelSupplier.get();
        PaperMctgConfig cfg = configSupplier.get();
        if (idSnap == null || idSnap.identity() == null || tun == null || cfg == null || !cfg.enabled) return;
        String cdnUrl = tun.effectiveCdnBaseUrl();
        if (cdnUrl == null || cdnUrl.isBlank()) return;
        String trimmedUrl = cdnUrl.trim();
        if (!trimmedUrl.equals(this.lastBootstrappedCdnUrl)) {
            this.lastBootstrappedCdnUrl = trimmedUrl;
        }
        boolean rawCdnReq = tun.effectiveCdnRequired();
        boolean effectiveCdnReq = computeEffectiveCdnRequired(cfg, rawCdnReq, player);
        CdnIdentity id = idSnap.identity();
        long gen = idSnap.switchGeneration();
        SentBootstrapState targetState = new SentBootstrapState(
                id, gen, trimmedUrl, cfg.maxConcurrentStreamsPerPlayer, effectiveCdnReq);

        UUID playerUuid = player.getUniqueId();
        SentBootstrapState prevSent = playerUuid == null ? null : lastSentBootstraps.get(playerUuid);
        boolean bootstrapChanged = prevSent == null || !prevSent.equals(targetState);
        if (!bootstrapChanged && !forceSendWhenUnchanged) {
            return;
        }
        if (bootstrapChanged && playerUuid != null) {
            PlayerViewState existingView = playerViews.get(playerUuid);
            if (existingView != null) {
                existingView.resetSentBaselineState();
            }
            lastSentBootstraps.put(playerUuid, targetState);
        }
        // Send CanonicalIdentityMsg BEFORE SyncBootstrap so online clients accept rotated namespaces
        // (e.g. after live Anti-Xray policy rotation) instead of dropping SyncBootstrap on identity mismatch.
        byte[] identityFrame = BridgeControlWire.encode(new BridgeControlWire.CanonicalIdentityMsg(id, gen));
        byte[] bootstrapFrame = BridgeControlWire.encode(new BridgeControlWire.SyncBootstrap(
                id, gen, trimmedUrl, cfg.maxConcurrentStreamsPerPlayer, effectiveCdnReq));
        runOnPlayerThread(player, () -> {
            if (!player.isOnline() || !eligibilityCheck.test(player)) return;
            sendSyncBytesOnOwnerThread(player, identityFrame);
            sendSyncBytesOnOwnerThread(player, bootstrapFrame);
        });
    }

    void broadcastSyncBootstrapToOnlinePlayers() {
        if (Bukkit.getServer() == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            sendSyncBootstrapToPlayer(player, false);
        }
    }

    void onPlayerRespawn(Player player, Location respawnLocation) {
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        if (uuid == null) return;
        Location targetLoc = respawnLocation != null ? respawnLocation : player.getLocation();
        if (targetLoc == null || targetLoc.getWorld() == null) return;
        String respawnDim = PaperOnDemandLodService.encodeWorldDimensionKey(targetLoc.getWorld());
        if (respawnDim == null || respawnDim.isBlank()) return;
        int cx = targetLoc.getBlockX() >> 4;
        int cz = targetLoc.getBlockZ() >> 4;
        int rx16 = CdnUrlSchema.chunkToBaseCoord(cx);
        int rz16 = CdnUrlSchema.chunkToBaseCoord(cz);

        PaperOnDemandLodService od = onDemandSupplier.get();
        if (!eligibilityCheck.test(player)) {
            playerViews.remove(uuid);
            if (od != null) od.removePlayer(uuid);
            return;
        }
        if (od != null) {
            od.updatePlayerPosition(uuid, respawnDim, cx, cz);
        }
        PlayerViewState existing = playerViews.get(uuid);
        if (existing == null) {
            return;
        }
        if (!respawnDim.equals(existing.dimKey())) {
            // Cross-world death respawn: purge stale dimension view and await new world's ClientViewSync
            playerViews.remove(uuid);
            return;
        }
        // Same-world respawn: clear sentBaseRegions & align respawn coordinates immediately
        existing.resetSentBaselineState();
        existing.updatePosition(cx, cz, rx16, rz16);
        V22RegionStore store = storeSupplier.get();
        if (existing.desiredRadiusChunks() > 0 && store != null) {
            runOnPlayerThread(player, () -> {
                if (!player.isOnline() || !eligibilityCheck.test(player)) return;
                List<BridgeControlWire.RegionSnap> snaps = collectIncrementalBaselineSnaps(store, existing);
                if (!snaps.isEmpty()) {
                    sendBaselineBatchesOnOwnerThread(player, respawnDim, snaps);
                }
                PaperOnDemandLodService liveOd = onDemandSupplier.get();
                if (liveOd != null) {
                    advanceOnDemandScanForView(uuid, existing, liveOd);
                }
            });
        }
    }

    void refreshPlayerViewsAndSchedule() {
        if (Bukkit.getServer() == null) return;
        V22RegionStore store = storeSupplier.get();
        PaperOnDemandLodService od = onDemandSupplier.get();
        for (Player player : Bukkit.getOnlinePlayers()) {
            runOnPlayerThread(player, () -> {
                if (!player.isOnline() || !eligibilityCheck.test(player)) {
                    playerViews.remove(player.getUniqueId());
                    if (od != null) od.removePlayer(player.getUniqueId());
                    return;
                }
                if (od != null) {
                    od.updatePlayerPosition(player);
                }
                PlayerViewState prev = playerViews.get(player.getUniqueId());
                if (prev == null || prev.desiredRadiusChunks() <= 0 || store == null) {
                    return;
                }
                String authDim = PaperOnDemandLodService.encodeWorldDimensionKey(player.getWorld());
                if (authDim == null || !authDim.equals(prev.dimKey())) {
                    return;
                }
                Location loc = player.getLocation();
                int cx = loc.getBlockX() >> 4;
                int cz = loc.getBlockZ() >> 4;
                int rx16 = CdnUrlSchema.chunkToBaseCoord(cx);
                int rz16 = CdnUrlSchema.chunkToBaseCoord(cz);
                boolean crossedRegion = (rx16 != prev.lastBaselineRx16() || rz16 != prev.lastBaselineRz16());
                boolean movedFarEnoughForScan = Math.max(
                        Math.abs(cx - prev.lastScanCx()), Math.abs(cz - prev.lastScanCz())) >= 8;
                prev.updatePosition(cx, cz, rx16, rz16);
                if (crossedRegion) {
                    prev.setPendingScanComplete(false);
                    List<BridgeControlWire.RegionSnap> snaps = collectIncrementalBaselineSnaps(store, prev);
                    if (!snaps.isEmpty()) {
                        sendBaselineBatchesOnOwnerThread(player, authDim, snaps);
                    }
                    if (od != null) {
                        advanceOnDemandScanForView(player.getUniqueId(), prev, od);
                    }
                } else {
                    if (prev.shouldRunStationaryBaselineScan()) {
                        List<BridgeControlWire.RegionSnap> snaps = collectIncrementalBaselineSnaps(store, prev);
                        if (!snaps.isEmpty()) {
                            sendBaselineBatchesOnOwnerThread(player, authDim, snaps);
                        }
                    }
                    if (movedFarEnoughForScan
                            || (!prev.pendingScanComplete() && !prev.isCooldownRetryThrottled(System.nanoTime()))) {
                        if (movedFarEnoughForScan) {
                            prev.setPendingScanComplete(false);
                        }
                        if (od != null) {
                            advanceOnDemandScanForView(player.getUniqueId(), prev, od);
                        }
                    }
                }
            });
        }
    }

    void broadcastBeat15s(BridgeControlWire.Beat15sUpdate beat) {
        if (Bukkit.getServer() == null) {
            return;
        }
        V22ServerSyncHelper.BeatBroadcastPlan plan = V22ServerSyncHelper.BeatBroadcastPlan.create(beat);
        if (plan == null) {
            return;
        }
        String dimKey = plan.dimKey();
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerViewState view = playerViews.get(player.getUniqueId());
            if (view == null || view.desiredRadiusChunks() <= 0 || !dimKey.equals(view.dimKey())) {
                continue;
            }
            List<byte[]> encodedPackets = plan.packetsForPlayer(
                    view.chunkX(), view.chunkZ(), view.desiredRadiusChunks(), BEAT_CULL_MARGIN_CHUNKS);
            if (encodedPackets.isEmpty()) {
                continue;
            }
            runOnPlayerThread(player, () -> {
                if (!player.isOnline() || !eligibilityCheck.test(player)) return;
                for (byte[] bytes : encodedPackets) {
                    sendSyncBytesOnOwnerThread(player, bytes);
                }
            });
        }
    }

    /**
     * Collects only newly entered 16×16 regions not yet tracked in {@code view.sentBaseRegions},
     * while pruning far-away regions beyond {@code desiredRadiusChunks + SENT_REGION_RETENTION_MARGIN_CHUNKS}.
     */
    static List<BridgeControlWire.RegionSnap> collectIncrementalBaselineSnaps(
            V22RegionStore store, PlayerViewState view) {
        if (store == null || view == null || view.desiredRadiusChunks() <= 0 || view.dimKey() == null) {
            return List.of();
        }
        V22ServerSyncHelper.pruneOutOfWindowSentRegions(
                view.sentBaseRegions, view.chunkX(), view.chunkZ(),
                view.desiredRadiusChunks(), SENT_REGION_RETENTION_MARGIN_CHUNKS);
        return V22ServerSyncHelper.collectUnsentBaselineRegions(
                store, view.dimKey(), view.chunkX(), view.chunkZ(),
                view.desiredRadiusChunks(), view.sentBaseRegions);
    }

    /**
     * Advances server-driven on-demand tile scanning for {@code view} by one wave and marks
     * {@code pendingScanComplete} ONLY when zero unpublished in-border tiles remain in radius
     * (never mistaking tiles temporarily in failure cooldown for a completed scan).
     */
    static boolean advanceOnDemandScanForView(
            UUID playerId, PlayerViewState view, PaperOnDemandLodService od) {
        if (playerId == null || view == null || od == null || view.desiredRadiusChunks() <= 0) {
            if (view != null) {
                view.setPendingScanComplete(true);
            }
            return false;
        }
        PaperOnDemandLodService.ScheduleStepResult step = od.scheduleAroundPlayerStep(
                playerId, view.dimKey(), view.chunkX(), view.chunkZ(), view.desiredRadiusChunks());
        boolean fullyComplete = step.candidateCount() == 0 && !step.hasUnpublishedCoolingDown();
        long nextRetryNanos = (!fullyComplete && step.candidateCount() == 0 && step.hasUnpublishedCoolingDown())
                ? System.nanoTime() + COOLDOWN_RETRY_THROTTLE_NANOS
                : 0L;
        view.recordScanProgress(view.chunkX(), view.chunkZ(), fullyComplete, nextRetryNanos);
        return step.acceptedCount() > 0;
    }

    static List<BridgeControlWire.Beat15sUpdate> cullAndChunkBeatForView(
            BridgeControlWire.Beat15sUpdate beat, PlayerViewState view) {
        if (beat == null || view == null || !beat.dimKey().equals(view.dimKey()) || view.desiredRadiusChunks() <= 0) {
            return List.of();
        }
        return V22ServerSyncHelper.cullAndSliceBeat(
                beat, view.chunkX(), view.chunkZ(), view.desiredRadiusChunks(), BEAT_CULL_MARGIN_CHUNKS);
    }

    private void sendBaselineBatchesOnOwnerThread(
            Player player, String dimKey, List<BridgeControlWire.RegionSnap> snaps) {
        for (byte[] encoded : V22ServerSyncHelper.encodeBaselineBatches(dimKey, snaps)) {
            sendSyncBytesOnOwnerThread(player, encoded);
        }
    }

    private void sendSyncBytesOnOwnerThread(Player player, byte[] encoded) {
        if (plugin == null || !plugin.isEnabled() || player == null || !player.isOnline()) return;
        try {
            player.sendPluginMessage(plugin, BridgeControlWire.CHANNEL_LOD_SYNC, encoded);
        } catch (RuntimeException ignored) {
        }
    }

    private void runOnPlayerThread(Player player, Runnable action) {
        if (player == null || action == null) return;
        try {
            if (FoliaSupport.IS_FOLIA) {
                if (plugin != null && plugin.isEnabled()) {
                    player.getScheduler().run(plugin, task -> action.run(), null);
                }
            } else if (Bukkit.getServer() != null && Bukkit.isPrimaryThread()) {
                action.run();
            } else if (plugin != null && plugin.isEnabled() && plugin.getServer() != null) {
                plugin.getServer().getGlobalRegionScheduler().execute(plugin, action);
            }
        } catch (RuntimeException ignored) {
        }
    }
}
