package dev.vox.lss.velocity;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.cdn.SimpleYamlMap;
import dev.vox.lss.common.cdn.TunnelWireCodec;
import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.store.ZstdRuntime;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Configuration model for the stateless v22 {@code vss-mctg} Velocity Bridge HTTP/WS origin proxy.
 *
 * <p>Preserves {@link #fromYaml(String)}, {@link #clusterId}, and {@code tunnel_shared_secret}
 * parsing required by CI smoke verification while removing obsolete encrypted HTTP, ticket/session,
 * URL signing, port-multiplexing, and TLS complexity.
 */
public final class BridgeConfig {

    private static final List<String> OBSOLETE_V21_KEYS = List.of(
            "auth_mode",
            "edge_auth_mode",
            "tls_enabled",
            "tls_cert_path",
            "tls_key_path",
            "listener_mode",
            "ticket_ttl_sec",
            "session_ttl_sec",
            "cdn_signing_key",
            "ed25519_private_key",
            "warm_on_publish",
            "manifest_cache_sec",
            "tile_pack_enabled"
    );

    /** Optional per-server tunnel credential override under {@code sub_servers}. */
    public record SubServerEndpoint(String serverName, String tunnelSecret) {
        public SubServerEndpoint {
            serverName = CdnIdentity.normalizeSegment(serverName, "serverName");
            tunnelSecret = tunnelSecret == null ? "" : tunnelSecret;
        }
    }

    public static final long DEFAULT_GLOBAL_MAX_INFLIGHT_ORIGIN_BYTES = 128L * 1024L * 1024L;
    public static final long DEFAULT_PER_SERVER_MAX_INFLIGHT_ORIGIN_BYTES = V22Codec.MAX_WIRE_BYTES;

    /**
     * Immutable runtime snapshot safely published across Netty I/O threads on startup and
     * {@code /mctgbridge reload} / {@code /mctgbridge limits}.
     */
    public record RuntimeSnapshot(
            String clusterId,
            String cdnPublicBaseUrl,
            boolean cdnRequired,
            String originSecret,
            byte[] originSecretUtf8,
            String tunnelSharedSecret,
            byte[] tunnelSecretBytes,
            boolean allowDynamicSharedSecretRegistration,
            String dynamicServerIdPrefix,
            int maxConcurrentOriginPullsPerServer,
            long globalOriginUploadKbps,
            long perIpOriginBytesPerSec,
            long globalMaxInFlightOriginBytes,
            long perServerMaxInFlightOriginBytes,
            Map<String, SubServerEndpoint> subServers
    ) {
        public RuntimeSnapshot {
            originSecret = originSecret == null ? "" : originSecret;
            originSecretUtf8 = originSecretUtf8 == null ? new byte[0] : originSecretUtf8.clone();
            tunnelSecretBytes = tunnelSecretBytes == null ? new byte[0] : tunnelSecretBytes.clone();
            dynamicServerIdPrefix = dynamicServerIdPrefix == null ? "" : dynamicServerIdPrefix;
            perIpOriginBytesPerSec = Math.max(0L, perIpOriginBytesPerSec);
            globalMaxInFlightOriginBytes = Math.max(V22Codec.HEADER_BYTES, globalMaxInFlightOriginBytes);
            perServerMaxInFlightOriginBytes = Math.max(V22Codec.HEADER_BYTES, perServerMaxInFlightOriginBytes);
            subServers = subServers == null ? Map.of() : Map.copyOf(subServers);
        }

        public RuntimeSnapshot(
                String clusterId,
                String cdnPublicBaseUrl,
                boolean cdnRequired,
                String originSecret,
                byte[] originSecretUtf8,
                String tunnelSharedSecret,
                byte[] tunnelSecretBytes,
                boolean allowDynamicSharedSecretRegistration,
                String dynamicServerIdPrefix,
                int maxConcurrentOriginPullsPerServer,
                long globalOriginUploadKbps,
                Map<String, SubServerEndpoint> subServers) {
            this(
                    clusterId,
                    cdnPublicBaseUrl,
                    cdnRequired,
                    originSecret,
                    originSecretUtf8,
                    tunnelSharedSecret,
                    tunnelSecretBytes,
                    allowDynamicSharedSecretRegistration,
                    dynamicServerIdPrefix,
                    maxConcurrentOriginPullsPerServer,
                    globalOriginUploadKbps,
                    0L,
                    DEFAULT_GLOBAL_MAX_INFLIGHT_ORIGIN_BYTES,
                    DEFAULT_PER_SERVER_MAX_INFLIGHT_ORIGIN_BYTES,
                    subServers);
        }

        public long globalOriginBytesPerSec() {
            return SimpleYamlMap.kbpsToBytesPerSec(globalOriginUploadKbps);
        }

        /**
         * Zero-allocation authorization check used when {@code SubServerRegistry.byServerId(serverId)}
         * has no active/prior registration yet (e.g. Velocity Bridge restart window before {@code HelloAuth}):
         * returns {@code true} iff {@code rawServerId} is configured under {@code sub_servers} or permitted
         * by dynamic shared-secret registration.
         */
        public boolean isServerAuthorized(String rawServerId) {
            if (rawServerId == null || rawServerId.isBlank()) return false;
            String norm;
            try {
                norm = CdnIdentity.normalizeSegment(rawServerId, "serverId");
            } catch (IllegalArgumentException e) {
                return false;
            }
            SubServerEndpoint ep = subServers.get(norm);
            if (ep != null) {
                return (ep.tunnelSecret() != null && !ep.tunnelSecret().isBlank())
                        || tunnelSecretBytes.length > 0;
            }
            if (!allowDynamicSharedSecretRegistration || tunnelSecretBytes.length == 0) {
                return false;
            }
            if (!dynamicServerIdPrefix.isBlank()) {
                String normPrefix = dynamicServerIdPrefix.trim().toLowerCase(Locale.ROOT);
                if (!norm.startsWith(normPrefix)) {
                    return false;
                }
            }
            return true;
        }

        public Optional<byte[]> resolveInboundTunnelSecret(String rawServerId) {
            if (rawServerId == null || rawServerId.isBlank()) return Optional.empty();
            String norm;
            try {
                norm = CdnIdentity.normalizeSegment(rawServerId, "serverId");
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
            SubServerEndpoint ep = subServers.get(norm);
            if (ep != null) {
                if (ep.tunnelSecret() != null && !ep.tunnelSecret().isBlank()) {
                    return Optional.of(ep.tunnelSecret().getBytes(StandardCharsets.UTF_8));
                }
                return Optional.of(tunnelSecretBytes.clone());
            }
            if (!allowDynamicSharedSecretRegistration) {
                return Optional.empty();
            }
            if (!dynamicServerIdPrefix.isBlank()) {
                String normPrefix = dynamicServerIdPrefix.trim().toLowerCase(Locale.ROOT);
                if (!norm.startsWith(normPrefix)) {
                    return Optional.empty();
                }
            }
            return Optional.of(tunnelSecretBytes.clone());
        }
    }

    public String clusterId = "mctg";
    public volatile String cdnPublicBaseUrl = "https://cdn.example.com";
    public volatile boolean cdnRequired = true;

    /**
     * Optional static CDN origin-pull shared secret checked against {@code X-MCTG-Origin-Secret}.
     * Empty string (default) disables origin header enforcement (plain unauthenticated origin pulls).
     * Requests matching a non-empty {@code originSecret} are treated as trusted CDN origin nodes and
     * exempted from per-IP rate-bucket throttling.
     */
    public volatile String originSecret = "";
    public volatile String tunnelSharedSecret = TunnelWireCodec.randomNonce(16);

    public volatile boolean allowDynamicSharedSecretRegistration = true;
    public volatile String dynamicServerIdPrefix = "";

    public String dedicatedOriginHost = "0.0.0.0";
    public int dedicatedOriginPort = 25580;
    public int originWorkerThreads = Math.max(4, Runtime.getRuntime().availableProcessors());
    public volatile int maxConcurrentOriginPullsPerServer = 64;
    public volatile long globalOriginUploadKbps = 0L;
    /** Optional per-IP untrusted origin-pull cap in kbps (0 = unlimited; trusted CDN secret bypasses this). */
    public volatile long perIpOriginUploadKbps = 0L;
    /** Optional direct byte/sec override for per-IP untrusted origin-pull rate limiting (0 = use kbps). */
    public volatile long perIpRateBytesPerSec = 0L;
    /** Global in-flight origin byte budget across all sub-servers (default 128 MiB). */
    public volatile long globalMaxInFlightOriginBytes = DEFAULT_GLOBAL_MAX_INFLIGHT_ORIGIN_BYTES;
    /** Per-sub-server in-flight origin byte budget (default ~64 MiB = V22Codec.MAX_WIRE_BYTES). */
    public volatile long perServerMaxInFlightOriginBytes = DEFAULT_PER_SERVER_MAX_INFLIGHT_ORIGIN_BYTES;
    public ZstdRuntime.ProviderMode zstdProvider = ZstdRuntime.ProviderMode.AUTO;
    public volatile Map<String, SubServerEndpoint> subServers = new LinkedHashMap<>();

    public BridgeConfig() {
    }

    public long effectivePerIpBytesPerSec() {
        long direct = perIpRateBytesPerSec;
        if (direct > 0L) {
            return direct;
        }
        return SimpleYamlMap.kbpsToBytesPerSec(perIpOriginUploadKbps);
    }

    /** Creates an immutable thread-safe runtime snapshot of the current config values. */
    public RuntimeSnapshot toRuntimeSnapshot() {
        String sec = originSecret == null ? "" : originSecret;
        byte[] secBytes = sec.isEmpty() ? new byte[0] : sec.getBytes(StandardCharsets.UTF_8);
        String tunSec = tunnelSharedSecret == null ? "" : tunnelSharedSecret;
        byte[] tunBytes = tunSec.getBytes(StandardCharsets.UTF_8);
        Map<String, SubServerEndpoint> subs = subServers == null ? Map.of() : Map.copyOf(subServers);
        String baseUrl = cdnPublicBaseUrl == null ? "" : stripTrailingSlash(cdnPublicBaseUrl);
        return new RuntimeSnapshot(
                clusterId,
                baseUrl,
                cdnRequired,
                sec,
                secBytes,
                tunSec,
                tunBytes,
                allowDynamicSharedSecretRegistration,
                dynamicServerIdPrefix,
                maxConcurrentOriginPullsPerServer,
                globalOriginUploadKbps,
                effectivePerIpBytesPerSec(),
                globalMaxInFlightOriginBytes,
                perServerMaxInFlightOriginBytes,
                subs
        );
    }

    /** Validates configuration invariants BEFORE binding any listening sockets. */
    public void validateOrThrow() {
        clusterId = CdnIdentity.normalizeSegment(clusterId, "cluster_id");
        if (originSecret == null) {
            originSecret = "";
        }
        if (!isValidHttpBaseUrl(cdnPublicBaseUrl)) {
            throw new IllegalStateException(
                    "cdn_public_base_url must be a valid http:// or https:// URL with a non-blank host (got: "
                            + cdnPublicBaseUrl + ")");
        }
        cdnPublicBaseUrl = stripTrailingSlash(cdnPublicBaseUrl);
        if (dedicatedOriginPort < 0 || dedicatedOriginPort > 65535) {
            throw new IllegalStateException("dedicated_origin_port out of range 0..65535: " + dedicatedOriginPort);
        }
        if (tunnelSharedSecret == null || tunnelSharedSecret.getBytes(StandardCharsets.UTF_8).length < 16) {
            throw new IllegalStateException("tunnel_shared_secret must be >= 16 UTF-8 bytes");
        }
        if (maxConcurrentOriginPullsPerServer < 1 || maxConcurrentOriginPullsPerServer > 4096) {
            throw new IllegalStateException("max_concurrent_origin_pulls_per_server out of range 1..4096: "
                    + maxConcurrentOriginPullsPerServer);
        }
        if (globalOriginUploadKbps < 0L) {
            throw new IllegalStateException("global_origin_upload_kbps must be >= 0: " + globalOriginUploadKbps);
        }
        if (perIpOriginUploadKbps < 0L || perIpRateBytesPerSec < 0L) {
            throw new IllegalStateException("per_ip_origin_upload_kbps / per_ip_rate_bytes_per_sec must be >= 0");
        }
        if (globalMaxInFlightOriginBytes < V22Codec.HEADER_BYTES
                || perServerMaxInFlightOriginBytes < V22Codec.HEADER_BYTES) {
            throw new IllegalStateException("in-flight origin byte budgets must be >= " + V22Codec.HEADER_BYTES);
        }
        Map<String, SubServerEndpoint> subs = this.subServers;
        if (subs != null) {
            for (SubServerEndpoint ep : subs.values()) {
                if (ep.tunnelSecret() != null && !ep.tunnelSecret().isEmpty()) {
                    if (ep.tunnelSecret().isBlank() || ep.tunnelSecret().getBytes(StandardCharsets.UTF_8).length < 16) {
                        throw new IllegalStateException(
                                "sub_servers." + ep.serverName() + ".tunnel_secret must be empty or >= 16 UTF-8 bytes");
                    }
                }
            }
        }
    }

    public static boolean isValidHttpBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return false;
        String trimmed = stripTrailingSlash(rawUrl);
        if (trimmed.isEmpty()) return false;
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            return uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public byte[] tunnelSecretBytes() {
        return tunnelSharedSecret.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Resolves the authoritative HMAC secret for an inbound reverse-tunnel {@code HelloAuth}.
     * Dedicated per-server {@code tunnel_secret} entries NEVER fall back to {@code tunnel_shared_secret}.
     */
    public Optional<byte[]> resolveInboundTunnelSecret(String rawServerId) {
        return toRuntimeSnapshot().resolveInboundTunnelSecret(rawServerId);
    }

    public long globalOriginBytesPerSec() {
        return SimpleYamlMap.kbpsToBytesPerSec(globalOriginUploadKbps);
    }

    public static long kbpsToBytesPerSec(long kbps) {
        return SimpleYamlMap.kbpsToBytesPerSec(kbps);
    }

    public static BridgeConfig loadOrCreate(Path file) throws IOException {
        if (!Files.exists(file)) {
            BridgeConfig def = new BridgeConfig();
            SimpleYamlMap.writeAtomically(file, def.toYaml());
            return def;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Map<Object, Object> root = SimpleYamlMap.parse(text);
        BridgeConfig loaded = fromYamlMap(root);
        Object rawSecret = root.get("tunnel_shared_secret");
        boolean secretMissingOrBlank = !root.containsKey("tunnel_shared_secret")
                || isYamlNullOrTilde(rawSecret)
                || String.valueOf(rawSecret).trim().isEmpty();
        if (secretMissingOrBlank) {
            SimpleYamlMap.writeAtomically(file, loaded.toYaml());
        }
        return loaded;
    }

    public static BridgeConfig fromYaml(String yamlText) {
        return fromYamlMap(SimpleYamlMap.parse(yamlText));
    }

    private static BridgeConfig fromYamlMap(Map<Object, Object> root) {
        BridgeConfig cfg = new BridgeConfig();
        if (root == null || root.isEmpty()) {
            return cfg;
        }
        warnOnLegacyV21Keys(root);

        cfg.clusterId = CdnIdentity.normalizeSegment(
                SimpleYamlMap.str(root, "cluster_id", cfg.clusterId), "cluster_id");
        if (root.containsKey("cdn_public_base_url")) {
            Object rawBaseUrl = root.get("cdn_public_base_url");
            cfg.cdnPublicBaseUrl = isYamlNullOrTilde(rawBaseUrl) ? "" : stripTrailingSlash(String.valueOf(rawBaseUrl));
        }
        cfg.cdnRequired = SimpleYamlMap.bool(root, "cdn_required", cfg.cdnRequired);
        if (root.containsKey("origin_secret")) {
            Object rawOriginSecret = root.get("origin_secret");
            cfg.originSecret = isYamlNullOrTilde(rawOriginSecret) ? "" : String.valueOf(rawOriginSecret);
            if (!cfg.originSecret.isEmpty()) {
                LSSLogger.warn("vss-mctg v22: non-empty origin_secret is configured; Bridge will enforce the "
                        + "X-MCTG-Origin-Secret header on .v22r/.v22c pulls (returning 403 without it). "
                        + "If upgrading from v21 without CDN custom origin headers, set origin_secret: \"\"");
            }
        }
        if (root.containsKey("tunnel_shared_secret")) {
            Object rawTunnelSecret = root.get("tunnel_shared_secret");
            String parsedSecret = isYamlNullOrTilde(rawTunnelSecret) ? "" : String.valueOf(rawTunnelSecret).trim();
            if (!parsedSecret.isEmpty()) {
                cfg.tunnelSharedSecret = parsedSecret;
            } else {
                LSSLogger.warn("vss-mctg v22: tunnel_shared_secret is empty/null in config; preserving auto-generated random secret");
            }
        }

        cfg.dedicatedOriginHost = SimpleYamlMap.str(root, "dedicated_origin_host", cfg.dedicatedOriginHost);
        long rawPort = SimpleYamlMap.num(root, "dedicated_origin_port", cfg.dedicatedOriginPort);
        if (rawPort < 0L || rawPort > 65535L) {
            throw new IllegalArgumentException("dedicated_origin_port out of range 0..65535: " + rawPort);
        }
        cfg.dedicatedOriginPort = (int) rawPort;
        cfg.originWorkerThreads = Math.clamp(
                SimpleYamlMap.num(root, "origin_worker_threads", cfg.originWorkerThreads), 2, 512);
        cfg.maxConcurrentOriginPullsPerServer = Math.clamp(
                SimpleYamlMap.num(root, "max_concurrent_origin_pulls_per_server", cfg.maxConcurrentOriginPullsPerServer),
                1, 4096);
        cfg.globalOriginUploadKbps = Math.max(0L,
                SimpleYamlMap.num(root, "global_origin_upload_kbps", cfg.globalOriginUploadKbps));
        cfg.perIpOriginUploadKbps = Math.max(0L,
                SimpleYamlMap.num(root, "per_ip_origin_upload_kbps", cfg.perIpOriginUploadKbps));
        cfg.perIpRateBytesPerSec = Math.max(0L,
                SimpleYamlMap.num(root, "per_ip_rate_bytes_per_sec", cfg.perIpRateBytesPerSec));
        if (root.containsKey("global_max_inflight_origin_bytes")) {
            cfg.globalMaxInFlightOriginBytes = Math.max(V22Codec.HEADER_BYTES,
                    SimpleYamlMap.num(root, "global_max_inflight_origin_bytes", cfg.globalMaxInFlightOriginBytes));
        } else if (root.containsKey("global_max_inflight_origin_mib")) {
            cfg.globalMaxInFlightOriginBytes = Math.max(1L,
                    SimpleYamlMap.num(root, "global_max_inflight_origin_mib", 128L)) * 1024L * 1024L;
        }
        if (root.containsKey("per_server_max_inflight_origin_bytes")) {
            cfg.perServerMaxInFlightOriginBytes = Math.max(V22Codec.HEADER_BYTES,
                    SimpleYamlMap.num(root, "per_server_max_inflight_origin_bytes", cfg.perServerMaxInFlightOriginBytes));
        } else if (root.containsKey("per_server_max_inflight_origin_mib")) {
            cfg.perServerMaxInFlightOriginBytes = Math.max(1L,
                    SimpleYamlMap.num(root, "per_server_max_inflight_origin_mib", 64L)) * 1024L * 1024L;
        }
        cfg.zstdProvider = ZstdRuntime.ProviderMode.parse(
                SimpleYamlMap.str(root, "zstd_provider", cfg.zstdProvider.name()), cfg.zstdProvider);

        if (root.get("sub_servers") instanceof Map<?, ?> subs) {
            Map<String, SubServerEndpoint> parsedSubs = new LinkedHashMap<>();
            for (var e : subs.entrySet()) {
                String rawName = String.valueOf(e.getKey());
                String normName = CdnIdentity.normalizeSegment(rawName, "sub_servers." + rawName);
                if (parsedSubs.containsKey(normName)) {
                    throw new IllegalArgumentException(
                            "Duplicate normalized sub_servers entry '" + normName + "' (from '" + rawName + "')");
                }
                String sec = "";
                if (e.getValue() instanceof Map<?, ?> sm && sm.containsKey("tunnel_secret")) {
                    Object rawSubSec = sm.get("tunnel_secret");
                    sec = isYamlNullOrTilde(rawSubSec) ? "" : String.valueOf(rawSubSec);
                }
                parsedSubs.put(normName, new SubServerEndpoint(normName, sec));
            }
            cfg.subServers = Map.copyOf(parsedSubs);
        } else {
            cfg.subServers = Map.of();
        }
        boolean defaultAllowDynamic = cfg.subServers.isEmpty();
        cfg.allowDynamicSharedSecretRegistration = SimpleYamlMap.bool(
                root, "allow_dynamic_shared_secret_registration", defaultAllowDynamic);
        cfg.dynamicServerIdPrefix = SimpleYamlMap.str(root, "dynamic_server_id_prefix", "");
        return cfg;
    }

    private static void warnOnLegacyV21Keys(Map<Object, Object> root) {
        List<String> found = null;
        for (String legacyKey : OBSOLETE_V21_KEYS) {
            if (root.containsKey(legacyKey)) {
                if (found == null) found = new ArrayList<>();
                found.add(legacyKey);
            }
        }
        if (found != null) {
            LSSLogger.warn("vss-mctg v22 migration: ignoring obsolete v21 Bridge config keys " + found
                    + " (v22 uses plain HTTP/WS on dedicated_origin_port with no TLS, URL signing, or SHARED_MC_PORT).");
        }
    }

    public String toYaml() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("# vss-mctg v22 Stateless Velocity Bridge Configuration\n");
        sb.append("cluster_id: ").append(SimpleYamlMap.yamlQuote(clusterId)).append('\n');
        sb.append("cdn_public_base_url: ").append(SimpleYamlMap.yamlQuote(cdnPublicBaseUrl)).append('\n');
        sb.append("cdn_required: ").append(cdnRequired).append("\n\n");

        sb.append("# Optional static X-MCTG-Origin-Secret header required on .v22r/.v22c origin pulls (empty = disabled)\n");
        sb.append("origin_secret: ").append(SimpleYamlMap.yamlQuote(originSecret)).append('\n');
        sb.append("tunnel_shared_secret: ").append(SimpleYamlMap.yamlQuote(tunnelSharedSecret)).append('\n');
        sb.append("allow_dynamic_shared_secret_registration: ").append(allowDynamicSharedSecretRegistration).append('\n');
        sb.append("dynamic_server_id_prefix: ").append(SimpleYamlMap.yamlQuote(dynamicServerIdPrefix)).append("\n\n");

        sb.append("dedicated_origin_host: ").append(SimpleYamlMap.yamlQuote(dedicatedOriginHost)).append('\n');
        sb.append("dedicated_origin_port: ").append(dedicatedOriginPort).append('\n');
        sb.append("origin_worker_threads: ").append(originWorkerThreads).append('\n');
        sb.append("max_concurrent_origin_pulls_per_server: ").append(maxConcurrentOriginPullsPerServer).append('\n');
        sb.append("global_origin_upload_kbps: ").append(globalOriginUploadKbps).append('\n');
        sb.append("per_ip_origin_upload_kbps: ").append(perIpOriginUploadKbps).append('\n');
        if (perIpRateBytesPerSec > 0L) {
            sb.append("per_ip_rate_bytes_per_sec: ").append(perIpRateBytesPerSec).append('\n');
        }
        sb.append("global_max_inflight_origin_bytes: ").append(globalMaxInFlightOriginBytes).append('\n');
        sb.append("per_server_max_inflight_origin_bytes: ").append(perServerMaxInFlightOriginBytes).append('\n');
        sb.append("zstd_provider: ").append(SimpleYamlMap.yamlQuote(zstdProvider.name())).append("\n\n");

        Map<String, SubServerEndpoint> subs = this.subServers;
        if (subs == null || subs.isEmpty()) {
            sb.append("sub_servers: {}\n");
        } else {
            sb.append("sub_servers:\n");
            for (SubServerEndpoint ep : subs.values()) {
                sb.append("  ").append(SimpleYamlMap.yamlQuote(ep.serverName())).append(":\n");
                sb.append("    tunnel_secret: ").append(SimpleYamlMap.yamlQuote(ep.tunnelSecret())).append('\n');
            }
        }
        return sb.toString();
    }

    static String stripTrailingSlash(String url) {
        if (url == null) return null;
        String s = url.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean isYamlNullOrTilde(Object v) {
        return v == null || (v instanceof String s && "~".equals(s.trim()));
    }
}
