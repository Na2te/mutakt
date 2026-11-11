package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

class ArtifactIsolationTest {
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
