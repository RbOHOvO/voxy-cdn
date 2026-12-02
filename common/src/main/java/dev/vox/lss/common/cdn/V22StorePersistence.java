package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.wire.WireBytes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>v22 Chain [Stage 3/7 — Crash-Safe Persistence Collaborator]</b>: Package-private WAL ({@code commit.log}),
 * atomic snapshot ({@code index.bin}), clean-shutdown fast-restart marker ({@code clean.shutdown}),
 * directory-scan recovery, corrupt/0-byte blob eviction, and {@code mtime} helper for {@link V22RegionStore}.
 * <ul>
 *   <li><b>Lock-Order DAG</b>: introduces zero locks; all methods execute under caller-held
 *       {@code namespaceLock (write, or read + RegionEntry.lock)} &rarr; {@code commitLogLock (leaf)}.</li>
 *   <li><b>Invariants</b>: 14-byte XXH3-checksummed {@code commit.log} records truncate only after {@code fsync}
 *       + atomic {@code index.bin} move; backward-compatible with v23 {@code index.bin} &amp; {@code commit.log};
 *       0-byte / corrupt-header blobs are evicted on recovery rather than retained as permanent 404s.</li>
 * </ul>
 */
final class V22StorePersistence {
    static final int INDEX_MAGIC = 0x56323249; // "V22I"
    static final int INDEX_VERSION_LEGACY_V23 = 23;
    static final int INDEX_VERSION = 24;

    private static final int CLEAN_SHUTDOWN_MAGIC = 0x56323243; // "V22C"
    private static final int CLEAN_SHUTDOWN_VERSION = 1;

    private static final short LOG_RECORD_MAGIC = 0x564C; // "VL"
    private static final byte LOG_OP_PUT_DELTA = 1;
    private static final byte LOG_OP_PUT_BASE_DIRECT = 2;
    private static final byte LOG_OP_COMMIT_COMPACTED = 3;
    private static final int COMMIT_LOG_HEADER_BYTES = 14; // magic(2) + bodyLen(4) + checksum(8)

    private record CleanShutdownMarker(
            long indexChecksum,
            List<V22RegionStore.BlobKey> graceKeys
    ) {}

    private record LoadedIndexResult(
            boolean ok,
            int version,
            long indexChecksum
    ) {
        static final LoadedIndexResult FAILED = new LoadedIndexResult(false, 0, 0L);
    }

    private V22StorePersistence() {}

    // -------------------------------------------------------------------------
    // Monotonic Filesystem mtime & Blob Integrity Utilities
    // -------------------------------------------------------------------------

