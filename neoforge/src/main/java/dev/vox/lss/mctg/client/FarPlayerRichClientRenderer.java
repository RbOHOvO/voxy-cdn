package dev.vox.lss.mctg.client;

import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.farplayers.FarPlayerRichWire;
import dev.vox.lss.config.LSSClientConfig;
import dev.vox.lss.mctg.compat.CuriosCompat;
import dev.vox.lss.networking.client.FarPlaneExtension;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraft.world.item.armortrim.TrimMaterial;
import net.minecraft.world.item.armortrim.TrimPattern;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.entity.IEntityWithComplexSpawn;

import java.io.ByteArrayInputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * Rich Far Players client renderer aligning with VSS visual fidelity while keeping LSS's
 * cross-platform architecture:
 * <ul>
 *   <li>Renders BOTH {@code NEOFORGE_NATIVE} full {@code ItemStack.OPTIONAL_STREAM_CODEC}
 *       equipment AND {@code PAPER_PORTABLE} enchanted/dyed/trimmed/CMD items;</li>
 *   <li>Hydrates virtual {@code RemotePlayer} Curios capabilities via {@link CuriosCompat};</li>
 *   <li>Reproduces VSS actions/visuals (crouching, sprinting, swimming, fire, glow, pose,
 *       seated riding pose, active item use, monotonic swing sequence, shortest-arc rotation
 *       interpolation);</li>
 *   <li>Suppresses legacy {@code FarPlayerRenderer} via {@link #isRichStreamActive()}, reports
 *       far-plane distances to {@link FarPlaneExtension}, honors {@link LSSClientConfig}, applies
 *       frustum culling and dimension-aware dynamic sky lighting;</li>
 *   <li>Reconstructs complex modded vehicles &amp; Create 6.x trains via bounded NBT +
 *       {@code IEntityWithComplexSpawn}, gated by {@link CreateContraptionClientCompat#isSafeToUse},
 *       with bounded exponential render-failure backoff and deterministic Flywheel visual teardown.</li>
 * </ul>
 */
public final class FarPlayerRichClientRenderer {
    private static final EquipmentSlot[] SLOTS = {
            EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };
    static final long STALE_NANOS = 4_000_000_000L;
    static final long RICH_STREAM_ACTIVE_WINDOW_NANOS = 3_500_000_000L;
    static final long PRE_LEVEL_BATCH_TTL_NANOS = 3_000_000_000L;
    private static final int MAX_PRE_LEVEL_BUFFERED_FRAMES = 8;

    static final int SYNTH_ENTITY_ID_START = -1_700_000_000;
    static final int SYNTH_ENTITY_ID_MIN = -2_100_000_000;
    private static final AtomicInteger SYNTH_ENTITY_ID_COUNTER = new AtomicInteger(SYNTH_ENTITY_ID_START);

    static final int MAX_VEHICLE_RENDER_FAILURES_BEFORE_SLOW_PROBE = 5;
    static final long INITIAL_VEHICLE_BACKOFF_NANOS = 250_000_000L;
    static final long MAX_VEHICLE_BACKOFF_NANOS = 10_000_000_000L;
    private static final double CONTRAPTION_FRUSTUM_HALF_EXTENT = 24.0;

    private static volatile LongSupplier nanoClock = System::nanoTime;
    private static volatile long lastRichBatchNanos = 0L;
    private static volatile boolean hasReceivedRichBatch = false;

    private static final Deque<FarPlayerRichWire.RichBatchFrame> pendingPreLevelFrames = new ArrayDeque<>();
    private static long pendingPreLevelAtNanos = 0L;

    private static final Map<UUID, ProxyPlayerState> PLAYERS = new HashMap<>();
    private static final Map<Integer, ProxyVehicleState> VEHICLES = new HashMap<>();
    private static volatile int activeRosterEpoch = 0;
    private static volatile ClientLevel lastSeenLevel = null;
    private static long pendingBatchTick = Long.MIN_VALUE;
    private static final Set<Integer> pendingBatchPartsSeen = new HashSet<>();
    private static final Set<UUID> pendingBatchPlayers = new HashSet<>();
    private static final Set<Integer> pendingBatchVehicles = new HashSet<>();

    private static final Set<String> PORTABLE_VANILLA_VEHICLES = Set.of(
            "minecraft:boat", "minecraft:chest_boat", "minecraft:minecart",
            "minecraft:horse", "minecraft:donkey", "minecraft:mule",
            "minecraft:camel", "minecraft:strider", "minecraft:pig",
            "minecraft:llama", "minecraft:trader_llama",
            "minecraft:skeleton_horse", "minecraft:zombie_horse"
    );

    private FarPlayerRichClientRenderer() {}

    static final class ProxyPlayerState {
        RemotePlayer proxy;
        Entity fallbackSeatAnchor;
        int lastEqRev = -1;
        int lastCuriosRev = -1;
        int lastSwingSeq = -1;
        boolean usingItem = false;
        InteractionHand usedHand = InteractionHand.MAIN_HAND;
        double prevX, prevY, prevZ, targetX, targetY, targetZ;
        float prevYaw, targetYaw, prevPitch, targetPitch, prevHeadYaw, targetHeadYaw, prevBodyYaw, targetBodyYaw;
        long lastUpdateNanos;
        int primaryVehicleId = 0;
        List<Integer> vehicleIds = List.of();
    }

    static final class ProxyVehicleState {
        Entity entity;
        String typeId;
        int assemblyEpoch;
        boolean isCreateContraption;
        boolean ridingLinkFailed;
        int consecutiveRenderFailures;
        long retryAfterNanos;
        double x, y, z;
        float yaw, pitch, headYaw, bodyYaw;
        long lastUpdateNanos;

        boolean canAttemptRender(long nowNanos) {
            return entity != null && (retryAfterNanos == 0L || nowNanos >= retryAfterNanos);
        }

        void recordRenderSuccess() {
            consecutiveRenderFailures = 0;
            retryAfterNanos = 0L;
        }

        long recordRenderFailure(long nowNanos) {
            consecutiveRenderFailures = Math.min(consecutiveRenderFailures + 1, 1_000_000);
            long backoff = computeVehicleBackoffNanos(consecutiveRenderFailures);
            retryAfterNanos = nowNanos + backoff;
            return backoff;
        }

        void resetBackoffOnHydrate() {
            consecutiveRenderFailures = 0;
            retryAfterNanos = 0L;
            ridingLinkFailed = false;
        }
    }

    /**
     * Returns {@code true} when a valid {@code vssmctg:far_players_rich} batch arrived within the
     * active stream window ({@link #RICH_STREAM_ACTIVE_WINDOW_NANOS}), suppressing the legacy
     * {@code FarPlayerRenderer} to prevent double-rendered ghost players and vehicles (C-P0-2).
     */
    public static boolean isRichStreamActive() {
        if (!hasReceivedRichBatch) {
            return false;
        }
        long elapsed = nanoClock.getAsLong() - lastRichBatchNanos;
        return elapsed <= RICH_STREAM_ACTIVE_WINDOW_NANOS;
    }

    static long computeVehicleBackoffNanos(int consecutiveFailures) {
        if (consecutiveFailures <= 0) {
            return 0L;
        }
        if (consecutiveFailures >= MAX_VEHICLE_RENDER_FAILURES_BEFORE_SLOW_PROBE) {
            return MAX_VEHICLE_BACKOFF_NANOS;
        }
        int shift = Math.min(consecutiveFailures - 1, 6);
        return Math.min(MAX_VEHICLE_BACKOFF_NANOS, INITIAL_VEHICLE_BACKOFF_NANOS << shift);
    }

    static int computeDynamicPackedLight(boolean fullBright,
                                         boolean hasSkyLight,
                                         boolean hasCeiling,
                                         float skyBrightness,
                                         int vanillaPackedLight) {
        if (fullBright) {
            return LightTexture.FULL_BRIGHT;
        }
        int blockLight = LightTexture.block(vanillaPackedLight);
        if (!hasSkyLight || hasCeiling) {
            return LightTexture.pack(blockLight, 0);
        }
        float clamped = Mth.clamp(skyBrightness, 0.0f, 1.0f);
        int dynamicSky = Mth.clamp(Math.round(15.0f * clamped), 0, 15);
        return LightTexture.pack(blockLight, dynamicSky);
    }

    static int allocateSyntheticEntityId(IntPredicate isIdFree) {
        for (int attempt = 0; attempt < 1024; attempt++) {
            int candidate = SYNTH_ENTITY_ID_COUNTER.decrementAndGet();
            if (candidate <= SYNTH_ENTITY_ID_MIN) {
                SYNTH_ENTITY_ID_COUNTER.compareAndSet(candidate, SYNTH_ENTITY_ID_START);
                candidate = SYNTH_ENTITY_ID_COUNTER.decrementAndGet();
            }
            if (isIdFree == null || isIdFree.test(candidate)) {
                return candidate;
            }
        }
        return SYNTH_ENTITY_ID_COUNTER.decrementAndGet();
    }

    private static int nextSyntheticEntityId(ClientLevel level) {
        return allocateSyntheticEntityId(candidate -> {
            if (level != null && level.getEntity(candidate) != null) {
                return false;
            }
            for (ProxyPlayerState st : PLAYERS.values()) {
                if (st.proxy != null && st.proxy.getId() == candidate) return false;
                if (st.fallbackSeatAnchor != null && st.fallbackSeatAnchor.getId() == candidate) return false;
            }
            for (ProxyVehicleState vs : VEHICLES.values()) {
                if (vs.entity != null && vs.entity.getId() == candidate) return false;
            }
            return true;
        });
    }

    public static void handleBatch(byte[] wireBytes) {
        if (wireBytes == null || wireBytes.length == 0) {
            return;
        }
        FarPlayerRichWire.RichBatchFrame frame;
        try {
            frame = FarPlayerRichWire.decode(wireBytes);
        } catch (RuntimeException e) {
            return;
        }

        long now = nanoClock.getAsLong();
        lastRichBatchNanos = now;
        hasReceivedRichBatch = true;

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc == null ? null : mc.level;
        LocalPlayer local = mc == null ? null : mc.player;
        if (level == null || local == null) {
            bufferPreLevelFrame(frame, now);
            return;
        }

        if (!pendingPreLevelFrames.isEmpty()) {
            replayBufferedPreLevelFrames(mc, level, local, now);
        }
        applyDecodedFrame(mc, level, local, frame, now);
    }

    static void bufferPreLevelFrame(FarPlayerRichWire.RichBatchFrame frame, long nowNanos) {
        if (!pendingPreLevelFrames.isEmpty()) {
            FarPlayerRichWire.RichBatchFrame head = pendingPreLevelFrames.peekFirst();
            if (head != null && (head.rosterEpoch() != frame.rosterEpoch()
                    || head.serverTick() != frame.serverTick()
                    || nowNanos - pendingPreLevelAtNanos > PRE_LEVEL_BATCH_TTL_NANOS)) {
                pendingPreLevelFrames.clear();
            }
        }
        if (pendingPreLevelFrames.size() >= MAX_PRE_LEVEL_BUFFERED_FRAMES) {
            pendingPreLevelFrames.pollFirst();
        }
        pendingPreLevelFrames.addLast(frame);
        pendingPreLevelAtNanos = nowNanos;
    }

    static int bufferedPreLevelFrameCountForTest() {
        return pendingPreLevelFrames.size();
    }

    private static void replayBufferedPreLevelFrames(Minecraft mc, ClientLevel level, LocalPlayer local, long now) {
        boolean valid = now - pendingPreLevelAtNanos <= PRE_LEVEL_BATCH_TTL_NANOS;
        while (!pendingPreLevelFrames.isEmpty()) {
            FarPlayerRichWire.RichBatchFrame buffered = pendingPreLevelFrames.pollFirst();
            if (valid && buffered != null) {
                applyDecodedFrame(mc, level, local, buffered, now);
            }
        }
    }

    private static void applyDecodedFrame(Minecraft mc,
                                          ClientLevel level,
                                          LocalPlayer local,
                                          FarPlayerRichWire.RichBatchFrame frame,
                                          long now) {
        if (frame.rosterEpoch() != activeRosterEpoch) {
            clearProxiesAndVehicles();
            activeRosterEpoch = frame.rosterEpoch();
        }

        if (frame.serverTick() != pendingBatchTick) {
            pendingBatchTick = frame.serverTick();
            pendingBatchPartsSeen.clear();
            pendingBatchPlayers.clear();
            pendingBatchVehicles.clear();
        }
        pendingBatchPartsSeen.add(frame.partIndex());

        Set<Integer> seenVehicles = new HashSet<>();

        for (FarPlayerRichWire.RichPlayerEntry entry : frame.entries()) {
            if (entry.uuid().equals(local.getUUID())) continue;
            pendingBatchPlayers.add(entry.uuid());
            ProxyPlayerState st = PLAYERS.computeIfAbsent(entry.uuid(), k -> new ProxyPlayerState());
            updateProxyPlayer(mc, level, st, entry, now, seenVehicles);
        }
        pendingBatchVehicles.addAll(seenVehicles);

        boolean authoritativeComplete = frame.totalParts() <= 1
                || pendingBatchPartsSeen.size() >= frame.totalParts();
        PLAYERS.entrySet().removeIf(e -> {
            if (!pendingBatchPlayers.contains(e.getKey())
                    && (authoritativeComplete || now - e.getValue().lastUpdateNanos > STALE_NANOS)) {
                disposeProxyPlayerState(e.getValue());
                return true;
            }
            return false;
        });
        VEHICLES.entrySet().removeIf(e -> {
            if (!pendingBatchVehicles.contains(e.getKey())
                    && (authoritativeComplete || now - e.getValue().lastUpdateNanos > STALE_NANOS)) {
                CreateContraptionClientCompat.disposeSyntheticEntity(e.getValue().entity);
                return true;
            }
            return false;
        });
    }

    /** Tick-driven expiry, level-change reset, pre-level batch replay, and 20-TPS animation/interpolation. */
    public static void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc == null ? null : mc.level;
        long now = nanoClock.getAsLong();
        if (level == null) {
            if (!PLAYERS.isEmpty() || !VEHICLES.isEmpty()) {
                clearProxiesAndVehicles();
            }
            if (lastSeenLevel != null && pendingPreLevelFrames.isEmpty()) {
                hasReceivedRichBatch = false;
                lastRichBatchNanos = 0L;
            } else if (!pendingPreLevelFrames.isEmpty() && now - pendingPreLevelAtNanos > PRE_LEVEL_BATCH_TTL_NANOS) {
                pendingPreLevelFrames.clear();
            }
            lastSeenLevel = null;
            return;
        }
        if (lastSeenLevel != null && lastSeenLevel != level) {
            clearProxiesAndVehicles();
        }
        lastSeenLevel = level;

        LocalPlayer local = mc.player;
        if (local != null && !pendingPreLevelFrames.isEmpty()) {
            replayBufferedPreLevelFrames(mc, level, local, now);
        }

        PLAYERS.entrySet().removeIf(e -> {
            if (now - e.getValue().lastUpdateNanos > STALE_NANOS) {
                disposeProxyPlayerState(e.getValue());
                return true;
            }
            ProxyPlayerState st = e.getValue();
            st.prevX = Mth.lerp(0.4, st.prevX, st.targetX);
            st.prevY = Mth.lerp(0.4, st.prevY, st.targetY);
            st.prevZ = Mth.lerp(0.4, st.prevZ, st.targetZ);
            st.prevYaw = lerpAngle(0.4f, st.prevYaw, st.targetYaw);
            st.prevPitch = Mth.lerp(0.4f, st.prevPitch, st.targetPitch);
            st.prevHeadYaw = lerpAngle(0.4f, st.prevHeadYaw, st.targetHeadYaw);
            st.prevBodyYaw = lerpAngle(0.4f, st.prevBodyYaw, st.targetBodyYaw);
            if (st.proxy != null && st.proxy.swinging) {
                st.proxy.swingTime++;
                if (st.proxy.swingTime >= 6) {
                    st.proxy.swinging = false;
                    st.proxy.swingTime = 0;
                }
            }
            return false;
        });
        VEHICLES.entrySet().removeIf(e -> {
            if (now - e.getValue().lastUpdateNanos > STALE_NANOS) {
                CreateContraptionClientCompat.disposeSyntheticEntity(e.getValue().entity);
                return true;
            }
            return false;
        });
    }

    private static void disposeProxyPlayerState(ProxyPlayerState st) {
        if (st == null) return;
        if (st.proxy != null) {
            stopRidingContained(st.proxy);
        }
        if (st.fallbackSeatAnchor != null) {
            CreateContraptionClientCompat.disposeSyntheticEntity(st.fallbackSeatAnchor);
            st.fallbackSeatAnchor = null;
        }
    }

    private static void clearProxiesAndVehicles() {
        for (ProxyPlayerState st : PLAYERS.values()) {
            disposeProxyPlayerState(st);
        }
        PLAYERS.clear();
        for (ProxyVehicleState vs : VEHICLES.values()) {
            CreateContraptionClientCompat.disposeSyntheticEntity(vs.entity);
        }
        VEHICLES.clear();
        pendingBatchTick = Long.MIN_VALUE;
        pendingBatchPartsSeen.clear();
        pendingBatchPlayers.clear();
        pendingBatchVehicles.clear();
    }

    public static void clearAll() {
        clearProxiesAndVehicles();
        pendingPreLevelFrames.clear();
        pendingPreLevelAtNanos = 0L;
        hasReceivedRichBatch = false;
        lastRichBatchNanos = 0L;
    }

    static void setNanoClockForTest(LongSupplier clock) {
        nanoClock = clock != null ? clock : System::nanoTime;
    }

    static void resetStateForTest() {
        clearAll();
        activeRosterEpoch = 0;
        lastSeenLevel = null;
        SYNTH_ENTITY_ID_COUNTER.set(SYNTH_ENTITY_ID_START);
        nanoClock = System::nanoTime;
    }

    public static void onRenderStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES) return;
        var fpCfg = LSSClientConfig.CONFIG.snapshot().farPlayers();
        if (!fpCfg.enabled()) {
            if (!PLAYERS.isEmpty() || !VEHICLES.isEmpty()) {
                clearProxiesAndVehicles();
            }
            return;
        }
        if (PLAYERS.isEmpty()) return;

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        LocalPlayer local = mc.player;
        PoseStack poseStack = event.getPoseStack();
        if (level == null || local == null || poseStack == null) return;

        FarPlaneExtension.rendererPass(mc.gameRenderer.getDepthFar());

        Vec3 cam = event.getCamera().getPosition();
        Frustum frustum = event.getFrustum();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(true);
        long now = nanoClock.getAsLong();

        int minRender = fpCfg.distance().minBlocks();
        int maxRender = fpCfg.renderDistanceBlocks();
        boolean fullBright = fpCfg.fullBright();
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        boolean hasCeiling = level.dimensionType().hasCeiling();
        float skyBrightness = hasSkyLight && !hasCeiling ? level.getSkyDarken(partialTick) : 0.0f;

        Set<Integer> renderedVehicles = new HashSet<>();
        PoseStack.Pose passMark = markPose(poseStack);
        try {
            for (Map.Entry<UUID, ProxyPlayerState> e : PLAYERS.entrySet()) {
                ProxyPlayerState st = e.getValue();
                RemotePlayer proxy = st.proxy;
                if (proxy == null) continue;

                double rx = Mth.lerp(partialTick, st.prevX, st.targetX);
                double ry = Mth.lerp(partialTick, st.prevY, st.targetY);
                double rz = Mth.lerp(partialTick, st.prevZ, st.targetZ);
                Vec3 renderPos = new Vec3(rx, ry, rz);

                double playerDist = renderPos.distanceTo(local.position());
                if (playerDist < minRender || (maxRender > 0 && playerDist > maxRender)) {
                    continue;
                }

                // Exact vanilla handoff: do NOT double-render if real player entity is already rendered by vanilla
                Entity real = level.getPlayerByUUID(e.getKey());
                if (real != null && !real.isRemoved()) {
                    double dSq = real.distanceToSqr(cam);
                    if (real.shouldRenderAtSqrDistance(dSq)) {
                        continue;
                    }
                }

                double camDist = renderPos.distanceTo(cam);
                FarPlaneExtension.report(camDist);

                // Render vehicle chain (deduplicated + Create readiness gated + bounded failure backoff)
                for (int vId : st.vehicleIds) {
                    if (!renderedVehicles.add(vId)) continue;
                    ProxyVehicleState vs = VEHICLES.get(vId);
                    if (vs == null || !vs.canAttemptRender(now)) continue;
                    if (!CreateContraptionClientCompat.isSafeToUse(vs.entity)) continue;

                    double vCamDist = Math.sqrt(cam.distanceToSqr(vs.x, vs.y, vs.z));
                    FarPlaneExtension.report(vCamDist);
                    vs.entity.setPos(vs.x, vs.y, vs.z);
                    if (!isEntityVisibleInFrustum(frustum, vs.entity, vs.x, vs.y, vs.z, vs.isCreateContraption)) {
                        continue;
                    }

                    PoseStack.Pose vehicleMark = markPose(poseStack);
                    try {
                        int vLight = resolveEntityLight(dispatcher, vs.entity, partialTick,
                                fullBright, hasSkyLight, hasCeiling, skyBrightness);
                        dispatcher.render(vs.entity, vs.x - cam.x, vs.y - cam.y, vs.z - cam.z,
                                vs.yaw, partialTick, poseStack, buffers, vLight);
                        vs.recordRenderSuccess();
                    } catch (Throwable t) {
                        long backoffNanos = vs.recordRenderFailure(now);
                        LSSLogger.debug("vss-mctg: transient vehicle render failure #"
                                + vs.consecutiveRenderFailures + " for " + vs.typeId
                                + " (backing off " + (backoffNanos / 1_000_000L) + "ms): " + t.getMessage());
                    } finally {
                        unwindPose(poseStack, vehicleMark);
                    }
                }

                syncRidingPose(level, st, proxy);

                proxy.xo = rx;
                proxy.yo = ry;
                proxy.zo = rz;
                proxy.xOld = rx;
                proxy.yOld = ry;
                proxy.zOld = rz;
                proxy.setPos(rx, ry, rz);
                float renderYaw = lerpAngle(partialTick, st.prevYaw, st.targetYaw);
                float renderPitch = Mth.lerp(partialTick, st.prevPitch, st.targetPitch);
                proxy.setYRot(renderYaw);
                proxy.yRotO = renderYaw;
                proxy.setXRot(renderPitch);
                proxy.xRotO = renderPitch;
                proxy.yHeadRot = lerpAngle(partialTick, st.prevHeadYaw, st.targetHeadYaw);
                proxy.yHeadRotO = proxy.yHeadRot;
                proxy.yBodyRot = lerpAngle(partialTick, st.prevBodyYaw, st.targetBodyYaw);
                proxy.yBodyRotO = proxy.yBodyRot;

                if (!isEntityVisibleInFrustum(frustum, proxy, rx, ry, rz, false)) {
                    continue;
                }

                PoseStack.Pose playerMark = markPose(poseStack);
                try {
                    int pLight = resolveEntityLight(dispatcher, proxy, partialTick,
                            fullBright, hasSkyLight, hasCeiling, skyBrightness);
                    dispatcher.render(proxy, rx - cam.x, ry - cam.y, rz - cam.z,
                            renderYaw, partialTick, poseStack, buffers, pLight);
                } catch (Throwable ignored) {
                } finally {
                    unwindPose(poseStack, playerMark);
                }
            }
            buffers.endLastBatch();
        } finally {
            unwindPose(poseStack, passMark);
        }
    }

    private static int resolveEntityLight(EntityRenderDispatcher dispatcher,
                                          Entity entity,
                                          float partialTick,
                                          boolean fullBright,
                                          boolean hasSkyLight,
                                          boolean hasCeiling,
                                          float skyBrightness) {
        if (fullBright) {
            return LightTexture.FULL_BRIGHT;
        }
        int vanilla = 0;
        try {
            vanilla = dispatcher.getPackedLightCoords(entity, partialTick);
        } catch (Throwable ignored) {
        }
        return computeDynamicPackedLight(false, hasSkyLight, hasCeiling, skyBrightness, vanilla);
    }

    private static boolean isEntityVisibleInFrustum(Frustum frustum,
                                                    Entity entity,
                                                    double x,
                                                    double y,
                                                    double z,
                                                    boolean isLargeContraption) {
        if (frustum == null) {
            return true;
        }
        AABB box;
        try {
            box = entity.getBoundingBoxForCulling().inflate(0.5);
        } catch (Throwable t) {
            box = null;
        }
        double minExtent = isLargeContraption ? CONTRAPTION_FRUSTUM_HALF_EXTENT : 2.0;
        if (box == null || box.hasNaN() || box.getSize() == 0.0) {
            box = new AABB(x - minExtent, y - minExtent, z - minExtent,
                    x + minExtent, y + minExtent, z + minExtent);
        } else if (isLargeContraption) {
            box = box.minmax(new AABB(
                    x - CONTRAPTION_FRUSTUM_HALF_EXTENT,
                    y - CONTRAPTION_FRUSTUM_HALF_EXTENT,
                    z - CONTRAPTION_FRUSTUM_HALF_EXTENT,
                    x + CONTRAPTION_FRUSTUM_HALF_EXTENT,
                    y + CONTRAPTION_FRUSTUM_HALF_EXTENT,
                    z + CONTRAPTION_FRUSTUM_HALF_EXTENT));
        }
        return frustum.isVisible(box);
    }

    private static void syncRidingPose(ClientLevel level, ProxyPlayerState st, RemotePlayer proxy) {
        if (st.primaryVehicleId == 0) {
            if (proxy.isPassenger()) {
                stopRidingContained(proxy);
            }
            return;
        }
        ProxyVehicleState vs = VEHICLES.get(st.primaryVehicleId);
        if (vs != null && vs.entity != null && !vs.isCreateContraption && !vs.ridingLinkFailed) {
            if (proxy.getVehicle() != vs.entity) {
                stopRidingContained(proxy);
                try {
                    if (proxy.startRiding(vs.entity, true)) {
                        return;
                    }
                    vs.ridingLinkFailed = true;
                } catch (Throwable t) {
                    vs.ridingLinkFailed = true;
                }
            } else {
                return;
            }
        }
        // Fallback seat anchor for Create contraptions (avoiding client seat-map NPEs) or unhydrated vehicles
        if (st.fallbackSeatAnchor == null || st.fallbackSeatAnchor.isRemoved() || st.fallbackSeatAnchor.level() != level) {
            if (st.fallbackSeatAnchor != null) {
                CreateContraptionClientCompat.disposeSyntheticEntity(st.fallbackSeatAnchor);
            }
            Entity seat = EntityType.MINECART.create(level);
            if (seat != null) {
                seat.setId(nextSyntheticEntityId(level));
                seat.noPhysics = true;
                seat.setNoGravity(true);
                seat.setInvisible(true);
            }
            st.fallbackSeatAnchor = seat;
        }
        if (st.fallbackSeatAnchor != null) {
            st.fallbackSeatAnchor.setPos(st.targetX, st.targetY, st.targetZ);
            if (proxy.getVehicle() != st.fallbackSeatAnchor) {
                stopRidingContained(proxy);
                try {
                    proxy.startRiding(st.fallbackSeatAnchor, true);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void stopRidingContained(Entity entity) {
        try {
            entity.stopRiding();
        } catch (Throwable ignored) {
        }
    }

    private static PoseStack.Pose markPose(PoseStack poseStack) {
        poseStack.pushPose();
        return poseStack.last();
    }

    private static void unwindPose(PoseStack poseStack, PoseStack.Pose mark) {
        if (mark == null) return;
        while (!poseStack.clear() && poseStack.last() != mark) {
            poseStack.popPose();
        }
        if (!poseStack.clear() && poseStack.last() == mark) {
            poseStack.popPose();
        }
    }

    private static void updateProxyPlayer(Minecraft mc, ClientLevel level, ProxyPlayerState st,
                                          FarPlayerRichWire.RichPlayerEntry entry, long now,
                                          Set<Integer> seenVehicles) {
        if (st.proxy == null || st.proxy.level() != level) {
            disposeProxyPlayerState(st);
            GameProfile profile = resolveProfile(mc, entry.uuid(), entry.name());
            st.proxy = new RemotePlayer(level, profile);
            st.proxy.setId(nextSyntheticEntityId(level));
            st.prevX = entry.x(); st.prevY = entry.y(); st.prevZ = entry.z();
            st.prevYaw = entry.yaw(); st.prevPitch = entry.pitch();
            st.prevHeadYaw = entry.headYaw(); st.prevBodyYaw = entry.bodyYaw();
        } else {
            // Teleport reset if jumped > 32 blocks
            double jumpSq = (entry.x() - st.targetX) * (entry.x() - st.targetX)
                    + (entry.y() - st.targetY) * (entry.y() - st.targetY)
                    + (entry.z() - st.targetZ) * (entry.z() - st.targetZ);
            if (jumpSq > 1024.0) {
                st.prevX = entry.x(); st.prevY = entry.y(); st.prevZ = entry.z();
            } else {
                st.prevX = st.targetX; st.prevY = st.targetY; st.prevZ = st.targetZ;
            }
            st.prevYaw = st.targetYaw; st.prevPitch = st.targetPitch;
            st.prevHeadYaw = st.targetHeadYaw; st.prevBodyYaw = st.targetBodyYaw;
        }
        st.targetX = entry.x(); st.targetY = entry.y(); st.targetZ = entry.z();
        st.targetYaw = entry.yaw(); st.targetPitch = entry.pitch();
        st.targetHeadYaw = entry.headYaw(); st.targetBodyYaw = entry.bodyYaw();
        st.lastUpdateNanos = now;

        RemotePlayer p = st.proxy;
        p.setPos(entry.x(), entry.y(), entry.z());
        var a = entry.actions();
        Pose[] poses = Pose.values();
        if (a.poseOrdinal() >= 0 && a.poseOrdinal() < poses.length) p.setPose(poses[a.poseOrdinal()]);
        p.setMainArm(a.mainArmRight() ? HumanoidArm.RIGHT : HumanoidArm.LEFT);
        p.setShiftKeyDown(a.crouching());
        p.setSprinting(a.sprinting());
        p.setSwimming(a.swimming());
        p.setOnGround(a.onGround());
        p.setRemainingFireTicks(a.onFire() ? 20 : 0);
        p.setInvisible(a.invisible());

        // Active item use (bow draw, shield, eating, drinking)
        InteractionHand useHand = a.usedItemOffhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        if (a.usingItem()) {
            if (!st.usingItem || st.usedHand != useHand) {
                p.startUsingItem(useHand);
                st.usingItem = true;
                st.usedHand = useHand;
            }
        } else if (st.usingItem) {
            p.stopUsingItem();
            st.usingItem = false;
        }

        // Monotonic swing sequence (never drops fast consecutive swings!)
        if (st.lastSwingSeq >= 0 && a.swingSequence() != st.lastSwingSeq) {
            p.swinging = true;
            p.swingingArm = a.swingOffhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
            p.swingTime = 0;
            p.oAttackAnim = 0f;
            p.attackAnim = 0f;
        }
        st.lastSwingSeq = a.swingSequence();

        // Rich equipment (NeoForge native DataComponents OR Paper portable appearance)
        var eq = entry.equipment();
        if (eq.equipmentRevision() != st.lastEqRev) {
            applyEquipment(level, p, eq);
            st.lastEqRev = eq.equipmentRevision();
        }

        // Curios accessories
        if (entry.curiosNbtBytes() != null && entry.curiosRevision() != st.lastCuriosRev) {
            if (CuriosCompat.applyCompressed(p, entry.curiosNbtBytes())) {
                st.lastCuriosRev = entry.curiosRevision();
            }
        }

        // Vehicles & Create 6.x contraptions/trains
        List<Integer> vIds = new ArrayList<>(entry.vehicles().size());
        for (var vs : entry.vehicles()) {
            seenVehicles.add(vs.sourceEntityId());
            vIds.add(vs.sourceEntityId());
            updateProxyVehicle(level, vs, now);
        }
        st.vehicleIds = vIds;
        st.primaryVehicleId = vIds.isEmpty() ? 0 : vIds.get(0);
    }

    private static void applyEquipment(ClientLevel level, RemotePlayer p, FarPlayerRichWire.EquipmentPayload eq) {
        if (eq.profile() == FarPlayerRichWire.EquipmentProfile.NEOFORGE_NATIVE && eq.nativeSlotBytes() != null) {
            for (int i = 0; i < SLOTS.length; i++) {
                byte[] raw = eq.nativeSlotBytes()[i];
                if (raw == null || raw.length == 0) {
                    p.setItemSlot(SLOTS[i], ItemStack.EMPTY);
                    continue;
                }
                RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(raw), level.registryAccess());
                try {
                    ItemStack decoded = ItemStack.OPTIONAL_STREAM_CODEC.decode(buf);
                    p.setItemSlot(SLOTS[i], decoded);
                } catch (RuntimeException ignored) {
                    p.setItemSlot(SLOTS[i], ItemStack.EMPTY);
                } finally {
                    buf.release();
                }
            }
        } else if (eq.profile() == FarPlayerRichWire.EquipmentProfile.PAPER_PORTABLE && eq.portableSlots() != null) {
            for (int i = 0; i < SLOTS.length; i++) {
                var app = eq.portableSlots()[i];
                p.setItemSlot(SLOTS[i], materializePortable(level, app));
            }
        }
    }

    private static ItemStack materializePortable(ClientLevel level, FarPlayerRichWire.PortableItemAppearance app) {
        if (app == null || app.itemId() == null || app.itemId().isEmpty()) return ItemStack.EMPTY;
        ResourceLocation rl = ResourceLocation.tryParse(app.itemId());
        if (rl == null) return ItemStack.EMPTY;
        Item item = BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
        if (item == null) return ItemStack.EMPTY;
        ItemStack stack = new ItemStack(item, Math.max(1, app.count()));
        if (app.enchantedGlint()) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        if (app.dyedColorRgb() != -1) {
            stack.set(DataComponents.DYED_COLOR, new DyedItemColor(app.dyedColorRgb(), true));
        }
        if (app.customModelData() != 0) {
            stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(app.customModelData()));
        }
        if (app.trimMaterial() != null && !app.trimMaterial().isEmpty()
                && app.trimPattern() != null && !app.trimPattern().isEmpty()) {
            try {
                var matReg = level.registryAccess().registryOrThrow(Registries.TRIM_MATERIAL);
                var patReg = level.registryAccess().registryOrThrow(Registries.TRIM_PATTERN);
                Holder<TrimMaterial> mat = matReg.getHolder(ResourceKey.create(Registries.TRIM_MATERIAL, ResourceLocation.parse(app.trimMaterial()))).orElse(null);
                Holder<TrimPattern> pat = patReg.getHolder(ResourceKey.create(Registries.TRIM_PATTERN, ResourceLocation.parse(app.trimPattern()))).orElse(null);
                if (mat != null && pat != null) {
                    stack.set(DataComponents.TRIM, new ArmorTrim(mat, pat));
                }
            } catch (RuntimeException ignored) {
            }
        }
        return stack;
    }

    private static void updateProxyVehicle(ClientLevel level, FarPlayerRichWire.ComplexVehicleSnapshot snap, long now) {
        ProxyVehicleState st = VEHICLES.computeIfAbsent(snap.sourceEntityId(), k -> new ProxyVehicleState());
        st.x = snap.x(); st.y = snap.y(); st.z = snap.z();
        st.yaw = snap.yaw(); st.pitch = snap.pitch();
        st.headYaw = snap.headYaw(); st.bodyYaw = snap.bodyYaw();
        st.isCreateContraption = snap.isCreateContraption();
        st.lastUpdateNanos = now;

        boolean needRecreate = st.entity == null
                || st.entity.isRemoved()
                || st.entity.level() != level
                || !snap.entityTypeId().equals(st.typeId)
                || (snap.hasFullData() && snap.assemblyEpoch() != st.assemblyEpoch)
                || (snap.hasFullData() && st.consecutiveRenderFailures >= MAX_VEHICLE_RENDER_FAILURES_BEFORE_SLOW_PROBE);

        boolean canCreatePortable = !snap.hasFullData() && PORTABLE_VANILLA_VEHICLES.contains(snap.entityTypeId());
        if (needRecreate && (snap.hasFullData() || canCreatePortable)) {
            CreateContraptionClientCompat.disposeSyntheticEntity(st.entity);
            st.entity = createVehicleEntity(level, snap);
            st.typeId = snap.entityTypeId();
            st.assemblyEpoch = snap.assemblyEpoch();
            st.resetBackoffOnHydrate();
        }
        if (st.entity != null) {
            st.entity.setPos(snap.x(), snap.y(), snap.z());
            st.entity.setYRot(snap.yaw());
            st.entity.setXRot(snap.pitch());
            st.entity.setOnGround(snap.onGround());
            st.entity.setInvisible(snap.invisible());
        }
    }

    private static Entity createVehicleEntity(ClientLevel level, FarPlayerRichWire.ComplexVehicleSnapshot snap) {
        ResourceLocation rl = ResourceLocation.tryParse(snap.entityTypeId());
        if (rl == null) return null;
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(rl).orElse(null);
        if (type == null) return null;
        Entity candidate;
        try {
            candidate = type.create(level);
        } catch (RuntimeException e) {
            return null;
        }
        if (candidate == null) return null;

        try {
            if (snap.entityNbtBytes() != null && snap.entityNbtBytes().length > 0) {
                CompoundTag tag = NbtIo.readCompressed(
                        new ByteArrayInputStream(snap.entityNbtBytes()),
                        NbtAccounter.create(512L * 1024L));
                candidate.load(tag);
            }
            if (snap.complexSpawnBytes() != null && snap.complexSpawnBytes().length > 0
                    && candidate instanceof IEntityWithComplexSpawn complex) {
                RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(
                        Unpooled.wrappedBuffer(snap.complexSpawnBytes()), level.registryAccess());
                try {
                    complex.readSpawnData(buf);
                } finally {
                    buf.release();
                }
            }
            candidate.setId(nextSyntheticEntityId(level));
            candidate.noPhysics = true;
            candidate.setNoGravity(true);
            return candidate;
        } catch (Throwable t) {
            LSSLogger.debug("vss-mctg: failed hydrating distant vehicle " + snap.entityTypeId() + ": " + t.getMessage());
            CreateContraptionClientCompat.disposeSyntheticEntity(candidate);
            return null;
        }
    }

    private static GameProfile resolveProfile(Minecraft mc, UUID uuid, String name) {
        if (mc.getConnection() != null) {
            PlayerInfo info = mc.getConnection().getPlayerInfo(uuid);
            if (info != null) return info.getProfile();
        }
        return new GameProfile(uuid, name == null || name.isBlank() ? "Player" : name);
    }

    private static float lerpAngle(float t, float from, float to) {
        float diff = Mth.wrapDegrees(to - from);
        return from + diff * t;
    }
}
