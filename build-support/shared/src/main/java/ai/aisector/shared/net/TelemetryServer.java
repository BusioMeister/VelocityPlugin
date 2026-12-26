package ai.aisector.shared.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.AttributeKey;

import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

public final class TelemetryServer implements AutoCloseable {
    public static final long SAMPLE_TTL_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final long VANISH_TTL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final AttributeKey<VanishSample> VANISH = AttributeKey.valueOf("sectorVanish");
    private record TransferCapability(int version, long receivedAt) {}
    private static final AttributeKey<TransferCapability> DURABLE_SEAMS = AttributeKey.valueOf("sectorDurableSeams");
    private record VanishSample(VanishPresence roster, long received) {}
    private final MultiThreadIoEventLoopGroup io = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final Channel listener;
    private final Map<String, Channel> active = new HashMap<>(); // single event loop
    private final AtomicBoolean broadcastPending = new AtomicBoolean();
    private final AtomicBoolean vanishPending = new AtomicBoolean();

    public TelemetryServer(InetSocketAddress bind, SslContext tls, Map<X509Certificate, String> sectors,
                           BiConsumer<String, SectorTelemetry> measurement, BiConsumer<String, PlayerPresence> presence,
                           BiFunction<String, SectorQuery, CompletableFuture<String>> reads) {
        Map<X509Certificate, String> identities = Map.copyOf(sectors);
        Channel bound = null;
        try {
            var binding = new ServerBootstrap().group(io).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<>() {
                        @Override protected void initChannel(Channel channel) {
                            var ssl = tls.newHandler(channel.alloc());
                            ssl.engine().setNeedClientAuth(true);
                            ssl.setHandshakeTimeoutMillis(8_000);
                            channel.pipeline().addLast("sector-tls", ssl);
                            channel.pipeline().addLast("sector-idle", new ReadTimeoutHandler(20));
                            SectorWire.install(channel.pipeline());
                            channel.pipeline().addLast(new SimpleChannelInboundHandler<Object>() {
                                private String sector;
                                private int pendingQueries;

                                @Override public void userEventTriggered(ChannelHandlerContext context, Object event) throws Exception {
                                    if (!(event instanceof SslHandshakeCompletionEvent handshake)) {
                                        context.fireUserEventTriggered(event);
                                        return;
                                    }
                                    if (!handshake.isSuccess()) {
                                        context.close();
                                        return;
                                    }
                                    sector = identities.get(ssl.engine().getSession().getPeerCertificates()[0]);
                                    if (sector == null) {
                                        context.close();
                                        return;
                                    }
                                    Channel previous = active.put(sector, channel);
                                    if (previous != null) previous.close();
                                }

                                @Override protected void channelRead0(ChannelHandlerContext context, Object message) {
                                    if (sector == null || active.get(sector) != channel) {
                                        context.close();
                                        return;
                                    }
                                    if (message instanceof SectorTelemetry sample) {
                                        channel.attr(DURABLE_SEAMS).set(new TransferCapability(sample.transferVersion(), System.nanoTime()));
                                        measurement.accept(sector, sample);
                                    }
                                    if (message instanceof PlayerPresence snapshot) presence.accept(sector, snapshot);
                                    if (message instanceof VanishPresence snapshot)
                                        channel.attr(VANISH).set(new VanishSample(snapshot, System.nanoTime()));
                                    if (message instanceof SectorQuery query) {
                                        if (!channel.isWritable()) { context.close(); return; }
                                        if (pendingQueries >= 64) {
                                            context.writeAndFlush(new SectorQuery.Reply(query.id(), false, ""));
                                            return;
                                        }
                                        CompletableFuture<String> result;
                                        try {
                                            result = reads.apply(sector, query);
                                        } catch (RuntimeException error) {
                                            context.writeAndFlush(new SectorQuery.Reply(query.id(), false, ""));
                                            return;
                                        }
                                        pendingQueries++;
                                        result.copy().orTimeout(3, TimeUnit.SECONDS).whenComplete((value, error) ->
                                                context.executor().execute(() -> {
                                                    pendingQueries--;
                                                    if (active.get(sector) != channel || !channel.isWritable()) return;
                                                    SectorQuery.Reply reply;
                                                    try {
                                                        reply = error == null
                                                                ? new SectorQuery.Reply(query.id(), true, value)
                                                                : new SectorQuery.Reply(query.id(), false, "");
                                                    } catch (RuntimeException invalid) {
                                                        reply = new SectorQuery.Reply(query.id(), false, "");
                                                    }
                                                    context.writeAndFlush(reply);
                                                }));
                                    }
                                }

                                @Override public void channelInactive(ChannelHandlerContext context) {
                                    if (sector != null) active.remove(sector, channel);
                                    context.fireChannelInactive();
                                }

                                @Override public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
                                    context.close();
                                }
                            });
                        }
                    }).bind(bind);
            bound = binding.channel();
            if (!binding.awaitUninterruptibly(5_000) || !binding.isSuccess()) {
                throw new IllegalStateException("Could not bind sector telemetry", binding.cause());
            }
            listener = bound;
        } catch (RuntimeException error) {
            if (bound != null) bound.close();
            io.shutdownGracefully(0, 3, TimeUnit.SECONDS);
            throw error;
        }
    }

    public InetSocketAddress address() { return (InetSocketAddress) listener.localAddress(); }

    public CompletableFuture<Boolean> durableSeamsAvailable(String source, String destination, int minimumVersion) {
        var result = new CompletableFuture<Boolean>();
        try {
            listener.eventLoop().execute(() -> result.complete(
                    transfersAvailable(source, minimumVersion) && transfersAvailable(destination, minimumVersion)));
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            result.complete(false);
        }
        return result;
    }

    private boolean transfersAvailable(String sector, int minimumVersion) {
        Channel channel = active.get(sector);
        if (channel == null || !channel.isActive()) return false;
        var sample = channel.attr(DURABLE_SEAMS).get();
        return sample != null && sample.version() >= minimumVersion && System.nanoTime() - sample.receivedAt() < SAMPLE_TTL_NANOS;
    }

    public void broadcast(PlayerPresence snapshot) {
        broadcast(broadcastPending, () -> snapshot);
    }

    /** Resolve UUIDs against current assignments on the proxy; a backend cannot speak for another sector. */
    public void broadcastVanish(BiFunction<String, UUID, String> currentName) {
        broadcast(vanishPending, () -> {
            long now = System.nanoTime();
            var vanished = new HashMap<UUID, String>();
            active.forEach((sector, channel) -> {
                var sample = channel.attr(VANISH).get();
                if (sample == null || !channel.isActive() || now - sample.received >= VANISH_TTL_NANOS) return;
                for (UUID player : sample.roster.players().keySet()) {
                    if (vanished.size() >= VanishPresence.MAX_GLOBAL) return;
                    String name = currentName.apply(sector, player);
                    if (name != null) vanished.put(player, name);
                }
            });
            return new VanishPresence(vanished);
        });
    }

    private void broadcast(AtomicBoolean pending, java.util.function.Supplier<Object> message) {
        if (!listener.isActive() || !pending.compareAndSet(false, true)) return;
        try {
            listener.eventLoop().execute(() -> {
                try {
                    Object snapshot = message.get();
                    for (Channel channel : java.util.List.copyOf(active.values())) {
                        if (channel.isWritable()) channel.writeAndFlush(snapshot);
                    }
                } finally {
                    pending.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            pending.set(false);
        }
    }

    /** Called by a query handler on the server event loop. Reports enqueued writes, not execution ACKs. */
    public int relay(SectorNotice notice) {
        if (!listener.eventLoop().inEventLoop()) throw new IllegalStateException("Relay must run on the Netty event loop");
        return writeNotice(notice, active.keySet());
    }

    private int writeNotice(SectorNotice notice, java.util.Set<String> recipients) {
        int accepted = 0;
        for (String sector : java.util.Set.copyOf(recipients)) {
            Channel channel = active.get(sector);
            if (channel == null || !channel.isActive() || !channel.isWritable()) continue;
            var write = channel.writeAndFlush(notice);
            if (!write.isDone() || write.isSuccess()) accepted++;
        }
        return accepted;
    }

    public java.util.concurrent.CompletableFuture<Integer> send(SectorNotice notice, java.util.Set<String> recipients) {
        var result = new java.util.concurrent.CompletableFuture<Integer>();
        try {
            listener.eventLoop().execute(() -> {
                try {
                    if (!listener.isActive()) throw new IllegalStateException("Sector listener is closed");
                    result.complete(writeNotice(notice, recipients));
                } catch (RuntimeException error) {
                    result.completeExceptionally(error);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            result.completeExceptionally(closing);
        }
        return result;
    }

    @Override public void close() {
        listener.close();
        io.shutdownGracefully(0, 3, TimeUnit.SECONDS).awaitUninterruptibly(4_000);
    }
}
