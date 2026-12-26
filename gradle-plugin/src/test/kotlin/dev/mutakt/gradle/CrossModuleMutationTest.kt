package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.jar.JarFile

class CrossModuleMutationTest {
    @Test
    fun `fixtures from the selected source project exercise its inline mutants`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("core")
        sample.module("app", "core")
        val sourceBuild = File(dir, "core/build.gradle.kts")
        sourceBuild.writeText(sourceBuild.readText().replace("plugins {", "plugins {\n    `java-test-fixtures`"))
        sample.source("core/src/main/kotlin/Feature.kt", """
            inline fun checkedByFixture() = true
            inline fun checkedByInlineFixture() = true
            inline fun uncovered() = true
        """)
        sample.source("core/src/testFixtures/kotlin/SharedChecks.kt", """
            fun throughFixture() = checkedByFixture()
            inline fun throughInlineFixture() = checkedByInlineFixture()
        """)
        File(dir, "app/build.gradle.kts").appendText("\n" + """
            dependencies {
                testImplementation(testFixtures(project(":core")))
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            mutakt {
                targetProject.set(":core")
                testExecution.set(providers.gradleProperty("mode").orElse("auto"))
                failureRepeats.set(1)
            }
        """.trimIndent())
        sample.source("app/src/test/kotlin/SharedFixtureTest.kt", """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class SharedFixtureTest {
                @Test fun viaFixture() = assertTrue(throughFixture())
                @Test fun viaInlineFixture() = assertTrue(throughInlineFixture())
            }
        """)
        sample.gradle(":app:test", ":core:testFixturesJar").build()
        val archive = File(dir, "core/build/libs").listFiles()!!.single { it.name.endsWith("-test-fixtures.jar") }
        val plain = archive.readBytes()
        for (mode in listOf("junit", "gradle")) {
            val result = sample.gradle(":app:mutate", ":core:testFixturesJar", "-Pmutakt=true", "-Pmode=$mode", "--configuration-cache").build()
            val rows = File(dir, "app/build/mutakt/report.tsv").readLines().map { it.split('\t') }
            assertEquals(listOf("KILLED", "KILLED", "SURVIVED"), rows.map { it[4] }, result.output)
            assertTrue(rows[0].drop(6).any { "viaFixture" in it }, rows.toString())
            assertTrue(rows[1].drop(6).any { "viaInlineFixture" in it }, rows.toString())
            assertArrayEquals(plain, archive.readBytes())
        }
        val repeated = sample.gradle(":app:mutate", ":core:testFixturesJar", "-Pmutakt=true", "-Pmode=gradle", "--configuration-cache").build()
        assertTrue("Configuration cache entry reused" in repeated.output, repeated.output)
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":app:mutate")?.outcome)
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit", "gradle"])
    fun `consumer tests judge dependency inline mutations without changing production jars`(execution: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("core")
        sample.module("app", ":core")
        val consumerBuild = File(dir, "app/build.gradle.kts")
        consumerBuild.writeText(consumerBuild.readText().replace("plugins {", "plugins {\n    `java-test-fixtures`"))
        sample.source("core/src/main/kotlin/Age.kt", "inline fun adult(age: Int) = age >= 18")
        sample.source("app/src/main/kotlin/Consumer.kt", "fun consumer(age: Int) = adult(age)")
        sample.source("app/src/testFixtures/kotlin/Fixture.kt", "inline fun throughFixture(age: Int) = adult(age)")
        sample.source("app/src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest {
                @Test fun directInline() = assertTrue(adult(30))
                @Test fun throughMain() = assertTrue(consumer(30))
                @Test fun throughInlineFixture() = assertTrue(throughFixture(30))
            }
        """)
        consumerBuild.appendText("""

            dependencies {
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
                testFixturesImplementation(project(":core"))
            }
            mutakt { targetProject.set(":core"); testExecution.set("$execution") }
        """)
        val first = sample.gradle(":app:mutate", ":core:jar", ":app:jar", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("score 50%" in first.output, first.output)
        val report = File(dir, "app/build/mutakt/report.tsv")
        val rows = report.readLines().map { it.split('\t') }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), rows.map { it[4] })
        assertTrue(rows.all { it[0].startsWith(":core#") }, rows.toString())
        assertTrue(rows[0].drop(6).any { "directInline" in it }, rows.toString())
        assertTrue(rows[0].drop(6).any { "throughMain" in it }, rows.toString())
        assertTrue(rows[0].drop(6).any { "throughInlineFixture" in it }, rows.toString())
        for (module in listOf("core", "app")) {
            val jar = File(dir, "$module/build/libs").listFiles()!!.single { it.extension == "jar" && !it.name.endsWith("-test-fixtures.jar") }
            JarFile(jar).use { archive ->
                archive.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { entry ->
                    val bytes = archive.getInputStream(entry).use { it.readBytes() }
                    assertFalse(String(bytes, Charsets.ISO_8859_1).contains("dev/mutakt/runtime/MutantSwitch"), entry.name)
                }
            }
        }
        report.delete()
        val repeated = sample.gradle(":app:mutate", ":core:jar", ":app:jar", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("Configuration cache entry reused" in repeated.output, repeated.output)
        assertEquals(rows, report.readLines().map { it.split('\t') })
    }

    @Test
    fun `a direct dependency must also apply the mutation plugin`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("core")
        sample.source("core/build.gradle.kts", """plugins { kotlin("jvm") }""")
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testImplementation(project(":core")) }
            mutakt { targetProject.set(":core") }
        """.trimIndent())

        val result = sample.gradle("mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("mutakt: targetProject :core must apply Kotlin/JVM and io.github.na2te.mutakt" in result.output, result.output)
        assertFalse(File(dir, "build/mutakt/report.tsv").exists())
    }

    @ParameterizedTest
    @ValueSource(strings = [":missing", ":other"])
    fun `invalid target project is rejected before judging`(target: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("other")
        File(dir, "build.gradle.kts").appendText("\nmutakt { targetProject.set(\"$target\") }\n")
        val result = sample.gradle("mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("mutakt: targetProject $target must" in result.output, result.output)
        assertFalse(File(dir, "build/mutakt/report.tsv").exists())
    }
}
