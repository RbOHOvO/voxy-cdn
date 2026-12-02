package dev.vox.lss.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.PlayerChannelRegisterEvent;
import com.velocitypowered.api.event.player.PlayerChannelUnregisterEvent;
import com.velocitypowered.api.event.player.configuration.PlayerConfigurationEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import dev.vox.lss.common.cdn.BridgeControlWire;
import dev.vox.lss.common.cdn.CdnIdentity;
import dev.vox.lss.common.store.ZstdRuntime;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Velocity 3.4+ stateless v22 Bridge Plugin for {@code vss-mctg}.
 *
 * <p>Architecture invariants:
 * <ul>
 *   <li>Hosts the dedicated plain-HTTP/1.1 + WebSocket origin proxy ({@link BridgeOriginServer})
 *       and authenticated reverse sub-server tunnels ({@link SubServerRegistry});</li>
 *   <li><b>Zero control-plane interception</b>: leaves {@link BridgeControlWire#CHANNEL_LOD_SYNC},
 *       {@link BridgeControlWire#CHANNEL_IDENTITY_CONFIG}, and {@code vssmctg:far_players_rich}
 *       unregistered in Velocity's {@code ChannelRegistrar} (and subscribes NO {@code PluginMessageEvent}
 *       handler) so Velocity 3.4 forwards custom payloads transparently at zero-copy Netty speed
 *       between clients and backend sub-servers in both Configuration and Play phases;</li>
 *   <li><b>Zero player permission or coordinate state on Bridge</b>: delivers only an optional
 *       early Configuration-phase {@link BridgeControlWire.CanonicalIdentityMsg} hint to modded
 *       clients that explicitly registered {@code vssmctg:identity_cfg} (never overriding the
 *       sub-server's authoritative Configuration task at finish).</li>
 * </ul>
 */
@Plugin(
        id = "vss-mctg-bridge",
        name = "VSS-MCTG Velocity Bridge",
        version = "0.23.0-mctg",
        authors = {"IamZRN"}
)
public final class VssMctgVelocityPlugin {
    private static final MinecraftChannelIdentifier IDENTITY_CFG_CHANNEL =
            MinecraftChannelIdentifier.from(BridgeControlWire.CHANNEL_IDENTITY_CONFIG);

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDir;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "vss-mctg-bridge-sched");
        t.setDaemon(true);
        return t;
    });

    private final Set<Player> identityCfgCapablePlayers =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    private volatile BridgeConfig config;
    private volatile SubServerRegistry subServers;
    private volatile BridgeOriginServer originServer;

    @Inject
    public VssMctgVelocityPlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDir = dataDir;
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
        try {
            BridgeConfig loaded = BridgeConfig.loadOrCreate(dataDir.resolve("config.yml"));
            loaded.validateOrThrow();
            this.config = loaded;
            ZstdRuntime.configure(loaded.zstdProvider);

            this.subServers = new SubServerRegistry(loaded, scheduler, logger);
            this.originServer = new BridgeOriginServer(loaded, subServers);
            InetSocketAddress bound = originServer.startDedicatedListener();

            // Intentionally do NOT register CHANNEL_LOD_SYNC or CHANNEL_IDENTITY_CONFIG in
            // proxy.getChannelRegistrar(): Velocity 3.4 forwards unregistered custom payloads
            // directly between clients and backend sub-servers without copying or intercepting.
            proxy.getCommandManager().register(
                    proxy.getCommandManager().metaBuilder("mctgbridge").aliases("vssmctg").build(),
                    new BridgeAdminCommand());

            logger.info("vss-mctg v22 Velocity Bridge ready (cluster={}, cdn={}, listen={}, cdnRequired={})",
                    loaded.clusterId, loaded.cdnPublicBaseUrl, bound, loaded.cdnRequired);
        } catch (Exception e) {
            logger.error("Failed to initialize vss-mctg Velocity Bridge; rolling back resources", e);
            rollbackResources();
        }
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        rollbackResources();
        identityCfgCapablePlayers.clear();
        scheduler.shutdownNow();
    }

    private void rollbackResources() {
        if (originServer != null) {
            originServer.close();
            originServer = null;
        }
    }

    @Subscribe
    public void onPlayerChannelRegister(PlayerChannelRegisterEvent event) {
        Player player = event.getPlayer();
        if (player == null || event.getChannels() == null) return;
        for (ChannelIdentifier ch : event.getChannels()) {
            if (IDENTITY_CFG_CHANNEL.equals(ch)
                    || BridgeControlWire.CHANNEL_IDENTITY_CONFIG.equalsIgnoreCase(ch.getId())) {
                identityCfgCapablePlayers.add(player);
                break;
            }
        }
    }

    @Subscribe
    public void onPlayerChannelUnregister(PlayerChannelUnregisterEvent event) {
        Player player = event.getPlayer();
        if (player == null || event.getChannels() == null) return;
        for (ChannelIdentifier ch : event.getChannels()) {
            if (IDENTITY_CFG_CHANNEL.equals(ch)
                    || BridgeControlWire.CHANNEL_IDENTITY_CONFIG.equalsIgnoreCase(ch.getId())) {
                identityCfgCapablePlayers.remove(player);
                break;
            }
        }
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        if (event.getPlayer() != null) {
            identityCfgCapablePlayers.remove(event.getPlayer());
        }
    }

    @Subscribe
    public void onPlayerConfiguration(PlayerConfigurationEvent event) {
        sendStatelessIdentityHintIfCapable(event.player(), event.server());
    }

    private void sendStatelessIdentityHintIfCapable(Player player, ServerConnection conn) {
        SubServerRegistry reg = this.subServers;
        if (reg == null || player == null || conn == null || !identityCfgCapablePlayers.contains(player)) {
            return;
        }
        Optional<SubServerRegistry.NamespaceState> nsOpt = reg.byServerId(conn.getServerInfo().getName());
        if (nsOpt.isEmpty() || !nsOpt.get().isConnected() || nsOpt.get().identity == null) {
            return;
        }
        try {
            CdnIdentity identity = nsOpt.get().identity;
            byte[] payload = BridgeControlWire.encode(new BridgeControlWire.CanonicalIdentityMsg(identity, 0L));
            player.sendPluginMessage(IDENTITY_CFG_CHANNEL, payload);
        } catch (RuntimeException ignored) {
        }
    }

    String formatStatusOutput() {
        BridgeConfig.RuntimeSnapshot snap = subServers.runtimeSnapshot();
        BridgeConfig cfg = this.config;
        InetSocketAddress bound = originServer == null ? null : originServer.boundAddress();
        StringBuilder sb = new StringBuilder("vss-mctg v22 Bridge Status: cluster=")
                .append(snap.clusterId())
                .append(", cdn=").append(snap.cdnPublicBaseUrl())
                .append(", cdnRequired=").append(snap.cdnRequired())
                .append(", listen=").append(bound != null ? bound : (cfg.dedicatedOriginHost + ":" + cfg.dedicatedOriginPort))
                .append(", maxConcurrentPullsPerServer=").append(snap.maxConcurrentOriginPullsPerServer())
                .append(", globalOriginKbps=").append(snap.globalOriginUploadKbps())
                .append(", inFlightBytes=").append(subServers.globalInFlightBytes())
                .append('/').append(snap.globalMaxInFlightOriginBytes())
                .append(", backends=").append(subServers.allBackends().size())
                .append(", originConsumedBytes=").append(subServers.globalOriginLimiter().totalConsumedBytes());
        for (var st : subServers.allBackends().values()) {
            var sess = st.activeSession;
            sb.append("\n - ").append(st.serverId)
                    .append(" connected=").append(st.isConnected())
                    .append(" worldHash12=").append(st.identity.worldHash12())
                    .append(" incarnation=").append(st.identity.incarnation())
                    .append(" inFlightPulls=").append(sess == null ? 0 : sess.inFlightPullCount())
                    .append(" inFlightBytes=").append(st.inFlightBytes.get())
                    .append(" originReqs=").append(st.originRequestsSent.get())
                    .append(" originBytes=").append(st.originBytesServed.get())
                    .append(" notFound=").append(st.notFoundResponses.get());
        }
        return sb.toString();
    }

    String reloadConfigFromDisk() throws Exception {
        if (dataDir == null) {
            throw new IllegalStateException("Data directory is not configured");
        }
        BridgeConfig reloaded = BridgeConfig.loadOrCreate(dataDir.resolve("config.yml"));
        reloaded.validateOrThrow();
        BridgeConfig.RuntimeSnapshot nextSnap = reloaded.toRuntimeSnapshot();
        synchronized (subServers) {
            this.config = reloaded;
            subServers.applyRuntimeSnapshot(nextSnap);
        }
        return "Reloaded vss-mctg v22 Bridge config: cdn=" + nextSnap.cdnPublicBaseUrl()
                + ", globalOriginKbps=" + nextSnap.globalOriginUploadKbps()
                + ", maxConcurrentPullsPerServer=" + nextSnap.maxConcurrentOriginPullsPerServer();
    }

    SubServerRegistry subServersForTest() {
        return subServers;
    }

    BridgeConfig configForTest() {
        return config;
    }

    BridgeOriginServer originServerForTest() {
        return originServer;
    }

    private final class BridgeAdminCommand implements SimpleCommand {
        @Override
        public boolean hasPermission(Invocation invocation) {
            return invocation.source().hasPermission("vssmctg.bridge.admin");
        }

        @Override
        public void execute(Invocation invocation) {
            String[] args = invocation.arguments();
            if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
                invocation.source().sendMessage(Component.text(formatStatusOutput()));
                return;
            }
            if ("reload".equalsIgnoreCase(args[0])) {
                try {
                    invocation.source().sendMessage(Component.text(reloadConfigFromDisk()));
                } catch (Exception e) {
                    invocation.source().sendMessage(Component.text(
                            "Failed to reload vss-mctg Bridge config: " + e.getMessage()));
                }
                return;
            }
            if ("limits".equalsIgnoreCase(args[0]) && args.length >= 2) {
                try {
                    BridgeConfig.RuntimeSnapshot cur = subServers.runtimeSnapshot();
                    long globalKbps = Long.parseLong(args[1]);
                    int maxPulls = args.length >= 3
                            ? Integer.parseInt(args[2])
                            : cur.maxConcurrentOriginPullsPerServer();
                    if (globalKbps < 0L || maxPulls < 1 || maxPulls > 4096) {
                        throw new NumberFormatException("Out of range");
                    }
                    synchronized (subServers) {
                        BridgeConfig liveCfg = config;
                        liveCfg.globalOriginUploadKbps = globalKbps;
                        liveCfg.maxConcurrentOriginPullsPerServer = maxPulls;
                        subServers.applyRuntimeSnapshot(liveCfg.toRuntimeSnapshot());
                    }
                    invocation.source().sendMessage(Component.text(
                            "Updated v22 Bridge limits: globalOriginKbps=" + globalKbps
                                    + ", maxConcurrentPullsPerServer=" + maxPulls));
                } catch (NumberFormatException e) {
                    invocation.source().sendMessage(Component.text(
                            "Usage: /mctgbridge limits <globalOriginKbps> [maxConcurrentPullsPerServer]"));
                }
                return;
            }
            invocation.source().sendMessage(Component.text(
                    "Usage: /mctgbridge <status|reload|limits <globalOriginKbps> [maxConcurrentPullsPerServer]>"));
        }
    }
}
