package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 변이체마다 테스트를 돌리고 판정을 하나씩 결과 파일에 덧붙임.
 *
 * 변이체 실행은 [maxParallelForks]개까지 동시에 돌 수 있음. 판정은 끝난 순서와 상관없이 목록 순서대로 적음.
 *
 * @param runTests 변이체 하나를 켜고 테스트를 한 번 돌림. 두 번째 인자는 시간 제한(밀리초)이고 `null`이면 제한이 없음.
 *   2 이상의 [maxParallelForks]이면 여러 스레드에서 동시에 불림.
 * @param timeoutFloorMillis 시간 제한에 늘 더하는 여유. 기준 실행이 아주 짧을 때 제한이 너무 빡빡해지지 않게 함.
 * @param maxParallelForks 동시에 돌릴 변이체 실행 수. 기준 실행은 늘 혼자 돎.
 */
class MutationRunner(
    private val runTests: (mutant: String, timeoutMillis: Long?) -> RunResult,
    private val timeoutFloorMillis: Long = 5_000,
    private val maxParallelForks: Int = 1,
) {
    init {
        require(maxParallelForks >= 1) { "mutakt: maxParallelForks must be at least 1, but was $maxParallelForks" }
    }

    fun run(mutants: List<Mutant>, report: File) {
        if (mutants.isEmpty()) return

        // 변이체 없이 한 번 돌려 통과하는지 보고, 걸린 시간으로 시간 제한을 정함.
        // 여기서 실패하는 테스트는 모든 변이체를 잡은 것처럼 보이게 만들어 결과가 무의미해짐. 성공한 테스트가 없으면
        // (전부 건너뜀·@Disabled·중단) 어떤 변이체도 잡을 수 없어 모두 살아남은 것처럼 보임.
        val start = System.nanoTime()
        val baseline = runTests(NO_MUTANT, null)
        check(baseline !is RunResult.Crashed) {
            "mutakt: the test JVM ended without reporting results even without any mutant; " +
                "a test may call System.exit, or the JVM could not start"
        }
        check(baseline is RunResult.Finished)
        check(baseline.failed == 0L) { "mutakt: tests fail without any mutant; fix them before mutation testing" }
        check(baseline.succeeded > 0L) {
            "mutakt: no test passed without any mutant (all skipped, disabled or aborted), so no mutant can be killed"
        }
        val timeoutMillis = timeoutFor(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))

        val executor = Executors.newFixedThreadPool(maxParallelForks)
        try {
            val statuses = mutants.map { mutant -> executor.submit(Callable { judge(runTests(mutant.id, timeoutMillis)) }) }
            mutants.zip(statuses).forEach { (mutant, status) -> MutationReport.append(report, mutant, status.get()) }
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * 변이체 실행 한 번의 시간 제한. 기준 실행 시간의 3배에 여유를 더함.
     *
     * 병렬로 돌면 실행끼리 CPU를 나눠 써서 혼자 돈 기준 실행보다 느려짐. 잘못된 시간 초과를 막으려고 병렬 수만큼 더
     * 늘림. 대신 정말 끝나지 않는 변이체는 그만큼 늦게 판정됨.
     */
    internal fun timeoutFor(baselineMillis: Long): Long = baselineMillis * 3 * maxParallelForks + timeoutFloorMillis

    private fun judge(run: RunResult): Status = when (run) {
        // 변이체 때문에 테스트가 건너뛰어지기만 하면 실패가 아니므로 놓친 것으로 셈.
        is RunResult.Finished -> if (run.failed > 0) Status.KILLED else Status.SURVIVED
        RunResult.TimedOut -> Status.TIMED_OUT
        // 변이 때문에 테스트 JVM이 결과 없이 끝남. 동작이 달라진 것이라 잡은 것으로 셈.
        is RunResult.Crashed -> Status.KILLED
    }
}
