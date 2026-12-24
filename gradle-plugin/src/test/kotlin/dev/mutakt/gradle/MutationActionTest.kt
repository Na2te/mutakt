package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.inject.Inject
import javax.tools.ToolProvider

class MutationActionTest {
    abstract class Mutation @Inject constructor(exec: ExecOperations) : MutateTask(exec) {
        val output = RecordingLogger()
        override fun getLogger(): Logger = output
    }

    @TempDir lateinit var dir: File
    private val classes get() = File(dir, "classes")
    private val catalogFile get() = File(dir, "mutants.tsv")

    private fun task(): Mutation {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val output = File(dir, "build/mutakt")
        val reports = project.gradle.sharedServices.registerIfAbsent("current", CurrentReports::class.java) {}
        return project.tasks.register("mutate", Mutation::class.java).get().apply {
            currentReports.set(reports)
            projectDir.set(dir)
            rootDir.set(dir)
            gradleUserHome.set(File(dir, "gradle-home"))
            defaultOutputDirectory.set(output)
            report.set(File(output, "report.tsv"))
            notJudged.set(File(output, "not-judged.txt"))
            runMetadata.set(File(output, "run-metadata.tsv"))
            failureLog.set(File(output, "failures.tsv"))
            maxParallelForks.set(1)
            failureRepeats.set(2)
            testMaxParallelForks.set(1)
            testForkEvery.set(0L)
            snapshotMaxBytes.set(1024L)
            snapshotMaxFiles.set(50L)
            logCharset.set("auto")
            requestedExecutionMode.set("auto")
            useGradleTest.set(false)
            autoTestNG.set(false)
            testTaskEnabled.set(true)
            testDryRun.set(false)
            candidateClassFiles.from(project.fileTree(classes))
        }
    }

    private fun MutateTask.catalogWithPoint() {
        catalogFile.writeText(CATALOG_HEADER + "\n:lib#0\tTrueReturn\tA.kt\t1\t4\n")
        catalog.set(catalogFile)
    }

    private fun MutateTask.metadata() = runMetadata.get().asFile.readLines().drop(1)
        .associate { it.substringBefore('\t') to it.substringAfter('\t') }

    @Test
    fun `an invalid rerun withdraws its previous report and is no longer current`() {
        val task = task()
        val report = task.report.get().asFile
        val current = task.currentReports.get()
        assertFalse(report in current)
        assertFalse(task.nestedInputsUnchanged())
        task.catalogWithPoint()
        task.mutate()
        assertTrue(report in current)
        assertEquals("", report.readText())
        assertEquals("no test classes found, so 1 mutant is not judged", task.notJudged.get().asFile.readText())
        assertEquals("not_judged", task.metadata()["status"])
        assertTrue(task.nestedInputsUnchanged())
        task.maxParallelForks.set(0)
        val error = assertThrows<GradleException> { task.mutate() }
        assertTrue("maxParallelForks must be at least 1" in error.message.orEmpty())
        assertFalse(report in current)
        assertFalse(report.exists())
    }

    @Test
    fun `ownership is checked before a cache hit and a busy runner blocks preparation`() {
        val task = task()
        val locks = MutateLockFiles(dir, task.temporaryDir)
        val held = requireNotNull(MutateFileLock.acquire(locks.runner))
        held.use {
            val error = assertThrows<GradleException> { task.verifyOutputOwnership() }
            assertTrue("runner" in error.message.orEmpty())
            assertFalse(locks.outputReceipt.exists())
        }
        assertTrue(task.verifyOutputOwnership())
        assertTrue(locks.outputReceipt.isFile)
        assertTrue(task.usesPreviousOutputPaths())
        task.report.set(File(dir, "moved/report.tsv"))
        assertFalse(task.usesPreviousOutputPaths())
    }

