package dev.vox.lss.common.store;

import dev.vox.lss.common.cdn.V22Codec;
import dev.vox.lss.common.wire.IdentityDictionary;

import java.io.File;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * Forked-JVM probe verifying {@link ZstdRuntime} auto-detection, bundled capsule isolation,
 * provider selection modes ({@code AUTO}, {@code EXTERNAL}, {@code BUNDLED}, {@code DISABLED}),
 * cross-classloader {@link ZstdRuntime.ZstdCodecException} error-code propagation, cache trust
 * and SHA-256 integrity, pinned {@link StoreCodec} lifecycle, dual-ClassLoader hot-reload native
 * isolation, and cache-dir override/fallback.
 */
public final class ZstdRuntimeProbe {
    static URL resourcesLocation() throws Exception {
        URL u = ZstdRuntime.class.getResource("/dev/vox/lss/internal/zstd/zstd-runtime.properties");
        if (u == null) throw new IllegalStateException("missing zstd-runtime.properties resource");
        if ("jar".equals(u.getProtocol())) {
            return ((java.net.JarURLConnection) u.openConnection()).getJarFileURL();
        }
        Path directory = Path.of(u.toURI());
        for (int i = 0; i < 6; i++) directory = directory.getParent();
        return directory.toUri().toURL();
    }

