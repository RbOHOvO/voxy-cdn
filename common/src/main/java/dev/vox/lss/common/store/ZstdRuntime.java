package dev.vox.lss.common.store;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.SimpleYamlMap;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Unified, conflict-free Zstd native runtime with automatic external-library deduplication
 * and operator-selectable provider mode ({@link ProviderMode}).
 *
 * <p>Solves hybrid-server and multi-mod {@code zstd-jni} collisions (e.g. Youer shipping
 * {@code libraries/com/github/luben/zstd-jni/1.5.7-8}, or mods such as {@code zstdnet} / XMMP):
 * <ul>
 *   <li>No production class in {@code common} or platform modules statically links
 *       {@code com.github.luben.zstd.*}, and no {@code META-INF/jarjar/zstd-jni-*.jar} is
 *       exposed to JPMS/FML;</li>
 *   <li>In default {@link ProviderMode#AUTO} mode, probes the host classpath without premature
 *       JNI initialization for a fully compatible {@code com.github.luben.zstd.Zstd}; if detected,
 *       <b>automatically disables</b> the bundled private capsule (never extracting or loading
 *       bundled natives);</li>
 *   <li>When no external {@code zstd-jni} is present (e.g. vanilla NeoForge/Paper/Velocity),
 *       loads the SHA-256-verified opaque capsule ({@code dev/vox/lss/internal/zstd/zstd-jni.jar.bin})
 *       from an owner-private, symlink-verified cache inside an isolated child {@link URLClassLoader}
 *       parented to the platform classloader;</li>
 *   <li>Multi-step callers ({@code YBandCodec}, {@code DhTerrainDecoder}, {@code StoreCodec})
 *       capture an immutable {@link Codec} snapshot via {@link #currentCodecOrNull()} so a single
 *       encode/decode never spans two provider states, while direct operations dispatch through
 *       {@link MutableCallSite}-backed constant {@link MethodHandle} invokers.</li>
 * </ul>
 */
public final class ZstdRuntime {
    public static final String VERSION = "1.5.7-3";
    public static final String PROP_VSS_PROVIDER = "vss.zstd.provider";
    public static final String PROP_LSS_PROVIDER = "lss.zstd.provider";
    public static final String PROP_VSS_CACHE_DIR = "vss.zstd.cacheDir";

    private static final String ROOT = "/dev/vox/lss/internal/zstd/";
    private static final String BRIDGE = "dev.vox.lss.zstd.PrivateZstdBridge";

    public enum ProviderMode {
        /** Auto-detect external {@code zstd-jni}; if present, automatically disable bundled copy. */
        AUTO,
        /** Require external host/mod {@code zstd-jni}; bundled copy is always disabled. */
        EXTERNAL,
        /** Always use the isolated bundled private {@code zstd-jni} capsule. */
        BUNDLED,
        /** Disable Zstd native compression completely (outbound bands fall back to RAW; disables new SQLite LOD stores and inbound Zstd decoding). */
        DISABLED;

        public static ProviderMode parse(String raw, ProviderMode fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            ProviderMode parsed = switch (norm) {
                case "AUTO", "DETECT", "AUTOMATIC" -> AUTO;
                case "EXTERNAL", "SYSTEM", "HOST", "PROVIDED" -> EXTERNAL;
                case "BUNDLED", "PRIVATE", "INTERNAL", "CAPSULE", "EMBEDDED" -> BUNDLED;
                case "DISABLED", "DISABLE", "OFF", "NONE", "FALSE" -> DISABLED;
                default -> null;
            };
            if (parsed != null) {
                return parsed;
            }
            logWarn("ZstdRuntime: unrecognized zstd_provider value '" + raw.trim()
                    + "'; falling back to " + (fallback != null ? fallback : "configured mode") + ".", null);
            return fallback;
        }
    }

    /** Wraps {@code com.github.luben.zstd.ZstdException} across classloader boundaries. */
    public static final class ZstdCodecException extends RuntimeException {
        private final long errorCode;

        public ZstdCodecException(long errorCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
        }

        public long errorCode() {
            return errorCode;
        }
    }

    public record Status(
            ProviderMode configuredMode,
            String activeSource,
            boolean available,
            boolean externalDetected,
            boolean bundledDisabled
    ) {
        public String summary() {
            String base = (activeSource != null && !activeSource.isBlank())
                    ? activeSource
                    : (available ? "active" : "unavailable");
            if (configuredMode == ProviderMode.AUTO && externalDetected && bundledDisabled) {
                return base + " [mode=" + configuredMode + ", bundled=auto-disabled]";
            }
            if (bundledDisabled) {
                return base + " [mode=" + configuredMode + ", bundled=disabled]";
            }
            if (configuredMode == ProviderMode.DISABLED
                    || configuredMode == ProviderMode.EXTERNAL
                    || (configuredMode == ProviderMode.AUTO && externalDetected)) {
                return base + " [mode=" + configuredMode + ", bundled=loaded-inactive]";
            }
            return base + " [mode=" + configuredMode + "]";
        }
    }

    /**
     * Immutable snapshot of an active Zstd backend so multi-step callers ({@code YBandCodec},
     * {@code DhTerrainDecoder}, {@code StoreCodec}) execute an entire encode/decode against one
     * consistent provider even if {@link #configure(ProviderMode)} flips concurrently.
     */
    public interface Codec {
        byte[] compress(byte[] src, int level);
        byte[] decompress(byte[] src, int originalSize);
        long decompressByteArray(byte[] dst, int dstOffset, int dstSize, byte[] src, int srcOffset, int srcSize);
        long getFrameContentSize(byte[] src);
        long getFrameContentSize(byte[] src, int offset, int length);
        boolean isError(long code);
        String sourceDescription();
    }

    interface Backend extends Codec {
        MethodHandle compressHandle();
        MethodHandle decompressHandle();
        MethodHandle decompressSliceHandle();
        MethodHandle frameSizeHandle();
        MethodHandle frameSizeSliceHandle();
        MethodHandle isErrorHandle();
    }

    private record Resolution(ProviderMode mode, Backend backend, Status status) {}

    static final class CorruptCacheException extends IOException {
        CorruptCacheException(String message) {
            super(message);
        }

        CorruptCacheException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final MethodType MT_COMPRESS =
            MethodType.methodType(byte[].class, byte[].class, int.class);
    private static final MethodType MT_DECOMPRESS =
            MethodType.methodType(byte[].class, byte[].class, int.class);
    private static final MethodType MT_DECOMPRESS_SLICE =
            MethodType.methodType(long.class, byte[].class, int.class, int.class,
                    byte[].class, int.class, int.class);
    private static final MethodType MT_FRAME_SIZE =
            MethodType.methodType(long.class, byte[].class);
    private static final MethodType MT_FRAME_SIZE_SLICE =
            MethodType.methodType(long.class, byte[].class, int.class, int.class);
    private static final MethodType MT_IS_ERROR =
            MethodType.methodType(boolean.class, long.class);

    private static final MethodHandle MH_TO_CODEC_EX;
    private static final MethodHandle SLOW_COMPRESS;
    private static final MethodHandle SLOW_DECOMPRESS;
    private static final MethodHandle SLOW_DECOMPRESS_SLICE;
    private static final MethodHandle SLOW_FRAME_SIZE;
    private static final MethodHandle SLOW_FRAME_SIZE_SLICE;
    private static final MethodHandle SLOW_IS_ERROR;

    private static final MutableCallSite CS_COMPRESS;
    private static final MutableCallSite CS_DECOMPRESS;
    private static final MutableCallSite CS_DECOMPRESS_SLICE;
    private static final MutableCallSite CS_FRAME_SIZE;
    private static final MutableCallSite CS_FRAME_SIZE_SLICE;
    private static final MutableCallSite CS_IS_ERROR;
    private static final MutableCallSite[] ALL_CALL_SITES;

    private static final MethodHandle MH_COMPRESS;
    private static final MethodHandle MH_DECOMPRESS;
    private static final MethodHandle MH_DECOMPRESS_SLICE;
    private static final MethodHandle MH_FRAME_SIZE;
    private static final MethodHandle MH_FRAME_SIZE_SLICE;
    private static final MethodHandle MH_IS_ERROR;

    static {
        try {
            var self = MethodHandles.lookup();
            MH_TO_CODEC_EX = self.findStatic(ZstdRuntime.class, "toZstdCodecException",
                    MethodType.methodType(ZstdCodecException.class, MethodHandle.class, Throwable.class));
            SLOW_COMPRESS = self.findStatic(ZstdRuntime.class, "slowCompress", MT_COMPRESS);
            SLOW_DECOMPRESS = self.findStatic(ZstdRuntime.class, "slowDecompress", MT_DECOMPRESS);
            SLOW_DECOMPRESS_SLICE = self.findStatic(ZstdRuntime.class, "slowDecompressByteArray", MT_DECOMPRESS_SLICE);
            SLOW_FRAME_SIZE = self.findStatic(ZstdRuntime.class, "slowGetFrameContentSize", MT_FRAME_SIZE);
            SLOW_FRAME_SIZE_SLICE = self.findStatic(ZstdRuntime.class, "slowGetFrameContentSizeSlice", MT_FRAME_SIZE_SLICE);
            SLOW_IS_ERROR = self.findStatic(ZstdRuntime.class, "slowIsError", MT_IS_ERROR);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
        CS_COMPRESS = new MutableCallSite(SLOW_COMPRESS);
        CS_DECOMPRESS = new MutableCallSite(SLOW_DECOMPRESS);
        CS_DECOMPRESS_SLICE = new MutableCallSite(SLOW_DECOMPRESS_SLICE);
        CS_FRAME_SIZE = new MutableCallSite(SLOW_FRAME_SIZE);
        CS_FRAME_SIZE_SLICE = new MutableCallSite(SLOW_FRAME_SIZE_SLICE);
        CS_IS_ERROR = new MutableCallSite(SLOW_IS_ERROR);
        ALL_CALL_SITES = new MutableCallSite[]{
                CS_COMPRESS, CS_DECOMPRESS, CS_DECOMPRESS_SLICE,
                CS_FRAME_SIZE, CS_FRAME_SIZE_SLICE, CS_IS_ERROR
        };
        MH_COMPRESS = CS_COMPRESS.dynamicInvoker();
        MH_DECOMPRESS = CS_DECOMPRESS.dynamicInvoker();
        MH_DECOMPRESS_SLICE = CS_DECOMPRESS_SLICE.dynamicInvoker();
        MH_FRAME_SIZE = CS_FRAME_SIZE.dynamicInvoker();
        MH_FRAME_SIZE_SLICE = CS_FRAME_SIZE_SLICE.dynamicInvoker();
        MH_IS_ERROR = CS_IS_ERROR.dynamicInvoker();
    }

    private static final Object LOCK = new Object();
    private static volatile ProviderMode systemPropertyOverride = readSystemPropertyOverride();
    private static volatile ProviderMode configuredMode = ProviderMode.AUTO;
    private static volatile Resolution resolved;
    private static Backend cachedExternal;
    private static boolean externalProbed;
    private static Backend cachedBundled;
    private static boolean bundledProbed;
    private static volatile UserPrincipal cachedProcessOwner;

    private ZstdRuntime() {}

    private static ProviderMode readSystemPropertyOverride() {
        String sys = System.getProperty(PROP_VSS_PROVIDER);
        if (sys == null || sys.isBlank()) sys = System.getProperty(PROP_LSS_PROVIDER);
        if (sys != null && !sys.isBlank()) {
            return ProviderMode.parse(sys, null);
        }
        return null;
    }

    /** Configures the desired provider mode (unless overridden by {@code -Dvss.zstd.provider}). */
    public static void configure(ProviderMode mode) {
        if (mode == null) return;
        synchronized (LOCK) {
            if (cachedExternal == null) {
                externalProbed = false;
            }
            configuredMode = mode;
            ProviderMode eff = effectiveMode();
            if (resolved != null && (resolved.mode() != eff
                    || (cachedExternal == null && resolved.backend() == null
                            && (eff == ProviderMode.EXTERNAL || eff == ProviderMode.AUTO)))) {
                resolved = null;
                retargetCallSites(null);
            }
        }
    }

    /**
     * Early-boot / reload helper: reads {@code zstd_provider} from a YAML config file if it already
     * exists, resetting to {@link ProviderMode#AUTO} when the key is absent or blank.
     */
    public static void configureFromYamlFileIfPresent(Path yamlFile) {
        if (yamlFile == null || !Files.isRegularFile(yamlFile)) return;
        try {
            String raw = Files.readString(yamlFile, StandardCharsets.UTF_8);
            Map<Object, Object> m = SimpleYamlMap.parse(raw);
            String val = SimpleYamlMap.str(m, "zstd_provider", "");
            configure(ProviderMode.parse(val, ProviderMode.AUTO));
        } catch (IOException | RuntimeException ignored) {
            // Best-effort early bootstrap; full config load logs any real syntax problem.
        }
    }

    /** Effective provider mode, honoring JVM system property override over YAML config. */
    public static ProviderMode effectiveMode() {
        ProviderMode override = systemPropertyOverride;
        return override != null ? override : configuredMode;
    }

    /** Resolves and returns the current runtime status. */
    public static Status status() {
        return resolve().status();
    }

    /** True when a working Zstd native backend (external or bundled) is active. */
    public static boolean available() {
        return resolve().backend() != null;
    }

    /**
     * Returns an immutable {@link Codec} snapshot of the currently active Zstd provider, or
     * {@code null} when Zstd is disabled or unavailable.
     */
    public static Codec currentCodecOrNull() {
        return resolve().backend();
    }

    public static byte[] compress(byte[] src, int level) {
        try {
            return (byte[]) MH_COMPRESS.invokeExact(src, level);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Zstd invocation failed", t);
        }
    }

    public static byte[] decompress(byte[] src, int originalSize) {
        try {
            return (byte[]) MH_DECOMPRESS.invokeExact(src, originalSize);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Zstd invocation failed", t);
        }
    }

    public static long decompressByteArray(byte[] dst, int dstOffset, int dstSize,
                                           byte[] src, int srcOffset, int srcSize) {
        try {
            return (long) MH_DECOMPRESS_SLICE.invokeExact(dst, dstOffset, dstSize, src, srcOffset, srcSize);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Zstd invocation failed", t);
        }
    }

    public static long getFrameContentSize(byte[] src) {
        try {
            return (long) MH_FRAME_SIZE.invokeExact(src);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Zstd invocation failed", t);
        }
    }

    public static long getFrameContentSize(byte[] src, int offset, int length) {
        try {
            return (long) MH_FRAME_SIZE_SLICE.invokeExact(src, offset, length);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Zstd invocation failed", t);
        }
    }

    public static boolean isError(long code) {
        try {
            return (boolean) MH_IS_ERROR.invokeExact(code);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Zstd invocation failed", t);
        }
    }

    /** Test-only reset of active resolution and cached system properties (retains singleton private loader if loaded). */
    static void resetResolutionForTest() {
        synchronized (LOCK) {
            systemPropertyOverride = readSystemPropertyOverride();
            configuredMode = ProviderMode.AUTO;
            resolved = null;
            if (cachedBundled == null) {
                bundledProbed = false;
            }
            if (cachedExternal == null) {
                externalProbed = false;
            }
            retargetCallSites(null);
        }
    }

    private static byte[] slowCompress(byte[] src, int level) {
        return requireBackend().compress(src, level);
    }

    private static byte[] slowDecompress(byte[] src, int originalSize) {
        return requireBackend().decompress(src, originalSize);
    }

    private static long slowDecompressByteArray(byte[] dst, int dstOffset, int dstSize,
                                                byte[] src, int srcOffset, int srcSize) {
        return requireBackend().decompressByteArray(dst, dstOffset, dstSize, src, srcOffset, srcSize);
    }

    private static long slowGetFrameContentSize(byte[] src) {
        return requireBackend().getFrameContentSize(src);
    }

    private static long slowGetFrameContentSizeSlice(byte[] src, int offset, int length) {
        return requireBackend().getFrameContentSize(src, offset, length);
    }

    private static boolean slowIsError(long code) {
        return requireBackend().isError(code);
    }

    private static void retargetCallSites(Backend backend) {
        if (backend == null) {
            CS_COMPRESS.setTarget(SLOW_COMPRESS);
            CS_DECOMPRESS.setTarget(SLOW_DECOMPRESS);
            CS_DECOMPRESS_SLICE.setTarget(SLOW_DECOMPRESS_SLICE);
            CS_FRAME_SIZE.setTarget(SLOW_FRAME_SIZE);
            CS_FRAME_SIZE_SLICE.setTarget(SLOW_FRAME_SIZE_SLICE);
            CS_IS_ERROR.setTarget(SLOW_IS_ERROR);
        } else {
            CS_COMPRESS.setTarget(backend.compressHandle());
            CS_DECOMPRESS.setTarget(backend.decompressHandle());
            CS_DECOMPRESS_SLICE.setTarget(backend.decompressSliceHandle());
            CS_FRAME_SIZE.setTarget(backend.frameSizeHandle());
            CS_FRAME_SIZE_SLICE.setTarget(backend.frameSizeSliceHandle());
            CS_IS_ERROR.setTarget(backend.isErrorHandle());
        }
        MutableCallSite.syncAll(ALL_CALL_SITES);
    }

    private static Backend requireBackend() {
        Resolution r = resolve();
        Backend b = r.backend();
        if (b == null) {
            throw new IllegalStateException("Zstd native runtime unavailable (" + r.status().summary() + ")");
        }
        return b;
    }

    private static Resolution resolve() {
        Resolution cur = resolved;
        if (cur != null) {
            return cur;
        }
        synchronized (LOCK) {
            cur = resolved;
            if (cur != null) {
                return cur;
            }
            Resolution next = buildResolution(effectiveMode());
            retargetCallSites(next.backend());
            resolved = next;
            return next;
        }
    }

    private static Resolution buildResolution(ProviderMode mode) {
        return switch (mode) {
            case DISABLED -> {
                boolean bundledDisabled = cachedBundled == null;
                logInfo(bundledDisabled
                        ? "ZstdRuntime: Zstd disabled by configuration (zstd_provider=DISABLED); bundled zstd-jni disabled."
                        : "ZstdRuntime: Zstd disabled by configuration (zstd_provider=DISABLED; previously loaded bundled capsule is now inactive).");
                yield new Resolution(mode, null, new Status(mode, "disabled", false, false, bundledDisabled));
            }
            case EXTERNAL -> {
                boolean bundledDisabled = cachedBundled == null;
                Backend ext = probeExternal();
                if (ext != null) {
                    logInfo("ZstdRuntime: using " + ext.sourceDescription()
                            + (bundledDisabled
                            ? " (zstd_provider=EXTERNAL; bundled zstd-jni disabled)."
                            : " (zstd_provider=EXTERNAL; previously loaded bundled capsule is inactive)."));
                    yield new Resolution(mode, ext, new Status(mode, ext.sourceDescription(), true, true, bundledDisabled));
                }
                logWarn("ZstdRuntime: zstd_provider=EXTERNAL requested, but no working external com.github.luben.zstd "
                        + "was found" + (bundledDisabled
                        ? "; bundled zstd-jni remains disabled."
                        : "; previously loaded bundled capsule remains inactive."), null);
                yield new Resolution(mode, null, new Status(mode, "external-missing", false, false, bundledDisabled));
            }
            case BUNDLED -> {
                Backend bun = loadBundled();
                if (bun != null) {
                    logInfo("ZstdRuntime: activated " + bun.sourceDescription() + " (zstd_provider=BUNDLED).");
                    yield new Resolution(mode, bun, new Status(mode, bun.sourceDescription(), true, false, false));
                }
                logWarn("ZstdRuntime: zstd_provider=BUNDLED requested, but bundled private capsule failed to load.", null);
                yield new Resolution(mode, null, new Status(mode, "bundled-failed", false, false, false));
            }
            case AUTO -> {
                Backend ext = probeExternal();
                if (ext != null) {
                    boolean bundledDisabled = cachedBundled == null;
                    logInfo("ZstdRuntime: detected " + ext.sourceDescription()
                            + (bundledDisabled
                            ? "; automatically disabling bundled zstd-jni capsule."
                            : "; previously loaded bundled capsule is inactive."));
                    yield new Resolution(mode, ext, new Status(mode, ext.sourceDescription(), true, true, bundledDisabled));
                }
                Backend bun = loadBundled();
                if (bun != null) {
                    logInfo("ZstdRuntime: no external com.github.luben.zstd detected; activated "
                            + bun.sourceDescription() + ".");
                    yield new Resolution(mode, bun, new Status(mode, bun.sourceDescription(), true, false, false));
                }
                logWarn("ZstdRuntime: neither external nor bundled zstd-jni could be loaded on this platform.", null);
                yield new Resolution(mode, null, new Status(mode, "unavailable", false, false, false));
            }
        };
    }

    private static Backend probeExternal() {
        if (externalProbed) return cachedExternal;
        externalProbed = true;
        try {
            ClassLoader hostLoader = ZstdRuntime.class.getClassLoader();
            // Load WITHOUT initializing (<clinit> stays dormant) until all required static methods
            // and ZstdException.getErrorCode() are verified on the candidate library.
            Class<?> zstdClass = Class.forName("com.github.luben.zstd.Zstd", false, hostLoader);
            if (zstdClass.getClassLoader() instanceof PrivateLoader) {
                return null;
            }
            ExternalBackend candidate = new ExternalBackend(zstdClass);
            verifyRoundTrip(candidate);
            cachedExternal = candidate;
            return candidate;
        } catch (ClassNotFoundException absent) {
            return null;
        } catch (Throwable failed) {
            logWarn("ZstdRuntime: detected external com.github.luben.zstd but compatibility/probe failed ("
                    + failed + "); falling back if allowed.", null);
            return null;
        }
    }

    private static Backend loadBundled() {
        if (bundledProbed) return cachedBundled;
        bundledProbed = true;
        try {
            BundledBackend candidate = new BundledBackend();
            verifyRoundTrip(candidate);
            cachedBundled = candidate;
            return candidate;
        } catch (Throwable failed) {
            logWarn("ZstdRuntime: bundled private zstd-jni capsule failed to load: " + failed, failed);
            return null;
        }
    }

    private static void verifyRoundTrip(Backend backend) {
        byte[] probe = new byte[128];
        for (int i = 0; i < probe.length; i++) {
            probe[i] = (byte) ((i * 7 + 3) % 13);
        }
        byte[] compressed = backend.compress(probe, 1);
        long declared = backend.getFrameContentSize(compressed);
        if (declared != probe.length) {
            throw new IllegalStateException("Zstd probe declared size mismatch: " + declared);
        }
        byte[] back = backend.decompress(compressed, probe.length);
        if (!Arrays.equals(probe, back)) {
            throw new IllegalStateException("Zstd probe round-trip content mismatch");
        }

        // Verify offset-slice frame size inspection and offset-slice decompression without bounds clobber.
        int srcPadPrefix = 5;
        int srcPadSuffix = 7;
        byte[] paddedSrc = new byte[srcPadPrefix + compressed.length + srcPadSuffix];
        Arrays.fill(paddedSrc, (byte) 0x5A);
        System.arraycopy(compressed, 0, paddedSrc, srcPadPrefix, compressed.length);
        long sliceDeclared = backend.getFrameContentSize(paddedSrc, srcPadPrefix, compressed.length);
        if (sliceDeclared != probe.length) {
            throw new IllegalStateException("Zstd probe slice declared size mismatch: " + sliceDeclared);
        }

        int dstOffset = 3;
        byte[] paddedDst = new byte[dstOffset + probe.length + 4];
        Arrays.fill(paddedDst, (byte) 0x3C);
        long written = backend.decompressByteArray(
                paddedDst, dstOffset, probe.length, paddedSrc, srcPadPrefix, compressed.length);
        if (written != probe.length || backend.isError(written)) {
            throw new IllegalStateException("Zstd probe slice decompress failed: " + written);
        }
        if (paddedDst[0] != 0x3C || paddedDst[dstOffset - 1] != 0x3C
                || paddedDst[dstOffset + probe.length] != 0x3C) {
            throw new IllegalStateException("Zstd probe slice decompress clobbered bounds");
        }
        if (!Arrays.equals(probe, 0, probe.length, paddedDst, dstOffset, dstOffset + probe.length)) {
            throw new IllegalStateException("Zstd probe slice round-trip content mismatch");
        }

        // Verify corrupt-frame ZstdCodecException error-code translation (required by SqliteLodStore)
        // and negative error code recognition via isError.
        byte[] corrupt = new byte[]{0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
        boolean translated = false;
        try {
            backend.decompress(corrupt, 64);
        } catch (ZstdCodecException zce) {
            if (zce.errorCode() <= 0) {
                throw new IllegalStateException("Zstd probe corrupt frame missing positive errorCode: " + zce.errorCode());
            }
            translated = true;
        }
        if (!translated) {
            throw new IllegalStateException("Zstd probe corrupt frame did not translate to ZstdCodecException");
        }
        if (backend.isError(0L) || !backend.isError(-20L)) {
            throw new IllegalStateException("Zstd probe isError contract mismatch");
        }
    }

    @SuppressWarnings("unchecked")
    private static MethodHandle wrapWithExceptionTranslation(
            MethodHandle target,
            Class<?> zstdExceptionClass,
            MethodHandle errorCodeMh) {
        if (zstdExceptionClass == null || !Throwable.class.isAssignableFrom(zstdExceptionClass)) {
            return target;
        }
        Class<? extends Throwable> exType = (Class<? extends Throwable>) zstdExceptionClass;
        MethodHandle converter = MethodHandles.insertArguments(MH_TO_CODEC_EX, 0, errorCodeMh)
                .asType(MethodType.methodType(ZstdCodecException.class, exType));
        MethodHandle thrower = MethodHandles.throwException(target.type().returnType(), ZstdCodecException.class);
        MethodHandle handler = MethodHandles.filterReturnValue(converter, thrower);
        return MethodHandles.catchException(target, exType, handler);
    }

    private static ZstdCodecException toZstdCodecException(MethodHandle errorCodeMh, Throwable t) {
        long code = -1L;
        if (errorCodeMh != null) {
            try {
                code = (long) errorCodeMh.invoke(t);
            } catch (Throwable ignored) {}
        }
        return new ZstdCodecException(code, t.getMessage(), t);
    }

    private static RuntimeException rethrowInvocationFailure(Throwable t, String label) {
        if (t instanceof Error e) throw e;
        if (t instanceof RuntimeException re) return re;
        return new IllegalStateException(label, t);
    }

    private static final class ExternalBackend implements Backend {
        private final MethodHandle compressMh;
        private final MethodHandle decompressMh;
        private final MethodHandle decompressSliceMh;
        private final MethodHandle frameSizeMh;
        private final MethodHandle frameSizeSliceMh;
        private final MethodHandle isErrorMh;
        private final String description;

        ExternalBackend(Class<?> zstdClass) throws ReflectiveOperationException {
            var lookup = MethodHandles.publicLookup();
            ClassLoader zstdLoader = zstdClass.getClassLoader();
            Class<?> exCls = Class.forName("com.github.luben.zstd.ZstdException", false, zstdLoader);
            if (!Throwable.class.isAssignableFrom(exCls)) {
                throw new NoSuchMethodException("com.github.luben.zstd.ZstdException is not a Throwable");
            }
            MethodHandle errCode = lookup.findVirtual(exCls, "getErrorCode", MethodType.methodType(long.class));

            MethodHandle rawCompress = lookup.findStatic(zstdClass, "compress", MT_COMPRESS);
            MethodHandle rawDecompress = lookup.findStatic(zstdClass, "decompress", MT_DECOMPRESS);
            MethodHandle rawDecompressSlice = lookup.findStatic(zstdClass, "decompressByteArray", MT_DECOMPRESS_SLICE);
            MethodHandle rawFrameSize = lookup.findStatic(zstdClass, "getFrameContentSize", MT_FRAME_SIZE);
            MethodHandle rawFrameSizeSlice = lookup.findStatic(zstdClass, "getFrameContentSize", MT_FRAME_SIZE_SLICE);
            MethodHandle rawIsError = lookup.findStatic(zstdClass, "isError", MT_IS_ERROR);

            this.compressMh = wrapWithExceptionTranslation(rawCompress, exCls, errCode);
            this.decompressMh = wrapWithExceptionTranslation(rawDecompress, exCls, errCode);
            this.decompressSliceMh = wrapWithExceptionTranslation(rawDecompressSlice, exCls, errCode);
            this.frameSizeMh = wrapWithExceptionTranslation(rawFrameSize, exCls, errCode);
            this.frameSizeSliceMh = wrapWithExceptionTranslation(rawFrameSizeSlice, exCls, errCode);
            this.isErrorMh = wrapWithExceptionTranslation(rawIsError, exCls, errCode);
            this.description = describeExternal(zstdClass);
        }

        private static String describeExternal(Class<?> zstdClass) {
            String origin = null;
            try {
                CodeSource cs = zstdClass.getProtectionDomain().getCodeSource();
                if (cs != null && cs.getLocation() != null) {
                    String path = cs.getLocation().getPath();
                    int slash = path.lastIndexOf('/');
                    origin = (slash >= 0 && slash + 1 < path.length()) ? path.substring(slash + 1) : path;
                }
            } catch (Throwable ignored) {}
            String ver = null;
            Package pkg = zstdClass.getPackage();
            if (pkg != null) ver = pkg.getImplementationVersion();
            if (origin != null && !origin.isBlank()) {
                return (ver != null && !ver.isBlank() && !origin.contains(ver))
                        ? "external(" + origin + "/" + ver + ")"
                        : "external(" + origin + ")";
            }
            return (ver != null && !ver.isBlank()) ? "external(" + ver + ")" : "external";
        }

        @Override public byte[] compress(byte[] src, int level) {
            try { return (byte[]) compressMh.invokeExact(src, level); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Zstd invocation failed"); }
        }

        @Override public byte[] decompress(byte[] src, int originalSize) {
            try { return (byte[]) decompressMh.invokeExact(src, originalSize); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Zstd invocation failed"); }
        }

        @Override public long decompressByteArray(byte[] dst, int dstOffset, int dstSize,
                                                  byte[] src, int srcOffset, int srcSize) {
            try { return (long) decompressSliceMh.invokeExact(dst, dstOffset, dstSize, src, srcOffset, srcSize); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Zstd invocation failed"); }
        }

        @Override public long getFrameContentSize(byte[] src) {
            try { return (long) frameSizeMh.invokeExact(src); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Zstd invocation failed"); }
        }

        @Override public long getFrameContentSize(byte[] src, int offset, int length) {
            try { return (long) frameSizeSliceMh.invokeExact(src, offset, length); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Zstd invocation failed"); }
        }

        @Override public boolean isError(long code) {
            try { return (boolean) isErrorMh.invokeExact(code); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Zstd invocation failed"); }
        }

        @Override public String sourceDescription() { return description; }
        @Override public MethodHandle compressHandle() { return compressMh; }
        @Override public MethodHandle decompressHandle() { return decompressMh; }
        @Override public MethodHandle decompressSliceHandle() { return decompressSliceMh; }
        @Override public MethodHandle frameSizeHandle() { return frameSizeMh; }
        @Override public MethodHandle frameSizeSliceHandle() { return frameSizeSliceMh; }
        @Override public MethodHandle isErrorHandle() { return isErrorMh; }
    }

    private static final class BundledBackend implements Backend {
        @SuppressWarnings("unused") // Retained for the lifetime of the JVM to keep native code loaded safely.
        private final PrivateLoader loader;
        private final MethodHandle compressMh;
        private final MethodHandle decompressMh;
        private final MethodHandle decompressSliceMh;
        private final MethodHandle frameSizeMh;
        private final MethodHandle frameSizeSliceMh;
        private final MethodHandle isErrorMh;
        private final String description;

        BundledBackend() throws Exception {
            Properties descriptor = new Properties();
            try (var in = ZstdRuntime.class.getResourceAsStream(ROOT + "zstd-runtime.properties")) {
                if (in == null) throw new IOException("missing private Zstd descriptor");
                descriptor.load(in);
            }
            byte[] capsule = resource("zstd-jni.jar.bin");
            byte[] bridge = resource("bridge.class.bin");
            if (!VERSION.equals(descriptor.getProperty("version"))
                    || !Long.toString(capsule.length).equals(descriptor.getProperty("size"))
                    || !hash(capsule).equals(descriptor.getProperty("sha256"))
                    || !hash(bridge).equals(descriptor.getProperty("bridgeSha256"))) {
                throw new IOException("private Zstd resource identity mismatch");
            }

            List<CacheCandidate> candidateDirs = resolveCacheCandidates();
            LoadedBundled loaded = null;
            Throwable lastFailure = null;
            for (int i = 0; i < candidateDirs.size(); i++) {
                CacheCandidate candidate = candidateDirs.get(i);
                try {
                    loaded = loadFromCacheDir(candidate, capsule, bridge);
                    break;
                } catch (Throwable failure) {
                    lastFailure = failure;
                    if (isCorruptOrUntrustedCacheFailure(failure) || i + 1 >= candidateDirs.size()) {
                        break;
                    }
                    logWarn("ZstdRuntime: bundled cache directory " + candidate.dir() + " unusable ("
                            + failure + "); falling back to " + candidateDirs.get(i + 1).dir() + ".", null);
                }
            }
            if (loaded == null) {
                if (lastFailure instanceof Exception e) throw e;
                if (lastFailure instanceof Error e) throw e;
                throw new IllegalStateException(lastFailure);
            }
            this.loader = loaded.loader();
            this.compressMh = loaded.compressMh();
            this.decompressMh = loaded.decompressMh();
            this.decompressSliceMh = loaded.decompressSliceMh();
            this.frameSizeMh = loaded.frameSizeMh();
            this.frameSizeSliceMh = loaded.frameSizeSliceMh();
            this.isErrorMh = loaded.isErrorMh();
            this.description = loaded.description();
        }

        private record CacheCandidate(Path dir, boolean managedDotLssParent) {}

        private record LoadedBundled(
                PrivateLoader loader,
                MethodHandle compressMh,
                MethodHandle decompressMh,
                MethodHandle decompressSliceMh,
                MethodHandle frameSizeMh,
                MethodHandle frameSizeSliceMh,
                MethodHandle isErrorMh,
                String description
        ) {}

        private static LoadedBundled loadFromCacheDir(
                CacheCandidate cacheCandidate, byte[] capsule, byte[] bridge) throws Exception {
            Path realCache;
            if (cacheCandidate.managedDotLssParent()) {
                Path dotLss = cacheCandidate.dir().getParent();
                Path realDotLss = ensureTrustedDotLssParent(dotLss);
                realCache = ensureTrustedSingleDirectory(realDotLss.resolve(cacheCandidate.dir().getFileName()));
            } else {
                realCache = ensureTrustedDirectory(cacheCandidate.dir());
            }
            Path realNatives = ensureTrustedSingleDirectory(realCache.resolve("natives"));
            Path jar = extract(realCache, capsule);

            PrivateLoader candidate = new PrivateLoader(jar.toUri().toURL());
            try {
                Class<?> bridgeClass = candidate.defineBridge(bridge);
                var lookup = MethodHandles.publicLookup();
                MethodHandle initMh = lookup.findStatic(bridgeClass, "initialize",
                        MethodType.methodType(String.class, File.class));
                String loadedVersion = (String) initMh.invokeExact(realNatives.toFile());
                Class<?> zstdClass = Class.forName("com.github.luben.zstd.Zstd", false, candidate);
                if (zstdClass.getClassLoader() != candidate || zstdClass.getModule().isNamed()) {
                    throw new IOException("Zstd escaped its private unnamed module");
                }

                Class<?> zstdExCls = Class.forName("com.github.luben.zstd.ZstdException", false, candidate);
                MethodHandle errCodeMh;
                try {
                    errCodeMh = lookup.findVirtual(zstdExCls, "getErrorCode", MethodType.methodType(long.class));
                } catch (Throwable ignored) {
                    errCodeMh = lookup.findStatic(bridgeClass, "extractErrorCode",
                            MethodType.methodType(long.class, Throwable.class));
                }

                MethodHandle compressMh = wrapWithExceptionTranslation(
                        lookup.findStatic(bridgeClass, "compress", MT_COMPRESS), zstdExCls, errCodeMh);
                MethodHandle decompressMh = wrapWithExceptionTranslation(
                        lookup.findStatic(bridgeClass, "decompress", MT_DECOMPRESS), zstdExCls, errCodeMh);
                MethodHandle decompressSliceMh = wrapWithExceptionTranslation(
                        lookup.findStatic(bridgeClass, "decompressByteArray", MT_DECOMPRESS_SLICE), zstdExCls, errCodeMh);
                MethodHandle frameSizeMh = wrapWithExceptionTranslation(
                        lookup.findStatic(bridgeClass, "getFrameContentSize", MT_FRAME_SIZE), zstdExCls, errCodeMh);
                MethodHandle frameSizeSliceMh = wrapWithExceptionTranslation(
                        lookup.findStatic(bridgeClass, "getFrameContentSizeSlice", MT_FRAME_SIZE_SLICE), zstdExCls, errCodeMh);
                MethodHandle isErrorMh = wrapWithExceptionTranslation(
                        lookup.findStatic(bridgeClass, "isError", MT_IS_ERROR), zstdExCls, errCodeMh);
                String desc = "bundled(private/" + (loadedVersion == null ? VERSION : loadedVersion) + ")";
                return new LoadedBundled(candidate, compressMh, decompressMh, decompressSliceMh,
                        frameSizeMh, frameSizeSliceMh, isErrorMh, desc);
            } catch (Throwable failure) {
                try { candidate.close(); } catch (IOException close) { failure.addSuppressed(close); }
                if (failure instanceof Exception e) throw e;
                if (failure instanceof Error e) throw e;
                throw new IllegalStateException(failure);
            }
        }

        private static List<CacheCandidate> resolveCacheCandidates() {
            String override = System.getProperty(PROP_VSS_CACHE_DIR);
            if (override != null && !override.isBlank()) {
                return List.of(new CacheCandidate(Path.of(override.trim()).toAbsolutePath().normalize(), false));
            }
            Path primary = Path.of(".lss", "zstd-runtime").toAbsolutePath().normalize();
            Path fallback = defaultTmpCacheDir();
            if (fallback != null && !fallback.equals(primary)) {
                return List.of(
                        new CacheCandidate(primary, true),
                        new CacheCandidate(fallback, false));
            }
            return List.of(new CacheCandidate(primary, true));
        }

        private static boolean isCorruptOrUntrustedCacheFailure(Throwable t) {
            for (Throwable cur = t; cur != null; cur = cur.getCause()) {
                if (cur instanceof CorruptCacheException) {
                    return true;
                }
                if (cur instanceof IOException && cur.getMessage() != null
                        && (cur.getMessage().startsWith("corrupt private Zstd")
                                || cur.getMessage().startsWith("untrusted private Zstd"))) {
                    return true;
                }
            }
            return false;
        }

        @Override public byte[] compress(byte[] src, int level) {
            try { return (byte[]) compressMh.invokeExact(src, level); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Bundled Zstd invocation failed"); }
        }

        @Override public byte[] decompress(byte[] src, int originalSize) {
            try { return (byte[]) decompressMh.invokeExact(src, originalSize); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Bundled Zstd invocation failed"); }
        }

        @Override public long decompressByteArray(byte[] dst, int dstOffset, int dstSize,
                                                  byte[] src, int srcOffset, int srcSize) {
            try { return (long) decompressSliceMh.invokeExact(dst, dstOffset, dstSize, src, srcOffset, srcSize); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Bundled Zstd invocation failed"); }
        }

        @Override public long getFrameContentSize(byte[] src) {
            try { return (long) frameSizeMh.invokeExact(src); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Bundled Zstd invocation failed"); }
        }

        @Override public long getFrameContentSize(byte[] src, int offset, int length) {
            try { return (long) frameSizeSliceMh.invokeExact(src, offset, length); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Bundled Zstd invocation failed"); }
        }

        @Override public boolean isError(long code) {
            try { return (boolean) isErrorMh.invokeExact(code); }
            catch (Throwable t) { throw rethrowInvocationFailure(t, "Bundled Zstd invocation failed"); }
        }

        @Override public String sourceDescription() { return description; }
        @Override public MethodHandle compressHandle() { return compressMh; }
        @Override public MethodHandle decompressHandle() { return decompressMh; }
        @Override public MethodHandle decompressSliceHandle() { return decompressSliceMh; }
        @Override public MethodHandle frameSizeHandle() { return frameSizeMh; }
        @Override public MethodHandle frameSizeSliceHandle() { return frameSizeSliceMh; }
        @Override public MethodHandle isErrorHandle() { return isErrorMh; }
    }

    static Path defaultTmpCacheDir() {
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp == null || tmp.isBlank()) {
            return null;
        }
        return Path.of(tmp, "vss-zstd-runtime-" + sanitizedUserToken()).toAbsolutePath().normalize();
    }

    static String sanitizedUserToken() {
        String raw = System.getProperty("user.name", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.isEmpty() ? "unknown" : sb.toString();
    }

    /**
     * Ensures the default CWD {@code .lss} parent directory is private and trusted, upgrading an
     * existing self-owned {@code 0775} ({@code GROUP_WRITE} without {@code OTHERS_WRITE}, e.g.
     * created earlier under Linux {@code umask 0002}) directory to {@code 0700} before verifying.
     */
    static Path ensureTrustedDotLssParent(Path dotLss) throws IOException {
        Path abs = dotLss.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(abs)) {
            throw new CorruptCacheException("untrusted private Zstd cache directory symlink: " + abs);
        }
        if (!Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
            return ensureTrustedDirectory(abs);
        }
        Path parent = abs.getParent();
        Path canonicalCandidate = parent != null ? parent.toRealPath().resolve(abs.getFileName()) : abs;
        if (!Files.isSymbolicLink(canonicalCandidate)) {
            BasicFileAttributes basic = Files.readAttributes(
                    canonicalCandidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (basic.isDirectory() && !basic.isSymbolicLink() && !basic.isOther()) {
                PosixFileAttributeView posixView = Files.getFileAttributeView(
                        canonicalCandidate, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (posixView != null) {
                    PosixFileAttributes posix = posixView.readAttributes();
                    UserPrincipal expectedOwner = currentProcessOwner();
                    Set<PosixFilePermission> perms = posix.permissions();
                    if (posix.isDirectory() && !posix.isSymbolicLink() && !posix.isOther()
                            && posix.owner().equals(expectedOwner)
                            && perms.contains(PosixFilePermission.GROUP_WRITE)
                            && !perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                        Files.setPosixFilePermissions(
                                canonicalCandidate, PosixFilePermissions.fromString("rwx------"));
                        logInfo("ZstdRuntime: tightened legacy group-writable permissions on "
                                + abs + " to 0700 (rwx------).");
                    }
                }
            }
        }
        return verifyTrustedDirectory(abs);
    }

    static Path ensureTrustedDirectory(Path dir) throws IOException {
        Path abs = dir.toAbsolutePath().normalize();
        if (Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
            return ensureTrustedSingleDirectory(abs);
        }
        List<Path> missingParts = new ArrayList<>();
        Path cur = abs;
        while (cur != null && !Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
            Path name = cur.getFileName();
            if (name != null) {
                missingParts.add(name);
            }
            cur = cur.getParent();
        }
        if (cur == null) {
            throw new IOException("Unable to locate existing ancestor for Zstd cache directory: " + abs);
        }
        // Canonicalize the existing unmanaged base ancestor (e.g. macOS /tmp -> /private/tmp or a
        // symlinked server root), then strictly enforce NOFOLLOW_LINKS on every managed child below it.
        Path realCur = cur.toRealPath();
        if (!Files.isDirectory(realCur)) {
            throw new CorruptCacheException("untrusted private Zstd cache ancestor is not a directory: " + cur);
        }
        for (int i = missingParts.size() - 1; i >= 0; i--) {
            realCur = ensureTrustedSingleDirectory(realCur.resolve(missingParts.get(i)));
        }
        return realCur;
    }

    static Path ensureTrustedSingleDirectory(Path dir) throws IOException {
        Path abs = dir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(abs)) {
            throw new CorruptCacheException("untrusted private Zstd cache directory symlink: " + abs);
        }
        Path parent = abs.getParent();
        Path realParent = parent != null ? parent.toRealPath() : null;
        if (realParent != null && !Files.isDirectory(realParent)) {
            throw new CorruptCacheException("untrusted private Zstd cache parent is not a directory: " + parent);
        }
        Path candidate = realParent != null ? realParent.resolve(abs.getFileName()) : abs;
        if (Files.isSymbolicLink(candidate)) {
            throw new CorruptCacheException("untrusted private Zstd cache directory symlink: " + abs);
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            boolean posix = realParent != null
                    && Files.getFileStore(realParent).supportsFileAttributeView("posix");
            try {
                if (posix) {
                    Set<PosixFilePermission> perms700 = PosixFilePermissions.fromString("rwx------");
                    Files.createDirectory(candidate, PosixFilePermissions.asFileAttribute(perms700));
                    Files.setPosixFilePermissions(candidate, perms700);
                } else {
                    Files.createDirectory(candidate);
                    restrictWindowsAcl(candidate, true);
                }
            } catch (FileAlreadyExistsException raced) {
                // Verify winner below.
            }
        }
        return verifyTrustedDirectory(candidate);
    }

    static Path verifyTrustedDirectory(Path dir) throws IOException {
        Path abs = dir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(abs)) {
            throw new CorruptCacheException("untrusted private Zstd cache directory symlink: " + abs);
        }
        Path parent = abs.getParent();
        Path canonicalCandidate = parent != null ? parent.toRealPath().resolve(abs.getFileName()) : abs;
        if (Files.isSymbolicLink(canonicalCandidate)) {
            throw new CorruptCacheException("untrusted private Zstd cache directory symlink: " + abs);
        }
        BasicFileAttributes basic = Files.readAttributes(
                canonicalCandidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!basic.isDirectory() || basic.isSymbolicLink() || basic.isOther()) {
            throw new CorruptCacheException("untrusted private Zstd cache directory (not a regular directory): " + abs);
        }
        Path realDir;
        try {
            realDir = canonicalCandidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException linkOrReparse) {
            throw new CorruptCacheException("untrusted private Zstd cache link or reparse directory: " + abs, linkOrReparse);
        }
        if (Files.isSymbolicLink(realDir)) {
            throw new CorruptCacheException("untrusted private Zstd cache directory symlink: " + abs);
        }
        PosixFileAttributeView posixView = Files.getFileAttributeView(
                realDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posixView != null) {
            PosixFileAttributes posix = posixView.readAttributes();
            if (!posix.isDirectory() || posix.isSymbolicLink() || posix.isOther()) {
                throw new CorruptCacheException("untrusted private Zstd cache directory (not a regular directory): " + abs);
            }
            UserPrincipal expectedOwner = currentProcessOwner();
            if (!posix.owner().equals(expectedOwner)) {
                throw new CorruptCacheException("untrusted private Zstd cache directory owner ("
                        + posix.owner() + " != " + expectedOwner + "): " + abs);
            }
            Set<PosixFilePermission> perms = posix.permissions();
            if (perms.contains(PosixFilePermission.GROUP_WRITE)
                    || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new CorruptCacheException("untrusted private Zstd writable cache directory permissions ("
                        + PosixFilePermissions.toString(perms) + "); run 'chmod 700 " + abs + "'");
            }
        } else {
            BasicFileAttributes realBasic = Files.readAttributes(
                    realDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!realBasic.isDirectory() || realBasic.isSymbolicLink() || realBasic.isOther()) {
                throw new CorruptCacheException("untrusted private Zstd cache directory (not a regular directory): " + abs);
            }
            verifyWindowsOwnerAndAcl(realDir, abs);
        }
        return realDir;
    }

    static Path verifyTrustedFile(
            Path trustedDir, Path file, int expectedLength, String expectedSha256) throws Exception {
        Path realDir = verifyTrustedDirectory(trustedDir);
        if (Files.isSymbolicLink(file)) {
            throw new CorruptCacheException("untrusted private Zstd cache file symlink: " + file);
        }
        Path canonicalCandidate = realDir.resolve(file.getFileName());
        if (Files.isSymbolicLink(canonicalCandidate)) {
            throw new CorruptCacheException("untrusted private Zstd cache file symlink: " + file);
        }
        BasicFileAttributes basic;
        try {
            basic = Files.readAttributes(canonicalCandidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new CorruptCacheException("untrusted private Zstd unreadable cache file: " + file, e);
        }
        if (!basic.isRegularFile() || basic.isSymbolicLink() || basic.isOther()) {
            throw new CorruptCacheException("untrusted private Zstd cache file (not a regular file): " + file);
        }
        Path realFile;
        try {
            realFile = canonicalCandidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException linkOrReparse) {
            throw new CorruptCacheException("untrusted private Zstd cache file link or reparse point: " + file, linkOrReparse);
        }
        if (Files.isSymbolicLink(realFile) || !realDir.equals(realFile.getParent())) {
            throw new CorruptCacheException("untrusted private Zstd cache file escaped directory: " + file);
        }
        PosixFileAttributeView posixView = Files.getFileAttributeView(
                realFile, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posixView != null) {
            PosixFileAttributes posix = posixView.readAttributes();
            if (!posix.isRegularFile() || posix.isSymbolicLink() || posix.isOther()) {
                throw new CorruptCacheException("untrusted private Zstd cache file (not a regular file): " + file);
            }
            UserPrincipal expectedOwner = currentProcessOwner();
            if (!posix.owner().equals(expectedOwner)) {
                throw new CorruptCacheException("untrusted private Zstd cache file owner ("
                        + posix.owner() + " != " + expectedOwner + "): " + file);
            }
            Set<PosixFilePermission> perms = posix.permissions();
            if (perms.contains(PosixFilePermission.GROUP_WRITE)
                    || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new CorruptCacheException("untrusted private Zstd writable cache file permissions ("
                        + PosixFilePermissions.toString(perms) + "); run 'chmod 600 " + file + "'");
            }
        } else {
            BasicFileAttributes realBasic = Files.readAttributes(
                    realFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!realBasic.isRegularFile() || realBasic.isSymbolicLink() || realBasic.isOther()) {
                throw new CorruptCacheException("untrusted private Zstd cache file (not a regular file): " + file);
            }
            verifyWindowsOwnerAndAcl(realFile, file);
        }
        if (basic.size() != expectedLength) {
            throw new CorruptCacheException("corrupt private Zstd cache file size: " + file);
        }
        byte[] actualBytes;
        try (InputStream in = Files.newInputStream(realFile, LinkOption.NOFOLLOW_LINKS)) {
            actualBytes = in.readAllBytes();
        }
        if (actualBytes.length != expectedLength || !hash(actualBytes).equals(expectedSha256)) {
            throw new CorruptCacheException("corrupt private Zstd cache file: " + file);
        }
        return realFile;
    }

    private static void restrictWindowsAcl(Path path, boolean directory) throws IOException {
        AclFileAttributeView aclView = Files.getFileAttributeView(
                path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (aclView == null) return;
        UserPrincipal owner = aclView.getOwner();
        AclEntry.Builder builder = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) {
            builder.setFlags(EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT));
        }
        aclView.setAcl(List.of(builder.build()));
    }

    private static void verifyWindowsOwnerAndAcl(Path realPath, Path reportedPath) throws IOException {
        AclFileAttributeView aclView = Files.getFileAttributeView(
                realPath, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (aclView == null) {
            throw new CorruptCacheException(
                    "untrusted private Zstd cache: missing POSIX or ACL attribute view on " + reportedPath);
        }
        UserPrincipal expected = currentProcessOwner();
        UserPrincipal actual = aclView.getOwner();
        if (expected == null || actual == null || !actual.equals(expected)) {
            throw new CorruptCacheException("untrusted private Zstd cache owner ("
                    + actual + " != " + expected + "): " + reportedPath);
        }
        for (AclEntry entry : aclView.getAcl()) {
            if (entry.type() != AclEntryType.ALLOW) continue;
            UserPrincipal principal = entry.principal();
            if (isTrustedWindowsPrincipal(principal, expected)) continue;
            Set<AclEntryPermission> perms = entry.permissions();
            if (perms.contains(AclEntryPermission.WRITE_DATA)
                    || perms.contains(AclEntryPermission.APPEND_DATA)
                    || perms.contains(AclEntryPermission.DELETE)
                    || perms.contains(AclEntryPermission.DELETE_CHILD)
                    || perms.contains(AclEntryPermission.WRITE_ACL)
                    || perms.contains(AclEntryPermission.WRITE_OWNER)) {
                throw new CorruptCacheException("untrusted private Zstd writable cache ACL entry for '"
                        + principal + "' on " + reportedPath);
            }
        }
    }

    private static boolean isTrustedWindowsPrincipal(UserPrincipal principal, UserPrincipal expectedOwner) {
        if (principal == null) return false;
        if (principal.equals(expectedOwner)) return true;
        String name = principal.getName();
        if (name == null) return false;
        return "NT AUTHORITY\\SYSTEM".equalsIgnoreCase(name)
                || "BUILTIN\\Administrators".equalsIgnoreCase(name);
    }

    private static UserPrincipal currentProcessOwner() throws IOException {
        UserPrincipal cur = cachedProcessOwner;
        if (cur != null) return cur;
        synchronized (LOCK) {
            cur = cachedProcessOwner;
            if (cur != null) return cur;
            Path probe = null;
            try {
                probe = Files.createTempFile("vss-zstd-owner-", ".probe");
                cur = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException | UnsupportedOperationException ignored) {
                // Fall back to user.name lookup below if tmpdir is read-only.
            } finally {
                if (probe != null) {
                    try { Files.deleteIfExists(probe); } catch (IOException ignored) {}
                }
            }
            if (cur == null) {
                String userName = System.getProperty("user.name");
                if (userName != null && !userName.isBlank()) {
                    cur = FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(userName);
                }
            }
            if (cur == null) {
                throw new CorruptCacheException("untrusted private Zstd cache: unable to resolve current process owner");
            }
            cachedProcessOwner = cur;
            return cur;
        }
    }

    static byte[] resource(String name) throws IOException {
        try (var in = ZstdRuntime.class.getResourceAsStream(ROOT + name)) {
            if (in == null) throw new IOException("missing private Zstd resource " + name);
            return in.readAllBytes();
        }
    }

    static Path extract(Path directory, byte[] bytes) throws Exception {
        Path realDir = verifyTrustedDirectory(directory);
        String digest = hash(bytes);
        Path target = realDir.resolve("zstd-jni-" + VERSION + "-" + digest + ".jar");
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            boolean posix = Files.getFileAttributeView(realDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null;
            Path staged = posix
                    ? Files.createTempFile(realDir, ".zstd-", ".tmp",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : Files.createTempFile(realDir, ".zstd-", ".tmp");
            try {
                if (posix) {
                    Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-------"));
                } else {
                    restrictWindowsAcl(staged, false);
                }
                Files.write(staged, bytes);
                try {
                    Files.move(staged, target);
                } catch (FileAlreadyExistsException | AccessDeniedException raced) {
                    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw raced;
                    }
                    /* verify winner below */
                }
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        return verifyTrustedFile(realDir, target, bytes.length, digest);
    }

    static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void logInfo(String message) {
        try {
            LSSLogger.info(message);
        } catch (LinkageError noHostLogging) {
            System.getLogger(ZstdRuntime.class.getName()).log(System.Logger.Level.INFO, message);
        }
    }

    private static void logWarn(String message, Throwable cause) {
        try {
            if (cause == null) LSSLogger.warn(message);
            else LSSLogger.warn(message, cause);
        } catch (LinkageError noHostLogging) {
            System.getLogger(ZstdRuntime.class.getName()).log(System.Logger.Level.WARNING, message, cause);
        }
    }

    private static final class PrivateLoader extends URLClassLoader {
        PrivateLoader(URL jar) { super(new URL[]{jar}, ClassLoader.getPlatformClassLoader()); }
        Class<?> defineBridge(byte[] bytes) { return defineClass(BRIDGE, bytes, 0, bytes.length); }
    }
}
