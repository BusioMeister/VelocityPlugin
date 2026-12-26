package ai.velocitysector;

import ai.aisector.shared.net.PlayerPresence;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public class OnlinePlayersListener {
    private static final long DEFAULT_SNAPSHOT_TTL_NANOS = TimeUnit.SECONDS.toNanos(15);

    private record SectorSnapshot(Set<String> players, long receivedAtNanos) { }

    private final Map<String, SectorSnapshot> sectorOnlinePlayers = new ConcurrentHashMap<>();
    private final long snapshotTtlNanos;
    private final LongSupplier nanoTime;

    public OnlinePlayersListener() {
        this(DEFAULT_SNAPSHOT_TTL_NANOS, System::nanoTime);
    }

    OnlinePlayersListener(long snapshotTtlNanos, LongSupplier nanoTime) {
        if (snapshotTtlNanos <= 0) throw new IllegalArgumentException("Snapshot TTL must be positive");
        this.snapshotTtlNanos = snapshotTtlNanos;
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    void acceptNetty(String sector, PlayerPresence snapshot) {
        update(sector, snapshot.names());
    }

    private void update(String sector, Set<String> players) {
        sectorOnlinePlayers.put(sector, new SectorSnapshot(players, nanoTime.getAsLong()));
    }

    public Set<String> getAllOnlinePlayers() {
        Set<String> all = new HashSet<>();
        long now = nanoTime.getAsLong();
        for (Map.Entry<String, SectorSnapshot> entry : sectorOnlinePlayers.entrySet()) {
            SectorSnapshot snapshot = entry.getValue();
            if (isExpired(snapshot, now)) {
                sectorOnlinePlayers.remove(entry.getKey(), snapshot);
            } else {
                all.addAll(snapshot.players());
            }
        }
        return all;
    }
    // W pliku OnlinePlayersListener.java na Velocity
    public String getPlayerSector(String playerName) {
        if (playerName == null || !playerName.matches("[A-Za-z0-9_]{1,16}")) return null;
        long now = nanoTime.getAsLong();
        String foundSector = null;
        for (Map.Entry<String, SectorSnapshot> entry : sectorOnlinePlayers.entrySet()) {
            SectorSnapshot snapshot = entry.getValue();
            if (isExpired(snapshot, now)) {
                sectorOnlinePlayers.remove(entry.getKey(), snapshot);
            } else if (snapshot.players().stream().anyMatch(name -> name.equalsIgnoreCase(playerName))) {
                if (foundSector != null && !foundSector.equals(entry.getKey())) return null;
                foundSector = entry.getKey();
            }
        }
        return foundSector;
    }

    public Set<String> getOnlinePlayersInSector(String sector) {
        SectorSnapshot snapshot = sectorOnlinePlayers.get(sector);
        if (snapshot == null) return Collections.emptySet();
        if (isExpired(snapshot, nanoTime.getAsLong())) {
            sectorOnlinePlayers.remove(sector, snapshot);
            return Collections.emptySet();
        }
        return snapshot.players();
    }

    private boolean isExpired(SectorSnapshot snapshot, long now) {
        return now - snapshot.receivedAtNanos() >= snapshotTtlNanos;
    }
}
