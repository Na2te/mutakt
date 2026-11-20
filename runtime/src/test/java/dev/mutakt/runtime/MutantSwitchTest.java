package dev.mutakt.runtime;

import static dev.mutakt.runtime.MutantSwitch.NO_MUTANT;
import static dev.mutakt.runtime.MutantSwitch.getActiveMutant;
import static dev.mutakt.runtime.MutantSwitch.hasActiveMutant;
import static dev.mutakt.runtime.MutantSwitch.initialMutant;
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
        assertFalse(hasActiveMutant(":app"));
    }

    @Test
    void onlyTheSelectedMutantIsActive() {
        setActiveMutant(":app#3");
        assertTrue(isMutantActive(":app", 3));
        assertFalse(isMutantActive(":app", 2));
        assertFalse(isMutantActive(":lib", 3));
        assertTrue(hasActiveMutant(":app"));
        assertFalse(hasActiveMutant(":lib"));
    }

    @Test
    void anIdOfTheWrongFormTurnsNothingOn() {
        setActiveMutant("3");
        assertEquals(NO_MUTANT, getActiveMutant());
        setActiveMutant(":app#x");
        assertEquals(NO_MUTANT, getActiveMutant());
    }

    @Test
    void theSystemPropertyComesBeforeTheEnvironmentVariable() {
        assertEquals(":app#1", initialMutant(":app#1", ":app#3"));
        // 테스트가 하위 프로세스에 빈 프로퍼티를 주면 물려받은 환경 변수가 있어도 변이체 없이 돎.
        assertEquals(NO_MUTANT, initialMutant(NO_MUTANT, ":app#3"));
        assertEquals(":app#3", initialMutant(null, ":app#3"));
        assertEquals(NO_MUTANT, initialMutant(null, null));
    }
}
