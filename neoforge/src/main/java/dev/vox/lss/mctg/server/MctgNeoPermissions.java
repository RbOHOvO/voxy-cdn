package dev.vox.lss.mctg.server;

import dev.vox.lss.common.LSSPermissions;
import dev.vox.lss.config.LSSServerConfig;
import dev.vox.lss.platform.LoaderServices;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

/**
 * Dedicated NeoForge {@link PermissionNode} registration for {@code vss-mctg} CDN fallback
 * policies ({@code vss.cdn.fallback} / {@code lss.cdn.fallback}), kept separate from
 * protected {@code LSSNeoPermissions}.
 */
public final class MctgNeoPermissions {
    public static final PermissionNode<Boolean> CDN_FALLBACK_VSS = new PermissionNode<>(
            "vss", "cdn.fallback", PermissionTypes.BOOLEAN, (player, uuid, contexts) -> false);
    public static final PermissionNode<Boolean> CDN_FALLBACK_LSS = new PermissionNode<>(
            "lss", "cdn.fallback", PermissionTypes.BOOLEAN, (player, uuid, contexts) -> false);

    private MctgNeoPermissions() {}

    public static void onGatherNodes(PermissionGatherEvent.Nodes event) {
        event.addNodes(CDN_FALLBACK_VSS, CDN_FALLBACK_LSS);
    }

    public static boolean holdsCdnFallbackPermission(ServerPlayer player) {
        if (player == null) return false;
        try {
            if (PermissionAPI.getPermission(player, CDN_FALLBACK_VSS)) return true;
            if (PermissionAPI.getPermission(player, CDN_FALLBACK_LSS)) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Authoritative service-permission check for whether {@code player} is permitted to receive
     * LODs, respecting {@code LSSServerConfig.requireServicePermission()}.
     */
    public static boolean canReceiveLod(ServerPlayer player) {
        if (player == null) return false;
        if (!LSSServerConfig.CONFIG.requireServicePermission()) {
            return true;
        }
        var svc = LoaderServices.get();
        return svc.checkPermission(player, LSSPermissions.SERVICE_LSS, true)
                && svc.checkPermission(player, LSSPermissions.SERVICE_VSS, true);
    }

    /**
     * Evaluates whether {@code player} is permitted to fall back to native Minecraft terrain
     * requests when v22 CDN is enabled ({@code cdn_required=false} or whitelist/OP/permission/LuckPerms group).
     */
    public static boolean isNativeFallbackAllowed(MctgServerConfig cfg, ServerPlayer player) {
        return isNativeFallbackAllowed(cfg, cfg != null && cfg.cdnRequired, player);
    }

    /**
     * Variant taking the tunnel-negotiated {@code effectiveCdnRequired} flag so server native
     * terrain gating stays aligned with {@code SyncBootstrap.cdnRequired()}.
     */
    public static boolean isNativeFallbackAllowed(
            MctgServerConfig cfg, boolean effectiveCdnRequired, ServerPlayer player) {
        if (cfg == null || !cfg.enabled || !effectiveCdnRequired) {
            return true;
        }
        if (player == null) {
            return false;
        }
        return isNativeFallbackAllowed(
                cfg,
                effectiveCdnRequired,
                cfg.isFallbackWhitelisted(player),
                cfg.cdnFallbackAllowOps && player.hasPermissions(cfg.cdnFallbackOpLevel),
                holdsCdnFallbackPermission(player),
                cfg.cdnFallbackGroups != null && !cfg.cdnFallbackGroups.isEmpty()
                        && holdsAnyLuckPermsGroup(player.getUUID(), cfg.cdnFallbackGroups));
    }

    public static boolean isNativeFallbackAllowed(
            MctgServerConfig cfg,
            boolean effectiveCdnRequired,
            boolean whitelisted,
            boolean hasRequiredOpLevel,
            boolean holdsPermNode,
            boolean holdsGroup) {
        if (cfg == null || !cfg.enabled || !effectiveCdnRequired) {
            return true;
        }
        return whitelisted || (cfg.cdnFallbackAllowOps && hasRequiredOpLevel) || holdsPermNode || holdsGroup;
    }

    /** Zero-hard-dependency reflection check for LuckPerms group membership ({@code group.<name>} or primary group). */
    private static boolean holdsAnyLuckPermsGroup(java.util.UUID playerUuid, java.util.List<String> groups) {
        if (playerUuid == null || groups == null || groups.isEmpty()) return false;
        try {
            Class<?> lpProvider = Class.forName("net.luckperms.api.LuckPermsProvider");
            Object lp = lpProvider.getMethod("get").invoke(null);
            if (lp == null) return false;
            Object userManager = lp.getClass().getMethod("getUserManager").invoke(lp);
            Object user = userManager.getClass().getMethod("getUser", java.util.UUID.class).invoke(userManager, playerUuid);
            if (user == null) return false;
            Object primaryGroupObj = user.getClass().getMethod("getPrimaryGroup").invoke(user);
            String primaryGroup = primaryGroupObj == null ? "" : primaryGroupObj.toString();
            Object cachedData = user.getClass().getMethod("getCachedData").invoke(user);
            Object permData = cachedData.getClass().getMethod("getPermissionData").invoke(cachedData);
            var checkPerm = permData.getClass().getMethod("checkPermission", String.class);
            for (String g : groups) {
                if (g == null || g.isBlank()) continue;
                String trimmed = g.trim();
                if (trimmed.equalsIgnoreCase(primaryGroup)) return true;
                String node = trimmed.startsWith("group.") ? trimmed : "group." + trimmed;
                Object tristate = checkPerm.invoke(permData, node);
                if (tristate != null && Boolean.TRUE.equals(tristate.getClass().getMethod("asBoolean").invoke(tristate))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
