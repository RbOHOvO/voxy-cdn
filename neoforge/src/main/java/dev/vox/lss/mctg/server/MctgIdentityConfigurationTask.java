package dev.vox.lss.mctg.server;

import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.mctg.net.MctgPayloads;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.configuration.ServerConfigurationPacketListener;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.configuration.ICustomConfigurationTask;

import java.util.function.Consumer;

/**
 * NeoForge Configuration-phase task announcing the backend's plaintext canonical
 * {@link CdnIdentity} BEFORE {@code ClientboundLoginPacket} triggers Voxy DB initialization.
 *
 * <p>Strictly gates payload send on {@code listener.hasChannel(IdentityConfigPayload.TYPE)}
 * and finishes the task in {@code finally} so vanilla/unmodded clients never hang.
 */
public final class MctgIdentityConfigurationTask implements ICustomConfigurationTask {
    public static final Type TYPE = new Type(ResourceLocation.parse(BridgeControlWire.CHANNEL_IDENTITY_CONFIG));

    private final ServerConfigurationPacketListener listener;

    public MctgIdentityConfigurationTask(ServerConfigurationPacketListener listener) {
        this.listener = listener;
    }

    @Override
    public void run(Consumer<CustomPacketPayload> sender) {
        try {
            if (!listener.hasChannel(MctgPayloads.IdentityConfigPayload.TYPE)) {
                return;
            }
            CdnIdentity id = MctgNeoServer.currentIdentity();
            MctgServerConfig cfg = MctgNeoServer.config();
            if (id != null && cfg != null && cfg.enabled) {
                long gen = Math.max(1L, MctgNeoServer.currentSwitchGeneration());
                byte[] encoded = BridgeControlWire.encode(new BridgeControlWire.CanonicalIdentityMsg(id, gen));
                sender.accept(new MctgPayloads.IdentityConfigPayload(encoded));
            }
        } finally {
            listener.finishCurrentTask(TYPE);
        }
    }

    @Override
    public Type type() {
        return TYPE;
    }
}
