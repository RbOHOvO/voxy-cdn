package dev.vox.lss.zstd;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdException;
import com.github.luben.zstd.util.Native;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Defined from opaque bytes by {@code ZstdRuntime}'s private isolated loader;
 * never placed on the host classpath or JPMS module layer.
 *
 * <p>Must compile to a single {@code PrivateZstdBridge.class} file (no nested/anonymous/lambda
 * classes or enum switches), because {@code gradle/zstd-runtime.gradle} embeds only that single class file.
 */
public final class PrivateZstdBridge {
    private static final String LIB_VERSION = "1.5.7-3";
    private static volatile UserPrincipal cachedProcessOwner;

    private PrivateZstdBridge() {}

    public static String initialize(File nativeDir) throws Exception {
        String os = detectOs();
        String arch = detectArch(os);
        String ext = detectExtension(os);
        String resourcePath = "/" + os + "/" + arch + "/libzstd-jni-" + LIB_VERSION + "." + ext;

        byte[] nativeBytes;
        try (InputStream in = PrivateZstdBridge.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new UnsatisfiedLinkError(
                        "Unsupported OS/arch for bundled private Zstd (missing capsule resource " + resourcePath + ")");
            }
            nativeBytes = in.readAllBytes();
        }

        Path dir = nativeDir != null
                ? nativeDir.toPath().toAbsolutePath().normalize()
                : Path.of(System.getProperty("java.io.tmpdir", "."),
                        "vss-zstd-runtime-" + sanitizedUserToken(), "natives")
                        .toAbsolutePath().normalize();
        Path realDir = ensureTrustedDirectoryHierarchy(dir);

        String digest = sha256Hex(nativeBytes);
        Path target = realDir.resolve(os + "-" + arch + "-" + digest + "." + ext);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            boolean posix = Files.getFileAttributeView(realDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null;
            Path staged = posix
                    ? Files.createTempFile(realDir, ".zstd-native-", ".tmp",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                    : Files.createTempFile(realDir, ".zstd-native-", ".tmp");
            try {
                if (posix) {
                    Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rwx------"));
                } else {
                    restrictWindowsAcl(staged, false);
                    staged.toFile().setReadable(true, true);
                    staged.toFile().setExecutable(true, true);
                }
                Files.write(staged, nativeBytes);
                try {
                    Files.move(staged, target);
                } catch (FileAlreadyExistsException | AccessDeniedException raced) {
                    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw raced;
                    }
                }
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        Path verifiedTarget = verifyTrustedNativeFile(realDir, target, nativeBytes.length, digest);

        // Load directly into this PrivateLoader and mark Native as loaded so Native.load(File)
        // never reads global -DZstdNativePath / OSGi hooks or leaks temp .dll files on Windows.
        // If another live classloader in the same JVM (e.g. plugin hot-reload before GC) still
        // holds the canonical content-addressed path, extract an isolated 0700 per-loader copy.
        try {
            System.load(verifiedTarget.toString());
        } catch (UnsatisfiedLinkError conflict) {
            if (!isAlreadyLoadedInAnotherClassLoader(conflict)) {
                throw conflict;
            }
            Path perLoader = extractIsolatedPerLoaderNative(realDir, os, arch, ext, nativeBytes, digest);
            System.load(perLoader.toString());
        }
        Native.assumeLoaded();

        byte[] probe = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 0};
        byte[] compressed = Zstd.compress(probe, 1);
        byte[] back = Zstd.decompress(compressed, probe.length);
        if (!Arrays.equals(probe, back)) {
            throw new IllegalStateException("Private Zstd round-trip probe mismatch");
        }
        Package pkg = Zstd.class.getPackage();
        String ver = pkg != null ? pkg.getImplementationVersion() : null;
        return (ver != null && !ver.isBlank()) ? ver : LIB_VERSION;
    }

    private static boolean isAlreadyLoadedInAnotherClassLoader(UnsatisfiedLinkError err) {
        String msg = err.getMessage();
        if (msg == null) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("already loaded in another classloader")
                || (lower.contains("already loaded") && lower.contains("classloader"));
    }

