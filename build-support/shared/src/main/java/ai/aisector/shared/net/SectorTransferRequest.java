package ai.aisector.shared.net;

import java.util.Objects;
import java.util.UUID;

/** Identifies a staged transfer. Player data never travels in this request. */
public record SectorTransferRequest(UUID player, String destination, String exit, UUID operation) {
    public SectorTransferRequest {
        Objects.requireNonNull(player);
        Objects.requireNonNull(operation);
        if (destination == null || !destination.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Invalid destination");
        if (!"-".equals(exit) && !isSpawnExit(exit)) throw new IllegalArgumentException("Invalid exit route");
    }

    public static boolean isSpawnExit(String exit) {
        return "spawn-button".equals(exit) || "spawn-warmup".equals(exit);
    }

    public static boolean isGameSeam(String source, String destination, String exit) {
        return "-".equals(exit) && (("GameWest".equals(source) && "GameEast".equals(destination))
                || ("GameEast".equals(source) && "GameWest".equals(destination)));
    }

    public static SectorTransferRequest parse(String wire) {
        if (wire.length() > 152) throw new IllegalArgumentException("Oversized transfer request");
        String[] parts = wire.split(":", -1);
        if (parts.length != 4) throw new IllegalArgumentException("Invalid transfer request");
        var request = new SectorTransferRequest(UUID.fromString(parts[0]), parts[1], parts[2], UUID.fromString(parts[3]));
        if (!request.encode().equals(wire)) throw new IllegalArgumentException("Non-canonical transfer request");
        return request;
    }

    public String encode() { return player + ":" + destination + ":" + exit + ":" + operation; }
}
