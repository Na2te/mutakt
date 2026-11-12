package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.gradle.testkit.runner.TaskOutcome
import java.io.File

class GradleTestExecutionTest {
    @ParameterizedTest
    @ValueSource(strings = ["includeTestsMatching(\"AgeTest.adult\")", "excludeTestsMatching(\"AgeTest.filteredOut\")"])
    fun `auto execution preserves method filters with configuration cache`(filter: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test { filter { $filter } }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun filteredOut() { error("excluded by the original method filter") }
            }
        """)
        sample.gradle("test").build()
        val ordinaryReport = File(dir, "build/test-results/test/TEST-AgeTest.xml")
        val original = ordinaryReport.readText()
        val first = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("score 50%" in first.output, first.output)
        val report = File(dir, "build/mutakt/report.tsv")
        val verdicts = report.readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED"), verdicts)
        report.delete()
        val rerun = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("Configuration cache entry reused" in rerun.output, rerun.output)
        assertEquals(verdicts, report.readLines().map { it.split('\t')[4] })
        assertEquals(original, ordinaryReport.readText())
    }

    @ParameterizedTest
    @ValueSource(strings = ["8.3", "current"])
    fun `auto execution keeps native JUnit 4 and method filters without a Platform engine`(version: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        if (version == "8.3") {
            val jdk17 = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk17 != null, "needs JDK 17 for Gradle 8.3")
            sample.source("gradle.properties", "org.gradle.java.home=${jdk17.replace('\\', '/')}")
        }
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("testImplementation(\"org.junit.jupiter:junit-jupiter\")",
            "testImplementation(\"junit:junit:4.13.2\")") + """

            tasks.test { useJUnit(); filter { includeTestsMatching("AgeTest.adult") } }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.Test
            import org.junit.Assert.assertTrue
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun filteredOut() { error("excluded by the original method filter") }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").apply { if (version != "current") withGradleVersion(version) }.build()
        val report = File(dir, "build/mutakt/report.tsv").readLines()
        assertEquals(listOf("KILLED", "SURVIVED"), report.map { it.split('\t')[4] })
        assertTrue("AgeTest#adult" in report[0], report[0])
    }

    @Test
    fun `task hooks and forkEvery run for the baseline and each mutant with the normal heap`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val shell = System.getenv() + ("MUTAKT_TEST_CONFIGURATION" to "shell")
        File(dir, "build.gradle.kts").appendText("""
            check(providers.environmentVariable("MUTAKT_TEST_CONFIGURATION").get() == "shell")
            val prepare = tasks.register("prepareTest") { doLast { file("prepare-runs.txt").appendText("done\n") } }
            val finish = tasks.register("finishTest") { doLast { file("finish-runs.txt").appendText("done\n") } }
            tasks.test {
                forkEvery = 1
                dependsOn(prepare)
                finalizedBy(finish)
                environment("MUTAKT_TEST_CONFIGURATION", "test")
                doFirst { systemProperty("from.hook", "ready") }
                doLast { file("hook-runs.txt").appendText("done\n") }
            }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/FirstTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import java.lang.management.ManagementFactory
            object SharedState { var count = 0 }
            class FirstTest {
                @Test fun adult() {
                    assertEquals("ready", System.getProperty("from.hook"))
                    assertEquals("test", System.getenv("MUTAKT_TEST_CONFIGURATION"))
                    assertEquals(1, ++SharedState.count)
                    assertTrue(ManagementFactory.getRuntimeMXBean().inputArguments.contains("-Xmx512m"))
                    assertTrue(isAdult(30))
                }
            }
            class SecondTest {
                @Test fun isolation() { assertEquals(1, ++SharedState.count) }
            }
        """)
        val output = try {
            sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").withEnvironment(shell).build().output
        } catch (failure: Exception) {
            throw AssertionError(File(dir, "build/tmp/mutate/baseline.log").takeIf { it.isFile }?.readText(), failure)
        }
        assertTrue("score 50%" in output, output)
        assertEquals(6, File(dir, "hook-runs.txt").readLines().size)
        assertEquals(6, File(dir, "prepare-runs.txt").readLines().size)
        assertEquals(6, File(dir, "finish-runs.txt").readLines().size)
        assertEquals(listOf("KILLED", "SURVIVED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        val same = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").withEnvironment(shell).build()
        assertTrue("Configuration cache entry reused" in same.output, same.output)
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome)
        assertEquals(6, File(dir, "hook-runs.txt").readLines().size)
        File(dir, "build/mutakt/report.tsv").delete()
        val rerun = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").withEnvironment(shell).build()
        assertTrue("Configuration cache entry reused" in rerun.output, rerun.output)
        assertEquals(12, File(dir, "hook-runs.txt").readLines().size)
        assertEquals(12, File(dir, "prepare-runs.txt").readLines().size)
        assertEquals(12, File(dir, "finish-runs.txt").readLines().size)
    }
}
