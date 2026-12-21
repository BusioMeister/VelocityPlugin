package ai.velocitysector;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DurableSeamRouterTest {
    @Test
    void acceptsOnlyCrossingsBetweenGameSectorsWithoutASpawnPermit() {
        assertTrue(DurableSeamRouter.allowed("GameWest", "GameEast", "-"));
        assertTrue(DurableSeamRouter.allowed("GameEast", "GameWest", "-"));
        assertFalse(DurableSeamRouter.allowed("Spawn", "GameEast", "-"));
        assertFalse(DurableSeamRouter.allowed("GameWest", "Spawn", "-"));
        assertFalse(DurableSeamRouter.allowed("GameWest", "GameEast", "spawn-warmup"));
        assertFalse(DurableSeamRouter.allowed("GameEast", "GameEast", "-"));
    }
}
