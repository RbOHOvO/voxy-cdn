package dev.vox.lss.mctg.net;

import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.farplayers.FarPlayerRichWire;
import dev.vox.lss.mctg.client.MctgClientNetBridge;
import dev.vox.lss.mctg.server.MctgNeoServer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.HandlerThread;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/**
 * Optional NeoForge 1.21.1 payloads for {@code vss-mctg} v22.
 *
 * <p>Encodes and decodes raw custom-payload bytes directly (no extra VarInt length prefix),
 * matching Velocity and Paper plugin messages bit-for-bit in both directions.
 */
public final class MctgPayloads {
    private static final int MAX_CTRL_BYTES = BridgeControlWire.MAX_CONTROL_BYTES;
    private static final int MAX_RICH_BYTES = FarPlayerRichWire.MAX_FRAME_BYTES;

    private MctgPayloads() {}

    public static byte[] readRawRemaining(FriendlyByteBuf buf, int maxBytes) {
        int len = buf.readableBytes();
        if (len < 0 || len > maxBytes) {
            throw new IllegalArgumentException("Payload exceeds max size " + maxBytes + ": " + len);
        }
        byte[] out = new byte[len];
        buf.readBytes(out);
        return out;
    }

    public static void writeRawBytes(FriendlyByteBuf buf, byte[] data, int maxBytes) {
        if (data == null) return;
        if (data.length > maxBytes) {
            throw new IllegalArgumentException("Payload exceeds max size " + maxBytes + ": " + data.length);
        }
        buf.writeBytes(data);
    }

    public record IdentityConfigPayload(byte[] data) implements CustomPacketPayload {
        public static final Type<IdentityConfigPayload> TYPE =
                new Type<>(ResourceLocation.parse(BridgeControlWire.CHANNEL_IDENTITY_CONFIG));
        public static final StreamCodec<FriendlyByteBuf, IdentityConfigPayload> CODEC =
                StreamCodec.of(
                        (buf, p) -> writeRawBytes(buf, p.data(), MAX_CTRL_BYTES),
                        buf -> new IdentityConfigPayload(readRawRemaining(buf, MAX_CTRL_BYTES)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record BridgeCtrlPayload(byte[] data) implements CustomPacketPayload {
        public static final Type<BridgeCtrlPayload> TYPE =
                new Type<>(ResourceLocation.parse(BridgeControlWire.CHANNEL_LOD_SYNC));
        public static final StreamCodec<FriendlyByteBuf, BridgeCtrlPayload> CODEC =
                StreamCodec.of(
                        (buf, p) -> writeRawBytes(buf, p.data(), MAX_CTRL_BYTES),
                        buf -> new BridgeCtrlPayload(readRawRemaining(buf, MAX_CTRL_BYTES)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record FarPlayerRichPayload(byte[] data) implements CustomPacketPayload {
        public static final Type<FarPlayerRichPayload> TYPE =
                new Type<>(ResourceLocation.parse(FarPlayerRichWire.CHANNEL_FAR_PLAYER_RICH));
        public static final StreamCodec<FriendlyByteBuf, FarPlayerRichPayload> CODEC =
                StreamCodec.of(
                        (buf, p) -> writeRawBytes(buf, p.data(), MAX_RICH_BYTES),
                        buf -> new FarPlayerRichPayload(readRawRemaining(buf, MAX_RICH_BYTES)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** Safely sends a v22 control frame to {@code player} only when the client negotiated the optional channel. */
    public static boolean sendBridgeCtrlToPlayer(ServerPlayer player, byte[] data) {
        if (player == null || data == null || data.length == 0 || data.length > MAX_CTRL_BYTES) {
            return false;
        }
        if (player.connection == null || !player.connection.hasChannel(BridgeCtrlPayload.TYPE)) {
            return false;
        }
        try {
            PacketDistributor.sendToPlayer(player, new BridgeCtrlPayload(data));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Safely sends a C2S v22 control frame ({@code ClientViewSync}) only when the server negotiated the channel. */
    public static boolean sendBridgeCtrlToServer(byte[] data) {
        if (data == null || data.length == 0 || data.length > MAX_CTRL_BYTES) {
            return false;
        }
        return ClientSender.send(data);
    }

    private static final class ClientSender {
        static boolean send(byte[] data) {
            try {
                net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                if (mc == null) return false;
                var conn = mc.getConnection();
                if (conn == null || !conn.hasChannel(BridgeCtrlPayload.TYPE)) {
                    return false;
                }
                PacketDistributor.sendToServer(new BridgeCtrlPayload(data));
                return true;
            } catch (RuntimeException ignored) {
                return false;
            }
        }
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1")
                .optional()
                .executesOn(HandlerThread.MAIN);

        registrar.configurationToClient(IdentityConfigPayload.TYPE, IdentityConfigPayload.CODEC,
                (payload, ctx) -> MctgClientNetBridge.onIdentityConfig(payload.data()));

        registrar.playBidirectional(BridgeCtrlPayload.TYPE, BridgeCtrlPayload.CODEC,
                (payload, ctx) -> {
                    if (ctx.flow().isClientbound()) {
                        MctgClientNetBridge.onBridgeControl(payload.data());
                    } else {
                        MctgNeoServer.onClientBridgeControl(ctx.player(), payload.data());
                    }
                });

        registrar.playToClient(FarPlayerRichPayload.TYPE, FarPlayerRichPayload.CODEC,
                (payload, ctx) -> MctgClientNetBridge.onFarPlayerRich(payload.data()));
    }
}
