package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AuditEdgeCasesTest {
    private fun project(dir: File, timeoutFloorMillis: Long? = RELAXED_TIMEOUT_FLOOR_MILLIS) =
        SampleProject(dir, timeoutFloorMillis = timeoutFloorMillis).apply {
        source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
            """,
        )
    }

    @Test
    fun `uppercase JAR extensions still provide a test engine and matching launcher`(@TempDir dir: File) {
        val sample = project(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            val copyRuntime by tasks.registering(Copy::class) {
                from(configurations.testRuntimeClasspath.map { files -> files.filter { it.extension == "jar" } })
                into(layout.buildDirectory.dir("uppercase"))
                rename { it.removeSuffix(".jar") + ".JAR" }
            }
            val uppercase = configurations.testRuntimeClasspath.map { jars ->
                jars.filter { it.extension == "jar" }.map {
                    layout.buildDirectory.file("uppercase/" + it.name.removeSuffix(".jar") + ".JAR").get().asFile
                }
            }
            tasks.test {
                classpath = files(sourceSets["test"].output, sourceSets["main"].output, uppercase).builtBy(copyRuntime)
            }
            """.trimIndent(),
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `replacing the JVM argument list does not remove the mutation JIT setting`(@TempDir dir: File) {
        val sample = project(dir)
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\n" +
                "tasks.test { jvmArgs = listOf(\"-Duser.option=kept\") }\n",
        )
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.*
            import java.lang.management.ManagementFactory
            import com.sun.management.HotSpotDiagnosticMXBean
            class AgeTest {
                @Test fun adult() {
                    assertEquals("kept", System.getProperty("user.option"))
                    assertEquals("false", ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
                        .getVMOption("DontCompileHugeMethods").value)
                    assertTrue(isAdult(30))
                }
            }
            """,
        )

        sample.gradle("test", "mutate", "-Pmutakt=true", "--configuration-cache").build()
        val reused = sample.gradle("test", "mutate", "-Pmutakt=true", "--configuration-cache").build()

        assertTrue("Configuration cache entry reused" in reused.output, reused.output)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), statuses(dir))
    }

    @Test
    fun `excluding the only outer test class leaves nested classes unjudged`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "src/test/kotlin/ExcludedIT.kt",
            """
            import org.junit.jupiter.api.Nested
            import org.junit.jupiter.api.Test
            class ExcludedIT {
                @Nested inner class Inner { @Test fun excluded() { error("must not run") } }
            }
            """,
        )
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\n" +
                "tasks.test { exclude(\"**/*IT.class\"); failOnNoDiscoveredTests = false }\n",
        )

        sample.gradle("test").build()
        val result = sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(emptyList<String>(), statuses(dir))
        assertTrue("no test classes" in result.output && "4 mutants are not judged" in result.output, result.output)
        val same = sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome)
        assertTrue("4 mutants are not judged" in same.output, same.output)
    }

    @Test
    fun `a configured timeout still bounds a baseline with unsupported test filters`(@TempDir dir: File) {
        val sample = project(dir)
        val script = File(dir, "build.gradle.kts")
        script.writeText(
            "import java.time.Duration\n" + script.readText() + "\n" +
                "tasks.test { filter { includeTestsMatching(\"AgeTest*\") }; timeout.set(Duration.ofMillis(500)) }\n" +
                "tasks.named(\"mutate\") { timeout.set(Duration.ofMinutes(10)) }\n" +
                "mutakt { testExecution.set(\"junit\") }\n",
        )
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Test
            import java.util.concurrent.CountDownLatch
            class AgeTest { @Test fun deadlocks() = CountDownLatch(1).await() }
            """,
        )

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        assertTrue("did not finish within 5s" in output, output)
        assertTrue("test filter" in output, output)
    }

    @Test
    fun `timeout cleanup removes MockK bootstrap jars as well as its run directory`(@TempDir dir: File) {
        val sample = project(dir, TIMEOUT_TEST_FLOOR_MILLIS)
        File(dir, "build.gradle.kts").appendText(
            "\ndependencies { testImplementation(\"io.mockk:mockk:1.14.6\") }\n" +
                "tasks.test { systemProperty(\"java.io.tmpdir\", file(\"test-tmp\").absolutePath) }\n",
        )
        sample.source(
            "src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import io.mockk.every
            import io.mockk.mockk
            import java.util.concurrent.Callable
            import java.util.concurrent.CountDownLatch
            class AgeTest {
                @Test fun adult() {
                    val task = mockk<Callable<String>>()
                    every { task.call() } returns "ok"
                    assertEquals("ok", task.call())
                    if (!isAdult(30)) CountDownLatch(1).await()
                }
            }
            """,
        )

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("TIMED_OUT", "SURVIVED", "SURVIVED", "TIMED_OUT"), statuses(dir))
        val tmp = File(dir, "test-tmp")
        val leftoverDetails = tmp.walkTopDown().map {
            val attrs = java.nio.file.Files.readAttributes(it.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
            "${it.relativeTo(tmp)} created=${attrs.creationTime()} modified=${attrs.lastModifiedTime()} writable=${it.canWrite()}"
        }.joinToString("\n")
        // 러너의 임시 디렉터리 기록 디렉터리(mutakt-runs-*)는 남지만 그 안의 기록은 다 지워짐.
        val ledgers = tmp.listFiles().orEmpty().filter { it.name.startsWith("mutakt-runs-") }
        val leftovers = tmp.list().orEmpty().filter { !it.startsWith("mutakt-runs-") } + ledgers.flatMap { it.list().orEmpty().toList() }
        assertEquals(emptyList<String>(), leftovers, leftoverDetails)
        assertEquals(emptyList<String>(), File(dir, "build/tmp/mutate").list().orEmpty().filter { it.startsWith("run-") })
    }

    private fun statuses(dir: File) = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] }
}
