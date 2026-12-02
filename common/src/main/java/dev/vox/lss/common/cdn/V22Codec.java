package dev.vox.lss.common.cdn;

import dev.vox.lss.common.store.ZstdRuntime;
import dev.vox.lss.common.wire.IdentityDictionary;
import dev.vox.lss.common.wire.WireBytes;
import dev.vox.lss.common.wire.WireFormatException;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Unified {@code vss-mctg} v22 binary terrain codec for both:
 * <ul>
 *   <li><b>{@code .v22r} Base ({@link #KIND_BASE})</b>: {@code 16×16} chunks × full world height
 *       with a 256-bit column presence bitmap, a single region-wide shared string dictionary, and
 *       whole-pack Zstd level 3 compression;</li>
 *   <li><b>{@code .v22c} Delta ({@link #KIND_DELTA})</b>: {@code 1×1} chunk × full world height,
 *       where an all-air column is represented naturally by {@code 0} populated sections (no Y-band
 *       slicing, no {@code CLEARED} special case).</li>
 * </ul>
 *
 * <p>Wire framing begins with a fixed <b>19-byte plaintext header</b>:
 * <pre>
 *   [0..3]   int32 BE  magic   = 0x564D4C32 ("VML2")
 *   [4]      uint8     version = 22
 *   [5]      uint8     kind    = 0 (BASE .v22r) | 1 (DELTA .v22c)
 *   [6]      uint8     codec   = 0 (RAW)        | 1 (ZSTD)
 *   [7..10]  int32 BE  rawLen  = uncompressed payload length in bytes
 *   [11..18] int64 BE  hash64  = non-zero XXH3-64 of uncompressed payload
 * </pre>
 */
public final class V22Codec {
    public static final int MAGIC = 0x564D4C32; // "VML2"
    public static final int FORMAT_VERSION = 22;
    public static final int HEADER_BYTES = 19;
    public static final int DEFAULT_ZSTD_LEVEL = 3;

    public static final byte KIND_BASE = 0;
    public static final byte KIND_DELTA = 1;

    public static final byte CODEC_RAW = 0;
    public static final byte CODEC_ZSTD = 1;

    public static final int COLUMNS_PER_BASE = CdnUrlSchema.COLUMNS_PER_BASE; // 256
    public static final int PRESENCE_BITMAP_LONGS = 4;                        // 256 bits
    /** Voxy 1.21.1 LOD-0 WorldEngine packs (sectionY >> 1) into 8 signed bits → [-256, 255] (512 sections). */
    public static final int VOXY_MIN_SAFE_SECTION_Y = -256;
    public static final int VOXY_MAX_SAFE_SECTION_Y = 255;
    public static final int MAX_SECTIONS_PER_COLUMN = VOXY_MAX_SAFE_SECTION_Y - VOXY_MIN_SAFE_SECTION_Y + 1;
    public static final int MAX_DELTA_DICT_ENTRIES = 65_536;
    public static final int MAX_BASE_DICT_ENTRIES = 131_072;
    public static final int MAX_IDENTITY_BYTES = 1024;
    public static final int LIGHT_ARRAY_BYTES = 2048;

    public static final int MAX_DELTA_RAW_BYTES = 8 * 1024 * 1024;   // 8 MiB
    public static final int MAX_BASE_RAW_BYTES = 64 * 1024 * 1024;   // 64 MiB
    public static final int MAX_WIRE_BYTES = MAX_BASE_RAW_BYTES + 65_536;

    public static final class ZstdUnavailableWireException extends WireFormatException {
        public ZstdUnavailableWireException(String message) {
            super(message);
        }
    }

    private static final long[] EMPTY_LONGS = new long[0];

    private static final class PackScratch {
        final int[] blockCells = new int[4096];
        final int[] biomeCells = new int[64];
        final LinkedHashMap<String, Integer> localPal = new LinkedHashMap<>(32);
    }

    private static final ThreadLocal<PackScratch> PACK_SCRATCH = ThreadLocal.withInitial(PackScratch::new);

    /** Owned by one decode worker. Decoded palettes, strings and light arrays own their data. */
    public static final class DecodeScratch {
        private static final int RETAIN_LIMIT = 4 * 1024 * 1024;
        private byte[] buffer = new byte[0];

        byte[] bufferFor(int length) {
            if (length > RETAIN_LIMIT) return new byte[length];
            if (length > buffer.length) {
                int capacity = Integer.highestOneBit(Math.max(2, length) - 1) << 1;
                buffer = new byte[capacity];
            }
            return buffer;
        }
    }

    private record RawSlice(byte[] buf, int offset, int limit) {}

    private V22Codec() {}

    /** Parsed 19-byte outer header. */
    public record BlobHeader(
            byte kind,
            byte codec,
            int rawLength,
            long hash64
    ) {
        public String hashHex16() {
            return Xxh3Hash64.toHex16(hash64);
        }
    }

    /** Framed compressed output ready for atomic disk write and CDN/tunnel serving. */
    public record EncodedBlob(
            byte kind,
            byte codec,
            int rawLength,
            long hash64,
            String hashHex16,
            byte[] wireBytes
    ) {}

    /**
     * One 16×16×16 section with dictionary-indexed block &amp; biome palettes and optional
     * 2048-byte nibble light arrays. Pure Java — zero Minecraft classpath dependency.
     */
    public record EncodedSection(
            int sectionY,
            int nonEmptyBlockCount,
            int[] blockPaletteDictIndices,
            long[] blockStorageLongs,
            int blockBitsPerEntry,
            int[] biomePaletteDictIndices,
            long[] biomeStorageLongs,
            int biomeBitsPerEntry,
            byte[] blockLight,
            byte[] skyLight
    ) {
        public EncodedSection {
            if (blockPaletteDictIndices == null || blockPaletteDictIndices.length == 0) {
                throw new IllegalArgumentException("blockPaletteDictIndices cannot be empty");
            }
            if (biomePaletteDictIndices == null || biomePaletteDictIndices.length == 0) {
                throw new IllegalArgumentException("biomePaletteDictIndices cannot be empty");
            }
            if (blockLight != null && blockLight.length != LIGHT_ARRAY_BYTES) {
                throw new IllegalArgumentException("blockLight must be 2048 bytes");
            }
            if (skyLight != null && skyLight.length != LIGHT_ARRAY_BYTES) {
                throw new IllegalArgumentException("skyLight must be 2048 bytes");
            }
        }
    }

    /** Full-height 1×1 chunk column payload (`.v22c` Delta). {@code sections.isEmpty()} = all-air column. */
    public record ColumnPayload(
            int chunkX,
            int chunkZ,
            int minSectionY,
            int maxSectionY,
            boolean hasSkyLight,
            List<String> dictionary,
            List<EncodedSection> sections
    ) {
        public ColumnPayload {
            CdnUrlSchema.validateChunk(chunkX, chunkZ);
            if (maxSectionY < minSectionY) {
                throw new IllegalArgumentException("Invalid sectionY bounds [" + minSectionY + "," + maxSectionY + "]");
            }
            int clampedMin = Math.clamp(minSectionY, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y);
            int clampedMax = Math.clamp(maxSectionY, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y);
            minSectionY = clampedMin;
            maxSectionY = clampedMax;
            List<String> srcDict = dictionary == null ? List.of() : List.copyOf(dictionary);
            if (sections == null || sections.isEmpty()) {
                dictionary = srcDict;
                sections = List.of();
            } else {
                List<EncodedSection> clampedSecs = clampSectionsToSafeBounds(sections, clampedMin, clampedMax);
                if (clampedSecs.size() == sections.size()) {
                    dictionary = srcDict;
                    sections = List.copyOf(clampedSecs);
                } else if (clampedSecs.isEmpty()) {
                    dictionary = List.of();
                    sections = List.of();
                } else {
                    IdentityDictionary compactDict = new IdentityDictionary();
                    List<EncodedSection> remapped = new ArrayList<>(clampedSecs.size());
                    for (EncodedSection sec : clampedSecs) {
                        remapped.add(remapSectionDictionary(sec, srcDict, compactDict));
                    }
                    dictionary = List.copyOf(compactDict.entries());
                    sections = List.copyOf(remapped);
                }
            }
        }

        /** Convenience factory for an authoritative 0-section all-air column. */
        public static ColumnPayload allAir(int chunkX, int chunkZ, int minSectionY, int maxSectionY, boolean hasSkyLight) {
            return new ColumnPayload(chunkX, chunkZ, minSectionY, maxSectionY, hasSkyLight, List.of(), List.of());
        }
    }

    /** Per-slot section list inside a 16×16 {@link BasePayload} (empty list = authoritative all-air column). */
    public record BaseColumn(List<EncodedSection> sections) {
        public static final BaseColumn ALL_AIR = new BaseColumn(List.of());

        public BaseColumn {
            sections = sections == null ? List.of() : List.copyOf(sections);
        }
    }

    /**
     * Full-height 16×16 chunk region Base payload (`.v22r`).
     *
     * <ul>
     *   <li>{@code presenceBitmap} is a {@code long[4]} (256 bits) indexed by
     *       {@link CdnUrlSchema#localChunkIndex(int, int)};</li>
     *   <li>If bit {@code i == 0}, {@code columns[i]} is {@code null} (unpublished/unexplored slot);</li>
     *   <li>If bit {@code i == 1}, {@code columns[i]} is non-null ({@code sections.isEmpty()} = all-air column),
     *       and all palette indices reference the single region-wide {@code dictionary}.</li>
     * </ul>
     */
    public record BasePayload(
            int regionX,
            int regionZ,
            int minSectionY,
            int maxSectionY,
            boolean hasSkyLight,
            long[] presenceBitmap,
            List<String> dictionary,
            BaseColumn[] columns
    ) {
        public BasePayload {
            CdnUrlSchema.validateBaseRegion(regionX, regionZ);
            if (maxSectionY < minSectionY) {
                throw new IllegalArgumentException("Invalid sectionY bounds [" + minSectionY + "," + maxSectionY + "]");
            }
            int clampedMin = Math.clamp(minSectionY, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y);
            int clampedMax = Math.clamp(maxSectionY, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y);
            minSectionY = clampedMin;
            maxSectionY = clampedMax;
            if (presenceBitmap == null || presenceBitmap.length != PRESENCE_BITMAP_LONGS) {
                throw new IllegalArgumentException("presenceBitmap must have length 4 (256 bits)");
            }
            if (columns == null || columns.length != COLUMNS_PER_BASE) {
                throw new IllegalArgumentException("columns must have length 256");
            }
            presenceBitmap = presenceBitmap.clone();
            columns = columns.clone();
            dictionary = dictionary == null ? List.of() : List.copyOf(dictionary);
            for (int idx = 0; idx < COLUMNS_PER_BASE; idx++) {
                boolean bit = (presenceBitmap[idx >>> 6] & (1L << (idx & 63))) != 0L;
                if (bit && columns[idx] == null) {
                    throw new IllegalArgumentException("Present slot " + idx + " has null BaseColumn");
                }
                if (!bit && columns[idx] != null) {
                    throw new IllegalArgumentException("Absent slot " + idx + " has non-null BaseColumn");
                }
                if (bit && !columns[idx].sections().isEmpty()) {
                    List<EncodedSection> clampedSecs =
                            clampSectionsToSafeBounds(columns[idx].sections(), clampedMin, clampedMax);
                    if (clampedSecs.size() != columns[idx].sections().size()) {
                        columns[idx] = clampedSecs.isEmpty() ? BaseColumn.ALL_AIR : new BaseColumn(clampedSecs);
                    }
                }
            }
        }

        public boolean isColumnPresent(int localIdx) {
            if (localIdx < 0 || localIdx >= COLUMNS_PER_BASE) return false;
            return (presenceBitmap[localIdx >>> 6] & (1L << (localIdx & 63))) != 0L;
        }

        public int presentColumnCount() {
            return Long.bitCount(presenceBitmap[0])
                    + Long.bitCount(presenceBitmap[1])
                    + Long.bitCount(presenceBitmap[2])
                    + Long.bitCount(presenceBitmap[3]);
        }
    }

    public static void validateSectionBounds(int minSectionY, int maxSectionY) {
        if (maxSectionY < minSectionY
                || minSectionY < VOXY_MIN_SAFE_SECTION_Y
                || maxSectionY > VOXY_MAX_SAFE_SECTION_Y
                || (long) maxSectionY - (long) minSectionY >= MAX_SECTIONS_PER_COLUMN) {
            throw new IllegalArgumentException("Invalid sectionY bounds [" + minSectionY + "," + maxSectionY + "]");
        }
    }

    /** Clamps a single section Y coordinate into Voxy's safe LOD-0 range {@code [-256, 255]}. */
    public static int clampSectionY(int sectionY) {
        return Math.max(VOXY_MIN_SAFE_SECTION_Y, Math.min(VOXY_MAX_SAFE_SECTION_Y, sectionY));
    }

    /**
     * Clamps world/dimension {@code [minSectionY, maxSectionY]} into Voxy's safe {@code [-256, 255]} range
     * (throwing {@link IllegalArgumentException} only when {@code maxSectionY < minSectionY}).
     */
    public static int[] clampSectionBounds(int minSectionY, int maxSectionY) {
        if (maxSectionY < minSectionY) {
            throw new IllegalArgumentException("Invalid sectionY bounds [" + minSectionY + "," + maxSectionY + "]");
        }
        return new int[]{
                Math.clamp(minSectionY, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y),
                Math.clamp(maxSectionY, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y)
        };
    }

    /** Filters out any sections outside Voxy's safe {@code [-256, 255]} range without copying when all fit. */
    public static List<EncodedSection> clampSectionsToSafeBounds(List<EncodedSection> sections) {
        return clampSectionsToSafeBounds(sections, VOXY_MIN_SAFE_SECTION_Y, VOXY_MAX_SAFE_SECTION_Y);
    }

    /** Filters out any sections outside {@code [minSectionY, maxSectionY]} (intersected with {@code [-256, 255]}). */
    public static List<EncodedSection> clampSectionsToSafeBounds(
            List<EncodedSection> sections, int minSectionY, int maxSectionY) {
        if (sections == null || sections.isEmpty()) {
            return List.of();
        }
        int lo = Math.max(minSectionY, VOXY_MIN_SAFE_SECTION_Y);
        int hi = Math.min(maxSectionY, VOXY_MAX_SAFE_SECTION_Y);
        if (lo > hi) {
            return List.of();
        }
        boolean allInBounds = true;
        for (int i = 0, n = sections.size(); i < n; i++) {
            int sy = sections.get(i).sectionY();
            if (sy < lo || sy > hi) {
                allInBounds = false;
                break;
            }
        }
        if (allInBounds) {
            return sections;
        }
        List<EncodedSection> out = new ArrayList<>(sections.size());
        for (int i = 0, n = sections.size(); i < n; i++) {
            EncodedSection sec = sections.get(i);
            int sy = sec.sectionY();
            if (sy >= lo && sy <= hi) {
                out.add(sec);
            }
        }
        return out;
    }

    /**
     * Pure-Java section packer matching Minecraft 1.21.1 {@code SimpleBitStorage} non-spanning
     * bit-packing bit-for-bit (zero Minecraft classpath dependency).
     */
    public static <B> EncodedSection packSection(
            int sectionY,
            B[] blocks,
            Predicate<B> isAir,
            Function<B, String> blockIdentity,
            String[] biomes,
            byte[] blockLight,
            byte[] skyLight,
            IdentityDictionary dict) {
        if (biomes == null || biomes.length != 64) {
            throw new IllegalArgumentException("biomes must have length 64");
        }
        int[] blockPalDict;
        long[] blockLongs;
        int blockBits;
        int nonEmpty = 0;
        if (blocks == null) {
            blockPalDict = new int[]{dict.indexOf("minecraft:air")};
            blockLongs = EMPTY_LONGS;
            blockBits = 0;
        } else {
            if (blocks.length != 4096) {
                throw new IllegalArgumentException("blocks must have length 4096");
            }
            B firstBlock = blocks[0];
            boolean firstNonAir = !isAir.test(firstBlock);
            String firstId = blockIdentity.apply(firstBlock);
            int uniformNonEmpty = firstNonAir ? 1 : 0;
            int mismatchIdx = -1;
            boolean mismatchNonAir = false;
            String mismatchId = null;

            for (int i = 1; i < 4096; i++) {
                B st = blocks[i];
                if (st == firstBlock) {
                    if (firstNonAir) uniformNonEmpty++;
                    continue;
                }
                boolean na = !isAir.test(st);
                String id = blockIdentity.apply(st);
                if (!id.equals(firstId)) {
                    mismatchIdx = i;
                    mismatchNonAir = na;
                    mismatchId = id;
                    break;
                }
                if (na) uniformNonEmpty++;
                firstBlock = st;
                firstNonAir = na;
            }

            if (mismatchIdx < 0) {
                // Zero-allocation uniform-section fast path (>50% of underground stone/deepslate/air sections)
                nonEmpty = uniformNonEmpty;
                blockPalDict = new int[]{dict.indexOf(firstId)};
                blockLongs = EMPTY_LONGS;
                blockBits = 0;
            } else {
                PackScratch scratch = PACK_SCRATCH.get();
                Map<String, Integer> localPal = scratch.localPal;
                int[] perCell = scratch.blockCells;
                try {
                    localPal.clear();
                    localPal.put(firstId, 0);
                    localPal.put(mismatchId, 1);
                    Arrays.fill(perCell, 0, mismatchIdx, 0);
                    perCell[mismatchIdx] = 1;
                    nonEmpty = uniformNonEmpty + (mismatchNonAir ? 1 : 0);

                    B prevBlock = blocks[mismatchIdx];
                    boolean prevNonAir = mismatchNonAir;
                    int prevPalIdx = 1;
                    for (int i = mismatchIdx + 1; i < 4096; i++) {
                        B st = blocks[i];
                        if (st == prevBlock) {
                            if (prevNonAir) nonEmpty++;
                            perCell[i] = prevPalIdx;
                            continue;
                        }
                        boolean nonAir = !isAir.test(st);
                        if (nonAir) nonEmpty++;
                        String id = blockIdentity.apply(st);
                        int palIdx = localPal.computeIfAbsent(id, ignored -> localPal.size());
                        perCell[i] = palIdx;
                        prevBlock = st;
                        prevNonAir = nonAir;
                        prevPalIdx = palIdx;
                    }
                    blockPalDict = new int[localPal.size()];
                    int k = 0;
                    for (String s : localPal.keySet()) {
                        blockPalDict[k++] = dict.indexOf(s);
                    }
                    blockBits = bitsForPaletteSize(localPal.size());
                    blockLongs = packNonSpanning(perCell, 4096, blockBits);
                } finally {
                    localPal.clear();
                }
            }
        }

        String firstBiome = biomes[0] == null ? "minecraft:plains" : biomes[0];
        int biomeMismatchIdx = -1;
        String mismatchBiome = null;
        for (int i = 1; i < 64; i++) {
            String b = biomes[i] == null ? "minecraft:plains" : biomes[i];
            if (b != firstBiome && !b.equals(firstBiome)) {
                biomeMismatchIdx = i;
                mismatchBiome = b;
                break;
            }
        }

        int[] biomePalDict;
        long[] biomeLongs;
        int biomeBits;
        if (biomeMismatchIdx < 0) {
            // Zero-allocation single-biome fast path (>85% of all sections)
            biomePalDict = new int[]{dict.indexOf(firstBiome)};
            biomeLongs = EMPTY_LONGS;
            biomeBits = 0;
        } else {
            PackScratch scratch = PACK_SCRATCH.get();
            Map<String, Integer> bPal = scratch.localPal;
            int[] bCells = scratch.biomeCells;
            try {
                bPal.clear();
                bPal.put(firstBiome, 0);
                bPal.put(mismatchBiome, 1);
                Arrays.fill(bCells, 0, biomeMismatchIdx, 0);
                bCells[biomeMismatchIdx] = 1;
                String prevBiome = mismatchBiome;
                int prevBiomeIdx = 1;
                for (int i = biomeMismatchIdx + 1; i < 64; i++) {
                    String biome = biomes[i] == null ? "minecraft:plains" : biomes[i];
                    if (biome == prevBiome || biome.equals(prevBiome)) {
                        bCells[i] = prevBiomeIdx;
                        continue;
                    }
                    int bIdx = bPal.computeIfAbsent(biome, ignored -> bPal.size());
                    bCells[i] = bIdx;
                    prevBiome = biome;
                    prevBiomeIdx = bIdx;
                }
                biomePalDict = new int[bPal.size()];
                int bk = 0;
                for (String s : bPal.keySet()) {
                    biomePalDict[bk++] = dict.indexOf(s);
                }
                biomeBits = bitsForPaletteSize(bPal.size());
                biomeLongs = packNonSpanning(bCells, 64, biomeBits);
            } finally {
                bPal.clear();
            }
        }

        return new EncodedSection(
                sectionY, nonEmpty, blockPalDict, blockLongs, blockBits,
                biomePalDict, biomeLongs, biomeBits, blockLight, skyLight);
    }

    /** Convenience pure-Java overload packing canonical string block and biome arrays directly. */
    public static EncodedSection packSection(
            int sectionY,
            String[] blockIdentities,
            String[] biomeIdentities,
            byte[] blockLight,
            byte[] skyLight,
            IdentityDictionary dict) {
        return packSection(
                sectionY,
                blockIdentities,
                id -> id == null || "minecraft:air".equals(id)
                        || "minecraft:cave_air".equals(id) || "minecraft:void_air".equals(id),
                id -> id == null ? "minecraft:air" : id,
                biomeIdentities,
                blockLight,
                skyLight,
                dict);
    }

    /**
     * Remaps a section's palette indices from {@code sourceDict} into {@code targetDict} in
     * {@code O(paletteSize)} without unpacking the 4096-block {@code long[]} bit storage!
     */
    public static EncodedSection remapSectionDictionary(
            EncodedSection sec,
            List<String> sourceDict,
            IdentityDictionary targetDict) {
        int[] srcBlocks = sec.blockPaletteDictIndices();
        int[] remappedBlocks = new int[srcBlocks.length];
        for (int i = 0; i < srcBlocks.length; i++) {
            remappedBlocks[i] = targetDict.indexOf(sourceDict.get(srcBlocks[i]));
        }
        int[] srcBiomes = sec.biomePaletteDictIndices();
        int[] remappedBiomes = new int[srcBiomes.length];
        for (int i = 0; i < srcBiomes.length; i++) {
            remappedBiomes[i] = targetDict.indexOf(sourceDict.get(srcBiomes[i]));
        }
        return new EncodedSection(
                sec.sectionY(),
                sec.nonEmptyBlockCount(),
                remappedBlocks,
                sec.blockStorageLongs(),
                sec.blockBitsPerEntry(),
                remappedBiomes,
                sec.biomeStorageLongs(),
                sec.biomeBitsPerEntry(),
                sec.blockLight(),
                sec.skyLight());
    }

    /** Unpacks a non-spanning {@code SimpleBitStorage} {@code long[]} into {@code entryCount} palette indices. */
    public static int[] unpackNonSpanning(long[] longs, int bits, int entryCount) {
        int[] out = new int[entryCount];
        if (bits == 0) {
            return out;
        }
        int valuesPerLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < entryCount; i++) {
            out[i] = (int) ((longs[i / valuesPerLong] >>> ((i % valuesPerLong) * bits)) & mask);
        }
        return out;
    }

    public static int bitsForPaletteSize(int paletteSize) {
        return paletteSize <= 1 ? 0 : Math.max(1, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
    }

    public static long[] packNonSpanning(int[] indices, int bits) {
        return packNonSpanning(indices, indices.length, bits);
    }

    private static long[] packNonSpanning(int[] indices, int entryCount, int bits) {
        if (bits == 0) return EMPTY_LONGS;
        int valuesPerLong = 64 / bits;
        long[] longs = new long[(entryCount + valuesPerLong - 1) / valuesPerLong];
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < entryCount; i++) {
            longs[i / valuesPerLong] |= ((long) indices[i] & mask) << ((i % valuesPerLong) * bits);
        }
        return longs;
    }

    public static EncodedBlob encodeDelta(ColumnPayload column) {
        return encodeDelta(column, DEFAULT_ZSTD_LEVEL);
    }

    public static EncodedBlob encodeDelta(ColumnPayload column, int zstdLevel) {
        Objects.requireNonNull(column, "column");
        byte[] raw = encodeRawDelta(column);
        return compressAndFrame(KIND_DELTA, raw, zstdLevel);
    }

    public static EncodedBlob encodeBase(BasePayload base) {
        return encodeBase(base, DEFAULT_ZSTD_LEVEL);
    }

    public static EncodedBlob encodeBase(BasePayload base, int zstdLevel) {
        Objects.requireNonNull(base, "base");
        byte[] raw = encodeRawBase(base);
        return compressAndFrame(KIND_BASE, raw, zstdLevel);
    }

    /**
     * Computes the exact canonical non-zero XXH3-64 hash of {@code column} (matching
     * {@link #encodeDelta(ColumnPayload, int)}{@code .hash64()}) without running Zstd compression.
     */
    public static long computeDeltaHash64(ColumnPayload column) {
        Objects.requireNonNull(column, "column");
        byte[] raw = encodeRawDelta(column);
        return Xxh3Hash64.nonZeroHash(raw);
    }

    /**
     * Derives canonical per-slot 1×1 Delta {@code hash64} values ({@code long[256]}) for all present
     * columns in {@code base} (absent slots hold {@code 0L}), enabling zero-rewrite Base deduplication.
     */
    public static long[] deriveBaseColumnHashes(BasePayload base) {
        Objects.requireNonNull(base, "base");
        long[] out = new long[COLUMNS_PER_BASE];
        int rx = base.regionX();
        int rz = base.regionZ();
        int minSy = base.minSectionY();
        int maxSy = base.maxSectionY();
        boolean hasSky = base.hasSkyLight();
        List<String> sharedDict = base.dictionary();
        BaseColumn[] cols = base.columns();

        for (int idx = 0; idx < COLUMNS_PER_BASE; idx++) {
            if (!base.isColumnPresent(idx)) {
                continue;
            }
            int cx = CdnUrlSchema.chunkXFromBase(rx, idx);
            int cz = CdnUrlSchema.chunkZFromBase(rz, idx);
            BaseColumn bc = cols[idx];
            if (bc == null || bc.sections().isEmpty()) {
                out[idx] = computeDeltaHash64(ColumnPayload.allAir(cx, cz, minSy, maxSy, hasSky));
            } else {
                List<EncodedSection> sortedSecs = sortAndValidateSections(bc.sections(), minSy, maxSy);
                IdentityDictionary colDict = new IdentityDictionary();
                List<EncodedSection> remapped = new ArrayList<>(sortedSecs.size());
                for (EncodedSection sec : sortedSecs) {
                    remapped.add(remapSectionDictionary(sec, sharedDict, colDict));
                }
                ColumnPayload colPayload = new ColumnPayload(
                        cx, cz, minSy, maxSy, hasSky, colDict.entries(), remapped);
                out[idx] = computeDeltaHash64(colPayload);
            }
        }
        return out;
    }

    static long[] tryDeriveBaseColumnHashes(byte[] framedBase, long expectedBaseHash64) {
        try {
            return deriveBaseColumnHashes(decodeBase(framedBase, expectedBaseHash64));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** Reads and validates ONLY the 19-byte outer plaintext header from a byte array. */
    public static BlobHeader peekHeader(byte[] framed) {
        if (framed == null || framed.length < HEADER_BYTES) {
            throw new WireFormatException("Truncated v22 header: " + (framed == null ? 0 : framed.length));
        }
        ByteBuffer hb = ByteBuffer.wrap(framed, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        return parseHeaderBuffer(hb);
    }

    /** Reads and validates ONLY the 19-byte outer plaintext header from disk without loading the body. */
    public static BlobHeader peekHeader(Path file) throws IOException {
        byte[] hdr = new byte[HEADER_BYTES];
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer dst = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
            while (dst.hasRemaining()) {
                int n = ch.read(dst);
                if (n < 0) {
                    throw new WireFormatException("Truncated v22 file header: " + file);
                }
            }
            dst.flip();
            return parseHeaderBuffer(dst);
        }
    }

    private static BlobHeader parseHeaderBuffer(ByteBuffer hb) {
        int magic = hb.getInt();
        if (magic != MAGIC) {
            throw new WireFormatException("Invalid v22 magic: 0x" + Integer.toHexString(magic));
        }
        int ver = hb.get() & 0xFF;
        if (ver != FORMAT_VERSION) {
            throw new WireFormatException("Unsupported v22 format version: " + ver);
        }
        byte kind = hb.get();
        if (kind != KIND_BASE && kind != KIND_DELTA) {
            throw new WireFormatException("Invalid v22 blob kind: " + kind);
        }
        byte codec = hb.get();
        if (codec != CODEC_RAW && codec != CODEC_ZSTD) {
            throw new WireFormatException("Invalid v22 codec: " + codec);
        }
        int rawLen = hb.getInt();
        int maxRaw = (kind == KIND_BASE) ? MAX_BASE_RAW_BYTES : MAX_DELTA_RAW_BYTES;
        if (rawLen <= 0 || rawLen > maxRaw) {
            throw new WireFormatException("Declared v22 raw length out of bounds: " + rawLen);
        }
        long hash64 = hb.getLong();
        if (hash64 == 0L) {
            throw new WireFormatException("Zero hash64 in v22 header");
        }
        return new BlobHeader(kind, codec, rawLen, hash64);
    }

    public static ColumnPayload decodeDelta(byte[] framed, long expectedHash64) {
        return decodeDelta(framed, expectedHash64, null);
    }

    public static ColumnPayload decodeDelta(byte[] framed, long expectedHash64, DecodeScratch scratch) {
        RawSlice raw = unframeAndVerifySlice(framed, KIND_DELTA, expectedHash64, scratch);
        return decodeRawDelta(raw.buf(), raw.offset(), raw.limit());
    }

    public static BasePayload decodeBase(byte[] framed, long expectedHash64) {
        return decodeBase(framed, expectedHash64, null);
    }

    public static BasePayload decodeBase(byte[] framed, long expectedHash64, DecodeScratch scratch) {
        RawSlice raw = unframeAndVerifySlice(framed, KIND_BASE, expectedHash64, scratch);
        return decodeRawBase(raw.buf(), raw.offset(), raw.limit());
    }

    private static byte[] encodeRawDelta(ColumnPayload col) {
        List<EncodedSection> sorted = sortAndValidateSections(col.sections(), col.minSectionY(), col.maxSectionY());
        List<String> dict = sorted.isEmpty() ? List.of() : col.dictionary();
        if (dict.size() > MAX_DELTA_DICT_ENTRIES) {
            throw new WireFormatException("Delta dictionary too large: " + dict.size());
        }

        WireBytes.Writer w = new WireBytes.Writer(Math.max(128, sorted.size() * 1024));
        w.writeByte(KIND_DELTA);
        writeZigZag(w, col.chunkX());
        writeZigZag(w, col.chunkZ());
        writeZigZag(w, col.minSectionY());
        writeZigZag(w, col.maxSectionY());
        w.writeByte(col.hasSkyLight() ? 1 : 0);

        writeDictionary(w, dict);
        writeSections(w, sorted, dict.size());

        byte[] raw = w.toByteArray();
        if (raw.length > MAX_DELTA_RAW_BYTES) {
            throw new WireFormatException("Encoded delta exceeds MAX_DELTA_RAW_BYTES: " + raw.length);
        }
        return raw;
    }

    private static byte[] encodeRawBase(BasePayload base) {
        List<String> dict = base.dictionary();
        if (dict.size() > MAX_BASE_DICT_ENTRIES) {
            throw new WireFormatException("Base dictionary too large: " + dict.size());
        }
        WireBytes.Writer w = new WireBytes.Writer(Math.max(512, base.presentColumnCount() * 2048));
        w.writeByte(KIND_BASE);
        writeZigZag(w, base.regionX());
        writeZigZag(w, base.regionZ());
        writeZigZag(w, base.minSectionY());
        writeZigZag(w, base.maxSectionY());
        w.writeByte(base.hasSkyLight() ? 1 : 0);

        for (int i = 0; i < PRESENCE_BITMAP_LONGS; i++) {
            w.writeLong(base.presenceBitmap()[i]);
        }
        writeDictionary(w, dict);

        BaseColumn[] cols = base.columns();
        for (int idx = 0; idx < COLUMNS_PER_BASE; idx++) {
            if (!base.isColumnPresent(idx)) {
                continue;
            }
            List<EncodedSection> sorted = sortAndValidateSections(
                    cols[idx].sections(), base.minSectionY(), base.maxSectionY());
            writeSections(w, sorted, dict.size());
        }

        byte[] raw = w.toByteArray();
        if (raw.length > MAX_BASE_RAW_BYTES) {
            throw new WireFormatException("Encoded base exceeds MAX_BASE_RAW_BYTES: " + raw.length);
        }
        return raw;
    }

    private static ColumnPayload decodeRawDelta(byte[] raw, int offset, int limit) {
        WireBytes.Reader r = new WireBytes.Reader(raw, offset, limit);
        if (r.readUnsignedByte() != KIND_DELTA) {
            throw new WireFormatException("Expected KIND_DELTA in raw payload");
        }
        int cx = readZigZag(r);
        int cz = readZigZag(r);
        int minSy = readZigZag(r);
        int maxSy = readZigZag(r);
        try {
            CdnUrlSchema.validateChunk(cx, cz);
            validateSectionBounds(minSy, maxSy);
        } catch (IllegalArgumentException badBounds) {
            throw new WireFormatException(badBounds.getMessage());
        }
        int flags = r.readUnsignedByte();
        if ((flags & ~1) != 0) {
            throw new WireFormatException("Invalid delta flags: " + flags);
        }
        boolean hasSky = (flags & 1) != 0;

        List<String> dict = readDictionary(r, MAX_DELTA_DICT_ENTRIES);
        List<EncodedSection> sections = readSections(r, dict.size(), minSy, maxSy);
        if (r.remaining() != 0) {
            throw new WireFormatException("Trailing bytes in delta payload: " + r.remaining());
        }
        return new ColumnPayload(cx, cz, minSy, maxSy, hasSky, dict, sections);
    }

    private static BasePayload decodeRawBase(byte[] raw, int offset, int limit) {
        WireBytes.Reader r = new WireBytes.Reader(raw, offset, limit);
        if (r.readUnsignedByte() != KIND_BASE) {
            throw new WireFormatException("Expected KIND_BASE in raw payload");
        }
        int rx = readZigZag(r);
        int rz = readZigZag(r);
        int minSy = readZigZag(r);
        int maxSy = readZigZag(r);
        try {
            CdnUrlSchema.validateBaseRegion(rx, rz);
            validateSectionBounds(minSy, maxSy);
        } catch (IllegalArgumentException badBounds) {
            throw new WireFormatException(badBounds.getMessage());
        }
        int flags = r.readUnsignedByte();
        if ((flags & ~1) != 0) {
            throw new WireFormatException("Invalid base flags: " + flags);
        }
        boolean hasSky = (flags & 1) != 0;

        long[] bitmap = new long[PRESENCE_BITMAP_LONGS];
        for (int i = 0; i < PRESENCE_BITMAP_LONGS; i++) {
            bitmap[i] = r.readLong();
        }
        List<String> dict = readDictionary(r, MAX_BASE_DICT_ENTRIES);

        BaseColumn[] cols = new BaseColumn[COLUMNS_PER_BASE];
        for (int idx = 0; idx < COLUMNS_PER_BASE; idx++) {
            if ((bitmap[idx >>> 6] & (1L << (idx & 63))) == 0L) {
                continue;
            }
            List<EncodedSection> secs = readSections(r, dict.size(), minSy, maxSy);
            cols[idx] = secs.isEmpty() ? BaseColumn.ALL_AIR : new BaseColumn(secs);
        }
        if (r.remaining() != 0) {
            throw new WireFormatException("Trailing bytes in base payload: " + r.remaining());
        }
        return new BasePayload(rx, rz, minSy, maxSy, hasSky, bitmap, dict, cols);
    }

    private static EncodedBlob compressAndFrame(byte kind, byte[] raw, int zstdLevel) {
        long hash64 = Xxh3Hash64.nonZeroHash(raw);
        String hex16 = Xxh3Hash64.toHex16(hash64);
        int clampedLevel = Math.clamp(zstdLevel, 1, 9);
        byte[] body = raw;
        byte codec = CODEC_RAW;

        try {
            if (raw.length >= 48) {
                ZstdRuntime.Codec zstd = ZstdRuntime.currentCodecOrNull();
                if (zstd != null) {
                    byte[] compressed = zstd.compress(raw, clampedLevel);
                    if (compressed.length < raw.length) {
                        body = compressed;
                        codec = CODEC_ZSTD;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall back cleanly to RAW if Zstd native provider is disabled/unavailable.
        }

        byte[] wire = new byte[HEADER_BYTES + body.length];
        ByteBuffer hb = ByteBuffer.wrap(wire, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        hb.putInt(MAGIC);
        hb.put((byte) FORMAT_VERSION);
        hb.put(kind);
        hb.put(codec);
        hb.putInt(raw.length);
        hb.putLong(hash64);
        System.arraycopy(body, 0, wire, HEADER_BYTES, body.length);
        return new EncodedBlob(kind, codec, raw.length, hash64, hex16, wire);
    }

    private static RawSlice unframeAndVerifySlice(byte[] framed, byte expectedKind, long expectedHash64, DecodeScratch scratch) {
        if (framed == null || framed.length < HEADER_BYTES || framed.length > MAX_WIRE_BYTES) {
            throw new WireFormatException("Invalid v22 framed byte length: " + (framed == null ? -1 : framed.length));
        }
        BlobHeader hdr = peekHeader(framed);
        if (hdr.kind() != expectedKind) {
            throw new WireFormatException("v22 kind mismatch: expected " + expectedKind + ", got " + hdr.kind());
        }
        if (expectedHash64 != 0L && hdr.hash64() != expectedHash64) {
            throw new WireFormatException("v22 header hash64 mismatch: expected "
                    + Xxh3Hash64.toHex16(expectedHash64) + ", got " + hdr.hashHex16());
        }

        int bodyOffset = HEADER_BYTES;
        int bodyLen = framed.length - HEADER_BYTES;
        int declaredRaw = hdr.rawLength();

        if (hdr.codec() == CODEC_RAW) {
            if (bodyLen != declaredRaw) {
                throw new WireFormatException("v22 RAW length mismatch: body=" + bodyLen + ", declared=" + declaredRaw);
            }
            long actualHash64 = Xxh3Hash64.nonZeroHash(framed, bodyOffset, bodyLen);
            if (actualHash64 != hdr.hash64()) {
                throw new WireFormatException("v22 XXH3-64 integrity check failed: header="
                        + hdr.hashHex16() + ", actual=" + Xxh3Hash64.toHex16(actualHash64));
            }
            return new RawSlice(framed, bodyOffset, framed.length);
        }

        ZstdRuntime.Codec zstd = ZstdRuntime.currentCodecOrNull();
        if (zstd == null) {
            throw new ZstdUnavailableWireException(
                    "Zstd native runtime unavailable (" + ZstdRuntime.status().summary() + ")");
        }
        int maxRaw = (expectedKind == KIND_BASE) ? MAX_BASE_RAW_BYTES : MAX_DELTA_RAW_BYTES;
        long frameSize;
        try {
            frameSize = zstd.getFrameContentSize(framed, bodyOffset, bodyLen);
        } catch (Throwable t) {
            throw new WireFormatException("Failed inspecting Zstd frame header: " + t.getMessage());
        }
        if (frameSize <= 0 || frameSize > maxRaw || frameSize != declaredRaw) {
            throw new WireFormatException("Zstd zip-bomb or size mismatch: frame=" + frameSize + ", declared=" + declaredRaw);
        }
        byte[] raw = scratch == null ? new byte[declaredRaw] : scratch.bufferFor(declaredRaw);
        long decLen;
        try {
            decLen = zstd.decompressByteArray(raw, 0, declaredRaw, framed, bodyOffset, bodyLen);
        } catch (Throwable t) {
            throw new WireFormatException("Zstd decompression failed: " + t.getMessage());
        }
        if (decLen != declaredRaw) {
            throw new WireFormatException("Zstd output length mismatch: " + decLen + " != " + declaredRaw);
        }

        long actualHash64 = Xxh3Hash64.nonZeroHash(raw, 0, declaredRaw);
        if (actualHash64 != hdr.hash64()) {
            throw new WireFormatException("v22 XXH3-64 integrity check failed: header="
                    + hdr.hashHex16() + ", actual=" + Xxh3Hash64.toHex16(actualHash64));
        }
        return new RawSlice(raw, 0, declaredRaw);
    }

    private static List<EncodedSection> sortAndValidateSections(
            List<EncodedSection> sections, int minSectionY, int maxSectionY) {
        if (sections == null || sections.isEmpty()) {
            return List.of();
        }
        int n = sections.size();
        if (n > MAX_SECTIONS_PER_COLUMN) {
            throw new WireFormatException("Too many sections in column: " + n);
        }
        int prevSy = Integer.MIN_VALUE;
        boolean alreadySorted = true;
        for (int i = 0; i < n; i++) {
            EncodedSection sec = sections.get(i);
            int sy = sec.sectionY();
            if (sy < minSectionY || sy > maxSectionY) {
                throw new WireFormatException("Section Y " + sy + " outside [" + minSectionY + "," + maxSectionY + "]");
            }
            if (sy <= prevSy) {
                alreadySorted = false;
                break;
            }
            prevSy = sy;
        }
        if (alreadySorted) {
            return sections;
        }

        List<EncodedSection> sorted = new ArrayList<>(sections);
        sorted.sort(Comparator.comparingInt(EncodedSection::sectionY));
        prevSy = Integer.MIN_VALUE;
        for (EncodedSection sec : sorted) {
            int sy = sec.sectionY();
            if (sy < minSectionY || sy > maxSectionY) {
                throw new WireFormatException("Section Y " + sy + " outside [" + minSectionY + "," + maxSectionY + "]");
            }
            if (sy <= prevSy) {
                throw new WireFormatException("Duplicate sectionY in column: " + sy);
            }
            prevSy = sy;
        }
        return sorted;
    }

    private static void writeDictionary(WireBytes.Writer w, List<String> dict) {
        w.writeVarInt(dict.size());
        for (String entry : dict) {
            w.writeCanonicalIdentity(entry, Integer.MAX_VALUE);
        }
    }

    private static List<String> readDictionary(WireBytes.Reader r, int maxEntries) {
        int dictSize = r.readVarIntCount("dictionary size");
        if (dictSize > maxEntries || dictSize > r.remaining()) {
            throw new WireFormatException("Dictionary count out of bounds: " + dictSize);
        }
        if (dictSize == 0) {
            return List.of();
        }
        List<String> dict = new ArrayList<>(dictSize);
        for (int i = 0; i < dictSize; i++) {
            dict.add(r.readCanonicalIdentity(MAX_IDENTITY_BYTES));
        }
        return dict;
    }

    private static void writeSections(WireBytes.Writer w, List<EncodedSection> sorted, int dictSize) {
        w.writeVarInt(sorted.size());
        for (EncodedSection sec : sorted) {
            writeZigZag(w, sec.sectionY());
            w.writeShort(sec.nonEmptyBlockCount());
            writePaletteContainer(w, sec.blockBitsPerEntry(), sec.blockPaletteDictIndices(), sec.blockStorageLongs(), dictSize, 4096);
            writePaletteContainer(w, sec.biomeBitsPerEntry(), sec.biomePaletteDictIndices(), sec.biomeStorageLongs(), dictSize, 64);
            int lightFlags = (sec.blockLight() != null ? 1 : 0) | (sec.skyLight() != null ? 2 : 0);
            w.writeByte(lightFlags);
            if (sec.blockLight() != null) w.writeBytes(sec.blockLight());
            if (sec.skyLight() != null) w.writeBytes(sec.skyLight());
        }
    }

    private static List<EncodedSection> readSections(WireBytes.Reader r, int dictSize, int minSy, int maxSy) {
        int secCount = r.readVarIntCount("section count");
        if (secCount == 0) {
            return List.of();
        }
        if (secCount > MAX_SECTIONS_PER_COLUMN) {
            throw new WireFormatException("Section count out of bounds: " + secCount);
        }
        List<EncodedSection> sections = new ArrayList<>(secCount);
        int prevSy = Integer.MIN_VALUE;
        for (int i = 0; i < secCount; i++) {
            int sy = readZigZag(r);
            if (sy < minSy || sy > maxSy || sy <= prevSy) {
                throw new WireFormatException("Invalid or unsorted section Y: " + sy);
            }
            prevSy = sy;
            int nonEmpty = r.readShort() & 0xFFFF;
            PaletteContainer blocks = readPaletteContainer(r, dictSize, 4096);
            PaletteContainer biomes = readPaletteContainer(r, dictSize, 64);
            int lightFlags = r.readUnsignedByte();
            if ((lightFlags & ~3) != 0) {
                throw new WireFormatException("Invalid section light flags: " + lightFlags);
            }
            byte[] blockLight = (lightFlags & 1) != 0 ? r.readBytes(LIGHT_ARRAY_BYTES) : null;
            byte[] skyLight = (lightFlags & 2) != 0 ? r.readBytes(LIGHT_ARRAY_BYTES) : null;
            sections.add(new EncodedSection(
                    sy, nonEmpty,
                    blocks.palette, blocks.storage, blocks.bits,
                    biomes.palette, biomes.storage, biomes.bits,
                    blockLight, skyLight));
        }
        return sections;
    }

    private static void writePaletteContainer(
            WireBytes.Writer w, int bits, int[] palette, long[] storage, int dictSize, int maxEntries) {
        if (bits < 0 || bits > 16) throw new WireFormatException("Invalid palette bits: " + bits);
        if (palette.length == 0 || palette.length > maxEntries || palette.length > dictSize) {
            throw new WireFormatException("Invalid palette length: " + palette.length);
        }
        int longCount = storage == null ? 0 : storage.length;
        if (bits == 0) {
            if (palette.length != 1 || longCount != 0) {
                throw new WireFormatException("bits=0 requires palLen=1 and longCount=0");
            }
        } else {
            int valuesPerLong = 64 / bits;
            int expectedLongs = (maxEntries + valuesPerLong - 1) / valuesPerLong;
            if (longCount != expectedLongs) {
                throw new WireFormatException("Expected " + expectedLongs + " storage longs, got " + longCount);
            }
        }
        w.writeByte(bits);
        w.writeVarInt(palette.length);
        for (int idx : palette) {
            if (idx < 0 || idx >= dictSize) throw new WireFormatException("Palette dict index OOB: " + idx);
            w.writeVarInt(idx);
        }
        w.writeVarInt(longCount);
        if (storage != null) {
            for (long v : storage) w.writeLong(v);
        }
    }

    private record PaletteContainer(int bits, int[] palette, long[] storage) {}

    private static PaletteContainer readPaletteContainer(WireBytes.Reader r, int dictSize, int maxEntries) {
        int bits = r.readUnsignedByte();
        if (bits > 16) throw new WireFormatException("Palette bits > 16: " + bits);
        int palLen = r.readVarIntCount("palette length");
        if (palLen <= 0 || palLen > maxEntries || palLen > dictSize) {
            throw new WireFormatException("Palette length invalid: " + palLen);
        }
        int[] pal = new int[palLen];
        for (int i = 0; i < palLen; i++) {
            int idx = r.readVarIntCount("palette dict index");
            if (idx >= dictSize) throw new WireFormatException("Palette dict index >= dictSize: " + idx);
            pal[i] = idx;
        }
        int longCount = r.readVarIntCount("storage long count");
        if (bits == 0) {
            if (palLen != 1 || longCount != 0) {
                throw new WireFormatException("Single-value palette requires palLen=1 and longCount=0, got "
                        + palLen + "/" + longCount);
            }
            return new PaletteContainer(0, pal, EMPTY_LONGS);
        }
        int valuesPerLong = 64 / bits;
        int expectedLongs = (maxEntries + valuesPerLong - 1) / valuesPerLong;
        if (longCount != expectedLongs || (long) longCount * 8L > r.remaining()) {
            throw new WireFormatException("Storage long count invalid: got " + longCount + ", expected " + expectedLongs);
        }
        long[] storage = new long[longCount];
        for (int i = 0; i < longCount; i++) {
            storage[i] = r.readLong();
        }
        return new PaletteContainer(bits, pal, storage);
    }

    public static void writeZigZag(WireBytes.Writer w, int value) {
        w.writeVarInt((value << 1) ^ (value >> 31));
    }

    public static int readZigZag(WireBytes.Reader r) {
        int raw = r.readVarInt();
        return (raw >>> 1) ^ -(raw & 1);
    }

    public static final int LIGHT_ALL_ZERO = 0;
    public static final int LIGHT_UNIFORM_FULL_2048 = 1;
    public static final int LIGHT_MIXED = 2;

    private static final VarHandle LONG_ARRAY_VIEW =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    /** Returns {@code raw} iff it is a 2048-byte nibble light array containing at least one non-zero byte. */
    public static byte[] normalizeLightBytes(byte[] raw) {
        return (raw == null || raw.length != LIGHT_ARRAY_BYTES || isLightArrayAllZero(raw)) ? null : raw;
    }

    /**
     * Single-pass 8-byte-stride classifier for a section light nibble array:
     * <ul>
     *   <li>{@link #LIGHT_ALL_ZERO}: {@code raw == null}, empty, or all bytes are {@code 0x00};</li>
     *   <li>{@link #LIGHT_UNIFORM_FULL_2048}: {@code raw.length == 2048} and all bytes are {@code 0xFF};</li>
     *   <li>{@link #LIGHT_MIXED}: any other content (early-exits on the first mismatched 8-byte word).</li>
     * </ul>
     */
    public static int classifyLightArray(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return LIGHT_ALL_ZERO;
        }
        if (raw.length == LIGHT_ARRAY_BYTES) {
            long first = (long) LONG_ARRAY_VIEW.get(raw, 0);
            if (first == 0L) {
                for (int i = 8; i < LIGHT_ARRAY_BYTES; i += 8) {
                    if ((long) LONG_ARRAY_VIEW.get(raw, i) != 0L) {
                        return LIGHT_MIXED;
                    }
                }
                return LIGHT_ALL_ZERO;
            }
            if (first == -1L) {
                for (int i = 8; i < LIGHT_ARRAY_BYTES; i += 8) {
                    if ((long) LONG_ARRAY_VIEW.get(raw, i) != -1L) {
                        return LIGHT_MIXED;
                    }
                }
                return LIGHT_UNIFORM_FULL_2048;
            }
            return LIGHT_MIXED;
        }
        return isLightArrayAllZero(raw) ? LIGHT_ALL_ZERO : LIGHT_MIXED;
    }

    /** Returns {@code true} iff {@code raw} is null, empty, or every byte is {@code 0}. */
    public static boolean isLightArrayAllZero(byte[] raw) {
        if (raw == null || raw.length == 0) return true;
        int len = raw.length;
        int i = 0;
        int limit = len & ~7;
        for (; i < limit; i += 8) {
            if ((long) LONG_ARRAY_VIEW.get(raw, i) != 0L) return false;
        }
        for (; i < len; i++) {
            if (raw[i] != 0) return false;
        }
        return true;
    }

    /** Returns {@code true} iff {@code raw} is a 2048-byte light array uniformly filled with {@code 0xFF}. */
    public static boolean isUniformFullSkyLight(byte[] raw) {
        if (raw == null || raw.length != LIGHT_ARRAY_BYTES) return false;
        for (int i = 0; i < LIGHT_ARRAY_BYTES; i += 8) {
            if ((long) LONG_ARRAY_VIEW.get(raw, i) != -1L) return false;
        }
        return true;
    }
}
