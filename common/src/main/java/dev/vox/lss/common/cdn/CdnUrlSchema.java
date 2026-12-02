package dev.vox.lss.common.cdn;

import java.util.Objects;
import java.util.Optional;

/**
 * Deterministic, path-traversal-proof plain-HTTP URL builder and zero-regex parser for
 * {@code vss-mctg} v22 content-addressed terrain objects:
 * <ul>
 *   <li>{@code GET /v22/health} — origin/CDN health probe ({@code no-store});</li>
 *   <li>{@code GET /v22/<namespace>/base/<dim>/<rx16>_<rz16>/<xxh3Hex16>.v22r} — 16×16 full-height Base;</li>
 *   <li>{@code GET /v22/<namespace>/delta/<dim>/<rx16>_<rz16>/<cx>_<cz>/<xxh3Hex16>.v22c} — 1×1 full-height Delta.</li>
 * </ul>
 *
 * <p>Filenames are pure 16-char lowercase XXH3-64 hex digests without revision prefixes, enabling
 * immutable caching ({@code public, max-age=31536000, immutable}) and automatic cache hits across
 * block-revert edits while {@code policyHash} in {@code <namespace>} isolates Anti-Xray policies.
 */
public final class CdnUrlSchema {
    public static final String PATH_HEALTH = "/v22/health";

    public static final int BASE_REGION_SHIFT = 4;
    public static final int BASE_REGION_CHUNKS = 1 << BASE_REGION_SHIFT; // 16
    public static final int BASE_REGION_MASK = BASE_REGION_CHUNKS - 1;   // 15
    public static final int COLUMNS_PER_BASE = BASE_REGION_CHUNKS * BASE_REGION_CHUNKS; // 256

    /** Abs chunk coordinate bound well past MC's 30M-block border (~1.875M chunks). */
    public static final int MAX_ABS_CHUNK = 2_000_000;
    /** Max abs 16×16 Base region coordinate. */
    public static final int MAX_ABS_BASE_REGION = (MAX_ABS_CHUNK >> BASE_REGION_SHIFT) + 1;
    /** Max abs 32×32 Anvil (.mca) region coordinate. */
    public static final int MAX_ABS_MCA_REGION = (MAX_ABS_CHUNK >> 5) + 1;

    private static final Optional<ParsedRoute> CACHED_HEALTH = Optional.of(new HealthRoute());

    private CdnUrlSchema() {}

    public sealed interface ParsedRoute permits HealthRoute, BaseRoute, DeltaRoute {}

    public record HealthRoute() implements ParsedRoute {}

    public record BaseRoute(
            String clusterId,
            String serverId,
            String worldHash12,
            long incarnation,
            String policyHash,
            int schemaVersion,
            String dimKey,
            int regionX,
            int regionZ,
            long hash64,
            String hashHex16
    ) implements ParsedRoute {}

    public record DeltaRoute(
            String clusterId,
            String serverId,
            String worldHash12,
            long incarnation,
            String policyHash,
            int schemaVersion,
            String dimKey,
            int regionX,
            int regionZ,
            int chunkX,
            int chunkZ,
            long hash64,
            String hashHex16
    ) implements ParsedRoute {}

    public static int chunkToBaseCoord(int chunkCoord) {
        return chunkCoord >> BASE_REGION_SHIFT;
    }

    public static int localChunkIndex(int chunkX, int chunkZ) {
        return ((chunkZ & BASE_REGION_MASK) << BASE_REGION_SHIFT) | (chunkX & BASE_REGION_MASK);
    }

    public static int chunkXFromBase(int regionX, int localIdx) {
        return (regionX << BASE_REGION_SHIFT) | (localIdx & BASE_REGION_MASK);
    }

    public static int chunkZFromBase(int regionZ, int localIdx) {
        return (regionZ << BASE_REGION_SHIFT) | ((localIdx >>> BASE_REGION_SHIFT) & BASE_REGION_MASK);
    }