    static long safeGetMtimeMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return System.currentTimeMillis();
        }
    }

    static boolean isValidBlobSizeOnDisk(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            return attrs.isRegularFile() && attrs.size() >= V22Codec.HEADER_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    private static long validIndexedBlobMtimeOrEvict(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return Long.MIN_VALUE;
            }
            if (attrs.size() < V22Codec.HEADER_BYTES) {
                LSSLogger.warn("[vss-mctg] Evicting truncated/0-byte v22 blob from index ("
                        + file.getFileName() + ", size=" + attrs.size() + "B)");
                Files.deleteIfExists(file);
                return Long.MIN_VALUE;
            }
            return attrs.lastModifiedTime().toMillis();
        } catch (IOException e) {
            return Long.MIN_VALUE;
        }
    }

    private static boolean isValidReplayedBlobOrEvict(Path file, byte expectedKind, long expectedHash64) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return false;
            }
            if (attrs.size() < V22Codec.HEADER_BYTES) {
                LSSLogger.warn("[vss-mctg] Evicting truncated/0-byte v22 blob during commit.log replay ("
                        + file.getFileName() + ", size=" + attrs.size() + "B)");
                Files.deleteIfExists(file);
                return false;
            }
            V22Codec.BlobHeader hdr = V22Codec.peekHeader(file);
            if (hdr.kind() != expectedKind || hdr.hash64() != expectedHash64) {
                LSSLogger.warn("[vss-mctg] Evicting mismatched v22 blob header during commit.log replay: "
                        + file.getFileName());
                Files.deleteIfExists(file);
                return false;
            }
            return true;
        } catch (Exception corrupt) {
            LSSLogger.warn("[vss-mctg] Evicting corrupt v22 blob during commit.log replay ("
                    + file.getFileName() + "): " + corrupt.getMessage());
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
            return false;
        }
    }

    static void tryBackfillBaseColHashesFromDiskLocked(
            V22RegionStore store,
            String normDim,
            int rx16,
            int rz16,
            V22RegionStore.RegionEntry entry) {
        if (entry.baseHash64 == 0L) {
            return;
        }
        Path basePath = store.baseFilePath(normDim, rx16, rz16, entry.baseHash64);
        try {
            byte[] bytes = Files.readAllBytes(basePath);
            long[] derived = V22Codec.tryDeriveBaseColumnHashes(bytes, entry.baseHash64);
            if (derived != null) {
                for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                    if ((entry.basePresenceBitmap[idx >>> 6] & (1L << (idx & 63))) != 0L) {
                        entry.baseColHashes64[idx] = derived[idx];
                    } else {
                        entry.baseColHashes64[idx] = 0L;
                    }
                }
                store.indexDirty.set(true);
            }
        } catch (IOException ignored) {
        }
    }

    static long stampFileMtimeStrictlyAfter(Path file, long floorMillis) {
        long nowMs = System.currentTimeMillis();
        long fallback = floorMillis == Long.MIN_VALUE ? nowMs : Math.max(nowMs, floorMillis + 1L);
        if (!Files.isRegularFile(file)) {
            return fallback;
        }
        return stampExistingFileMtimeStrictlyAfter(file, floorMillis);
    }

    static long stampExistingFileMtimeStrictlyAfter(Path file, long floorMillis) {
        long nowMs = System.currentTimeMillis();
        long fallback = floorMillis == Long.MIN_VALUE ? nowMs : Math.max(nowMs, floorMillis + 1L);
        try {
            long cur = Files.getLastModifiedTime(file).toMillis();
            if (floorMillis != Long.MIN_VALUE && cur <= floorMillis) {
                long desired = Math.max(nowMs, floorMillis + 1L);
                Files.setLastModifiedTime(file, FileTime.fromMillis(desired));
                cur = Files.getLastModifiedTime(file).toMillis();
                // Guard against coarse 1-second-granularity filesystems truncating +1ms back to floorMillis:
                if (cur <= floorMillis) {
                    Files.setLastModifiedTime(file, FileTime.fromMillis(floorMillis + 1_000L));
                    cur = Files.getLastModifiedTime(file).toMillis();
                }
            }
            return cur;
        } catch (IOException ignored) {
            return fallback;
        }
    }

    static void ensureFileMtimeAtLeast(Path file, long minMillis) {
        try {
            if (!Files.isRegularFile(file) || minMillis == Long.MIN_VALUE) return;
            long cur = Files.getLastModifiedTime(file).toMillis();
            if (cur < minMillis) {
                Files.setLastModifiedTime(file, FileTime.fromMillis(minMillis));
            }
        } catch (IOException ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Sparse 256-Slot Column Hash Serialization
    // -------------------------------------------------------------------------

    private static void writeSparseColHashes256(WireBytes.Writer w, long[] colHashes256) {
        long[] mask = new long[4];
        if (colHashes256 != null && colHashes256.length == V22Codec.COLUMNS_PER_BASE) {
            for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                if (colHashes256[idx] != 0L) {
                    mask[idx >>> 6] |= (1L << (idx & 63));
                }
            }
        }
        for (int b = 0; b < 4; b++) {
            w.writeLong(mask[b]);
        }
        if (colHashes256 != null && colHashes256.length == V22Codec.COLUMNS_PER_BASE) {
            for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                if ((mask[idx >>> 6] & (1L << (idx & 63))) != 0L) {
                    w.writeLong(colHashes256[idx]);
                }
            }
        }
    }

    private static long[] readSparseColHashes256(WireBytes.Reader r) {
        long[] mask = new long[4];
        for (int b = 0; b < 4; b++) {
            mask[b] = r.readLong();
        }
        long[] out = new long[V22Codec.COLUMNS_PER_BASE];
        for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
            if ((mask[idx >>> 6] & (1L << (idx & 63))) != 0L) {
                out[idx] = r.readLong();
            }
        }
        return out;
    }

    private static void applyBasePresenceAndHashesLocked(
            V22RegionStore.RegionEntry re, long[] bmp4, long[] colHashes256) {
        System.arraycopy(bmp4, 0, re.basePresenceBitmap, 0, 4);
        if (colHashes256 != null && colHashes256.length == V22Codec.COLUMNS_PER_BASE) {
            for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                if ((bmp4[idx >>> 6] & (1L << (idx & 63))) != 0L) {
                    re.baseColHashes64[idx] = colHashes256[idx];
                } else {
                    re.baseColHashes64[idx] = 0L;
                }
            }
        } else {
            for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                if ((bmp4[idx >>> 6] & (1L << (idx & 63))) == 0L) {
                    re.baseColHashes64[idx] = 0L;
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Append-Only commit.log & Atomic index.bin Persistence
    // -------------------------------------------------------------------------

    static void openCommitLogLocked(V22RegionStore store) throws IOException {
        synchronized (store.commitLogLock) {
            closeCommitLogLocked(store);
            Files.createDirectories(store.activeDir);
            Path logFile = store.activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME);
            store.commitLogChannel = FileChannel.open(
                    logFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        }
    }

    static void closeCommitLogLocked(V22RegionStore store) {
        synchronized (store.commitLogLock) {
            if (store.commitLogChannel != null) {
                try {
                    store.commitLogChannel.close();
                } catch (IOException ignored) {
                }
                store.commitLogChannel = null;
            }
        }
    }

    private static WireBytes.Writer beginCommitLogWriter(int bodyCapHint) {
        return new WireBytes.Writer(COMMIT_LOG_HEADER_BYTES + bodyCapHint).reserveBytes(COMMIT_LOG_HEADER_BYTES);
    }

    private static void appendCommitLogWriter(V22RegionStore store, WireBytes.Writer w) throws IOException {
        byte[] buf = w.internalArray();
        int totalLen = w.size();
        int bodyLen = totalLen - COMMIT_LOG_HEADER_BYTES;
        long checksum = Xxh3Hash64.rawHash(buf, COMMIT_LOG_HEADER_BYTES, bodyLen);
        w.setShortBE(0, LOG_RECORD_MAGIC);
        w.setIntBE(2, bodyLen);
        w.setLongBE(6, checksum);
        ByteBuffer frame = ByteBuffer.wrap(buf, 0, totalLen);
        synchronized (store.commitLogLock) {
            if (store.commitLogChannel == null) {
                openCommitLogLocked(store);
            }
            while (frame.hasRemaining()) {
                store.commitLogChannel.write(frame);
            }
        }
    }

    static void appendLogPutDelta(V22RegionStore store, String normDim, int cx, int cz, long hash64) throws IOException {
        WireBytes.Writer w = beginCommitLogWriter(48);
        w.writeByte(LOG_OP_PUT_DELTA);
        w.writeUtf(normDim, 256);
        V22Codec.writeZigZag(w, cx);
        V22Codec.writeZigZag(w, cz);
        w.writeLong(hash64);
        appendCommitLogWriter(store, w);
    }

    static void appendLogPutBaseDirect(
            V22RegionStore store, String normDim, int rx16, int rz16, long baseHash64, long[] bmp4) throws IOException {
        appendLogPutBaseDirect(store, normDim, rx16, rz16, baseHash64, bmp4, null);
    }

    static void appendLogPutBaseDirect(
            V22RegionStore store,
            String normDim,
            int rx16,
            int rz16,
            long baseHash64,
            long[] bmp4,
            long[] baseColHashes256) throws IOException {
        WireBytes.Writer w = beginCommitLogWriter(baseColHashes256 == null ? 80 : 512);
        w.writeByte(LOG_OP_PUT_BASE_DIRECT);
        w.writeUtf(normDim, 256);
        V22Codec.writeZigZag(w, rx16);
        V22Codec.writeZigZag(w, rz16);
        w.writeLong(baseHash64);
        for (int i = 0; i < 4; i++) {
            w.writeLong(bmp4[i]);
        }
        if (baseColHashes256 != null) {
            writeSparseColHashes256(w, baseColHashes256);
        }
        appendCommitLogWriter(store, w);
    }

    static void appendLogCommitCompacted(
            V22RegionStore store,
            String normDim,
            int rx16,
            int rz16,
            long newBaseHash64,
            long[] bmp4,
            short[] removedIndices,
            long[] removedHashes) throws IOException {
        appendLogCommitCompacted(
                store, normDim, rx16, rz16, newBaseHash64, bmp4, removedIndices, removedHashes, null);
    }

    static void appendLogCommitCompacted(
            V22RegionStore store,
            String normDim,
            int rx16,
            int rz16,
            long newBaseHash64,
            long[] bmp4,
            short[] removedIndices,
            long[] removedHashes,
            long[] baseColHashes256) throws IOException {
        WireBytes.Writer w = beginCommitLogWriter(
                (baseColHashes256 == null ? 96 : 512) + removedIndices.length * 10);
        w.writeByte(LOG_OP_COMMIT_COMPACTED);
        w.writeUtf(normDim, 256);
        V22Codec.writeZigZag(w, rx16);
        V22Codec.writeZigZag(w, rz16);
        w.writeLong(newBaseHash64);
        for (int i = 0; i < 4; i++) {
            w.writeLong(bmp4[i]);
        }
        w.writeVarInt(removedIndices.length);
        for (int i = 0; i < removedIndices.length; i++) {
            w.writeByte(removedIndices[i] & 0xFF);
            w.writeLong(removedHashes[i]);
        }
        if (baseColHashes256 != null) {
            writeSparseColHashes256(w, baseColHashes256);
        }
        appendCommitLogWriter(store, w);
    }

    static void writeIndexAndTruncateLogLocked(V22RegionStore store) throws IOException {
        List<Map.Entry<V22RegionStore.RegionKey, V22RegionStore.RegionEntry>> nonEmpty = new ArrayList<>();
        for (var e : store.regions.entrySet()) {
            V22RegionStore.RegionEntry re = e.getValue();
            if (re.baseHash64 != 0L || !re.activeDeltas.isEmpty()) {
                nonEmpty.add(e);
            }
        }
        WireBytes.Writer w = new WireBytes.Writer(
                Math.max(128, nonEmpty.size() * 256 + store.identityKey.length() + 8));
        w.writeInt(INDEX_MAGIC);
        w.writeByte(INDEX_VERSION);
        w.writeUtf(store.identityKey, 1024);
        w.writeVarInt(nonEmpty.size());
        for (var e : nonEmpty) {
            V22RegionStore.RegionKey rk = e.getKey();
            V22RegionStore.RegionEntry re = e.getValue();
            long baseHash;
            long[] bmp = new long[4];
            long[] colHashes = null;
            TreeMap<Integer, Long> deltas;
            synchronized (re.lock) {
                baseHash = re.baseHash64;
                System.arraycopy(re.basePresenceBitmap, 0, bmp, 0, 4);
                if (baseHash != 0L) {
                    colHashes = re.baseColHashes64.clone();
                }
                deltas = new TreeMap<>(re.activeDeltas);
            }
            w.writeUtf(rk.dimKey(), 256);
            V22Codec.writeZigZag(w, rk.regionX());
            V22Codec.writeZigZag(w, rk.regionZ());
            w.writeLong(baseHash);
            for (int i = 0; i < 4; i++) {
                w.writeLong(bmp[i]);
            }
            if (baseHash != 0L) {
                writeSparseColHashes256(w, colHashes);
            }
            w.writeVarInt(deltas.size());
            for (var de : deltas.entrySet()) {
                w.writeByte(de.getKey() & 0xFF);
                w.writeLong(de.getValue());
            }
        }
        int bodyLen = w.size();
        long checksum = Xxh3Hash64.rawHash(w.internalArray(), 0, bodyLen);
        w.writeLong(checksum);

        Files.createDirectories(store.activeDir);
        Path indexFile = store.activeDir.resolve(V22RegionStore.INDEX_FILE_NAME);
        Path tmp = store.activeDir.resolve(V22RegionStore.INDEX_FILE_NAME + ".tmp");
        try (FileChannel ch = FileChannel.open(
                tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer src = ByteBuffer.wrap(w.internalArray(), 0, w.size());
            while (src.hasRemaining()) {
                ch.write(src);
            }
            ch.force(true);
        }
        try {
            Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING);
        }
        store.lastWrittenIndexChecksum = checksum;

        // Truncate commit.log only AFTER index.bin has been fsynced and atomically installed!
        synchronized (store.commitLogLock) {
            closeCommitLogLocked(store);
            Path logFile = store.activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME);
            try (FileChannel ch = FileChannel.open(
                    logFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.force(true);
            }
            if (!store.closed.get()) {
                store.commitLogChannel = FileChannel.open(
                        logFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            }
        }
    }

    static void writeCleanShutdownLocked(V22RegionStore store) throws IOException {
        Files.createDirectories(store.activeDir);
        Path indexFile = store.activeDir.resolve(V22RegionStore.INDEX_FILE_NAME);
        Path logFile = store.activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME);
        long logSize = Files.isRegularFile(logFile) ? Files.size(logFile) : 0L;

        if (store.indexDirty.compareAndSet(true, false)
                || !Files.isRegularFile(indexFile)
                || logSize > 0L) {
            writeIndexAndTruncateLogLocked(store);
        }
        closeCommitLogLocked(store);

        long idxChecksum = store.lastWrittenIndexChecksum;
        if (idxChecksum == 0L && Files.isRegularFile(indexFile)) {
            byte[] full = Files.readAllBytes(indexFile);
            if (full.length >= 15) {
                idxChecksum = ByteBuffer.wrap(full, full.length - 8, 8).order(ByteOrder.BIG_ENDIAN).getLong();
                store.lastWrittenIndexChecksum = idxChecksum;
            }
        }
        if (idxChecksum == 0L) {
            return;
        }

        List<V22RegionStore.BlobKey> graceSnapshot = new ArrayList<>(store.graceExpirations.keySet());
        WireBytes.Writer w = new WireBytes.Writer(128 + graceSnapshot.size() * 48);
        w.writeInt(CLEAN_SHUTDOWN_MAGIC);
        w.writeByte(CLEAN_SHUTDOWN_VERSION);
        w.writeUtf(store.identityKey, 1024);
        w.writeLong(idxChecksum);
        w.writeVarInt(graceSnapshot.size());
        for (V22RegionStore.BlobKey gk : graceSnapshot) {
            w.writeByte(gk.kind());
            w.writeUtf(gk.dimKey(), 256);
            V22Codec.writeZigZag(w, gk.x());
            V22Codec.writeZigZag(w, gk.z());
            w.writeLong(gk.hash64());
        }
        int bodyLen = w.size();
        long markerChecksum = Xxh3Hash64.rawHash(w.internalArray(), 0, bodyLen);
        w.writeLong(markerChecksum);

        Path marker = store.activeDir.resolve(V22RegionStore.CLEAN_SHUTDOWN_MARKER_FILE_NAME);
        Path tmp = store.activeDir.resolve(V22RegionStore.CLEAN_SHUTDOWN_MARKER_FILE_NAME + ".tmp");
        try (FileChannel ch = FileChannel.open(
                tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer src = ByteBuffer.wrap(w.internalArray(), 0, w.size());
            while (src.hasRemaining()) {
                ch.write(src);
            }
            ch.force(true);
        }
        try {
            Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static CleanShutdownMarker consumeCleanShutdownMarkerLocked(V22RegionStore store) {
        Path marker = store.activeDir.resolve(V22RegionStore.CLEAN_SHUTDOWN_MARKER_FILE_NAME);
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        byte[] raw;
        try {
            raw = Files.readAllBytes(marker);
        } catch (IOException e) {
            raw = null;
        } finally {
            // Always consume immediately on open so a subsequent crash never sees a stale marker!
            try {
                Files.deleteIfExists(marker);
            } catch (IOException ignored) {
            }
        }
        if (raw == null || raw.length < 23) {
            return null;
        }
        try {
            int bodyLen = raw.length - 8;
            long expectedChecksum = ByteBuffer.wrap(raw, bodyLen, 8).order(ByteOrder.BIG_ENDIAN).getLong();
            if (Xxh3Hash64.rawHash(raw, 0, bodyLen) != expectedChecksum) {
                return null;
            }
            WireBytes.Reader r = new WireBytes.Reader(raw, 0, bodyLen);
            if (r.readInt() != CLEAN_SHUTDOWN_MAGIC || r.readUnsignedByte() != CLEAN_SHUTDOWN_VERSION) {
                return null;
            }
            String storedIdentityKey = r.readUtf(1024);
            if (!store.identityKey.equals(storedIdentityKey)) {
                return null;
            }
            long idxChecksum = r.readLong();
            int graceCount = r.readVarIntCount("graceCount");
            if (graceCount > 1_048_576) {
                return null;
            }
            List<V22RegionStore.BlobKey> graceKeys = new ArrayList<>(graceCount);
            for (int i = 0; i < graceCount; i++) {
                byte kind = (byte) r.readUnsignedByte();
                String dim = CdnUrlSchema.normalizeDimSegment(r.readUtf(256));
                int x = V22Codec.readZigZag(r);
                int z = V22Codec.readZigZag(r);
                long hash64 = r.readLong();
                graceKeys.add(new V22RegionStore.BlobKey(kind, dim, x, z, hash64));
            }
            return r.remaining() == 0 ? new CleanShutdownMarker(idxChecksum, graceKeys) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Index Loading, Crash Replay & Full Directory Scan Rebuild
    // -------------------------------------------------------------------------

    static void loadOrRebuildIndexLocked(V22RegionStore store) throws IOException {
        CleanShutdownMarker cleanMarker = consumeCleanShutdownMarkerLocked(store);
        LoadedIndexResult loaded = tryLoadIndexFileLocked(store);
        store.lastLoadedIndexVersionForTest = loaded.version();
        if (loaded.ok()) {
            int replayed = replayCommitLogLocked(store);
            Path logFile = store.activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME);
            long logSize = Files.isRegularFile(logFile) ? Files.size(logFile) : 0L;

            if (cleanMarker != null
                    && cleanMarker.indexChecksum() == loaded.indexChecksum()
                    && loaded.version() == INDEX_VERSION
                    && replayed == 0
                    && logSize == 0L
                    && !store.indexDirty.get()) {
                // Fast clean restart: skip full directory scan while restoring cached snaps & grace queue!
                store.lastWrittenIndexChecksum = loaded.indexChecksum();
                store.lastStartupSkippedDiskScan = true;
                for (Map.Entry<V22RegionStore.RegionKey, V22RegionStore.RegionEntry> e : store.regions.entrySet()) {
                    V22RegionStore.RegionKey rk = e.getKey();
                    e.getValue().refreshCachedSnapLocked(rk.regionX(), rk.regionZ());
                }
                for (V22RegionStore.BlobKey gk : cleanMarker.graceKeys()) {
                    if (!store.isCurrentlyActiveNormalized(gk.kind(), gk.dimKey(), gk.x(), gk.z(), gk.hash64())) {
                        Path p = (gk.kind() == V22Codec.KIND_BASE)
                                ? store.baseFilePath(gk.dimKey(), gk.x(), gk.z(), gk.hash64())
                                : store.deltaFilePath(gk.dimKey(), gk.x(), gk.z(), gk.hash64());
                        if (isValidBlobSizeOnDisk(p)) {
                            store.scheduleGraceRetirement(gk);
                        }
                    }
                }
                return;
            }

            store.lastStartupSkippedDiskScan = false;
            reconcileDiskDirectoryLocked(store, false);
            enforceAllRegionsMtimeInvariantsLocked(store);
            if (replayed > 0 || loaded.version() < INDEX_VERSION || store.indexDirty.compareAndSet(true, false)) {
                writeIndexAndTruncateLogLocked(store);
            }
        } else {
            store.lastStartupSkippedDiskScan = false;
            reconcileDiskDirectoryLocked(store, true);
            int replayed = replayCommitLogLocked(store);
            // Ensure any pre-replay leftovers displaced by commit.log are also placed in graceQueue
            if (replayed > 0) {
                reconcileDiskDirectoryLocked(store, false);
            }
            enforceAllRegionsMtimeInvariantsLocked(store);
            if (replayed > 0 || store.indexDirty.compareAndSet(true, false)) {
                writeIndexAndTruncateLogLocked(store);
            }
        }
    }

    private static void enforceAllRegionsMtimeInvariantsLocked(V22RegionStore store) {
        for (Map.Entry<V22RegionStore.RegionKey, V22RegionStore.RegionEntry> e : store.regions.entrySet()) {
            V22RegionStore.RegionKey rk = e.getKey();
            V22RegionStore.RegionEntry re = e.getValue();
            if (re.baseHash64 != 0L) {
                Path basePath = store.baseFilePath(rk.dimKey(), rk.regionX(), rk.regionZ(), re.baseHash64);
                if (isValidBlobSizeOnDisk(basePath)) {
                    long curBm = safeGetMtimeMillis(basePath);
                    if (curBm < re.maxBaseMtimeMillis) {
                        curBm = stampFileMtimeStrictlyAfter(basePath, re.maxBaseMtimeMillis);
                    }
                    re.baseFileMtimeMillis = curBm;
                    re.observeBaseMtimeLocked(curBm);
                }
            }
            long baseFloor = re.baseHash64 != 0L ? re.baseFileMtimeMillis : Long.MIN_VALUE;
            store.enforceActiveDeltasNewerThanBaseLocked(rk.dimKey(), rk.regionX(), rk.regionZ(), re, baseFloor, true);
            re.refreshCachedSnapLocked(rk.regionX(), rk.regionZ());
        }
    }

    private static LoadedIndexResult tryLoadIndexFileLocked(V22RegionStore store) {
        Path indexFile = store.activeDir.resolve(V22RegionStore.INDEX_FILE_NAME);
        if (!Files.isRegularFile(indexFile)) {
            return LoadedIndexResult.FAILED;
        }
        try {
            byte[] full = Files.readAllBytes(indexFile);
            if (full.length < 15) {
                return LoadedIndexResult.FAILED;
            }
            int bodyLen = full.length - 8;
            long expectedChecksum = ByteBuffer.wrap(full, bodyLen, 8).order(ByteOrder.BIG_ENDIAN).getLong();
            if (Xxh3Hash64.rawHash(full, 0, bodyLen) != expectedChecksum) {
                LSSLogger.warn("[vss-mctg] Corrupt index.bin checksum; rebuilding from v22 directory scan");
                return LoadedIndexResult.FAILED;
            }
            WireBytes.Reader r = new WireBytes.Reader(full, 0, bodyLen);
            int magic = r.readInt();
            int version = r.readUnsignedByte();
            if (magic != INDEX_MAGIC
                    || (version != INDEX_VERSION_LEGACY_V23 && version != INDEX_VERSION)) {
                return LoadedIndexResult.FAILED;
            }
            String storedIdentityKey = r.readUtf(1024);
            if (!store.identityKey.equals(storedIdentityKey)) {
                LSSLogger.warn("[vss-mctg] index.bin identity mismatch in " + store.activeDir + "; rebuilding index");
                return LoadedIndexResult.FAILED;
            }
            int regionCount = r.readVarIntCount("regionCount");
            for (int i = 0; i < regionCount; i++) {
                String dim = CdnUrlSchema.normalizeDimSegment(r.readUtf(256));
                int rx = V22Codec.readZigZag(r);
                int rz = V22Codec.readZigZag(r);
                long baseHash = r.readLong();
                long[] bmp = new long[4];
                for (int b = 0; b < 4; b++) {
                    bmp[b] = r.readLong();
                }
                long[] colHashes = null;
                if (version >= INDEX_VERSION && baseHash != 0L) {
                    colHashes = readSparseColHashes256(r);
                }

                V22RegionStore.RegionEntry re = store.getOrCreateRegion(dim, rx, rz);
                if (baseHash != 0L) {
                    Path basePath = store.baseFilePath(dim, rx, rz, baseHash);
                    long bm = validIndexedBlobMtimeOrEvict(basePath);
                    if (bm != Long.MIN_VALUE) {
                        re.baseHash64 = baseHash;
                        re.baseFileMtimeMillis = bm;
                        re.observeBaseMtimeLocked(bm);
                        applyBasePresenceAndHashesLocked(re, bmp, colHashes);
                    } else {
                        store.indexDirty.set(true);
                    }
                }

                int dCount = r.readVarIntCount("deltaCount");
                for (int d = 0; d < dCount; d++) {
                    int localIdx = r.readUnsignedByte();
                    long dh = r.readLong();
                    int cx = CdnUrlSchema.chunkXFromBase(rx, localIdx);
                    int cz = CdnUrlSchema.chunkZFromBase(rz, localIdx);
                    if (dh != 0L) {
                        Path dPath = store.deltaFilePath(dim, cx, cz, dh);
                        long dm = validIndexedBlobMtimeOrEvict(dPath);
                        if (dm != Long.MIN_VALUE) {
                            re.activeDeltas.put(localIdx, dh);
                            re.recordActiveDeltaMtimeLocked(localIdx, dm);
                        } else {
                            store.indexDirty.set(true);
                        }
                    } else {
                        store.indexDirty.set(true);
                    }
                }
            }
            if (r.remaining() != 0) {
                store.regions.clear();
                return LoadedIndexResult.FAILED;
            }
            return new LoadedIndexResult(true, version, expectedChecksum);
        } catch (Exception badIndex) {
            store.regions.clear();
            LSSLogger.warn("[vss-mctg] Could not parse index.bin (" + badIndex.getMessage() + "); rebuilding from disk");
            return LoadedIndexResult.FAILED;
        }
    }

    private static int replayCommitLogLocked(V22RegionStore store) {
        Path logFile = store.activeDir.resolve(V22RegionStore.COMMIT_LOG_FILE_NAME);
        if (!Files.isRegularFile(logFile)) {
            return 0;
        }
        byte[] all;
        try {
            all = Files.readAllBytes(logFile);
        } catch (IOException e) {
            LSSLogger.warn("[vss-mctg] Failed reading commit.log: " + e.getMessage());
            return 0;
        }
        if (all.length == 0) {
            return 0;
        }
        int offset = 0;
        int replayed = 0;
        ByteBuffer buf = ByteBuffer.wrap(all).order(ByteOrder.BIG_ENDIAN);
        while (offset + COMMIT_LOG_HEADER_BYTES <= all.length) {
            short magic = buf.getShort(offset);
            int bodyLen = buf.getInt(offset + 2);
            long expectedHash = buf.getLong(offset + 6);
            if (magic != LOG_RECORD_MAGIC
                    || bodyLen <= 0
                    || bodyLen > 1_048_576
                    || offset + COMMIT_LOG_HEADER_BYTES + bodyLen > all.length) {
                LSSLogger.warn("[vss-mctg] Stopping commit.log replay at torn/corrupt tail record (offset=" + offset + ")");
                store.indexDirty.set(true);
                break;
            }
            int bodyOff = offset + COMMIT_LOG_HEADER_BYTES;
            if (Xxh3Hash64.rawHash(all, bodyOff, bodyLen) != expectedHash) {
                LSSLogger.warn("[vss-mctg] Stopping commit.log replay at checksum mismatch (offset=" + offset + ")");
                store.indexDirty.set(true);
                break;
            }
            try {
                WireBytes.Reader recReader = new WireBytes.Reader(all, bodyOff, bodyOff + bodyLen);
                applyCommitLogRecordLocked(store, recReader);
                if (recReader.remaining() != 0) {
                    throw new IllegalStateException("Trailing bytes in commit.log record: " + recReader.remaining());
                }
                replayed++;
            } catch (Exception badRec) {
                LSSLogger.warn("[vss-mctg] Skipping malformed commit.log op: " + badRec.getMessage());
                store.indexDirty.set(true);
                break;
            }
            offset = bodyOff + bodyLen;
        }
        if (offset < all.length) {
            store.indexDirty.set(true);
        }
        return replayed;
    }

    private static void applyCommitLogRecordLocked(V22RegionStore store, WireBytes.Reader r) {
        int op = r.readUnsignedByte();
        String dim = CdnUrlSchema.normalizeDimSegment(r.readUtf(256));
        switch (op) {
            case LOG_OP_PUT_DELTA -> {
                int cx = V22Codec.readZigZag(r);
                int cz = V22Codec.readZigZag(r);
                long h = r.readLong();
                Path p = store.deltaFilePath(dim, cx, cz, h);
                if (h != 0L && isValidReplayedBlobOrEvict(p, V22Codec.KIND_DELTA, h)) {
                    int rx = CdnUrlSchema.chunkToBaseCoord(cx);
                    int rz = CdnUrlSchema.chunkToBaseCoord(cz);
                    int localIdx = CdnUrlSchema.localChunkIndex(cx, cz);
                    V22RegionStore.RegionEntry re = store.getOrCreateRegion(dim, rx, rz);
                    Long prev = re.activeDeltas.put(localIdx, h);
                    long floor = re.maxDeltaMtimeBySlot.getOrDefault(localIdx, Long.MIN_VALUE);
                    if (re.baseHash64 != 0L && re.baseFileMtimeMillis > Long.MIN_VALUE) {
                        floor = Math.max(floor, re.baseFileMtimeMillis);
                    }
                    if (prev != null && prev != 0L && prev != h) {
                        Path prevPath = store.deltaFilePath(dim, cx, cz, prev);
                        if (isValidBlobSizeOnDisk(prevPath)) {
                            floor = Math.max(floor, safeGetMtimeMillis(prevPath));
                        }
                        store.scheduleGraceRetirement(new V22RegionStore.BlobKey(V22Codec.KIND_DELTA, dim, cx, cz, prev));
                    }
                    long dm = floor > Long.MIN_VALUE ? stampFileMtimeStrictlyAfter(p, floor) : safeGetMtimeMillis(p);
                    re.recordActiveDeltaMtimeLocked(localIdx, dm);
                    store.graceExpirations.remove(new V22RegionStore.BlobKey(V22Codec.KIND_DELTA, dim, cx, cz, h));
                } else {
                    store.indexDirty.set(true);
                }
            }
            case LOG_OP_PUT_BASE_DIRECT -> {
                int rx = V22Codec.readZigZag(r);
                int rz = V22Codec.readZigZag(r);
                long bh = r.readLong();
                long[] bmp = new long[4];
                for (int i = 0; i < 4; i++) bmp[i] = r.readLong();
                long[] colHashes = r.remaining() > 0 ? readSparseColHashes256(r) : null;
                Path p = store.baseFilePath(dim, rx, rz, bh);
                if (bh != 0L && isValidReplayedBlobOnDiskAndVerify(p, V22Codec.KIND_BASE, bh)) {
                    V22RegionStore.RegionEntry re = store.getOrCreateRegion(dim, rx, rz);
                    long prevBase = re.baseHash64;
                    long floor = re.maxBaseMtimeMillis;
                    if (prevBase != 0L && prevBase != bh) {
                        Path prevPath = store.baseFilePath(dim, rx, rz, prevBase);
                        if (isValidBlobSizeOnDisk(prevPath)) {
                            floor = Math.max(floor, safeGetMtimeMillis(prevPath));
                        }
                        store.scheduleGraceRetirement(new V22RegionStore.BlobKey(V22Codec.KIND_BASE, dim, rx, rz, prevBase));
                    }
                    long bm = floor > Long.MIN_VALUE ? stampFileMtimeStrictlyAfter(p, floor) : safeGetMtimeMillis(p);
                    re.baseHash64 = bh;
                    re.baseFileMtimeMillis = bm;
                    re.observeBaseMtimeLocked(bm);
                    applyBasePresenceAndHashesLocked(re, bmp, colHashes);
                    store.graceExpirations.remove(new V22RegionStore.BlobKey(V22Codec.KIND_BASE, dim, rx, rz, bh));
                    store.enforceActiveDeltasNewerThanBaseLocked(dim, rx, rz, re, bm, true);
                } else {
                    store.indexDirty.set(true);
                }
            }
            case LOG_OP_COMMIT_COMPACTED -> {
                int rx = V22Codec.readZigZag(r);
                int rz = V22Codec.readZigZag(r);
                long bh = r.readLong();
                long[] bmp = new long[4];
                for (int i = 0; i < 4; i++) bmp[i] = r.readLong();
                int removedCount = r.readVarIntCount("removedCount");
                int[] removedIdx = new int[removedCount];
                long[] removedHashes = new long[removedCount];
                for (int i = 0; i < removedCount; i++) {
                    removedIdx[i] = r.readUnsignedByte();
                    removedHashes[i] = r.readLong();
                }
                long[] colHashes = r.remaining() > 0 ? readSparseColHashes256(r) : null;
                Path p = store.baseFilePath(dim, rx, rz, bh);
                if (bh != 0L && isValidReplayedBlobOnDiskAndVerify(p, V22Codec.KIND_BASE, bh)) {
                    V22RegionStore.RegionEntry re = store.getOrCreateRegion(dim, rx, rz);
                    long prevBase = re.baseHash64;
                    long floorStrictBaseMtime = re.maxBaseMtimeMillis;
                    if (prevBase != 0L && prevBase != bh) {
                        Path prevPath = store.baseFilePath(dim, rx, rz, prevBase);
                        if (isValidBlobSizeOnDisk(prevPath)) {
                            floorStrictBaseMtime = Math.max(floorStrictBaseMtime, safeGetMtimeMillis(prevPath));
                        }
                        store.scheduleGraceRetirement(new V22RegionStore.BlobKey(V22Codec.KIND_BASE, dim, rx, rz, prevBase));
                    }
                    long maxAbsorbedMtime = safeGetMtimeMillis(p);
                    for (int i = 0; i < removedCount; i++) {
                        int idx = removedIdx[i];
                        long dh = removedHashes[i];
                        int cx = CdnUrlSchema.chunkXFromBase(rx, idx);
                        int cz = CdnUrlSchema.chunkZFromBase(rz, idx);
                        Path absPath = store.deltaFilePath(dim, cx, cz, dh);
                        if (isValidBlobSizeOnDisk(absPath)) {
                            long absMtime = safeGetMtimeMillis(absPath);
                            maxAbsorbedMtime = Math.max(maxAbsorbedMtime, absMtime);
                            re.observeDeltaMtimeLocked(idx, absMtime);
                        }
                        if (re.activeDeltas.remove(idx, dh)) {
                            re.activeDeltaMtimeBySlot.remove(idx);
                            store.scheduleGraceRetirement(new V22RegionStore.BlobKey(V22Codec.KIND_DELTA, dim, cx, cz, dh));
                        }
                    }
                    ensureFileMtimeAtLeast(p, maxAbsorbedMtime);
                    if (prevBase != bh && floorStrictBaseMtime > Long.MIN_VALUE) {
                        stampFileMtimeStrictlyAfter(p, Math.max(floorStrictBaseMtime, maxAbsorbedMtime - 1L));
                    }
                    long bm = safeGetMtimeMillis(p);
                    re.baseHash64 = bh;
                    re.baseFileMtimeMillis = bm;
                    re.observeBaseMtimeLocked(bm);
                    if (colHashes != null) {
                        applyBasePresenceAndHashesLocked(re, bmp, colHashes);
                    } else {
                        System.arraycopy(bmp, 0, re.basePresenceBitmap, 0, 4);
                        for (int i = 0; i < removedCount; i++) {
                            int idx = removedIdx[i];
                            if ((bmp[idx >>> 6] & (1L << (idx & 63))) != 0L) {
                                re.baseColHashes64[idx] = removedHashes[i];
                            }
                        }
                        for (int idx = 0; idx < V22Codec.COLUMNS_PER_BASE; idx++) {
                            if ((bmp[idx >>> 6] & (1L << (idx & 63))) == 0L) {
                                re.baseColHashes64[idx] = 0L;
                            }
                        }
                    }
                    store.graceExpirations.remove(new V22RegionStore.BlobKey(V22Codec.KIND_BASE, dim, rx, rz, bh));
                    store.enforceActiveDeltasNewerThanBaseLocked(dim, rx, rz, re, bm, true);
                } else {
                    store.indexDirty.set(true);
                }
            }
            default -> throw new IllegalArgumentException("Unknown commit.log op: " + op);
        }
    }

    private static boolean isValidReplayedBlobOnDiskAndVerify(Path file, byte expectedKind, long expectedHash64) {
        return isValidReplayedBlobOrEvict(file, expectedKind, expectedHash64);
    }

    private static void reconcileDiskDirectoryLocked(V22RegionStore store, boolean rebuildActive) throws IOException {
        if (!Files.isDirectory(store.activeDir)) {
            return;
        }
        record Candidate(Path path, long mtimeMillis, long hash64) {}

        try (DirectoryStream<Path> dimDirs = Files.newDirectoryStream(store.activeDir)) {
            for (Path dimDir : dimDirs) {
                String fileName = dimDir.getFileName().toString();
                if (fileName.endsWith(".tmp")) {
                    Files.deleteIfExists(dimDir);
                    continue;
                }
                if (!Files.isDirectory(dimDir)
                        || !CdnUrlSchema.isSafeEncodedDim(fileName, 0, fileName.length())) {
                    continue;
                }
                String dimKey = fileName;
                Map<V22RegionStore.RegionKey, List<Candidate>> baseCandidates = new ConcurrentHashMap<>();
                Map<Long, List<Candidate>> deltaCandidates = new ConcurrentHashMap<>();

                try (DirectoryStream<Path> files = Files.newDirectoryStream(dimDir)) {
                    for (Path f : files) {
                        String name = f.getFileName().toString();
                        if (name.endsWith(".tmp")) {
                            Files.deleteIfExists(f);
                            continue;
                        }
                        if (name.startsWith("r.") && name.endsWith(".v22r")) {
                            String[] parts = name.split("\\.");
                            if (parts.length == 5 && Xxh3Hash64.isHex16(parts[3])) {
                                int rx;
                                int rz;
                                long h;
                                try {
                                    rx = Integer.parseInt(parts[1]);
                                    rz = Integer.parseInt(parts[2]);
                                    h = Xxh3Hash64.parseHex16(parts[3]);
                                } catch (RuntimeException badCoords) {
                                    continue;
                                }
                                if (!rebuildActive) {
                                    if (!isValidBlobSizeOnDisk(f)) {
                                        Files.deleteIfExists(f);
                                        continue;
                                    }
                                    V22RegionStore.RegionEntry re = store.getOrCreateRegion(dimKey, rx, rz);
                                    long fileBm = safeGetMtimeMillis(f);
                                    re.observeBaseMtimeLocked(fileBm);
                                    if (!store.isCurrentlyActiveNormalized(V22Codec.KIND_BASE, dimKey, rx, rz, h)) {
                                        if (re.baseHash64 != 0L && re.baseFileMtimeMillis <= fileBm) {
                                            Path activeBasePath = store.baseFilePath(dimKey, rx, rz, re.baseHash64);
                                            if (isValidBlobSizeOnDisk(activeBasePath)) {
                                                long bumped = stampFileMtimeStrictlyAfter(activeBasePath, fileBm);
                                                re.baseFileMtimeMillis = bumped;
                                                re.observeBaseMtimeLocked(bumped);
                                            }
                                        }
                                        store.scheduleGraceRetirement(
                                                new V22RegionStore.BlobKey(V22Codec.KIND_BASE, dimKey, rx, rz, h));
                                    }
                                } else {
                                    try {
                                        if (!isValidBlobSizeOnDisk(f)) {
                                            Files.deleteIfExists(f);
                                            continue;
                                        }
                                        V22Codec.BlobHeader hdr = V22Codec.peekHeader(f);
                                        if (hdr.kind() == V22Codec.KIND_BASE && hdr.hash64() == h) {
                                            long mtime = Files.getLastModifiedTime(f).toMillis();
                                            baseCandidates.computeIfAbsent(
                                                            new V22RegionStore.RegionKey(dimKey, rx, rz),
                                                            ignored -> new ArrayList<>())
                                                    .add(new Candidate(f, mtime, h));
                                        } else {
                                            LSSLogger.warn("[vss-mctg] Skipping mismatched .v22r header during rebuild: " + name);
                                        }
                                    } catch (Exception corrupt) {
                                        LSSLogger.warn("[vss-mctg] Skipping corrupt .v22r file during rebuild ("
                                                + name + "): " + corrupt.getMessage());
                                    }
                                }
                            }
                        } else if (name.startsWith("c.") && name.endsWith(".v22c")) {
                            String[] parts = name.split("\\.");
                            if (parts.length == 5 && Xxh3Hash64.isHex16(parts[3])) {
                                int cx;
                                int cz;
                                long h;
                                try {
                                    cx = Integer.parseInt(parts[1]);
                                    cz = Integer.parseInt(parts[2]);
                                    h = Xxh3Hash64.parseHex16(parts[3]);
                                } catch (RuntimeException badCoords) {
                                    continue;
                                }
                                if (!rebuildActive) {
                                    if (!isValidBlobSizeOnDisk(f)) {
                                        Files.deleteIfExists(f);
                                        continue;
                                    }
                                    int rx = CdnUrlSchema.chunkToBaseCoord(cx);
                                    int rz = CdnUrlSchema.chunkToBaseCoord(cz);
                                    int localIdx = CdnUrlSchema.localChunkIndex(cx, cz);
                                    V22RegionStore.RegionEntry re = store.getOrCreateRegion(dimKey, rx, rz);
                                    long fileDm = safeGetMtimeMillis(f);
                                    re.observeDeltaMtimeLocked(localIdx, fileDm);
                                    if (!store.isCurrentlyActiveNormalized(V22Codec.KIND_DELTA, dimKey, cx, cz, h)) {
                                        Long activeDh = re.activeDeltas.get(localIdx);
                                        if (activeDh != null && activeDh != 0L) {
                                            Path activeDeltaPath = store.deltaFilePath(dimKey, cx, cz, activeDh);
                                            if (isValidBlobSizeOnDisk(activeDeltaPath) && safeGetMtimeMillis(activeDeltaPath) <= fileDm) {
                                                long bumped = stampFileMtimeStrictlyAfter(
                                                        activeDeltaPath,
                                                        Math.max(fileDm, re.baseHash64 != 0L ? re.baseFileMtimeMillis : Long.MIN_VALUE));
                                                re.recordActiveDeltaMtimeLocked(localIdx, bumped);
                                            }
                                        }
                                        store.scheduleGraceRetirement(
                                                new V22RegionStore.BlobKey(V22Codec.KIND_DELTA, dimKey, cx, cz, h));
                                    }
                                } else {
                                    try {
                                        if (!isValidBlobSizeOnDisk(f)) {
                                            Files.deleteIfExists(f);
                                            continue;
                                        }
                                        V22Codec.BlobHeader hdr = V22Codec.peekHeader(f);
                                        if (hdr.kind() == V22Codec.KIND_DELTA && hdr.hash64() == h) {
                                            long mtime = Files.getLastModifiedTime(f).toMillis();
                                            long packedChunk = CdnUrlSchema.packCoords(cx, cz);
                                            deltaCandidates.computeIfAbsent(packedChunk, ignored -> new ArrayList<>())
                                                    .add(new Candidate(f, mtime, h));
                                        } else {
                                            LSSLogger.warn("[vss-mctg] Skipping mismatched .v22c header during rebuild: " + name);
                                        }
                                    } catch (Exception corrupt) {
                                        LSSLogger.warn("[vss-mctg] Skipping corrupt .v22c file during rebuild ("
                                                + name + "): " + corrupt.getMessage());
                                    }
                                }
                            }
                        }
                    }
                }

                if (rebuildActive) {
                    for (var e : baseCandidates.entrySet()) {
                        V22RegionStore.RegionKey rk = e.getKey();
                        List<Candidate> list = e.getValue();
                        list.sort(Comparator.comparingLong(Candidate::mtimeMillis).reversed());
                        V22RegionStore.RegionEntry re = store.getOrCreateRegion(dimKey, rk.regionX(), rk.regionZ());
                        int winnerIdx = -1;
                        for (int i = 0; i < list.size(); i++) {
                            Candidate c = list.get(i);
                            try {
                                V22Codec.BasePayload decoded =
                                        V22Codec.decodeBase(Files.readAllBytes(c.path()), c.hash64());
                                re.baseHash64 = c.hash64();
                                re.baseFileMtimeMillis = c.mtimeMillis();
                                re.observeBaseMtimeLocked(c.mtimeMillis());
                                System.arraycopy(decoded.presenceBitmap(), 0, re.basePresenceBitmap, 0, 4);
                                long[] derived = V22Codec.deriveBaseColumnHashes(decoded);
                                System.arraycopy(derived, 0, re.baseColHashes64, 0, V22Codec.COLUMNS_PER_BASE);
                                winnerIdx = i;
                                break;
                            } catch (Exception badBody) {
                                LSSLogger.warn("[vss-mctg] Skipping corrupt .v22r body during rebuild ("
                                        + c.path().getFileName() + "): " + badBody.getMessage());
                            }
                        }
                        if (winnerIdx >= 0) {
                            for (int i = 0; i < list.size(); i++) {
                                if (i != winnerIdx) {
                                    store.scheduleGraceRetirement(new V22RegionStore.BlobKey(
                                            V22Codec.KIND_BASE, dimKey, rk.regionX(), rk.regionZ(), list.get(i).hash64()));
                                }
                            }
                            store.indexDirty.set(true);
                        } else {
                            Arrays.fill(re.basePresenceBitmap, 0L);
                            Arrays.fill(re.baseColHashes64, 0L);
                        }
                    }

                    for (var e : deltaCandidates.entrySet()) {
                        int cx = CdnUrlSchema.unpackX(e.getKey());
                        int cz = CdnUrlSchema.unpackZ(e.getKey());
                        int rx = CdnUrlSchema.chunkToBaseCoord(cx);
                        int rz = CdnUrlSchema.chunkToBaseCoord(cz);
                        int localIdx = CdnUrlSchema.localChunkIndex(cx, cz);
                        List<Candidate> list = e.getValue();
                        list.sort(Comparator.comparingLong(Candidate::mtimeMillis).reversed());
                        Candidate winner = list.get(0);
                        V22RegionStore.RegionEntry re = store.getOrCreateRegion(dimKey, rx, rz);

                        re.observeDeltaMtimeLocked(localIdx, winner.mtimeMillis());
                        // Filter out pre-Base grace-period .v22c files (mtime <= active Base mtime)!
                        if (re.baseHash64 != 0L && winner.mtimeMillis() <= re.baseFileMtimeMillis) {
                            for (Candidate c : list) {
                                store.scheduleGraceRetirement(
                                        new V22RegionStore.BlobKey(V22Codec.KIND_DELTA, dimKey, cx, cz, c.hash64()));
                            }
                            continue;
                        }

                        re.activeDeltas.put(localIdx, winner.hash64());
                        re.recordActiveDeltaMtimeLocked(localIdx, winner.mtimeMillis());
                        for (int i = 1; i < list.size(); i++) {
                            store.scheduleGraceRetirement(new V22RegionStore.BlobKey(
                                    V22Codec.KIND_DELTA, dimKey, cx, cz, list.get(i).hash64()));
                        }
                        store.indexDirty.set(true);
                    }
                }
            }
        }
    }
}
