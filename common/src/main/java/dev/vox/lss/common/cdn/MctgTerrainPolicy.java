package dev.vox.lss.common.cdn;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Authoritative acquisition-policy seam connecting {@code vss-mctg} v22's CDN transport policy
 * directly to LSS's legacy Minecraft terrain request owners ({@code ClientNetGlue},
 * {@code LodRequestManager}, {@code RequestProcessingService}, and {@code PaperRequestProcessingService}).
 *
 * <p>Default predicates are inert ({@code clientBlocks = false}, {@code serverAllows = true})
 * so non-MCTG sessions and existing unit tests behave identically.
 */
public final class MctgTerrainPolicy {
    private static volatile BooleanSupplier clientLegacyTerrainBlocker = () -> false;
    private static volatile Predicate<UUID> serverNativeTerrainAllowance = uuid -> true;

    private MctgTerrainPolicy() {}

    public static void setClientLegacyTerrainBlocker(BooleanSupplier blocker) {
        clientLegacyTerrainBlocker = blocker == null ? () -> false : blocker;
    }

    public static void resetClientLegacyTerrainBlocker() {
        clientLegacyTerrainBlocker = () -> false;
    }

    /**
     * Returns {@code true} when the client's legacy MC terrain acquisition owner MUST NOT send
     * native MC chunk/DH terrain requests because v22 CDN sync owns terrain delivery.
     */
    public static boolean shouldClientBlockLegacyTerrain() {
        try {
            return clientLegacyTerrainBlocker.getAsBoolean();
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setServerNativeTerrainAllowance(Predicate<UUID> allowance) {
        serverNativeTerrainAllowance = allowance == null ? uuid -> true : allowance;
    }

    public static void resetServerNativeTerrainAllowance() {
        serverNativeTerrainAllowance = uuid -> true;
    }

    /**
     * Returns {@code true} when the server permits native MC terrain batch requests for
     * {@code playerUuid}. Fails closed on {@code null} or unexpected exceptions.
     */
    public static boolean isServerNativeTerrainAllowed(UUID playerUuid) {
        if (playerUuid == null) return false;
        try {
            return serverNativeTerrainAllowance.test(playerUuid);
        } catch (Throwable t) {
            return false;
        }
    }
}
