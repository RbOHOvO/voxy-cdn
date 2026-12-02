package dev.vox.lss.mctg.compat;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.farplayers.VehicleNbtSanitizer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.LivingEntity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Zero-hard-dependency reflection bridge for Curios (1.21.1 NeoForge).
 * Captures all Curios slots (functional + cosmetic + visibility toggles) on the server
 * as compressed binary NBT and hydrates virtual {@code RemotePlayer} capabilities on
 * the client so Curios's own {@code CuriosLayer} renders every accessory automatically.
 */
public final class CuriosCompat {
    private static final String API_CLASS = "top.theillusivec4.curios.api.CuriosApi";
    private static final String STACKS_HANDLER_CLASS = "top.theillusivec4.curios.common.inventory.CurioStacksHandler";
    private static final String SYNC_VERSION_KEY = "VssMctgCuriosVer";
    private static final String SYNC_ENTRIES_KEY = "Entries";
    private static final String SYNC_IDENTIFIER_KEY = "Identifier";
    private static final String SYNC_DATA_KEY = "SyncTag";
    private static final int SYNC_VERSION = 1;
    private static final int MAX_SYNC_ENTRIES = 64;
    private static final long MAX_DECOMPRESSED_NBT_BYTES = 256L * 1024L;

    private static final Method GET_INVENTORY = findGetInventory();
    private static volatile boolean reflectionFailed;

    private CuriosCompat() {}

    public static boolean isAvailable() {
        return GET_INVENTORY != null && !reflectionFailed;
    }

