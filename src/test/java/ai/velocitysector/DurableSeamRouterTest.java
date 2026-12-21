package ai.velocitysector;

import ai.aisector.shared.database.SectorTransfers;
import ai.aisector.shared.net.SectorTransferRequest;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DurableSeamRouterTest {
    @Test
    void reconnectUsesLastDurableOutcomeWithoutWaitingForTheProxyToSaveItsCache() {
        UUID player = UUID.randomUUID();
        var route = new SectorTransfers.Route(player, UUID.randomUUID(), UUID.randomUUID(), "GameEast", "GameWest", "-");
        for (var phase : SectorTransfers.Phase.values()) {
            var transfer = new SectorTransfers.Transfer(route, phase, null, null);
            boolean stayed = phase == SectorTransfers.Phase.PREPARED || phase == SectorTransfers.Phase.CANCELLED;
            assertEquals(stayed ? "GameEast" : "GameWest", DurableSeamRouter.reconnectSector(transfer, true));
            if (stayed || phase == SectorTransfers.Phase.COMPLETED)
                assertNull(DurableSeamRouter.reconnectSector(transfer, false));
            else
                assertEquals("GameWest", DurableSeamRouter.reconnectSector(transfer, false));
        }
    }

    @Test
    void acceptsOnlySupportedRoutesInLockedSpawnLayout() {
        assertTrue(DurableSeamRouter.allowed("GameWest", "GameEast", "-"));
        assertTrue(DurableSeamRouter.allowed("GameEast", "GameWest", "-"));
        assertFalse(DurableSeamRouter.allowed("Spawn", "GameEast", "-"));
        assertFalse(DurableSeamRouter.allowed("GameWest", "Spawn", "-"));
        assertFalse(DurableSeamRouter.allowed("GameWest", "GameEast", "spawn-warmup"));
        assertFalse(DurableSeamRouter.allowed("GameEast", "GameEast", "-"));
        assertTrue(DurableSeamRouter.allowed("Spawn", "GameEast", "spawn-button"));
        assertTrue(DurableSeamRouter.allowed("Spawn", "GameWest", "spawn-warmup"));
        assertTrue(DurableSeamRouter.allowed("GameWest", "GameEast", SectorTransferRequest.WARMUP));
        assertTrue(DurableSeamRouter.allowed("GameWest", "Spawn", SectorTransferRequest.RESPAWN));
        assertTrue(DurableSeamRouter.allowed("GameEast", "Spawn", SectorTransferRequest.RETURN_TO_SPAWN));
        assertFalse(DurableSeamRouter.allowed("Spawn", "GameEast", SectorTransferRequest.RESPAWN));
        assertFalse(DurableSeamRouter.allowed("Spawn", "GameEast", SectorTransferRequest.RETURN_TO_SPAWN));
        assertFalse(DurableSeamRouter.allowed("GameWest", "GameEast", "spawn-button"));
    }
}
