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

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `a result that alternates between runs kills with one repeat but not with two`(repeats: Int, @TempDir dir: File) {
        // Run 0 is the baseline. Odd runs fail and even runs pass, so every mutant run fails and every control run passes
        // as long as the runs are laid out control, mutant, control, mutant, control.
        var runs = 0
        val report = File(dir, "report.tsv")
        MutationRunner({ _, _ -> if (runs++ % 2 == 1) failure else pass }, failureRepeats = repeats).run(listOf(mutant), report)
        val expected = if (repeats == 1) Status.KILLED else Status.UNSTABLE
        assertEquals(expected, MutationReport.read(report).single().status)
    }

    @Test
    fun `every repeat must reproduce the first failure`(@TempDir dir: File) {
        for ((results, expected) in listOf(
            listOf(failure, failure, failure, failure) to Status.KILLED,
            listOf(failure, failure, failure, pass) to Status.UNSTABLE,
        )) {
            var mutantRuns = 0
            var controls = 0
            val report = File(dir, "report-$expected.tsv")
            MutationRunner({ id, _ ->
                if (id == NO_MUTANT) { controls++; pass } else results[mutantRuns++]
            }, failureRepeats = 3).run(listOf(mutant), report)
            assertEquals(expected, MutationReport.read(report).single().status)
            assertEquals(4, mutantRuns) // the first run and three repeats
            assertEquals(3, controls) // baseline, before, after
        }
    }

    @Test
    fun `repeats stop at the first mismatch and the control after still runs`(@TempDir dir: File) {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ ->
            order += id
            if (id != NO_MUTANT && order.count { it == id } == 1) failure else pass
        }, failureRepeats = 3).run(listOf(mutant), report)
        assertEquals(Status.UNSTABLE, MutationReport.read(report).single().status)
        // The first mutant run fails, the first repeat passes and ends the repeats, then the control after runs.
        assertEquals(listOf(NO_MUTANT, "#0", NO_MUTANT, "#0", NO_MUTANT), order.toList())
    }

    @Test
    fun `repeats run alone and back to back between two controls`(@TempDir dir: File) {
        val active = AtomicInteger()
        val counts = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        MutationRunner({ id, _ ->
            counts += id to active.incrementAndGet()
            try { Thread.sleep(15); if (id == NO_MUTANT) pass else failure }
            finally { active.decrementAndGet() }
        }, maxParallelForks = 2, failureRepeats = 2).run(listOf(mutant, mutant.copy(id = "#1")), File(dir, "report.tsv"))
        for (id in listOf("#0", "#1")) {
            val repeats = counts.indices.filter { counts[it].first == id }.takeLast(2)
            assertEquals(repeats[0] + 1, repeats[1])
            assertEquals(NO_MUTANT, counts[repeats[0] - 1].first)
            assertEquals(NO_MUTANT, counts[repeats[1] + 1].first)
            assertEquals(listOf(1, 1), repeats.map { counts[it].second })
            assertEquals(1, counts[repeats[0] - 1].second)
            assertEquals(1, counts[repeats[1] + 1].second)
        }
        assertEquals(listOf(Status.KILLED, Status.KILLED), MutationReport.read(File(dir, "report.tsv")).map { it.status })
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 6])
    fun `failureRepeats outside 1 to 5 is rejected`(repeats: Int) {
        assertThrows(IllegalArgumentException::class.java) { MutationRunner({ _, _ -> pass }, failureRepeats = repeats) }
    }
}
