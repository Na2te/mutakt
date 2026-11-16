package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class CrossModuleCompatibilityTest {
    @ParameterizedTest
    @ValueSource(strings = ["current", "8.3"])
    fun `a test-only dependency without its own tests is judged on supported Gradle versions`(version: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        if (version == "8.3") {
            val jdk = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk != null, "needs JDK 17 for Gradle 8.3")
            sample.source("gradle.properties", "org.gradle.java.home=${jdk.replace('\\', '/')}")
        }
        sample.module("core")
        sample.module("app")
        val coreBuild = File(dir, "core/build.gradle.kts")
        coreBuild.writeText(coreBuild.readLines().filterNot { "testImplementation(" in it }.joinToString("\n"))
        sample.source("core/src/main/kotlin/Age.kt", "fun adult(age: Int) = age >= 18")
        sample.source("app/src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest { @Test fun adultAge() = assertTrue(adult(30)) }
        """)
        File(dir, "app/build.gradle.kts").appendText("""

            dependencies { testImplementation(project(":core")) }
            mutakt { targetProject.set(":core"); testExecution.set("junit") }
        """)
        val result = sample.gradle(":app:mutate", "-Pmutakt=true").apply {
            if (version != "current") withGradleVersion(version)
        }.build()
        assertTrue("score 50%" in result.output, result.output)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "app/build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
    }
}