    /** Captures Curios inventory as compressed NBT bytes, or null if Curios is absent. */
    public static byte[] captureCompressed(LivingEntity entity) {
        CompoundTag tag = capture(entity);
        if (tag == null) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            NbtIo.writeCompressed(tag, out);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Hydrates Curios inventory on a virtual client player. An empty {@code byte[0]}
     * explicitly clears all Curios slots on the proxy.
     */
    public static boolean applyCompressed(LivingEntity entity, byte[] compressedBytes) {
        if (!isAvailable() || entity == null || compressedBytes == null) return false;
        if (compressedBytes.length == 0) {
            CompoundTag empty = new CompoundTag();
            empty.putInt(SYNC_VERSION_KEY, SYNC_VERSION);
            empty.put(SYNC_ENTRIES_KEY, new ListTag());
            return apply(entity, empty);
        }
        try {
            CompoundTag tag = NbtIo.readCompressed(
                    new ByteArrayInputStream(compressedBytes),
                    NbtAccounter.create(MAX_DECOMPRESSED_NBT_BYTES));
            return apply(entity, tag);
        } catch (Exception e) {
            return false;
        }
    }

    public static CompoundTag capture(LivingEntity entity) {
        if (!isAvailable() || entity == null) return null;
        try {
            Object handler = resolve(GET_INVENTORY.invoke(null, entity));
            if (handler == null) return null;
            return captureHandler(handler);
        } catch (Throwable error) {
            reportFailure(error);
            return null;
        }
    }

    public static boolean apply(LivingEntity entity, CompoundTag tag) {
        if (!isAvailable() || entity == null || tag == null) return false;
        try {
            Object handler = resolve(GET_INVENTORY.invoke(null, entity));
            if (handler == null) return false;
            return applyHandler(handler, tag);
        } catch (Throwable error) {
            reportFailure(error);
            return false;
        }
    }

    private static final class CuriosTags implements VehicleNbtSanitizer.Adapter<CompoundTag, ListTag> {
        private final CompoundTag root;
        private final java.util.Set<CompoundTag> inventories = identitySet();
        private final java.util.Set<CompoundTag> items = identitySet();
        private final java.util.Set<CompoundTag> components = identitySet();

        private static java.util.Set<CompoundTag> identitySet() {
            return java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        }

        CuriosTags(CompoundTag root) {
            this.root = root;
            for (String key : java.util.List.of("Stacks", "CosmeticStacks", "Cosmetics")) {
                if (!(root.get(key) instanceof CompoundTag inventory)) continue;
                inventories.add(inventory);
                for (Tag item : inventory.getList("Items", Tag.TAG_COMPOUND)) {
                    CompoundTag stack = (CompoundTag) item;
                    items.add(stack);
                    if (stack.get("components") instanceof CompoundTag visual) {
                        for (String name : java.util.List.copyOf(visual.getAllKeys())) {
                            Tag projected = projectComponent(name, visual.get(name));
                            if (projected == null) visual.remove(name);
                            else visual.put(name, projected);
                        }
                        components.add(visual);
                    }
                }
            }
        }

        @Override public boolean retainKey(CompoundTag parent, String key) {
            Tag value = parent.get(key);
            return switch (key) {
                case "Stacks", "CosmeticStacks", "Cosmetics" -> value instanceof CompoundTag;
                case "Items" -> inventories.contains(parent) && compoundList(value);
                case "components" -> items.contains(parent) && value instanceof CompoundTag;
                case "Renders", "ActiveStates" -> parent == root ? value instanceof CompoundTag : compoundList(value);
                case "Identifier", "DropRule" -> parent.contains(key, Tag.TAG_STRING);
                case "Slot", "Size", "SavedBaseSize", "BaseSize" -> parent.contains(key, Tag.TAG_INT);
                case "Active", "Render", "Visible", "RenderToggle", "Cosmetic", "ActiveState", "HasCosmetic" -> parent.contains(key, Tag.TAG_BYTE);
                case "Modifiers", "PermanentModifiers" -> compoundList(value);
                default -> !VehicleNbtSanitizer.isPrivateKey(key.substring(key.lastIndexOf(':') + 1))
                        && !VehicleNbtSanitizer.isPrivateKey(key);
            };
        }

        private static boolean compoundList(Tag value) {
            return value instanceof ListTag list && (list.isEmpty() || list.getElementType() == Tag.TAG_COMPOUND);
        }

        @Override public java.util.Collection<String> keys(CompoundTag c) { return components.contains(c) ? java.util.List.of() : c.getAllKeys(); }
        @Override public Object get(CompoundTag c, String key) { return c.get(key); }
        @Override public void remove(CompoundTag c, String key) { c.remove(key); }
        @Override public int listSize(ListTag l) { return l.size(); }
        @Override public Object listGet(ListTag l, int index) { return l.get(index); }
        @Override public void listRemove(ListTag l, int index) { l.remove(index); }
        @Override public CompoundTag asCompound(Object node) { return node instanceof CompoundTag c ? c : null; }
        @Override public ListTag asList(Object node) { return node instanceof ListTag l ? l : null; }
    }

    private static CompoundTag captureHandler(Object handler) throws ReflectiveOperationException {
        Object curiosValue = findMethod(handler, "getCurios").invoke(handler);
        if (!(curiosValue instanceof Map<?, ?> curios)) {
            throw new ReflectiveOperationException("Curios inventory did not expose slot map");
        }
        ListTag entries = new ListTag();
        for (Map.Entry<?, ?> entry : curios.entrySet()) {
            if (entries.size() >= MAX_SYNC_ENTRIES) break;
            if (!(entry.getKey() instanceof String identifier) || entry.getValue() == null) continue;
            Object syncValue = findMethod(entry.getValue(), "getSyncTag").invoke(entry.getValue());
            if (!(syncValue instanceof CompoundTag syncTag)) continue;
            // Sanitize Curios sync tag recursively to strip container/book/custom_data/private NBT
            // (fixes P1 #2; raw writeTag() fallback removed so full inventory NBT is NEVER exported!)
            CompoundTag safeCopy = syncTag.copy();
            sanitizeCuriosSyncTag(safeCopy);
            CompoundTag encoded = new CompoundTag();
            encoded.putString(SYNC_IDENTIFIER_KEY, identifier);
            encoded.put(SYNC_DATA_KEY, safeCopy);
            entries.add(encoded);
        }
        CompoundTag result = new CompoundTag();
        result.putInt(SYNC_VERSION_KEY, SYNC_VERSION);
        result.put(SYNC_ENTRIES_KEY, entries);
        return result;
    }

    /** Strips sensitive container/book/custom_data NBT recursively across ALL Curios tag branches (fixes P1 B6). */
    public static void sanitizeCuriosSyncTag(CompoundTag syncTag) {
        if (syncTag == null) return;
        VehicleNbtSanitizer.sanitizeCompound(syncTag, 0, new CuriosTags(syncTag));
    }

    private static Tag projectComponent(String key, Tag value) {
        return switch (key) {
            case "minecraft:enchantment_glint_override" -> value instanceof ByteTag flag
                    && (flag.getAsByte() == 0 || flag.getAsByte() == 1) ? flag : null;
            case "minecraft:custom_model_data" -> value.getId() == Tag.TAG_INT ? value : null;
            case "minecraft:base_color" -> value.getId() == Tag.TAG_STRING ? value : null;
            case "minecraft:dyed_color" -> value.getId() == Tag.TAG_INT ? value
                    : value instanceof CompoundTag c && c.contains("rgb", Tag.TAG_INT)
                    ? projectFields(c, Map.of("rgb", Tag.TAG_INT, "show_in_tooltip", Tag.TAG_BYTE)) : null;
            case "minecraft:trim" -> value instanceof CompoundTag c && c.contains("material", Tag.TAG_STRING)
                    && c.contains("pattern", Tag.TAG_STRING)
                    ? projectFields(c, Map.of("material", Tag.TAG_STRING, "pattern", Tag.TAG_STRING)) : null;
            case "minecraft:enchantments", "minecraft:stored_enchantments" ->
                    value instanceof CompoundTag c ? projectEnchantments(c) : null;
            case "minecraft:banner_patterns" -> projectList(value, Map.of("pattern", Tag.TAG_STRING,
                    "color", Tag.TAG_STRING), "pattern", "color");
            case "minecraft:profile" -> {
                if (!(value instanceof CompoundTag c)) yield null;
                var profile = projectFields(c, Map.of("name", Tag.TAG_STRING, "id", Tag.TAG_INT_ARRAY));
                var properties = projectList(c.get("properties"), Map.of("name", Tag.TAG_STRING,
                        "value", Tag.TAG_STRING, "signature", Tag.TAG_STRING), "name", "value");
                if (properties != null) profile.put("properties", properties);
                yield profile.isEmpty() ? null : profile;
            }
            case "minecraft:potion_contents" -> {
                if (!(value instanceof CompoundTag c)) yield null;
                var potion = projectFields(c, Map.of("potion", Tag.TAG_STRING, "custom_color", Tag.TAG_INT));
                var effects = projectList(c.get("custom_effects"), Map.of("id", Tag.TAG_STRING,
                        "amplifier", Tag.TAG_BYTE, "duration", Tag.TAG_INT, "ambient", Tag.TAG_BYTE,
                        "show_particles", Tag.TAG_BYTE, "show_icon", Tag.TAG_BYTE), "id");
                if (effects != null) {
                    for (Tag effect : effects) {
                        var details = (CompoundTag) effect;
                        byte icon = details.getByte("show_icon");
                        if (icon != 0 && icon != 1) details.remove("show_icon");
                    }
                    potion.put("custom_effects", effects);
                }
                yield potion.isEmpty() ? null : potion;
            }
            default -> null;
        };
    }

    private static CompoundTag projectFields(CompoundTag input, Map<String, ? extends Number> types) {
        var projected = new CompoundTag();
        types.forEach((key, type) -> {
            if (input.contains(key, type.intValue())) projected.put(key, input.get(key).copy());
        });
        return projected;
    }

    private static ListTag projectList(Tag value, Map<String, ? extends Number> types, String... required) {
        if (!(value instanceof ListTag list) || !CuriosTags.compoundList(list)) return null;
        var projected = new ListTag();
        for (Tag tag : list) {
            var entry = projectFields((CompoundTag) tag, types);
            if (java.util.Arrays.stream(required).allMatch(entry::contains)) projected.add(entry);
        }
        return projected;
    }

    private static CompoundTag projectEnchantments(CompoundTag input) {
        boolean wrapped = input.contains("levels");
        if (wrapped && !input.contains("levels", Tag.TAG_COMPOUND)) return null;
        var source = wrapped ? input.getCompound("levels") : input;
        var levels = new CompoundTag();
        for (String id : source.getAllKeys()) {
            if (source.contains(id, Tag.TAG_INT) && net.minecraft.resources.ResourceLocation.tryParse(id) != null) {
                levels.putInt(id, source.getInt(id));
            }
        }
        if (levels.isEmpty() && !source.isEmpty()) return null;
        if (!wrapped) return levels;
        var result = new CompoundTag();
        result.put("levels", levels);
        return result;
    }

    private static boolean applyHandler(Object handler, CompoundTag tag) throws ReflectiveOperationException {
        if (!tag.contains(SYNC_VERSION_KEY, Tag.TAG_INT) || tag.getInt(SYNC_VERSION_KEY) != SYNC_VERSION) {
            findMethod(handler, "readTag", Tag.class).invoke(handler, tag);
            return true;
        }
        Object currentValue = findMethod(handler, "getCurios").invoke(handler);
        if (!(currentValue instanceof Map<?, ?> currentHandlers)) return false;

        Map<String, Object> syncedHandlers = new LinkedHashMap<>();
        ListTag entries = tag.getList(SYNC_ENTRIES_KEY, Tag.TAG_COMPOUND);
        int limit = Math.min(entries.size(), MAX_SYNC_ENTRIES);
        for (int i = 0; i < limit; i++) {
            CompoundTag entry = entries.getCompound(i);
            String identifier = entry.getString(SYNC_IDENTIFIER_KEY);
            CompoundTag syncTag = entry.getCompound(SYNC_DATA_KEY);
            if (identifier.isEmpty()) continue;

            Object stacksHandler = currentHandlers.get(identifier);
            if (stacksHandler == null) {
                stacksHandler = createStacksHandler(handler, identifier);
            }
            findMethod(stacksHandler, "applySyncTag", CompoundTag.class).invoke(stacksHandler, syncTag);
            syncedHandlers.put(identifier, stacksHandler);
        }
        findMethod(handler, "setCurios", Map.class).invoke(handler, syncedHandlers);
        return true;
    }

    private static Object createStacksHandler(Object inventory, String identifier)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName(STACKS_HANDLER_CLASS);
        for (Constructor<?> ctor : type.getConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length == 2 && params[0].isInstance(inventory) && params[1] == String.class) {
                return ctor.newInstance(inventory, identifier);
            }
        }
        throw new NoSuchMethodException("No compatible CurioStacksHandler constructor");
    }

    private static Method findGetInventory() {
        try {
            return Class.forName(API_CLASS).getMethod("getCuriosInventory", LivingEntity.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object resolve(Object inventory) throws ReflectiveOperationException {
        if (inventory instanceof Optional<?> optional) return optional.orElse(null);
        if (inventory == null) return null;
        Object resolved = inventory.getClass().getMethod("resolve").invoke(inventory);
        return resolved instanceof Optional<?> optional ? optional.orElse(null) : null;
    }

    private static Method findMethod(Object target, String name, Class<?>... params)
            throws ReflectiveOperationException {
        try {
            return target.getClass().getMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            for (Class<?> iface : target.getClass().getInterfaces()) {
                try { return iface.getMethod(name, params); } catch (NoSuchMethodException ignored2) {}
            }
            throw ignored;
        }
    }

    private static void reportFailure(Throwable error) {
        if (!reflectionFailed) {
            reflectionFailed = true;
            LSSLogger.warn("Curios bridge failed; disabling far-player Curios sync: " + error.getMessage());
        }
    }
}
