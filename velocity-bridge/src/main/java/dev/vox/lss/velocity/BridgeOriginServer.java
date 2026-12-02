package dev.vox.lss.velocity;

import dev.vox.lss.common.cdn.TunnelWireCodec;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateHandler;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dedicated plain-HTTP/1.1 + WebSocket Netty origin listener for the stateless v22 Velocity Bridge.
 *
 * <p>Runs entirely on Bridge's own off-gameplay Netty worker threads (zero shared-MC-port
 * multiplexing, zero TLS wrapper, zero proactive CDN warmer).
 */
public final class BridgeOriginServer implements AutoCloseable {
    private static final int MAX_HTTP_CONTENT_BYTES = 16 * 1024;
    static final int PRE_AUTH_WS_MAX_BYTES = TunnelWireCodec.PRE_AUTH_MAX_FRAME_BYTES;
    static final long DEFAULT_PRE_AUTH_HANDSHAKE_TIMEOUT_MS = 15_000L;
    static final long DEFAULT_POST_AUTH_READ_IDLE_MS = 60_000L;
    public static final int DEFAULT_WRITE_LOW_WATER_MARK_BYTES = 512 * 1024;
    public static final int DEFAULT_WRITE_HIGH_WATER_MARK_BYTES = 2 * 1024 * 1024;

    private final BridgeConfig config;
    private final SubServerRegistry subServers;
    private final EventLoopGroup bossGroup;
    private final EventLoopGroup ioGroup;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    volatile long preAuthHandshakeTimeoutMillis = DEFAULT_PRE_AUTH_HANDSHAKE_TIMEOUT_MS;
    volatile long postAuthReadIdleMillis = DEFAULT_POST_AUTH_READ_IDLE_MS;
    volatile int writeLowWaterMarkBytes = DEFAULT_WRITE_LOW_WATER_MARK_BYTES;
    volatile int writeHighWaterMarkBytes = DEFAULT_WRITE_HIGH_WATER_MARK_BYTES;

    private volatile Channel dedicatedServerChannel;

    public BridgeOriginServer(BridgeConfig config, SubServerRegistry subServers) {
        config.validateOrThrow();
        this.config = config;
        this.subServers = subServers;
        this.bossGroup = new NioEventLoopGroup(1, r -> {
            Thread t = new Thread(r, "vss-mctg-origin-boss");
            t.setDaemon(true);
            return t;
        });
        this.ioGroup = new NioEventLoopGroup(Math.max(4, config.originWorkerThreads), r -> {
            Thread t = new Thread(r, "vss-mctg-origin-io");
            t.setDaemon(true);
            return t;
        });
    }

    public InetSocketAddress startDedicatedListener() throws InterruptedException {
        int lowMark = Math.max(4096, writeLowWaterMarkBytes);
        int highMark = Math.max(lowMark, writeHighWaterMarkBytes);
        ServerBootstrap b = new ServerBootstrap()
                .group(bossGroup, ioGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(lowMark, highMark))
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        installOriginPipeline(ch.pipeline());
                    }
                });
        ChannelFuture cf = b.bind(config.dedicatedOriginHost, config.dedicatedOriginPort).sync();
        this.dedicatedServerChannel = cf.channel();
        return (InetSocketAddress) cf.channel().localAddress();
    }

    public InetSocketAddress boundAddress() {
        Channel ch = dedicatedServerChannel;
        return ch == null ? null : (InetSocketAddress) ch.localAddress();
    }

    public void installOriginPipeline(ChannelPipeline p) {
        p.addLast("mctg-idle", new IdleStateHandler(15, 60, 120));
        p.addLast("mctg-http-codec", new HttpServerCodec(4096, 8192, 8192));
        p.addLast("mctg-http-agg", new HttpObjectAggregator(MAX_HTTP_CONTENT_BYTES));
        WebSocketServerProtocolConfig wsCfg = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath(BridgeOriginHttpHandler.TUNNEL_PATH)
                .maxFramePayloadLength(PRE_AUTH_WS_MAX_BYTES)
                .allowExtensions(false)
                .checkStartsWith(false)
                .build();
        p.addLast("mctg-ws-proto", new WebSocketServerProtocolHandler(wsCfg));
        p.addLast("mctg-ws-agg", new WebSocketFrameAggregator(PRE_AUTH_WS_MAX_BYTES));
        p.addLast("mctg-origin-handler", new BridgeOriginHttpHandler(
                config, subServers, preAuthHandshakeTimeoutMillis, postAuthReadIdleMillis));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Channel ch = dedicatedServerChannel;
        if (ch != null) {
            ch.close().syncUninterruptibly();
        }
        bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        ioGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
}
