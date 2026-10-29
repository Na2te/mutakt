package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutationRunnerTest {
    private val mutants = (0..3).map { Mutant(it.toLong(), "NegateComparison", "A.kt", it + 1) }
    private val passing = RunResult.Finished(succeeded = 2, failed = 0)
    private val failing = RunResult.Finished(succeeded = 1, failed = 1)

    @Test
    fun `tests that fail under a mutant kill it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")

        MutationRunner(runTests = { mutant, _ -> if (mutant == 1L) failing else passing }).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
    }

    @Test
    fun `runs that time out or end without results are judged and the rest still run`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val timeouts = mutableMapOf<Long, Long?>()
        val runTests = { mutant: Long, timeoutMillis: Long? ->
            timeouts[mutant] = timeoutMillis
            when (mutant) {
                1L -> RunResult.TimedOut
                2L -> RunResult.Crashed(exitCode = 0)
                else -> passing
            }
        }

        MutationRunner(runTests).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.TIMED_OUT, Status.KILLED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        // 기준 실행에는 시간 제한이 없고, 변이체 실행에는 있음.
        assertEquals(null, timeouts[NO_MUTANT])
        assertTrue(mutants.all { timeouts[it.id] != null }, timeouts.toString())
    }

    @Test
    fun `a suite where no test passes stops before judging mutants`(@TempDir dir: File) {
        val skippedOnly = MutationRunner(runTests = { _, _ -> RunResult.Finished(succeeded = 0, failed = 0) })

        val error = assertThrows<IllegalStateException> { skippedOnly.run(mutants, File(dir, "report.tsv")) }

        assertTrue("no test passed" in error.message!!, error.message)
    }

    @Test
    fun `a suite that ends the JVM stops before judging mutants`(@TempDir dir: File) {
        val exiting = MutationRunner(runTests = { _, _ -> RunResult.Crashed(exitCode = 0) })

        val error = assertThrows<IllegalStateException> { exiting.run(mutants, File(dir, "report.tsv")) }

        assertTrue("System.exit" in error.message!!, error.message)
    }

    @Test
    fun `no mutants means no test run and no report`(@TempDir dir: File) {
        var runs = 0
        val report = File(dir, "report.tsv")

        MutationRunner(runTests = { _, _ -> runs++; passing }).run(emptyList(), report)

        assertEquals(0, runs)
        assertFalse(report.exists())
    }
}
