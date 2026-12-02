package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.store.ZstdRuntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Shared v22 sub-server YAML configuration base for NeoForge ({@code MctgServerConfig}) and
 * Paper/Folia ({@code PaperMctgConfig}) backends.
 *
 * <p>Retains {@link CpuAffinityBinder} core pinning fields and {@code FULL_CHUNK} terrain-gen
 * configuration while adding v22's two-beat publication &amp; Base compaction settings, eager
 * {@code cluster_id}/{@code server_id} validation, and legacy v21 upgrade warnings.
 */
public abstract class MctgSubServerConfig {

    public enum TunnelMode {
        REVERSE_TO_BRIDGE,
        DISABLED
    }

    /** Immutable snapshot of the active published CDN identity, store epoch, and per-dimension Anti-Xray fingerprints. */
    public record PublishedPolicySnapshot(
            CdnIdentity identity,
            long catalogEpoch,
            Map<String, String> xrayFingerprintsByDimension
    ) {
        public PublishedPolicySnapshot {
            xrayFingerprintsByDimension = xrayFingerprintsByDimension == null
                    ? Map.of()
                    : Map.copyOf(xrayFingerprintsByDimension);
        }
    }

    public static final String STRING_IDENTITY_REGISTRY_SCOPE = "string-identity-v22";
    public static final int MIN_RECOMMENDED_GRACE_PERIOD_SEC = 300;
    private static final Set<String> REMOVED_V21_KEYS = Set.of(
            "persist_dynamic_lods",
            "max_published_bands",
            "max_disk_spill_mib",
            "dedicated_listen_port",
            "require_service_permission",
            "auth_mode",
            "sections_per_band"
    );

    private final List<String> validationWarnings = new ArrayList<>();

    public boolean enabled = false;
    public String clusterId = "mctg";
    public String serverId = "survival-1";
    public String worldUid = "";
    public long incarnation = 1L;

    public TunnelMode tunnelMode = TunnelMode.REVERSE_TO_BRIDGE;
    public String bridgeTunnelUrl = "ws://127.0.0.1:25580/v22/tunnel";
    public String tunnelSharedSecret = "";
    /** Optional local CDN base URL override for standalone setups; empty inherits Bridge's {@code HelloAck}. */
    public String cdnPublicBaseUrl = "";
    public int maxConcurrentStreamsPerPlayer = 6;

    public boolean cdnRequired = true;
    public List<String> cdnFallbackGroups = new ArrayList<>();
    public List<String> cdnFallbackPlayers = new ArrayList<>();

    public ZstdRuntime.ProviderMode zstdProvider = ZstdRuntime.ProviderMode.AUTO;
    public int zstdCompressionLevel = V22Codec.DEFAULT_ZSTD_LEVEL;

    public int publishIntervalSec = 15;
    public int compactDeltaThreshold = 64;
    public int gracePeriodSec = 600;
    public int dirtyPublishBudgetPerTick = 32;

    public boolean enableRichFarPlayers = true;
    public int farPlayerRichIntervalTicks = 5;
    public int farPlayerMaxDistanceBlocks = 2048;

    public boolean includeRegistryInPolicyHash = false;
    public boolean onDemandLodEnabled = true;
    public int maxClientRequestedDistanceChunks = 256;
    public boolean diskConvertEnabled = true;
    public int diskConvertMaxDistanceChunks = 256;
    public int diskReadThreads = 2;
    public String diskReadCpuCores = "";
    public int lodGenerateThreads = 2;
    public String lodGenerateCpuCores = "";
    public boolean terrainGenEnabled = true;
    public OnDemandLodScheduler.TerrainGenMode terrainGenMode = OnDemandLodScheduler.TerrainGenMode.FEATURES;
    public int terrainGenMaxDistanceChunks = 128;
    public int terrainGenThreads = 2;
    public String terrainGenCpuCores = "";
    public boolean prioritizeNativeTerrainGen = true;
    public double terrainGenPauseAboveMspt = 35.0;
    public int onDemandMaxPendingTiles = 1024;
    public int onDemandMaxTilesPerPlayerPerSec = 32;

    protected MctgSubServerConfig() {}

    public boolean hasValidTunnelSecret() {
        return tunnelSharedSecret != null && tunnelSharedSecret.getBytes(StandardCharsets.UTF_8).length >= 16;
    }

    public byte[] tunnelSecretBytes() {
        return (tunnelSharedSecret == null ? "" : tunnelSharedSecret).getBytes(StandardCharsets.UTF_8);
    }

