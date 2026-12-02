package dev.vox.lss.common.cdn;

import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Canonical, connection-independent identity of a managed world published through
 * {@code vss-mctg} v22. Isolates distinct sub-servers, world UIDs, world resets
 * ({@code incarnation}), and Anti-Xray disclosure policies ({@code policyHash}) across
 * multi-line Velocity entry hosts and CDN namespaces.
 */
public record CdnIdentity(
        String clusterId,
        String serverId,
        String worldUid,
        long incarnation,
        String policyHash,
        int schemaVersion
) {
    public static final int CURRENT_SCHEMA_VERSION = 22;
    public static final int MAX_ID_LENGTH = 64;
    public static final int MAX_POLICY_HASH_LENGTH = 64;
    private static final int MAX_WORLD_HASH_CACHE = 4096;
    private static final HexFormat HEX = HexFormat.of();
    private static final ThreadLocal<MessageDigest> SHA256_TL = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    });
    private static final ConcurrentHashMap<String, String> WORLD_HASH12_CACHE = new ConcurrentHashMap<>();

    public CdnIdentity {
        clusterId = requireSegment(clusterId, "clusterId").toLowerCase(Locale.ROOT);
        serverId = requireSegment(serverId, "serverId").toLowerCase(Locale.ROOT);
        worldUid = requireSegment(worldUid, "worldUid").toLowerCase(Locale.ROOT);
        if (incarnation < 0) {
            throw new IllegalArgumentException("incarnation must be >= 0, got " + incarnation);
        }
        policyHash = requireSegment(policyHash, "policyHash").toLowerCase(Locale.ROOT);
        if (schemaVersion <= 0) {
            throw new IllegalArgumentException("schemaVersion must be > 0, got " + schemaVersion);
        }
    }

    /** Convenience constructor using {@link #CURRENT_SCHEMA_VERSION} (22). */
    public CdnIdentity(String clusterId, String serverId, String worldUid, long incarnation, String policyHash) {
        this(clusterId, serverId, worldUid, incarnation, policyHash, CURRENT_SCHEMA_VERSION);
    }

    public static String normalizeSegment(String value, String field) {
        return requireSegment(value, field).toLowerCase(Locale.ROOT);
    }

    private static String requireSegment(String value, String field) {
        if (!isSafeSegment(value, 0, value == null ? 0 : value.length(), true)) {
            throw new IllegalArgumentException("Invalid " + field + ": " + value);
        }
        return value;
    }

    static boolean isCanonicalLowerSegment(String s, int start, int end) {
        return isSafeSegment(s, start, end, false);
    }

    private static boolean isSafeSegment(String s, int start, int end, boolean allowUpper) {
        int len = end - start;
        if (s == null || len < 1 || len > MAX_ID_LENGTH) return false;
        if (len == 1 && s.charAt(start) == '.') return false;
        char prev = '\0';
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (allowUpper && c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok || (prev == '.' && c == '.')) {
                return false;
            }
            prev = c;
        }
        return true;
    }

    /** Stable 12-hex-char digest of {@link #worldUid()} embedded in CDN URLs. */
    public String worldHash12() {
        String cached = WORLD_HASH12_CACHE.get(worldUid);
        if (cached != null) {
            return cached;
        }
        String computed = sha256Hex("vss-mctg:world:v1|" + worldUid).substring(0, 12);
        if (WORLD_HASH12_CACHE.size() < MAX_WORLD_HASH_CACHE) {
            WORLD_HASH12_CACHE.putIfAbsent(worldUid, computed);
        }
        return computed;
    }

    /** Canonical folder name for Voxy's {@code .voxy/saves/<dir>} and local sync state. */
    public String localStorageDirectoryName() {
        String digest = sha256Hex(
                "vss-mctg:storage:v2|" + clusterId
                        + "|" + serverId
                        + "|" + worldUid
                        + "|" + incarnation
                        + "|" + policyHash
                        + "|" + schemaVersion
        ).substring(0, 24);
        String prefix = sanitizePrefix(clusterId, 16) + "_" + sanitizePrefix(serverId, 16);
        return "mctg_" + prefix + "_" + digest;
    }

    /**
     * Stable CDN URL namespace prefix (excluding leading/trailing slashes):
     * {@code <cluster>/<server>/<worldHash12>/<incarnation>/<policyHash>/v<schema>}.
     */
    public String cdnNamespace() {
        return clusterId + "/" + serverId + "/" + worldHash12() + "/" + incarnation + "/" + policyHash + "/v" + schemaVersion;
    }

    /** Canonical string authenticated by tunnel handshake HMAC. */
    public String canonicalSigningPayload() {
        return clusterId + "\n" + serverId + "\n" + worldUid + "\n"
                + incarnation + "\n" + policyHash + "\n" + schemaVersion;
    }

    public void writeTo(WireBytes.Writer w) {
        w.writeUtf(clusterId);
        w.writeUtf(serverId);
        w.writeUtf(worldUid);
        w.writeLong(incarnation);
        w.writeUtf(policyHash);
        w.writeVarInt(schemaVersion);
    }

    public static CdnIdentity readFrom(WireBytes.Reader r) {
        String cluster = r.readUtf(MAX_ID_LENGTH);
        String server = r.readUtf(MAX_ID_LENGTH);
        String world = r.readUtf(MAX_ID_LENGTH);
        long inc = r.readLong();
        String policy = r.readUtf(MAX_POLICY_HASH_LENGTH);
        int schema = r.readVarInt();
        try {
            return new CdnIdentity(cluster, server, world, inc, policy, schema);
        } catch (IllegalArgumentException e) {
            throw new WireFormatException("Invalid CdnIdentity: " + e.getMessage());
        }
    }

    /** Derives a policy hash covering Anti-Xray disclosure/masking policy and registry scope. */
    public static String computePolicyHash(String xrayPolicyId,
                                           String maskingDigest,
                                           boolean copycatProjectionEnabled,
                                           String registryContentFingerprint) {
        Objects.requireNonNull(xrayPolicyId, "xrayPolicyId");
        Objects.requireNonNull(maskingDigest, "maskingDigest");
        Objects.requireNonNull(registryContentFingerprint, "registryContentFingerprint");
        return sha256Hex("vss-mctg:policy:v22|"
                + xrayPolicyId + "|"
                + maskingDigest + "|"
                + (copycatProjectionEnabled ? "copycat1" : "copycat0") + "|"
                + registryContentFingerprint).substring(0, 16);
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] data) {
        MessageDigest md = SHA256_TL.get();
        md.reset();
        return HEX.formatHex(md.digest(data));
    }

    private static String sanitizePrefix(String s, int maxLen) {
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.isEmpty() ? "s" : sb.toString();
    }
}
