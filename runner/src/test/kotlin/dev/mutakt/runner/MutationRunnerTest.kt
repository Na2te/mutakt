package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.activeMutant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutationRunnerTest {
    private val mutants = (0..3).map { Mutant(it.toLong(), "NegateComparison", "A.kt", it + 1) }

    @Test
    fun `tests that fail under a mutant kill it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val exit = MutationRunner(runTests = { activeMutant != 1L }).run(mutants, report)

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
            activeMutant != 0L
        }

        assertEquals(EXIT_RESTART, MutationRunner(runTests, timeoutFloorMillis = 200).run(mutants, report))
        assertEquals(0, MutationRunner(runTests, timeoutFloorMillis = 200).run(mutants, report))
        assertEquals(
            listOf(Status.KILLED, Status.SURVIVED, Status.TIMED_OUT, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
    }
}
