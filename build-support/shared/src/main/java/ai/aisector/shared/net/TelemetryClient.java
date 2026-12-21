package ai.aisector.shared.net;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.ReferenceCountUtil;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

public final class TelemetryClient implements AutoCloseable {
    private final MultiThreadIoEventLoopGroup io = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final Bootstrap bootstrap;
    private final InetSocketAddress address;
    private final AtomicBoolean sending = new AtomicBoolean();
    private final AtomicBoolean sendingPresence = new AtomicBoolean();
    private final AtomicBoolean sendingVanish = new AtomicBoolean();
    private final Consumer<PlayerPresence> globalPresence;
    private final Consumer<VanishPresence> globalVanish;
    private volatile Channel authenticated;
    private volatile boolean closed;
    private int retrySeconds = 1; // event loop only
    private record Pending(Channel channel, CompletableFuture<String> result) {}
    private final ConcurrentHashMap<UUID, Pending> requests = new ConcurrentHashMap<>();
    private final Semaphore requestSlots = new Semaphore(64);

    public TelemetryClient(InetSocketAddress address, SslContext tls, Consumer<PlayerPresence> globalPresence) {
        this(address, tls, globalPresence, ignored -> {});
    }

    public TelemetryClient(InetSocketAddress address, SslContext tls, Consumer<PlayerPresence> globalPresence,
                           Consumer<SectorNotice> notices) {
        this(address, tls, globalPresence, notices, ignored -> {});
    }

    public TelemetryClient(InetSocketAddress address, SslContext tls, Consumer<PlayerPresence> globalPresence,
                           Consumer<SectorNotice> notices, Consumer<VanishPresence> globalVanish) {
        this.address = address;
        this.globalPresence = globalPresence;
        this.globalVanish = globalVanish;
        bootstrap = new Bootstrap().group(io).channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3_000)
                .handler(new ChannelInitializer<>() {
                    @Override protected void initChannel(Channel channel) {
                        var ssl = tls.newHandler(channel.alloc(), address.getHostString(), address.getPort());
                        var parameters = ssl.engine().getSSLParameters();
                        parameters.setEndpointIdentificationAlgorithm("HTTPS");
                        ssl.engine().setSSLParameters(parameters);
                        ssl.setHandshakeTimeoutMillis(8_000);
                        channel.pipeline().addLast("sector-tls", ssl);
                        channel.pipeline().addLast("sector-idle", new ReadTimeoutHandler(20));
                        SectorWire.installClient(channel.pipeline());
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override public void userEventTriggered(ChannelHandlerContext context, Object event) {
                                if (event instanceof SslHandshakeCompletionEvent handshake) {
                                    if (!handshake.isSuccess() || closed) {
                                        context.close();
                                    } else {
                                        retrySeconds = 1;
                                        authenticated = channel;
                                    }
                                } else context.fireUserEventTriggered(event);
                            }

                            @Override public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
                                context.close();
                            }

                            @Override public void channelRead(ChannelHandlerContext context, Object message) {
                                if (message instanceof PlayerPresence snapshot && authenticated == channel && !closed) {
                                    globalPresence.accept(snapshot);
                                } else if (message instanceof VanishPresence snapshot && authenticated == channel && !closed) {
                                    globalVanish.accept(snapshot);
                                } else if (message instanceof SectorQuery.Reply reply && authenticated == channel && !closed) {
                                    Pending pending = requests.get(reply.id());
                                    if (pending == null || pending.channel != channel) return;
                                    if (reply.success()) pending.result.complete(reply.value());
                                    else pending.result.completeExceptionally(new IllegalStateException("Sector query refused"));
                                } else if (message instanceof SectorNotice notice && authenticated == channel && !closed) {
                                    notices.accept(notice);
                                } else {
                                    ReferenceCountUtil.release(message);
                                    context.close();
                                }
                            }
                        });
                    }
                });
        connect();
    }

    private void connect() {
        if (closed) return;
        var connection = bootstrap.connect(address);
        Channel channel = connection.channel();
        channel.closeFuture().addListener(ignored -> {
            requests.forEach((id, pending) -> {
                if (pending.channel == channel) pending.result.completeExceptionally(new IllegalStateException("Sector link disconnected"));
            });
            if (authenticated == channel) {
                authenticated = null;
                if (!closed) {
                    globalPresence.accept(new PlayerPresence(Set.of()));
                    globalVanish.accept(new VanishPresence(Map.of()));
                }
            }
            if (closed || channel.eventLoop().isShuttingDown()) return;
            int delay = retrySeconds;
            retrySeconds = Math.min(20, retrySeconds * 2);
            channel.eventLoop().schedule(this::connect, delay, TimeUnit.SECONDS);
        });
    }

    /** Samples are disposable: do not accumulate data while the peer is unavailable or slow. */
    public void publish(SectorTelemetry sample) {
        send(sample, sending);
    }

    public void publish(PlayerPresence presence) {
        send(presence, sendingPresence);
    }

    public void publish(VanishPresence vanish) {
        send(vanish, sendingVanish);
    }

    public CompletableFuture<String> query(SectorQuery.Kind kind, String argument) {
        final SectorQuery query;
        try {
            query = new SectorQuery(UUID.randomUUID(), kind, argument);
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.failedFuture(invalid);
        }
        Channel channel = authenticated;
        if (closed || channel == null || !channel.isWritable() || !requestSlots.tryAcquire()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Sector link unavailable or busy"));
        }
        var pending = new Pending(channel, new CompletableFuture<>());
        requests.put(query.id(), pending);
        pending.result.orTimeout(3, TimeUnit.SECONDS).whenComplete((value, error) -> {
            requests.remove(query.id(), pending);
            requestSlots.release();
        });
        channel.writeAndFlush(query).addListener(result -> {
            if (!result.isSuccess()) pending.result.completeExceptionally(result.cause());
        });
        return pending.result;
    }

    private void send(Object message, AtomicBoolean pending) {
        Channel channel = authenticated;
        if (closed || channel == null || !channel.isWritable() || !pending.compareAndSet(false, true)) return;
        channel.writeAndFlush(message).addListener(result -> {
            pending.set(false);
            if (!result.isSuccess()) channel.close();
        });
    }

    @Override public void close() {
        closed = true;
        io.shutdownGracefully(0, 3, TimeUnit.SECONDS).awaitUninterruptibly(4_000);
    }
}
