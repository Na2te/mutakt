package example.mutakt

import dev.mutakt.runtime.MutantSwitch
import org.junit.Assert.assertEquals
import org.junit.Test

/** Check the actual inline call in the Android test compilation, including the boundary. */
class CompatibilityTest {
    private fun results() = listOf(isAdult(17), isAdult(18), isAdult(30))

    @Test
    fun mutations() {
        val original = listOf(false, true, true)
        assertEquals(original, results())
        val expected = listOf(
            listOf(true, false, false), // NegateComparison
            listOf(false, false, true), // ConditionalBoundary
            listOf(true, true, true),   // TrueReturn
            listOf(false, false, false), // FalseReturn
        )
        try {
            for ((index, values) in expected.withIndex()) {
                MutantSwitch.setActiveMutant("::debug#$index")
                assertEquals("mutation $index", values, results())
            }
        } finally {
            MutantSwitch.setActiveMutant("")
        }
        assertEquals(original, results())
    }
}
