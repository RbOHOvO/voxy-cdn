package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.farplayers.FarPlayerBroadcastService;
import dev.vox.lss.common.farplayers.FarPlayerRichWire;
import dev.vox.lss.paper.FoliaSupport;
import dev.vox.lss.paper.PaperConfig;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.component.DyedItemColor;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Paper / Folia 1.21.1 portable rich Far Players broadcaster ({@code PROFILE_PAPER_PORTABLE}).
 *
 * <p>Hardened single-source-of-truth privacy &amp; Folia thread ownership (fixes P0 #2, P0-17, P1):
 * <ul>
 *   <li><b>Single visibility authority (P0 #2)</b>: strictly consumes
 *       {@link FarPlayerBroadcastService#authoritativeVisibleTargets(UUID)} so {@code opt-in},
 *       {@code shareSelf=false}, {@code shareDistanceBlocks}, exclusions, hide-permission holders,
 *       spectators, vanish, and viewer preferences NEVER diverge from LSS core;</li>
 *   <li><b>Strict Folia entity-scheduler ownership (P0-17 &amp; P1)</b>: on Folia, BOTH snapshot
 *       capture AND per-viewer {@code viewer.canSee(target)} + {@code viewer.sendPluginMessage(...)}
 *       execute exclusively on each player's owning entity scheduler (NEVER calling Bukkit
 *       entity/connection APIs from the global region task!);</li>
 *   <li><b>Freshness-stamped snapshots</b>: every {@link CachedPlayerSnapshot} carries a
 *       {@code capturedAtMillis} and {@code generation}; stale or cross-world snapshots are
 *       discarded before sending.</li>
 * </ul>
 */
public final class PaperFarPlayerRichBroadcaster {
    private static final long SNAPSHOT_MAX_AGE_MILLIS = 2000L;
    private static final EquipmentSlot[] SLOTS = {
            EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static final class Track {
        boolean wasSwinging = false;
        int swingSeq = 0;
        int eqRev = 1;
        int lastEqHash = 0;
        boolean slotsInitialized = false;
        final ItemStack[] cachedSlotSnapshots = new ItemStack[FarPlayerRichWire.EQUIPMENT_SLOTS];
        final FarPlayerRichWire.PortableItemAppearance[] cachedAppearances =
                new FarPlayerRichWire.PortableItemAppearance[FarPlayerRichWire.EQUIPMENT_SLOTS];
    }

    private record CachedPlayerSnapshot(
            long generation,
            long capturedAtMillis,
            String worldName,
            FarPlayerRichWire.RichPlayerEntry entry,
            byte[] encodedEntryBytes
    ) {}

    private final Plugin plugin;
    private final PaperMctgConfig config;
    private final PaperConfig lssConfig;
    private final FarPlayerBroadcastService authoritativeService;
    private final Map<UUID, Track> tracks = new ConcurrentHashMap<>();
    private final Map<UUID, CachedPlayerSnapshot> snapshots = new ConcurrentHashMap<>();
    private final Set<UUID> viewersWithActiveProxies = ConcurrentHashMap.newKeySet();
    private final AtomicInteger rosterEpoch = new AtomicInteger(1);
    private final AtomicLong snapshotGen = new AtomicLong(1L);
    private long tickCounter = 0L;

    public PaperFarPlayerRichBroadcaster(Plugin plugin,
                                         PaperMctgConfig config,
                                         PaperConfig lssConfig,
                                         FarPlayerBroadcastService authoritativeService) {
        this.plugin = plugin;
        this.config = config;
        this.lssConfig = lssConfig;
        this.authoritativeService = authoritativeService;
    }

    public void onPlayerQuit(UUID uuid) {
        tracks.remove(uuid);
        snapshots.remove(uuid);
        viewersWithActiveProxies.remove(uuid);
    }

    public void onServerTick() {
        if (!config.enabled || !config.enableRichFarPlayers || authoritativeService == null) return;
        var fpCfg = lssConfig != null ? lssConfig.snapshot().farPlayers() : null;
        if (fpCfg != null) {
            String mode = fpCfg.mode() == null ? "off" : fpCfg.mode().trim().toLowerCase(Locale.ROOT);
            if ("off".equals(mode)) {
                clearActiveViewers();
                return;
            }
        }
        tickCounter++;
        boolean isBroadcastTick = (tickCounter % config.farPlayerRichIntervalTicks == 0);

        List<Player> online = new ArrayList<>(Bukkit.getOnlinePlayers());
        for (Player bp : online) {
            runOnPlayerThread(bp, () -> refreshSnapshotOnOwnerThread(bp, isBroadcastTick));
        }

        if (!isBroadcastTick) {
            return;
        }

        int epoch = rosterEpoch.get();
        long tick = tickCounter;
        long minFreshGeneration = Math.max(0L, snapshotGen.get() - (long) Math.max(online.size(), 1) * 4L);

        for (Player viewerBp : online) {
            // Re-query authoritativeVisibleTargets, check snapshot freshness/generation, check viewer.canSee,
            // and sendPluginMessage strictly on viewer's own entity thread (closes Folia opt-out window — P0 #2 & P1 #14)!
            runOnPlayerThread(viewerBp, () -> deliverToViewerOnOwnerThread(viewerBp, epoch, tick, minFreshGeneration));
        }
    }

    private void runOnPlayerThread(Player player, Runnable action) {
        if (FoliaSupport.IS_FOLIA) {
            player.getScheduler().run(plugin, task -> action.run(), null);
        } else {
            action.run();
        }
    }

    private void clearActiveViewers() {
        if (viewersWithActiveProxies.isEmpty()) return;
        int epoch = rosterEpoch.incrementAndGet();
        long tick = tickCounter;
        for (Player viewerBp : Bukkit.getOnlinePlayers()) {
            if (!viewersWithActiveProxies.contains(viewerBp.getUniqueId())) continue;
            runOnPlayerThread(viewerBp, () -> sendExplicitEmptyOnOwnerThread(viewerBp, epoch, tick));
        }
    }

    private void deliverToViewerOnOwnerThread(Player viewerBp, int epoch, long tick, long minFreshGeneration) {
        if (!viewerBp.isOnline()) return;
        // Re-read authoritative visible targets RIGHT at send time on viewer's thread so any target
        // who opted out while this task was queued on Folia is NEVER leaked (fixes P0 #2)!
        Set<UUID> permitted = authoritativeService.authoritativeVisibleTargets(viewerBp.getUniqueId());
        if (permitted.isEmpty()) {
            sendExplicitEmptyOnOwnerThread(viewerBp, epoch, tick);
            return;
        }

        long liveNowMs = System.currentTimeMillis();
        String viewerWorld = viewerBp.getWorld().getName();
        List<byte[]> encodedSlices = new ArrayList<>(permitted.size());
        for (UUID targetUuid : permitted) {
            if (targetUuid.equals(viewerBp.getUniqueId())) continue;
            Player targetBp = Bukkit.getPlayer(targetUuid);
            if (targetBp == null || !targetBp.isOnline()) continue;
            // Final viewer-thread live check (catches vanish/visibility change since last snapshot)
            if (!viewerBp.canSee(targetBp)) continue;
            CachedPlayerSnapshot snap = snapshots.get(targetUuid);
            if (snap == null || snap.entry() == null || snap.encodedEntryBytes() == null) continue;
            // Enforce BOTH live execution-time wall-clock age AND monotonic snapshot generation (fixes P1 #14)!
            if (liveNowMs - snap.capturedAtMillis() > SNAPSHOT_MAX_AGE_MILLIS) continue;
            if (snap.generation() < minFreshGeneration) continue;
            if (!viewerWorld.equals(snap.worldName())) continue;
            encodedSlices.add(snap.encodedEntryBytes());
        }

        if (encodedSlices.isEmpty()) {
            sendExplicitEmptyOnOwnerThread(viewerBp, epoch, tick);
            return;
        }

        List<byte[]> frames = assemblePreEncodedFrames(epoch, tick, encodedSlices, FarPlayerRichWire.MAX_FRAME_BYTES);
        for (byte[] frame : frames) {
            try {
                viewerBp.sendPluginMessage(plugin, FarPlayerRichWire.CHANNEL_FAR_PLAYER_RICH, frame);
            } catch (RuntimeException ignored) {}
        }
        viewersWithActiveProxies.add(viewerBp.getUniqueId());
    }

    static List<byte[]> assemblePreEncodedFrames(
            int epoch, long serverTick, List<byte[]> entrySlices, int maxFrameBytes) {
        return FarPlayerRichWire.assemblePreEncodedFrames(
                epoch, serverTick, entrySlices, maxFrameBytes, java.util.function.Function.identity(), null);
    }

    private void sendExplicitEmptyOnOwnerThread(Player viewerBp, int epoch, long tick) {
        if (viewersWithActiveProxies.remove(viewerBp.getUniqueId()) && viewerBp.isOnline()) {
            try {
                byte[] empty = FarPlayerRichWire.encode(
                        new FarPlayerRichWire.RichBatchFrame(epoch, tick, 0, 1, List.of()));
                viewerBp.sendPluginMessage(plugin, FarPlayerRichWire.CHANNEL_FAR_PLAYER_RICH, empty);
            } catch (RuntimeException ignored) {}
        }
    }

    private void refreshSnapshotOnOwnerThread(Player bp, boolean captureFullSnapshot) {
        if (!bp.isOnline()) {
            snapshots.remove(bp.getUniqueId());
            return;
        }
        ServerPlayer sp = ((CraftPlayer) bp).getHandle();
        Track t = tracks.computeIfAbsent(bp.getUniqueId(), ignored -> new Track());
        if (sp.swinging && !t.wasSwinging) {
            t.swingSeq++;
        }
        t.wasSwinging = sp.swinging;
        if (!captureFullSnapshot && !FoliaSupport.IS_FOLIA) {
            return;
        }

        FarPlayerRichWire.RichPlayerEntry entry = capturePlayer(sp, t);
        byte[] entrySlice = FarPlayerRichWire.encodeSingleEntrySlice(entry, FarPlayerRichWire.MAX_FRAME_BYTES);
        if (entrySlice == null) {
            return;
        }
        snapshots.put(bp.getUniqueId(), new CachedPlayerSnapshot(
                snapshotGen.incrementAndGet(), System.currentTimeMillis(), bp.getWorld().getName(), entry, entrySlice));
    }

    private FarPlayerRichWire.RichPlayerEntry capturePlayer(ServerPlayer sp, Track track) {
        var slots = new FarPlayerRichWire.PortableItemAppearance[FarPlayerRichWire.EQUIPMENT_SLOTS];
        for (int i = 0; i < SLOTS.length; i++) {
            ItemStack raw = sp.getItemBySlot(SLOTS[i]);
            boolean sameAsCached = track.slotsInitialized
                    && track.cachedSlotSnapshots[i] != null
                    && ((raw.isEmpty() && track.cachedSlotSnapshots[i].isEmpty())
                            || (!raw.isEmpty()
                                    && !track.cachedSlotSnapshots[i].isEmpty()
                                    && ItemStack.isSameItemSameComponents(raw, track.cachedSlotSnapshots[i])));
            if (!sameAsCached) {
                track.cachedSlotSnapshots[i] = raw.isEmpty() ? ItemStack.EMPTY : raw.copyWithCount(1);
                track.cachedAppearances[i] = extractAppearance(raw);
            }
            slots[i] = track.cachedAppearances[i];
        }
        track.slotsInitialized = true;
        int eqHash = Arrays.hashCode(slots);
        if (eqHash != track.lastEqHash) {
            track.lastEqHash = eqHash;
            track.eqRev++;
        }
        var equipment = new FarPlayerRichWire.EquipmentPayload(
                FarPlayerRichWire.EquipmentProfile.PAPER_PORTABLE, track.eqRev, null, slots);

        var actions = new FarPlayerRichWire.ActionVisualState(
                (byte) sp.getPose().ordinal(),
                sp.getMainArm() == HumanoidArm.RIGHT,
                sp.isCrouching(),
                sp.isSprinting(),
                sp.isSwimming(),
                sp.onGround(),
                sp.isOnFire(),
                sp.isCurrentlyGlowing(),
                sp.isInvisible(),
                0x7F,
                sp.isUsingItem(),
                sp.getUsedItemHand() == InteractionHand.OFF_HAND,
                sp.isUsingItem() ? sp.getUseItemRemainingTicks() : 0,
                track.swingSeq,
                sp.swingingArm == InteractionHand.OFF_HAND);

        List<FarPlayerRichWire.ComplexVehicleSnapshot> vehicles = captureVehicles(sp);
        return new FarPlayerRichWire.RichPlayerEntry(
                sp.getUUID(), sp.getGameProfile().getName(),
                sp.getX(), sp.getY(), sp.getZ(),
                sp.getYRot(), sp.getXRot(), sp.getYHeadRot(), sp.yBodyRot,
                actions, equipment, 0, null, vehicles);
    }

    private static FarPlayerRichWire.PortableItemAppearance extractAppearance(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return FarPlayerRichWire.PortableItemAppearance.EMPTY;
        String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        boolean glint = stack.hasFoil();
        DyedItemColor dyed = stack.get(DataComponents.DYED_COLOR);
        int dyeRgb = dyed != null ? dyed.rgb() : -1;
        ArmorTrim trim = stack.get(DataComponents.TRIM);
        String trimMat = (trim != null) ? trim.material().unwrapKey().map(k -> k.location().toString()).orElse("") : "";
        String trimPat = (trim != null) ? trim.pattern().unwrapKey().map(k -> k.location().toString()).orElse("") : "";
        CustomModelData cmd = stack.get(DataComponents.CUSTOM_MODEL_DATA);
        int cmdVal = cmd != null ? cmd.value() : 0;
        // Count pinned to 1 (strict cosmetic projection — never expose stack quantities)
        return new FarPlayerRichWire.PortableItemAppearance(itemId, 1, glint, dyeRgb, trimMat, trimPat, cmdVal);
    }

    private static List<FarPlayerRichWire.ComplexVehicleSnapshot> captureVehicles(ServerPlayer sp) {
        List<FarPlayerRichWire.ComplexVehicleSnapshot> out = new ArrayList<>();
        Set<Entity> seen = new HashSet<>();
        Entity v = sp.getVehicle();
        while (v != null && seen.add(v) && out.size() < FarPlayerRichWire.MAX_VEHICLE_CHAIN_DEPTH) {
            String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(v.getType()).toString();
            float bodyYaw = v instanceof LivingEntity le ? le.yBodyRot : v.getYRot();
            out.add(new FarPlayerRichWire.ComplexVehicleSnapshot(
                    v.getId(), typeId, v.getX(), v.getY(), v.getZ(),
                    v.getYRot(), v.getXRot(), v.getYHeadRot(), bodyYaw,
                    v.onGround(), v.isOnFire(), v.isInvisible(), v.isCurrentlyGlowing(),
                    false, null, -1, 0, false, null, null));
            v = v.getVehicle();
        }
        return out;
    }
}
