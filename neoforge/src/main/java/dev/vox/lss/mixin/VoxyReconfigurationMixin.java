package dev.vox.lss.mixin;

import dev.vox.lss.mctg.client.VoxyVelocityLifecycleBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fixes Voxy 1.21.1's Velocity Reconfiguration bug WITHOUT deadlocking (P0-10) and prevents
 * {@code RocksDB LOCK} collisions when a rapid backend switch or reconnect enters {@code handleLogin}
 * while a previous background Voxy shutdown is still releasing its storage lock (C-P0-4).
 */
@Mixin(ClientPacketListener.class)
public abstract class VoxyReconfigurationMixin {

    @Inject(method = "handleLogin", at = @At("HEAD"), require = 0)
    private void vssmctg$beforeClientLogin(ClientboundLoginPacket packet, CallbackInfo ci) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.isSameThread()) {
                VoxyVelocityLifecycleBridge.onBeforeClientLogin();
            }
        } catch (Throwable ignored) {
            // Containment: never abort login packet processing
        }
    }

    @Inject(method = "handleConfigurationStart", at = @At("RETURN"), require = 0)
    private void vssmctg$onVelocityReconfigurationDone(ClientboundStartConfigurationPacket packet, CallbackInfo ci) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.isSameThread()) {
                VoxyVelocityLifecycleBridge.onConfigurationStart();
            }
        } catch (Throwable ignored) {
            // Containment: never abort Velocity backend transition
        }
    }
}
