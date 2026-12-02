package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Best-effort, zero-compile-dependency per-thread CPU core affinity binder for background LOD
 * disk-read, encoding, and terrain-generation worker pools.
 *
 * <p>Hardened design guarantees:
 * <ul>
 *   <li><b>Pure Java 21 / zero compile-time JNA dependency</b>: resolves JNA ({@code com.sun.jna.*})
 *       exclusively by reflection at runtime and degrades gracefully to an unbound no-op if JNA
 *       is absent, if running on macOS, or if seccomp / OS policy denies the syscall;</li>
 *   <li><b>Strict thread-local pinning ONLY</b>: on Linux invokes {@code libc.sched_setaffinity(0, 128, cpuSet)}
 *       ({@code pid=0} pins ONLY the calling OS thread, NEVER the server process); on Windows invokes
 *       {@code kernel32.SetThreadAffinityMask(GetCurrentThread(), mask)} for logical cores {@code 0..63};</li>
 *   <li><b>Container / Docker cpuset safety</b>: on Linux reads {@code /proc/self/status}
 *       {@code Cpus_allowed_list} and intersects requested cores with container-permitted cores so
 *       Docker {@code --cpuset-cpus} constraints never fail with {@code EINVAL}.</li>
 * </ul>
 */
public final class CpuAffinityBinder {
    public static final int MAX_CORE_ID = 1023;
    public static final int LINUX_CPU_SET_BYTES = 128; // 1024 bits
    private static final Path PROC_SELF_STATUS = Path.of("/proc/self/status");

    private CpuAffinityBinder() {}

