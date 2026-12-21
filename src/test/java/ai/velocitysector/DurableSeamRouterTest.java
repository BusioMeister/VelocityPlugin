package ai.velocitysector;

import ai.aisector.shared.net.SectorTransferRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DurableSeamRouterTest {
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
