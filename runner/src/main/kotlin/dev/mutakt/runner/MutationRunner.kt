package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.NO_MUTANT
import dev.mutakt.runtime.activeMutant
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Exit code that asks the caller to start a fresh JVM and resume from the report. */
const val EXIT_RESTART = 3

/**
 * Runs [runTests] once per mutant and appends each verdict to [report] as it goes.
 *
 * A mutant that never finishes (an infinite loop, say) leaves a thread that cannot be stopped,
 * so the runner records it as [Status.TIMED_OUT] and returns [EXIT_RESTART]; mutants already
 * in the report are skipped on the next run.
 */
class MutationRunner(
    private val runTests: () -> Boolean,
    private val timeoutFloorMillis: Long = 5_000,
) {
    fun run(mutants: List<Mutant>, report: File): Int {
        val done = MutationReport.read(report).mapTo(HashSet()) { it.id }

        activeMutant = NO_MUTANT
        val start = System.nanoTime()
        check(runTests()) { "mutakt: tests fail without any mutant; fix them before mutation testing" }
        val timeoutMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) * 3 + timeoutFloorMillis

        val executor = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        try {
            for (mutant in mutants.filter { it.id !in done }) {
                activeMutant = mutant.id
                val status = try {
                    if (executor.submit(runTests).get(timeoutMillis, TimeUnit.MILLISECONDS)) Status.SURVIVED else Status.KILLED
                } catch (_: TimeoutException) {
                    Status.TIMED_OUT
                }
                MutationReport.append(report, mutant, status)
                if (status == Status.TIMED_OUT) return EXIT_RESTART
            }
        } finally {
            activeMutant = NO_MUTANT
            executor.shutdown()
        }
        return 0
    }
}
