package dev.vox.lss.mctg.server;

import dev.vox.lss.common.LSSLogger;
import net.minecraft.world.entity.Entity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Pure-reflection soft dependency for Create 6.x contraptions and railway carriages on
 * NeoForge 1.21.1. Extracts contraption/train identity ({@code isCreateContraption},
 * {@code trainUuid}, {@code carriageIndex}, {@code assemblyEpoch}) without force-loading
 * chunks or requiring Create at compile time.
 */
public final class CreateRailwayServerCompat {
    private static final String ABSTRACT_CONTRAPTION =
            "com.simibubi.create.content.contraptions.AbstractContraptionEntity";
    private static final String CARRIAGE_CONTRAPTION =
            "com.simibubi.create.content.trains.entity.CarriageContraptionEntity";

    private static volatile boolean probed = false;
    private static volatile Class<?> contraptionClass;
    private static volatile Class<?> carriageClass;
    private static volatile Field trainIdField;
    private static volatile Field carriageIndexField;
    private static volatile Method getContraptionMethod;

    public record ContraptionMeta(
            boolean isCreateContraption,
            UUID trainUuid,
            int carriageIndex,
            int assemblyEpoch
    ) {
        public static final ContraptionMeta NONE = new ContraptionMeta(false, null, -1, 0);
    }

    private CreateRailwayServerCompat() {}

    public static ContraptionMeta inspect(Entity vehicle) {
        if (vehicle == null) return ContraptionMeta.NONE;
        ensureProbed();
        if (contraptionClass == null || !contraptionClass.isInstance(vehicle)) {
            return ContraptionMeta.NONE;
        }
        UUID trainUuid = null;
        int carriageIdx = -1;
        int epoch = vehicle.getId();
        try {
            if (carriageClass != null && carriageClass.isInstance(vehicle)) {
                if (trainIdField != null && trainIdField.get(vehicle) instanceof UUID id) {
                    trainUuid = id;
                }
                if (carriageIndexField != null) {
                    carriageIdx = carriageIndexField.getInt(vehicle);
                }
            }
            if (getContraptionMethod != null) {
                Object contraption = getContraptionMethod.invoke(vehicle);
                if (contraption != null) {
                    epoch = System.identityHashCode(contraption);
                }
            }
        } catch (Throwable ignored) {
            // Safe fallback: still marked as Create contraption so client applies readiness gate!
        }
        return new ContraptionMeta(true, trainUuid, carriageIdx, epoch);
    }

    private static void ensureProbed() {
        if (probed) return;
        synchronized (CreateRailwayServerCompat.class) {
            if (probed) return;
            try {
                Class<?> ac = Class.forName(ABSTRACT_CONTRAPTION);
                contraptionClass = ac;
                getContraptionMethod = ac.getMethod("getContraption");
                try {
                    Class<?> cc = Class.forName(CARRIAGE_CONTRAPTION);
                    carriageClass = cc;
                    trainIdField = findField(cc, "trainId");
                    carriageIndexField = findField(cc, "carriageIndex");
                } catch (Throwable ignored) {
                    carriageClass = null;
                }
                LSSLogger.info("vss-mctg: Create 6.x contraption & railway server adapter active");
            } catch (Throwable ignored) {
                contraptionClass = null;
            } finally {
                probed = true;
            }
        }
    }

    private static Field findField(Class<?> cls, String name) {
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e2) {
                return null;
            }
        }
    }
}
