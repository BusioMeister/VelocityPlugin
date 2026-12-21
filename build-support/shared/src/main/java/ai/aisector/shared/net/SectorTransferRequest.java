package ai.aisector.shared.net;

import java.util.Objects;
import java.util.UUID;

/** Identifies a staged transfer. Player data never travels in this request. */
public record SectorTransferRequest(UUID player, String destination, String exit, UUID operation) {
    public static final String RESPAWN = "respawn";
    public static final String RETURN_TO_SPAWN = "return-spawn";
    public static final String WARMUP = "warmup";
    public static final String ADMIN_TP = "admin-tp";
    public static final String ADMIN_SUMMON = "admin-summon";
    public static final String ADMIN_SEND = "admin-send";
    public SectorTransferRequest {
        Objects.requireNonNull(player);
        Objects.requireNonNull(operation);
        if (destination == null || !destination.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Invalid destination");
        if (!"-".equals(exit) && !isSpawnExit(exit) && !RESPAWN.equals(exit)
                && !RETURN_TO_SPAWN.equals(exit) && !WARMUP.equals(exit) && !isAdminKind(exit))
            throw new IllegalArgumentException("Invalid transfer route");
    }

    public static boolean isSpawnExit(String exit) {
        return "spawn-button".equals(exit) || "spawn-warmup".equals(exit);
    }

    public static boolean isGameSeam(String source, String destination, String exit) {
        return "-".equals(exit) && (("GameWest".equals(source) && "GameEast".equals(destination))
                || ("GameEast".equals(source) && "GameWest".equals(destination)));
    }

    public static boolean isRespawnRoute(String source, String destination, String route) {
        return RESPAWN.equals(route) && isGameSector(source) && !source.equals(destination)
                && ("Spawn".equals(destination) || isGameSector(destination));
    }

    public static boolean isSpawnButton(String source, String destination, String route) {
        return "spawn-button".equals(route) && "Spawn".equals(source) && isGameSector(destination);
    }

    public static boolean isReturnToSpawn(String source, String destination, String route) {
        return RETURN_TO_SPAWN.equals(route) && isGameSector(source) && "Spawn".equals(destination);
    }

    public static boolean isDurableWarmup(String source, String destination, String route) {
        return ("spawn-warmup".equals(route) && "Spawn".equals(source) && isGameSector(destination))
                || (WARMUP.equals(route) && isGameSector(source) && !source.equals(destination)
                && (isGameSector(destination) || "Spawn".equals(destination)));
    }

    public static boolean resolvesGameLanding(String source, String destination, String route) {
        return isSpawnButton(source, destination, route) || (isGameSector(destination) && isDurableWarmup(source, destination, route))
                || (isGameSector(destination) && isRespawnRoute(source, destination, route))
                || (isAdminRoute(source, destination, route) && isGameSector(destination) && !ADMIN_SEND.equals(route));
    }

    public static boolean isAdminKind(String route) {
        return ADMIN_TP.equals(route) || ADMIN_SUMMON.equals(route) || ADMIN_SEND.equals(route);
    }

    public static boolean isAdminRoute(String source, String destination, String route) {
        return isAdminKind(route) && source != null && !source.equals(destination)
                && (isGameSector(destination) || "Spawn".equals(destination))
                && (isGameSector(source) || ("Spawn".equals(source) && !ADMIN_SEND.equals(route)));
    }

    public static boolean isGameSector(String sector) {
        return "GameWest".equals(sector) || "GameEast".equals(sector);
    }

    public static boolean isDurableRoute(String source, String destination, String route) {
        return isGameSeam(source, destination, route) || isRespawnRoute(source, destination, route)
                || resolvesGameLanding(source, destination, route) || isDurableWarmup(source, destination, route)
                || isReturnToSpawn(source, destination, route)
                || isAdminRoute(source, destination, route);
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
