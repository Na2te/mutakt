package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ComparisonOperatorTest {
    @AfterEach
    fun reset() {
        activeMutant = NO_MUTANT
    }

    @Test
    fun `comparison is negated only while its mutant is active`() {
        val loader = compile("fun isAdult(age: Int) = age >= 18")
        assertEquals(true, loader.call("isAdult", 20))
        activeMutant = "#0"
        assertEquals(false, loader.call("isAdult", 20))
        assertEquals(true, loader.call("isAdult", 10))
    }

    @Test
    fun `each comparison gets its own mutant`() {
        val loader = compile("fun inRange(x: Long) = x > 0L && x <= 10L")
        assertEquals(true, loader.call("inRange", 5L))
        activeMutant = "#0"
        assertEquals(false, loader.call("inRange", 5L))
        activeMutant = "#2"
        assertEquals(false, loader.call("inRange", 5L))
        assertEquals(true, loader.call("inRange", 11L))
    }

    @Test
    fun `comparisons through compareTo are mutated too`() {
        val loader = compile("fun before(a: String, b: String) = a < b")
        activeMutant = "#0"
        assertEquals(false, loader.call("before", "a", "b"))
    }

    @Test
    fun `ids carry the module path`() {
        val loader = compile("fun isAdult(age: Int) = age >= 18", module = ":app")
        activeMutant = "#0"
        assertEquals(true, loader.call("isAdult", 20))
        activeMutant = ":lib#0"
        assertEquals(true, loader.call("isAdult", 20))
        activeMutant = ":app#0"
        assertEquals(false, loader.call("isAdult", 20))
    }

    @Test
    fun `ids spell the module path in printable ASCII`() {
        val loader = compile("fun isAdult(age: Int) = age >= 18", module = ":café")
        activeMutant = ":caf%00E9#0"
        assertEquals(false, loader.call("isAdult", 20))
        // `%`도 바뀌어서 이름이 `caf%00E9`인 모듈의 변이체는 켜지지 않음.
        val lookalike = compile("fun isAdult(age: Int) = age >= 18", module = ":caf%00E9")
        assertEquals(true, lookalike.call("isAdult", 20))
    }

    @Test
    fun `boundary mutant moves the edge by one`() {
        val loader = compile("fun isAdult(age: Int) = age >= 18")
        assertEquals(true, loader.call("isAdult", 18))
        activeMutant = "#1"
        assertEquals(false, loader.call("isAdult", 18))
        assertEquals(true, loader.call("isAdult", 19))
    }

    @Test
    fun `equality and inequality are negated`() {
        val loader = compile(
            """
            fun same(a: String?, b: String?) = a == b
            fun differ(a: Int, b: Int) = a != b
            """,
        )
        // 함수마다 비교 하나 뒤에 Boolean 반환값 변이체 둘(#1·#2, #4·#5)이 붙음.
        activeMutant = "#0"
        assertEquals(false, loader.call("same", "x", "x"))
        activeMutant = "#3"
        assertEquals(false, loader.call("differ", 1, 2))
    }

    @Test
    fun `comparison mutants preserve the fractional part of both operands`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        val loader = compile(
            """
            fun below(a: Double, b: Double) = a < b
            fun above(a: Float, b: Float) = a > b
            """.trimIndent(),
            catalog,
        )
        val comparisons = MutantCatalog.read(catalog).filter { it.operator == "NegateComparison" }
        assertEquals(listOf(1, 2), comparisons.map { it.line })
        assertEquals(true, loader.call("below", 1.5, 1.6))
        assertEquals(true, loader.call("above", 0.2f, 0.1f))
        for (mutant in comparisons) {
            activeMutant = mutant.id
            assertEquals(mutant.line != 1, loader.call("below", 1.5, 1.6))
            assertEquals(mutant.line != 2, loader.call("above", 0.2f, 0.1f))
        }
    }

    @Test
    fun `floating point equality is negated too`() {
        val loader = compile(
            """
            fun same(a: Double, b: Double) = a == b
            fun sameOrNull(a: Double?, b: Double?) = a == b
            fun differ(a: Float, b: Float) = a != b
            """,
        )
        // 함수마다 비교 하나 뒤에 Boolean 반환값 변이체 둘이 붙어 비교는 #0·#3·#6임.
        activeMutant = "#0"
        assertEquals(false, loader.call("same", 1.0, 1.0))
        activeMutant = "#3"
        assertEquals(false, loader.call("sameOrNull", 1.0, 1.0))
        activeMutant = "#6"
        assertEquals(false, loader.call("differ", 1f, 2f))
    }
}
