package ai.aisector.shared.net;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.MessageToByteEncoder;
import io.netty.handler.codec.MessageToMessageDecoder;

import java.util.List;
import java.util.HashSet;
import java.util.HashMap;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Version 1 of the internal sector stream. Install after the authenticated transport. */
public final class SectorWire {
    private static final int VERSION = 1;
    private static final int TELEMETRY = 1;
    private static final int PRESENCE = 2;
    private static final int QUERY = 3;
    private static final int REPLY = 4;
    private static final int NOTICE = 5;
    private static final int VANISH = 6;
    private static final int HEADER_BYTES = 2; // version, type
    private static final int TELEMETRY_BYTES = HEADER_BYTES + Double.BYTES + Long.BYTES;

    private SectorWire() {}

    public static void install(ChannelPipeline pipeline) {
        install(pipeline, false);
    }

    static void installClient(ChannelPipeline pipeline) {
        install(pipeline, true);
    }

    private static void install(ChannelPipeline pipeline, boolean client) {
        int maxNames = client ? PlayerPresence.MAX_GLOBAL : PlayerPresence.MAX_SECTOR;
        int maxVanish = client ? VanishPresence.MAX_GLOBAL : VanishPresence.MAX_SECTOR;
        int maxFrame = Integer.BYTES + HEADER_BYTES + Integer.BYTES + Math.max(maxNames * 17, maxVanish * 33);
        pipeline.addLast("sector-length",
                new LengthFieldBasedFrameDecoder(maxFrame, 0, Integer.BYTES, 0, Integer.BYTES));
        pipeline.addLast("sector-decoder", new Decoder(client, maxNames, maxVanish));
        pipeline.addLast("sector-encoder", new Encoder(client));
    }

    private static final class Decoder extends MessageToMessageDecoder<ByteBuf> {
        private final boolean client;
        private final int maxNames;
        private final int maxVanish;
        Decoder(boolean client, int maxNames, int maxVanish) {
            this.client = client;
            this.maxNames = maxNames;
            this.maxVanish = maxVanish;
        }

        @Override
        protected void decode(ChannelHandlerContext context, ByteBuf frame, List<Object> out) {
            if (frame.readableBytes() < HEADER_BYTES || frame.readUnsignedByte() != VERSION) {
                throw new CorruptedFrameException("Unsupported sector protocol version or missing header");
            }
            int type = frame.readUnsignedByte();
            try {
                if (type == TELEMETRY && !client && (frame.readableBytes() == TELEMETRY_BYTES - HEADER_BYTES
                        || frame.readableBytes() == TELEMETRY_BYTES - HEADER_BYTES + 1)) {
                    double tps = frame.readDouble();
                    long ram = frame.readLong();
                    int flags = frame.isReadable() ? frame.readUnsignedByte() : 0;
                    if (flags > SectorTelemetry.ALL_ROUTES) throw new CorruptedFrameException("Unknown telemetry capability");
                    out.add(new SectorTelemetry(tps, ram, flags));
                }
                else if (type == PRESENCE) out.add(readPresence(frame));
                else if (type == VANISH) out.add(readVanish(frame));
                else if (type == QUERY && !client && frame.readableBytes() >= 17
                        && frame.readableBytes() <= 17 + SectorQuery.Kind.MAX_ARGUMENT_BYTES) {
                    UUID id = readId(frame);
                    var kind = SectorQuery.Kind.byId(frame.readUnsignedByte());
                    out.add(new SectorQuery(id, kind, frame.readCharSequence(frame.readableBytes(), StandardCharsets.UTF_8).toString()));
                } else if (type == REPLY && client && frame.readableBytes() >= 17
                        && frame.readableBytes() <= 17 + SectorQuery.Reply.MAX_BYTES) {
                    UUID id = readId(frame);
                    int status = frame.readUnsignedByte();
                    if (status > 1) throw new CorruptedFrameException("Unknown sector reply status");
                    out.add(new SectorQuery.Reply(id, status == 1,
                            frame.readCharSequence(frame.readableBytes(), StandardCharsets.UTF_8).toString()));
                } else if (type == NOTICE && client && frame.readableBytes() >= 1
                        && frame.readableBytes() <= 1 + SectorQuery.Kind.MAX_ARGUMENT_BYTES) {
                    var kind = SectorQuery.Kind.byId(frame.readUnsignedByte());
                    out.add(new SectorNotice(kind, frame.readCharSequence(frame.readableBytes(), StandardCharsets.UTF_8).toString()));
                } else throw new CorruptedFrameException("Unexpected sector message type or size");
            } catch (IllegalArgumentException invalid) {
                throw new CorruptedFrameException(invalid.getMessage(), invalid);
            }
        }

        private static UUID readId(ByteBuf frame) { return new UUID(frame.readLong(), frame.readLong()); }

        private PlayerPresence readPresence(ByteBuf frame) {
            if (frame.readableBytes() < Integer.BYTES) throw new CorruptedFrameException("Missing player count");
            int count = frame.readInt();
            if (count < 0 || count > maxNames || count * 2 > frame.readableBytes()) {
                throw new CorruptedFrameException("Invalid player count");
            }
            var names = new HashSet<String>();
            for (int i = 0; i < count; i++) {
                if (!frame.isReadable()) throw new CorruptedFrameException("Truncated presence snapshot");
                int length = frame.readUnsignedByte();
                if (length < 1 || length > 16 || length > frame.readableBytes()
                        || !names.add(frame.readCharSequence(length, StandardCharsets.US_ASCII).toString())) {
                    throw new CorruptedFrameException("Invalid or duplicate player in presence snapshot");
                }
            }
            if (frame.isReadable()) throw new CorruptedFrameException("Unexpected data after presence snapshot");
            return new PlayerPresence(names);
        }

