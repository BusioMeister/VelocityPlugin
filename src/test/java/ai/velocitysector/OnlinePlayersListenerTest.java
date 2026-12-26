package ai.velocitysector;

import org.junit.jupiter.api.Test;
import ai.aisector.shared.net.PlayerPresence;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OnlinePlayersListenerTest {
    @Test
    void keepsValidSnapshotUntilItsLeaseExpires() {
        AtomicLong clock = new AtomicLong(1_000L);
        OnlinePlayersListener listener = new OnlinePlayersListener(100L, clock::get);
        listener.acceptNetty("Sector1", new PlayerPresence(Set.of("Alice")));

        assertEquals(Set.of("Alice"), listener.getOnlinePlayersInSector("Sector1"));
        assertEquals("Sector1", listener.getPlayerSector("alice"));
        assertEquals(Set.of("Alice"), listener.getAllOnlinePlayers());

        clock.set(1_099L);
        assertEquals("Sector1", listener.getPlayerSector("Alice"));

        clock.set(1_100L);
        assertEquals(Set.of(), listener.getAllOnlinePlayers());
        assertNull(listener.getPlayerSector("Alice"));
    }

    @Test
    void newSnapshotReplacesDepartedPlayers() {
        AtomicLong clock = new AtomicLong(10L);
        OnlinePlayersListener listener = new OnlinePlayersListener(100L, clock::get);
        listener.acceptNetty("Sector2", new PlayerPresence(Set.of("Bob")));
        clock.set(20L);

        listener.acceptNetty("Sector2", new PlayerPresence(Set.of("Alice")));

        assertEquals(Set.of("Alice"), listener.getOnlinePlayersInSector("Sector2"));
    }

    @Test
    void rejectsOversizedOrInvalidSnapshotWithoutReplacingLastGoodData() {
        OnlinePlayersListener listener = new OnlinePlayersListener(100L, () -> 20L);
        listener.acceptNetty("Sector3", new PlayerPresence(Set.of("Alice")));

        assertThrows(IllegalArgumentException.class,
                () -> listener.acceptNetty("Sector3", new PlayerPresence(Set.of("a-name-longer-than-16"))));

        assertEquals(Set.of("Alice"), listener.getOnlinePlayersInSector("Sector3"));
    }

    @Test
    void ambiguousNameAcrossSectorsDoesNotProduceArbitraryRoute() {
        OnlinePlayersListener listener = new OnlinePlayersListener(100L, () -> 20L);
        listener.acceptNetty("Sector1", new PlayerPresence(Set.of("Alice")));
        listener.acceptNetty("Sector2", new PlayerPresence(Set.of("alice")));

        assertNull(listener.getPlayerSector("Alice"));
    }

    @Test
    void rejectsNamesOutsideMinecraftUsernameAlphabet() {
        OnlinePlayersListener listener = new OnlinePlayersListener(100L, () -> 20L);
        assertThrows(IllegalArgumentException.class,
                () -> listener.acceptNetty("Sector1", new PlayerPresence(Set.of("Alice!"))));

        assertEquals(Set.of(), listener.getOnlinePlayersInSector("Sector1"));
    }
}
