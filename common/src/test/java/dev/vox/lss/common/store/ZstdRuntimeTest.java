package dev.vox.lss.common.store;

import dev.vox.lss.common.cdn.MctgSubServerConfig;
import dev.vox.lss.common.cdn.V22Codec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ZstdRuntimeTest {
    @TempDir Path tmp;

    @AfterEach
    void cleanupProps() {
        System.clearProperty(ZstdRuntime.PROP_VSS_PROVIDER);
        System.clearProperty(ZstdRuntime.PROP_LSS_PROVIDER);
        System.clearProperty(ZstdRuntime.PROP_VSS_CACHE_DIR);
        ZstdRuntime.resetResolutionForTest();
    }

    private ProcessBuilder forkProbe(String scenario, boolean includeAmbientZstd, String... jvmProps) throws Exception {
        return forkProbeWithExtraCp(scenario, includeAmbientZstd, null, null, jvmProps);
    }

    private ProcessBuilder forkProbeWithExtraCp(
            String scenario,
            boolean includeAmbientZstd,
            Path extraCpDir,
            Path customWorkDir,
            String... jvmProps) throws Exception {
        var classes = ZstdRuntime.class.getProtectionDomain().getCodeSource().getLocation();
        var tests = ZstdRuntimeProbe.class.getProtectionDomain().getCodeSource().getLocation();
        Path resources = Path.of(ZstdRuntimeProbe.resourcesLocation().toURI());
        String cp = Path.of(classes.toURI()) + java.io.File.pathSeparator
                + Path.of(tests.toURI()) + java.io.File.pathSeparator + resources;
        if (extraCpDir != null) {
            cp += java.io.File.pathSeparator + extraCpDir.toAbsolutePath();
        }
        if (includeAmbientZstd) {
            String ambient = System.getProperty("lss.test.ambientZstd");
            assertNotNull(ambient, "lss.test.ambientZstd system property not set");
            cp += java.io.File.pathSeparator + ambient;
        }
        var cmd = new ArrayList<String>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(List.of(jvmProps));
        cmd.add("-cp");
        cmd.add(cp);
        cmd.add(ZstdRuntimeProbe.class.getName());
        cmd.add(scenario);
        Path workDir = customWorkDir != null ? customWorkDir : Files.createDirectories(tmp.resolve(scenario + "-" + System.nanoTime()));
        Path logFile = tmp.resolve(scenario + "-" + System.nanoTime() + ".log");
        return new ProcessBuilder(cmd)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile());
    }

    private String runProbe(ProcessBuilder pb, String scenario) throws Exception {
        Path log = pb.redirectOutput().file().toPath();
        Process child = pb.start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "probe timed out: " + scenario);
            String out = Files.exists(log) ? Files.readString(log) : "";
            assertEquals(0, child.exitValue(), "probe failed (" + scenario + "):\n" + out);
            return out;
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private Path compileExternalZstdSources(String name, Map<String, String> classSources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler required for external Zstd stub test");
        Path srcDir = Files.createDirectories(tmp.resolve(name + "-src").resolve("com/github/luben/zstd"));
        Path outDir = Files.createDirectories(tmp.resolve(name + "-classes"));
        var args = new ArrayList<String>(List.of("--release", "21", "-d", outDir.toString()));
        for (var entry : classSources.entrySet()) {
            Path javaFile = srcDir.resolve(entry.getKey());
            Files.writeString(javaFile, entry.getValue(), StandardCharsets.UTF_8);
            args.add(javaFile.toString());
        }
        int rc = compiler.run(null, null, null, args.toArray(String[]::new));
        assertEquals(0, rc, "failed to compile external Zstd stub: " + name);
        return outDir;
    }

    @Test
    void autoModeWithoutExternalActivatesBundledCapsule() throws Exception {
        String out = runProbe(forkProbe("auto-no-external", false), "auto-no-external");
        assertTrue(out.contains("PASS auto-no-external"), out);
    }

    @Test
    void autoAndExplicitExternalModesReportDistinctSummaries() throws Exception {
        String autoOut = runProbe(forkProbe("auto-with-external", true), "auto-with-external");
        assertTrue(autoOut.contains("PASS auto-with-external"), autoOut);
        assertTrue(autoOut.contains("bundled=auto-disabled"), autoOut);

        String extOut = runProbe(forkProbe("external-with-external", true), "external-with-external");
        assertTrue(extOut.contains("PASS external-with-external"), extOut);
        assertTrue(extOut.contains("[mode=EXTERNAL, bundled=disabled]"), extOut);
        assertFalse(extOut.contains("auto-disabled"), extOut);
    }

    @Test
    void autoModeFallsBackToBundledWhenExternalZstdIsBrokenOrIncomplete() throws Exception {
        // Case 1: external Zstd has full method + exception signatures, but throws UnsatisfiedLinkError in <clinit>
        Path brokenInit = compileExternalZstdSources("broken-init", Map.of(
                "ZstdException.java", """
                        package com.github.luben.zstd;
                        public class ZstdException extends RuntimeException {
                            private final long code;
                            public ZstdException(long code, String msg) { super(msg); this.code = code; }
                            public long getErrorCode() { return code; }
                        }
                        """,
                "Zstd.java", """
                        package com.github.luben.zstd;
                        public final class Zstd {
                            static { if (true) throw new UnsatisfiedLinkError("simulated broken host zstd-jni"); }
                            public static byte[] compress(byte[] src, int level) { return src; }
                            public static byte[] decompress(byte[] src, int size) { return src; }
                            public static long decompressByteArray(byte[] dst, int dstOff, int dstSize, byte[] src, int srcOff, int srcSize) { return 0L; }
                            public static long getFrameContentSize(byte[] src) { return src.length; }
                            public static long getFrameContentSize(byte[] src, int off, int len) { return len; }
                            public static boolean isError(long code) { return code < 0; }
                        }
                        """));
        String out1 = runProbe(
                forkProbeWithExtraCp("auto-broken-external", false, brokenInit,
                        Files.createDirectories(tmp.resolve("work-broken-init"))),
                "auto-broken-external");
        assertTrue(out1.contains("PASS auto-broken-external"), out1);

        // Case 2: external Zstd lacks ZstdException.getErrorCode() — MUST be rejected BEFORE Zstd.<clinit> runs!
        Path missingErrorCode = compileExternalZstdSources("missing-errcode", Map.of(
                "ZstdException.java", """
                        package com.github.luben.zstd;
                        public class ZstdException extends RuntimeException {
                            public ZstdException(String msg) { super(msg); }
                        }
                        """,
                "Zstd.java", """
                        package com.github.luben.zstd;
                        public final class Zstd {
                            static {
                                System.setProperty("vss.test.prematureClinit", "true");
                                if (true) throw new UnsatisfiedLinkError("premature clinit");
                            }
                            public static byte[] compress(byte[] src, int level) { return src; }
                            public static byte[] decompress(byte[] src, int size) { return src; }
                            public static long decompressByteArray(byte[] dst, int dstOff, int dstSize, byte[] src, int srcOff, int srcSize) { return 0L; }
                            public static long getFrameContentSize(byte[] src) { return src.length; }
                            public static long getFrameContentSize(byte[] src, int off, int len) { return len; }
                            public static boolean isError(long code) { return code < 0; }
                        }
                        """));
        String out2 = runProbe(
                forkProbeWithExtraCp("no-premature-external-clinit", false, missingErrorCode,
                        Files.createDirectories(tmp.resolve("work-missing-errcode"))),
                "no-premature-external-clinit");
        assertTrue(out2.contains("PASS no-premature-external-clinit"), out2);

        // Case 3: external Zstd lacks slice getFrameContentSize(byte[], int, int) — rejected BEFORE Zstd.<clinit>!
        Path missingSliceMethod = compileExternalZstdSources("missing-slice", Map.of(
                "ZstdException.java", """
                        package com.github.luben.zstd;
                        public class ZstdException extends RuntimeException {
                            public long getErrorCode() { return 10L; }
                        }
                        """,
                "Zstd.java", """
                        package com.github.luben.zstd;
                        public final class Zstd {
                            static {
                                System.setProperty("vss.test.prematureClinit", "true");
                            }
                            public static byte[] compress(byte[] src, int level) { return src; }
                            public static byte[] decompress(byte[] src, int size) { return src; }
                            public static long decompressByteArray(byte[] dst, int dstOff, int dstSize, byte[] src, int srcOff, int srcSize) { return 0L; }
                            public static long getFrameContentSize(byte[] src) { return src.length; }
                            public static boolean isError(long code) { return code < 0; }
                        }
                        """));
        String out3 = runProbe(
                forkProbeWithExtraCp("no-premature-external-clinit", false, missingSliceMethod,
                        Files.createDirectories(tmp.resolve("work-missing-slice"))),
                "no-premature-external-clinit");
        assertTrue(out3.contains("PASS no-premature-external-clinit"), out3);

        // Case 4: external Zstd passes whole-array round-trip, but has broken offset-slice or missing corrupt ZstdException
        Path brokenSliceAndCorrupt = compileExternalZstdSources("broken-slice-probe", Map.of(
                "ZstdException.java", """
                        package com.github.luben.zstd;
                        public class ZstdException extends RuntimeException {
                            private final long code;
                            public ZstdException(long code, String msg) { super(msg); this.code = code; }
                            public long getErrorCode() { return code; }
                        }
                        """,
                "Zstd.java", """
                        package com.github.luben.zstd;
                        import java.util.Arrays;
                        public final class Zstd {
                            private static final int MAGIC = 0x5A535430;
                            public static byte[] compress(byte[] src, int level) {
                                byte[] out = new byte[src.length + 8];
                                out[0] = 0x5A; out[1] = 0x53; out[2] = 0x54; out[3] = 0x30;
                                out[4] = (byte) (src.length >>> 24);
                                out[5] = (byte) (src.length >>> 16);
                                out[6] = (byte) (src.length >>> 8);
                                out[7] = (byte) src.length;
                                System.arraycopy(src, 0, out, 8, src.length);
                                return out;
                            }
                            public static byte[] decompress(byte[] src, int size) {
                                // Buggy: returns silent zeros on corrupt frames instead of throwing ZstdException!
                                if (src.length < 8 || src[0] != 0x5A) return new byte[size];
                                return Arrays.copyOfRange(src, 8, 8 + size);
                            }
                            public static long decompressByteArray(byte[] dst, int dstOff, int dstSize, byte[] src, int srcOff, int srcSize) {
                                System.arraycopy(src, srcOff + 8, dst, dstOff, dstSize);
                                return dstSize;
                            }
                            public static long getFrameContentSize(byte[] src) {
                                return ((src[4] & 0xFF) << 24) | ((src[5] & 0xFF) << 16) | ((src[6] & 0xFF) << 8) | (src[7] & 0xFF);
                            }
                            public static long getFrameContentSize(byte[] src, int off, int len) {
                                // Buggy: ignores offset on slice!
                                return getFrameContentSize(src);
                            }
                            public static boolean isError(long code) { return code < 0; }
                        }
                        """));
        String out4 = runProbe(
                forkProbeWithExtraCp("auto-broken-external", false, brokenSliceAndCorrupt,
                        Files.createDirectories(tmp.resolve("work-broken-slice-probe"))),
                "auto-broken-external");
        assertTrue(out4.contains("PASS auto-broken-external"), out4);
    }

    @Test
    void lateLoadedExternalZstdIsRetriedOnExplicitConfigure() throws Exception {
        URL classesUrl = ZstdRuntime.class.getProtectionDomain().getCodeSource().getLocation();
        URL resourcesUrl = ZstdRuntimeProbe.resourcesLocation();
        String ambient = System.getProperty("lss.test.ambientZstd");
        assertNotNull(ambient, "lss.test.ambientZstd system property not set");
        URL ambientUrl = Path.of(ambient).toUri().toURL();

        final class MutableHostLoader extends URLClassLoader {
            MutableHostLoader(URL[] initialUrls) {
                super(initialUrls, ClassLoader.getPlatformClassLoader());
            }

            void addLateJar(URL url) {
                super.addURL(url);
            }
        }

        try (MutableHostLoader loader = new MutableHostLoader(new URL[]{classesUrl, resourcesUrl})) {
            Class<?> rtCls = Class.forName(ZstdRuntime.class.getName(), true, loader);
            Class<?> modeCls = Class.forName(ZstdRuntime.ProviderMode.class.getName(), true, loader);
            Object externalMode = Enum.valueOf(modeCls.asSubclass(Enum.class), "EXTERNAL");
            Method configure = rtCls.getMethod("configure", modeCls);
            Method status = rtCls.getMethod("status");

            // 1. Before external JAR is attached, EXTERNAL mode reports external-missing.
            configure.invoke(null, externalMode);
            Object stBefore = status.invoke(null);
            boolean availBefore = (boolean) stBefore.getClass().getMethod("available").invoke(stBefore);
            String sumBefore = (String) stBefore.getClass().getMethod("summary").invoke(stBefore);
            assertFalse(availBefore);
            assertEquals("external-missing [mode=EXTERNAL, bundled=disabled]", sumBefore);

            // 2. Attach external zstd-jni late, then re-invoke configure(EXTERNAL) — must re-probe and activate!
            loader.addLateJar(ambientUrl);
            configure.invoke(null, externalMode);
            Object stAfter = status.invoke(null);
            boolean availAfter = (boolean) stAfter.getClass().getMethod("available").invoke(stAfter);
            String sumAfter = (String) stAfter.getClass().getMethod("summary").invoke(stAfter);
            assertTrue(availAfter, "expected late-loaded external zstd-jni to be detected after explicit configure()");
            assertTrue(sumAfter.startsWith("external("), sumAfter);
            assertTrue(sumAfter.endsWith("[mode=EXTERNAL, bundled=disabled]"), sumAfter);
            assertFalse(sumAfter.contains("auto-disabled"), sumAfter);
        }
    }

    @Test
    void externalModeWithoutExternalDisablesBundledAndFallsBackCleanly() throws Exception {
        String out = runProbe(forkProbe("external-missing", false), "external-missing");
        assertTrue(out.contains("PASS external-missing"), out);
    }

    @Test
    void bundledModeCoexistsWithExternalZstdWithoutCollision() throws Exception {
        String out = runProbe(forkProbe("bundled-with-external", true), "bundled-with-external");
        assertTrue(out.contains("PASS bundled-with-external"), out);
    }

    @Test
    void disabledModeDisablesZstdEvenWhenExternalPresent() throws Exception {
        String out = runProbe(forkProbe("disabled-with-external", true), "disabled-with-external");
        assertTrue(out.contains("PASS disabled-with-external"), out);
    }

    @Test
    void tamperedCacheJarIsRejectedAndNeverOverwritten() throws Exception {
        // Direct extract() integrity check
        Path dir = ZstdRuntime.ensureTrustedDirectory(tmp.resolve("extract-check"));
        byte[] expected = {1, 2, 3, 4, 5};
        Path cached = ZstdRuntime.extract(dir, expected);
        assertEquals(cached, ZstdRuntime.extract(dir, expected));
        Files.write(cached, new byte[]{9, 8, 7, 6, 5});
        assertThrows(IOException.class, () -> ZstdRuntime.extract(dir, expected));
        assertArrayEquals(new byte[]{9, 8, 7, 6, 5}, Files.readAllBytes(cached));
        try (var files = Files.list(dir)) {
            assertFalse(files.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }

        // End-to-end forked probe with tampered .lss/zstd-runtime/zstd-jni-*.jar
        String out = runProbe(
                forkProbe("corrupt-cache", false, "-Djava.io.tmpdir=" + Files.createDirectories(tmp.resolve("corrupt-tmp"))),
                "corrupt-cache");
        assertTrue(out.contains("PASS corrupt-cache"), out);
    }

    @Test
    void symlinkAndUntrustedPermissionsAreRejectedFailClosed() throws Exception {
        // 1. Direct symlink checks (directory symlink, dangling symlink, and JAR symlink)
        Path realTargetDir = ZstdRuntime.ensureTrustedDirectory(tmp.resolve("real-target"));
        Path symlinkDir = tmp.resolve("symlink-cache");
        Files.createSymbolicLink(symlinkDir, realTargetDir);
        assertThrows(ZstdRuntime.CorruptCacheException.class, () -> ZstdRuntime.verifyTrustedDirectory(symlinkDir));
        assertThrows(ZstdRuntime.CorruptCacheException.class, () -> ZstdRuntime.ensureTrustedDirectory(symlinkDir));

        Path danglingSymlink = tmp.resolve("dangling-cache");
        Files.createSymbolicLink(danglingSymlink, tmp.resolve("does-not-exist"));
        assertThrows(ZstdRuntime.CorruptCacheException.class, () -> ZstdRuntime.ensureTrustedDirectory(danglingSymlink));

        Path trustedDir = ZstdRuntime.ensureTrustedDirectory(tmp.resolve("jar-symlink-check"));
        byte[] sampleBytes = {10, 20, 30, 40};
        String digest = ZstdRuntime.hash(sampleBytes);
        Path outsideFile = tmp.resolve("outside.jar");
        Files.write(outsideFile, sampleBytes);
        Path jarSymlink = trustedDir.resolve("zstd-jni-" + ZstdRuntime.VERSION + "-" + digest + ".jar");
        Files.createSymbolicLink(jarSymlink, outsideFile);
        assertThrows(ZstdRuntime.CorruptCacheException.class, () -> ZstdRuntime.extract(trustedDir, sampleBytes));

        // 2. Forked end-to-end check: symlinked .lss/zstd-runtime fails closed and NEVER falls back to tmpdir
        Path isolatedTmp1 = Files.createDirectories(tmp.resolve("symlink-isolated-tmp"));
        String symOut = runProbe(
                forkProbe("untrusted-cwd-symlink", false, "-Djava.io.tmpdir=" + isolatedTmp1),
                "untrusted-cwd-symlink");
        assertTrue(symOut.contains("PASS untrusted-cwd-symlink"), symOut);

        // 3. POSIX group/other writable checks on directory and file + legacy 0775 .lss upgrade + forked fail-closed checks
        if (Files.getFileStore(tmp).supportsFileAttributeView("posix")) {
            Path groupWritableDir = ZstdRuntime.ensureTrustedDirectory(tmp.resolve("group-writable-dir"));
            Files.setPosixFilePermissions(groupWritableDir, PosixFilePermissions.fromString("rwxrwxr-x"));
            var gwEx = assertThrows(ZstdRuntime.CorruptCacheException.class,
                    () -> ZstdRuntime.verifyTrustedDirectory(groupWritableDir));
            assertTrue(gwEx.getMessage().contains("chmod 700"), gwEx.getMessage());

            Path worldWritableFileDir = ZstdRuntime.ensureTrustedDirectory(tmp.resolve("world-writable-file-dir"));
            Path extracted = ZstdRuntime.extract(worldWritableFileDir, sampleBytes);
            Files.setPosixFilePermissions(extracted, PosixFilePermissions.fromString("rw-rw-rw-"));
            var wfEx = assertThrows(ZstdRuntime.CorruptCacheException.class,
                    () -> ZstdRuntime.extract(worldWritableFileDir, sampleBytes));
            assertTrue(wfEx.getMessage().contains("chmod 600"), wfEx.getMessage());

            Path isolatedTmp2 = Files.createDirectories(tmp.resolve("ww-isolated-tmp"));
            String wwOut = runProbe(
                    forkProbe("untrusted-cwd-world-writable", false, "-Djava.io.tmpdir=" + isolatedTmp2),
                    "untrusted-cwd-world-writable");
            assertTrue(wwOut.contains("PASS untrusted-cwd-world-writable"), wwOut);

            // Existing self-owned 0775 .lss (e.g. from Linux umask 0002) upgrades to 0700 cleanly:
            String upgradeOut = runProbe(forkProbe("legacy-0775-dot-lss-upgrade", false), "legacy-0775-dot-lss-upgrade");
            assertTrue(upgradeOut.contains("PASS legacy-0775-dot-lss-upgrade"), upgradeOut);

            // Existing 0777 .lss (OTHERS_WRITE) and 0775 zstd-runtime MUST still fail closed without tmpdir fallback:
            Path isolatedTmp3 = Files.createDirectories(tmp.resolve("dotlss-0777-tmp"));
            String dot777Out = runProbe(
                    forkProbe("untrusted-0777-dot-lss", false, "-Djava.io.tmpdir=" + isolatedTmp3),
                    "untrusted-0777-dot-lss");
            assertTrue(dot777Out.contains("PASS untrusted-0777-dot-lss"), dot777Out);

            Path isolatedTmp4 = Files.createDirectories(tmp.resolve("zstdrt-0775-tmp"));
            String rt775Out = runProbe(
                    forkProbe("untrusted-0775-zstd-runtime", false, "-Djava.io.tmpdir=" + isolatedTmp4),
                    "untrusted-0775-zstd-runtime");
            assertTrue(rt775Out.contains("PASS untrusted-0775-zstd-runtime"), rt775Out);
        }
    }

    @Test
    void symlinkedUnmanagedBaseParentAllowsPrivateManagedSubdirectory() throws Exception {
        Path realBase = Files.createDirectories(tmp.resolve("real-unmanaged-base"));
        Path symlinkBase = tmp.resolve("symlink-unmanaged-base");
        Files.createSymbolicLink(symlinkBase, realBase);
        Path cacheUnderSymlinkParent = symlinkBase.resolve("managed-zstd-cache");

        // 1st run: managed-zstd-cache does not exist yet beneath symlinked unmanaged parent
        String firstRun = runProbe(
                forkProbe("custom-cache-dir", false, "-D" + ZstdRuntime.PROP_VSS_CACHE_DIR + "=" + cacheUnderSymlinkParent),
                "custom-cache-dir");
        assertTrue(firstRun.contains("PASS custom-cache-dir"), firstRun);
        assertTrue(Files.isDirectory(realBase.resolve("managed-zstd-cache"), LinkOption.NOFOLLOW_LINKS));

        // 2nd run: warm cache reuse beneath symlinked unmanaged parent
        String secondRun = runProbe(
                forkProbe("custom-cache-dir", false, "-D" + ZstdRuntime.PROP_VSS_CACHE_DIR + "=" + cacheUnderSymlinkParent),
                "custom-cache-dir");
        assertTrue(secondRun.contains("PASS custom-cache-dir"), secondRun);
    }

    @Test
    void dualClassLoaderPrivateZstdBridgeReloadUsesIsolatedNativeCopy() throws Exception {
        String out = runProbe(forkProbe("dual-classloader-bridge-reload", false), "dual-classloader-bridge-reload");
        assertTrue(out.contains("PASS dual-classloader-bridge-reload"), out);
    }

    @Test
    void concurrentProviderModeFlipsNeverTearSingleYBandDecode() throws Exception {
        var previous = ZstdRuntime.effectiveMode();
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger zstdDecoded = new AtomicInteger();
        AtomicInteger unavailableThrown = new AtomicInteger();
        try {
            ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
            assertTrue(ZstdRuntime.available());
            V22Codec.ColumnPayload cp = ZstdRuntimeProbe.sampleCompressibleColumn(9, -4);
            V22Codec.EncodedBlob zstdBlob = V22Codec.encodeDelta(cp, 3);
            assertEquals(V22Codec.CODEC_ZSTD, zstdBlob.codec());

            Thread flipper = new Thread(() -> {
                while (!stop.get()) {
                    ZstdRuntime.configure(ZstdRuntime.ProviderMode.DISABLED);
                    Thread.onSpinWait();
                    ZstdRuntime.configure(ZstdRuntime.ProviderMode.BUNDLED);
                    Thread.onSpinWait();
                }
            }, "v22-zstd-flipper");
            flipper.start();

            List<Thread> workers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                Thread worker = new Thread(() -> {
                    for (int i = 0; i < 300 && failure.get() == null; i++) {
                        try {
                            V22Codec.BlobHeader vh = V22Codec.peekHeader(zstdBlob.wireBytes());
                            assertEquals(zstdBlob.hash64(), vh.hash64());
                            V22Codec.ColumnPayload dec = V22Codec.decodeDelta(zstdBlob.wireBytes(), zstdBlob.hash64());
                            assertEquals(9, dec.chunkX());
                            assertEquals(-4, dec.chunkZ());
                            zstdDecoded.incrementAndGet();
                        } catch (V22Codec.ZstdUnavailableWireException unavailable) {
                            unavailableThrown.incrementAndGet();
                        } catch (Throwable unexpected) {
                            failure.compareAndSet(null, unexpected);
                            return;
                        }
                        try {
                            V22Codec.EncodedBlob enc = V22Codec.encodeDelta(cp, 3);
                            assertTrue(enc.codec() == V22Codec.CODEC_ZSTD || enc.codec() == V22Codec.CODEC_RAW);
                        } catch (Throwable unexpected) {
                            failure.compareAndSet(null, unexpected);
                            return;
                        }
                    }
                }, "v22-zstd-worker-" + w);
                workers.add(worker);
                worker.start();
            }
            for (Thread worker : workers) {
                worker.join(15_000);
            }
            stop.set(true);
            flipper.join(5_000);

            if (failure.get() != null) {
                fail("Concurrent provider flip tore V22 decode/encode", failure.get());
            }
            assertEquals(4 * 300, zstdDecoded.get() + unavailableThrown.get());
        } finally {
            stop.set(true);
            ZstdRuntime.configure(previous);
            // Clean up any in-process .lss directory created during this test.
            Path dotLss = Path.of(".lss");
            if (Files.exists(dotLss, LinkOption.NOFOLLOW_LINKS)) {
                try (var walk = Files.walk(dotLss)) {
                    for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            p.toFile().deleteOnExit();
                        }
                    }
                }
            }
        }
    }

    @Test
    void pinnedStoreCodecSurvivesTransitionToDisabled() throws Exception {
        String out = runProbe(forkProbe("pinned-store-codec", false), "pinned-store-codec");
        assertTrue(out.contains("PASS pinned-store-codec"), out);
    }

    @Test
    void customCacheDirPropertyOverridesDefaultLocation() throws Exception {
        Path customCache = tmp.resolve("custom-zstd-cache");
        String out = runProbe(
                forkProbe("custom-cache-dir", false, "-D" + ZstdRuntime.PROP_VSS_CACHE_DIR + "=" + customCache),
                "custom-cache-dir");
        assertTrue(out.contains("PASS custom-cache-dir"), out);
    }

    @Test
    void readOnlyWorkingDirFallsBackToTmpdir() throws Exception {
        Path roWorkDir = Files.createDirectories(tmp.resolve("ro-cwd"));
        Path isolatedTmp = Files.createDirectories(tmp.resolve("isolated-tmp"));
        boolean posix = Files.getFileStore(roWorkDir).supportsFileAttributeView("posix");
        Assumptions.assumeTrue(posix, "POSIX file permissions required for read-only CWD test");
        Files.setPosixFilePermissions(roWorkDir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            Assumptions.assumeFalse(Files.isWritable(roWorkDir),
                    "0555 directory remains writable (likely running as root)");
            String out = runProbe(
                    forkProbeWithExtraCp("readonly-cwd-fallback", false, null, roWorkDir,
                            "-Djava.io.tmpdir=" + isolatedTmp),
                    "readonly-cwd-fallback");
            assertTrue(out.contains("PASS readonly-cwd-fallback"), out);
        } finally {
            Files.setPosixFilePermissions(roWorkDir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void systemPropertyOverrideCachedAtStartupIgnoresConfigureFlip() throws Exception {
        String out = runProbe(
                forkProbe("sysprop-override", true, "-D" + ZstdRuntime.PROP_VSS_PROVIDER + "=BUNDLED"),
                "sysprop-override");
        assertTrue(out.contains("PASS sysprop-override"), out);
    }

    @Test
    void providerModeParserYamlReloadResetAndYamlCommentWork() throws Exception {
        assertEquals(ZstdRuntime.ProviderMode.AUTO, ZstdRuntime.ProviderMode.parse("auto", ZstdRuntime.ProviderMode.DISABLED));
        assertEquals(ZstdRuntime.ProviderMode.EXTERNAL, ZstdRuntime.ProviderMode.parse("system", ZstdRuntime.ProviderMode.AUTO));
        assertEquals(ZstdRuntime.ProviderMode.BUNDLED, ZstdRuntime.ProviderMode.parse("private", ZstdRuntime.ProviderMode.AUTO));
        assertEquals(ZstdRuntime.ProviderMode.DISABLED, ZstdRuntime.ProviderMode.parse("off", ZstdRuntime.ProviderMode.AUTO));
        assertEquals(ZstdRuntime.ProviderMode.DISABLED, ZstdRuntime.ProviderMode.parse("disable", ZstdRuntime.ProviderMode.AUTO));
        assertEquals(ZstdRuntime.ProviderMode.EXTERNAL, ZstdRuntime.ProviderMode.parse("INVALID_TYPO", ZstdRuntime.ProviderMode.EXTERNAL));

        Path yaml = tmp.resolve("vss-mctg-server.yaml");
        Files.writeString(yaml, "enabled: true\nzstd_provider: \"DISABLED\"\n");
        ZstdRuntime.configureFromYamlFileIfPresent(yaml);
        assertEquals(ZstdRuntime.ProviderMode.DISABLED, ZstdRuntime.effectiveMode());

        // Removing zstd_provider from YAML on reload MUST reset configured mode back to AUTO!
        Files.writeString(yaml, "enabled: true\n");
        ZstdRuntime.configureFromYamlFileIfPresent(yaml);
        assertEquals(ZstdRuntime.ProviderMode.AUTO, ZstdRuntime.effectiveMode());

        // Generated MctgSubServerConfig YAML must document LOD store & inbound Zstd band impacts of DISABLED.
        final class TestSubCfg extends MctgSubServerConfig {
            @Override
            public String toYaml() {
                StringBuilder sb = new StringBuilder();
                appendBaseYaml(sb);
                return sb.toString();
            }
        }
        String renderedYaml = new TestSubCfg().toYaml();
        assertTrue(renderedYaml.contains("disables new SQLite LOD stores"), renderedYaml);
        assertTrue(renderedYaml.contains("inbound Zstd bands"), renderedYaml);

        System.setProperty(ZstdRuntime.PROP_VSS_PROVIDER, "BUNDLED");
        ZstdRuntime.resetResolutionForTest();
        assertEquals(ZstdRuntime.ProviderMode.BUNDLED, ZstdRuntime.effectiveMode());
    }
}
