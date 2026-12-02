package dev.vox.lss.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.VoxyClientInstance", remap = false)
public abstract class VoxyClientShutdownMixin {

    @WrapOperation(method = "shutdown()V", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/commonImpl/VoxyInstance;shutdown()V"), require = 0, remap = false)
    private void vssmctg$closeSuperStorage(@Coerce Object instance, Operation<Void> original) {
        if (!VoxyVelocityLifecycleBridge.tryCloseDetachedStorage(instance, () -> original.call(instance))) {
            original.call(instance);
        }
    }
}
