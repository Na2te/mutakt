package dev.mutakt.gradle

import org.gradle.api.tasks.testing.Test as GradleTest
import org.gradle.api.tasks.testing.TestResult
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger

class TestValueInputsTest {
    @Test
    fun `hashes distinguish types and list order while ignoring map and set order`() {
        assertEquals(valueDigest(mapOf("x" to setOf(1, 2), "y" to 3)), valueDigest(mapOf("y" to 3, "x" to setOf(2, 1))))
        assertNotEquals(valueDigest(listOf(1, 2)), valueDigest(listOf(2, 1)))
        assertNotEquals(valueDigest(1), valueDigest("1"))
        assertNotEquals(valueDigest("\uD800"), valueDigest("?"))
        assertNotEquals(valueDigest("가"), valueDigest("관"), "only the high byte differs")
        assertNotEquals(valueDigest(intArrayOf(1)), valueDigest(listOf(1)))
        assertNull(valueDigest(Any()))
    }

    @Test
    fun `a value nested 32 levels is tracked and one more level is untracked`() {
        var nested: Any = "leaf"
        repeat(32) { nested = listOf(nested) }

        assertNotNull(valueDigest(nested))
        assertNull(valueDigest(listOf(nested)))
    }

    @Test
    fun `an opaque child makes the whole collection untracked`() {
        val opaque = Any()
        val containers = listOf(
            mapOf(opaque to 1), mapOf("key" to opaque), setOf(opaque), listOf(opaque), arrayOf(opaque),
        )
        for (container in containers) {
            assertNull(valueDigest(container), container.javaClass.name)
        }
    }

    @Test
    fun `registered providers are read lazily and missing or failing values are untracked`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java).get()
        val changing = project.objects.property(String::class.java)
        var attempted = false
        test.inputs.property("changing", changing)
        test.inputs.property("missing", project.objects.property(String::class.java)).optional(true)
        test.inputs.property("failing", project.providers.provider<String> {
            attempted = true
            error("unavailable")
        })
        test.inputs.property("opaqueProvider", project.providers.provider { Any() })
        test.inputs.property("fixedValue", "fixed")
        test.inputs.property("opaque", mapOf("nested" to Any()))

        val inputs = TestValueInputs()
        inputs.bind(test, configurationCache = false)
        assertFalse(attempted)
        changing.set("first")
        val first = inputs.hashes()
        assertTrue(attempted)
        assertEquals(valueDigest("first"), first["changing"])
        assertEquals(valueDigest("fixed"), first["fixedValue"])
        for (key in listOf("missing", "failing", "opaque", "opaqueProvider")) {
            assertEquals(UNTRACKED_VALUE, first[key], key)
        }

        changing.set("second")
        assertEquals(valueDigest("second"), inputs.hashes()["changing"])
    }

    @Test
    fun `a registered input that fails during inspection prevents reuse`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java).get()
        var broken: Throwable? = null
        var reads = 0
        val entries = object : AbstractList<String>() {
            override val size = 1
            override fun get(index: Int): String {
                check(index == 0)
                reads++
                broken?.let { throw it }
                return "ready"
            }
        }
        test.inputs.property("entries", entries)
        fun inspect() = TestValueInputs().apply { bind(test, configurationCache = false) }.hashes()

        for (failure in listOf(IllegalStateException("input unavailable"), NoClassDefFoundError("optional/Input"))) {
            broken = failure
            val previousReads = reads
            assertEquals(UNTRACKED_VALUE, inspect()[""])
            assertEquals(previousReads + 1, reads)
        }
        broken = null
        val repaired = inspect()
        assertFalse("" in repaired)
        assertEquals(valueDigest(listOf("ready")), repaired["entries"])
    }

    @Test
    fun `configuration cache tracks a file value source and leaves an opaque provider unevaluated`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java).get()
        val file = project.layout.projectDirectory.file("value.txt")
        var attempted = false
        test.inputs.property("fileValue", project.providers.fileContents(file).asText)
        test.inputs.property("opaque", project.providers.provider {
            attempted = true
            "untracked value"
        })

        val inputs = TestValueInputs()
        inputs.bind(test, configurationCache = true)
        file.asFile.writeText("available after configuration")
        val hashes = inputs.hashes()
        assertEquals(valueDigest("available after configuration"), hashes["fileValue"])
        assertEquals(UNTRACKED_VALUE, hashes["opaque"])
        assertFalse(attempted)
    }

    @Test
    fun `scalar and Gradle file types with the same text have distinct hashes`(@TempDir dir: File) {
        val root = ProjectBuilder.builder().withProjectDir(dir).build().layout.projectDirectory
        val file = root.file("same")
        val directory = root.dir("same")
        assertEquals(file.asFile, directory.asFile)

        val values = listOf(
            null, "null", true, "true", '1', "1", 1.toByte(), 1.toShort(), 1, 1L, 1f, 1.0,
            BigInteger.ONE, BigDecimal.ONE, TaskOutcome.SUCCESS, TestResult.ResultType.SUCCESS, "SUCCESS",
            file.asFile.path, file.asFile, file, directory,
        )
        val hashes = values.map { valueDigest(it) }
        assertFalse(null in hashes)
        assertEquals(values.size, hashes.toSet().size)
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
