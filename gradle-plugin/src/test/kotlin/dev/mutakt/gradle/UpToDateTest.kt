package dev.mutakt.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `test` 태스크의 환경이 바뀌면 `mutate`가 이전 판정을 재사용하지 않는지 봄. 재사용하면 틀린 점수가 조용히 남음. */
class UpToDateTest {
    // 경계값까지 확인하면 경계 변이체도 잡힘.
    private val weak = listOf("KILLED", "SURVIVED")
    private val strong = listOf("KILLED", "KILLED")

    /** [strict]가 참일 때만 경계값까지 확인하는 테스트를 가진 프로젝트. */
    private fun project(dir: File, strict: String): SampleProject {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            import java.io.File

            class AgeTest {
                @Test fun adult() {
                    assertTrue(isAdult(30))
                    if ($strict) assertTrue(isAdult(18))
                }
            }
            """,
        )
        return sample
    }

    private fun assertRan(result: BuildResult, dir: File, expected: List<String>) {
        assertEquals(TaskOutcome.SUCCESS, result.task(":mutate")?.outcome, result.output)
        assertEquals(expected, statuses(dir))
    }

    @Test
    fun `an environment variable set in the build script`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"STRICT\") == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment(\"STRICT\", providers.gradleProperty(\"strict\").get()) }\n")

        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pstrict=0").build(), dir, weak)
        val same = sample.gradle("mutate", "-Pmutakt=true", "-Pstrict=0").build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)
        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pstrict=1").build(), dir, strong)
    }

    @Test
    fun `an environment variable of the shell`(@TempDir dir: File) {
        val sample = project(dir, "System.getenv(\"STRICT\") == \"1\"")
        val shell = System.getenv()

        assertRan(sample.gradle("mutate", "-Pmutakt=true").withEnvironment(shell + ("STRICT" to "0")).build(), dir, weak)
        assertRan(sample.gradle("mutate", "-Pmutakt=true").withEnvironment(shell + ("STRICT" to "1")).build(), dir, strong)
    }

    @Test
    fun `the working directory`(@TempDir dir: File) {
        val sample = project(dir, "File(\"strict.txt\").readText() == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { workingDir = file(providers.gradleProperty(\"wd\").get()) }\n")
        sample.source("a/strict.txt", "0")
        sample.source("b/strict.txt", "1")

        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pwd=a").build(), dir, weak)
        assertRan(sample.gradle("mutate", "-Pmutakt=true", "-Pwd=b").build(), dir, strong)
    }

    @Test
    fun `a file declared as an input of the test task`(@TempDir dir: File) {
        val sample = project(dir, "File(\"strict.txt\").readText() == \"1\"")
        File(dir, "build.gradle.kts").appendText("\ntasks.test { inputs.file(\"strict.txt\") }\n")
        val data = sample.source("strict.txt", "0")

        assertRan(sample.gradle("mutate", "-Pmutakt=true").build(), dir, weak)
        data.writeText("1")
        assertRan(sample.gradle("mutate", "-Pmutakt=true").build(), dir, strong)
    }

    @Test
    fun `environment values do not end up in Gradle's execution history`(@TempDir dir: File) {
        val sample = project(dir, "false")
        val secret = "s3cr3t-value-of-a-token"

        sample.gradle("mutate", "-Pmutakt=true").withEnvironment(System.getenv() + ("TOKEN" to secret)).build()

        val history = File(dir, ".gradle").walkTopDown().filter { it.isFile && it.name.startsWith("executionHistory") }.toList()
        assertEquals(true, history.isNotEmpty(), "no execution history found")
        assertEquals(emptyList<File>(), history.filter { secret in it.readBytes().toString(Charsets.ISO_8859_1) })
    }

    private fun statuses(projectDir: File) = File(projectDir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
