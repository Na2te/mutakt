package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RecordingLogger : Logger by Logging.getLogger(RecordingLogger::class.java) {
    val lines = mutableListOf<String>()
    override fun lifecycle(message: String) { lines += message }
    override fun warn(message: String) { lines += message }
}

class ReportTasksTest {
    abstract class Aggregate : MutateAggregateTask() {
        val output = RecordingLogger()
        override fun getLogger(): Logger = output
    }

    abstract class Summary : MutateSummaryTask() {
        val output = RecordingLogger()
        override fun getLogger(): Logger = output
    }

    @TempDir lateinit var dir: File
    private val source get() = File(dir, "src/A.kt").path
    private val catalog get() = File(dir, "mutants.tsv")
    private val report get() = File(dir, "report.tsv")

    private fun writeReport(vararg verdicts: String, count: Int = verdicts.size) {
        catalog.writeText(CATALOG_HEADER + "\n")
        repeat(count) { catalog.appendText(":lib#$it\tOp\t$source\t1\t${it + 1}\n") }
        report.writeText("")
        verdicts.forEachIndexed { index, verdict ->
            report.appendText(":lib#$index\tOp\t$source\t1\t$verdict\t${index + 1}\n")
        }
    }

    private fun aggregate(): Aggregate {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        return project.tasks.register("aggregate", Aggregate::class.java).get().apply {
            report.set(File(dir, "out/aggregate.tsv"))
            taskReport.set(File(dir, "out/tasks.tsv"))
            reportPaths.put(":lib:mutate", this@ReportTasksTest.report.path)
            reportFiles.from(this@ReportTasksTest.report)
            catalogPaths.put(":lib:mutate", catalog.path)
            catalogFiles.from(catalog)
            current.put(":lib:mutate", true)
        }
    }

    @Test
    fun `aggregation counts timeouts once and withholds scores for unresolved or missing results`() {
        val task = aggregate()
        val out = task.report.get().asFile
        task.unsupportedProjects.add(":native")
        writeReport("KILLED", "TIMED_OUT", "SURVIVED")
        task.aggregate()
        assertEquals(report.readText(), out.readText())
        assertEquals(listOf(
            "mutakt: aggregate 3 unique mutants, 0 unjudged, 0 unresolved, 0 skipped tasks, score 66%",
            "mutakt: aggregate scope excludes unsupported project :native",
            "mutakt: aggregate report at " + out.toURI(),
        ), task.output.lines)
        writeReport("SURVIVED")
        task.aggregate()
        assertTrue(task.output.lines.any { it.endsWith("0 skipped tasks, score 0%") })
        writeReport("CRASHED", "UNSTABLE")
        task.aggregate()
        assertTrue(task.output.lines.any { "0 unjudged, 2 unresolved, 0 skipped tasks, score unavailable" in it })
        writeReport("KILLED", count = 2)
        task.aggregate()
        assertTrue(task.output.lines.any { "1 unjudged, 0 unresolved, 0 skipped tasks, score unavailable" in it })
    }

    @Test
    fun `a skipped task contributes its catalog but never its old verdicts`() {
        val task = aggregate()
        writeReport("KILLED")
        task.current.put(":other:mutate", false)
        task.reportPaths.put(":other:mutate", File(dir, "absent.tsv").path)
        task.catalogPaths.put(":other:mutate", catalog.path)
        task.aggregate()
        assertTrue(task.output.lines.first().endsWith("0 unjudged, 0 unresolved, 1 skipped tasks, score unavailable"))
        val rows = task.taskReport.get().asFile.readLines()
        assertTrue(rows[1].startsWith(":lib:mutate\ttrue\t"))
        assertTrue(rows[2].startsWith(":other:mutate\tfalse\t"))
        assertTrue("previous report excluded" in rows[2])
        task.current.put(":lib:mutate", false)
        task.aggregate()
        assertEquals("", task.report.get().asFile.readText())
        task.current.put(":other:mutate", true)
        val error = assertThrows<GradleException> { task.aggregate() }
        assertTrue("current report is missing for :other:mutate" in error.message.orEmpty())
    }

    @Test
    fun `even an unselected catalog must agree with the current source position`() {
        val task = aggregate()
        writeReport("KILLED")
        val conflicting = File(dir, "other.tsv").apply { writeText(catalog.readText().replace("A.kt", "B.kt")) }
        task.reportPaths.put(":other:mutate", File(dir, "unused.tsv").path)
        task.catalogPaths.put(":other:mutate", conflicting.path)
        task.current.put(":other:mutate", false)
        val error = assertThrows<GradleException> { task.aggregate() }
        assertTrue("catalog identity conflict" in error.message.orEmpty())
    }

