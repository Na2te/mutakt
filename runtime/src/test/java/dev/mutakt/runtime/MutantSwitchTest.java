package dev.mutakt.runtime;

import static dev.mutakt.runtime.MutantSwitch.NO_MUTANT;
import static dev.mutakt.runtime.MutantSwitch.getActiveMutant;
import static dev.mutakt.runtime.MutantSwitch.hasActiveMutant;
import static dev.mutakt.runtime.MutantSwitch.initialMutant;
import static dev.mutakt.runtime.MutantSwitch.isMutantActive;
import static dev.mutakt.runtime.MutantSwitch.setActiveMutant;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
    void onlyACanonicalIdTurnsAMutantOn() {
        // 부호·앞 0·Int 범위 밖·빈 순번·null은 다른 변이체를 켜지도 NPE를 내지도 않음.
        for (String id : new String[] {":app#-1", ":app#+3", ":app#03", ":app#00", ":app#2147483648", ":app#", ":app# 3",
            ":app#3 ", ":app#" + (char) 0x663, ":app#3.0", null}) {
            setActiveMutant(id);
            assertEquals(NO_MUTANT, getActiveMutant(), String.valueOf(id));
            assertFalse(hasActiveMutant(":app"), String.valueOf(id));
            assertFalse(isMutantActive(":app", 3), String.valueOf(id));
            assertFalse(isMutantActive(":app", -1), String.valueOf(id));
        }
    }

    @Test
    void theEmptyModuleAHashInTheModuleAndTheLargestIndexAreValid() {
        setActiveMutant("#0");
        assertTrue(isMutantActive("", 0));
        assertEquals("#0", getActiveMutant());
        setActiveMutant("a#b#3");
        assertTrue(isMutantActive("a#b", 3));
        assertFalse(isMutantActive("a", 3));
        assertEquals("a#b#3", getActiveMutant());
        setActiveMutant(":app#2147483647");
        assertTrue(isMutantActive(":app", Integer.MAX_VALUE));
        setActiveMutant(":app#0");
        assertTrue(isMutantActive(":app", 0));
    }

    @Test
    void theSystemPropertyComesBeforeTheEnvironmentVariable() {
        assertEquals(":app#1", initialMutant(":app#1", ":app#3"));
        // 테스트가 하위 프로세스에 빈 프로퍼티를 주면 물려받은 환경 변수가 있어도 변이체 없이 돎.
        assertEquals(NO_MUTANT, initialMutant(NO_MUTANT, ":app#3"));
        assertEquals(":app#3", initialMutant(null, ":app#3"));
        assertEquals(NO_MUTANT, initialMutant(null, null));
    }

    @Test
    void suspendReturnSelectionPreservesTheOriginalObjectAndTheSuspendedMarker() {
        Object value = new Object();
        Object marker = new Object();
        assertSame(value, MutantSwitch.selectSuspendResult(value, false, null));
        assertNull(MutantSwitch.selectSuspendResult(value, true, null));
        assertSame(marker, MutantSwitch.selectSuspendResultKeepingMarker(marker, true, null, marker));
        assertSame(value, MutantSwitch.selectSuspendResultKeepingMarker(value, false, null, marker));
        assertNull(MutantSwitch.selectSuspendResultKeepingMarker(value, true, null, marker));
    }
}
