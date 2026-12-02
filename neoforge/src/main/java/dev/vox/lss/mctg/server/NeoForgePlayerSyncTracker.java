package dev.vox.lss.mctg.server;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.CdnUrlSchema;
import dev.vox.lss.common.cdn.SubServerTunnelService;
import dev.vox.lss.common.cdn.V22RegionStore;
import dev.vox.lss.common.cdn.V22ServerSyncHelper;
import dev.vox.lss.mctg.net.MctgPayloads;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Package-private player view, dimension-switch, incremental region baseline, and 15-second beat
 * broadcast coordinator for {@link MctgNeoServer}.
 */
final class NeoForgePlayerSyncTracker {
    static final int MAX_WIRE_SLICE_BYTES = V22ServerSyncHelper.DEFAULT_MAX_WIRE_SLICE_BYTES;
    private static final int DEFAULT_PLAYER_VIEW_RADIUS = 128;

    record SentBootstrapState(
            CdnIdentity identity,
            long switchGen,
            String cdnUrl,
            int maxStreams,
            boolean effectiveCdnRequired) {}

    static class PlayerSyncView {
        volatile String dimKey;
        volatile int desiredRadiusChunks = DEFAULT_PLAYER_VIEW_RADIUS;
        volatile boolean bootstrapSent = false;
        volatile boolean clientViewConfirmed = false;
        volatile SentBootstrapState lastSentBootstrap = null;
        final Set<Long> sentBaseRegions = ConcurrentHashMap.newKeySet();

        void onLoginOrDimensionSwitch(String nextDimKey) {
            this.dimKey = nextDimKey;
            this.clientViewConfirmed = false;
            this.sentBaseRegions.clear();
        }

        void onBootstrapRePush(String liveDimKey) {
            if (liveDimKey != null && !liveDimKey.equals(this.dimKey)) {
                this.dimKey = liveDimKey;
                this.clientViewConfirmed = false;
            }
            this.sentBaseRegions.clear();
        }

        boolean shouldSkipBootstrapRePush(SentBootstrapState candidate, String liveDimKey) {
            return this.bootstrapSent
                    && candidate != null
                    && candidate.equals(this.lastSentBootstrap)
                    && Objects.equals(liveDimKey, this.dimKey);
        }

        boolean onForceBaselineReset(String liveDimKey, String msgDimKey) {
            if (liveDimKey == null || !liveDimKey.equals(msgDimKey)) {
                return false;
            }
            this.dimKey = liveDimKey;
            this.sentBaseRegions.clear();
            return true;
        }

        boolean onClientViewSync(String liveDimKey, String msgDimKey, int clampedRadius) {
            if (liveDimKey == null || !liveDimKey.equals(msgDimKey)) {
                return false;
            }
            if (!liveDimKey.equals(this.dimKey)) {
                this.dimKey = liveDimKey;
                this.sentBaseRegions.clear();
            }
            this.desiredRadiusChunks = clampedRadius;
            this.clientViewConfirmed = true;
            return true;
        }

        boolean isReadyForIncrementalBaseline(String liveDimKey) {
            if (!this.bootstrapSent || liveDimKey == null) {
                return false;
            }
            if (!liveDimKey.equals(this.dimKey)) {
                this.dimKey = liveDimKey;
                this.clientViewConfirmed = false;
                this.sentBaseRegions.clear();
                return false;
            }
            return this.clientViewConfirmed;
        }

        void resetForPolicyRotation() {
            this.bootstrapSent = false;
            this.clientViewConfirmed = false;
            this.lastSentBootstrap = null;
            this.sentBaseRegions.clear();
        }

        boolean onRespawn(String respawnDim) {
            boolean sameDim = respawnDim != null && respawnDim.equals(this.dimKey);
            if (!sameDim) {
                onLoginOrDimensionSwitch(respawnDim);
            } else {
                this.sentBaseRegions.clear();
            }
            return sameDim;
        }
    }

    private final ConcurrentHashMap<UUID, MctgNeoServer.PlayerSyncView> playerViews = new ConcurrentHashMap<>();

    void clear() {
        playerViews.clear();
    }

    void resetAllForPolicyRotation() {
        playerViews.values().forEach(PlayerSyncView::resetForPolicyRotation);
    }