    @Test
    fun `a process budget must cover one native run and limits the reported concurrency`() {
        val task = task()
        val missing = assertThrows<GradleException> { task.mutate() }
        assertTrue("-Pmutakt=true" in missing.message.orEmpty())
        task.catalogWithPoint()
        task.useGradleTest.set(true)
        task.testMaxParallelForks.set(2)
        task.maxParallelForks.set(5)
        task.maxConcurrentTestProcesses.set(1)
        val error = assertThrows<GradleException> { task.mutate() }
        assertTrue("must be at least 2 for one test run" in error.message.orEmpty())
        for ((budget, runs) in listOf(2 to 1, 5 to 2)) {
            task.maxConcurrentTestProcesses.set(budget)
            task.mutate()
            val values = task.metadata()
            assertEquals("gradle", values["execution_mode"])
            assertEquals("2", values["test_jvms_per_run"])
            assertEquals(runs.toString(), values["effective_parallel_runs"])
            assertTrue(task.output.lines.any { "limiting mutation runs to $runs " in it })
        }
    }

    @Test
    fun `automatic TestNG falls back for suite hooks and direct discovery respects the empty test policy`() {
        val task = task()
        task.catalogWithPoint()
        task.testFilterArgs.set(listOf("--test-framework", "testng"))
        val annotation = File(dir, "BeforeSuite.java").apply {
            writeText("package org.testng.annotations; public @interface BeforeSuite {}")
        }
        val source = File(dir, "Fixtures.java").apply {
            writeText("""
                package example;
                class Helper {}
                class Setup { @org.testng.annotations.BeforeSuite public void prepare() {} }
            """.trimIndent())
        }
        val compiler = ToolProvider.getSystemJavaCompiler()
        val compiled = File(dir, "fixtures")
        assertEquals(0, compiler.run(null, null, null, "-proc:none", "-d", compiled.path, annotation.path, source.path))
        val pkg = File(classes, "example").apply { mkdirs() }
        File(compiled, "example/Helper.class").copyTo(File(pkg, "Helper.class"))
        task.failOnEmptyDiscovery.set(true)
        val failure = assertThrows<GradleException> { task.mutate() }
        assertTrue("no tests were discovered" in failure.message.orEmpty())
        task.failOnEmptyDiscovery.set(false)
        task.mutate()
        assertEquals("0", task.metadata()["test_class_count"])
        File(compiled, "example/Setup.class").copyTo(File(pkg, "Setup.class"))
        File(classes, "module-info.class").createNewFile()
        File(pkg, "Other.txt").createNewFile()
        File(pkg, "Setup\$1.class").createNewFile()
        task.testDryRun.set(true)
        task.mutate()
        assertEquals("junit", task.metadata()["execution_mode"])
        assertEquals("example.Setup", task.metadata()["test_classes"])
        task.autoTestNG.set(true)
        assertTrue(task.runsGradleTest.get())
        task.mutate()
        assertEquals("gradle", task.metadata()["execution_mode"])
        assertEquals("example.Helper,example.Setup", task.metadata()["test_classes"])
    }

    @Test
    fun `dry runs and disabled tests retain only eligible class names with a bounded preview`() {
        val task = task()
        task.catalogWithPoint()
        val pkg = File(classes, "app").apply { mkdirs() }
        File(classes, "module-info.class").createNewFile()
        File(pkg, "notes.txt").createNewFile()
        File(pkg, "Suite\$1.class").createNewFile()
        val names = (10..29).map { "Suite$it" }
        for (name in names.reversed()) File(pkg, "$name.class").createNewFile()
        task.testDryRun.set(true)
        task.mutate()
        val preview = names.joinToString(",") { "app.$it" }
        assertEquals(preview, task.metadata()["test_classes"])
        assertTrue("dryRun enabled" in task.notJudged.get().asFile.readText())
        task.testDryRun.set(false)
        task.testTaskEnabled.set(false)
        File(pkg, "Suite30.class").createNewFile()
        task.mutate()
        assertEquals("21", task.metadata()["test_class_count"])
        assertEquals("$preview,...", task.metadata()["test_classes"])
        assertTrue("test task is disabled" in task.notJudged.get().asFile.readText())
        task.testTaskEnabled.set(true)
        catalogFile.writeText(CATALOG_HEADER + "\n")
        task.mutate()
        assertEquals("0", task.metadata()["catalog_mutants"])
        assertTrue("mutakt: no mutation points found, nothing to test" in task.output.lines)
        assertFalse(task.notJudged.get().asFile.exists())
    }
}
