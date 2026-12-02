package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.config.menu.LegacySodiumPage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pure-reflection soft dependency for Embeddium on NeoForge 1.21.1: detects
 * {@code org.embeddedt.embeddium.api.OptionGUIConstructionEvent} at startup and hooks
 * LSS / {@code vss-mctg}'s {@link LegacySodiumPage#build()} pages directly into Embeddium's
 * Video Settings screen alongside Sodium 0.6/0.7/0.8+ (fixes P2 wrong method lookup).
 */
public final class EmbeddiumOptionsBridge {
    private static final String EMBEDDIUM_EVENT = "org.embeddedt.embeddium.api.OptionGUIConstructionEvent";

    private EmbeddiumOptionsBridge() {}

    public static void register() {
        try {
            Class<?> eventClass = Class.forName(EMBEDDIUM_EVENT, false, EmbeddiumOptionsBridge.class.getClassLoader());
            Field busField = eventClass.getField("BUS");
            Object bus = busField.get(null);
            Method addListener = null;
            for (Method m : bus.getClass().getMethods()) {
                if ("addListener".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(Consumer.class)) {
                    addListener = m;
                    break;
                }
            }
            if (addListener == null) return;
            Consumer<Object> listener = EmbeddiumOptionsBridge::onConstruct;
            addListener.invoke(bus, listener);
            LSSLogger.info("vss-mctg: registered Embeddium options event bridge");
        } catch (ClassNotFoundException ignored) {
            // Embeddium not installed
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: Embeddium options bridge skipped: " + t.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static void onConstruct(Object event) {
        try {
            Object pagesObj = event.getClass().getMethod("getPages").invoke(event);
            if (pagesObj instanceof List<?> rawPages) {
                appendBuiltPages((List<Object>) rawPages, LegacySodiumPage::build);
            }
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg: Embeddium options page construction failed: " + t.getMessage());
        }
    }

    /** Testable seam: builds pages via {@code pageBuilder} and appends every non-null page to {@code targetPages}. */
    public static int appendBuiltPages(List<Object> targetPages, Supplier<List<Object>> pageBuilder) {
        if (targetPages == null || pageBuilder == null) return 0;
        List<Object> built = pageBuilder.get();
        if (built == null || built.isEmpty()) return 0;
        int added = 0;
        for (Object page : built) {
            if (page != null) {
                targetPages.add(page);
                added++;
            }
        }
        return added;
    }
}
