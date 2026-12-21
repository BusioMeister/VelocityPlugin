package ai.aisector.shared.net;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.TooLongFrameException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SectorWireTest {
    private final EmbeddedChannel channel = new EmbeddedChannel();

    SectorWireTest() {
        SectorWire.install(channel.pipeline());
    }

    @AfterEach
    void releaseBuffers() {
        channel.finishAndReleaseAll();
    }

    @Test
    void decodesFragmentedTcpReadsAndMultipleFramesInOneRead() {
        var first = new SectorTelemetry(19.95, 512);
        var second = new SectorTelemetry(20, 612);
        assertTrue(channel.writeOutbound(first, second));
        ByteBuf encoded = channel.readOutbound();
        ByteBuf next = channel.readOutbound();
        try {
            assertFalse(channel.writeInbound(encoded.readRetainedSlice(2)));
            assertFalse(channel.writeInbound(encoded.readRetainedSlice(6)));
            assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(encoded.retain(), next.retain())));
            assertEquals(first, channel.readInbound());
            assertEquals(second, channel.readInbound());
            assertNull(channel.readInbound());
        } finally {
            encoded.release();
            next.release();
        }
    }

    @Test
    void rejectsOversizeFromTheLengthFieldWithoutWaitingForPayload() {
        assertThrows(TooLongFrameException.class, () -> channel.writeInbound(Unpooled.buffer(4).writeInt(64 * 1024)));
        assertNull(channel.readInbound());
    }

    @Test
    void rejectsAnUnknownVersion() {
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(frame(2, 1, 20, 32)));
    }

    @Test
    void rejectsAnUnknownMessageType() {
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(frame(1, 99, 20, 32)));
    }

    @Test
    void rejectsInvalidTelemetryFromTheWire() {
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(frame(1, 1, Double.NaN, 32)));
        assertThrows(IllegalArgumentException.class, () -> new SectorTelemetry(20, -1));
    }

    @Test
    void rejectsPresenceCountAboveSectorLimitEvenInAShortFrame() {
        ByteBuf frame = Unpooled.buffer(10).writeInt(6).writeByte(1).writeByte(2)
                .writeInt(PlayerPresence.MAX_SECTOR + 1);
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(frame));
    }

    @Test
    void rejectsTrailingBytesAfterPresenceSnapshot() {
        ByteBuf frame = Unpooled.buffer(11).writeInt(7).writeByte(1).writeByte(2).writeInt(0).writeByte(1);
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(frame));
    }

    @Test
    void exchangesTelemetryOverLoopbackTcp() throws Exception {
        var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var received = new CompletableFuture<SectorTelemetry>();
        Channel server = null;
        Channel client = null;
        try {
            var binding = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<>() {
                        @Override protected void initChannel(Channel channel) {
                            SectorWire.install(channel.pipeline());
                            channel.pipeline().addLast(new SimpleChannelInboundHandler<SectorTelemetry>() {
                                @Override protected void channelRead0(ChannelHandlerContext context, SectorTelemetry telemetry) {
                                    received.complete(telemetry);
                                }
                            });
                        }
                    })
                    .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            server = binding.channel();
            binding.get(5, TimeUnit.SECONDS);
            var connection = new Bootstrap().group(group).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<>() {
                        @Override protected void initChannel(Channel channel) {
                            SectorWire.install(channel.pipeline());
                        }
                    })
                    .connect(server.localAddress());
            client = connection.channel();
            connection.get(5, TimeUnit.SECONDS);
            var sample = new SectorTelemetry(19.75, 384);
            client.writeAndFlush(sample).get(5, TimeUnit.SECONDS);
            assertEquals(sample, received.get(5, TimeUnit.SECONDS));
        } finally {
            if (client != null) client.close();
            if (server != null) server.close();
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).get(6, TimeUnit.SECONDS);
        }
    }

    private static ByteBuf frame(int version, int type, double tps, long memory) {
        return Unpooled.buffer(22).writeInt(18).writeByte(version).writeByte(type).writeDouble(tps).writeLong(memory);
    }
}
