package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

class TestDryRunTest {
    @ParameterizedTest
    @CsvSource("auto,current", "junit,current", "gradle,current", "auto,8.3")
    fun `a dry run never executes a test body or publishes a score`(mode: String, version: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        if (version == "8.3") {
            val jdk17 = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk17 != null, "Gradle 8.3 needs JDK 17")
            sample.source("gradle.properties", "org.gradle.java.home=" + jdk17.replace('\\', '/'))
        }
        File(dir, "build.gradle.kts").appendText("""
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test { dryRun.set(providers.gradleProperty("dry").map(String::toBoolean).orElse(false)) }
            mutakt { testExecution.set("$mode"); failureRepeats.set(1) }
        """)
        sample.source("src/main/kotlin/Value.kt", "fun value(): Int = 1")
        sample.source("src/test/kotlin/CheckTest.kt", """
            class CheckTest {
                @org.junit.jupiter.api.Test fun checkValue() {
                    java.io.File("body-called").appendText("called\n")
                    check(value() == 1)
                }
            }
        """)
        fun run(vararg options: String) = sample.gradle(*options, "mutateAggregate", "-Pmutakt=true", "--configuration-cache")
            .apply { if (version != "current") withGradleVersion(version) }.build()
        val body = File(dir, "body-called")
        val report = File(dir, "build/mutakt/report.tsv")
        val aggregate = File(dir, "build/mutakt/aggregate/report.tsv")
        val metadata = File(dir, "build/mutakt/run-metadata.tsv")
        fun checkDry(output: String) {
            assertEquals("", report.readText())
            assertEquals("", aggregate.readText())
            assertTrue("score unavailable" in output, output)
            assertTrue("status\tnot_judged" in metadata.readLines(), metadata.readText())
            assertTrue("dryRun" in File(dir, "build/mutakt/not-judged.txt").readText())
            assertFalse(body.exists(), "dry run executed a test body")
        }
        checkDry(run("-Pdry=true").output)
        val normal = run()
        assertNull(normal.task(":test"), "mutate unexpectedly scheduled the outer test task")
        assertTrue("score 100%" in normal.output, normal.output)
        assertEquals("KILLED", report.readLines().single().split('\t')[4])
        assertTrue(body.delete(), "normal mutation run did not execute a test body")
        checkDry(run("-Pdry=true").output)
        val reused = run("-Pdry=true")
        checkDry(reused.output)
        assertTrue("Reusing configuration cache" in reused.output || "Configuration cache entry reused" in reused.output, reused.output)
        checkDry(run("test", "--test-dry-run").output)
    }
}
