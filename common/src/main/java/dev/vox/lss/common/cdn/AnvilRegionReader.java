package dev.vox.lss.common.cdn;

import dev.vox.lss.common.LSSLogger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Shared, pure-Java 21 Anvil {@code .mca} / external {@code .mcc} region reader (zero Minecraft
 * dependency) used by NeoForge and Paper on-demand LOD services and offline tools.
 *
 * <p>Provides allocation-light 4 KiB location-header existence probing (for both {@code 8×8}
 * sub-tiles and {@code 16×16} v22 Base regions) and safe bounded compressed chunk extraction.
 */
public final class AnvilRegionReader {
    public static final int MCA_SECTOR_BYTES = 4096;
    public static final int MCA_HEADER_BYTES = 4096;
    public static final int MAX_CHUNK_COMPRESSED_BYTES = 16 * 1024 * 1024; // 16 MiB

    public static final int COMPRESSION_GZIP = 1;
    public static final int COMPRESSION_ZLIB = 2;
    public static final int COMPRESSION_UNCOMPRESSED = 3;

    private static final int MAX_HEADER_CACHE_ENTRIES = 2048;
    private static final long HEADER_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long[] EMPTY_TILE_MASKS = new long[16];
    private static final long[][] EMPTY_QUAD_BITMAPS = new long[4][4];

    /**
     * Immutable parsed snapshot of a 4 KiB {@code .mca} sector-location header (16 {@code 8×8}
     * sub-tile masks + {@code 4} {@code 16×16} v22 Base quadrant bitmaps) tagged with {@code mtimeMillis}
     * and {@code fileSize} for zero-main-thread-I/O caching in NeoForge and Paper backends.
     */
    public static final class McaHeaderSnapshot {
        public static final McaHeaderSnapshot MISSING =
                new McaHeaderSnapshot(false, -1L, -1L, EMPTY_TILE_MASKS, EMPTY_QUAD_BITMAPS);

        private final boolean exists;
        private final long fileSize;
        private final long mtimeMillis;
        private final long[] tileMasks16;
        private final long[][] quadBitmaps4;

        McaHeaderSnapshot(
                boolean exists,
                long fileSize,
                long mtimeMillis,
                long[] tileMasks16,
                long[][] quadBitmaps4) {
            this.exists = exists;
            this.fileSize = fileSize;
            this.mtimeMillis = mtimeMillis;
            this.tileMasks16 = tileMasks16;
            this.quadBitmaps4 = quadBitmaps4;
        }

        public boolean exists() {
            return exists;
        }

        public long fileSize() {
            return fileSize;
        }

        public long mtimeMillis() {
            return mtimeMillis;
        }

        public long tile8x8ExistenceMask(int tileX, int tileZ) {
            if (!exists || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) {
                return 0L;
            }
            return tileMasks16[(tileZ << 2) | tileX];
        }

        public long[] base16x16ExistenceBitmap(int quadX0_1, int quadZ0_1) {
            if (!exists || (quadX0_1 & ~1) != 0 || (quadZ0_1 & ~1) != 0) {
                return new long[4];
            }
            return quadBitmaps4[(quadZ0_1 << 1) | quadX0_1].clone();
        }
    }

    /**
     * Bounded, thread-safe {@code mtime}/{@code fileSize}-validated 4 KiB {@code .mca} sector-header
     * cache with configurable stat-refresh interval (allowing background schedulers to amortize both
     * 4 KiB reads and filesystem {@code stat()} calls, while {@link #peekSnapshot(Path)} performs
     * 100% pure-RAM lookups with zero disk I/O).
     */
    public static final class HeaderCache {
        private record Entry(long nextStatNanos, long expireAtNanos, McaHeaderSnapshot snapshot) {}

        private final int maxEntries;
        private final long statRefreshIntervalNanos;
        private final long ttlNanos;
        private final ConcurrentHashMap<Path, Entry> map = new ConcurrentHashMap<>();

        public HeaderCache(int maxEntries, long statRefreshIntervalNanos) {
            this(maxEntries, statRefreshIntervalNanos, HEADER_CACHE_TTL_NANOS);
        }

