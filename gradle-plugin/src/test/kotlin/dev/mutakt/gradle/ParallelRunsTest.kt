package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ParallelRunsTest {
    @Test
    fun `parallel runs give the same report as one at a time`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source(
            "src/main/kotlin/Rules.kt",
            """
            fun isAdult(age: Int) = age >= 18
            fun isSenior(age: Int) = age >= 65
            fun isChild(age: Int) = age < 13
            """,
        )
        // 경계를 확인하지 않는 테스트가 있어 잡힌 변이체와 살아남은 변이체가 섞임.
        sample.source(
            "src/test/kotlin/RulesTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertFalse
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class RulesTest {
                @Test fun adult() { assertTrue(isAdult(18)); assertFalse(isAdult(17)) }
                @Test fun senior() = assertTrue(isSenior(70))
                @Test fun child() { assertTrue(isChild(5)); assertFalse(isChild(20)) }
            }
            """,
        )
        val report = File(dir, "build/mutakt/report.tsv")

        val oneAtATime = sample.gradle("mutate", "-Pmutakt=true").build().output
        val sequential = report.readLines()
        File(dir, "build.gradle.kts").appendText("\nmutakt { maxParallelForks = 3 }\n")
        val parallel = sample.gradle("mutate", "-Pmutakt=true").build().output

        assertEquals(sequential, report.readLines())
        assertTrue(sequential.any { it.endsWith("KILLED") } && sequential.any { it.endsWith("SURVIVED") }, sequential.toString())
        assertFalse("test JVMs at once" in oneAtATime, oneAtATime)
        assertTrue("running up to 3 test JVMs at once" in parallel, parallel)
    }

    @Test
    fun `fewer than one parallel run fails with a message`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\nmutakt { maxParallelForks = 0 }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("maxParallelForks must be at least 1" in output, output)
    }
}
