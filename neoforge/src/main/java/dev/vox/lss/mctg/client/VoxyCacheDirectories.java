package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.CdnIdentity;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A database and its v22 receipts always share the same physical directory. */
final class VoxyCacheDirectories {
    private static final int MAX_REMEMBERED_DIRECTORIES = 256;
    private record Binding(CdnIdentity identity, String directory) {}

    private final Map<String, WeakReference<Object>> closing = new HashMap<>();
    private final Set<String> failed = new HashSet<>();
    private final Map<String, String> replacements = new HashMap<>();
    private String generation = "";
    private volatile Binding cached;

    String directory(CdnIdentity identity) {
        Binding current = cached;
        if (current != null && current.identity.equals(identity)) return current.directory;
        synchronized (this) {
            String canonical = identity.localStorageDirectoryName();
            String physical = defaultDirectory(canonical);
            cached = new Binding(identity, physical);
            return physical;
        }
    }

    synchronized String defaultDirectory(String canonical) {
        String physical = replacements.get(canonical);
        if (physical == null) physical = generation.isEmpty() ? canonical : canonical + generation;
        if (closing.containsKey(physical) || failed.contains(physical)) {
            physical = canonical + generation + nonce();
            if (replacements.size() >= MAX_REMEMBERED_DIRECTORIES) {
                quarantine(null);
                return canonical + generation;
            }
            replacements.put(canonical, physical);
        }
        return physical;
    }

    synchronized boolean hasQuarantine() {
        return !generation.isEmpty() || !failed.isEmpty();
    }

    synchronized boolean unavailable(String directory) {
        return closing.containsKey(directory) || failed.contains(directory)
                || (!generation.isEmpty() && !directory.contains(generation));
    }

    boolean closeDetached(String directory, Object level, Runnable close) {
        if (!beginDetachedClose(directory, level)) return false;
        try {
            Thread.ofPlatform().daemon().name("vss-mctg-voxy-cache-close").start(() -> {
                boolean succeeded = false;
                try {
                    close.run();
                    succeeded = true;
                } catch (Throwable failure) {
                    LSSLogger.error("vss-mctg: quarantining Voxy cache " + directory, failure);
                } finally {
                    finishDetachedClose(directory, succeeded);
                }
            });
            return true;
        } catch (RuntimeException | OutOfMemoryError startFailure) {
            finishDetachedClose(directory, true);
            return false; // The original caller still owns the close.
        }
    }

    // Only independently owned VoxyInstance.shutdown calls can use these slots. At saturation
    // the caller uses ordinary fenced retirement, bounding even a vendor close that never returns.
    synchronized boolean beginDetachedClose(String directory, Object level) {
        if (closing.size() >= 2 || closing.containsKey(directory)) return false;
        closing.put(directory, new WeakReference<>(level));
        cached = null;
        return true;
    }

    synchronized boolean hasDetachedClose() {
        return !closing.isEmpty();
    }

    synchronized boolean isClosingLevel(Object level) {
        if (level == null || closing.isEmpty()) return false;
        for (var owner : closing.values()) {
            if (owner.get() == level) return true;
        }
        return false;
    }

    synchronized void finishDetachedClose(String directory, boolean succeeded) {
        if (!succeeded) quarantine(directory);
        closing.remove(directory);
    }

    synchronized void quarantine(String directory) {
        if (directory == null || failed.size() >= MAX_REMEMBERED_DIRECTORIES) {
            generation = nonce();
            replacements.clear();
            failed.clear();
        } else {
            failed.add(directory);
        }
        cached = null;
    }

    private static String nonce() {
        return "~" + UUID.randomUUID();
    }
}
