package dev.mutakt.runtime

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MutantSwitchTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `no mutant is active by default`() {
        assertFalse(isMutantActive(":app", 0))
    }

    @Test
    fun `only the selected mutant is active`() {
        activeMutant = ":app#3"
        assertTrue(isMutantActive(":app", 3))
        assertFalse(isMutantActive(":app", 2))
        assertFalse(isMutantActive(":lib", 3))
    }

    @Test
    fun `an id of the wrong form turns nothing on`() {
        activeMutant = "3"
        assertEquals(NO_MUTANT, activeMutant)
        activeMutant = ":app#x"
        assertEquals(NO_MUTANT, activeMutant)
    }
}