        public HeaderCache(int maxEntries, long statRefreshIntervalNanos, long ttlNanos) {
            this.maxEntries = Math.max(16, maxEntries);
            this.statRefreshIntervalNanos = Math.max(0L, statRefreshIntervalNanos);
            this.ttlNanos = Math.max(TimeUnit.SECONDS.toNanos(1), ttlNanos);
        }

        /** Pure-RAM O(1) lookup (zero disk or stat I/O); returns {@code null} on cache miss or expiry. */
        public McaHeaderSnapshot peekSnapshot(Path mcaPath) {
            if (mcaPath == null) return null;
            Entry e = map.get(mcaPath.toAbsolutePath().normalize());
            if (e == null || (System.nanoTime() - e.expireAtNanos()) >= 0L) {
                return null;
            }
            return e.snapshot();
        }

        /** Loads or refreshes the 4 KiB header snapshot (re-reading bytes only when mtime or size changed). */
        public McaHeaderSnapshot readSnapshot(Path mcaPath) {
            if (mcaPath == null) {
                return McaHeaderSnapshot.MISSING;
            }
            Path key = mcaPath.toAbsolutePath().normalize();
            long nowNanos = System.nanoTime();
            Entry existing = map.get(key);
            if (existing != null
                    && statRefreshIntervalNanos > 0L
                    && (nowNanos - existing.nextStatNanos()) < 0L
                    && (nowNanos - existing.expireAtNanos()) < 0L) {
                return existing.snapshot();
            }

            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(mcaPath, BasicFileAttributes.class);
            } catch (IOException missing) {
                putBounded(key, new Entry(
                        nowNanos + statRefreshIntervalNanos,
                        nowNanos + ttlNanos,
                        McaHeaderSnapshot.MISSING), nowNanos);
                return McaHeaderSnapshot.MISSING;
            }
            long fileSize = attrs.size();
            long mtimeMs = attrs.lastModifiedTime().toMillis();
            if (!attrs.isRegularFile() || fileSize < MCA_HEADER_BYTES) {
                McaHeaderSnapshot invalid = new McaHeaderSnapshot(
                        false, fileSize, mtimeMs, EMPTY_TILE_MASKS, EMPTY_QUAD_BITMAPS);
                putBounded(key, new Entry(
                        nowNanos + statRefreshIntervalNanos,
                        nowNanos + ttlNanos,
                        invalid), nowNanos);
                return invalid;
            }
            if (existing != null
                    && existing.snapshot().exists()
                    && existing.snapshot().fileSize() == fileSize
                    && existing.snapshot().mtimeMillis() == mtimeMs) {
                // Header bytes unchanged on disk — extend stat/TTL window with zero FileChannel open!
                Entry refreshed = new Entry(
                        nowNanos + statRefreshIntervalNanos,
                        nowNanos + ttlNanos,
                        existing.snapshot());
                map.put(key, refreshed);
                return existing.snapshot();
            }

            McaHeaderSnapshot loaded = parseMcaHeaderFromDisk(mcaPath, mtimeMs);
            putBounded(key, new Entry(
                    nowNanos + statRefreshIntervalNanos,
                    nowNanos + ttlNanos,
                    loaded), nowNanos);
            return loaded;
        }

        public long readTile8x8ExistenceMask(Path mcaPath, int tileX, int tileZ) {
            if (mcaPath == null || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) {
                return 0L;
            }
            return readSnapshot(mcaPath).tile8x8ExistenceMask(tileX, tileZ);
        }

        public void clear() {
            map.clear();
        }

        public int size() {
            return map.size();
        }

