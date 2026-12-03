package de.craftingstudiopro.playerDataSyncReloaded.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionsTest {

    @Test
    void comparesChannelsAndSuffixes() {
        assertTrue(Versions.compare("26.12-Alpha.4", "26.12-Alpha.3") > 0);
        assertTrue(Versions.compare("26.12-Beta.1", "26.12-Alpha.9") > 0);
        assertTrue(Versions.compare("26.12-Stable", "26.12-Beta.2") > 0);
        assertEquals(0, Versions.compare("26.10-ALPHA.001", "26.10-Alpha.1"));
    }

    @Test
    void hugeNumbersDoNotThrow() {
        assertEquals(Integer.MAX_VALUE, Versions.toInt("99999999999999999999"));
        assertTrue(Versions.compare("99999999999.1-Alpha.1", "26.12-Alpha.4") > 0);
        assertTrue(Versions.compare("26.12-Alpha.99999999999", "26.12-Alpha.4") > 0);
        assertArrayEquals(new int[]{Integer.MAX_VALUE, 21, 0}, Versions.parseMinecraft("99999999999.21"));
    }

    @Test
    void parsesMinecraftVersions() {
        assertArrayEquals(new int[]{1, 21, 4}, Versions.parseMinecraft("1.21.4-R0.1-SNAPSHOT"));
        assertArrayEquals(new int[]{26, 2, 0}, Versions.parseMinecraft("26.2"));
    }
}
