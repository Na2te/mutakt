package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class VerdictVerificationTest {
    private val mutant = Mutant("#0", "NegateComparison", "A.kt", 1, 1)
    private val pass = RunResult.Finished(1, 0)
    private val failure = RunResult.Finished(0, 1, listOf("test A"))

    @Test
    fun `an intermittent failure does not kill a mutant`(@TempDir dir: File) {
        var runs = 0
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ -> if (id != NO_MUTANT && runs++ == 0) failure else pass })
            .run(listOf(mutant), report)
        assertEquals(Status.UNSTABLE, MutationReport.read(report).single().status)
        assertEquals(2, runs)
    }

    @Test
    fun `a repeat that fails in a different test is inconclusive`(@TempDir dir: File) {
        var runs = 0
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ -> when {
            id == NO_MUTANT -> pass
            runs++ == 0 -> failure
            else -> failure.copy(failedTests = listOf("test B"))
        } }).run(listOf(mutant), report)
        assertEquals(Status.UNSTABLE, MutationReport.read(report).single().status)
    }

    @ParameterizedTest
    @ValueSource(ints = [2, 3])
    fun `a failing control that recovers still prevents a confirmed kill`(failedControl: Int, @TempDir dir: File) {
        var controls = 0
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ -> if (id != NO_MUTANT || ++controls == failedControl) failure else pass })
            .run(listOf(mutant), report)
        assertEquals(Status.UNSTABLE, MutationReport.read(report).single().status)
    }

    @Test
    fun `a crashing verification repeat keeps its diagnostic reference`(@TempDir dir: File) {
        var runs = 0
        val report = File(dir, "report.tsv")
        MutationRunner(
            runTests = { id, _ -> when {
                id == NO_MUTANT -> pass
                runs++ == 0 -> failure
                else -> RunResult.Crashed(19)
            } },
            testsRunningWhenInterrupted = { listOf("crash output: crash.log") },
        ).run(listOf(mutant), report)
        val result = MutationReport.read(report).single()
        assertEquals(Status.UNSTABLE, result.status)
        assertTrue("crash output: crash.log" in result.killedBy)
    }

    @Test
    fun `unexplained exits are reported with their code and never counted as test kills`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ -> if (id == NO_MUTANT) pass else RunResult.Crashed(137) })
            .run(listOf(mutant), report)
        val result = MutationReport.read(report).single()
        assertEquals(Status.CRASHED, result.status)
        assertTrue(result.killedBy.any { "137" in it && "unconfirmed" in it })
    }

    @Test
    fun `failure verification runs alone and checks the original before and after`(@TempDir dir: File) {
        val active = AtomicInteger()
        val counts = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        MutationRunner({ id, _ ->
            counts += id to active.incrementAndGet()
            try { Thread.sleep(15); if (id == NO_MUTANT) pass else failure }
            finally { active.decrementAndGet() }
        }, maxParallelForks = 2).run(listOf(mutant, mutant.copy(id = "#1")), File(dir, "report.tsv"))
        assertEquals(5, counts.count { it.first == NO_MUTANT })
        assertTrue(counts.filter { it.first == NO_MUTANT }.all { it.second == 1 })
        for (id in listOf("#0", "#1")) {
            val repeatedIndex = counts.indexOfLast { it.first == id }
            assertEquals(NO_MUTANT, counts[repeatedIndex - 1].first)
            assertEquals(NO_MUTANT, counts[repeatedIndex + 1].first)
            assertEquals(1, counts[repeatedIndex].second)
        }
        assertEquals(listOf(Status.KILLED, Status.KILLED), MutationReport.read(File(dir, "report.tsv")).map { it.status })
    }
}