    /**
     * Outcome of attempting to pin the calling OS thread to a set of logical CPU cores.
     */
    public record BindingResult(
            boolean bound,
            int[] requestedCores,
            int[] effectiveCores,
            String detail
    ) {
        public BindingResult {
            requestedCores = requestedCores == null ? new int[0] : requestedCores.clone();
            effectiveCores = effectiveCores == null ? new int[0] : effectiveCores.clone();
            detail = detail == null ? "" : detail;
        }

        @Override
        public int[] requestedCores() {
            return requestedCores.clone();
        }

        @Override
        public int[] effectiveCores() {
            return effectiveCores.clone();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof BindingResult other)) return false;
            return bound == other.bound
                    && Arrays.equals(requestedCores, other.requestedCores)
                    && Arrays.equals(effectiveCores, other.effectiveCores)
                    && Objects.equals(detail, other.detail);
        }

        @Override
        public int hashCode() {
            int r = Boolean.hashCode(bound);
            r = 31 * r + Arrays.hashCode(requestedCores);
            r = 31 * r + Arrays.hashCode(effectiveCores);
            r = 31 * r + Objects.hashCode(detail);
            return r;
        }

        @Override
        public String toString() {
            return "BindingResult[bound=" + bound
                    + ", requested=" + formatCores(requestedCores)
                    + ", effective=" + formatCores(effectiveCores)
                    + ", detail=" + detail + "]";
        }
    }

    /** Formats a compact status token ({@code "auto"}, {@code "0-3"}, or {@code "0-3(unbound)"}). */
    public static String formatBindingBrief(BindingResult res) {
        if (res == null) return "auto";
        if (res.bound && res.effectiveCores.length > 0) {
            return formatCores(res.effectiveCores);
        }
        if (res.requestedCores.length > 0) {
            return formatCores(res.requestedCores) + "(unbound)";
        }
        return "auto";
    }

    /**
     * Parses a user-facing logical CPU core specification such as {@code "16-19"},
     * {@code "16,18,20-23"}, or {@code ""}/{@code "auto"}/{@code "none"} (unbound).
     *
     * <p>Invalid, negative, reversed, or {@code > 1023} tokens are logged as warnings and ignored.
     * Returns a sorted, deduplicated array of logical core IDs (empty array = unbound).
     */
    public static int[] parseCoreSpec(String spec) {
        if (spec == null) {
            return new int[0];
        }
        String trimmed = spec.trim();
        if (trimmed.isEmpty()
                || "auto".equalsIgnoreCase(trimmed)
                || "none".equalsIgnoreCase(trimmed)) {
            return new int[0];
        }
        return parseCoreTokens(trimmed, true);
    }

    /**
     * Parses either a raw Linux CPU list string (e.g. {@code "0-3,8,10-11"}) or the full contents
     * of {@code /proc/self/status} containing a {@code Cpus_allowed_list:} line.
     *
     * <p>Returns a sorted, deduplicated array of logical core IDs in {@code [0, 1023]}.
     */
    public static int[] parseLinuxCpuList(String text) {
        if (text == null || text.isBlank()) {
            return new int[0];
        }
        String listText = text;
        if (text.indexOf('\n') >= 0 || text.indexOf(':') >= 0) {
            String extracted = null;
            for (String rawLine : text.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.regionMatches(true, 0, "Cpus_allowed_list:", 0, "Cpus_allowed_list:".length())) {
                    extracted = line.substring("Cpus_allowed_list:".length()).trim();
                    break;
                }
            }
            if (extracted == null) {
                return new int[0];
            }
            listText = extracted;
        }
        if (listText.isBlank()) {
            return new int[0];
        }
        return parseCoreTokens(listText, false);
    }

    /**
     * Computes the sorted, deduplicated intersection of {@code requested} and {@code allowed} core IDs.
     */
    public static int[] intersectCores(int[] requested, int[] allowed) {
        if (requested == null || requested.length == 0 || allowed == null || allowed.length == 0) {
            return new int[0];
        }
        int[] reqSorted = normalizeCores(requested);
        int[] allowSorted = normalizeCores(allowed);
        int[] buf = new int[Math.min(reqSorted.length, allowSorted.length)];
        int i = 0, j = 0, n = 0;
        while (i < reqSorted.length && j < allowSorted.length) {
            int a = reqSorted[i];
            int b = allowSorted[j];
            if (a == b) {
                buf[n++] = a;
                i++;
                j++;
            } else if (a < b) {
                i++;
            } else {
                j++;
            }
        }
        return n == buf.length ? buf : Arrays.copyOf(buf, n);
    }

    /**
     * Formats an array of logical CPU core IDs into compact range notation (e.g. {@code "16-19"},
     * {@code "16,18,20-23"}), or {@code "auto"} when empty/null.
     */
    public static String formatCores(int[] cores) {
        if (cores == null || cores.length == 0) {
            return "auto";
        }
        int[] sorted = normalizeCores(cores);
        if (sorted.length == 0) {
            return "auto";
        }
        StringBuilder sb = new StringBuilder(sorted.length * 3);
        int rangeStart = sorted[0];
        int prev = sorted[0];
        for (int i = 1; i < sorted.length; i++) {
            int cur = sorted[i];
            if (cur == prev + 1) {
                prev = cur;
            } else {
                appendRange(sb, rangeStart, prev);
                rangeStart = cur;
                prev = cur;
            }
        }
        appendRange(sb, rangeStart, prev);
        return sb.toString();
    }

    /**
     * Attempts to pin ONLY the calling OS thread to {@code requestedCores}.
     * Never throws; always returns a structured {@link BindingResult}.
     */
    public static BindingResult bindCurrentThread(int[] requestedCores) {
        int[] requested = normalizeCores(requestedCores);
        if (requested.length == 0) {
            return new BindingResult(false, new int[0], new int[0], "unbound (auto)");
        }
        String osName = System.getProperty("os.name", "");
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            return bindLinuxCurrentThread(requested);
        }
        if (os.contains("win")) {
            return bindWindowsCurrentThread(requested);
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return new BindingResult(false, requested, new int[0],
                    "macOS does not support strict per-core thread affinity; running unbound");
        }
        return new BindingResult(false, requested, new int[0],
                "Unsupported OS (" + osName + ") for per-core thread affinity; running unbound");
    }

    /**
     * Creates a {@link ThreadFactory} whose worker threads attempt to pin themselves to
     * {@code coreSpec} immediately upon startup before running their task.
     *
     * @param threadNamePrefix     prefix for thread names (e.g. {@code "vss-mctg-lod-disk-read"})
     * @param coreSpec             CPU core specification ({@code ""}, {@code "auto"}, {@code "16-19"}, etc.)
     * @param threadPriority       Java thread priority, clamped to {@code [MIN_PRIORITY, MAX_PRIORITY]}
     * @param daemon               whether created threads are daemon threads
     * @param firstBindingCallback optional callback invoked once on the first worker thread start
     */
    public static ThreadFactory newPinnedThreadFactory(
            String threadNamePrefix,
            String coreSpec,
            int threadPriority,
            boolean daemon,
            Consumer<BindingResult> firstBindingCallback) {
        String prefix = (threadNamePrefix == null || threadNamePrefix.isBlank())
                ? "vss-mctg-worker"
                : threadNamePrefix;
        String sep = prefix.endsWith("-") ? "" : "-";
        int[] parsedCores = parseCoreSpec(coreSpec);
        int clampedPriority = Math.clamp(threadPriority, Thread.MIN_PRIORITY, Thread.MAX_PRIORITY);
        AtomicInteger seq = new AtomicInteger(1);
        AtomicBoolean reported = new AtomicBoolean(false);

        return runnable -> {
            Runnable wrapped = () -> {
                BindingResult result = bindCurrentThread(parsedCores);
                if (firstBindingCallback != null && reported.compareAndSet(false, true)) {
                    try {
                        firstBindingCallback.accept(result);
                    } catch (Throwable ignored) {
                        // Never allow diagnostic callback failure to abort a worker thread.
                    }
                }
                if (runnable != null) {
                    runnable.run();
                }
            };
            Thread t = new Thread(wrapped, prefix + sep + seq.getAndIncrement());
            t.setDaemon(daemon);
            t.setPriority(clampedPriority);
            return t;
        };
    }

    private static BindingResult bindLinuxCurrentThread(int[] requested) {
        int[] effective = requested;
        int[] allowed = readLinuxAllowedCores();
        if (allowed != null && allowed.length > 0) {
            effective = intersectCores(requested, allowed);
            if (effective.length == 0) {
                return new BindingResult(false, requested, new int[0],
                        "No requested cores [" + formatCores(requested)
                                + "] overlap container/OS Cpus_allowed_list [" + formatCores(allowed)
                                + "]; running unbound");
            }
        }

        JnaHandles jna = JnaHolder.HANDLES;
        if (jna == null) {
            return new BindingResult(false, requested, effective,
                    "JNA not available on classpath (" + JnaHolder.INIT_ERROR + "); running unbound");
        }
        try {
            byte[] cpuSetBytes = buildLinuxCpuSetBytes(effective, jna.nativeLongSize);
            Object mem = jna.memoryCtor.newInstance((long) LINUX_CPU_SET_BYTES);
            try {
                jna.memoryWrite.invoke(mem, 0L, cpuSetBytes, 0, LINUX_CPU_SET_BYTES);
                Object sizeArg = jna.nativeLongCtor.newInstance((long) LINUX_CPU_SET_BYTES);
                Object libc = jna.getInstance.invoke(null, "c");
                Object fn = jna.getFunction.invoke(libc, "sched_setaffinity");
                // pid=0 strictly targets ONLY the calling OS thread, never the whole process!
                int rc = (Integer) jna.invokeInt.invoke(fn, new Object[]{new Object[]{0, sizeArg, mem}});
                if (rc == 0) {
                    String note = effective.length < requested.length
                            ? "Pinned Linux thread via sched_setaffinity to [" + formatCores(effective)
                                    + "] (intersected with Cpus_allowed_list)"
                            : "Pinned Linux thread via sched_setaffinity to [" + formatCores(effective) + "]";
                    return new BindingResult(true, requested, effective, note);
                }
                int errno = invokeLastError(jna);
                return new BindingResult(false, requested, effective,
                        "Linux sched_setaffinity(0, 128, mask) failed (rc=" + rc + ", errno=" + errno
                                + "); running unbound");
            } finally {
                if (mem instanceof AutoCloseable closeable) {
                    try {
                        closeable.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            Throwable root = unwrap(t);
            return new BindingResult(false, requested, effective,
                    "Linux sched_setaffinity unavailable (" + root.getClass().getSimpleName()
                            + ": " + root.getMessage() + "); running unbound");
        }
    }

    private static BindingResult bindWindowsCurrentThread(int[] requested) {
        JnaHandles jna = JnaHolder.HANDLES;
        int maxWinBits = (jna != null && jna.pointerSize == 4) ? 32 : 64;
        int[] buf = new int[requested.length];
        int count = 0;
        for (int c : requested) {
            if (c >= 0 && c < maxWinBits) {
                buf[count++] = c;
            }
        }
        int[] effective = count == buf.length ? buf : Arrays.copyOf(buf, count);
        if (effective.length == 0) {
            return new BindingResult(false, requested, new int[0],
                    "Requested cores [" + formatCores(requested) + "] exceed Windows affinity mask range 0.."
                            + (maxWinBits - 1) + "; running unbound");
        }
        if (jna == null) {
            return new BindingResult(false, requested, effective,
                    "JNA not available on classpath (" + JnaHolder.INIT_ERROR + "); running unbound");
        }
        long mask = 0L;
        for (int c : effective) {
            mask |= (1L << c);
        }
        try {
            Object kernel32 = jna.getInstance.invoke(null, "kernel32");
            Object getCurrentThread = jna.getFunction.invoke(kernel32, "GetCurrentThread");
            Object hThread = jna.invokePointer.invoke(getCurrentThread, new Object[]{new Object[0]});
            Object setAffinity = jna.getFunction.invoke(kernel32, "SetThreadAffinityMask");
            long prevMask;
            if (jna.pointerSize == 4) {
                prevMask = ((Integer) jna.invokeInt.invoke(
                        setAffinity, new Object[]{new Object[]{hThread, (int) mask}})) & 0xFFFFFFFFL;
            } else {
                prevMask = (Long) jna.invokeLong.invoke(
                        setAffinity, new Object[]{new Object[]{hThread, mask}});
            }
            if (prevMask != 0L) {
                return new BindingResult(true, requested, effective,
                        "Pinned Windows thread via SetThreadAffinityMask to [" + formatCores(effective) + "]");
            }
            int err = invokeLastError(jna);
            return new BindingResult(false, requested, effective,
                    "Windows SetThreadAffinityMask failed (lastError=" + err + "); running unbound");
        } catch (Throwable t) {
            Throwable root = unwrap(t);
            return new BindingResult(false, requested, effective,
                    "Windows SetThreadAffinityMask unavailable (" + root.getClass().getSimpleName()
                            + ": " + root.getMessage() + "); running unbound");
        }
    }

    static byte[] buildLinuxCpuSetBytes(int[] cores, int wordBytes) {
        byte[] out = new byte[LINUX_CPU_SET_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.nativeOrder());
        if (wordBytes == 4) {
            int[] words = new int[LINUX_CPU_SET_BYTES / 4];
            for (int c : cores) {
                if (c >= 0 && c <= MAX_CORE_ID) {
                    words[c >>> 5] |= (1 << (c & 31));
                }
            }
            bb.asIntBuffer().put(words);
        } else {
            long[] words = new long[LINUX_CPU_SET_BYTES / 8];
            for (int c : cores) {
                if (c >= 0 && c <= MAX_CORE_ID) {
                    words[c >>> 6] |= (1L << (c & 63));
                }
            }
            bb.asLongBuffer().put(words);
        }
        return out;
    }

    private static int[] readLinuxAllowedCores() {
        try {
            if (!Files.isReadable(PROC_SELF_STATUS)) {
                return null;
            }
            String content = Files.readString(PROC_SELF_STATUS, StandardCharsets.UTF_8);
            int[] parsed = parseLinuxCpuList(content);
            return parsed.length == 0 ? null : parsed;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static int[] parseCoreTokens(String raw, boolean logWarnings) {
        TreeSet<Integer> cores = new TreeSet<>();
        for (String part : raw.split(",")) {
            String tok = part.trim();
            if (tok.isEmpty()) {
                continue;
            }
            int dash = tok.indexOf('-');
            if (dash >= 0) {
                if (tok.indexOf('-', dash + 1) >= 0) {
                    warnIf(logWarnings, tok);
                    continue;
                }
                String loStr = tok.substring(0, dash).trim();
                String hiStr = tok.substring(dash + 1).trim();
                if (loStr.isEmpty() || hiStr.isEmpty()) {
                    warnIf(logWarnings, tok);
                    continue;
                }
                int lo;
                int hi;
                try {
                    lo = Integer.parseInt(loStr);
                    hi = Integer.parseInt(hiStr);
                } catch (NumberFormatException e) {
                    warnIf(logWarnings, tok);
                    continue;
                }
                if (lo < 0 || hi < 0 || lo > MAX_CORE_ID || hi > MAX_CORE_ID || lo > hi) {
                    warnIf(logWarnings, tok);
                    continue;
                }
                for (int c = lo; c <= hi; c++) {
                    cores.add(c);
                }
            } else {
                int core;
                try {
                    core = Integer.parseInt(tok);
                } catch (NumberFormatException e) {
                    warnIf(logWarnings, tok);
                    continue;
                }
                if (core < 0 || core > MAX_CORE_ID) {
                    warnIf(logWarnings, tok);
                    continue;
                }
                cores.add(core);
            }
        }
        if (cores.isEmpty()) {
            return new int[0];
        }
        int[] out = new int[cores.size()];
        int idx = 0;
        for (int c : cores) {
            out[idx++] = c;
        }
        return out;
    }

    private static void warnIf(boolean logWarnings, String token) {
        if (logWarnings) {
            LSSLogger.warn("[vss-mctg] Ignoring invalid CPU affinity core token '" + token
                    + "' (expected 0.." + MAX_CORE_ID + " or range like 16-19)");
        }
    }

    private static int[] normalizeCores(int[] cores) {
        if (cores == null || cores.length == 0) {
            return new int[0];
        }
        TreeSet<Integer> sorted = new TreeSet<>();
        for (int c : cores) {
            if (c >= 0 && c <= MAX_CORE_ID) {
                sorted.add(c);
            }
        }
        if (sorted.isEmpty()) {
            return new int[0];
        }
        int[] out = new int[sorted.size()];
        int idx = 0;
        for (int c : sorted) {
            out[idx++] = c;
        }
        return out;
    }

    private static void appendRange(StringBuilder sb, int start, int end) {
        if (sb.length() > 0) {
            sb.append(',');
        }
        sb.append(start);
        if (end > start) {
            sb.append('-').append(end);
        }
    }

    private static int invokeLastError(JnaHandles jna) {
        try {
            return (Integer) jna.getLastError.invoke(null);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof InvocationTargetException ite && ite.getCause() != null) {
            return ite.getCause();
        }
        return t;
    }

    private record JnaHandles(
            Method getInstance,
            Method getFunction,
            Method invokeInt,
            Method invokeLong,
            Method invokePointer,
            Constructor<?> memoryCtor,
            Method memoryWrite,
            Constructor<?> nativeLongCtor,
            Method getLastError,
            int pointerSize,
            int nativeLongSize
    ) {}

    private static final class JnaHolder {
        static final JnaHandles HANDLES;
        static final String INIT_ERROR;

        private static Class<?> loadJnaClass(String name) throws ClassNotFoundException {
            ClassLoader primary = CpuAffinityBinder.class.getClassLoader();
            try {
                return Class.forName(name, true, primary);
            } catch (ClassNotFoundException first) {
                ClassLoader tccl = Thread.currentThread().getContextClassLoader();
                if (tccl != null && tccl != primary) {
                    return Class.forName(name, true, tccl);
                }
                throw first;
            }
        }

        static {
            JnaHandles resolved = null;
            String err = "";
            try {
                Class<?> nativeLibClass = loadJnaClass("com.sun.jna.NativeLibrary");
                Class<?> fnClass = loadJnaClass("com.sun.jna.Function");
                Class<?> memoryClass = loadJnaClass("com.sun.jna.Memory");
                Class<?> nativeLongClass = loadJnaClass("com.sun.jna.NativeLong");
                Class<?> nativeClass = loadJnaClass("com.sun.jna.Native");

                int ptrSize = nativeClass.getField("POINTER_SIZE").getInt(null);
                int longSize = nativeLongClass.getField("SIZE").getInt(null);
                resolved = new JnaHandles(
                        nativeLibClass.getMethod("getInstance", String.class),
                        nativeLibClass.getMethod("getFunction", String.class),
                        fnClass.getMethod("invokeInt", Object[].class),
                        fnClass.getMethod("invokeLong", Object[].class),
                        fnClass.getMethod("invokePointer", Object[].class),
                        memoryClass.getConstructor(long.class),
                        memoryClass.getMethod("write", long.class, byte[].class, int.class, int.class),
                        nativeLongClass.getConstructor(long.class),
                        nativeClass.getMethod("getLastError"),
                        ptrSize,
                        longSize);
            } catch (Throwable t) {
                err = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            HANDLES = resolved;
            INIT_ERROR = err;
        }
    }
}