        private void putBounded(Path key, Entry entry, long nowNanos) {
            if (map.size() >= maxEntries && !map.containsKey(key)) {
                Iterator<Map.Entry<Path, Entry>> it = map.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<Path, Entry> e = it.next();
                    if ((nowNanos - e.getValue().expireAtNanos()) >= 0L) {
                        it.remove();
                    }
                }
                if (map.size() >= maxEntries) {
                    Iterator<Path> evictIt = map.keySet().iterator();
                    if (evictIt.hasNext()) {
                        evictIt.next();
                        evictIt.remove();
                    }
                }
            }
            map.put(key, entry);
        }
    }

    private static final HeaderCache DEFAULT_HEADER_CACHE = new HeaderCache(MAX_HEADER_CACHE_ENTRIES, 0L, HEADER_CACHE_TTL_NANOS);

    /**
     * Mutable per-region Anvil metadata caching 16×64-bit tile existence masks alongside atomic
     * per-slot {@code nonFull} and {@code convertible} classification bitmaps shared by NeoForge
     * and Paper on-demand LOD services.
     */
    public static final class McaRegionMeta {
        public final long lastModifiedMillis;
        public final long fileSizeBytes;
        private final long[] existenceMasks; // len 16
        private final AtomicLongArray nonFullMasks = new AtomicLongArray(16);
        private final AtomicLongArray convertibleMasks = new AtomicLongArray(16);

        public McaRegionMeta(long lastModifiedMillis, long fileSizeBytes, long[] existenceMasks) {
            this.lastModifiedMillis = lastModifiedMillis;
            this.fileSizeBytes = fileSizeBytes;
            this.existenceMasks = existenceMasks;
        }

        public long existenceMask(int tileIdx) {
            return existenceMasks[tileIdx];
        }

        public long nonFullMask(int tileIdx) {
            return nonFullMasks.get(tileIdx);
        }

        public long convertibleMask(int tileIdx) {
            return convertibleMasks.get(tileIdx);
        }

        public void addNonFull(int tileIdx, long bits) {
            orBits(nonFullMasks, tileIdx, bits);
        }

        public void addConvertible(int tileIdx, long bits) {
            orBits(convertibleMasks, tileIdx, bits);
        }

        public void clearSlot(int tileIdx, long bit) {
            long mask = ~bit;
            andBits(nonFullMasks, tileIdx, mask);
            andBits(convertibleMasks, tileIdx, mask);
        }

        private static void orBits(AtomicLongArray arr, int idx, long bits) {
            if (bits == 0L) return;
            long prev, next;
            do {
                prev = arr.get(idx);
                next = prev | bits;
            } while (prev != next && !arr.compareAndSet(idx, prev, next));
        }

        private static void andBits(AtomicLongArray arr, int idx, long mask) {
            long prev, next;
            do {
                prev = arr.get(idx);
                next = prev & mask;
            } while (prev != next && !arr.compareAndSet(idx, prev, next));
        }
    }

    /** Bounded {@code mtime}/{@code fileSize}-validated cache of {@link McaRegionMeta} entries. */
    public static final class McaRegionMetaCache {
        private final int maxEntries;
        private final ConcurrentHashMap<Path, McaRegionMeta> map = new ConcurrentHashMap<>();

        public McaRegionMetaCache(int maxEntries) {
            this.maxEntries = Math.max(1, maxEntries);
        }

        public McaRegionMeta lookupOrLoad(Path mcaPath) {
            if (mcaPath == null) return null;
            Path key = mcaPath.toAbsolutePath().normalize();
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(key, BasicFileAttributes.class);
            } catch (IOException missing) {
                map.remove(key);
                return null;
            }
            long size = attrs.size();
            long mtime = attrs.lastModifiedTime().toMillis();
            if (!attrs.isRegularFile() || size < MCA_HEADER_BYTES) {
                map.remove(key);
                return null;
            }
            McaRegionMeta cached = map.get(key);
            if (cached != null && cached.fileSizeBytes == size && cached.lastModifiedMillis == mtime) {
                return cached;
            }
            byte[] header = new byte[MCA_HEADER_BYTES];
            try (FileChannel ch = FileChannel.open(key, StandardOpenOption.READ)) {
                long realSize = ch.size();
                if (realSize < MCA_HEADER_BYTES) {
                    map.remove(key);
                    return null;
                }
                ByteBuffer buf = ByteBuffer.wrap(header);
                while (buf.hasRemaining()) {
                    if (ch.read(buf) < 0) {
                        map.remove(key);
                        return null;
                    }
                }
                long[] masks = new long[16];
                for (int tz = 0; tz < 4; tz++) {
                    for (int tx = 0; tx < 4; tx++) {
                        masks[(tz << 2) | tx] = parseHeaderTile8x8Mask(header, realSize, tx, tz);
                    }
                }
                McaRegionMeta fresh = new McaRegionMeta(mtime, realSize, masks);
                if (map.size() >= maxEntries) {
                    Iterator<Path> it = map.keySet().iterator();
                    if (it.hasNext()) {
                        map.remove(it.next());
                    }
                }
                map.put(key, fresh);
                return fresh;
            } catch (IOException ioe) {
                return null;
            }
        }

        public void clearChunkSlot(Path mcaPath, int chunkX, int chunkZ) {
            if (mcaPath == null) return;
            McaRegionMeta meta = map.get(mcaPath.toAbsolutePath().normalize());
            if (meta != null) {
                int tx = (chunkX >> 3) & 3;
                int tz = (chunkZ >> 3) & 3;
                int slot = ((chunkZ & 7) << 3) | (chunkX & 7);
                meta.clearSlot((tz << 2) | tx, 1L << slot);
            }
        }

        public void clear() {
            map.clear();
        }
    }

    private AnvilRegionReader() {}

    /** Raw compressed chunk payload extracted from an {@code .mca} sector or external {@code .mcc} file. */
    public record RawChunkData(
            int chunkX,
            int chunkZ,
            int compressionVersionId,
            byte[] compressedBytes
    ) {}

    public static Path regionFilePath(Path regionDir, int mcaRegionX, int mcaRegionZ) {
        return regionDir.resolve("r." + mcaRegionX + "." + mcaRegionZ + ".mca");
    }

    /**
     * Reads ONLY the 4 KiB Anvil location header of {@code mcaPath} and returns a 64-bit existence
     * mask for the {@code 8×8} tile {@code (tileX, tileZ)} ({@code tileX, tileZ ∈ 0..3}), where
     * bit {@code (dz << 3) | dx} is set iff the chunk has a valid non-empty sector entry.
     */
    public static long readTile8x8ExistenceMask(Path mcaPath, int tileX, int tileZ) {
        return DEFAULT_HEADER_CACHE.readTile8x8ExistenceMask(mcaPath, tileX, tileZ);
    }

    /** Loads or returns the {@code mtime}/{@code fileSize}-validated 4 KiB header snapshot for {@code mcaPath}. */
    public static McaHeaderSnapshot readHeaderSnapshot(Path mcaPath) {
        return DEFAULT_HEADER_CACHE.readSnapshot(mcaPath);
    }

    /** Pure-RAM O(1) lookup into the shared header cache (zero disk I/O); returns {@code null} on cache miss. */
    public static McaHeaderSnapshot peekCachedHeaderSnapshot(Path mcaPath) {
        return DEFAULT_HEADER_CACHE.peekSnapshot(mcaPath);
    }

    public static void clearHeaderCache() {
        DEFAULT_HEADER_CACHE.clear();
    }

    public static long parseHeaderTile8x8Mask(byte[] header4096, long fileSize, int tileX, int tileZ) {
        if (header4096 == null || header4096.length < MCA_HEADER_BYTES || fileSize < MCA_HEADER_BYTES
                || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) {
            return 0L;
        }
        ByteBuffer buf = ByteBuffer.wrap(header4096, 0, MCA_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        int baseLx = tileX << 3;
        int baseLz = tileZ << 3;
        long mask = 0L;
        for (int dz = 0; dz < 8; dz++) {
            int lz = baseLz + dz;
            for (int dx = 0; dx < 8; dx++) {
                int lx = baseLx + dx;
                if (isValidLocationEntry(buf.getInt(((lz << 5) | lx) << 2), fileSize)) {
                    mask |= (1L << ((dz << 3) | dx));
                }
            }
        }
        return mask;
    }

    /**
     * Reads ONLY the 4 KiB Anvil location header for the {@code .mca} file containing the {@code 16×16}
     * v22 Base region {@code (baseRx16, baseRz16)} and returns a {@code long[4]} (256-bit) existence
     * bitmap indexed by {@code (dz << 4) | dx}.
     */
    public static long[] readBase16x16ExistenceBitmap(Path regionDir, int baseRx16, int baseRz16) {
        if (regionDir == null) {
            return new long[4];
        }
        int mcaRx = baseRx16 >> 1;
        int mcaRz = baseRz16 >> 1;
        Path mcaPath = regionFilePath(regionDir, mcaRx, mcaRz);
        McaHeaderSnapshot hdr = DEFAULT_HEADER_CACHE.readSnapshot(mcaPath);
        return hdr.base16x16ExistenceBitmap(baseRx16 & 1, baseRz16 & 1);
    }

    private static McaHeaderSnapshot parseMcaHeaderFromDisk(Path mcaPath, long mtimeMs) {
        try (FileChannel ch = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            long realSize = ch.size();
            if (realSize < MCA_HEADER_BYTES) {
                return new McaHeaderSnapshot(false, realSize, mtimeMs, EMPTY_TILE_MASKS, EMPTY_QUAD_BITMAPS);
            }
            byte[] header = readFully(ch, 0L, MCA_HEADER_BYTES);
            if (header == null) {
                return new McaHeaderSnapshot(false, realSize, mtimeMs, EMPTY_TILE_MASKS, EMPTY_QUAD_BITMAPS);
            }
            long[] tileMasks = new long[16];
            long[][] quadBitmaps = new long[4][4];
            ByteBuffer buf = ByteBuffer.wrap(header, 0, MCA_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
            for (int lz = 0; lz < 32; lz++) {
                int tz = lz >>> 3;
                int dz8 = lz & 7;
                int qz = lz >>> 4;
                int dz16 = lz & 15;
                for (int lx = 0; lx < 32; lx++) {
                    if (isValidLocationEntry(buf.getInt(((lz << 5) | lx) << 2), realSize)) {
                        int tx = lx >>> 3;
                        int dx8 = lx & 7;
                        tileMasks[(tz << 2) | tx] |= (1L << ((dz8 << 3) | dx8));

                        int qx = lx >>> 4;
                        int dx16 = lx & 15;
                        int bit16 = (dz16 << 4) | dx16;
                        quadBitmaps[(qz << 1) | qx][bit16 >>> 6] |= (1L << (bit16 & 63));
                    }
                }
            }
            return new McaHeaderSnapshot(true, realSize, mtimeMs, tileMasks, quadBitmaps);
        } catch (IOException ignored) {
            return McaHeaderSnapshot.MISSING;
        }
    }

    /**
     * Reads all existing chunks in an {@code 8×8} tile matching {@code filterMask64} (pass {@code -1L} for all).
     */
    public static List<RawChunkData> readTile8x8Chunks(
            Path regionDir,
            int mcaRx,
            int mcaRz,
            int tileX,
            int tileZ,
            long filterMask64,
            BooleanSupplier cancelled) {
        if (regionDir == null || filterMask64 == 0L || tileX < 0 || tileX > 3 || tileZ < 0 || tileZ > 3) {
            return List.of();
        }
        Path mcaPath = regionFilePath(regionDir, mcaRx, mcaRz);
        if (!Files.isRegularFile(mcaPath)) {
            return List.of();
        }
        try (FileChannel ch = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            long fileSize = ch.size();
            if (fileSize < MCA_HEADER_BYTES) {
                return List.of();
            }
            byte[] header = readFully(ch, 0L, MCA_HEADER_BYTES);
            if (header == null) {
                return List.of();
            }
            ByteBuffer buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
            int baseLx = tileX << 3;
            int baseLz = tileZ << 3;
            int minCx = (mcaRx << 5) + baseLx;
            int minCz = (mcaRz << 5) + baseLz;
            List<RawChunkData> out = new ArrayList<>(Long.bitCount(filterMask64));
            for (int dz = 0; dz < 8; dz++) {
                for (int dx = 0; dx < 8; dx++) {
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        return out;
                    }
                    int bit = (dz << 3) | dx;
                    if ((filterMask64 & (1L << bit)) == 0L) {
                        continue;
                    }
                    int loc = buf.getInt((((baseLz + dz) << 5) | (baseLx + dx)) << 2);
                    if (loc == 0) continue;
                    RawChunkData raw = readChunkFromChannel(ch, regionDir, fileSize, loc, minCx + dx, minCz + dz);
                    if (raw != null) {
                        out.add(raw);
                    }
                }
            }
            return out;
        } catch (IOException ignored) {
            return List.of();
        }
    }

    /** Reads a single chunk from an open {@code .mca} channel (transparently handling external {@code .mcc}). */
    public static RawChunkData readChunkFromChannel(
            FileChannel ch, Path regionDir, long fileSize, int loc, int cx, int cz) {
        int sectorOffset = (loc >>> 8) & 0x00FF_FFFF;
        int sectorCount = loc & 0xFF;
        if (sectorOffset < 2 || sectorCount < 1) {
            return null;
        }
        long byteOffset = (long) sectorOffset * MCA_SECTOR_BYTES;
        if (byteOffset + 5L > fileSize) {
            return null;
        }
        try {
            byte[] chunkHdr = readFully(ch, byteOffset, 5);
            if (chunkHdr == null) {
                return null;
            }
            ByteBuffer hb = ByteBuffer.wrap(chunkHdr).order(ByteOrder.BIG_ENDIAN);
            int length = hb.getInt(0);
            int compressionByte = hb.get(4) & 0xFF;
            if (length < 1) {
                return null;
            }
            boolean external = (compressionByte & 0x80) != 0;
            int versionId = compressionByte & 0x7F;
            if (external) {
                if (regionDir == null) return null;
                Path extFile = regionDir.resolve("c." + cx + "." + cz + ".mcc");
                byte[] extBytes = readBoundedRegularFile(extFile, MAX_CHUNK_COMPRESSED_BYTES);
                return extBytes == null ? null : new RawChunkData(cx, cz, versionId, extBytes);
            }
            int payloadLen = length - 1;
            if (payloadLen <= 0 || payloadLen > MAX_CHUNK_COMPRESSED_BYTES) {
                return null;
            }
            if (sectorCount < 255 && (long) length + 4L > (long) sectorCount * MCA_SECTOR_BYTES) {
                return null;
            }
            if (byteOffset + 5L + payloadLen > fileSize) {
                return null;
            }
            byte[] compressed = readFully(ch, byteOffset + 5L, payloadLen);
            return compressed == null ? null : new RawChunkData(cx, cz, versionId, compressed);
        } catch (IOException ignored) {
            return null;
        }
    }

    /** Opens a pure-Java decompressed stream for GZip (1), Zlib (2), or Uncompressed (3) Anvil chunks. */
    public static InputStream openStandardDecompressedStream(RawChunkData raw) throws IOException {
        if (raw == null || raw.compressedBytes() == null || raw.compressedBytes().length == 0) {
            return null;
        }
        ByteArrayInputStream bais = new ByteArrayInputStream(raw.compressedBytes());
        return switch (raw.compressionVersionId()) {
            case COMPRESSION_GZIP -> new GZIPInputStream(bais);
            case COMPRESSION_ZLIB -> new InflaterInputStream(bais);
            case COMPRESSION_UNCOMPRESSED -> bais;
            default -> null;
        };
    }

    public static byte[] readBoundedRegularFile(Path path, int maxBytes) {
        if (path == null || maxBytes <= 0 || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            long extLen = Files.size(path);
            if (extLen <= 0L || extLen > maxBytes) {
                return null;
            }
            try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(extLen, 8192L));
                byte[] buf = new byte[8192];
                long total = 0L;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > maxBytes) {
                        LSSLogger.warn("[vss-mctg] Skipping oversized external chunk file "
                                + path.getFileName() + " (exceeded " + maxBytes + " byte cap)");
                        return null;
                    }
                    baos.write(buf, 0, n);
                }
                return total == 0L ? null : baos.toByteArray();
            }
        } catch (IOException ignored) {
            return null;
        }
    }

    public static byte[] readFully(FileChannel ch, long position, int length) throws IOException {
        byte[] out = new byte[length];
        ByteBuffer dst = ByteBuffer.wrap(out);
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n < 0) {
                return null;
            }
            pos += n;
        }
        return out;
    }

    private static boolean isValidLocationEntry(int loc, long fileSize) {
        if (loc == 0) return false;
        int sectorOffset = (loc >>> 8) & 0x00FF_FFFF;
        int sectorCount = loc & 0xFF;
        if (sectorOffset < 2 || sectorCount < 1) return false;
        return (long) sectorOffset * MCA_SECTOR_BYTES + 5L <= fileSize;
    }
}
