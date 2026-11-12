package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class ParallelResourcesTest {
    private fun sample(dir: File, execution: String, budget: Int): SampleProject {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test {
                maxParallelForks = 2
                environment("MUTAKT_RUN_ID", "inherited")
                systemProperty("mutakt.runId", "inherited")
            }
            mutakt {
                testExecution.set("$execution")
                maxParallelForks.set(3)
                maxConcurrentTestProcesses.set($budget)
            }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import java.io.File
            import java.util.UUID
            import java.nio.channels.FileChannel
            import java.nio.file.StandardOpenOption.CREATE
            import java.nio.file.StandardOpenOption.WRITE
            class AgeTest {
                @Test fun resource() {
                    isAdult(30)
                    val id = System.getProperty("mutakt.runId")
                    check(UUID.fromString(id).toString() == id)
                    check(System.getenv("MUTAKT_RUN_ID") == id)
                    check(File("run-" + id).createNewFile())
                    FileChannel.open(File("shared.lock").toPath(), CREATE, WRITE).use { channel ->
                        checkNotNull(channel.tryLock()).use { Thread.sleep(100) }
                    }
                }
            }
        """)
        return sample
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    fun `configured process budget limits concurrency and each attempt has its own namespace`(execution: String, @TempDir dir: File) {
        val forks = if (execution == "gradle") 2 else 1
        val sample = sample(dir, execution, forks)
        val first = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("limiting mutation runs to 1" in first.output, first.output)
        val report = File(dir, "build/mutakt/report.tsv")
        assertEquals(listOf("SURVIVED", "SURVIVED"), report.readLines().map { it.split('\t')[4] })
        assertEquals(3, dir.listFiles()!!.count { it.name.startsWith("run-") })
        report.delete()
        val repeated = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("Configuration cache entry reused" in repeated.output, repeated.output)
        assertEquals(6, dir.listFiles()!!.count { it.name.startsWith("run-") })
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    fun `a budget below one configured run fails before launching tests`(execution: String, @TempDir dir: File) {
        val forks = if (execution == "gradle") 2 else 1
        val sample = sample(dir, execution, forks - 1)
        val result = sample.gradle("mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("maxConcurrentTestProcesses must be at least $forks" in result.output, result.output)
        assertFalse(dir.listFiles()!!.any { it.name.startsWith("run-") })
    }
}
