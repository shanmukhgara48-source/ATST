package com.autosync;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@DisplayName("ConfigLoader — type-safe accessors and defaults")
class ConfigLoaderTest {

    @Test
    @DisplayName("getInt returns default for missing key")
    void getIntFallsBackOnMissingKey() {
        ConfigLoader c = new ConfigLoader();
        assertEquals(99, c.getInt("definitely.not.a.key", 99));
    }

    @Test
    @DisplayName("getLong returns default for missing key")
    void getLongFallsBackOnMissingKey() {
        ConfigLoader c = new ConfigLoader();
        assertEquals(7777L, c.getLong("nope.either", 7777L));
    }

    @Test
    @DisplayName("get returns empty string for missing key (never null)")
    void getReturnsEmptyForMissing() {
        ConfigLoader c = new ConfigLoader();
        assertNotNull(c.get("missing.key"));
        assertEquals("", c.get("missing.key"));
    }

    @Test
    @DisplayName("default config provides thread.pool.size, debounce.ms, etc.")
    void defaultsArePresent() {
        ConfigLoader c = new ConfigLoader();
        assertTrue(c.getInt("thread.pool.size",   -1) > 0);
        assertTrue(c.getInt("debounce.ms",        -1) > 0);
        assertTrue(c.getInt("retry.max.attempts", -1) >= 0);
        assertTrue(c.getLong("max.file.size.gb",  -1) > 0);
    }

    @Test
    @DisplayName("getCriticalDirectories is never null and unmodifiable")
    void criticalDirsNeverNull() {
        ConfigLoader c = new ConfigLoader();
        Set<String> dirs = c.getCriticalDirectories();
        assertNotNull(dirs);
        // Empty by default; add() must throw on the unmodifiable view.
        try {
            dirs.add("smuggled");
            fail("expected UnsupportedOperationException");
        } catch (UnsupportedOperationException expected) {
            // pass
        }
    }

    @Test
    @DisplayName("summary() produces non-empty human-readable line")
    void summaryIsNonEmpty() {
        ConfigLoader c = new ConfigLoader();
        String s = c.summary();
        assertNotNull(s);
        assertFalse(s.isBlank());
        assertTrue(s.contains("Pool size"));
    }
}
