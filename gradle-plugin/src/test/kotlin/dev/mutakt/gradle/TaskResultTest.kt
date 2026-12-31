package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TaskResultTest {
    @TempDir lateinit var dir: File
    private val report get() = File(dir, "report.tsv")
    private val reason get() = File(dir, "not-judged.txt")
    private val first = ":#0\tOp\tA.kt\t1\t1"
    private val second = ":#1\tOp\tA.kt\t1\t2"
    private val killed = ":#0\tOp\tA.kt\t1\tKILLED\t1"

    private fun read(vararg points: String) =
        readTaskResult(":mutate", TaskCatalog.parse(listOf(CATALOG_HEADER, *points)), report, reason)

    private fun rejects(message: String, vararg points: String) {
        val failure = assertThrows(GradleException::class.java) { read(*points) }
        assertTrue(message in failure.message!!, failure.message)
    }

    @Test
    fun `a completed run requires every verdict and no reason`() {
        val survived = ":#1\tOp\tA.kt\t1\tSURVIVED\t2"
        report.writeText("\n$killed\n \t\n$survived\n")
        val result = read(first, second)
        assertEquals("completed", result.status)
        assertEquals(listOf(killed.split('\t'), survived.split('\t')), result.rows)
        assertNull(result.reason)

        reason.writeText("test task skipped")
        rejects("both mutation verdicts and a not-judged reason", first, second)
        report.writeText(killed)
        rejects("both mutation verdicts and a not-judged reason", first, second)
    }

    @Test
    fun `a successful exit cannot hide missing or duplicate verdicts`() {
        rejects("missing mutation report", first)
        report.writeText("")
        rejects("judged 0 of 1 mutant and stopped", first)
        report.writeText("\n$killed\n\n")
        rejects("judged 1 of 2 mutants and stopped", first, second)
        report.appendText(killed)
        rejects("duplicate report row", first, second)
    }

    @Test
    fun `a skipped run requires a report and a nonblank explanation`() {
        reason.writeText("test task was skipped")
        rejects("missing mutation report", first)
        report.writeText("")
        val result = read(first)
        assertEquals("not_judged", result.status)
        assertEquals("test task was skipped", result.reason)
        assertTrue(result.rows.isEmpty())
        reason.writeText(" \t\n")
        rejects("empty not-judged reason", first)
    }

    @Test
    fun `a project with no mutation points needs no explanation`() {
        report.writeText("")
        assertEquals("not_judged", read().status)
        assertEquals("not_judged", readTaskResult(":mutate", null, report, reason).status)
    }
}