    public boolean isFallbackWhitelisted(String playerName, UUID playerUuid) {
        if (cdnFallbackPlayers == null || cdnFallbackPlayers.isEmpty()) return false;
        String u = playerUuid == null ? "" : playerUuid.toString();
        for (String entry : cdnFallbackPlayers) {
            if (entry == null || entry.isBlank()) continue;
            String t = entry.trim();
            if (t.equalsIgnoreCase(playerName) || t.equalsIgnoreCase(u)) return true;
        }
        return false;
    }

    public boolean isFallbackGroupMatched(Predicate<String> hasGroup) {
        if (hasGroup == null || cdnFallbackGroups == null || cdnFallbackGroups.isEmpty()) return false;
        for (String group : cdnFallbackGroups) {
            if (group != null && !group.isBlank() && hasGroup.test(group.trim())) {
                return true;
            }
        }
        return false;
    }

    public String effectiveRegistryScopeForPolicyHash(String registryContentFingerprint) {
        if (!includeRegistryInPolicyHash) {
            return STRING_IDENTITY_REGISTRY_SCOPE;
        }
        return registryContentFingerprint == null ? "" : registryContentFingerprint;
    }

    public OnDemandLodScheduler.Config toOnDemandConfig() {
        return new OnDemandLodScheduler.Config(
                onDemandLodEnabled,
                maxClientRequestedDistanceChunks,
                diskConvertEnabled,
                diskConvertMaxDistanceChunks,
                diskReadThreads,
                diskReadCpuCores,
                lodGenerateThreads,
                lodGenerateCpuCores,
                terrainGenEnabled,
                terrainGenMode,
                terrainGenMaxDistanceChunks,
                terrainGenThreads,
                terrainGenCpuCores,
                prioritizeNativeTerrainGen,
                terrainGenPauseAboveMspt,
                onDemandMaxPendingTiles,
                onDemandMaxTilesPerPlayerPerSec);
    }

    public V22RegionStore createRegionStore(Path storeDir) {
        return new V22RegionStore(storeDir, gracePeriodSec);
    }

    /** Opens an identity-isolated {@link V22RegionStore} under {@code <baseRootDir>/<identity.localStorageDirectoryName()>/}. */
    public V22RegionStore createRegionStore(Path baseRootDir, CdnIdentity initialIdentity) {
        return V22RegionStore.open(baseRootDir, initialIdentity, gracePeriodSec);
    }

    public abstract String toYaml();

    public static <T extends MctgSubServerConfig> T loadOrCreate(
            Path file,
            Supplier<T> defaultFactory,
            Function<String, T> yamlParser) {
        String name = file != null && file.getFileName() != null
                ? file.getFileName().toString()
                : "vss-mctg.yaml";
        return loadOrCreate(file, name, defaultFactory, yamlParser);
    }

