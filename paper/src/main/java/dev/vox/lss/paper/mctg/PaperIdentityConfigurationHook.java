package dev.vox.lss.paper.mctg;

import dev.vox.lss.common.LSSLogger;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import net.kyori.adventure.key.Key;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;
import net.minecraft.resources.ResourceLocation;

import java.nio.charset.StandardCharsets;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Paper 1.21.1 Configuration-phase canonical identity announcer (plaintext v22, zero Ed25519).
 *
 * <p>Attaches via Paper's official {@link ChannelInitializeListenerHolder} Netty hook:
 * <ol>
 *   <li>Observes inbound Configuration-phase {@code minecraft:register} / {@code c:register}
 *       payloads non-destructively to confirm the client negotiated optional channel
 *       {@link BridgeControlWire#CHANNEL_IDENTITY_CONFIG};</li>
 *   <li>Right before outbound {@link ClientboundFinishConfigurationPacket} transitions the client
 *       to Play (and BEFORE {@code ClientboundLoginPacket} opens Voxy's database), injects a
 *       plaintext {@link BridgeControlWire.CanonicalIdentityMsg} ONLY for modded clients that
 *       registered the channel;</li>
 *   <li>Removes itself from the pipeline immediately once Configuration finishes so Play traffic
 *       pays zero overhead and vanilla clients remain completely untouched.</li>
 * </ol>
 */
public final class PaperIdentityConfigurationHook {
    private static final Key LISTENER_KEY = Key.key("vssmctg", "paper_identity_config");
    private static final String HANDLER_NAME = "vssmctg_paper_cfg_id";
    private static final int MAX_REGISTER_PAYLOAD_BYTES = 65_536;
    private static final ResourceLocation IDENTITY_CFG_RL =
            ResourceLocation.parse(BridgeControlWire.CHANNEL_IDENTITY_CONFIG);

    private PaperIdentityConfigurationHook() {}

    public static void register(Supplier<MctgPaperModule.IdentitySnapshot> snapshotSupplier) {
        try {
            unregister();
            ChannelInitializeListenerHolder.addListener(LISTENER_KEY, channel -> {
                var pipeline = channel.pipeline();
                if (pipeline.get(HANDLER_NAME) != null) return;
                var handler = new ConfigIdentityChannelHandler(snapshotSupplier);
                if (pipeline.get("packet_handler") != null) {
                    pipeline.addBefore("packet_handler", HANDLER_NAME, handler);
                } else {
                    pipeline.addLast(HANDLER_NAME, handler);
                }
            });
            LSSLogger.info("vss-mctg Paper Configuration-phase v22 identity hook installed (pre-login Voxy DB binding)");
        } catch (Throwable t) {
            LSSLogger.warn("vss-mctg Paper Configuration-phase identity hook unavailable: " + t.getMessage());
        }
    }

    public static void register(Supplier<CdnIdentity> identitySupplier, LongSupplier generationSupplier) {
        register(() -> {
            CdnIdentity id = identitySupplier == null ? null : identitySupplier.get();
            if (id == null) return null;
            long gen = generationSupplier == null ? 1L : generationSupplier.getAsLong();
            return new MctgPaperModule.IdentitySnapshot(id, gen);
        });
    }

    public static void unregister() {
        try {
            if (ChannelInitializeListenerHolder.hasListener(LISTENER_KEY)) {
                ChannelInitializeListenerHolder.removeListener(LISTENER_KEY);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Exact protocol-aware parser for Configuration-phase client channel registrations:
     * <ul>
     *   <li>{@code minecraft:register}: NUL ({@code 0x00}) delimited UTF-8 channel list; exact equality match ONLY;</li>
     *   <li>{@code c:register}: NeoForge {@code CommonRegisterPayload} wire format
     *       ({@code VarInt version, Utf8 protocol, VarInt count, count × Utf8 ResourceLocation});
     *       requires {@code protocol == "configuration"} and exact equality match ONLY;</li>
     *   <li>Any other channel identifier returns {@code false}.</li>
     * </ul>
     */
    public static boolean registerPayloadContainsChannel(String registerChannelId, byte[] bytes, String targetChannel) {
        if (registerChannelId == null || bytes == null || bytes.length == 0
                || targetChannel == null || targetChannel.isEmpty()) {
            return false;
        }
        if ("minecraft:register".equals(registerChannelId)) {
            return parseNulSeparatedRegister(bytes, targetChannel);
        }
        if ("c:register".equals(registerChannelId)) {
            return parseNeoForgeCommonRegister(bytes, targetChannel);
        }
        return false;
    }

    private static boolean parseNulSeparatedRegister(byte[] bytes, String targetChannel) {
        if (bytes.length > MAX_REGISTER_PAYLOAD_BYTES) {
            return false;
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        int start = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i == text.length() || text.charAt(i) == '\0') {
                if (i > start && text.substring(start, i).equals(targetChannel)) {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    private static boolean parseNeoForgeCommonRegister(byte[] bytes, String targetChannel) {
        if (bytes.length > MAX_REGISTER_PAYLOAD_BYTES) {
            return false;
        }
        ByteBuf raw = Unpooled.wrappedBuffer(bytes);
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(raw);
            int version = buf.readVarInt();
            if (version < 0) return false;
            String protocol = buf.readUtf(64);
            if (!"configuration".equals(protocol)) {
                return false;
            }
            int count = buf.readVarInt();
            if (count <= 0 || count > 4096) {
                return false;
            }
            boolean found = false;
            for (int i = 0; i < count; i++) {
                String ch = buf.readUtf(256);
                if (ResourceLocation.tryParse(ch) == null) {
                    return false;
                }
                if (targetChannel.equals(ch)) {
                    found = true;
                }
            }
            if (buf.readableBytes() != 0) {
                return false;
            }
            return found;
        } catch (RuntimeException malformed) {
            return false;
        } finally {
            raw.release();
        }
    }

    /** Netty Configuration-phase duplex handler (public static for unit testing on EmbeddedChannel). */
    public static final class ConfigIdentityChannelHandler extends ChannelDuplexHandler {
        private final Supplier<MctgPaperModule.IdentitySnapshot> snapshotSupplier;
        private boolean clientSupportsIdentityConfig = false;
        private boolean sentIdentity = false;

        public ConfigIdentityChannelHandler(Supplier<MctgPaperModule.IdentitySnapshot> snapshotSupplier) {
            this.snapshotSupplier = snapshotSupplier;
        }

        public ConfigIdentityChannelHandler(
                Supplier<CdnIdentity> identitySupplier,
                LongSupplier generationSupplier) {
            this(() -> {
                CdnIdentity id = identitySupplier == null ? null : identitySupplier.get();
                if (id == null) return null;
                long gen = generationSupplier == null ? 1L : generationSupplier.getAsLong();
                return new MctgPaperModule.IdentitySnapshot(id, gen);
            });
        }

        public boolean clientSupportsIdentityConfig() {
            return clientSupportsIdentityConfig;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (!clientSupportsIdentityConfig && msg instanceof ServerboundCustomPayloadPacket pkt) {
                if (pkt.payload() instanceof DiscardedPayload dp) {
                    ResourceLocation id = dp.id();
                    String idStr = id.toString();
                    if ("minecraft:register".equals(idStr) || "c:register".equals(idStr)) {
                        ByteBuf data = dp.data();
                        if (data != null && data.isReadable()) {
                            int len = data.readableBytes();
                            if (len <= MAX_REGISTER_PAYLOAD_BYTES) {
                                byte[] copy = new byte[len];
                                data.getBytes(data.readerIndex(), copy);
                                if (registerPayloadContainsChannel(idStr, copy, BridgeControlWire.CHANNEL_IDENTITY_CONFIG)) {
                                    clientSupportsIdentityConfig = true;
                                }
                            }
                        }
                    }
                }
            }
            super.channelRead(ctx, msg);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg instanceof ClientboundFinishConfigurationPacket) {
                if (clientSupportsIdentityConfig && !sentIdentity) {
                    MctgPaperModule.IdentitySnapshot snap =
                            snapshotSupplier == null ? null : snapshotSupplier.get();
                    if (snap != null && snap.identity() != null) {
                        try {
                            byte[] encoded = BridgeControlWire.encode(
                                    new BridgeControlWire.CanonicalIdentityMsg(
                                            snap.identity(), snap.switchGeneration()));
                            ClientboundCustomPayloadPacket idPkt = new ClientboundCustomPayloadPacket(
                                    new DiscardedPayload(IDENTITY_CFG_RL, Unpooled.wrappedBuffer(encoded)));
                            ctx.write(idPkt);
                            sentIdentity = true;
                        } catch (RuntimeException e) {
                            LSSLogger.warn("vss-mctg Paper failed encoding Configuration identity packet: " + e.getMessage());
                        }
                    }
                }
                super.write(ctx, msg, promise);
                try {
                    if (ctx.pipeline().get(HANDLER_NAME) == this) {
                        ctx.pipeline().remove(this);
                    }
                } catch (RuntimeException ignored) {
                }
                return;
            }
            super.write(ctx, msg, promise);
        }
    }
}