    public static void main(String[] args) throws Throwable {
        String scenario = args.length > 0 ? args[0] : "auto-no-external";
        Path bundledCache = Path.of(".lss", "zstd-runtime");

        switch (scenario) {
            case "auto-no-external" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.AUTO);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected available in auto-no-external: " + st);
                require(!st.externalDetected(), "did not expect externalDetected: " + st);
                require(!st.bundledDisabled(), "did not expect bundledDisabled: " + st);
                require(st.activeSource().startsWith("bundled("), "expected bundled source: " + st);
                require(st.summary().endsWith("[mode=AUTO]"), "unexpected summary: " + st.summary());
                require(Files.isDirectory(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "expected .lss/zstd-runtime extracted");
                verifyPrivatePosixCachePermissions(bundledCache);
                verifySingleContentAddressedNative(bundledCache.resolve("natives"));
                exerciseRoundTripAndErrors();
                System.out.println("PASS auto-no-external: " + st.summary());
            }
            case "auto-with-external" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.AUTO);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected available in auto-with-external: " + st);
                require(st.externalDetected(), "expected externalDetected=true: " + st);
                require(st.bundledDisabled(), "expected bundledDisabled=true (auto-disabled): " + st);
                require(st.activeSource().startsWith("external("), "expected external source: " + st);
                require(st.summary().contains("[mode=AUTO, bundled=auto-disabled]"),
                        "expected bundled=auto-disabled in AUTO mode: " + st.summary());
                require(!Files.exists(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "bundled capsule must NOT be extracted when external zstd-jni is auto-detected");
                exerciseRoundTripAndErrors();
                System.out.println("PASS auto-with-external: " + st.summary());
            }
            case "external-with-external" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.EXTERNAL);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected available in external-with-external: " + st);
                require(st.externalDetected(), "expected externalDetected=true: " + st);
                require(st.bundledDisabled(), "expected bundledDisabled=true: " + st);
                require(st.activeSource().startsWith("external("), "expected external source: " + st);
                require(st.summary().endsWith("[mode=EXTERNAL, bundled=disabled]"),
                        "explicit EXTERNAL must report bundled=disabled (not auto-disabled): " + st.summary());
                require(!st.summary().contains("auto-disabled"), "unexpected auto-disabled: " + st.summary());
                require(!Files.exists(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "bundled capsule must NOT be extracted in EXTERNAL mode");
                exerciseRoundTripAndErrors();
                System.out.println("PASS external-with-external: " + st.summary());
            }
            case "auto-broken-external" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.AUTO);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected AUTO fallback to bundled when external is broken: " + st);
                require(!st.externalDetected(), "expected externalDetected=false for broken external: " + st);
                require(!st.bundledDisabled(), "expected bundledDisabled=false after fallback: " + st);
                require(st.activeSource().startsWith("bundled("), "expected bundled source after fallback: " + st);
                require(Files.isDirectory(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "expected .lss/zstd-runtime extracted on fallback");
                exerciseRoundTripAndErrors();
                System.out.println("PASS auto-broken-external: " + st.summary());
            }
            case "no-premature-external-clinit" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.AUTO);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(System.getProperty("vss.test.prematureClinit") == null,
                        "incompatible external Zstd.<clinit> must NEVER execute before signature & exception checks");
                require(st.available(), "expected AUTO fallback to bundled: " + st);
                require(st.activeSource().startsWith("bundled("), "expected bundled source: " + st);
                exerciseRoundTripAndErrors();
                System.out.println("PASS no-premature-external-clinit: " + st.summary());
            }
            case "external-missing" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.EXTERNAL);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "expected unavailable when external missing: " + st);
                require(!st.externalDetected(), "expected externalDetected=false: " + st);
                require(st.bundledDisabled(), "expected bundledDisabled=true in EXTERNAL mode: " + st);
                require("external-missing [mode=EXTERNAL, bundled=disabled]".equals(st.summary()),
                        "expected concrete external-missing summary, got: " + st.summary());
                require(!Files.exists(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "bundled capsule must NOT be extracted in EXTERNAL mode");
                require(StoreCodec.zstdOrNull() == null, "StoreCodec.zstdOrNull() must be null");
                verifyYBandFallsBackToRaw();
                System.out.println("PASS external-missing: " + st.summary());
            }
            case "bundled-with-external" -> {
                // Exercise host com.github.luben.zstd.Zstd BEFORE activating bundled capsule
                // so both classloaders load and run their native libraries simultaneously.
                exerciseHostExternalZstd("before-bundled");

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected available in bundled-with-external: " + st);
                require(!st.externalDetected(), "expected externalDetected=false in BUNDLED mode: " + st);
                require(!st.bundledDisabled(), "expected bundledDisabled=false in BUNDLED mode: " + st);
                require(st.activeSource().startsWith("bundled("), "expected bundled source: " + st);
                require(Files.isDirectory(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "expected .lss/zstd-runtime extracted in BUNDLED mode");
                verifySingleContentAddressedNative(bundledCache.resolve("natives"));
                exerciseRoundTripAndErrors();

                // Exercise host com.github.luben.zstd.Zstd AFTER bundled capsule round-trip
                exerciseHostExternalZstd("after-bundled");
                System.out.println("PASS bundled-with-external: " + st.summary());
            }
            case "disabled-with-external" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.DISABLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "expected unavailable in DISABLED mode: " + st);
                require(st.bundledDisabled(), "expected bundledDisabled=true in DISABLED mode: " + st);
                require("disabled [mode=DISABLED, bundled=disabled]".equals(st.summary()),
                        "expected concrete disabled summary, got: " + st.summary());
                require(!Files.exists(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "bundled capsule must NOT be extracted in DISABLED mode");
                require(StoreCodec.zstdOrNull() == null, "StoreCodec.zstdOrNull() must be null");
                verifyYBandFallsBackToRaw();
                System.out.println("PASS disabled-with-external: " + st.summary());
            }
            case "corrupt-cache" -> {
                Properties descriptor = new Properties();
                try (var in = ZstdRuntime.class.getResourceAsStream("/dev/vox/lss/internal/zstd/zstd-runtime.properties")) {
                    require(in != null, "missing zstd-runtime.properties");
                    descriptor.load(in);
                }
                String sha = descriptor.getProperty("sha256");
                require(sha != null && sha.length() == 64, "invalid sha256 in descriptor: " + sha);
                Path realCache = ZstdRuntime.ensureTrustedDirectory(bundledCache);
                Path cachedJar = realCache.resolve("zstd-jni-" + ZstdRuntime.VERSION + "-" + sha + ".jar");
                byte[] tampered = "tampered-capsule-bytes".getBytes(StandardCharsets.UTF_8);
                Files.write(cachedJar, tampered);
                if (Files.getFileAttributeView(cachedJar, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null) {
                    Files.setPosixFilePermissions(cachedJar, PosixFilePermissions.fromString("rw-------"));
                }

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "tampered cache jar must fail bundled load: " + st);
                require("bundled-failed [mode=BUNDLED]".equals(st.summary()),
                        "expected bundled-failed summary, got " + st.summary());
                require(StoreCodec.zstdOrNull() == null, "StoreCodec.zstdOrNull() must be null after cache tamper");
                require(Arrays.equals(tampered, Files.readAllBytes(cachedJar)),
                        "tampered cache file must never be overwritten");
                Path tmpFallback = ZstdRuntime.defaultTmpCacheDir();
                require(tmpFallback == null || !Files.exists(tmpFallback, LinkOption.NOFOLLOW_LINKS),
                        "corrupt CWD cache must fail closed and never fall back to tmpdir");
                try (var files = Files.list(realCache)) {
                    require(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                            "no staging .tmp files may remain after tamper rejection");
                }
                System.out.println("PASS corrupt-cache: " + st.summary());
            }
            case "untrusted-cwd-symlink" -> {
                Path outside = Files.createDirectories(Path.of("outside-target").toAbsolutePath());
                ZstdRuntime.ensureTrustedDirectory(Path.of(".lss"));
                Files.createSymbolicLink(bundledCache, outside);

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "symlinked cache dir must fail closed: " + st);
                require("bundled-failed [mode=BUNDLED]".equals(st.summary()),
                        "expected bundled-failed summary, got " + st.summary());
                Path tmpFallback = ZstdRuntime.defaultTmpCacheDir();
                require(tmpFallback != null && !Files.exists(tmpFallback, LinkOption.NOFOLLOW_LINKS),
                        "untrusted symlink CWD cache must NEVER fall back to tmpdir: " + tmpFallback);
                System.out.println("PASS untrusted-cwd-symlink: " + st.summary());
            }
            case "untrusted-cwd-world-writable" -> {
                Path realCache = ZstdRuntime.ensureTrustedDirectory(bundledCache);
                Files.setPosixFilePermissions(realCache, PosixFilePermissions.fromString("rwxrwxrwx"));

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "world-writable cache dir must fail closed: " + st);
                require("bundled-failed [mode=BUNDLED]".equals(st.summary()),
                        "expected bundled-failed summary, got " + st.summary());
                Path tmpFallback = ZstdRuntime.defaultTmpCacheDir();
                require(tmpFallback != null && !Files.exists(tmpFallback, LinkOption.NOFOLLOW_LINKS),
                        "untrusted world-writable CWD cache must NEVER fall back to tmpdir: " + tmpFallback);
                System.out.println("PASS untrusted-cwd-world-writable: " + st.summary());
            }
            case "legacy-0775-dot-lss-upgrade" -> {
                Path dotLss = Files.createDirectory(Path.of(".lss").toAbsolutePath().normalize());
                Files.setPosixFilePermissions(dotLss, PosixFilePermissions.fromString("rwxrwxr-x"));

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected legacy self-owned 0775 .lss to upgrade to 0700 and load: " + st);
                String upgradedPerms = PosixFilePermissions.toString(
                        Files.readAttributes(dotLss, java.nio.file.attribute.PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                                .permissions());
                require("rwx------".equals(upgradedPerms),
                        "expected .lss tightened to rwx------ (0700), got " + upgradedPerms);
                verifyPrivatePosixCachePermissions(bundledCache);
                exerciseRoundTripAndErrors();
                System.out.println("PASS legacy-0775-dot-lss-upgrade: " + st.summary());
            }
            case "untrusted-0777-dot-lss" -> {
                Path dotLss = Files.createDirectory(Path.of(".lss").toAbsolutePath().normalize());
                Files.setPosixFilePermissions(dotLss, PosixFilePermissions.fromString("rwxrwxrwx"));

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "0777 (world-writable) .lss must fail closed: " + st);
                require("bundled-failed [mode=BUNDLED]".equals(st.summary()),
                        "expected bundled-failed summary, got " + st.summary());
                Path tmpFallback = ZstdRuntime.defaultTmpCacheDir();
                require(tmpFallback != null && !Files.exists(tmpFallback, LinkOption.NOFOLLOW_LINKS),
                        "0777 .lss must NEVER fall back to tmpdir: " + tmpFallback);
                System.out.println("PASS untrusted-0777-dot-lss: " + st.summary());
            }
            case "untrusted-0775-zstd-runtime" -> {
                Path realCache = ZstdRuntime.ensureTrustedDirectory(bundledCache);
                Files.setPosixFilePermissions(realCache, PosixFilePermissions.fromString("rwxrwxr-x"));

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(!st.available(), "0775 group-writable zstd-runtime dir must fail closed: " + st);
                require("bundled-failed [mode=BUNDLED]".equals(st.summary()),
                        "expected bundled-failed summary, got " + st.summary());
                Path tmpFallback = ZstdRuntime.defaultTmpCacheDir();
                require(tmpFallback != null && !Files.exists(tmpFallback, LinkOption.NOFOLLOW_LINKS),
                        "0775 zstd-runtime must NEVER fall back to tmpdir: " + tmpFallback);
                System.out.println("PASS untrusted-0775-zstd-runtime: " + st.summary());
            }
            case "pinned-store-codec" -> {
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                StoreCodec pinned = StoreCodec.zstdOrNull();
                require(pinned != null, "expected non-null StoreCodec under BUNDLED");
                V22Codec.EncodedBlob zstdBlob = V22Codec.encodeDelta(sampleCompressibleColumn(5, 6), 3);
                require(zstdBlob.codec() == V22Codec.CODEC_ZSTD, "expected CODEC_ZSTD pre-disable");

                byte[] sample = new byte[2048];
                for (int i = 0; i < sample.length; i++) sample[i] = (byte) ((i * 13) % 29);

                // Flip global ZstdRuntime to DISABLED after StoreCodec was pinned.
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.DISABLED);
                ZstdRuntime.Status disabledSt = ZstdRuntime.status();
                require(!disabledSt.available(), "expected ZstdRuntime unavailable under DISABLED");
                require(!disabledSt.bundledDisabled(),
                        "bundledDisabled must be false when BundledBackend was already loaded earlier: " + disabledSt);
                require("disabled [mode=DISABLED, bundled=loaded-inactive]".equals(disabledSt.summary()),
                        "expected bundled=loaded-inactive summary under DISABLED, got: " + disabledSt.summary());
                require(StoreCodec.zstdOrNull() == null, "new StoreCodec.zstdOrNull() must be null under DISABLED");

                // Inbound CODEC_ZSTD decoding must throw ZstdUnavailableWireException under DISABLED.
                boolean caughtDecodeUnavailable = false;
                try {
                    V22Codec.decodeDelta(zstdBlob.wireBytes(), zstdBlob.hash64());
                } catch (V22Codec.ZstdUnavailableWireException expected) {
                    caughtDecodeUnavailable = true;
                    require(expected.getMessage().contains("disabled [mode=DISABLED, bundled=loaded-inactive]"),
                            "unexpected ZstdUnavailableWireException message: " + expected.getMessage());
                }
                require(caughtDecodeUnavailable, "decodeDelta must throw ZstdUnavailableWireException");

                // Flipping to EXTERNAL (missing) must also report bundled=loaded-inactive.
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.EXTERNAL);
                require("external-missing [mode=EXTERNAL, bundled=loaded-inactive]".equals(ZstdRuntime.status().summary()),
                        "expected external-missing with bundled=loaded-inactive, got: " + ZstdRuntime.status().summary());
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.DISABLED);

                boolean threw = false;
                try {
                    ZstdRuntime.compress(sample, 1);
                } catch (IllegalStateException expected) {
                    threw = true;
                }
                require(threw, "ZstdRuntime.compress must throw IllegalStateException under DISABLED");

                // Pinned StoreCodec instance MUST continue working without throwing.
                byte[] comp = pinned.compress(sample);
                require(comp.length < sample.length, "pinned StoreCodec compression ratio check failed");
                require(pinned.declaredContentSize(comp) == sample.length, "pinned declaredContentSize mismatch");
                require(pinned.declaredContentSizeForStore(comp) == sample.length,
                        "pinned declaredContentSizeForStore mismatch");
                require(Arrays.equals(sample, pinned.decompress(comp, sample.length)),
                        "pinned StoreCodec round-trip failed after DISABLED transition");

                // Switching back to BUNDLED re-targets MutableCallSites cleanly.
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                require(ZstdRuntime.available(), "expected ZstdRuntime available again after returning to BUNDLED");
                byte[] comp2 = ZstdRuntime.compress(sample, 1);
                require(Arrays.equals(sample, ZstdRuntime.decompress(comp2, sample.length)),
                        "ZstdRuntime round-trip after mode restoration failed");
                System.out.println("PASS pinned-store-codec: " + ZstdRuntime.status().summary());
            }
            case "custom-cache-dir" -> {
                String propDir = System.getProperty(ZstdRuntime.PROP_VSS_CACHE_DIR);
                require(propDir != null && !propDir.isBlank(), "missing -Dvss.zstd.cacheDir");
                Path customCache = Path.of(propDir).toAbsolutePath().normalize();

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected available with custom cacheDir: " + st);
                require(st.activeSource().startsWith("bundled("), "expected bundled source: " + st);
                require(!Files.exists(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "default .lss/zstd-runtime must NOT be created when -Dvss.zstd.cacheDir is set");
                require(Files.isDirectory(customCache, LinkOption.NOFOLLOW_LINKS),
                        "custom cache dir not created: " + customCache);
                verifyPrivatePosixCachePermissions(customCache);
                verifySingleContentAddressedNative(customCache.resolve("natives"));
                exerciseRoundTripAndErrors();
                System.out.println("PASS custom-cache-dir: " + st.summary());
            }
            case "readonly-cwd-fallback" -> {
                Path expectedFallback = ZstdRuntime.defaultTmpCacheDir();
                require(expectedFallback != null, "expected non-null defaultTmpCacheDir");
                String dirName = expectedFallback.getFileName().toString();
                require(dirName.startsWith("vss-zstd-runtime-") && !"vss-zstd-runtime".equals(dirName),
                        "tmpdir fallback must use per-user subdir, got: " + expectedFallback);

                ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                ZstdRuntime.Status st = ZstdRuntime.status();
                require(st.available(), "expected fallback to per-user tmpdir when CWD is read-only: " + st);
                require(st.activeSource().startsWith("bundled("), "expected bundled source: " + st);
                require(!Files.exists(bundledCache, LinkOption.NOFOLLOW_LINKS),
                        "CWD .lss/zstd-runtime should not exist in read-only CWD");
                require(!Files.exists(Path.of(System.getProperty("java.io.tmpdir"), "vss-zstd-runtime"), LinkOption.NOFOLLOW_LINKS),
                        "legacy shared /tmp/vss-zstd-runtime must never be created");
                require(Files.isDirectory(expectedFallback, LinkOption.NOFOLLOW_LINKS),
                        "expected per-user fallback tmpdir cache: " + expectedFallback);
                verifyPrivatePosixCachePermissions(expectedFallback);
                verifySingleContentAddressedNative(expectedFallback.resolve("natives"));
                exerciseRoundTripAndErrors();
                System.out.println("PASS readonly-cwd-fallback: " + st.summary());
            }
            case "sysprop-override" -> {
                ZstdRuntime.Status initial = ZstdRuntime.status();
                require(initial.configuredMode() == ZstdRuntime.ProviderMode.BUNDLED,
                        "expected BUNDLED from -Dvss.zstd.provider: " + initial);
                require(initial.available() && initial.activeSource().startsWith("bundled("),
                        "expected active bundled backend: " + initial);
                // Reconfiguring YAML mode while system property override is active must not flip or clear resolution.
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.EXTERNAL);
                ZstdRuntime.configure(ZstdRuntime.ProviderMode.DISABLED);
                require(ZstdRuntime.effectiveMode() == ZstdRuntime.ProviderMode.BUNDLED,
                        "system property override must remain authoritative");
                ZstdRuntime.Status after = ZstdRuntime.status();
                require(after == initial, "configure() under system property override must not clear resolved status");
                exerciseRoundTripAndErrors();
                System.out.println("PASS sysprop-override: " + after.summary());
            }
            case "dual-classloader-bridge-reload" -> {
                Path cacheDir = ZstdRuntime.ensureTrustedDirectory(Path.of("dual-loader-cache"));
                Path nativesDir = ZstdRuntime.ensureTrustedSingleDirectory(cacheDir.resolve("natives"));
                byte[] capsule = ZstdRuntime.resource("zstd-jni.jar.bin");
                byte[] bridgeBytes = ZstdRuntime.resource("bridge.class.bin");
                Path jar = ZstdRuntime.extract(cacheDir, capsule);

                final class IsolatedBridgeLoader extends URLClassLoader {
                    IsolatedBridgeLoader(URL jarUrl) {
                        super(new URL[]{jarUrl}, ClassLoader.getPlatformClassLoader());
                    }

                    Class<?> defineBridge(byte[] bytes) {
                        return defineClass("dev.vox.lss.zstd.PrivateZstdBridge", bytes, 0, bytes.length);
                    }
                }

                // Keep BOTH IsolatedBridgeLoaders strongly reachable simultaneously (simulating a
                // Paper/plugin reload before the previous classloader has been garbage-collected).
                try (IsolatedBridgeLoader loader1 = new IsolatedBridgeLoader(jar.toUri().toURL());
                     IsolatedBridgeLoader loader2 = new IsolatedBridgeLoader(jar.toUri().toURL())) {
                    var lookup = MethodHandles.publicLookup();

                    Class<?> bridge1 = loader1.defineBridge(bridgeBytes);
                    MethodHandle init1 = lookup.findStatic(bridge1, "initialize",
                            MethodType.methodType(String.class, File.class));
                    String ver1 = (String) init1.invokeExact(nativesDir.toFile());
                    require(ZstdRuntime.VERSION.equals(ver1), "unexpected loader1 version: " + ver1);
                    verifySingleContentAddressedNative(nativesDir);

                    Class<?> bridge2 = loader2.defineBridge(bridgeBytes);
                    MethodHandle init2 = lookup.findStatic(bridge2, "initialize",
                            MethodType.methodType(String.class, File.class));
                    String ver2 = (String) init2.invokeExact(nativesDir.toFile());
                    require(ZstdRuntime.VERSION.equals(ver2), "unexpected loader2 version: " + ver2);

                    List<Path> nativeFiles;
                    try (var stream = Files.list(nativesDir)) {
                        nativeFiles = stream.toList();
                    }
                    require(nativeFiles.size() == 2,
                            "expected canonical + 1 isolated per-loader native file on conflict, got: " + nativeFiles);

                    byte[] sample = new byte[2048];
                    for (int i = 0; i < sample.length; i++) sample[i] = (byte) ((i * 17 + 5) % 31);

                    MethodHandle comp1 = lookup.findStatic(bridge1, "compress",
                            MethodType.methodType(byte[].class, byte[].class, int.class));
                    MethodHandle dec1 = lookup.findStatic(bridge1, "decompress",
                            MethodType.methodType(byte[].class, byte[].class, int.class));
                    MethodHandle comp2 = lookup.findStatic(bridge2, "compress",
                            MethodType.methodType(byte[].class, byte[].class, int.class));
                    MethodHandle dec2 = lookup.findStatic(bridge2, "decompress",
                            MethodType.methodType(byte[].class, byte[].class, int.class));

                    byte[] c1 = (byte[]) comp1.invokeExact(sample, 1);
                    byte[] c2 = (byte[]) comp2.invokeExact(sample, 1);
                    // Cross-decompress between loader1 and loader2 to verify both JNI bindings are live.
                    require(Arrays.equals(sample, (byte[]) dec2.invokeExact(c1, sample.length)),
                            "loader2 failed decompressing loader1 frame");
                    require(Arrays.equals(sample, (byte[]) dec1.invokeExact(c2, sample.length)),
                            "loader1 failed decompressing loader2 frame");
                }
                System.out.println("PASS dual-classloader-bridge-reload");
            }
            default -> throw new IllegalArgumentException("Unknown scenario: " + scenario);
        }
    }

    static V22Codec.ColumnPayload sampleCompressibleColumn(int cx, int cz) {
        IdentityDictionary dict = new IdentityDictionary();
        String[] blocks = new String[4096];
        Arrays.fill(blocks, 0, 2048, "minecraft:stone");
        Arrays.fill(blocks, 2048, 4096, "minecraft:deepslate");
        String[] biomes = new String[64];
        Arrays.fill(biomes, "minecraft:plains");
        V22Codec.EncodedSection sec = V22Codec.packSection(0, blocks, biomes, null, null, dict);
        return new V22Codec.ColumnPayload(cx, cz, -4, 19, true, dict.entries(), List.of(sec));
    }

    private static void verifyPrivatePosixCachePermissions(Path cacheDir) throws Exception {
        PosixFileAttributeView view = Files.getFileAttributeView(
                cacheDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) return;
        String dirPerms = PosixFilePermissions.toString(view.readAttributes().permissions());
        require("rwx------".equals(dirPerms),
                "expected 0700 (rwx------) on cache dir " + cacheDir + ", got " + dirPerms);

        Path nativesDir = cacheDir.resolve("natives");
        String natDirPerms = PosixFilePermissions.toString(
                Files.readAttributes(nativesDir, java.nio.file.attribute.PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .permissions());
        require("rwx------".equals(natDirPerms),
                "expected 0700 (rwx------) on natives dir " + nativesDir + ", got " + natDirPerms);

        try (var files = Files.list(cacheDir)) {
            for (Path p : files.toList()) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    String perms = PosixFilePermissions.toString(
                            Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                                    .permissions());
                    require("rw-------".equals(perms),
                            "expected 0600 (rw-------) on cached capsule JAR " + p + ", got " + perms);
                }
            }
        }
        try (var files = Files.list(nativesDir)) {
            for (Path p : files.toList()) {
                String perms = PosixFilePermissions.toString(
                        Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                                .permissions());
                require("rwx------".equals(perms),
                        "expected 0700 (rwx------) on extracted native library " + p + ", got " + perms);
            }
        }
    }

    private static void exerciseHostExternalZstd(String phase) throws Throwable {
        Class<?> hostZstd = Class.forName("com.github.luben.zstd.Zstd", true, ZstdRuntimeProbe.class.getClassLoader());
        var lookup = MethodHandles.publicLookup();
        var compress = lookup.findStatic(hostZstd, "compress",
                MethodType.methodType(byte[].class, byte[].class, int.class));
        var decompress = lookup.findStatic(hostZstd, "decompress",
                MethodType.methodType(byte[].class, byte[].class, int.class));
        byte[] payload = new byte[1024];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) ((i * 11 + 3) % 23);
        byte[] comp = (byte[]) compress.invokeExact(payload, 1);
        require(comp.length < payload.length, "host Zstd.compress failed (" + phase + ")");
        byte[] back = (byte[]) decompress.invokeExact(comp, payload.length);
        require(Arrays.equals(payload, back), "host Zstd.decompress round-trip mismatch (" + phase + ")");
    }

    private static void verifySingleContentAddressedNative(Path nativesDir) throws Exception {
        require(Files.isDirectory(nativesDir, LinkOption.NOFOLLOW_LINKS), "expected natives directory: " + nativesDir);
        List<Path> files;
        try (var stream = Files.list(nativesDir)) {
            files = stream.toList();
        }
        require(files.size() == 1, "expected exactly 1 content-addressed native library in " + nativesDir + ", got " + files);
        String name = files.getFirst().getFileName().toString();
        require(name.matches("(linux|darwin|win)-(amd64|x86_64|aarch64)-[0-9a-f]{64}\\.(so|dylib|dll)"),
                "unexpected native filename format: " + name);
    }

    private static void exerciseRoundTripAndErrors() {
        StoreCodec codec = StoreCodec.zstdOrNull();
        require(codec != null, "StoreCodec.zstdOrNull() returned null");
        byte[] payload = new byte[4096];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) ((i * 7) % 19);
        byte[] comp = codec.compress(payload);
        require(comp.length < payload.length, "expected compression ratio < 1");
        require(codec.declaredContentSize(comp) == payload.length, "declaredContentSize mismatch");
        require(Arrays.equals(payload, codec.decompress(comp, payload.length)), "StoreCodec round-trip mismatch");

        byte[] directComp = ZstdRuntime.compress(payload, 1);
        require(ZstdRuntime.getFrameContentSize(directComp) == payload.length, "direct getFrameContentSize mismatch");
        require(ZstdRuntime.getFrameContentSize(directComp, 0, directComp.length) == payload.length,
                "direct slice getFrameContentSize mismatch");
        require(Arrays.equals(payload, ZstdRuntime.decompress(directComp, payload.length)), "direct decompress mismatch");

        byte[] sliceDst = new byte[payload.length];
        long written = ZstdRuntime.decompressByteArray(sliceDst, 0, sliceDst.length, comp, 0, comp.length);
        require(written == payload.length && !ZstdRuntime.isError(written), "decompressByteArray mismatch");
        require(Arrays.equals(payload, sliceDst), "decompressByteArray content mismatch");

        // Verify corrupt frame surfaces as ZstdCodecException with non-zero error code via BOTH StoreCodec & ZstdRuntime
        byte[] garbage = new byte[]{0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
        boolean caughtCodec = false;
        try {
            codec.decompress(garbage, 64);
        } catch (ZstdRuntime.ZstdCodecException zce) {
            caughtCodec = true;
            require(zce.errorCode() > 0, "expected positive zstd error code from StoreCodec, got " + zce.errorCode());
        }
        require(caughtCodec, "expected ZstdCodecException on corrupt frame via StoreCodec");

        boolean caughtRuntime = false;
        try {
            ZstdRuntime.decompress(garbage, 64);
        } catch (ZstdRuntime.ZstdCodecException zce) {
            caughtRuntime = true;
            require(zce.errorCode() > 0, "expected positive zstd error code from ZstdRuntime, got " + zce.errorCode());
        }
        require(caughtRuntime, "expected ZstdCodecException on corrupt frame via ZstdRuntime");

        // Verify V22Codec encodes >= 64 B payload with CODEC_ZSTD and decodes cleanly.
        V22Codec.ColumnPayload cp = sampleCompressibleColumn(1, 2);
        V22Codec.EncodedBlob cb = V22Codec.encodeDelta(cp, 3);
        require(cb.rawLength() >= 64, "V22 probe fixture must be >= 64 B, got " + cb.rawLength());
        require(cb.codec() == V22Codec.CODEC_ZSTD, "expected V22Codec.CODEC_ZSTD, got " + cb.codec());
        require(cb.wireBytes().length < cb.rawLength(), "expected compressed wire size < raw size");
        V22Codec.BlobHeader vh = V22Codec.peekHeader(cb.wireBytes());
        require(vh.hash64() == cb.hash64(), "V22Codec peekHeader failed");
        V22Codec.ColumnPayload decoded = V22Codec.decodeDelta(cb.wireBytes(), cb.hash64());
        require(decoded.chunkX() == 1 && decoded.chunkZ() == 2
                && decoded.sections().size() == 1, "V22Codec decodeDelta round-trip failed");
    }

    private static void verifyYBandFallsBackToRaw() {
        V22Codec.ColumnPayload cp = sampleCompressibleColumn(3, 4);
        V22Codec.EncodedBlob cb = V22Codec.encodeDelta(cp, 3);
        require(cb.rawLength() >= 64, "expected >= 64 B raw payload in fallback check");
        require(cb.codec() == V22Codec.CODEC_RAW, "expected RAW fallback when Zstd disabled/missing");
        V22Codec.ColumnPayload decoded = V22Codec.decodeDelta(cb.wireBytes(), cb.hash64());
        require(decoded.chunkX() == 3 && decoded.chunkZ() == 4, "RAW V22Codec decode failed");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
