package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class AggregateDestinationsTest {
    @TempDir lateinit var dir: File

    private fun aggregate(): MutateAggregateTask {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        return project.tasks.register("aggregate", MutateAggregateTask::class.java).get().apply {
            report.set(File(dir, "aggregate.tsv").apply { writeText("last report") })
            taskReport.set(File(dir, "tasks.tsv").apply { writeText("last tasks") })
        }
    }

    private fun assertRejected(task: MutateAggregateTask, message: String) {
        val failure = assertThrows(GradleException::class.java) { task.aggregate() }
        assertTrue(message in failure.message.orEmpty(), failure.message)
        assertEquals("last report", task.report.get().asFile.readText())
        assertEquals("last tasks", task.taskReport.get().asFile.readText())
    }

    @Test
    fun conflictingDestinationsAreRejectedBeforeReplacingTheLastReport() {
        val task = aggregate()
        val location = File(dir, "out.tsv")
        val alias = File(dir, "subdir/../out.tsv")
        val paths = mapOf(":one" to location.path, ":two" to alias.path)
        for ((key, message) in listOf(
            task.metadataPaths to "distinct run metadata",
            task.failureLogPaths to "distinct failure logs",
            task.reportPaths to "distinct report destinations",
            task.reasonPaths to "distinct not-judged reason files",
        )) {
            key.set(paths)
            assertRejected(task, message)
            key.set(emptyMap())
        }
    }

    @Test
    fun oneTaskCannotUseAnotherTasksReportForItsFailureLog() {
        val task = aggregate()
        val shared = File(dir, "results.tsv")
        task.reportPaths.put(":one", shared.path)
        task.failureLogPaths.put(":two", shared.path)
        assertRejected(task, "distinct")
    }

    @Test
    fun hardLinkedReportsDoNotCountAsIndependentInputs() {
        val task = aggregate()
        val first = File(dir, "first.tsv").apply { writeText("") }
        val second = Files.createLink(File(dir, "second.tsv").toPath(), first.toPath())
        task.reportPaths.set(mapOf(":one" to first.path, ":two" to second.toString()))
        assertRejected(task, "distinct report destinations")
    }

    @Test
    fun aggregateOutputsCannotAliasInputsEvenThroughHardLinks() {
        val task = aggregate()
        val alias = Files.createLink(File(dir, "catalog.tsv").toPath(), task.report.get().asFile.toPath())
        task.catalogFiles.from(alias.toFile())
        assertRejected(task, "aggregate outputs")
        task.catalogFiles.setFrom(emptyList<File>())
        task.reportFiles.from(task.taskReport)
        assertRejected(task, "aggregate outputs")
    }

    @Test
    fun aggregateReportAndTaskIndexCannotOverwriteEachOther() {
        val task = aggregate()
        val index = task.taskReport.get().asFile
        task.taskReport.set(task.report)
        val error = assertThrows(GradleException::class.java) { task.aggregate() }
        assertTrue("aggregate outputs" in error.message.orEmpty())
        assertEquals("last report", task.report.get().asFile.readText())
        assertEquals("last tasks", index.readText())
    }

    @Test
    fun missingFailureLogConfigurationDoesNotHideCurrentReports() {
        val task = aggregate()
        // A task registered by an earlier plugin can supply no failure-log paths.
        task.failureLogPaths.set(null as Map<String, String>?)
        assertFalse(task.failureLogPaths.isPresent)
        val source = File(dir, "empty.tsv").apply { writeText("") }
        task.reportPaths.put(":empty", source.path)
        task.current.put(":empty", true)
        task.aggregate()
        assertEquals("", task.report.get().asFile.readText())
        val row = task.taskReport.get().asFile.readLines().drop(1).single().split('\t')
        assertEquals(listOf(":empty", "true"), row.take(2))
    }

    @Test
    fun skippedTasksDoNotNeedToHaveCreatedTheirOwnFiles() {
        val task = aggregate()
        val missing = File(dir, "no-report.tsv")
        task.reportPaths.put(":skipped", missing.path)
        task.reasonPaths.put(":skipped", File(dir, "no-reason.txt").path)
        task.current.put(":skipped", false)
        task.aggregate()
        assertEquals("", task.report.get().asFile.readText())
        assertTrue(task.taskReport.get().asFile.readLines().last().startsWith(":skipped\tfalse\t"))
        assertFalse(missing.exists())
    }

    @Test
    fun reportsWithIdenticalContentsButIndependentPathsAreAccepted() {
        val task = aggregate()
        for (name in listOf(":one", ":two")) {
            val report = File(dir, name.drop(1) + ".tsv").apply { writeText("") }
            task.reportPaths.put(name, report.path)
            task.current.put(name, false)
        }
        task.aggregate()
        assertEquals("", task.report.get().asFile.readText())
        assertEquals(listOf(":one", ":two"), task.taskReport.get().asFile.readLines().drop(1).map { it.substringBefore('\t') })
    }
}