    public static <T extends MctgSubServerConfig> T loadOrCreate(
            Path file,
            String displayName,
            Supplier<T> defaultFactory,
            Function<String, T> yamlParser) {
        try {
            if (!Files.exists(file)) {
                T def = defaultFactory.get();
                def.enabled = false;
                def.worldUid = UUID.randomUUID().toString();
                def.tunnelSharedSecret = TunnelWireCodec.randomNonce(32);
                SimpleYamlMap.writeAtomically(file, def.toYaml());
                LSSLogger.info("Created default " + displayName + " (enabled=false until paired with Velocity Bridge)");
                return def;
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            T loaded = yamlParser.apply(raw);
            if (loaded.worldUid == null || loaded.worldUid.isBlank()) {
                loaded.worldUid = UUID.randomUUID().toString();
                SimpleYamlMap.writeAtomically(file, loaded.toYaml());
                LSSLogger.info("Persisted generated world_uid into " + displayName);
            }
            if (loaded.enabled && loaded.tunnelMode != TunnelMode.DISABLED && !loaded.hasValidTunnelSecret()) {
                LSSLogger.error(displayName + " has enabled=true but tunnel_shared_secret is empty/<16 bytes; disabling tunnel");
                loaded.tunnelMode = TunnelMode.DISABLED;
            }
            return loaded;
        } catch (IOException | RuntimeException e) {
            LSSLogger.error("Failed loading " + displayName + "; failing CLOSED (enabled=false): " + e.getMessage());
            T closed = defaultFactory.get();
            closed.enabled = false;
            closed.tunnelMode = TunnelMode.DISABLED;
            return closed;
        }
    }

    protected void populateBaseFromYaml(Map<?, ?> m) {
        if (m == null || m.isEmpty()) return;
        enabled = SimpleYamlMap.bool(m, "enabled", enabled);
        clusterId = CdnIdentity.normalizeSegment(SimpleYamlMap.str(m, "cluster_id", clusterId), "cluster_id");
        serverId = CdnIdentity.normalizeSegment(SimpleYamlMap.str(m, "server_id", serverId), "server_id");
        worldUid = SimpleYamlMap.str(m, "world_uid", worldUid);
        incarnation = Math.max(0L, SimpleYamlMap.num(m, "incarnation", incarnation));

        List<String> legacyKeysFound = new ArrayList<>();
        for (Object k : m.keySet()) {
            if (k != null && REMOVED_V21_KEYS.contains(String.valueOf(k))) {
                legacyKeysFound.add(String.valueOf(k));
            }
        }
        if (!legacyKeysFound.isEmpty()) {
            LSSLogger.warn("[vss-mctg] Ignored obsolete v21 config keys " + legacyKeysFound
                    + " (v22 uses direct .v22r/.v22c storage and plain HTTP).");
        }

        String rawTunnelMode = SimpleYamlMap.str(m, "tunnel_mode", tunnelMode.name()).trim();
        if ("DISABLED".equalsIgnoreCase(rawTunnelMode)) {
            tunnelMode = TunnelMode.DISABLED;
        } else {
            if (!"REVERSE_TO_BRIDGE".equalsIgnoreCase(rawTunnelMode)) {
                LSSLogger.warn("[vss-mctg] Legacy v21 tunnel_mode '" + rawTunnelMode
                        + "' was removed in v22; migrating to REVERSE_TO_BRIDGE (outbound WebSocket to bridge_tunnel_url).");
            }
            tunnelMode = TunnelMode.REVERSE_TO_BRIDGE;
        }

        bridgeTunnelUrl = SimpleYamlMap.str(m, "bridge_tunnel_url", bridgeTunnelUrl).trim();
        if (bridgeTunnelUrl.contains("/v1/tunnel")) {
            LSSLogger.warn("[vss-mctg] Legacy v21 tunnel path '/v1/tunnel' detected in bridge_tunnel_url ('"
                    + bridgeTunnelUrl + "'); v22 Velocity Bridge listens on '"
                    + SubServerTunnelService.TUNNEL_PATH + "'. Please update bridge_tunnel_url!");
        }

        tunnelSharedSecret = SimpleYamlMap.str(m, "tunnel_shared_secret", tunnelSharedSecret);
        cdnPublicBaseUrl = SimpleYamlMap.str(m, "cdn_public_base_url", cdnPublicBaseUrl);
        maxConcurrentStreamsPerPlayer = Math.clamp(
                SimpleYamlMap.num(m, "max_concurrent_streams_per_player", maxConcurrentStreamsPerPlayer), 1, 64);

        cdnRequired = SimpleYamlMap.bool(m, "cdn_required", cdnRequired);
        cdnFallbackGroups = SimpleYamlMap.parseStringList(m.get("cdn_fallback_groups"));
        cdnFallbackPlayers = SimpleYamlMap.parseStringList(m.get("cdn_fallback_players"));

        zstdProvider = ZstdRuntime.ProviderMode.parse(
                SimpleYamlMap.str(rootStr(m, "zstd_provider", zstdProvider.name()), "zstd_provider", zstdProvider.name()),
                zstdProvider);
        zstdCompressionLevel = Math.clamp(SimpleYamlMap.num(m, "zstd_compression_level", zstdCompressionLevel), 1, 6);

        publishIntervalSec = Math.clamp(SimpleYamlMap.num(m, "publish_interval_sec", publishIntervalSec), 1, 300);
        compactDeltaThreshold = Math.clamp(SimpleYamlMap.num(m, "compact_delta_threshold", compactDeltaThreshold), 1, 256);
        gracePeriodSec = Math.clamp(SimpleYamlMap.num(m, "grace_period_sec", gracePeriodSec), 0, 86_400);
        dirtyPublishBudgetPerTick = Math.clamp(
                SimpleYamlMap.num(m, "dirty_publish_budget_per_tick", dirtyPublishBudgetPerTick), 1, 65_536);

        enableRichFarPlayers = SimpleYamlMap.bool(m, "enable_rich_far_players", enableRichFarPlayers);
        farPlayerRichIntervalTicks = Math.clamp(SimpleYamlMap.num(m, "far_player_rich_interval_ticks", farPlayerRichIntervalTicks), 1, 1200);
        farPlayerMaxDistanceBlocks = Math.clamp(SimpleYamlMap.num(m, "far_player_max_distance_blocks", farPlayerMaxDistanceBlocks), 64, 65_536);

        Map<?, ?> od = SimpleYamlMap.map(m, "on_demand_lod");
        includeRegistryInPolicyHash = SimpleYamlMap.bool(m, "include_registry_in_policy_hash", includeRegistryInPolicyHash);
        onDemandLodEnabled = od.containsKey("enabled")
                ? SimpleYamlMap.bool(od, "enabled", onDemandLodEnabled)
                : yamlBool(od, "on_demand_lod_enabled", m, "on_demand_lod_enabled", onDemandLodEnabled);
        maxClientRequestedDistanceChunks = (int) Math.clamp(
                yamlNum(od, "max_client_requested_distance_chunks", m, "max_client_requested_distance_chunks", maxClientRequestedDistanceChunks),
                16L, 1024L);
        diskConvertEnabled = yamlBool(od, "disk_convert_enabled", m, "disk_convert_enabled", diskConvertEnabled);
        diskConvertMaxDistanceChunks = (int) Math.clamp(
                yamlNum(od, "disk_convert_max_distance_chunks", m, "disk_convert_max_distance_chunks", diskConvertMaxDistanceChunks),
                0L, 1024L);
        diskReadThreads = (int) Math.clamp(
                yamlNum(od, "disk_read_threads", m, "disk_read_threads", diskReadThreads),
                1L, 64L);
        diskReadCpuCores = yamlStr(od, "disk_read_cpu_cores", m, "disk_read_cpu_cores", diskReadCpuCores);
        lodGenerateThreads = (int) Math.clamp(
                yamlNum(od, "lod_generate_threads", m, "lod_generate_threads", lodGenerateThreads),
                1L, 64L);
        lodGenerateCpuCores = yamlStr(od, "lod_generate_cpu_cores", m, "lod_generate_cpu_cores", lodGenerateCpuCores);
        terrainGenEnabled = yamlBool(od, "terrain_gen_enabled", m, "terrain_gen_enabled", terrainGenEnabled);
        terrainGenMode = OnDemandLodScheduler.TerrainGenMode.parse(
                yamlStr(od, "terrain_gen_mode", m, "terrain_gen_mode", terrainGenMode.name()),
                terrainGenMode);
        terrainGenMaxDistanceChunks = (int) Math.clamp(
                yamlNum(od, "terrain_gen_max_distance_chunks", m, "terrain_gen_max_distance_chunks", terrainGenMaxDistanceChunks),
                0L, 1024L);
        terrainGenThreads = (int) Math.clamp(
                yamlNum(od, "terrain_gen_threads", m, "terrain_gen_threads", terrainGenThreads),
                1L, 64L);
        terrainGenCpuCores = yamlStr(od, "terrain_gen_cpu_cores", m, "terrain_gen_cpu_cores", terrainGenCpuCores);
        prioritizeNativeTerrainGen = yamlBool(
                od, "prioritize_native_terrain_gen", m, "prioritize_native_terrain_gen", prioritizeNativeTerrainGen);
        terrainGenPauseAboveMspt = Math.clamp(
                yamlDbl(od, "terrain_gen_pause_above_mspt", m, "terrain_gen_pause_above_mspt", terrainGenPauseAboveMspt),
                10.0, 200.0);
        onDemandMaxPendingTiles = (int) Math.clamp(
                yamlNum(od, "max_pending_tiles", m, "on_demand_max_pending_tiles", onDemandMaxPendingTiles),
                16L, 16_384L);
        onDemandMaxTilesPerPlayerPerSec = (int) Math.clamp(
                yamlNum(od, "max_tiles_per_player_per_sec", m, "on_demand_max_tiles_per_player_per_sec", onDemandMaxTilesPerPlayerPerSec),
                1L, 1024L);

        validationWarnings.clear();
        if (gracePeriodSec < MIN_RECOMMENDED_GRACE_PERIOD_SEC) {
            String warn = "[vss-mctg] grace_period_sec=" + gracePeriodSec
                    + " is below the recommended minimum of " + MIN_RECOMMENDED_GRACE_PERIOD_SEC
                    + "s (5 minutes); clients queuing large .v22r downloads may hit HTTP 404 on superseded blobs.";
            validationWarnings.add(warn);
            LSSLogger.warn(warn);
        }
        if (onDemandLodEnabled && diskConvertEnabled
                && diskConvertMaxDistanceChunks < maxClientRequestedDistanceChunks) {
            String warn = "[vss-mctg] on_demand_lod.disk_convert_max_distance_chunks (" + diskConvertMaxDistanceChunks
                    + ") < max_client_requested_distance_chunks (" + maxClientRequestedDistanceChunks
                    + "); existing .mca chunks in [" + diskConvertMaxDistanceChunks + ".."
                    + maxClientRequestedDistanceChunks + "] will not be converted on demand (outer ring holes!).";
            validationWarnings.add(warn);
            LSSLogger.warn(warn);
        }
    }

    /** Returns immutable validation warnings emitted during the latest YAML parse. */
    public List<String> configWarnings() {
        return List.copyOf(validationWarnings);
    }

    private static Map<?, ?> rootStr(Map<?, ?> m, String unused, String unusedDef) {
        return m;
    }

    private static boolean yamlBool(Map<?, ?> primary, String primaryKey, Map<?, ?> fallback, String fallbackKey, boolean def) {
        if (primary != null && primary.containsKey(primaryKey)) {
            return SimpleYamlMap.bool(primary, primaryKey, def);
        }
        return SimpleYamlMap.bool(fallback, fallbackKey, def);
    }

    private static long yamlNum(Map<?, ?> primary, String primaryKey, Map<?, ?> fallback, String fallbackKey, long def) {
        if (primary != null && primary.containsKey(primaryKey)) {
            return SimpleYamlMap.num(primary, primaryKey, def);
        }
        return SimpleYamlMap.num(fallback, fallbackKey, def);
    }

    private static double yamlDbl(Map<?, ?> primary, String primaryKey, Map<?, ?> fallback, String fallbackKey, double def) {
        if (primary != null && primary.containsKey(primaryKey)) {
            return SimpleYamlMap.dbl(primary, primaryKey, def);
        }
        return SimpleYamlMap.dbl(fallback, fallbackKey, def);
    }

    private static String yamlStr(Map<?, ?> primary, String primaryKey, Map<?, ?> fallback, String fallbackKey, String def) {
        if (primary != null && primary.containsKey(primaryKey)) {
            return SimpleYamlMap.str(primary, primaryKey, def);
        }
        return SimpleYamlMap.str(fallback, fallbackKey, def);
    }

    protected void appendBaseYaml(StringBuilder sb) {
        appendBaseYaml(sb, "");
    }

    protected void appendBaseYaml(StringBuilder sb, String extraFallbackLines) {
        sb.append("enabled: ").append(enabled).append('\n');
        sb.append("cluster_id: ").append(SimpleYamlMap.yamlQuote(clusterId)).append('\n');
        sb.append("server_id: ").append(SimpleYamlMap.yamlQuote(serverId)).append('\n');
        sb.append("world_uid: ").append(SimpleYamlMap.yamlQuote(worldUid)).append('\n');
        sb.append("incarnation: ").append(incarnation).append("\n\n");

        sb.append("# Tunnel mode: REVERSE_TO_BRIDGE | DISABLED\n");
        sb.append("tunnel_mode: ").append(SimpleYamlMap.yamlQuote(tunnelMode.name())).append('\n');
        sb.append("bridge_tunnel_url: ").append(SimpleYamlMap.yamlQuote(bridgeTunnelUrl)).append('\n');
        sb.append("tunnel_shared_secret: ").append(SimpleYamlMap.yamlQuote(tunnelSharedSecret)).append('\n');
        sb.append("cdn_public_base_url: ").append(SimpleYamlMap.yamlQuote(cdnPublicBaseUrl)).append('\n');
        sb.append("max_concurrent_streams_per_player: ").append(maxConcurrentStreamsPerPlayer).append("\n\n");

        sb.append("cdn_required: ").append(cdnRequired).append('\n');
        if (extraFallbackLines != null && !extraFallbackLines.isEmpty()) {
            sb.append(extraFallbackLines);
            if (!extraFallbackLines.endsWith("\n")) sb.append('\n');
        }
        sb.append("cdn_fallback_groups: ").append(SimpleYamlMap.formatYamlList(cdnFallbackGroups)).append('\n');
        sb.append("cdn_fallback_players: ").append(SimpleYamlMap.formatYamlList(cdnFallbackPlayers)).append("\n\n");

        sb.append("# v22 compression, two-beat publication & Base compaction\n");
        sb.append("# zstd_provider: AUTO | EXTERNAL | BUNDLED | DISABLED\n");
        sb.append("# Note: DISABLED disables new SQLite LOD stores and rejects inbound Zstd bands/packs (v22 outbound falls back to RAW).\n");
        sb.append("zstd_provider: ").append(SimpleYamlMap.yamlQuote(zstdProvider.name())).append('\n');
        sb.append("zstd_compression_level: ").append(zstdCompressionLevel).append('\n');
        sb.append("publish_interval_sec: ").append(publishIntervalSec).append('\n');
        sb.append("compact_delta_threshold: ").append(compactDeltaThreshold).append('\n');
        sb.append("grace_period_sec: ").append(gracePeriodSec).append('\n');
        sb.append("dirty_publish_budget_per_tick: ").append(dirtyPublishBudgetPerTick).append("\n\n");

        sb.append("# Rich Far Players\n");
        sb.append("enable_rich_far_players: ").append(enableRichFarPlayers).append('\n');
        sb.append("far_player_rich_interval_ticks: ").append(farPlayerRichIntervalTicks).append('\n');
        sb.append("far_player_max_distance_blocks: ").append(farPlayerMaxDistanceBlocks).append("\n\n");

        sb.append("# On-Demand LOD pipeline & CPU core affinity (SURFACE | FEATURES | FULL_CHUNK)\n");
        sb.append("include_registry_in_policy_hash: ").append(includeRegistryInPolicyHash).append('\n');
        sb.append("on_demand_lod:\n");
        sb.append("  enabled: ").append(onDemandLodEnabled).append('\n');
        sb.append("  max_client_requested_distance_chunks: ").append(maxClientRequestedDistanceChunks).append('\n');
        sb.append("  disk_convert_enabled: ").append(diskConvertEnabled).append('\n');
        sb.append("  disk_convert_max_distance_chunks: ").append(diskConvertMaxDistanceChunks).append('\n');
        sb.append("  disk_read_threads: ").append(diskReadThreads).append('\n');
        sb.append("  disk_read_cpu_cores: ").append(SimpleYamlMap.yamlQuote(diskReadCpuCores)).append('\n');
        sb.append("  lod_generate_threads: ").append(lodGenerateThreads).append('\n');
        sb.append("  lod_generate_cpu_cores: ").append(SimpleYamlMap.yamlQuote(lodGenerateCpuCores)).append('\n');
        sb.append("  terrain_gen_enabled: ").append(terrainGenEnabled).append('\n');
        sb.append("  terrain_gen_mode: ").append(SimpleYamlMap.yamlQuote(
                (terrainGenMode == null ? OnDemandLodScheduler.TerrainGenMode.FEATURES : terrainGenMode).name())).append('\n');
        sb.append("  terrain_gen_max_distance_chunks: ").append(terrainGenMaxDistanceChunks).append('\n');
        sb.append("  terrain_gen_threads: ").append(terrainGenThreads).append('\n');
        sb.append("  terrain_gen_cpu_cores: ").append(SimpleYamlMap.yamlQuote(terrainGenCpuCores)).append('\n');
        sb.append("  prioritize_native_terrain_gen: ").append(prioritizeNativeTerrainGen).append('\n');
        sb.append("  terrain_gen_pause_above_mspt: ").append(terrainGenPauseAboveMspt).append('\n');
        sb.append("  max_pending_tiles: ").append(onDemandMaxPendingTiles).append('\n');
        sb.append("  max_tiles_per_player_per_sec: ").append(onDemandMaxTilesPerPlayerPerSec).append('\n');
    }

    public static String formatStatusSummary(
            String label,
            MctgSubServerConfig cfg,
            boolean halted,
            boolean tunnelConnected,
            V22RegionStore store) {
        boolean enabled = cfg != null && cfg.enabled;
        int regions = store == null ? 0 : store.publishedRegionCount();
        int deltas = store == null ? 0 : store.activeDeltaCountTotal();
        int grace = store == null ? 0 : store.graceFileCount();
        return label + ": enabled=" + enabled
                + ", halted=" + halted
                + ", tunnelConnected=" + tunnelConnected
                + ", zstd=" + ZstdRuntime.status().summary()
                + ", intervalSec=" + (cfg == null ? 0 : cfg.publishIntervalSec)
                + ", compactThreshold=" + (cfg == null ? 0 : cfg.compactDeltaThreshold)
                + ", publishedRegions=" + regions
                + ", activeDeltas=" + deltas
                + ", graceFiles=" + grace;
    }
}
