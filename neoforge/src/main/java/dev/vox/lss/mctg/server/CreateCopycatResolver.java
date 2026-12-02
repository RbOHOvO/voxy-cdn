package dev.vox.lss.mctg.server;

import dev.vox.lss.common.LSSLogger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-reflection + raw-NBT soft dependency for Create 6.x Copycat blocks
 * ({@code com.simibubi.create.content.decoration.copycat.CopycatBlockEntity}) and
 * Copycats+ multi-state copycats.
 *
 * <p>Copycat blocks store their disguised appearance in BlockEntity NBT rather than
 * {@link BlockState}. Before publishing Y-bands to the public CDN (from either live loaded
 * chunks or offline {@code .mca} disk conversion), this resolver projects Copycat block
 * entities to their visual material {@link BlockState} (skipping air/default zinc placeholders
 * and respecting Anti-Xray masking applied afterward) so distant Create mega-builds retain
 * their true colors and materials in Voxy LODs.
 */
public final class CreateCopycatResolver {
    private static final String COPYCAT_BE_CLASS =
            "com.simibubi.create.content.decoration.copycat.CopycatBlockEntity";

    private static volatile boolean probed = false;
    private static volatile Class<?> copycatClass;
    private static volatile Method getMaterialMethod;

    private CreateCopycatResolver() {}

    /**
     * Scans a loaded chunk's block entities on the server thread and returns a map of
     * {@code BlockPos -> visual BlockState} for every populated Copycat block.
     * Returns an empty map immediately if Create is not installed.
     */
    public static Map<BlockPos, BlockState> extractCopycatOverrides(LevelChunk chunk) {
        ensureProbed();
        if (copycatClass == null || getMaterialMethod == null || chunk == null) {
            return Map.of();
        }
        Map<BlockPos, BlockEntity> bes = chunk.getBlockEntities();
        if (bes.isEmpty()) return Map.of();

        Map<BlockPos, BlockState> overrides = null;
        for (Map.Entry<BlockPos, BlockEntity> entry : bes.entrySet()) {
            BlockEntity be = entry.getValue();
            if (be == null || !copycatClass.isInstance(be)) continue;
            try {
                Object mat = getMaterialMethod.invoke(be);
                if (mat instanceof BlockState materialState && !materialState.isAir()) {
                    if (overrides == null) overrides = new HashMap<>();
                    overrides.put(entry.getKey().immutable(), materialState);
                }
            } catch (Throwable ignored) {
                // Contain reflection errors per block entity
            }
        }
        return overrides == null ? Map.of() : overrides;
    }

    /**
     * Extracts Copycat visual material overrides directly from raw {@code .mca} chunk NBT
     * ({@code block_entities} list) without loading the chunk or requiring Create classes.
     */
    public static Map<BlockPos, BlockState> extractCopycatOverridesFromNbt(CompoundTag chunkNbt) {
        return extractCopycatOverridesFromNbt(chunkNbt, BuiltInRegistries.BLOCK.asLookup());
    }

    /**
     * Extracts Copycat visual material overrides from raw {@code .mca} chunk NBT using the
     * supplied {@code blockLookup} registry lookup. Supports both Create {@code Material}
     * tags and Copycats+ {@code material_data} multi-part compounds.
     */
    public static Map<BlockPos, BlockState> extractCopycatOverridesFromNbt(
            CompoundTag chunkNbt,
            HolderGetter<Block> blockLookup) {
        return resolveOverridesFromMaterialTags(extractCopycatMaterialTagsFromNbt(chunkNbt), blockLookup);
    }

    /**
     * Extracts Copycat visual material overrides from raw {@code .mca} chunk NBT, skipping any
     * block entity whose {@code (x, z)} coordinates lie outside chunk {@code (expectedChunkX, expectedChunkZ)}.
     */
    public static Map<BlockPos, BlockState> extractCopycatOverridesFromNbt(
            CompoundTag chunkNbt,
            HolderGetter<Block> blockLookup,
            int expectedChunkX,
            int expectedChunkZ) {
        return resolveOverridesFromMaterialTags(
                extractCopycatMaterialTagsFromNbt(chunkNbt, expectedChunkX, expectedChunkZ),
                blockLookup);
    }

    private static Map<BlockPos, BlockState> resolveOverridesFromMaterialTags(
            Map<BlockPos, CompoundTag> materialTags,
            HolderGetter<Block> blockLookup) {
        if (materialTags.isEmpty()) {
            return Map.of();
        }
        HolderGetter<Block> lookup = blockLookup != null ? blockLookup : BuiltInRegistries.BLOCK.asLookup();
        Map<BlockPos, BlockState> overrides = null;
        for (Map.Entry<BlockPos, CompoundTag> entry : materialTags.entrySet()) {
            try {
                BlockState state = NbtUtils.readBlockState(lookup, entry.getValue());
                if (state != null && !state.isAir()) {
                    if (overrides == null) overrides = new HashMap<>();
                    overrides.put(entry.getKey(), state);
                }
            } catch (Throwable ignored) {
                // Unknown modded block or invalid properties; skip safely.
            }
        }
        return overrides == null ? Map.of() : overrides;
    }