        private VanishPresence readVanish(ByteBuf frame) {
            if (frame.readableBytes() < Integer.BYTES) throw new CorruptedFrameException("Missing vanish count");
            int count = frame.readInt();
            if (count < 0 || count > maxVanish || count * 18 > frame.readableBytes())
                throw new CorruptedFrameException("Invalid vanish count");
            var players = new HashMap<UUID, String>();
            for (int i = 0; i < count; i++) {
                if (frame.readableBytes() < 18) throw new CorruptedFrameException("Truncated vanish entry");
                UUID uuid = readId(frame);
                int length = frame.readUnsignedByte();
                if (length < 1 || length > 16 || length > frame.readableBytes()
                        || players.putIfAbsent(uuid, frame.readCharSequence(length, StandardCharsets.US_ASCII).toString()) != null)
                    throw new CorruptedFrameException("Invalid or duplicate vanish entry");
            }
            if (frame.isReadable()) throw new CorruptedFrameException("Unexpected data after vanish snapshot");
            return new VanishPresence(players);
        }
    }

    private static final class Encoder extends MessageToByteEncoder<Object> {
        private final int maxNames;
        private final int maxVanish;
        Encoder(boolean client) {
            maxNames = client ? PlayerPresence.MAX_SECTOR : PlayerPresence.MAX_GLOBAL;
            maxVanish = client ? VanishPresence.MAX_SECTOR : VanishPresence.MAX_GLOBAL;
        }

        @Override public boolean acceptOutboundMessage(Object message) {
            return message instanceof SectorTelemetry || message instanceof PlayerPresence
                    || message instanceof SectorQuery || message instanceof SectorQuery.Reply || message instanceof SectorNotice
                    || message instanceof VanishPresence;
        }

        @Override
        protected void encode(ChannelHandlerContext context, Object message, ByteBuf out) {
            if (message instanceof SectorTelemetry telemetry) {
                 out.writeInt(TELEMETRY_BYTES + (telemetry.transferVersion() > 0 ? 1 : 0));
                out.writeByte(VERSION);
                out.writeByte(TELEMETRY);
                out.writeDouble(telemetry.tps());
                out.writeLong(telemetry.heapUsedMiB());
                 if (telemetry.transferVersion() > 0) out.writeByte(telemetry.transferVersion());
            } else if (message instanceof PlayerPresence presence) {
                if (presence.names().size() > maxNames) throw new IllegalArgumentException("Presence exceeds role limit");
                int lengthIndex = out.writerIndex();
                out.writeInt(0);
                out.writeByte(VERSION);
                out.writeByte(PRESENCE);
                out.writeInt(presence.names().size());
                for (String name : presence.names()) {
                    out.writeByte(name.length());
                    out.writeCharSequence(name, StandardCharsets.US_ASCII);
                }
                out.setInt(lengthIndex, out.writerIndex() - lengthIndex - Integer.BYTES);
            } else if (message instanceof VanishPresence vanish) {
                if (vanish.players().size() > maxVanish) throw new IllegalArgumentException("Vanish exceeds role limit");
                int lengthIndex = out.writerIndex();
                out.writeInt(0);
                out.writeByte(VERSION);
                out.writeByte(VANISH);
                out.writeInt(vanish.players().size());
                vanish.players().forEach((uuid, name) -> {
                    out.writeLong(uuid.getMostSignificantBits());
                    out.writeLong(uuid.getLeastSignificantBits());
                    out.writeByte(name.length());
                    out.writeCharSequence(name, StandardCharsets.US_ASCII);
                });
                out.setInt(lengthIndex, out.writerIndex() - lengthIndex - Integer.BYTES);
            } else if (message instanceof SectorQuery query) {
                writeQueryHeader(out, QUERY, query.id(), query.kind().id(),
                        query.argument().getBytes(StandardCharsets.UTF_8));
            } else if (message instanceof SectorQuery.Reply reply) {
                writeQueryHeader(out, REPLY, reply.id(), reply.success() ? 1 : 0,
                        reply.value().getBytes(StandardCharsets.UTF_8));
            } else if (message instanceof SectorNotice notice) {
                byte[] text = notice.payload().getBytes(StandardCharsets.UTF_8);
                out.writeInt(HEADER_BYTES + 1 + text.length);
                out.writeByte(VERSION);
                out.writeByte(NOTICE);
                out.writeByte(notice.kind().id());
                out.writeBytes(text);
            }
        }

        private static void writeQueryHeader(ByteBuf out, int type, UUID id, int flag, byte[] text) {
            out.writeInt(HEADER_BYTES + 17 + text.length);
            out.writeByte(VERSION);
            out.writeByte(type);
            out.writeLong(id.getMostSignificantBits());
            out.writeLong(id.getLeastSignificantBits());
            out.writeByte(flag);
            out.writeBytes(text);
        }
    }
}
