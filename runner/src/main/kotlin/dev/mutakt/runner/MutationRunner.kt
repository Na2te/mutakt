package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import dev.mutakt.runtime.NO_MUTANT
import dev.mutakt.runtime.activeMutant
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 러너의 종료 코드. 호출한 쪽에 JVM을 새로 띄워 결과 파일 다음부터 이어 달라는 뜻임. */
const val EXIT_RESTART = 3

/** 테스트를 한 번 다 돌린 결과. 건너뛰거나 중단된 테스트는 어느 쪽에도 세지 않음. */
data class TestRun(val succeeded: Long, val failed: Long)

/**
 * 변이체마다 `activeMutant`를 바꿔 [runTests]를 돌리고, 판정을 하나씩 결과 파일에 덧붙임.
 *
 * 끝나지 않는 변이체(무한 루프 등)를 돌던 스레드는 자바에서 강제로 멈출 수 없음. 그래서 시간 초과가 나면
 * 그 변이체를 `TIMED_OUT`으로 적고 [EXIT_RESTART]를 돌려줌. 새 JVM에서 다시 부르면 결과 파일에 있는
 * 변이체는 건너뜀.
 *
 * @param runTests 테스트를 한 번 다 돌리고 성공·실패한 수를 돌려줌.
 * @param timeoutFloorMillis 시간 제한에 늘 더하는 여유. 기준 실행이 아주 짧을 때 제한이 너무 빡빡해지지 않게 함.
 */
class MutationRunner(
    private val runTests: () -> TestRun,
    private val timeoutFloorMillis: Long = 5_000,
) {
    /** 남은 변이체를 다 돌리면 0, 시간 초과로 멈추면 [EXIT_RESTART]. */
    fun run(mutants: List<Mutant>, report: File): Int {
        val done = MutationReport.read(report).mapTo(HashSet()) { it.id }
        val pending = mutants.filter { it.id !in done }
        // 변이 대상이 없는 모듈이거나, 마지막 변이체가 시간 초과로 끝나 다시 불린 경우임.
        if (pending.isEmpty()) return 0

        // 변이체 없이 한 번 돌려 통과하는지 보고, 걸린 시간으로 시간 제한을 정함.
        // 여기서 실패하는 테스트는 모든 변이체를 잡은 것처럼 보이게 만들어 결과가 무의미해짐. 성공한 테스트가 없으면
        // (전부 건너뜀·@Disabled·중단) 어떤 변이체도 잡을 수 없어 모두 살아남은 것처럼 보임.
        activeMutant = NO_MUTANT
        val start = System.nanoTime()
        val baseline = runTests()
        check(baseline.failed == 0L) { "mutakt: tests fail without any mutant; fix them before mutation testing" }
        check(baseline.succeeded > 0L) {
            "mutakt: no test passed without any mutant (all skipped, disabled or aborted), so no mutant can be killed"
        }
        val timeoutMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) * 3 + timeoutFloorMillis

        // 테스트를 다른 스레드에서 돌려야 시간 제한을 걸 수 있음. 데몬 스레드라 멈춘 스레드가 JVM 종료를 막지 않음.
        val executor = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        try {
            for (mutant in pending) {
                activeMutant = mutant.id
                val status = try {
                    // 변이체 때문에 테스트가 건너뛰어지기만 하면 실패가 아니므로 놓친 것으로 셈.
                    val run = executor.submit(runTests).get(timeoutMillis, TimeUnit.MILLISECONDS)
                    if (run.failed > 0) Status.KILLED else Status.SURVIVED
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
