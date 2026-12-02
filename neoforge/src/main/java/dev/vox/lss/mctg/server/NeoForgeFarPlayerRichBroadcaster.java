package dev.vox.lss.mctg.server;

import dev.vox.lss.common.farplayers.FarPlayerBroadcastService;
import dev.vox.lss.common.farplayers.FarPlayerRichWire;
import dev.vox.lss.common.farplayers.VehicleNbtSanitizer;
import dev.vox.lss.config.LSSServerConfig;
import dev.vox.lss.mctg.compat.CuriosCompat;
import dev.vox.lss.mctg.net.MctgPayloads;
import dev.vox.lss.networking.server.LSSServerNetworking;
import dev.vox.lss.networking.server.RequestProcessingService;
import io.netty.buffer.Unpooled;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionContents;
import net.neoforged.neoforge.entity.IEntityWithComplexSpawn;
import net.neoforged.neoforge.network.PacketDistributor;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * NeoForge server broadcaster for {@link FarPlayerRichWire} ({@code PROFILE_NEOFORGE_NATIVE}).
 *
 * <p>Hardened single-source-of-truth privacy &amp; cosmetic projection (fixes P0 #2, P1, P2):
 * <ul>
 *   <li><b>Single visibility authority (P0 #2)</b>: NEVER enumerates arbitrary online players!
 *       Consumes {@link FarPlayerBroadcastService#authoritativeVisibleTargets(UUID)} so
 *       {@code opt-in}, {@code shareSelf=false}, {@code shareDistanceBlocks}, exclusions,
 *       spectators, hide-permission holders, vanish, and viewer subscription prefs are enforced
 *       in ONE authoritative place;</li>
 *   <li><b>Allowlist cosmetic item projection (P1)</b>: copies ONLY safe visual components
 *       (item type, dye, armor trim, custom model data, glint/foil, banner patterns, potion tint,
 *       skull profile) — NEVER leaking shulker contents, bundle items, written book text, or
 *       arbitrary server {@code custom_data};</li>
 *   <li><b>Recursive CompoundTag + ListTag vehicle sanitization (P1)</b>: strips sensitive keys
 *       across nested compounds AND lists with a hard depth &amp; byte cap; complex spawn data is
 *       exported ONLY for verified Create contraption entities under byte caps;</li>
 *   <li><b>Exact post-clamp vehicle accounting (P2)</b>: records into {@code sentKeys} ONLY
 *       those vehicle keys returned by {@link #assemblePreEncodedFrames}.</li>
 * </ul>
 */
public final class NeoForgeFarPlayerRichBroadcaster {
    private static final EquipmentSlot[] SLOTS = {
            EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };
    private static final int MAX_TOTAL_VEHICLE_PAYLOAD_BYTES = 256 * 1024;
    /** Periodic full-vehicle snapshot refresh interval (~6s) so dropped initial frames or transient render hiccups self-heal. */
    static final long VEHICLE_FULL_REFRESH_TICKS = 120L;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final VehicleNbtSanitizer.Adapter<CompoundTag, ListTag> MC_NBT_ADAPTER =
            new VehicleNbtSanitizer.Adapter<>() {
                @Override public java.util.Collection<String> keys(CompoundTag c) { return c.getAllKeys(); }
                @Override public Object get(CompoundTag c, String key) { return c.get(key); }
                @Override public void remove(CompoundTag c, String key) { c.remove(key); }
                @Override public int listSize(ListTag l) { return l.size(); }
                @Override public Object listGet(ListTag l, int index) { return l.get(index); }
                @Override public void listRemove(ListTag l, int index) { l.remove(index); }
                @Override public CompoundTag asCompound(Object node) { return node instanceof CompoundTag c ? c : null; }
                @Override public ListTag asList(Object node) { return node instanceof ListTag l ? l : null; }
            };

    static final class PlayerTrack {
        boolean wasSwinging = false;
        int swingSeq = 0;
        int eqRev = 1;
        int lastEqHash = 0;
        boolean slotsInitialized = false;
        final ItemStack[] cachedSlotSnapshots = new ItemStack[FarPlayerRichWire.EQUIPMENT_SLOTS];
        final byte[][] cachedSlotBytes = new byte[FarPlayerRichWire.EQUIPMENT_SLOTS][];
        final int[] cachedSlotHashes = new int[FarPlayerRichWire.EQUIPMENT_SLOTS];
        int curiosRev = 1;
        byte[] lastCuriosBytes = null;
    }

    record PreEncodedTarget(byte[] entryBytes, Set<String> encodedFullVehicleKeys) {}

    private static final class CachedVehiclePair {
        final Entity entity;
        final CreateRailwayServerCompat.ContraptionMeta meta;
        final String vKey;
        final FarPlayerRichWire.ComplexVehicleSnapshot lightSnap;
        FarPlayerRichWire.ComplexVehicleSnapshot fullSnap;
        boolean fullComputed;

        CachedVehiclePair(
                Entity entity,
                CreateRailwayServerCompat.ContraptionMeta meta,
                String vKey,
                FarPlayerRichWire.ComplexVehicleSnapshot lightSnap) {
            this.entity = entity;
            this.meta = meta;
            this.vKey = vKey;
            this.lightSnap = lightSnap;
        }
    }

    private static final class TargetTickCache {
        final FarPlayerRichWire.RichPlayerEntry base;
        final List<CachedVehiclePair> vehicles;
        final Map<Integer, PreEncodedTarget> encodedByFullMask = new HashMap<>(4);

        TargetTickCache(FarPlayerRichWire.RichPlayerEntry base, List<CachedVehiclePair> vehicles) {
            this.base = base;
            this.vehicles = vehicles;
        }
    }

    private final MctgServerConfig config;
    private final Map<UUID, PlayerTrack> tracks = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> viewerVehicleLastFullTick = new ConcurrentHashMap<>();
    private final Set<UUID> viewersWithActiveProxies = ConcurrentHashMap.newKeySet();
    private final AtomicInteger rosterEpoch = new AtomicInteger(1);
    private long tickCounter = 0L;

    public NeoForgeFarPlayerRichBroadcaster(MctgServerConfig config) {
        this.config = config;
    }

    public void onPlayerLogout(UUID uuid) {
        tracks.remove(uuid);
        viewerVehicleLastFullTick.remove(uuid);
        viewersWithActiveProxies.remove(uuid);
    }

    static boolean shouldSendFullVehicleData(Map<String, Long> lastFullTickByKey, String vKey, long currentTick) {
        if (lastFullTickByKey == null || vKey == null) return true;
        Long last = lastFullTickByKey.get(vKey);
        return last == null || (currentTick - last) >= VEHICLE_FULL_REFRESH_TICKS;
    }

    public void onServerTick(MinecraftServer server) {
        if (!config.enabled || !config.enableRichFarPlayers) return;
        var fpCfg = LSSServerConfig.CONFIG.snapshot().farPlayers();
        String mode = fpCfg.mode() == null ? "off" : fpCfg.mode().trim().toLowerCase(Locale.ROOT);
        if ("off".equals(mode)) {
            clearAllActiveViewers(server);
            return;
        }

        RequestProcessingService rps = LSSServerNetworking.getRequestService();
        if (rps == null) return;
        FarPlayerBroadcastService authoritativeService = rps.getFarPlayerService();
        if (authoritativeService == null) return;

        tickCounter++;
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        Map<UUID, ServerPlayer> onlineByUuid = new HashMap<>(players.size() * 2);
        for (ServerPlayer p : players) {
            onlineByUuid.put(p.getUUID(), p);
            PlayerTrack t = tracks.computeIfAbsent(p.getUUID(), ignored -> new PlayerTrack());
            if (p.swinging && !t.wasSwinging) {
                t.swingSeq++;
            }
            t.wasSwinging = p.swinging;
        }

        if (tickCounter % config.farPlayerRichIntervalTicks != 0) {
            return;
        }

        long nowTick = tickCounter;
        int srvTick = server.getTickCount();
        int epoch = rosterEpoch.get();
        int entryBudget = FarPlayerRichWire.MAX_FRAME_BYTES - 96;

        // Per-tick O(N) caches: each target player & vehicle is captured and wire-encoded ONCE,
        // then assembled linearly across viewers via pre-encoded byte slices (eliminating O(N^2) re-encoding).
        Map<UUID, TargetTickCache> targetCaches = new HashMap<>();
        Map<Integer, CachedVehiclePair> vehicleByEntityId = new HashMap<>();

        for (ServerPlayer viewer : players) {
            if (!viewer.connection.hasChannel(MctgPayloads.FarPlayerRichPayload.TYPE)) {
                continue;
            }
            // SINGLE SOURCE OF TRUTH (fixes P0 #2): strictly intersect with FarPlayerBroadcastService's permitted set!
            Set<UUID> permittedTargets = authoritativeService.authoritativeVisibleTargets(viewer.getUUID());
            if (permittedTargets.isEmpty()) {
                sendExplicitEmptyIfPreviouslyActive(viewer, epoch, srvTick);
                continue;
            }

            Map<String, Long> sentFullAtTick = viewerVehicleLastFullTick.computeIfAbsent(
                    viewer.getUUID(), ignored -> new HashMap<>());
            Set<String> activeKeys = new HashSet<>();
            List<PreEncodedTarget> visibleEncoded = new ArrayList<>(permittedTargets.size());

            for (UUID targetUuid : permittedTargets) {
                if (targetUuid.equals(viewer.getUUID())) continue;
                ServerPlayer target = onlineByUuid.get(targetUuid);
                if (target == null || target.serverLevel() != viewer.serverLevel()) continue;

                TargetTickCache tc = targetCaches.computeIfAbsent(targetUuid, k ->
                        buildTargetTickCache(target, vehicleByEntityId));
                int fullMask = 0;
                List<CachedVehiclePair> chain = tc.vehicles;
                for (int idx = 0; idx < chain.size(); idx++) {
                    CachedVehiclePair vp = chain.get(idx);
                    activeKeys.add(vp.vKey);
                    if (shouldSendFullVehicleData(sentFullAtTick, vp.vKey, nowTick)) {
                        fullMask |= (1 << idx);
                    }
                }
                int keyMask = fullMask;
                PreEncodedTarget preEncoded = tc.encodedByFullMask.computeIfAbsent(keyMask, m -> {
                    List<FarPlayerRichWire.ComplexVehicleSnapshot> vSnaps = List.of();
                    if (!chain.isEmpty()) {
                        vSnaps = new ArrayList<>(chain.size());
                        for (int idx = 0; idx < chain.size(); idx++) {
                            CachedVehiclePair vp = chain.get(idx);
                            if ((m & (1 << idx)) != 0) {
                                if (!vp.fullComputed) {
                                    vp.fullSnap = captureVehicle(vp.entity, vp.meta, true);
                                    vp.fullComputed = true;
                                }
                                vSnaps.add(vp.fullSnap);
                            } else {
                                vSnaps.add(vp.lightSnap);
                            }
                        }
                    }
                    FarPlayerRichWire.RichPlayerEntry entry = chain.isEmpty() ? tc.base
                            : new FarPlayerRichWire.RichPlayerEntry(
                                    tc.base.uuid(), tc.base.name(),
                                    tc.base.x(), tc.base.y(), tc.base.z(),
                                    tc.base.yaw(), tc.base.pitch(), tc.base.headYaw(), tc.base.bodyYaw(),
                                    tc.base.actions(), tc.base.equipment(),
                                    tc.base.curiosRevision(), tc.base.curiosNbtBytes(), vSnaps);
                    return encodeSingleEntryClamped(entry, entryBudget);
                });
                if (preEncoded != null) {
                    visibleEncoded.add(preEncoded);
                }
            }
            sentFullAtTick.keySet().retainAll(activeKeys);

            if (visibleEncoded.isEmpty()) {
                sendExplicitEmptyIfPreviouslyActive(viewer, epoch, srvTick);
                continue;
            }

            FarPlayerRichWire.SplitBatchResult split = assemblePreEncodedFrames(
                    epoch, srvTick, visibleEncoded, FarPlayerRichWire.MAX_FRAME_BYTES);
            boolean allSent = true;
            for (byte[] frame : split.frames()) {
                try {
                    PacketDistributor.sendToPlayer(viewer, new MctgPayloads.FarPlayerRichPayload(frame));
                } catch (RuntimeException e) {
                    allSent = false;
                }
            }
            if (allSent) {
                for (String survivedKey : split.encodedFullVehicleKeys()) {
                    sentFullAtTick.put(survivedKey, nowTick);
                }
                viewersWithActiveProxies.add(viewer.getUUID());
            }
        }
    }

    private TargetTickCache buildTargetTickCache(
            ServerPlayer target, Map<Integer, CachedVehiclePair> vehicleByEntityId) {
        FarPlayerRichWire.RichPlayerEntry base = capturePlayerBase(target);
        List<Entity> rawChain = collectVehicleChain(target);
        if (rawChain.isEmpty()) {
            return new TargetTickCache(base, List.of());
        }
        List<CachedVehiclePair> pairs = new ArrayList<>(rawChain.size());
        for (Entity v : rawChain) {
            CachedVehiclePair vp = vehicleByEntityId.computeIfAbsent(v.getId(), ignored -> {
                var meta = config.enableCreateRailwaySync
                        ? CreateRailwayServerCompat.inspect(v)
                        : CreateRailwayServerCompat.ContraptionMeta.NONE;
                String vKey = v.getId() + ":" + meta.assemblyEpoch();
                return new CachedVehiclePair(v, meta, vKey, captureVehicle(v, meta, false));
            });
            pairs.add(vp);
        }
        return new TargetTickCache(base, pairs);
    }

    static PreEncodedTarget encodeSingleEntryClamped(FarPlayerRichWire.RichPlayerEntry raw, int entryBudget) {
        byte[] attempt = FarPlayerRichWire.encodeSingleEntrySlice(raw, entryBudget);
        if (attempt != null) {
            return new PreEncodedTarget(attempt, collectFullVehicleKeys(raw));
        }
        List<FarPlayerRichWire.ComplexVehicleSnapshot> lightVehicles = new ArrayList<>();
        if (raw.vehicles() != null) {
            for (var v : raw.vehicles()) {
                lightVehicles.add(new FarPlayerRichWire.ComplexVehicleSnapshot(
                        v.sourceEntityId(), v.entityTypeId(), v.x(), v.y(), v.z(),
                        v.yaw(), v.pitch(), v.headYaw(), v.bodyYaw(),
                        v.onGround(), v.onFire(), v.invisible(), v.glowing(),
                        v.isCreateContraption(), v.createTrainUuid(), v.createCarriageIndex(),
                        v.assemblyEpoch(), false, null, null));
            }
        }
        FarPlayerRichWire.RichPlayerEntry lighter = new FarPlayerRichWire.RichPlayerEntry(
                raw.uuid(), raw.name(), raw.x(), raw.y(), raw.z(), raw.yaw(), raw.pitch(), raw.headYaw(), raw.bodyYaw(),
                raw.actions(), raw.equipment(), raw.curiosRevision(), raw.curiosNbtBytes(), lightVehicles);
        attempt = FarPlayerRichWire.encodeSingleEntrySlice(lighter, entryBudget);
        if (attempt != null) {
            return new PreEncodedTarget(attempt, Set.of());
        }
        FarPlayerRichWire.RichPlayerEntry stripped = new FarPlayerRichWire.RichPlayerEntry(
                raw.uuid(), raw.name(), raw.x(), raw.y(), raw.z(), raw.yaw(), raw.pitch(), raw.headYaw(), raw.bodyYaw(),
                raw.actions(), raw.equipment(), raw.curiosRevision(), null, lightVehicles);
        attempt = FarPlayerRichWire.encodeSingleEntrySlice(stripped, entryBudget);
        return attempt == null ? null : new PreEncodedTarget(attempt, Set.of());
    }

    private static Set<String> collectFullVehicleKeys(FarPlayerRichWire.RichPlayerEntry entry) {
        if (entry.vehicles() == null || entry.vehicles().isEmpty()) {
            return Set.of();
        }
        Set<String> keys = null;
        for (FarPlayerRichWire.ComplexVehicleSnapshot v : entry.vehicles()) {
            if (v.hasFullData()) {
                if (keys == null) keys = new HashSet<>(4);
                keys.add(v.sourceEntityId() + ":" + v.assemblyEpoch());
            }
        }
        return keys == null ? Set.of() : keys;
    }

    static FarPlayerRichWire.SplitBatchResult assemblePreEncodedFrames(
            int rosterEpoch,
            long serverTick,
            List<PreEncodedTarget> targets,
            int maxFrameBytes) {
        Set<String> survivedVehicleKeys = new HashSet<>();
        List<byte[]> frames = FarPlayerRichWire.assemblePreEncodedFrames(
                rosterEpoch, serverTick, targets, maxFrameBytes,
                PreEncodedTarget::entryBytes,
                t -> survivedVehicleKeys.addAll(t.encodedFullVehicleKeys()));
        return new FarPlayerRichWire.SplitBatchResult(
                frames, survivedVehicleKeys.isEmpty() ? Set.of() : survivedVehicleKeys);
    }

    private void clearAllActiveViewers(MinecraftServer server) {
        if (viewersWithActiveProxies.isEmpty()) return;
        int epoch = rosterEpoch.incrementAndGet();
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            sendExplicitEmptyIfPreviouslyActive(viewer, epoch, server.getTickCount());
        }
        viewersWithActiveProxies.clear();
    }

    private void sendExplicitEmptyIfPreviouslyActive(ServerPlayer viewer, int epoch, long tick) {
        viewerVehicleLastFullTick.remove(viewer.getUUID());
        if (viewersWithActiveProxies.remove(viewer.getUUID())) {
            try {
                byte[] empty = FarPlayerRichWire.encode(new FarPlayerRichWire.RichBatchFrame(epoch, tick, 0, 1, List.of()));
                PacketDistributor.sendToPlayer(viewer, new MctgPayloads.FarPlayerRichPayload(empty));
            } catch (RuntimeException ignored) {}
        }
    }

    static byte[][] resolveCachedEquipmentSlots(
            PlayerTrack track,
            ItemStack[] liveSlots,
            java.util.function.Function<ItemStack, byte[]> nativeEncoder) {
        byte[][] slotBytes = new byte[FarPlayerRichWire.EQUIPMENT_SLOTS][];
        int eqHash = 1;
        for (int i = 0; i < FarPlayerRichWire.EQUIPMENT_SLOTS; i++) {
            ItemStack raw = liveSlots[i] == null ? ItemStack.EMPTY : liveSlots[i];
            boolean sameAsCached = track.slotsInitialized
                    && track.cachedSlotSnapshots[i] != null
                    && ((raw.isEmpty() && track.cachedSlotSnapshots[i].isEmpty())
                            || (!raw.isEmpty()
                                    && !track.cachedSlotSnapshots[i].isEmpty()
                                    && ItemStack.isSameItemSameComponents(raw, track.cachedSlotSnapshots[i])));
            if (!sameAsCached) {
                track.cachedSlotSnapshots[i] = raw.isEmpty() ? ItemStack.EMPTY : raw.copyWithCount(1);
                ItemStack cosmetic = projectCosmeticItemStack(raw);
                byte[] encoded = cosmetic.isEmpty() ? EMPTY_BYTES : nativeEncoder.apply(cosmetic);
                track.cachedSlotBytes[i] = encoded;
                track.cachedSlotHashes[i] = Arrays.hashCode(encoded);
            }
            slotBytes[i] = track.cachedSlotBytes[i];
            eqHash = 31 * eqHash + track.cachedSlotHashes[i];
        }
        track.slotsInitialized = true;
        if (eqHash != track.lastEqHash) {
            track.lastEqHash = eqHash;
            track.eqRev++;
        }
        return slotBytes;
    }

    private FarPlayerRichWire.RichPlayerEntry capturePlayerBase(ServerPlayer target) {
        PlayerTrack track = tracks.computeIfAbsent(target.getUUID(), ignored -> new PlayerTrack());

        ItemStack[] liveSlots = new ItemStack[SLOTS.length];
        for (int i = 0; i < SLOTS.length; i++) {
            liveSlots[i] = target.getItemBySlot(SLOTS[i]);
        }
        byte[][] slotBytes = resolveCachedEquipmentSlots(
                track, liveSlots, cosmetic -> encodeItemStackNative(target, cosmetic));
        var equipment = new FarPlayerRichWire.EquipmentPayload(
                FarPlayerRichWire.EquipmentProfile.NEOFORGE_NATIVE, track.eqRev, slotBytes, null);

        byte[] curiosPayload = null;
        if (config.enableCuriosSync && CuriosCompat.isAvailable()) {
            byte[] captured = CuriosCompat.captureCompressed(target);
            if (captured != null && captured.length <= FarPlayerRichWire.MAX_CURIOS_NBT_BYTES) {
                if (!Arrays.equals(captured, track.lastCuriosBytes)) {
                    track.lastCuriosBytes = captured;
                    track.curiosRev++;
                }
                curiosPayload = captured;
            }
        }

        var actions = new FarPlayerRichWire.ActionVisualState(
                (byte) target.getPose().ordinal(),
                target.getMainArm() == HumanoidArm.RIGHT,
                target.isCrouching(),
                target.isSprinting(),
                target.isSwimming(),
                target.onGround(),
                target.isOnFire(),
                target.isCurrentlyGlowing(),
                target.isInvisible(),
                0x7F,
                target.isUsingItem(),
                target.getUsedItemHand() == InteractionHand.OFF_HAND,
                target.isUsingItem() ? target.getUseItemRemainingTicks() : 0,
                track.swingSeq,
                target.swingingArm == InteractionHand.OFF_HAND);

        return new FarPlayerRichWire.RichPlayerEntry(
                target.getUUID(), target.getGameProfile().getName(),
                target.getX(), target.getY(), target.getZ(),
                target.getYRot(), target.getXRot(), target.getYHeadRot(), target.yBodyRot,
                actions, equipment, track.curiosRev, curiosPayload, List.of());
    }

    /**
     * Strict allowlist cosmetic projection (fixes P1 Rich privacy leak): builds a clean visual
     * {@link ItemStack} carrying ONLY rendering components (dyes, trims, custom model data,
     * enchantment glint, banner patterns, potion tint, skull profile) and NEVER exporting shulker
     * containers, bundle contents, written books, lore, custom_data, or exact stack counts.
     */
    private static <T> void copyComponent(ItemStack from, ItemStack to, DataComponentType<T> type) {
        T val = from.get(type);
        if (val != null) to.set(type, val);
    }

    public static ItemStack projectCosmeticItemStack(ItemStack raw) {
        if (raw == null || raw.isEmpty()) return ItemStack.EMPTY;
        ItemStack projected = new ItemStack(raw.getItem(), 1);
        if (raw.hasFoil()) {
            projected.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        copyComponent(raw, projected, DataComponents.DYED_COLOR);
        copyComponent(raw, projected, DataComponents.TRIM);
        copyComponent(raw, projected, DataComponents.CUSTOM_MODEL_DATA);
        copyComponent(raw, projected, DataComponents.BANNER_PATTERNS);
        copyComponent(raw, projected, DataComponents.BASE_COLOR);
        copyComponent(raw, projected, DataComponents.PROFILE);
        PotionContents potion = raw.get(DataComponents.POTION_CONTENTS);
        if (potion != null) {
            projected.set(DataComponents.POTION_CONTENTS, new PotionContents(potion.potion(), potion.customColor(), List.of()));
        }
        return projected;
    }

    private static byte[] encodeItemStackNative(ServerPlayer owner, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return new byte[0];
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(128), owner.registryAccess());
        try {
            ItemStack.OPTIONAL_STREAM_CODEC.encode(buf, stack);
            int len = buf.readableBytes();
            if (len > FarPlayerRichWire.MAX_SLOT_NATIVE_BYTES) return new byte[0];
            byte[] out = new byte[len];
            buf.readBytes(out);
            return out;
        } catch (RuntimeException e) {
            return new byte[0];
        } finally {
            buf.release();
        }
    }

    private static List<Entity> collectVehicleChain(ServerPlayer target) {
        List<Entity> chain = new ArrayList<>(2);
        Set<Entity> seen = new HashSet<>();
        Entity v = target.getVehicle();
        while (v != null && seen.add(v) && chain.size() < FarPlayerRichWire.MAX_VEHICLE_CHAIN_DEPTH) {
            chain.add(v);
            v = v.getVehicle();
        }
        return chain;
    }

    private FarPlayerRichWire.ComplexVehicleSnapshot captureVehicle(
            Entity v, CreateRailwayServerCompat.ContraptionMeta createMeta, boolean includeFullData) {
        String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(v.getType()).toString();
        float bodyYaw = v instanceof LivingEntity le ? le.yBodyRot : v.getYRot();

        byte[] nbtBytes = null;
        byte[] spawnBytes = null;
        boolean full = false;
        if (includeFullData) {
            nbtBytes = captureSanitizedVehicleNbt(v);
            // Export complex spawn data ONLY for Create contraptions (bounded visual projection — P1)
            spawnBytes = createMeta.isCreateContraption() ? captureComplexSpawnBytes(v) : new byte[0];
            int totalBytes = (nbtBytes == null ? 0 : nbtBytes.length) + (spawnBytes == null ? 0 : spawnBytes.length);
            if (totalBytes > MAX_TOTAL_VEHICLE_PAYLOAD_BYTES) {
                nbtBytes = null;
                spawnBytes = null;
                full = false;
            } else {
                full = (nbtBytes != null && nbtBytes.length > 0) || (spawnBytes != null && spawnBytes.length > 0);
            }
        }

        return new FarPlayerRichWire.ComplexVehicleSnapshot(
                v.getId(), typeId,
                v.getX(), v.getY(), v.getZ(),
                v.getYRot(), v.getXRot(), v.getYHeadRot(), bodyYaw,
                v.onGround(), v.isOnFire(), v.isInvisible(), v.isCurrentlyGlowing(),
                createMeta.isCreateContraption(), createMeta.trainUuid(),
                createMeta.carriageIndex(), createMeta.assemblyEpoch(),
                full, nbtBytes, spawnBytes);
    }

    /** Sanitizes vehicle NBT recursively across BOTH CompoundTag AND ListTag, pruning over-depth nodes (fixes P1). */
    private static byte[] captureSanitizedVehicleNbt(Entity v) {
        try {
            CompoundTag tag = v.saveWithoutId(new CompoundTag());
            sanitizeCompoundTag(tag, 0);
            ByteArrayOutputStream out = new ByteArrayOutputStream(512);
            NbtIo.writeCompressed(tag, out);
            byte[] bytes = out.toByteArray();
            return bytes.length <= FarPlayerRichWire.MAX_VEHICLE_NBT_BYTES ? bytes : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static void sanitizeCompoundTag(CompoundTag tag, int depth) {
        VehicleNbtSanitizer.sanitizeCompound(tag, depth, MC_NBT_ADAPTER);
    }

    private static byte[] captureComplexSpawnBytes(Entity v) {
        if (!(v instanceof IEntityWithComplexSpawn complex)) return new byte[0];
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(512), v.registryAccess());
        try {
            complex.writeSpawnData(buf);
            int len = buf.readableBytes();
            if (len <= 0 || len > FarPlayerRichWire.MAX_VEHICLE_SPAWN_BYTES) return new byte[0];
            byte[] bytes = new byte[len];
            buf.readBytes(bytes);
            return bytes;
        } catch (RuntimeException e) {
            return new byte[0];
        } finally {
            buf.release();
        }
    }
}
