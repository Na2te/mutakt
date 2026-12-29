package dev.mutakt.gradle

import org.gradle.api.Task
import org.gradle.api.internal.TaskInternal
import org.gradle.api.specs.Spec
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import org.gradle.api.tasks.testing.Test as GradleTest

class TestResultReuseTest {
    @TempDir lateinit var dir: File

    @Test
    fun `onlyIf detection handles array conditions and treats unknown formats as inconclusive`() {
        val task = ProjectBuilder.builder().withProjectDir(dir).build().tasks.register("probe").get()
        fun inspect(specs: Any?): Boolean? {
            val wrapped = object : Task by task {
                fun getOnlyIf(): Any = object {
                    fun getSpecs(): Any? = specs
                }
            }
            return hasOnlyIfConditions(wrapped)
        }
        val enabled = Spec<Task> { it.enabled }
        val extra = Spec<Task> { false }
        assertEquals(false, inspect(arrayOf(enabled)))
        assertEquals(true, inspect(arrayOf(enabled, extra)))
        assertEquals(true, inspect(listOf(enabled, extra)))
        assertNull(inspect(null))
        assertNull(inspect("unknown"))
    }

    private fun mutation(mode: String, opaqueInput: Boolean = false): MutateTask {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java) {
            it.useJUnitPlatform()
            it.classpath = project.files()
            if (opaqueInput) it.inputs.property("opaque", Any())
        }
        val mutate = project.tasks.register("mutate", MutateTask::class.java)
        val extension = project.objects.newInstance(MutaktExtension::class.java)
        extension.testExecution.set(mode)
        configureGradleTestExecution(project, mutate, test, extension)
        return mutate.get().apply {
            val output = File(dir, "build/mutakt")
            projectDir.set(dir)
            rootDir.set(dir)
            gradleUserHome.set(File(dir, "home"))
            defaultOutputDirectory.set(output)
            report.set(File(output, "report.tsv"))
            notJudged.set(File(output, "not-judged.txt"))
            failureLog.set(File(output, "failures.tsv"))
            runMetadata.set(File(output, "run.tsv"))
            testValueInputs.bind(test.get(), configurationCache = false)
        }
    }

    private fun MutateTask.assertReuse(upToDate: Boolean, cacheDisabled: Boolean) {
        val task = this as TaskInternal
        assertEquals(upToDate, task.outputs.upToDateSpec.isSatisfiedBy(task))
        assertEquals(cacheDisabled, task.outputs.doNotCacheIfSpecs.any { it.isSatisfiedBy(task) })
    }

    @Test
    fun `forced direct execution can reuse results even when it ignores an onlyIf condition`() {
        val task = mutation("junit")
        task.assertReuse(upToDate = true, cacheDisabled = false)
        task.testExecutionSettings.set(listOf("onlyIf"))
        task.assertReuse(upToDate = true, cacheDisabled = false)
    }

    @Test
    fun `an untracked test input prevents both up-to-date and build cache reuse`() {
        val task = mutation("junit", opaqueInput = true)
        assertEquals(UNTRACKED_VALUE, task.testValueHashes["opaque"])
        task.assertReuse(upToDate = false, cacheDisabled = true)
    }

    @Test
    fun `a nested run without a record of its inputs cannot reuse a previous result`() {
        val task = mutation("gradle")
        task.assertReuse(upToDate = false, cacheDisabled = true)
        task.testExecutionSettings.set(listOf("onlyIf"))
        task.assertReuse(upToDate = false, cacheDisabled = true)
    }
}