    /** Packs two signed 32-bit coordinates {@code (x, z)} into a single 64-bit key. */
    public static long packCoords(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    /** Extracts the signed 32-bit {@code x} coordinate from {@link #packCoords(int, int)}. */
    public static int unpackX(long packed) {
        return (int) (packed >> 32);
    }

    /** Extracts the signed 32-bit {@code z} coordinate from {@link #packCoords(int, int)}. */
    public static int unpackZ(long packed) {
        return (int) packed;
    }

    /**
     * Injective encoding of a Minecraft dimension ResourceLocation (e.g. {@code minecraft:overworld})
     * into a URL-safe segment: {@code _ -> __}, {@code : -> _c}, {@code / -> _s}.
     */
    public static String encodeDimensionKey(String dimensionResourceLocation) {
        Objects.requireNonNull(dimensionResourceLocation, "dimension");
        StringBuilder sb = new StringBuilder(dimensionResourceLocation.length() + 8);
        for (int i = 0; i < dimensionResourceLocation.length(); i++) {
            char c = dimensionResourceLocation.charAt(i);
            if (c == '_') {
                sb.append("__");
            } else if (c == ':') {
                sb.append("_c");
            } else if (c == '/') {
                sb.append("_s");
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-') {
                sb.append(c);
            } else {
                throw new IllegalArgumentException("Unsupported dimension char '" + c + "' in " + dimensionResourceLocation);
            }
        }
        String out = sb.toString();
        if (out.isEmpty() || out.length() > 256 || out.equals(".") || out.equals("..") || out.contains("..")) {
            throw new IllegalArgumentException("Unsupported dimension key: " + dimensionResourceLocation);
        }
        return out;
    }

    public static String normalizeDimSegment(String dimKey) {
        Objects.requireNonNull(dimKey, "dimKey");
        if (dimKey.indexOf(':') >= 0 || dimKey.indexOf('/') >= 0) {
            return encodeDimensionKey(dimKey);
        }
        if (!isSafeEncodedDim(dimKey, 0, dimKey.length())) {
            throw new IllegalArgumentException("Invalid encoded dimension key: " + dimKey);
        }
        return dimKey;
    }

    /**
     * Normalizes either a raw dimension ResourceLocation ({@code minecraft:overworld}) or an
     * already-encoded safe dimension segment ({@code minecraft_coverworld}); returns {@code null}
     * if {@code rawOrEncoded} is null, blank, or syntactically invalid.
     */
    public static String tryNormalizeDimKey(String rawOrEncoded) {
        if (rawOrEncoded == null || rawOrEncoded.isBlank()) {
            return null;
        }
        try {
            return normalizeDimSegment(rawOrEncoded);
        } catch (IllegalArgumentException bad) {
            return null;
        }
    }

    public static String basePath(CdnIdentity id, String dimKey, int regionX, int regionZ, long hash64) {
        if (hash64 == 0L) {
            throw new IllegalArgumentException("hash64 must be non-zero");
        }
        return basePath(id, dimKey, regionX, regionZ, Xxh3Hash64.toHex16(hash64));
    }

    public static String basePath(CdnIdentity id, String dimKey, int regionX, int regionZ, String hashHex16) {
        Objects.requireNonNull(id, "id");
        validateBaseRegion(regionX, regionZ);
        long h = Xxh3Hash64.parseHex16(hashHex16);
        if (h == 0L) {
            throw new IllegalArgumentException("hashHex16 must be non-zero");
        }
        return "/v22/" + id.cdnNamespace() + "/base/" + normalizeDimSegment(dimKey)
                + "/" + regionX + "_" + regionZ + "/" + hashHex16 + ".v22r";
    }

    public static String deltaPath(CdnIdentity id, String dimKey, int chunkX, int chunkZ, long hash64) {
        if (hash64 == 0L) {
            throw new IllegalArgumentException("hash64 must be non-zero");
        }
        return deltaPath(id, dimKey, chunkX, chunkZ, Xxh3Hash64.toHex16(hash64));
    }

    public static String deltaPath(CdnIdentity id, String dimKey, int chunkX, int chunkZ, String hashHex16) {
        Objects.requireNonNull(id, "id");
        validateChunk(chunkX, chunkZ);
        long h = Xxh3Hash64.parseHex16(hashHex16);
        if (h == 0L) {
            throw new IllegalArgumentException("hashHex16 must be non-zero");
        }
        int rx = chunkToBaseCoord(chunkX);
        int rz = chunkToBaseCoord(chunkZ);
        return "/v22/" + id.cdnNamespace() + "/delta/" + normalizeDimSegment(dimKey)
                + "/" + rx + "_" + rz + "/" + chunkX + "_" + chunkZ + "/" + hashHex16 + ".v22c";
    }

    public static String buildFullUrl(String cdnBaseUrl, String path) {
        Objects.requireNonNull(cdnBaseUrl, "cdnBaseUrl");
        Objects.requireNonNull(path, "path");
        String base = cdnBaseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return path.startsWith("/") ? (base + path) : (base + "/" + path);
    }

    /**
     * Zero-regex URI parser. Safely strips any {@code ?query} string (for Huawei Cloud / commercial
     * CDN Type-A/B/C auth tokens and probe parameters) while rejecting fragments ({@code #}),
     * control/whitespace/non-ASCII characters, path traversal ({@code ..}), backslashes,
     * non-canonical segments, zero hashes, and out-of-bounds coordinates.
     */
    public static Optional<ParsedRoute> parse(String rawTarget) {
        if (rawTarget == null || rawTarget.isEmpty() || rawTarget.length() > 4096) {
            return Optional.empty();
        }
        int rawLen = rawTarget.length();
        int qIdx = -1;
        for (int i = 0; i < rawLen; i++) {
            char c = rawTarget.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '#') {
                return Optional.empty();
            }
            if (c == '?' && qIdx < 0) {
                qIdx = i;
            }
        }
        String path = (qIdx >= 0) ? rawTarget.substring(0, qIdx) : rawTarget;
        int len = path.length();
        if (len < 11 || len > 1024) {
            return Optional.empty();
        }
        char prev = '\0';
        for (int i = 0; i < len; i++) {
            char c = path.charAt(i);
            if (c == '\\' || c == '\0' || (prev == '.' && c == '.')) {
                return Optional.empty();
            }
            prev = c;
        }
        if (PATH_HEALTH.equals(path)) {
            return CACHED_HEALTH;
        }
        if (!path.startsWith("/v22/")) {
            return Optional.empty();
        }

        // Segments after "/v22/":
        // [0]=cluster [1]=server [2]=worldHash12 [3]=inc [4]=policy [5]=v<schema> [6]=kind [7]=dim [8]=rx_rz ...
        int s0 = 5;
        int e0 = path.indexOf('/', s0);
        if (e0 <= s0) return Optional.empty();
        int s1 = e0 + 1, e1 = path.indexOf('/', s1);
        if (e1 <= s1) return Optional.empty();
        int s2 = e1 + 1, e2 = path.indexOf('/', s2);
        if (e2 <= s2) return Optional.empty();
        int s3 = e2 + 1, e3 = path.indexOf('/', s3);
        if (e3 <= s3) return Optional.empty();
        int s4 = e3 + 1, e4 = path.indexOf('/', s4);
        if (e4 <= s4) return Optional.empty();
        int s5 = e4 + 1, e5 = path.indexOf('/', s5);
        if (e5 <= s5) return Optional.empty();
        int s6 = e5 + 1, e6 = path.indexOf('/', s6);
        if (e6 <= s6) return Optional.empty();
        int s7 = e6 + 1, e7 = path.indexOf('/', s7);
        if (e7 <= s7) return Optional.empty();
        int s8 = e7 + 1, e8 = path.indexOf('/', s8);
        if (e8 <= s8) return Optional.empty();

        if (!CdnIdentity.isCanonicalLowerSegment(path, s0, e0)
                || !CdnIdentity.isCanonicalLowerSegment(path, s1, e1)
                || !isLowerHex12(path, s2, e2)
                || !CdnIdentity.isCanonicalLowerSegment(path, s4, e4)
                || e5 - s5 < 2 || path.charAt(s5) != 'v'
                || !isSafeEncodedDim(path, s7, e7)) {
            return Optional.empty();
        }

        long inc = parseCanonicalUnsignedLong(path, s3, e3);
        int schema = parseCanonicalPositiveInt(path, s5 + 1, e5);
        if (inc < 0L || schema <= 0) {
            return Optional.empty();
        }

        int rUs = findSingleUnderscore(path, s8, e8);
        if (rUs < 0) return Optional.empty();
        int rx = parseCanonicalSignedInt(path, s8, rUs, MAX_ABS_BASE_REGION);
        int rz = parseCanonicalSignedInt(path, rUs + 1, e8, MAX_ABS_BASE_REGION);
        if (rx == Integer.MIN_VALUE || rz == Integer.MIN_VALUE) {
            return Optional.empty();
        }

        int kindLen = e6 - s6;
        if (kindLen == 4 && path.regionMatches(s6, "base", 0, 4)) {
            int s9 = e8 + 1;
            if (path.indexOf('/', s9) >= 0 || len - s9 != 21 || !path.endsWith(".v22r")) {
                return Optional.empty();
            }
            int hexEnd = len - 5;
            if (!Xxh3Hash64.isHex16Slice(path, s9, hexEnd)) {
                return Optional.empty();
            }
            long hash64 = Xxh3Hash64.parseHex16Unchecked(path, s9);
            if (hash64 == 0L) {
                return Optional.empty();
            }
            return Optional.of(new BaseRoute(
                    path.substring(s0, e0),
                    path.substring(s1, e1),
                    path.substring(s2, e2),
                    inc,
                    path.substring(s4, e4),
                    schema,
                    path.substring(s7, e7),
                    rx, rz,
                    hash64,
                    path.substring(s9, hexEnd)));
        }

        if (kindLen == 5 && path.regionMatches(s6, "delta", 0, 5)) {
            int s9 = e8 + 1, e9 = path.indexOf('/', s9);
            if (e9 <= s9) return Optional.empty();
            int s10 = e9 + 1;
            if (path.indexOf('/', s10) >= 0 || len - s10 != 21 || !path.endsWith(".v22c")) {
                return Optional.empty();
            }
            int cUs = findSingleUnderscore(path, s9, e9);
            if (cUs < 0) return Optional.empty();
            int cx = parseCanonicalSignedInt(path, s9, cUs, MAX_ABS_CHUNK);
            int cz = parseCanonicalSignedInt(path, cUs + 1, e9, MAX_ABS_CHUNK);
            if (cx == Integer.MIN_VALUE || cz == Integer.MIN_VALUE) {
                return Optional.empty();
            }
            if (chunkToBaseCoord(cx) != rx || chunkToBaseCoord(cz) != rz) {
                return Optional.empty();
            }
            int hexEnd = len - 5;
            if (!Xxh3Hash64.isHex16Slice(path, s10, hexEnd)) {
                return Optional.empty();
            }
            long hash64 = Xxh3Hash64.parseHex16Unchecked(path, s10);
            if (hash64 == 0L) {
                return Optional.empty();
            }
            return Optional.of(new DeltaRoute(
                    path.substring(s0, e0),
                    path.substring(s1, e1),
                    path.substring(s2, e2),
                    inc,
                    path.substring(s4, e4),
                    schema,
                    path.substring(s7, e7),
                    rx, rz, cx, cz,
                    hash64,
                    path.substring(s10, hexEnd)));
        }
        return Optional.empty();
    }

