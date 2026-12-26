package dev.mutakt.gradle

import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class GradleExecutionModeTest {
    @TempDir lateinit var dir: File

    private fun task(
        mode: String = "auto",
        preferGradle: Boolean = false,
        configure: TestTask.() -> Unit = {},
    ): MutateTask {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.tasks.register("cleanup")
        val test = project.tasks.register("test", TestTask::class.java) {
            it.useJUnitPlatform()
            it.classpath = project.files()
            it.configure()
        }
        val extension = project.objects.newInstance(MutaktExtension::class.java)
        extension.testExecution.set(mode)
        val mutate = project.tasks.register("mutate", MutateTask::class.java)
        configureGradleTestExecution(project, mutate, test, extension, preferGradle)
        return mutate.get()
    }

    @Test
    fun `auto uses the direct launcher only for settings it can preserve`() {
        val plain = task()
        assertEquals(emptyList<String>(), plain.testExecutionSettings.get())
        assertFalse(plain.autoTestNG.get())
        assertFalse(plain.runsGradleTest.get())
        assertNull(plain.nestedMaxWorkers)
        val preferred = task(preferGradle = true)
        assertTrue(preferred.runsGradleTest.get())
        assertTrue(requireNotNull(preferred.nestedMaxWorkers) > 0)
        val filtered = task { filter.includeTestsMatching("example.*") }
        assertEquals(listOf("filter"), filtered.testExecutionSettings.get())
        assertTrue(filtered.runsGradleTest.get())
        assertEquals(listOf("filter"), task { filter.excludeTestsMatching("ignored.*") }.testExecutionSettings.get())
    }

    @Test
    fun `forced execution preserves native settings for diagnostics without changing modes`() {
        val forced = task("junit", preferGradle = true) {
            forkEvery = 1
            maxParallelForks = 2
            doLast { }
            onlyIf { true }
            finalizedBy("cleanup")
        }
        assertEquals(
            listOf("forkEvery", "maxParallelForks", "doFirst/doLast actions", "finalizedBy (:cleanup)", "onlyIf"),
            forced.testExecutionSettings.get(),
        )
        assertFalse(forced.runsGradleTest.get())
        assertTrue(task("gradle").runsGradleTest.get())
    }

    @Test
    fun `the JaCoCo report finalizer can stay direct while a user action requires Gradle`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("jacoco")
        val report = project.tasks.register("coverage", JacocoReport::class.java)
        val test = project.tasks.register("test", TestTask::class.java) {
            it.useJUnitPlatform()
            it.finalizedBy(report)
        }
        val extension = project.objects.newInstance(MutaktExtension::class.java)
        extension.testExecution.set("auto")
        val mutate = project.tasks.register("mutate", MutateTask::class.java)
        configureGradleTestExecution(project, mutate, test, extension)
        assertEquals(emptyList<String>(), mutate.get().testExecutionSettings.get())
        test.get().doLast { }
        assertEquals(listOf("doFirst/doLast actions"), mutate.get().testExecutionSettings.get())
    }

    @Test
    fun `only direct execution needs an adapter and only automatic TestNG inspects classes`() {
        val auto = task { useTestNG() }
        assertTrue(auto.autoTestNG.get())
        assertTrue(auto.directFrameworkProblem.get().contains("TestNG without a verified"))
        assertTrue(auto.runsGradleTest.get())
        val dry = task {
            useTestNG()
            dryRun.set(true)
        }
        assertTrue(dry.autoTestNG.get())
        assertFalse(dry.runsGradleTest.get())
        val gradle = task("gradle") { useTestNG() }
        assertFalse(gradle.autoTestNG.get())
        assertNull(gradle.directFrameworkProblem.orNull)
        val preferred = task(preferGradle = true) { useJUnit() }
        assertNull(preferred.directFrameworkProblem.orNull)
        val forced = task("junit", preferGradle = true) { useJUnit() }
        assertTrue(forced.directFrameworkProblem.get().contains("JUnit 4 without a verified"))
        assertFalse(forced.runsGradleTest.get())
    }
}
