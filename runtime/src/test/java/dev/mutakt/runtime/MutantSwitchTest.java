package dev.mutakt.runtime;

import static dev.mutakt.runtime.MutantSwitch.NO_MUTANT;
import static dev.mutakt.runtime.MutantSwitch.getActiveMutant;
import static dev.mutakt.runtime.MutantSwitch.isMutantActive;
import static dev.mutakt.runtime.MutantSwitch.setActiveMutant;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MutantSwitchTest {
    @AfterEach
    void reset() {
        setActiveMutant(NO_MUTANT);
    }

    @Test
    void noMutantIsActiveByDefault() {
        assertFalse(isMutantActive(":app", 0));
    }

    @Test
    void onlyTheSelectedMutantIsActive() {
        setActiveMutant(":app#3");
        assertTrue(isMutantActive(":app", 3));
        assertFalse(isMutantActive(":app", 2));
        assertFalse(isMutantActive(":lib", 3));
    }

    @Test
    void anIdOfTheWrongFormTurnsNothingOn() {
        setActiveMutant("3");
        assertEquals(NO_MUTANT, getActiveMutant());
        setActiveMutant(":app#x");
        assertEquals(NO_MUTANT, getActiveMutant());
    }
}
