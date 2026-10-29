package dev.mutakt.runtime

import org.junit.jupiter.api.AfterEach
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
        assertFalse(isMutantActive(0))
    }

    @Test
    fun `only the selected mutant is active`() {
        activeMutant = 3
        assertTrue(isMutantActive(3))
        assertFalse(isMutantActive(2))
    }
}