    private static Path extractIsolatedPerLoaderNative(
            Path realDir, String os, String arch, String ext, byte[] nativeBytes, String digest) throws Exception {
        boolean posix = Files.getFileAttributeView(realDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null;
        String prefix = os + "-" + arch + "-" + digest.substring(0, 16) + "-";
        String suffix = "." + ext;
        Path copy = posix
                ? Files.createTempFile(realDir, prefix, suffix,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                : Files.createTempFile(realDir, prefix, suffix);
        boolean keep = false;
        try {
            if (posix) {
                Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rwx------"));
            } else {
                restrictWindowsAcl(copy, false);
                copy.toFile().setReadable(true, true);
                copy.toFile().setExecutable(true, true);
            }
            Files.write(copy, nativeBytes);
            Path verified = verifyTrustedNativeFile(realDir, copy, nativeBytes.length, digest);
            verified.toFile().deleteOnExit();
            keep = true;
            return verified;
        } finally {
            if (!keep) {
                Files.deleteIfExists(copy);
            }
        }
    }

    private static Path ensureTrustedDirectoryHierarchy(Path dir) throws IOException {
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
            throw new IOException("Unable to locate existing ancestor for private Zstd native directory: " + abs);
        }
        // Canonicalize the existing unmanaged base ancestor (e.g. macOS /tmp -> /private/tmp or a
        // symlinked server root), then strictly enforce NOFOLLOW_LINKS on every managed child below it.
        Path realCur = cur.toRealPath();
        if (!Files.isDirectory(realCur)) {
            throw new IOException("untrusted private Zstd native ancestor is not a directory: " + cur);
        }
        for (int i = missingParts.size() - 1; i >= 0; i--) {
            realCur = ensureTrustedSingleDirectory(realCur.resolve(missingParts.get(i)));
        }
        return realCur;
    }

    private static Path ensureTrustedSingleDirectory(Path dir) throws IOException {
        Path abs = dir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(abs)) {
            throw new IOException("untrusted private Zstd native directory symlink: " + abs);
        }
        Path parent = abs.getParent();
        Path realParent = parent != null ? parent.toRealPath() : null;
        if (realParent != null && !Files.isDirectory(realParent)) {
            throw new IOException("untrusted private Zstd native parent is not a directory: " + parent);
        }
        Path candidate = realParent != null ? realParent.resolve(abs.getFileName()) : abs;
        if (Files.isSymbolicLink(candidate)) {
            throw new IOException("untrusted private Zstd native directory symlink: " + abs);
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

    private static Path verifyTrustedDirectory(Path dir) throws IOException {
        Path abs = dir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(abs)) {
            throw new IOException("untrusted private Zstd native directory symlink: " + abs);
        }
        Path parent = abs.getParent();
        Path canonicalCandidate = parent != null ? parent.toRealPath().resolve(abs.getFileName()) : abs;
        if (Files.isSymbolicLink(canonicalCandidate)) {
            throw new IOException("untrusted private Zstd native directory symlink: " + abs);
        }
        BasicFileAttributes basic = Files.readAttributes(
                canonicalCandidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!basic.isDirectory() || basic.isSymbolicLink() || basic.isOther()) {
            throw new IOException("untrusted private Zstd native directory (not a regular directory): " + abs);
        }
        Path realDir;
        try {
            realDir = canonicalCandidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException linkOrReparse) {
            throw new IOException("untrusted private Zstd native link or reparse directory: " + abs, linkOrReparse);
        }
        if (Files.isSymbolicLink(realDir)) {
            throw new IOException("untrusted private Zstd native directory symlink: " + abs);
        }
        PosixFileAttributeView posixView = Files.getFileAttributeView(
                realDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posixView != null) {
            PosixFileAttributes posix = posixView.readAttributes();
            if (!posix.isDirectory() || posix.isSymbolicLink() || posix.isOther()) {
                throw new IOException("untrusted private Zstd native directory (not a regular directory): " + abs);
            }
            UserPrincipal expectedOwner = currentProcessOwner();
            if (!posix.owner().equals(expectedOwner)) {
                throw new IOException("untrusted private Zstd native directory owner ("
                        + posix.owner() + " != " + expectedOwner + "): " + abs);
            }
            Set<PosixFilePermission> perms = posix.permissions();
            if (perms.contains(PosixFilePermission.GROUP_WRITE)
                    || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IOException("untrusted private Zstd writable native directory permissions ("
                        + PosixFilePermissions.toString(perms) + "); run 'chmod 700 " + abs + "'");
            }
        } else {
            BasicFileAttributes realBasic = Files.readAttributes(
                    realDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!realBasic.isDirectory() || realBasic.isSymbolicLink() || realBasic.isOther()) {
                throw new IOException("untrusted private Zstd native directory (not a regular directory): " + abs);
            }
            verifyWindowsOwnerAndAcl(realDir, abs);
        }
        return realDir;
    }

    private static Path verifyTrustedNativeFile(
            Path trustedDir, Path file, int expectedLength, String expectedSha256) throws Exception {
        Path realDir = verifyTrustedDirectory(trustedDir);
        if (Files.isSymbolicLink(file)) {
            throw new IOException("untrusted private Zstd native file symlink: " + file);
        }
        Path canonicalCandidate = realDir.resolve(file.getFileName());
        if (Files.isSymbolicLink(canonicalCandidate)) {
            throw new IOException("untrusted private Zstd native file symlink: " + file);
        }
        BasicFileAttributes basic;
        try {
            basic = Files.readAttributes(canonicalCandidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new IOException("untrusted private Zstd unreadable native file: " + file, e);
        }
        if (!basic.isRegularFile() || basic.isSymbolicLink() || basic.isOther()) {
            throw new IOException("untrusted private Zstd native file (not a regular file): " + file);
        }
        Path realFile;
        try {
            realFile = canonicalCandidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException linkOrReparse) {
            throw new IOException("untrusted private Zstd native file link or reparse point: " + file, linkOrReparse);
        }
        if (Files.isSymbolicLink(realFile) || !realDir.equals(realFile.getParent())) {
            throw new IOException("untrusted private Zstd native file escaped directory: " + file);
        }
        PosixFileAttributeView posixView = Files.getFileAttributeView(
                realFile, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posixView != null) {
            PosixFileAttributes posix = posixView.readAttributes();
            if (!posix.isRegularFile() || posix.isSymbolicLink() || posix.isOther()) {
                throw new IOException("untrusted private Zstd native file (not a regular file): " + file);
            }
            UserPrincipal expectedOwner = currentProcessOwner();
            if (!posix.owner().equals(expectedOwner)) {
                throw new IOException("untrusted private Zstd native file owner ("
                        + posix.owner() + " != " + expectedOwner + "): " + file);
            }
            Set<PosixFilePermission> perms = posix.permissions();
            if (perms.contains(PosixFilePermission.GROUP_WRITE)
                    || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IOException("untrusted private Zstd writable native file permissions ("
                        + PosixFilePermissions.toString(perms) + "); run 'chmod 700 " + file + "'");
            }
        } else {
            BasicFileAttributes realBasic = Files.readAttributes(
                    realFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!realBasic.isRegularFile() || realBasic.isSymbolicLink() || realBasic.isOther()) {
                throw new IOException("untrusted private Zstd native file (not a regular file): " + file);
            }
            verifyWindowsOwnerAndAcl(realFile, file);
        }
        if (basic.size() != expectedLength) {
            throw new IOException("corrupt private Zstd native cache file size: " + file);
        }
        byte[] actualBytes;
        try (InputStream in = Files.newInputStream(realFile, LinkOption.NOFOLLOW_LINKS)) {
            actualBytes = in.readAllBytes();
        }
        if (actualBytes.length != expectedLength || !sha256Hex(actualBytes).equals(expectedSha256)) {
            throw new IOException("corrupt private Zstd native cache file: " + file);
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
            throw new IOException("untrusted private Zstd native cache: missing POSIX or ACL attribute view on " + reportedPath);
        }
        UserPrincipal expected = currentProcessOwner();
        UserPrincipal actual = aclView.getOwner();
        if (expected == null || actual == null || !actual.equals(expected)) {
            throw new IOException("untrusted private Zstd native owner ("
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
                throw new IOException("untrusted private Zstd writable native ACL entry for '"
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

    private static synchronized UserPrincipal currentProcessOwner() throws IOException {
        UserPrincipal cur = cachedProcessOwner;
        if (cur != null) return cur;
        Path probe = null;
        try {
            probe = Files.createTempFile("vss-zstd-native-owner-", ".probe");
            cur = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Fall back to user.name lookup below.
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException ignored) {}
            }
        }
        if (cur == null) {
            String userName = System.getProperty("user.name");
            if (userName != null && !userName.isBlank()) {
                cur = FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(userName);
            }
        }
        if (cur == null) {
            throw new IOException("untrusted private Zstd native cache: unable to resolve current process owner");
        }
        cachedProcessOwner = cur;
        return cur;
    }

    private static String sanitizedUserToken() {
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
        return sb.length() == 0 ? "unknown" : sb.toString();
    }

    private static String detectOs() {
        String raw = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).replace(' ', '_');
        if (raw.startsWith("win")) return "win";
        if (raw.startsWith("mac") || raw.contains("darwin") || raw.contains("os_x")) return "darwin";
        if (raw.startsWith("linux")) return "linux";
        throw new UnsatisfiedLinkError("Unsupported OS for bundled private Zstd: " + raw);
    }

    private static String detectArch(String os) {
        String raw = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if ("amd64".equals(raw) || "x86_64".equals(raw) || "x64".equals(raw)) {
            return "darwin".equals(os) ? "x86_64" : "amd64";
        }
        if ("aarch64".equals(raw) || "arm64".equals(raw)) {
            return "aarch64";
        }
        throw new UnsatisfiedLinkError("Unsupported architecture for bundled private Zstd: " + raw);
    }

    private static String detectExtension(String os) {
        if ("darwin".equals(os)) return "dylib";
        if ("win".equals(os)) return "dll";
        return "so";
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    public static byte[] compress(byte[] src, int level) {
        return Zstd.compress(src, level);
    }

    public static byte[] decompress(byte[] src, int originalSize) {
        return Zstd.decompress(src, originalSize);
    }

    public static long decompressByteArray(byte[] dst, int dstOffset, int dstSize,
                                           byte[] src, int srcOffset, int srcSize) {
        return Zstd.decompressByteArray(dst, dstOffset, dstSize, src, srcOffset, srcSize);
    }

    public static long getFrameContentSize(byte[] src) {
        return Zstd.getFrameContentSize(src);
    }

    public static long getFrameContentSizeSlice(byte[] src, int offset, int length) {
        return Zstd.getFrameContentSize(src, offset, length);
    }

    public static boolean isError(long code) {
        return Zstd.isError(code);
    }

    public static long extractErrorCode(Throwable t) {
        if (t instanceof ZstdException ze) {
            return ze.getErrorCode();
        }
        return Long.MIN_VALUE;
    }
}
