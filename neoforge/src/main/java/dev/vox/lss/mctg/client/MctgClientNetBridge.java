package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.MctgTerrainPolicy;
import dev.vox.lss.common.cdn.V22ClientSyncState;
import dev.vox.lss.common.cdn.Xxh3Hash64;
import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.compat.ModCompat;
import dev.vox.lss.config.LSSClientConfig;
import dev.vox.lss.mctg.net.MctgPayloads;
import dev.vox.lss.networking.client.ClientNetGlue;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * Client-side router connecting NeoForge optional {@code vss-mctg} v22 payloads to
 * {@link VoxyVelocityLifecycleBridge}, {@link CdnLodFetcher}, {@link MctgTerrainPolicy},
 * {@link ClientNetGlue.MctgTerrainBridge}, and {@link FarPlayerRichClientRenderer}.
 *
 * <p>Preserves {@link #initClient()}, {@link #onClientTick()}, and {@link #cdnStatusLine()}
 * signatures consumed by protected {@code LSSNeoClientBootstrap}.
 */
public final class MctgClientNetBridge {
    private static volatile BandAwareVoxyIngester ingester;
    private static volatile CdnLodFetcher cdnFetcher;
    private static volatile CdnLodFetcher.ResetSnapshot pendingResetSnapshot;
    private static volatile boolean pendingRotationCdnRequiredGate;

    private static volatile Object cachedBiomeRegistryRef;
    private static volatile int cachedBlockCount = -1;
    private static volatile int cachedBlockStateCount = -1;
    private static volatile long cachedRegistryFingerprint;

    private MctgClientNetBridge() {}

    static String loadedJarName() {
        try {
            var source = MctgClientNetBridge.class.getProtectionDomain().getCodeSource();
            if (source != null) {
                String name = jarName(source.getLocation().toURI());
                if (name != null) return name;
            }
            // A module-layer CodeSource may only identify a virtual filesystem root.
            return net.neoforged.fml.ModList.get().getModFileById("lss").getFile().getFileName();
        } catch (Exception | LinkageError unavailable) {
            return "unknown";
        }
    }

    static String jarName(URI location) {
        String path = location.getSchemeSpecificPart().replace('\\', '/');
        // SecureJarHandler locations can end in .jar%23<id>!/ on Windows.
        int end = path.lastIndexOf(".jar");
        if (end < 0 || !path.substring(end + 4).matches("(?:#\\d+)?!?/?")) return null;
        return path.substring(path.lastIndexOf('/', end) + 1, end + 4);
    }

    public static synchronized void initClient() {
        if (cdnFetcher != null) return;
        ingester = new BandAwareVoxyIngester();
        cdnFetcher = new CdnLodFetcher(ingester);
        cdnFetcher.setControlSender(MctgPayloads::sendBridgeCtrlToServer);
        cdnFetcher.setRuntimeUsableSupplier(VoxyVelocityLifecycleBridge::isVoxyRuntimeUsable);
        cdnFetcher.setRegistryFingerprintSupplier(MctgClientNetBridge::computeClientRegistryFingerprint);
        cdnFetcher.setRegistryMismatchWipeHook(VoxyVelocityLifecycleBridge::resetActiveCache);
        MctgTerrainPolicy.setClientLegacyTerrainBlocker(MctgClientNetBridge::shouldBlockLegacyTerrainRequests);
        ClientNetGlue.installMctgTerrainBridge(createResetBridge());
        EmbeddiumOptionsBridge.register();
        LSSLogger.info("vss-mctg client v22 CDN + Rich FarPlayers + Velocity Voxy bridge initialized jar=" + loadedJarName());
    }

    static ClientNetGlue.MctgTerrainBridge createResetBridge() {
        return new ClientNetGlue.MctgTerrainBridge() {
            @Override
            public boolean hasActiveSession() {
                CdnLodFetcher f = cdnFetcher;
                return f != null && f.hasActiveSession();
            }

            @Override
            public boolean canDownloadNow() {
                CdnLodFetcher f = cdnFetcher;
                if (f == null || !f.hasActiveSession()) {
                    return false;
                }
                if (!VoxyVelocityLifecycleBridge.isVoxyRuntimeUsable()) {
                    return false;
                }
                if (!LSSClientConfig.CONFIG.snapshot().lod().receive()) {
                    return false;
                }
                return !f.isPausedByOutage();
            }

            @Override
            public void clearCurrentServerCacheAndResync() {
                CdnLodFetcher f = cdnFetcher;
                if (f == null) return;
                f.clearCacheAndResync(VoxyVelocityLifecycleBridge::resetActiveCache);
            }

            @Override
            public void clearAllLocalSyncCaches() {
                pendingRotationCdnRequiredGate = false;
                CdnLodFetcher f = cdnFetcher;
                if (f != null) {
                    f.resetSession();
                }
                BandAwareVoxyIngester ing = ingester;
                if (ing != null) {
                    ing.awaitIdle(2_000L);
                }
                V22ClientSyncState.awaitPendingCloseFlushes(2_000L);
                deleteAllSavedMctgSyncFiles();
            }

            @Override
            public void drainForReset() {
                CdnLodFetcher f = cdnFetcher;
                if (f != null && f.hasActiveSession()) {
                    pendingResetSnapshot = f.pauseAndDrainForReset();
                } else {
                    pendingResetSnapshot = null;
                    BandAwareVoxyIngester ing = ingester;
                    if (ing != null) {
                        ing.awaitIdle(2_000L);
                    }
                    V22ClientSyncState.awaitPendingCloseFlushes(2_000L);
                }
            }

            @Override
            public ModCompat.VoxyResetReport resetCanonicalVoxyOrNull(boolean forceWipe, Path grantedLiveRoot) {
                CdnIdentity activeId = VoxyVelocityLifecycleBridge.activeIdentity();
                if (activeId == null) {
                    return null;
                }
                if (!VoxyVelocityLifecycleBridge.resetActiveCache()) {
                    return ModCompat.VoxyResetReport.of(ModCompat.VoxyResetOutcome.FRESH_CACHE_SELECTED);
                }
                if (VoxyVelocityLifecycleBridge.isVoxyRuntimeUsable()) {
                    return ModCompat.VoxyResetReport.of(ModCompat.VoxyResetOutcome.RESET);
                }
                return ModCompat.VoxyResetReport.of(ModCompat.VoxyResetOutcome.WIPED_NO_INSTANCE);
            }

            @Override
            public boolean canWipeVoxyStorage(Path path) {
                return VoxyVelocityLifecycleBridge.canWipeVoxyStorage(path);
            }

            @Override
            public void resumeAfterReset() {
                CdnLodFetcher.ResetSnapshot snap = pendingResetSnapshot;
                pendingResetSnapshot = null;
                CdnLodFetcher f = cdnFetcher;
                if (f != null && snap != null) {
                    f.resumeFromResetSnapshot(snap);
                }
            }
        };
    }

    private static void deleteAllSavedMctgSyncFiles() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameDirectory == null) return;
            Path savesRoot = mc.gameDirectory.toPath().resolve(".voxy").resolve("saves");
            if (!Files.isDirectory(savesRoot)) return;
            try (Stream<Path> dirs = Files.list(savesRoot)) {
                dirs.filter(Files::isDirectory).forEach(dir -> {
                    Path fn = dir.getFileName();
                    if (fn != null && fn.toString().startsWith("mctg_")) {
                        try {
                            Files.deleteIfExists(dir.resolve(V22ClientSyncState.DEFAULT_FILE_NAME));
                            Files.deleteIfExists(dir.resolve(V22ClientSyncState.DEFAULT_FILE_NAME + ".tmp"));
                        } catch (IOException ignored) {
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Computes a deterministic 64-bit XXH3 fingerprint over {@code BuiltInRegistries.BLOCK} (including per-block
     * state counts) and the active connection/level's {@code Registries.BIOME} key set (C-P1-6).
     * Returns {@code 0L} when dynamic client registries are not yet attached.
     */
    public static long computeClientRegistryFingerprint() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) return 0L;
            RegistryAccess access = mc.level != null
                    ? mc.level.registryAccess()
                    : (mc.getConnection() != null ? mc.getConnection().registryAccess() : null);
            if (access == null) return 0L;
            Registry<Biome> biomeReg = access.registry(Registries.BIOME).orElse(null);
            if (biomeReg == null) return 0L;

            int blockCount = BuiltInRegistries.BLOCK.size();
            int stateCount = Block.BLOCK_STATE_REGISTRY.size();
            long cached = cachedRegistryFingerprint;
            if (cached != 0L
                    && cachedBiomeRegistryRef == biomeReg
                    && cachedBlockCount == blockCount
                    && cachedBlockStateCount == stateCount) {
                return cached;
            }

            List<String> blockDescriptors = new ArrayList<>(blockCount);
            for (ResourceLocation key : BuiltInRegistries.BLOCK.keySet()) {
                Block block = BuiltInRegistries.BLOCK.get(key);
                int states = block == null ? 0 : block.getStateDefinition().getPossibleStates().size();
                blockDescriptors.add(key.toString() + "#" + states);
            }
            List<String> biomeKeys = new ArrayList<>(biomeReg.size());
            for (ResourceLocation key : biomeReg.keySet()) {
                biomeKeys.add(key.toString());
            }

            long computed = computeRegistryFingerprintFromLists(blockDescriptors, stateCount, biomeKeys);
            cachedBiomeRegistryRef = biomeReg;
            cachedBlockCount = blockCount;
            cachedBlockStateCount = stateCount;
            cachedRegistryFingerprint = computed;
            return computed;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    static long computeRegistryFingerprintFromLists(
            List<String> blockDescriptors, int totalBlockStates, List<String> biomeKeys) {
        List<String> sortedBlocks = new ArrayList<>(blockDescriptors);
        Collections.sort(sortedBlocks);
        List<String> sortedBiomes = new ArrayList<>(biomeKeys);
        Collections.sort(sortedBiomes);

        WireBytes.Writer w = new WireBytes.Writer(
                32 + sortedBlocks.size() * 28 + sortedBiomes.size() * 24);
        w.writeInt(0x56323252); // "V22R"
        w.writeVarInt(totalBlockStates);
        w.writeVarInt(sortedBlocks.size());
        for (String b : sortedBlocks) {
            w.writeUtf(b, 512);
        }
        w.writeVarInt(sortedBiomes.size());
        for (String bio : sortedBiomes) {
            w.writeUtf(bio, 512);
        }
        return Xxh3Hash64.nonZeroHash(w.toByteArray());
    }

    public static void onIdentityConfig(byte[] data) {
        try {
            var msg = BridgeControlWire.decode(data);
            if (msg instanceof BridgeControlWire.CanonicalIdentityMsg idMsg) {
                VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(idMsg.identity(), idMsg.switchGeneration());
            }
        } catch (RuntimeException e) {
            LSSLogger.warn("vss-mctg: ignored malformed identity config: " + e.getMessage());
        }
    }

    public static void onBridgeControl(byte[] data) {
        routeBridgeControl(cdnFetcher, data);
    }

    static void routeBridgeControl(CdnLodFetcher fetcher, byte[] data) {
        if (fetcher == null) return;
        try {
            var msg = BridgeControlWire.decode(data);
            if (msg instanceof BridgeControlWire.CanonicalIdentityMsg idMsg) {
                CdnIdentity prevId = VoxyVelocityLifecycleBridge.activeIdentity();
                if (VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(idMsg.identity(), idMsg.switchGeneration())) {
                    if (fetcher.hasActiveSession() && (prevId == null || !prevId.equals(idMsg.identity()))) {
                        if (fetcher.shouldBlockLegacyTerrain()) {
                            pendingRotationCdnRequiredGate = true;
                        }
                        fetcher.resetSession();
                    }
                    if (VoxyVelocityLifecycleBridge.isVoxyRuntimeUsable()) {
                        VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(idMsg.identity());
                    }
                }
            } else if (msg instanceof BridgeControlWire.SyncBootstrap boot) {
                if (boot.switchGeneration() < VoxyVelocityLifecycleBridge.activeSwitchGeneration()
                        || !VoxyVelocityLifecycleBridge.acceptCanonicalIdentity(boot.identity(), boot.switchGeneration())) {
                    LSSLogger.warn("vss-mctg: ignored v22 SyncBootstrap with rejected canonical identity/generation");
                    return;
                }
                CdnIdentity committed = boot.identity();
                fetcher.onSyncBootstrap(boot);
                pendingRotationCdnRequiredGate = false;
                if (VoxyVelocityLifecycleBridge.isVoxyRuntimeUsable()) {
                    VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(committed);
                }
            } else if (msg instanceof BridgeControlWire.RegionBaselineBatch batch) {
                fetcher.onRegionBaselineBatch(batch);
            } else if (msg instanceof BridgeControlWire.Beat15sUpdate beat) {
                fetcher.onBeat15sUpdate(beat);
            }
        } catch (RuntimeException e) {
            LSSLogger.warn("vss-mctg: ignored malformed bridge control frame: " + e.getMessage());
        }
    }

    public static void onFarPlayerRich(byte[] data) {
        FarPlayerRichClientRenderer.handleBatch(data);
    }

    public static void onClientTick() {
        FarPlayerRichClientRenderer.onClientTick();
        VoxyVelocityLifecycleBridge.retryDeferredRetirementOnClientTick();
        if (!VoxyVelocityLifecycleBridge.isVoxyRuntimeUsable()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) return;
        // Keep canonical Voxy DB alignment self-healing even when lod.receive==false or before SyncBootstrap arrives.
        CdnIdentity activeId = VoxyVelocityLifecycleBridge.activeIdentity();
        if (activeId != null && !VoxyVelocityLifecycleBridge.isOpenedVoxyAlignedWith(activeId)) {
            VoxyVelocityLifecycleBridge.ensureVoxyAlignedOnGameThread(activeId);
        }
        CdnLodFetcher fetcher = cdnFetcher;
        if (fetcher == null || !fetcher.hasActiveSession()) return;
        if (!LSSClientConfig.CONFIG.snapshot().lod().receive()) return;
        String dimKey = CdnLodFetcher.encodeClientDimension(mc.level.dimension().location().toString());
        if (dimKey == null) return;
        int radius = LSSClientConfig.CONFIG.snapshot().lod().distanceChunks();
        if (radius <= 0) radius = 128;
        fetcher.tick(dimKey, mc.player.chunkPosition().x, mc.player.chunkPosition().z, radius);
    }

    public static boolean drainIngesterForLifecycleTransition(long timeoutMs) {
        BandAwareVoxyIngester ing = ingester;
        return ing == null || ing.awaitIdle(timeoutMs);
    }

    public static void runWhenIngesterIdle(Runnable callback) {
        if (callback == null) return;
        BandAwareVoxyIngester ing = ingester;
        if (ing == null) {
            callback.run();
            return;
        }
        ing.runWhenIdle(callback);
    }

    public static void onBackendTransitionStart() {
        pendingResetSnapshot = null;
        pendingRotationCdnRequiredGate = false;
        CdnLodFetcher fetcher = cdnFetcher;
        if (fetcher != null) fetcher.resetSession();
        FarPlayerRichClientRenderer.clearAll();
    }

    public static void onFullDisconnect() {
        onBackendTransitionStart();
    }

    static boolean shouldBlockLegacyTerrainRequestsForFetcher(CdnLodFetcher fetcher) {
        return pendingRotationCdnRequiredGate || (fetcher != null && fetcher.shouldBlockLegacyTerrain());
    }

    public static boolean shouldBlockLegacyTerrainRequests() {
        return shouldBlockLegacyTerrainRequestsForFetcher(cdnFetcher);
    }

    static boolean isPendingRotationCdnRequiredGateForTest() {
        return pendingRotationCdnRequiredGate;
    }

    static void clearPendingRotationGateForTest() {
        pendingRotationCdnRequiredGate = false;
    }

    public static String cdnStatusLine() {
        CdnLodFetcher fetcher = cdnFetcher;
        return fetcher == null ? "CDN v22: not initialized" : fetcher.statusSummary();
    }
}
