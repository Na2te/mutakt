package dev.mutakt.compiler

import dev.mutakt.runtime.NO_MUTANT
import dev.mutakt.runtime.activeMutant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NegateComparisonTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `comparison is negated only while its mutant is active`() {
        val loader = compile("fun isAdult(age: Int) = age >= 18")
        assertEquals(true, loader.call("isAdult", 20))
        activeMutant = 0
        assertEquals(false, loader.call("isAdult", 20))
        assertEquals(true, loader.call("isAdult", 10))
    }

    @Test
    fun `each comparison gets its own mutant`() {
        val loader = compile("fun inRange(x: Long) = x > 0L && x <= 10L")
        assertEquals(true, loader.call("inRange", 5L))
        activeMutant = 0
        assertEquals(false, loader.call("inRange", 5L))
        activeMutant = 1
        assertEquals(false, loader.call("inRange", 5L))
        assertEquals(true, loader.call("inRange", 11L))
    }

    @Test
    fun `comparisons through compareTo are mutated too`() {
        val loader = compile("fun before(a: String, b: String) = a < b")
        activeMutant = 0
        assertEquals(false, loader.call("before", "a", "b"))
    }
}
