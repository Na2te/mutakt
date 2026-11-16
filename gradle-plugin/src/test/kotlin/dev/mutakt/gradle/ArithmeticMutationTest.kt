package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ArithmeticMutationTest {
    @Test
    fun `arithmetic mutants are killed by assertions and survive without coverage`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        val operators = listOf("+", "-", "*", "/", "%")
        sample.source("src/main/kotlin/Arithmetic.kt", operators.flatMapIndexed { index, operator ->
            listOf("fun covered$index(a: Int, b: Int) = a $operator b",
                "fun uncovered$index(a: Int, b: Int) = a $operator b")
        }.joinToString("\n"))
        sample.source("src/test/kotlin/ArithmeticTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            class ArithmeticTest {
                @Test fun calculate() {
                    assertEquals(15, covered0(12, 3))
                    assertEquals(9, covered1(12, 3))
                    assertEquals(36, covered2(12, 3))
                    assertEquals(4, covered3(12, 3))
                    assertEquals(0, covered4(12, 3))
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(20, rows.size)
        assertEquals(List(10) { listOf("ReplaceArithmetic", "ZeroReturn") }.flatten(), rows.map { it[1] })
        assertEquals(List(4) { listOf("KILLED", "KILLED", "SURVIVED", "SURVIVED") }.flatten() +
            listOf("KILLED", "SURVIVED", "SURVIVED", "SURVIVED"), rows.map { it[4] })
    }
}
