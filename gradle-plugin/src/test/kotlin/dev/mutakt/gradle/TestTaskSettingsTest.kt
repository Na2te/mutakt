package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 테스트 JVM이 `test` 태스크와 같은 환경에서 도는지 봄. 환경이 다르면 평소와 다른 결과로 판정하게 됨. */
class TestTaskSettingsTest {
    private val assertTests =
        """
        import org.junit.jupiter.api.Test

        class AgeTest {
            @Test fun edge() { assert(isAdult(18)); assert(!isAdult(17)) }
        }
        """

    @Test
    fun `assert statements check the code as they do under the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", assertTests)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "KILLED"), statuses(dir))
    }

    @Test
    fun `assertions stay off when the test task turns them off`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { enableAssertions = false }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", assertTests)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("SURVIVED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `system properties, JVM arguments, environment and working directory reach the tests`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            tasks.test {
                systemProperty("mode", "x")
                jvmArgs("-Dspaced=a b \"q\"")
                environment("MODE_ENV", "y")
                workingDir = file("work")
            }
            """.trimIndent(),
        )
        sample.source("work/keep.txt", "")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/SettingsTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class SettingsTest {
                @Test fun property() = assertEquals("x", System.getProperty("mode"))
                @Test fun jvmArgument() = assertEquals("a b \"q\"", System.getProperty("spaced"))
                @Test fun environment() = assertEquals("y", System.getenv("MODE_ENV"))
                @Test fun workingDirectory() = assertEquals("work", File("").absoluteFile.name)
                @Test fun adult() = assertTrue(isAdult(30))
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