    /**
     * Pure-NBT extraction of non-placeholder Copycat material blockstate tags from raw
     * {@code .mca} chunk NBT ({@code block_entities} list). Supports standard Create
     * ({@code Material}/{@code material}) and Copycats+ ({@code material_data}) tags.
     */
    public static Map<BlockPos, CompoundTag> extractCopycatMaterialTagsFromNbt(CompoundTag chunkNbt) {
        return extractCopycatMaterialTagsFromNbtInternal(chunkNbt, false, 0, 0);
    }

    /**
     * Pure-NBT extraction of non-placeholder Copycat material blockstate tags from raw
     * {@code .mca} chunk NBT, skipping any block entity whose {@code (x >> 4) != expectedChunkX}
     * or {@code (z >> 4) != expectedChunkZ}.
     */
    public static Map<BlockPos, CompoundTag> extractCopycatMaterialTagsFromNbt(
            CompoundTag chunkNbt,
            int expectedChunkX,
            int expectedChunkZ) {
        return extractCopycatMaterialTagsFromNbtInternal(chunkNbt, true, expectedChunkX, expectedChunkZ);
    }

    private static Map<BlockPos, CompoundTag> extractCopycatMaterialTagsFromNbtInternal(
            CompoundTag chunkNbt,
            boolean enforceChunkBounds,
            int expectedChunkX,
            int expectedChunkZ) {
        if (chunkNbt == null || !chunkNbt.contains("block_entities", Tag.TAG_LIST)) {
            return Map.of();
        }
        ListTag blockEntities = chunkNbt.getList("block_entities", Tag.TAG_COMPOUND);
        if (blockEntities.isEmpty()) {
            return Map.of();
        }

        Map<BlockPos, CompoundTag> tags = null;
        for (int i = 0; i < blockEntities.size(); i++) {
            CompoundTag be = blockEntities.getCompound(i);
            String id = be.getString("id");
            if (id.isEmpty() || !id.toLowerCase(Locale.ROOT).contains("copycat")) {
                continue;
            }
            if (!be.contains("x", Tag.TAG_ANY_NUMERIC)
                    || !be.contains("y", Tag.TAG_ANY_NUMERIC)
                    || !be.contains("z", Tag.TAG_ANY_NUMERIC)) {
                continue;
            }
            int x = be.getInt("x");
            int y = be.getInt("y");
            int z = be.getInt("z");
            if (enforceChunkBounds && ((x >> 4) != expectedChunkX || (z >> 4) != expectedChunkZ)) {
                continue;
            }
            CompoundTag materialTag = resolveMaterialTagFromBeNbt(be);
            if (materialTag != null) {
                if (tags == null) tags = new HashMap<>();
                tags.put(new BlockPos(x, y, z), materialTag);
            }
        }
        return tags == null ? Map.of() : tags;
    }

    private static CompoundTag resolveMaterialTagFromBeNbt(CompoundTag be) {
        // Standard Create CopycatBlockEntity: { Material: { Name: "minecraft:oak_planks", Properties: {...} } }
        CompoundTag direct = readNonPlaceholderTag(be, "Material");
        if (direct != null) {
            return direct;
        }
        direct = readNonPlaceholderTag(be, "material");
        if (direct != null) {
            return direct;
        }
        // Copycats+ MultiStateCopycatBlockEntity: { material_data: { <part>: { material: { Name: ... } } } }
        if (be.contains("material_data", Tag.TAG_COMPOUND)) {
            CompoundTag multi = be.getCompound("material_data");
            List<String> sortedKeys = new ArrayList<>(multi.getAllKeys());
            Collections.sort(sortedKeys);
            for (String partKey : sortedKeys) {
                if (!multi.contains(partKey, Tag.TAG_COMPOUND)) continue;
                CompoundTag part = multi.getCompound(partKey);
                CompoundTag partTag = readNonPlaceholderTag(part, "material");
                if (partTag == null) {
                    partTag = readNonPlaceholderTag(part, "Material");
                }
                if (partTag != null) {
                    return partTag;
                }
            }
        }
        return null;
    }

    private static CompoundTag readNonPlaceholderTag(CompoundTag parent, String key) {
        if (!parent.contains(key, Tag.TAG_COMPOUND)) {
            return null;
        }
        CompoundTag matTag = parent.getCompound(key);
        String name = matTag.getString("Name");
        if (name.isEmpty() || "minecraft:air".equals(name) || name.endsWith(":copycat_base")) {
            return null;
        }
        return matTag;
    }

    private static void ensureProbed() {
        if (probed) return;
        synchronized (CreateCopycatResolver.class) {
            if (probed) return;
            try {
                Class<?> cls = Class.forName(COPYCAT_BE_CLASS);
                Method m = cls.getMethod("getMaterial");
                copycatClass = cls;
                getMaterialMethod = m;
                LSSLogger.info("vss-mctg: Create CopycatBlockEntity visual projection enabled");
            } catch (Throwable ignored) {
                copycatClass = null;
                getMaterialMethod = null;
            } finally {
                probed = true;
            }
        }
    }
}
