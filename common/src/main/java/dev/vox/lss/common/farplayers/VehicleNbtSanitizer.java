package dev.vox.lss.common.farplayers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * Platform-neutral recursive sanitizer for complex vehicle/contraption NBT trees.
 *
 * <p>Walks both compound maps and list elements recursively (with a hard depth cap) and strips
 * private/secret keys case-insensitively (inventories, item containers, ownership, server
 * attachments, custom_data, book pages, fluid/fuel storage) so Create train carriages and
 * complex vehicles never leak container contents or server metadata to distant viewers.
 */
public final class VehicleNbtSanitizer {
    public static final int MAX_SANITIZE_DEPTH = 6;

    public static final Set<String> PRIVATE_KEYS_LOWER = Set.of(
            "passengers", "uuid", "uuidmost", "uuidleast",
            "items", "inventory", "storage", "fluidtank", "fluids", "fuel",
            "loottable", "loottableseed", "owner", "trusted", "handitems", "armoritems",
            "forgecaps", "neoforge:attachments", "bukkitvalues", "paper.origin", "paper.frommobspawner",
            "customdata", "custom_data", "components", "book", "pages"
    );

    private VehicleNbtSanitizer() {}

    public interface Adapter<C, L> {
        default boolean retainKey(C compound, String key) { return !isPrivateKey(key); }
        Collection<String> keys(C compound);
        Object get(C compound, String key);
        void remove(C compound, String key);
        int listSize(L list);
        Object listGet(L list, int index);
        void listRemove(L list, int index);
        C asCompound(Object node);
        L asList(Object node);
    }

    public static boolean isPrivateKey(String key) {
        return key != null && PRIVATE_KEYS_LOWER.contains(key.toLowerCase(Locale.ROOT));
    }

    public static <C, L> void sanitizeCompound(C compound, int depth, Adapter<C, L> adapter) {
        if (compound == null) return;
        for (String key : new ArrayList<>(adapter.keys(compound))) {
            if (!adapter.retainKey(compound, key)) {
                adapter.remove(compound, key);
                continue;
            }
            Object child = adapter.get(compound, key);
            C nestedCompound = adapter.asCompound(child);
            if (nestedCompound != null) {
                if (depth >= MAX_SANITIZE_DEPTH) {
                    adapter.remove(compound, key);
                } else {
                    sanitizeCompound(nestedCompound, depth + 1, adapter);
                }
                continue;
            }
            L nestedList = adapter.asList(child);
            if (nestedList != null) {
                if (depth >= MAX_SANITIZE_DEPTH) {
                    adapter.remove(compound, key);
                } else {
                    sanitizeList(nestedList, depth + 1, adapter);
                }
            }
        }
    }

    private static <C, L> void sanitizeList(L list, int depth, Adapter<C, L> adapter) {
        for (int i = adapter.listSize(list) - 1; i >= 0; i--) {
            Object elem = adapter.listGet(list, i);
            C nestedCompound = adapter.asCompound(elem);
            if (nestedCompound != null) {
                if (depth >= MAX_SANITIZE_DEPTH) {
                    adapter.listRemove(list, i);
                } else {
                    sanitizeCompound(nestedCompound, depth + 1, adapter);
                }
                continue;
            }
            L nestedList = adapter.asList(elem);
            if (nestedList != null) {
                if (depth >= MAX_SANITIZE_DEPTH) {
                    adapter.listRemove(list, i);
                } else {
                    sanitizeList(nestedList, depth + 1, adapter);
                }
            }
        }
    }
}
