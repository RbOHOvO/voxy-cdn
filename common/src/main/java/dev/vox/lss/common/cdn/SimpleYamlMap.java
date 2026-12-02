package dev.vox.lss.common.cdn;

import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Exposes {@code :common}'s relocated SnakeYAML Engine parser as a plain {@link Map} loader
 * and provides shared YAML value/serialization/atomic-write helpers so platform modules
 * ({@code :neoforge}, {@code :paper}, {@code :velocity-bridge}) never require a direct
 * compile/runtime dependency on SnakeYAML or Netty.
 */
public final class SimpleYamlMap {
    private static final long MAX_SAFE_KBPS = Long.MAX_VALUE / 1000L;

    private SimpleYamlMap() {}

    @SuppressWarnings("unchecked")
    public static Map<Object, Object> parse(String yamlText) {
        if (yamlText == null || yamlText.isBlank()) return Map.of();
        Object loaded = new Load(LoadSettings.builder().build()).loadFromString(yamlText);
        return loaded instanceof Map<?, ?> m ? (Map<Object, Object>) m : Map.of();
    }

    public static String str(Map<?, ?> m, String key, String def) {
        if (m == null) return def;
        Object v = m.get(key);
        return v == null ? def : String.valueOf(v);
    }

    public static boolean bool(Map<?, ?> m, String key, boolean def) {
        if (m == null) return def;
        Object v = m.get(key);
        if (v instanceof Boolean b) return b;
        return v == null ? def : Boolean.parseBoolean(String.valueOf(v));
    }

    public static long num(Map<?, ?> m, String key, long def) {
        if (m == null) return def;
        Object v = m.get(key);
        if (v instanceof Number n) return n.longValue();
        if (v == null) return def;
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static double dbl(Map<?, ?> m, String key, double def) {
        if (m == null) return def;
        Object v = m.get(key);
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : def;
        }
        if (v == null) return def;
        try {
            double d = Double.parseDouble(String.valueOf(v).trim());
            return Double.isFinite(d) ? d : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static Map<?, ?> map(Map<?, ?> m, String key) {
        if (m == null) return Map.of();
        Object v = m.get(key);
        return v instanceof Map<?, ?> sub ? sub : Map.of();
    }

    public static List<String> parseStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof Iterable<?> it) {
            for (Object o : it) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    out.add(String.valueOf(o).trim());
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String p : s.split(",")) {
                if (!p.isBlank()) {
                    out.add(p.trim());
                }
            }
        }
        return out;
    }

    public static String yamlQuote(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r") + "\"";
    }

    public static String formatYamlList(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            sb.append("\n  - ").append(yamlQuote(s));
        }
        return sb.toString();
    }

    public static void writeAtomically(Path path, String content) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static long kbpsToBytesPerSec(long kbps) {
        if (kbps <= 0L) return 0L;
        return (Math.min(kbps, MAX_SAFE_KBPS) * 1000L) / 8L;
    }
}