    private static long parseCanonicalUnsignedLong(String s, int start, int end) {
        int len = end - start;
        if (len <= 0 || len > 19) return -1L;
        char first = s.charAt(start);
        if (len == 1) {
            return (first >= '0' && first <= '9') ? (first - '0') : -1L;
        }
        if (first < '1' || first > '9') return -1L;
        long acc = first - '0';
        for (int i = start + 1; i < end; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1L;
            int digit = c - '0';
            if (acc > (Long.MAX_VALUE - digit) / 10L) return -1L;
            acc = acc * 10L + digit;
        }
        return acc;
    }

    private static int parseCanonicalPositiveInt(String s, int start, int end) {
        long v = parseCanonicalUnsignedLong(s, start, end);
        return (v <= 0L || v > Integer.MAX_VALUE) ? -1 : (int) v;
    }

    private static int parseCanonicalSignedInt(String s, int start, int end, int maxAbs) {
        int len = end - start;
        if (len <= 0 || len > 11) return Integer.MIN_VALUE;
        char first = s.charAt(start);
        if (len == 1) {
            if (first < '0' || first > '9') return Integer.MIN_VALUE;
            int val = first - '0';
            return val <= maxAbs ? val : Integer.MIN_VALUE;
        }
        boolean neg = (first == '-');
        int idx = neg ? start + 1 : start;
        if (idx >= end) return Integer.MIN_VALUE;
        char lead = s.charAt(idx);
        if (lead < '1' || lead > '9') return Integer.MIN_VALUE;
        long acc = lead - '0';
        for (int i = idx + 1; i < end; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return Integer.MIN_VALUE;
            acc = acc * 10L + (c - '0');
            if (acc > maxAbs) return Integer.MIN_VALUE;
        }
        return neg ? (int) -acc : (int) acc;
    }

