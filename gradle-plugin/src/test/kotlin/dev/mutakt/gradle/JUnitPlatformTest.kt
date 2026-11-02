package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `mutate`가 프로젝트의 JUnit Platform을 찾아 그 버전의 Launcher로 테스트를 돌리는지 봄. JUnit을 선언하는 방식은 프로젝트마다 다름. */
class JUnitPlatformTest {
    private val ageTest =
        """
        import org.junit.jupiter.api.Assertions.assertTrue
        import org.junit.jupiter.api.Test

        class AgeTest {
            @Test fun adult() = assertTrue(isAdult(30))
        }
        """

    @Test
    fun `a launcher pinned below the engine is used as pinned`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        // Launcher만 엔진(6.1.3)보다 낮은 버전으로 고정함.
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") { version { strictly(\"6.0.3\") } } }\n",
        )
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED"), statuses(dir))
    }

    @Test
    fun `a JUnit that cannot be resolved is reported in Gradle's words, not as missing`(@TempDir dir: File) {
        // 없는 버전이라 JUnit을 선언했어도 받지 못함.
        val sample = SampleProject(dir, "6.1.99")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("Could not find org.junit:junit-bom:6.1.99" in output, output)
        assertFalse("no JUnit Platform" in output, output)
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
