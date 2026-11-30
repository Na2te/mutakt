package dev.mutakt.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

class ArtifactIsolationTest {
    @Test
    fun `inline calls in custom tests and published test fixtures use isolated mutation classes`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("plugins {", "plugins {\n    `java-test-fixtures`") + "\n" + """
            val integrationSources = sourceSets.create("integrationTest")
            sourceSets.create("tooling")
            dependencies {
                add(integrationSources.implementationConfigurationName, sourceSets.main.get().output)
                add(integrationSources.implementationConfigurationName, platform("org.junit:junit-bom:6.1.3"))
                add(integrationSources.implementationConfigurationName, "org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test {
                testClassesDirs += integrationSources.output.classesDirs
                classpath += integrationSources.runtimeClasspath
            }
            mutakt { failureRepeats.set(1) }
        """.trimIndent())
        sample.source("src/main/kotlin/Feature.kt", "inline fun forCustom() = true\ninline fun forFixture() = true\ninline fun forInlineFixture() = true")
        sample.source("src/tooling/kotlin/Unbuilt.kt", "fun unusedTool() = absentToolingDependency()")
        sample.source("src/integrationTest/kotlin/ExtraTest.kt", """
            class ExtraTest { @org.junit.jupiter.api.Test fun checksCustom() = org.junit.jupiter.api.Assertions.assertTrue(forCustom()) }
        """)
        sample.source("src/testFixtures/kotlin/Fixture.kt", "fun throughFixture() = forFixture()\ninline fun throughInlineFixture() = forInlineFixture()")
        sample.source("src/test/kotlin/FixtureTest.kt", """
            class FixtureTest {
                @org.junit.jupiter.api.Test fun checksFixture() = org.junit.jupiter.api.Assertions.assertTrue(throughFixture())
                @org.junit.jupiter.api.Test fun checksInlineFixture() = org.junit.jupiter.api.Assertions.assertTrue(throughInlineFixture())
            }
        """)
        sample.gradle("test", "testFixturesJar").build()
        val fixtureJar = File(dir, "build/libs").listFiles()!!.single { it.name.endsWith("-test-fixtures.jar") }
        val plain = fixtureJar.readBytes()
        val result = sample.gradle("mutate", "testFixturesJar", "-Pmutakt=true", "--configuration-cache").build()
        val rows = File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertEquals(List(3) { "KILLED" }, rows.map { it[4] }, result.output)
        listOf("checksCustom", "checksFixture", "checksInlineFixture").forEachIndexed { index, name ->
            assertTrue(rows[index].drop(6).any { name in it }, rows.toString())
        }
        assertArrayEquals(plain, fixtureJar.readBytes())
        ZipFile(fixtureJar).use { jar ->
            val fixture = jar.getInputStream(jar.getEntry("FixtureKt.class")).use { it.readBytes() }
            assertTrue("dev/mutakt/runtime" !in fixture.toString(Charsets.ISO_8859_1))
        }
        val repeated = sample.gradle("mutate", "testFixturesJar", "-Pmutakt=true", "--configuration-cache").build()
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":mutate")?.outcome)
        assertTrue("Configuration cache entry reused" in repeated.output, repeated.output)
    }

    @Test
    fun `mutation tests cannot contaminate the production jar or its dependencies`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18\nfun main() { println(isAdult(30)) }")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
        """)
        File(dir, "build.gradle.kts").appendText("""

            apply(plugin = "maven-publish")
            apply(plugin = "application")
            configure<JavaApplication> { mainClass.set("AgeKt") }
            configure<PublishingExtension> {
                publications.create<MavenPublication>("library") { from(components["java"]) }
            }
        """)
        val result = sample.gradle("mutate", "jar", "distZip", "installDist", "generatePomFileForLibraryPublication", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("score 50%" in result.output, result.output)
        val killed = File(dir, "build/mutakt/report.tsv").readLines().first { "KILLED" in it }.split('\t')
        assertTrue(killed.drop(6).any { "AgeTest" in it && "adult()" in it }, killed.toString())
        val jar = File(dir, "build/libs").listFiles()!!.single { it.extension == "jar" }
        ZipFile(jar).use { zip ->
            val production = zip.getInputStream(zip.getEntry("AgeKt.class")).readBytes().toString(Charsets.ISO_8859_1)
            assertFalse("dev/mutakt/runtime" in production, "production jar contains mutation switches")
        }
        assertFalse("mutakt-runtime" in File(dir, "build/publications/library/pom-default.xml").readText())
        val distribution = File(dir, "build/distributions").listFiles()!!.single { it.extension == "zip" }
        ZipFile(distribution).use { zip ->
            val entries = zip.entries().toList()
            assertFalse(entries.any { "mutakt-runtime" in it.name })
            val packaged = entries.single { it.name.endsWith("/lib/${jar.name}") }
            assertArrayEquals(jar.readBytes(), zip.getInputStream(packaged).readBytes())
        }
        val installed = File(dir, "build/install").walkTopDown().filter { it.isFile && it.name == jar.name }.single()
        assertArrayEquals(jar.readBytes(), installed.readBytes())
        val mutant = File(dir, "build/classes/kotlin/mutakt/AgeKt.class").readBytes().toString(Charsets.ISO_8859_1)
        assertTrue("dev/mutakt/runtime" in mutant, "the separate test compilation was not mutated")
        val reused = sample.gradle("mutate", "jar", "distZip", "installDist", "generatePomFileForLibraryPublication", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("Reusing configuration cache" in reused.output, reused.output)
    }

    @Test
    fun `separate compilation keeps internal member JVM names and custom module options`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.compileKotlin { compilerOptions.moduleName.set(\"customModule\") }\n")
        sample.source("src/main/kotlin/Age.kt", "class Age { internal fun isAdult(age: Int) = age >= 18 }")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adult() = assertTrue(Age().isAdult(30)) }
        """)
        val result = sample.gradle("mutate", "-Pmutakt=true").build()
        assertTrue("score 50%" in result.output, result.output)
    }

    @Test
    fun `inline bodies copied into tests use mutants while the published class stays plain`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/Age.kt", "inline fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
        """)
        val result = sample.gradle("mutate", "jar", "-Pmutakt=true").build()
        assertTrue("score 50%" in result.output, result.output)
        val original = File(dir, "build/classes/kotlin/main/AgeKt.class").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("dev/mutakt/runtime" in original)
    }
}
