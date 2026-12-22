package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Run the plugin under test directly, including the instrumented classes during a self-test. */
class GradleVersionBoundaryTest {
    private fun project(dir: File): SampleProject {
        val jdk = System.getProperty("mutakt.jdk17")
        assumeTrue(jdk != null, "Gradle 8.1 and 8.3 need JDK 17 on this machine")
        return SampleProject(dir).apply {
            source("gradle.properties", "org.gradle.java.home=${jdk.replace('\\', '/')}")
            // Groovy can inspect the internal listener predicate with the actual Gradle task implementation.
            File(dir, "build.gradle.kts").delete()
            source("settings.gradle.kts", "rootProject.name = \"boundary\"")
        }
    }

    @Test
    fun `two unsupported subprojects receive a placeholder task and a single build warning`(@TempDir dir: File) {
        val sample = project(dir)
        sample.source("settings.gradle.kts", "include(\"one\", \"two\")")
        for (module in listOf("one", "two")) {
            sample.source("$module/build.gradle", """
                plugins { id 'io.github.na2te.mutakt' }
                assert tasks.findByName('mutate') != null
                assert extensions.findByName('mutakt') == null
            """)
        }
        val output = sample.gradle("help").withGradleVersion("8.1.1").build().output
        assertEquals(1, output.lineSequence().count { "Until then mutakt does nothing." in it }, output)
    }

    @Test
    fun `Gradle 8_3 stops requiring the Gradle execution mode after the last listener is removed`(@TempDir dir: File) {
        val sample = project(dir)
        sample.source("build.gradle", """
            import dev.mutakt.gradle.GradleTestExecutionKt
            plugins {
                id 'java'
                id 'io.github.na2te.mutakt'
            }
            def task = tasks.test
            def tests = [:] as TestListener
            def output = { descriptor, event -> } as TestOutputListener
            assert !GradleTestExecutionKt.testListenersRequireGradle(task)
            task.addTestListener(tests)
            assert GradleTestExecutionKt.testListenersRequireGradle(task)
            task.addTestOutputListener(output)
            task.removeTestListener(tests)
            assert GradleTestExecutionKt.testListenersRequireGradle(task)
            task.removeTestOutputListener(output)
            assert !GradleTestExecutionKt.testListenersRequireGradle(task)
            println 'listener lifecycle verified'
        """)
        val output = sample.gradle("help").withGradleVersion("8.3").build().output
        assertTrue("listener lifecycle verified" in output, output)
    }
}
