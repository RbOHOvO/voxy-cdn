package dev.vox.lss.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.ClientSessionEvents", remap = false)
public abstract class VoxyClientSessionMixin {
    // sessionStart has already set inSession here. Defer before its duplicate-instance assertion.
    @Inject(method = "sessionStart()V", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/commonImpl/VoxyCommon;getInstance()Lme/cortex/voxy/commonImpl/VoxyInstance;"),
            cancellable = true, require = 0, remap = false)
    private static void vssmctg$deferRetiringSession(CallbackInfo ci) {
        if (VoxyVelocityLifecycleBridge.hasPendingInstanceShutdown()
                && VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer()) ci.cancel();
    }

    @WrapOperation(method = "sessionStart()V", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/commonImpl/VoxyCommon;createInstance()V"), require = 0, remap = false)
    private static void vssmctg$createAfterRetirement(Operation<Void> original) {
        if (VoxyVelocityLifecycleBridge.shouldBlockVoxyCreateAndDefer()) return;
        original.call();
        VoxyVelocityLifecycleBridge.onNativeVoxyCreateReturn();
    }

    @WrapOperation(method = "sessionEnd()V", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/commonImpl/VoxyCommon;shutdownInstance()V"), require = 0, remap = false)
    private static void vssmctg$closeAfterDrain(Operation<Void> original) throws Throwable {
        VoxyVelocityLifecycleBridge.shutdownNativeSession(() -> original.call());
    }
}