    void onPlayerLoggedIn(
            ServerPlayer sp,
            MctgServerConfig cfg,
            CdnIdentity id,
            long switchGen,
            SubServerTunnelService tun,
            NeoForgeOnDemandLodService od) {
        if (cfg == null || !cfg.enabled || !MctgNeoPermissions.canReceiveLod(sp)) return;
        MctgNeoServer.PlayerSyncView view = playerViews.computeIfAbsent(
                sp.getUUID(), ignored -> new MctgNeoServer.PlayerSyncView());
        view.onLoginOrDimensionSwitch(NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel()));
        sendBootstrapToPlayer(sp, view, cfg, id, switchGen, tun);
        if (od != null) {
            od.updatePlayerPosition(sp);
        }
    }

    void onPlayerLoggedOut(UUID uuid, NeoForgeOnDemandLodService od, NeoForgeFarPlayerRichBroadcaster fp) {
        playerViews.remove(uuid);
        if (od != null) od.removePlayer(uuid);
        if (fp != null) fp.onPlayerLogout(uuid);
    }

    void onPlayerChangedDimension(
            ServerPlayer sp,
            MctgServerConfig cfg,
            CdnIdentity id,
            long switchGen,
            SubServerTunnelService tun,
            NeoForgeOnDemandLodService od) {
        if (cfg == null || !cfg.enabled) return;
        MctgNeoServer.PlayerSyncView view = playerViews.computeIfAbsent(
                sp.getUUID(), ignored -> new MctgNeoServer.PlayerSyncView());
        // Only reset dimension view state and clear sentBaseRegions; wait for client's ClientViewSync
        // for the new dimension before pushing RegionBaselineBatch so pre-ClientTick packets are never lost!
        view.onLoginOrDimensionSwitch(NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel()));

        if (od != null) {
            od.removePlayer(sp.getUUID());
            if (MctgNeoPermissions.canReceiveLod(sp)) {
                od.updatePlayerPosition(sp);
            }
        }
        if (MctgNeoPermissions.canReceiveLod(sp) && !view.bootstrapSent) {
            sendBootstrapToPlayer(sp, view, cfg, id, switchGen, tun);
        }
    }

    void onPlayerRespawn(
            ServerPlayer sp,
            MctgServerConfig cfg,
            CdnIdentity id,
            long switchGen,
            SubServerTunnelService tun,
            V22RegionStore store,
            NeoForgeOnDemandLodService od) {
        if (cfg == null || !cfg.enabled || sp == null) return;
        String respawnDim = NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel());
        MctgNeoServer.PlayerSyncView view = playerViews.computeIfAbsent(
                sp.getUUID(), ignored -> new MctgNeoServer.PlayerSyncView());
        boolean sameDim = view.onRespawn(respawnDim);
        if (!sameDim) {
            if (od != null) {
                od.removePlayer(sp.getUUID());
                if (MctgNeoPermissions.canReceiveLod(sp)) {
                    od.updatePlayerPosition(sp);
                }
            }
            if (MctgNeoPermissions.canReceiveLod(sp) && !view.bootstrapSent) {
                sendBootstrapToPlayer(sp, view, cfg, id, switchGen, tun);
            }
        } else {
            // Same-dimension respawn (including <2s doImmediateRespawn far-to-bed return):
            // sentBaseRegions already cleared by view.onRespawn so aborted death Base downloads re-offer immediately.
            if (MctgNeoPermissions.canReceiveLod(sp)) {
                if (!view.bootstrapSent) {
                    sendBootstrapToPlayer(sp, view, cfg, id, switchGen, tun);
                }
                if (view.clientViewConfirmed && store != null) {
                    pushBaselineForPlayer(sp, view, store);
                }
                if (od != null) {
                    od.scheduleAroundPlayer(sp, view.desiredRadiusChunks);
                }
            } else if (od != null) {
                od.removePlayer(sp.getUUID());
            }
        }
    }

    void onClientBridgeControl(
            Player player,
            byte[] data,
            MctgServerConfig cfg,
            V22RegionStore store,
            NeoForgeOnDemandLodService od) {
        if (!(player instanceof ServerPlayer sp) || data == null) return;
        if (cfg == null || !cfg.enabled || !MctgNeoPermissions.canReceiveLod(sp)) return;
        try {
            var msg = BridgeControlWire.decode(data);
            if (msg instanceof BridgeControlWire.ClientViewSync viewMsg) {
                String liveDim = NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel());
                String msgDim = CdnUrlSchema.tryNormalizeDimKey(viewMsg.dimKey());
                MctgNeoServer.PlayerSyncView view = playerViews.computeIfAbsent(
                        sp.getUUID(), ignored -> new MctgNeoServer.PlayerSyncView());
                if (viewMsg.desiredRadiusChunks() == 0) {
                    view.onForceBaselineReset(liveDim, msgDim);
                    return;
                }
                int clampedRadius = Math.clamp(
                        viewMsg.desiredRadiusChunks(), 16, cfg.maxClientRequestedDistanceChunks);
                if (!view.onClientViewSync(liveDim, msgDim, clampedRadius)) {
                    return;
                }
                pushBaselineForPlayer(sp, view, store);
                if (od != null) {
                    od.scheduleAroundPlayer(sp, clampedRadius);
                }
            }
        } catch (RuntimeException e) {
            LSSLogger.warn("vss-mctg: ignored malformed C2S v22 control frame from "
                    + sp.getGameProfile().getName() + ": " + e.getMessage());
        }
    }

    void pushBootstrapToAllOnline(
            MinecraftServer server,
            MctgServerConfig cfg,
            CdnIdentity id,
            long switchGen,
            SubServerTunnelService tun) {
        if (server == null || cfg == null || id == null) return;
        String cdnUrl = effectiveCdnBaseUrl(cfg, tun);
        if (cdnUrl.isEmpty()) return;
        boolean rawCdnReq = tun != null ? tun.effectiveCdnRequired() : cfg.cdnRequired;
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (sp == null || sp.hasDisconnected() || !MctgNeoPermissions.canReceiveLod(sp)) continue;
            MctgNeoServer.PlayerSyncView view = playerViews.computeIfAbsent(
                    sp.getUUID(), ignored -> new MctgNeoServer.PlayerSyncView());
            String liveDim = NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel());
            boolean effectiveCdnReq = computeEffectiveCdnRequired(cfg, rawCdnReq, sp);
            SentBootstrapState target = new SentBootstrapState(
                    id, switchGen, cdnUrl, cfg.maxConcurrentStreamsPerPlayer, effectiveCdnReq);
            if (view.shouldSkipBootstrapRePush(target, liveDim)) {
                continue;
            }
            view.onBootstrapRePush(liveDim);
            sendBootstrapToPlayer(sp, view, cfg, id, switchGen, tun);
        }
    }

    static boolean computeEffectiveCdnRequired(
            MctgServerConfig cfg, boolean globalCdnRequired, ServerPlayer sp) {
        return !MctgNeoPermissions.isNativeFallbackAllowed(cfg, globalCdnRequired, sp);
    }

    static boolean computeEffectiveCdnRequired(
            MctgServerConfig cfg,
            boolean globalCdnRequired,
            boolean whitelisted,
            boolean hasRequiredOpLevel,
            boolean holdsPermNode,
            boolean holdsGroup) {
        return !MctgNeoPermissions.isNativeFallbackAllowed(
                cfg, globalCdnRequired, whitelisted, hasRequiredOpLevel, holdsPermNode, holdsGroup);
    }

    private static void sendBootstrapToPlayer(
            ServerPlayer sp,
            PlayerSyncView view,
            MctgServerConfig cfg,
            CdnIdentity id,
            long switchGen,
            SubServerTunnelService tun) {
        if (cfg == null || id == null || sp == null || sp.hasDisconnected()) return;
        String cdnUrl = effectiveCdnBaseUrl(cfg, tun);
        if (cdnUrl.isEmpty()) {
            return; // Wait for tunnel HelloAck to provide cdnPublicBaseUrl
        }
        boolean rawCdnReq = tun != null ? tun.effectiveCdnRequired() : cfg.cdnRequired;
        boolean effectiveCdnReq = computeEffectiveCdnRequired(cfg, rawCdnReq, sp);
        MctgPayloads.sendBridgeCtrlToPlayer(sp,
                BridgeControlWire.encode(new BridgeControlWire.CanonicalIdentityMsg(id, switchGen)));
        boolean sent = MctgPayloads.sendBridgeCtrlToPlayer(sp,
                BridgeControlWire.encode(new BridgeControlWire.SyncBootstrap(
                        id, switchGen, cdnUrl, cfg.maxConcurrentStreamsPerPlayer, effectiveCdnReq)));
        if (sent) {
            view.bootstrapSent = true;
            view.lastSentBootstrap = new SentBootstrapState(
                    id, switchGen, cdnUrl, cfg.maxConcurrentStreamsPerPlayer, effectiveCdnReq);
        }
    }

    private static String effectiveCdnBaseUrl(MctgServerConfig cfg, SubServerTunnelService tun) {
        if (tun != null) {
            String u = tun.effectiveCdnBaseUrl();
            if (u != null && !u.isBlank()) return u.trim();
        }
        return cfg.cdnPublicBaseUrl == null ? "" : cfg.cdnPublicBaseUrl.trim();
    }

    void pushIncrementalBaselinesForOnlinePlayers(MinecraftServer server, V22RegionStore store) {
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (sp == null || sp.hasDisconnected() || !MctgNeoPermissions.canReceiveLod(sp)) continue;
            MctgNeoServer.PlayerSyncView view = playerViews.get(sp.getUUID());
            if (view == null) continue;
            String liveDim = NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel());
            if (!view.isReadyForIncrementalBaseline(liveDim)) continue;
            pushBaselineForPlayer(sp, view, store);
        }
    }

    private static void pushBaselineForPlayer(ServerPlayer sp, PlayerSyncView view, V22RegionStore store) {
        String dimKey = view.dimKey;
        if (store == null || dimKey == null || sp == null || sp.hasDisconnected()) return;
        ChunkPos cp = sp.chunkPosition();
        MctgNeoServer.pruneOutOfWindowSentRegions(view.sentBaseRegions, cp.x, cp.z, view.desiredRadiusChunks);

        List<BridgeControlWire.RegionSnap> unsent = MctgNeoServer.collectUnsentBaselineRegions(
                store, dimKey, cp.x, cp.z, view.desiredRadiusChunks, view.sentBaseRegions);
        if (unsent.isEmpty()) return;

        List<BridgeControlWire.RegionBaselineBatch> batches =
                V22ServerSyncHelper.sliceBaselineBatches(dimKey, unsent, MAX_WIRE_SLICE_BYTES);
        for (int sIdx = 0; sIdx < batches.size(); sIdx++) {
            BridgeControlWire.RegionBaselineBatch batch = batches.get(sIdx);
            if (!MctgPayloads.sendBridgeCtrlToPlayer(sp, BridgeControlWire.encode(batch))) {
                for (int rem = sIdx; rem < batches.size(); rem++) {
                    for (BridgeControlWire.RegionSnap failed : batches.get(rem).regions()) {
                        view.sentBaseRegions.remove(CdnUrlSchema.packCoords(failed.regionX(), failed.regionZ()));
                    }
                }
                break;
            }
        }
    }

    void broadcastBeat15s(MinecraftServer server, BridgeControlWire.Beat15sUpdate beat) {
        if (server == null || beat == null) return;
        V22ServerSyncHelper.BeatBroadcastPlan plan =
                V22ServerSyncHelper.BeatBroadcastPlan.create(beat, MAX_WIRE_SLICE_BYTES);
        if (plan == null) return;
        String beatDim = plan.dimKey();
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (sp == null || sp.hasDisconnected() || !MctgNeoPermissions.canReceiveLod(sp)) continue;
            String pDim = NeoForgeYBandPublisher.encodeDimKey(sp.serverLevel());
            if (!beatDim.equals(pDim)) continue;
            MctgNeoServer.PlayerSyncView view = playerViews.get(sp.getUUID());
            if (view == null || !view.bootstrapSent) continue;

            ChunkPos cp = sp.chunkPosition();
            List<byte[]> packets = plan.packetsForPlayer(
                    cp.x, cp.z, Math.max(16, view.desiredRadiusChunks), MctgNeoServer.BEAT_PUSH_MARGIN_CHUNKS);
            if (packets.isEmpty()) continue;

            for (int i = 0, n = packets.size(); i < n; i++) {
                if (!MctgPayloads.sendBridgeCtrlToPlayer(sp, packets.get(i))) {
                    break;
                }
            }
        }
    }
}
