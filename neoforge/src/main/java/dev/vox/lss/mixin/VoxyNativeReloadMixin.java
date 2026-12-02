package dev.vox.lss.mixin;

import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.VoxyCommands", remap = false)
public abstract class VoxyNativeReloadMixin {

    @Inject(method = "reloadInstance(Lcom/mojang/brigadier/context/CommandContext;)I",
            at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void vssmctg$fenceNativeReload(CallbackInfoReturnable<Integer> cir) {
        Integer result = VoxyVelocityLifecycleBridge.interceptNativeVoxyReload();
        if (result != null) {
            cir.setReturnValue(result);
        }
    }
}
