package dev.vox.lss.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "me.cortex.voxy.commonImpl.VoxyInstance", remap = false)
public abstract class VoxyInstanceLifecycleMixin {
    @WrapMethod(method = "shutdown()V", require = 0, remap = false)
    private void vssmctg$closeInheritedStorage(Operation<Void> original) {
        if (!VoxyVelocityLifecycleBridge.tryCloseInheritedStorage(this, () -> original.call())) original.call();
    }
}
