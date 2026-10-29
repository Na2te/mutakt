package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutateTaskTest {
    @Test
    fun `reports which mutants the tests kill`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // Never checks the edge at 18, so the boundary mutant survives.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import kotlin.test.Test
            import kotlin.test.assertTrue
            import kotlin.test.assertFalse

            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun child() = assertFalse(isAdult(10))
            }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").build().output

        val statuses = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t').let { row -> row[1] to row[4] } }
        assertEquals(listOf("NegateComparison" to "KILLED", "ConditionalBoundary" to "SURVIVED"), statuses)
        assertTrue("survived  Age.kt:1  ConditionalBoundary" in output, output)
    }

    @Test
    fun `refuses to run on code compiled without mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")

        val output = sample.gradle("mutate").buildAndFail().output

        assertTrue("-Pmutakt=true" in output, output)
    }
}
