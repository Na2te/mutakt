package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class MutationRunnerTest {
    private val mutants = (0..3).map { Mutant("#$it", "NegateComparison", "A.kt", it + 1) }
    private val passing = RunResult.Finished(succeeded = 2, failed = 0)
    private val failing = RunResult.Finished(succeeded = 1, failed = 1)

    @Test
    fun `tests that fail under a mutant kill it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")

        MutationRunner(runTests = { mutant, _ -> if (mutant == "#1") failing else passing }).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
    }

    @Test
    fun `runs that time out or end without results are judged and the rest still run`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val timeouts = mutableMapOf<String, Long?>()
        val runTests = { mutant: String, timeoutMillis: Long? ->
            timeouts[mutant] = timeoutMillis
            when (mutant) {
                "#1" -> RunResult.TimedOut
                "#2" -> RunResult.Crashed(exitCode = 0)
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

    @Test
    fun `parallel runs overlap but the report keeps the catalog order`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val running = AtomicInteger()
        val mostAtOnce = AtomicInteger()
        val runTests = { mutant: String, _: Long? ->
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            // 앞 변이체일수록 오래 걸려 뒤 변이체가 먼저 끝남.
            Thread.sleep(if (mutant == NO_MUTANT) 0 else 200 - mutant.removePrefix("#").toLong() * 50)
            running.decrementAndGet()
            if (mutant == "#1") failing else passing
        }

        MutationRunner(runTests, maxParallelForks = 2).run(mutants, report)

        assertEquals(listOf("#0", "#1", "#2", "#3"), MutationReport.read(report).map { it.id })
        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(2, mostAtOnce.get())
    }

    @Test
    fun `the time limit grows with the number of parallel runs`() {
        val runTests = { _: String, _: Long? -> passing }

        assertEquals(4_000L, MutationRunner(runTests, timeoutFloorMillis = 1_000).timeoutFor(baselineMillis = 1_000))
        assertEquals(
            13_000L,
            MutationRunner(runTests, timeoutFloorMillis = 1_000, maxParallelForks = 4).timeoutFor(baselineMillis = 1_000),
        )
    }

    @Test
    fun `fewer than one parallel run is rejected`() {
        assertThrows<IllegalArgumentException> { MutationRunner({ _, _ -> passing }, maxParallelForks = 0) }
    }
}
