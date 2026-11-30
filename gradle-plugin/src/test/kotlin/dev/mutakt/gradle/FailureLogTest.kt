package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class FailureLogTest {
    @Test fun `JUnit retains verified evidence through skips and cache restores`(@TempDir dir: File) = verify("junit", dir)
    @Test fun `nested Gradle retains verified evidence`(@TempDir dir: File) = verify("gradle", dir)

    @Test
    fun `nested Gradle retains a failing control after a passing recovery`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("gradle") }
        """)
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        val controlError = """throw IllegalStateException("private control message")"""
        val source = sample.source("src/test/kotlin/ATest.kt", """
            import java.io.File
            import org.junit.jupiter.api.Test
            class ATest {
                private val pending = File("pending-control")
                @Test fun mutantFailure() {
                    if (number(2) != 2) {
                        pending.createNewFile()
                        throw AssertionError("private mutant message")
                    }
                }
                @Test fun controlFailure() {
                    if (System.getProperty("mutakt.mutant").isNullOrEmpty() && pending.delete()) {
                        $controlError
                    }
                }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true", "--max-workers=1").build()
        val report = File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')
        assertEquals("UNSTABLE", report[4])
        val log = File(dir, "build/mutakt/failures.tsv").readText()
        val rows = log.lineSequence().drop(1).filter(String::isNotBlank).map { it.split('\t') }.toList()
        assertEquals(listOf("failure", "control_failure"), rows.map { it[0] })
        assertEquals(listOf(report[0], "1"), rows.last().subList(1, 3))
        assertTrue("controlFailure" in rows.last()[3])
        val line = source.readLines().indexOfFirst { controlError in it } + 1
        assertEquals(listOf("java.lang.IllegalStateException", "ATest:$line"), rows.last().takeLast(2))
        assertFalse("private" in log)
    }

    private fun verify(execution: String, dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            mutakt { testExecution.set("$execution"); failureRepeats.set(1) }
            tasks.named<dev.mutakt.gradle.MutateTask>("mutate") {
                failureLog.set(layout.buildDirectory.file("custom/assertions.tsv"))
                if (providers.gradleProperty("skipMutation").isPresent) onlyIf { false }
                outputs.cacheIf { true }
            }
            if (providers.gradleProperty("overlap").isPresent) tasks.named<dev.mutakt.gradle.MutateAggregateTask>("mutateAggregate") {
                report.set(layout.buildDirectory.file("custom/assertions.tsv"))
            }
            tasks.test { if (providers.gradleProperty("skipTests").isPresent) enabled = false }
        """)
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        val assertion = """if (number(2) != 2) throw AssertionError("private assertion message")"""
        val source = sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Test
            class ATest {
                @Test fun changed() {
                    println("private standard output")
                    $assertion
                }
            }
        """)
        val expectedLine = source.readLines().indexOfFirst { assertion in it } + 1
        File(dir, "settings.gradle.kts").appendText("\nbuildCache { local { directory = file(\"local-cache\") } }")
        val args = arrayOf("mutateAggregate", "-Pmutakt=true", "--configuration-cache", "--build-cache", "--max-workers=1")
        val run = sample.gradle(*args).build()
        assertEquals(TaskOutcome.SUCCESS, run.task(":mutate")?.outcome, run.output)
        val results = File(dir, "build/mutakt")
        val report = File(results, "report.tsv").readLines().single().split('\t')
        assertEquals("KILLED", report[4])
        assertEquals(7, report.size, report.toString())
        val log = File(dir, "build/custom/assertions.tsv")
        val expected = listOf("java.lang.AssertionError", "ATest:$expectedLine")
        val rows = log.readLines().drop(1).map { it.split('\t') }
        assertEquals((1..2).map { attempt -> listOf("failure", report[0], attempt.toString(), report[6]) + expected }, rows)
        assertFalse("private" in log.readText())
        assertTrue("failure_log\tbuild/custom/assertions.tsv" in File(results, "run-metadata.tsv").readLines())
        val aggregate = File(results, "aggregate/report.tsv")
        assertEquals(report, aggregate.readLines().single().split('\t'))
        assertTrue(listOf(log, aggregate, File(results, "report.tsv"), File(results, "run-metadata.tsv")).all {
            "private assertion message" !in it.readText() && "private standard output" !in it.readText()
        })
        if (execution == "junit") {
            val prior = log.readBytes()
            val reused = sample.gradle(*args).build()
            assertEquals(TaskOutcome.UP_TO_DATE, reused.task(":mutate")?.outcome)
            assertArrayEquals(prior, log.readBytes())
            listOf(log, File(results, "report.tsv"), File(results, "run-metadata.tsv")).forEach { assertTrue(it.delete()) }
            val restored = sample.gradle(*args).build()
            assertEquals(TaskOutcome.FROM_CACHE, restored.task(":mutate")?.outcome, restored.output)
            assertArrayEquals(prior, log.readBytes())
            val skipped = sample.gradle(*args, "-PskipMutation").build()
            assertEquals(TaskOutcome.SKIPPED, skipped.task(":mutate")?.outcome)
            assertTrue(File(results, "aggregate/tasks.tsv").readLines().last().startsWith(":mutate\tfalse\t"))
            assertEquals("", aggregate.readText())
            sample.gradle(*args, "-PskipTests").build()
            assertFalse(log.exists())
            assertTrue("failure_log\tnone" in File(results, "run-metadata.tsv").readLines())
            val cachedFailure = sample.gradle(*args).build()
            assertEquals(TaskOutcome.FROM_CACHE, cachedFailure.task(":mutate")?.outcome, cachedFailure.output)
            assertArrayEquals(prior, log.readBytes())
            val afterRestore = sample.gradle(*args).build()
            assertEquals(TaskOutcome.UP_TO_DATE, afterRestore.task(":mutate")?.outcome, afterRestore.output)
            // The normal summary also reads this file. Exclude it here to exercise mutakt's own guard
            // independently of Gradle's overlapping producer/consumer validation.
            val overlap = sample.gradle(*args, "-Poverlap", "-x", "mutateSummary").buildAndFail()
            assertTrue("aggregate outputs must not overwrite" in overlap.output, overlap.output)
            assertArrayEquals(prior, log.readBytes())
            log.writeText("replacement owned by the user")
            val replaced = sample.gradle(*args).buildAndFail()
            assertTrue("cannot establish ownership of failure log" in replaced.output, replaced.output)
            assertEquals("replacement owned by the user", log.readText())
        }
    }
}
