package dev.vox.lss.mctg.client;

import dev.vox.lss.common.LSSLogger;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelAccessor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-reflection Create 6.x + Flywheel 1.0 client safety &amp; visual lifecycle adapter.
 *
 * <p>Uses Flywheel 1.0's real {@code VisualizationManager.get(level).entities().queueRemove(entity)}
 * API (fixes P1-18) plus {@code entity.onClientRemoval()} so zero GPU instancing buffers leak
 * when distant contraptions retire or on Velocity sub-server switches.
 */
public final class CreateContraptionClientCompat {
    private static final String ABSTRACT_CONTRAPTION =
            "com.simibubi.create.content.contraptions.AbstractContraptionEntity";
    private static final String CARRIAGE_CONTRAPTION =
            "com.simibubi.create.content.trains.entity.CarriageContraptionEntity";
    private static final String FLYWHEEL_VIS_MANAGER =
            "dev.engine_room.flywheel.api.visualization.VisualizationManager";

    private static final AtomicBoolean WARN_LATCH = new AtomicBoolean(false);
    private static volatile boolean probed = false;
    private static volatile Class<?> contraptionClass;
    private static volatile Class<?> carriageClass;
    private static volatile Method getContraptionMethod;
    private static volatile Method isReadyForRenderMethod;
    private static volatile Field validForRenderField;
    private static volatile Method visManagerGetMethod;

    private CreateContraptionClientCompat() {}

    public static boolean isSafeToUse(Entity entity) {
        if (entity == null || entity.isRemoved()) return false;
        ensureProbed();
        if (contraptionClass == null || !contraptionClass.isInstance(entity)) {
            return true;
        }
        try {
            Object contraption = getContraptionMethod.invoke(entity);
            if (contraption == null) return false;
            if (!Boolean.TRUE.equals(isReadyForRenderMethod.invoke(entity))) return false;
            if (carriageClass != null && carriageClass.isInstance(entity) && validForRenderField != null) {
                if (!validForRenderField.getBoolean(entity)) return false;
            }
            return true;
        } catch (Throwable t) {
            if (WARN_LATCH.compareAndSet(false, true)) {
                LSSLogger.warn("vss-mctg: Create contraption readiness check failed for "
                        + entity.getType() + ": " + t.getMessage());
            }
            return false;
        }
    }

    /** Safely retires a synthetic distant vehicle and queues Flywheel 1.0 entity visual removal. */
    public static void disposeSyntheticEntity(Entity entity) {
        if (entity == null) return;
        ensureProbed();
        try {
            if (visManagerGetMethod != null && entity.level() != null) {
                Object mgr = visManagerGetMethod.invoke(null, entity.level());
                if (mgr != null) {
                    Object entities = mgr.getClass().getMethod("entities").invoke(mgr);
                    if (entities != null) {
                        entities.getClass().getMethod("queueRemove", Object.class).invoke(entities, entity);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Flywheel absent or different API variant
        }
        try {
            if (!entity.isRemoved()) {
                entity.ejectPassengers();
                entity.setRemoved(Entity.RemovalReason.DISCARDED);
                entity.onClientRemoval();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void ensureProbed() {
        if (probed) return;
        synchronized (CreateContraptionClientCompat.class) {
            if (probed) return;
            try {
                Class<?> ac = Class.forName(ABSTRACT_CONTRAPTION);
                contraptionClass = ac;
                getContraptionMethod = ac.getMethod("getContraption");
                isReadyForRenderMethod = ac.getMethod("isReadyForRender");
                try {
                    Class<?> cc = Class.forName(CARRIAGE_CONTRAPTION);
                    carriageClass = cc;
                    Field f = cc.getField("validForRender");
                    f.setAccessible(true);
                    validForRenderField = f;
                } catch (Throwable ignored) {
                    carriageClass = null;
                }
            } catch (Throwable ignored) {
                contraptionClass = null;
            }
            try {
                Class<?> vm = Class.forName(FLYWHEEL_VIS_MANAGER);
                visManagerGetMethod = vm.getMethod("get", LevelAccessor.class);
            } catch (Throwable ignored) {
                visManagerGetMethod = null;
            }
            probed = true;
        }
    }
}