    private static int findSingleUnderscore(String s, int start, int end) {
        int us = s.indexOf('_', start);
        if (us <= start || us >= end - 1) return -1;
        int next = s.indexOf('_', us + 1);
        if (next >= 0 && next < end) return -1;
        return us;
    }

    static boolean isSafeEncodedDim(String s, int start, int end) {
        int len = end - start;
        if (len < 1 || len > 256) return false;
        if (len == 1 && s.charAt(start) == '.') return false;
        char prev = '\0';
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!ok || (prev == '.' && c == '.')) return false;
            prev = c;
        }
        return true;
    }

    private static boolean isLowerHex12(String s, int start, int end) {
        if (end - start != 12) return false;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    public static void validateChunk(int cx, int cz) {
        if (cx < -MAX_ABS_CHUNK || cx > MAX_ABS_CHUNK || cz < -MAX_ABS_CHUNK || cz > MAX_ABS_CHUNK) {
            throw new IllegalArgumentException("Chunk out of bounds: " + cx + "," + cz);
        }
    }

    public static void validateBaseRegion(int rx, int rz) {
        if (rx < -MAX_ABS_BASE_REGION || rx > MAX_ABS_BASE_REGION
                || rz < -MAX_ABS_BASE_REGION || rz > MAX_ABS_BASE_REGION) {
            throw new IllegalArgumentException("Base region out of bounds: " + rx + "," + rz);
        }
    }
}
