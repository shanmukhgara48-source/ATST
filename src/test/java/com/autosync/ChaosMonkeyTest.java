package com.autosync;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@DisplayName("ChaosMonkey — pedagogical fault injection")
class ChaosMonkeyTest {

    @AfterEach
    void resetState() {
        // Static singleton — disable after each test so other suites are unaffected.
        ChaosMonkey.enable(0.0);   // re-enable with 0% rate, then we just leave it
        // Best-effort reset; test suite isolation is already provided by the
        // probability checks below (rate=0 → never throws, rate=1 → always throws).
    }

    @Test
    @DisplayName("disabled by default → maybeFail never throws")
    void disabledByDefault() {
        // Construct a fresh class state by checking baseline; then re-disable explicitly
        // (we cannot truly 'disable' via the API, but rate=0 yields the same effect).
        ChaosMonkey.enable(0.0);
        for (int i = 0; i < 1000; i++) {
            assertDoesNotThrow(() -> ChaosMonkey.maybeFail("anything.txt"));
        }
    }

    @Test
    @DisplayName("rate=1.0 → maybeFail always throws IOException")
    void fullRateAlwaysThrows() {
        ChaosMonkey.enable(1.0);
        assertTrue(ChaosMonkey.isEnabled());
        assertEquals(1.0, ChaosMonkey.getFailureRate(), 1e-9);
        for (int i = 0; i < 50; i++) {
            assertThrows(IOException.class,
                () -> ChaosMonkey.maybeFail("test.txt"));
        }
    }

    @Test
    @DisplayName("rate=0.0 → maybeFail never throws")
    void zeroRateNeverThrows() {
        ChaosMonkey.enable(0.0);
        for (int i = 0; i < 1000; i++) {
            assertDoesNotThrow(() -> ChaosMonkey.maybeFail("test.txt"));
        }
    }

    @Test
    @DisplayName("rates outside [0,1] are clamped")
    void rateIsClamped() {
        ChaosMonkey.enable(5.0);
        assertEquals(1.0, ChaosMonkey.getFailureRate(), 1e-9);
        ChaosMonkey.enable(-2.0);
        assertEquals(0.0, ChaosMonkey.getFailureRate(), 1e-9);
    }

    @Test
    @DisplayName("injected exception message includes filename")
    void exceptionMessageIncludesFilename() {
        ChaosMonkey.enable(1.0);
        IOException ex = assertThrows(IOException.class,
            () -> ChaosMonkey.maybeFail("important.md"));
        assertTrue(ex.getMessage().contains("important.md"));
        assertTrue(ex.getMessage().contains("CHAOS"));
    }

    @Test
    @DisplayName("injected exception classifies as TRANSIENT (exercises retry path)")
    void injectedFailureClassifiesAsTransient() {
        ChaosMonkey.enable(1.0);
        try {
            ChaosMonkey.maybeFail("retry-me.txt");
        } catch (IOException ex) {
            assertEquals(RetryManager.ErrorClass.TRANSIENT,
                RetryManager.classifyError(ex));
            return;
        }
        fail("expected exception was not thrown");
    }
}
