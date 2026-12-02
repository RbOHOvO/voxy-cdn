package dev.vox.lss.mixin;

import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.file.Path;

/**
 * Redirects Voxy's multiplayer {@code getBasePath()} to the canonical signed
 * {@code (clusterId, serverId, worldUid, incarnation, policyHash)} directory and records
 * whichever base directory Voxy actually opens in {@link VoxyVelocityLifecycleBridge#noteOpenedVoxyPath}.
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.VoxyClientInstance", remap = false)
public abstract class VoxyStoragePathMixin {

    @Inject(method = "getBasePath()Ljava/nio/file/Path;", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void vssmctg$canonicalStorageBasePath(CallbackInfoReturnable<Path> cir) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getSingleplayerServer() != null) return;
            Path selected = VoxyVelocityLifecycleBridge.resolveVoxyBasePath(mc.gameDirectory.toPath());
            if (selected != null) {
                VoxyVelocityLifecycleBridge.noteSelectedMultiplayerPath(selected);
                VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(selected);
                cir.setReturnValue(selected);
            }
        } catch (Throwable ignored) {
            // Keep early client initialization failures out of the login packet handler.
        }
    }

    @Inject(method = "getBasePath()Ljava/nio/file/Path;", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private static void vssmctg$recordResolvedVoxyBasePath(CallbackInfoReturnable<Path> cir) {
        try {
            Path path = cir.getReturnValue();
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getSingleplayerServer() == null) {
                Path selected = VoxyVelocityLifecycleBridge.resolveDefaultMultiplayerPath(path);
                if (selected != path) cir.setReturnValue(selected);
                path = selected;
                VoxyVelocityLifecycleBridge.noteSelectedMultiplayerPath(path);
            }
            VoxyVelocityLifecycleBridge.noteOpenedVoxyPath(path);
        } catch (Throwable ignored) {
            // Recording the path must never disconnect a player during login.
        }
    }
}
