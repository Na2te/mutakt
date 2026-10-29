package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class MutateTaskTest {
    @ParameterizedTest
    @ValueSource(strings = ["5.14.4", "6.1.3"])
    fun `reports which mutants the tests kill`(junit: String, @TempDir dir: File) {
        val sample = SampleProject(dir, junit)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        // 경계값 18을 확인하지 않아 경계 변이체가 살아남음.
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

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