    @Test
    fun `neither aggregate destination can replace an input or the other output`() {
        val task = aggregate()
        writeReport("SURVIVED")
        val original = report.readText()
        val out = File(dir, "out.tsv")
        for ((target, metadata) in listOf(report to out, out to report, out to out)) {
            task.report.set(target)
            task.taskReport.set(metadata)
            val error = assertThrows<GradleException> { task.aggregate() }
            assertTrue("must not overwrite" in error.message.orEmpty())
            assertEquals(original, report.readText())
        }
    }

    private fun summary(): Summary {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        return project.tasks.register("summary", Summary::class.java).get().apply {
            projectDir.set(dir)
            report.set(this@ReportTasksTest.report)
            catalog.set(this@ReportTasksTest.catalog)
            notJudged.set(File(dir, "reason.txt"))
            runMetadata.set(File(dir, "run.tsv"))
            failureLog.set(File(dir, "failures.tsv"))
        }
    }

    @Test
    fun `summary separates each verdict and reports settings for a completed parallel run`() {
        val task = summary()
        val failures = task.failureLog.get().asFile.apply { createNewFile() }
        task.runMetadata.get().asFile.writeText(
            "key\tvalue\nstatus\tcompleted\nfailure_log\tfailures.tsv\neffective_parallel_runs\t2\nunapplied_test_settings\tfilter\n",
        )
        writeReport("SURVIVED", "TIMED_OUT", "UNSTABLE", "CRASHED")
        task.summarize()
        val lines = task.output.lines
        assertEquals("mutakt: 4 mutants, 1 survived, 1 timed out (counted as killed), 2 unresolved, score unavailable", lines.first())
        assertTrue("  survived  src/A.kt:1:1  Op" in lines)
        assertTrue("  timed out  src/A.kt:1:2  Op" in lines)
        assertTrue("  unstable  src/A.kt:1:3  Op" in lines)
        assertTrue("  crashed  src/A.kt:1:4  Op" in lines)
        assertTrue("mutakt: report at " + report.toURI() in lines)
        assertTrue("mutakt: assertion failure log at " + failures.toURI() in lines)
        assertTrue(lines.any { "omit these Gradle test settings: filter" in it })
        assertTrue(lines.any { "up to 2 concurrent mutation runs" in it })
        assertTrue(lines.any { "catalog coverage only" in it })
        lines.clear()
        task.runMetadata.get().asFile.writeText(
            "key\tvalue\nstatus\tcompleted\nfailure_log\tnone\neffective_parallel_runs\t1\nunapplied_test_settings\tnone\n",
        )
        writeReport("KILLED")
        task.summarize()
        assertTrue(lines.first().endsWith("score 100%"))
        assertFalse(lines.any { "assertion failure log" in it || "omit these" in it || "concurrent mutation" in it })
    }

    @Test
    fun `the summary labels partial mutations once and only when the run recorded them`() {
        val task = summary()
        task.scopeModule.set(":lib")
        writeReport("SURVIVED", "SURVIVED")
        val (scope, manifest) = scopeFiles(catalog)
        val hash = contentHash(catalog)
        scope.writeText(
            "kind\tfile\tline\tname\tdetail\nformat\t-\t-\t1\t-\nmodule\t-\t-\t:lib\t-\n" +
                "catalog_sha256\t-\t-\t$hash\t-\noperator\t-\t-\tOp\t-\npartial\tA.kt\t1\t:lib#0\tfirst;column=1\n",
        )
        manifest.writeText("catalog\t$hash\nscope\t${contentHash(scope)}\n")
        fun summaryRows(partial: Int): List<String> {
            task.output.lines.clear()
            task.runMetadata.get().asFile.writeText("key\tvalue\npartial_mutants\t$partial\n")
            task.summarize()
            return task.output.lines.filter { it.startsWith("  ") }
        }
        val ordinary = "  survived  src/A.kt:1:2  Op"
        assertEquals(listOf("  partial SURVIVED  src/A.kt:1:1  Op  :lib#0", ordinary), summaryRows(1))
        assertEquals(listOf("  survived  src/A.kt:1:1  Op", ordinary), summaryRows(0))
    }

    @Test
    fun `unjudged reports show scope without parallel warnings and invalid reports withhold the score`() {
        val task = summary()
        writeReport(count = 1)
        task.runMetadata.get().asFile.writeText("key\tvalue\nstatus\tnot_judged\neffective_parallel_runs\t3\n")
        task.notJudged.get().asFile.writeText("disabled")
        task.summarize()
        val lines = task.output.lines
        assertTrue("mutakt: disabled" in lines)
        assertTrue(lines.any { "catalog coverage only" in it })
        assertFalse(lines.any { "concurrent mutation" in it || "score" in it })
        lines.clear()
        writeReport("SURVIVED")
        report.writeText(report.readText().replace("A.kt", "B.kt"))
        task.summarize()
        assertTrue("score unavailable" in lines.first())
        assertFalse(lines.any { it.startsWith("  survived") })
    }
}
