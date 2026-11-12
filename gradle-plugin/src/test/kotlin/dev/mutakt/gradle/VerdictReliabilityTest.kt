package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

class VerdictReliabilityTest {
    @ParameterizedTest
    @CsvSource("junit,crash,CRASHED", "gradle,crash,CRASHED", "junit,flaky,UNSTABLE", "gradle,flaky,UNSTABLE")
    fun `unresolved runs never publish a percentage`(execution: String, scenario: String, status: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("$execution") }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import java.io.File
            class AgeTest {
                @Test fun adult() {
                    isAdult(30)
                    val mutant = System.getProperty("mutakt.mutant", "")
                    if (mutant.isEmpty()) return
                    if ("$scenario" == "crash") {
                        println("mutakt crash fixture marker")
                        Runtime.getRuntime().halt(19)
                    }
                    val name = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mutant.toByteArray())
                    if (File("verification-" + name).createNewFile()) error("first run only")
                }
            }
        """)
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(listOf(status, status), rows.map { it[4] })
        assertTrue("2 unresolved, score unavailable" in result.output, result.output)
        assertFalse(Regex("score \\d+%").containsMatchIn(result.output), result.output)
        if (scenario == "crash") {
            val logs = File(dir, "build/tmp/mutate/crashes").listFiles().orEmpty()
            assertEquals(2, logs.size)
            assertTrue(logs.all { it.length() <= 65_536L })
            if (execution == "junit") assertTrue(logs.all { "mutakt crash fixture marker" in it.readText() })
        }
    }
}
