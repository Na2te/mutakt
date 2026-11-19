package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class TestValueInputsTest {
    @Test
    fun `hashes distinguish types and list order while ignoring map and set order`() {
        assertEquals(valueDigest(mapOf("x" to setOf(1, 2), "y" to 3)), valueDigest(mapOf("y" to 3, "x" to setOf(2, 1))))
        assertNotEquals(valueDigest(listOf(1, 2)), valueDigest(listOf(2, 1)))
        assertNotEquals(valueDigest(1), valueDigest("1"))
        assertNotEquals(valueDigest("\uD800"), valueDigest("?"))
        assertNotEquals(valueDigest(intArrayOf(1)), valueDigest(listOf(1)))
        assertNull(valueDigest(Any()))
    }

    private fun sample(dir: File) = SampleProject(dir, published = true).also { project ->
        project.source("src/main/kotlin/Age.kt", "fun adult(x: Int) = x >= 18")
        project.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adultTest() = assertTrue(adult(30)) }
        """)
    }

    @ParameterizedTest
    @CsvSource("true,true", "true,false", "false,true", "false,false")
    fun `onlyIf rechecks both directions including aggregate verdicts`(declared: Boolean, cached: Boolean, @TempDir dir: File) {
        val sample = sample(dir)
        File(dir, "build.gradle.kts").appendText("\n" + """
            tasks.named("mutate").get()
            gradle.projectsEvaluated {
                tasks.test {
                    val gate = providers.fileContents(layout.projectDirectory.file("gate.txt")).asText
                    ${if (declared) "inputs.property(\"runGate\", gate)" else ""}
                    onlyIf { gate.get() == "on" }
                }
            }
        """.trimIndent())
        val gate = File(dir, "gate.txt")
        for (setting in listOf("off", "on", "off")) {
            gate.writeText(setting)
            val result = sample.gradle("mutateAggregate", "-Pmutakt=true", "--no-build-cache",
                if (cached) "--configuration-cache" else "--no-configuration-cache").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":mutate")?.outcome, result.output)
            val expected = if (setting == "on") 4 else 0
            for (report in listOf("report.tsv", "aggregate/report.tsv")) {
                assertEquals(expected, File(dir, "build/mutakt/$report").readLines().size, result.output)
            }
            val metadata = File(dir, "build/mutakt/run-metadata.tsv").readText()
            assertTrue(if (setting == "on") "score\t50%" in metadata else "score\tunavailable" in metadata, metadata)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["8.3", "current"])
    fun `scalar inputs are hashed lazily and opaque producer inputs keep configuration cache usable`(version: String, @TempDir dir: File) {
        val sample = sample(dir)
        if (version == "8.3") {
            val jdk = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk != null, "Gradle 8.3 runs on Java 17")
            sample.source("gradle.properties", "org.gradle.java.home=${jdk.replace('\\', '/')}")
        }
        File(dir, "build.gradle.kts").appendText("\n" + """
            val prepareGate = tasks.register<Copy>("prepareGate") {
                from("gate.txt")
                into(layout.buildDirectory.dir("gate"))
            }
            tasks.test {
                inputs.property("value", providers.fileContents(layout.projectDirectory.file("gate.txt")).asText)
                if (providers.gradleProperty("producer").isPresent) {
                    inputs.property("outputValue", prepareGate.map { it.destinationDir.resolve("gate.txt").readText() })
                }
            }
            tasks.named<dev.mutakt.gradle.MutateTask>("mutate") {
                doLast { println("TEST_VALUE_HASHES=" + (this as dev.mutakt.gradle.MutateTask).testValueHashes) }
            }
        """.trimIndent())
        fun run(vararg args: String) = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache", *args)
            .apply { if (version != "current") withGradleVersion(version) }.build()
        val secret = "scalar-private-value-903"
        val gate = File(dir, "gate.txt")
        gate.writeText(secret)
        val first = run()
        assertTrue("value=${valueDigest(secret)}" in first.output, first.output)
        assertFalse(secret in first.output)
        val same = run()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome, same.output)
        assertTrue("configuration cache" in same.output.lowercase() && "reus" in same.output.lowercase(), same.output)
        gate.writeText("changed")
        val changed = run()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":mutate")?.outcome, changed.output)
        assertTrue("value=${valueDigest("changed")}" in changed.output, changed.output)
        val produced = run("-Pproducer=true")
        assertEquals(TaskOutcome.SUCCESS, produced.task(":prepareGate")?.outcome, produced.output)
        assertTrue("outputValue=untracked" in produced.output, produced.output)
        val again = run("-Pproducer=true")
        assertEquals(TaskOutcome.SUCCESS, again.task(":mutate")?.outcome, again.output)
    }
}
