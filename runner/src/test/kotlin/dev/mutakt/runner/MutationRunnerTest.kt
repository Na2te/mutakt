package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.activeMutant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutationRunnerTest {
    private val mutants = (0..3).map { Mutant(it.toLong(), "NegateComparison", "A.kt", it + 1) }
    private val passing = TestRun(succeeded = 2, failed = 0)
    private val failing = TestRun(succeeded = 1, failed = 1)

    @Test
    fun `tests that fail under a mutant kill it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val exit = MutationRunner(runTests = { if (activeMutant == 1L) failing else passing }).run(mutants, report)

        assertEquals(0, exit)
        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
    }

    @Test
    fun `a hanging mutant stops the run and the next run resumes after it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val runTests = {
            if (activeMutant == 2L) Thread.sleep(Long.MAX_VALUE)
            if (activeMutant == 0L) failing else passing
        }

        assertEquals(EXIT_RESTART, MutationRunner(runTests, timeoutFloorMillis = 200).run(mutants, report))
        assertEquals(0, MutationRunner(runTests, timeoutFloorMillis = 200).run(mutants, report))
        assertEquals(
            listOf(Status.KILLED, Status.SURVIVED, Status.TIMED_OUT, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
    }

    @Test
    fun `a suite where no test passes stops before judging mutants`(@TempDir dir: File) {
        val skippedOnly = MutationRunner(runTests = { TestRun(succeeded = 0, failed = 0) })

        val error = assertThrows<IllegalStateException> { skippedOnly.run(mutants, File(dir, "report.tsv")) }

        assertTrue("no test passed" in error.message!!, error.message)
    }

    @Test
    fun `no mutants means no test run and no report`(@TempDir dir: File) {
        var runs = 0
        val report = File(dir, "report.tsv")

        val exit = MutationRunner(runTests = { runs++; passing }).run(emptyList(), report)

        assertEquals(0, exit)
        assertEquals(0, runs)
        assertFalse(report.exists())
    }
}
