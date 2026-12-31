package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.write
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal const val DEFAULT_TIMEOUT_FLOOR_MILLIS = 5_000L
private const val CONTROL_RETRY_FACTOR = 3L

/** 시간 초과를 확인하는 반복 실행의 제한이 바로 앞 대조 실행 시간에 곱해 갖는 하한 배수. 조용한 PC에서는 2L이 더 커서 영향이 없음. */
private const val REPEAT_LIMIT_RATIO = 6L

/** 반복 실행의 제한이 바로 뒤 대조 실행 시간의 이만큼 이상이어야 그 라운드가 시간 초과를 확인함. */
private const val TIMEOUT_CONFIRM_RATIO = 4L

/** `TIMED_OUT`이 되려고 연달아 확인되어야 하는 라운드 수. 확인하지 못한 라운드는 한 번만 다시 돎. */
private const val TIMEOUT_CONFIRM_ROUNDS = 2

/**
 * 변이체마다 테스트를 돌리고 판정을 하나씩 결과 파일에 덧붙임.
 *
 * 변이체 실행은 [maxParallelForks]개까지 동시에 돌 수 있음. 판정은 끝난 순서와 상관없이 목록 순서대로 적음.
 *
 * @param runTests 변이체 하나를 켜고 테스트를 한 번 돌림. 두 번째 인자는 시간 제한(밀리초)이고 `null`이면 제한이 없음.
 *   2 이상의 [maxParallelForks]이면 여러 스레드에서 동시에 불림.
 * @param timeoutFloorMillis 시간 제한에 늘 더하는 여유. 기준 실행이 아주 짧을 때 제한이 너무 빡빡해지지 않게 함.
 * @param maxParallelForks 동시에 돌릴 변이체 실행 수. 기준 실행은 늘 혼자 돎.
 * @param testTimeoutMillis `test` 태스크의 시간 제한(밀리초). 기준 실행에는 [testMaxParallelForks]를 곱해 둠. `test`에서
 *   시간 초과로 끝나는 테스트를 여기서도 끝없이 기다리지 않음. `null`이면 `test`처럼 제한이 없음.
 * @param testFilterTimeoutMultiplier 필터가 제외하던 테스트까지 실행할 때 기준 실행의 제한에 곱하는 여유.
 * @param testMaxParallelForks `test` 태스크의 `maxParallelForks`. `test`가 이만큼의 JVM에 나눠 함께 돌리던 클래스를 기준
 *   실행은 JVM 하나에서 차례로 돌려 그만큼 오래 걸릴 수 있음.
 * @param progress 판정을 결과 파일에 하나 적을 때마다 지금까지 적은 수와 전체 수를 받음. 목록 순서대로 적어서 수는
 *   1부터 하나씩 커짐. [run]을 부른 스레드에서만 불림.
 * @param warn 판정을 멈추지 않고 알릴 경고를 받음. 변이체를 돌리는 스레드에서 불리지만 동시에 불리지는 않음.
 * @param stillRunning 실행 하나가 [heartbeatMillis]보다 오래 걸리면 그 간격마다 어떤 실행이 얼마나 돌았는지와 시간
 *   제한을 알리는 줄을 받음. 실행마다 띄우는 스레드에서 불려 동시에 불릴 수 있음.
 * @param heartbeatMillis [stillRunning]을 부르는 간격(밀리초). 이보다 빨리 끝나는 실행은 알리지 않음.
 * @param failureRepeats 실패한 변이체를 연달아 다시 돌리는 횟수(1~5). 모두 같은 실패여야 `KILLED`임. 2 이상이면 실행마다 결과가
 *   번갈아 바뀌는 테스트가 만드는 틀린 `KILLED`를 `UNSTABLE`로 잡음.
 * @param nanoTime 기준 실행과 [stillRunning]의 경과 시간을 재는 시계. 테스트가 가짜 시계를 넣어 기준 실행 시간과 heartbeat가
 *   벽시계·부하에 기대지 않게 함.
 * @param awaitHeartbeat 실행이 끝나기를 [heartbeatMillis] 동안 기다려 끝났으면 참. 테스트가 가짜 시계와 함께 바꿈.
 * @param beforeReport 판정을 결과 파일에 적기 직전마다 [run]을 부른 스레드에서 불림. 던지거나 돌아오지 않으면 그 판정은
 *   적지 않음. 러너는 여기서 잠금을 잃지 않았는지 봄([LockWatch]).
 * @param runControlTests 변이를 끈 채 대조 테스트를 실행함. 첫 인자는 실패 근거를 연결할 확인 대상 변이 번호임.
 */
class MutationRunner(
    private val runTests: (mutant: String, timeoutMillis: Long?) -> RunResult,
    private val timeoutFloorMillis: Long = DEFAULT_TIMEOUT_FLOOR_MILLIS,
    private val maxParallelForks: Int = 1,
    private val testTimeoutMillis: Long? = null,
    private val testMaxParallelForks: Int = 1,
    private val testFilterTimeoutMultiplier: Int = 1,
    private val progress: (judged: Int, total: Int) -> Unit = { _, _ -> },
    private val warn: (message: String) -> Unit = {},
    private val stillRunning: (message: String) -> Unit = {},
    private val heartbeatMillis: Long = 60_000,
    private val testsRunningWhenInterrupted: (String) -> List<String> = { emptyList() },
    private val failureRepeats: Int = 1,
    private val nanoTime: () -> Long = System::nanoTime,
    private val awaitHeartbeat: (finished: CountDownLatch, millis: Long) -> Boolean =
        { finished, millis -> finished.await(millis, TimeUnit.MILLISECONDS) },
    private val beforeReport: () -> Unit = {},
    private val runControlTests: (verifiedMutant: String, timeoutMillis: Long) -> RunResult =
        { _, limit -> runTests(NO_MUTANT, limit) },
) {
    init {
        require(maxParallelForks >= 1) { "mutakt: maxParallelForks must be at least 1, but was $maxParallelForks" }
        require(failureRepeats in 1..5) { "mutakt: failureRepeats must be between 1 and 5, but was $failureRepeats" }
        require(testMaxParallelForks >= 1 && testFilterTimeoutMultiplier >= 1)
        require(timeoutFloorMillis >= 0 && (testTimeoutMillis == null || testTimeoutMillis >= 0))
    }

    fun run(mutants: List<Mutant>, report: File) {
        if (mutants.isEmpty()) return

        // 변이체 없이 한 번 돌려 통과하는지 보고, 걸린 시간으로 시간 제한을 정함.
        // 여기서 실패하는 테스트는 모든 변이체를 잡은 것처럼 보이게 만들어 결과가 무의미해짐. 성공한 테스트가 없으면
        // (전부 건너뜀·@Disabled·중단) 어떤 변이체도 잡을 수 없어 모두 살아남은 것처럼 보임.
        val baselineTimeoutMillis = testTimeoutMillis?.let {
            cappedMultiply(cappedMultiply(it, testMaxParallelForks.toLong()), testFilterTimeoutMultiplier.toLong())
        }
        var start = nanoTime()
        var baseline = runWatched(NO_MUTANT, baselineTimeoutMillis)
        // 잠금 대기는 다른 Gradle 빌드와 겹친 탓이라 한 번만 다시 돌림. 기다린 시간은 시간 제한을 정하는 측정에 넣지 않음.
        if (baseline is RunResult.StoppedByGradle && baseline.cause == GradleStop.LOCK_TIMEOUT) {
            start = nanoTime()
            baseline = runWatched(NO_MUTANT, baselineTimeoutMillis)
        }
        if (baseline is RunResult.StoppedByGradle) {
            // Gradle이 스스로 멈춘 것은 System.exit·메모리 부족이 아님. 그 안내를 하면 없는 원인을 찾게 됨.
            throw BaselineFailedException(
                when (baseline.cause) {
                    GradleStop.TASK_TIMEOUT -> {
                        val limit = baseline.taskTimeoutMillis ?: testTimeoutMillis
                        val reason = if (limit == null) "the test task timed out" else "tests did not finish within ${limit.milliseconds}"
                        "mutakt: $reason even without any mutant; a test may hang, " +
                            "or the machine was busy. The limit is the timeout of the test task"
                    }
                    GradleStop.LOCK_TIMEOUT -> "mutakt: Gradle timed out waiting for a lock held by another Gradle build, " +
                        "even without any mutant; run it again when the other build has finished"
                },
            )
        }
        if (baseline == RunResult.NoTestClasses) throw NoTestClassesException()
        if (baseline == RunResult.NoTestsDiscovered) throw NoTestsDiscoveredException()
        if (baseline == RunResult.TestTaskSkipped) throw TestTaskSkippedException()
        if (baseline is RunResult.InvalidResult) throw BaselineFailedException("mutakt: invalid baseline result: ${baseline.reason}")
        // Gradle 실행 방식에서 별도 빌드가 테스트를 시작하기 전에 실패하면 System.exit·메모리 부족 안내는 맞지 않음.
        checkBaseline(!(baseline is RunResult.Crashed && baseline.beforeTests)) {
            "mutakt: the nested Gradle build ended before the test task started its tests even without any mutant; " +
                "a task the test task depends on may fail, Gradle may have run out of memory, or it could not get a lock"
        }
        // JUnit은 `OutOfMemoryError`를 테스트 실패로 세지 않고 다시 던져 메모리가 모자란 JVM도 결과 없이 끝남.
        checkBaseline(baseline !is RunResult.Crashed) {
            "mutakt: the test JVM ended without reporting results even without any mutant; " +
                "a test may call System.exit or run out of memory, or the JVM could not start"
        }
        // 결과 없이 끝난 경우는 앞에서 걸러서 남은 실패는 시간 초과뿐임. 뒤의 확인이 `Finished`의 값을 읽도록 `if`로 걸러 냄.
        if (baseline !is RunResult.Finished) {
            // 제한을 `test`의 어느 설정에서 얻었는지도 알림. 그래야 무엇을 고칠지 앎.
            val scaled = (if (testMaxParallelForks > 1) " times its maxParallelForks ($testMaxParallelForks)" else "") +
                (if (testFilterTimeoutMultiplier > 1) " times $testFilterTimeoutMultiplier because the test filter is not applied" else "")
            throw BaselineFailedException(
                "mutakt: tests did not finish within ${baselineTimeoutMillis?.milliseconds} even without any mutant; " +
                    "a test may hang. The limit is the timeout of the test task (${testTimeoutMillis?.milliseconds})$scaled",
            )
        }
        checkBaseline(baseline.failed == 0L) { "mutakt: tests fail without any mutant; fix them before mutation testing" }
        checkBaseline(baseline.succeeded > 0L) {
            "mutakt: no test passed without any mutant (all skipped, disabled or aborted), so no mutant can be killed"
        }
        val timeoutMillis = timeoutFor(TimeUnit.NANOSECONDS.toMillis(nanoTime() - start))

        // 변이체 실행끼리는 읽기 잠금을 나눠 쥐어 함께 돎. 변이체 없이 다시 돌리는 실행은 쓰기 잠금을 쥐어 혼자 돎.
        // 공정 모드라 쓰기 잠금을 기다리는 동안 새 변이체 실행이 시작되지 않음.
        val lock = ReentrantReadWriteLock(true)
        val executor = Executors.newFixedThreadPool(maxParallelForks)
        try {
            val statuses = mutants.map { mutant ->
                executor.submit(Callable {
                    // 시간 초과는 바쁜 PC에서 CPU를 잠깐 받지 못한 탓일 수도 있음. 그래서 앞뒤에 변이체 없이 돌린 대조 실행과
                    // 비교해 확정함. 정말 끝나지 않는 변이체는 그만큼 늦게 판정됨.
                    val first = runMutant(mutant, timeoutMillis, lock)
                    if (isTimeout(first)) return@Callable lock.write { confirmTimeout(mutant, first, timeoutMillis) }
                    if (first is RunResult.Finished && first.failed > 0) {
                        lock.write { verifyFailure(mutant, first, timeoutMillis) }
                    } else {
                        verdictOf(mutant, first)
                    }
                })
            }
            mutants.zip(statuses).forEachIndexed { index, (mutant, status) ->
                val (verdict, killedBy) = status.get()
                beforeReport()
                MutationReport.append(report, mutant, verdict, killedBy)
                progress(index + 1, mutants.size)
            }
        } catch (e: ExecutionException) {
            // 실행 스레드가 던진 예외를 꺼내 던짐. ExecutionException에 싸인 채면 main이 잡지 못해 로그를 보여 주지 않음.
            throw e.cause ?: e
        } finally {
            // 중단된 실행이 테스트 JVM을 끝낼 때까지 기다림. 러너가 먼저 끝나면 막 띄운 JVM이 남아 시간 제한 없이 테스트를 돎.
            executor.shutdownNow()
            executor.awaitTermination(1, TimeUnit.MINUTES)
        }
    }

    /** [mutant]를 켜고 테스트를 한 번 돌림. 끝까지 돌지 못했으면 남긴 상태가 없는지 바로 확인함. */
    private fun runMutant(mutant: Mutant, timeoutMillis: Long, lock: ReentrantReadWriteLock): RunResult {
        val run = lock.read { runWatched(mutant.id, timeoutMillis) }
        check(run != RunResult.TestTaskSkipped) { TEST_TASK_SKIPPED_MESSAGE }
        // 변이체 없이 다시 돌리는 실행도 같은 테스트라 바쁜 PC에서는 똑같이 느림. 그래서 제한은 두 배로 둠. 시간 초과는
        // [confirmTimeout]의 앞 대조 실행이 남은 상태까지 함께 확인함.
        if (run is RunResult.Crashed) lock.write { checkNothingLeftBehind(mutant, run, cappedMultiply(timeoutMillis, 2)) }
        return run
    }

    /**
     * 끝까지 돌지 못한 [run] 뒤에 변이체 없이 다시 돌려 테스트가 아직 통과하는지 봄.
     *
     * 그런 실행은 `@AfterEach`·`finally`·shutdown hook이 돌지 못해 파일이나 DB에 상태를 남길 수 있음. 남은 상태로
     * 테스트가 실패하면 다음 변이체가 잘못 잡힘. 다음 실행의 정리 코드가 그 상태를 치우기도 함. 그래서 모든 변이체를
     * 판정한 뒤에 확인하면 놓침.
     *
     * [first]는 이미 돌린 대조 실행의 결과임. 있으면 첫 확인으로 다시 쓰고 또 돌리지 않음.
     *
     * 테스트가 실패하거나 모두 건너뛰면 한 번 더 돌림. flaky 테스트가 한 번 실패한 것만으로 긴 실행을 멈추지 않게 함. 그때 통과하면
     * 경고만 하고 이어 감. 남은 상태가 있었더라도 이제는 테스트를 깨뜨리지 않음.
     */
    private fun checkNothingLeftBehind(mutant: Mutant, run: RunResult, timeoutMillis: Long, first: RunResult? = null) {
        // 남은 잠금 파일 같은 상태로 테스트가 끝나지 않을 수 있어 시간 제한을 둠.
        var again = first ?: runControl(mutant, timeoutMillis).result
        // 시간 초과와 틀린 결과 파일은 runControl이 ×3으로 한 번 더 확인함. 여기서 또 돌리지 않음.
        if (!passes(again) && !isTimeout(again) && again !is RunResult.InvalidResult) {
            again = runControl(mutant, timeoutMillis).result
            if (passes(again)) {
                warn(
                    "mutakt: tests did not pass in the extra run without mutants after mutant ${mutant.id} but passed when " +
                        "run once more, so judging goes on. The failed run may have cleaned up state the mutant left " +
                        "behind, or a test is flaky, which makes mutants look killed and inflates the score.",
                )
            }
        }
        check(passes(again)) {
            val cause = when (run) {
                RunResult.TimedOut, RunResult.TimedOutBeforeTests -> "was killed at the time limit, so its @AfterEach methods, finally blocks and shutdown hooks did not run"
                is RunResult.StoppedByGradle -> "was stopped by Gradle (${run.cause}), so its @AfterEach methods, finally blocks and shutdown hooks may not have run"
                is RunResult.Finished -> "reported test failures; verification then found a failing control run"
                else -> "ended without results, so its @AfterEach methods and finally blocks may not have run"
            }
            if (again is RunResult.InvalidResult) {
                // 결과 파일이 두 번 연달아 틀린 것은 테스트 실패가 아니라 결과를 남기는 쪽의 문제임.
                "mutakt: invalid control result for mutant ${mutant.id}: the run without mutants after it left an invalid " +
                    "test result (${again.reason}) again when run once more, so it is not a verdict. Check the output of the " +
                    "run without mutants and free disk space."
            } else if (again is RunResult.StoppedByGradle) {
                // Gradle이 멈춘 것은 남은 상태나 부하가 아니라 별도 빌드의 제한임. 판정 근거가 아니라 멈춤.
                "mutakt: the run without mutants after mutant ${mutant.id} was stopped by Gradle " +
                    "(${again.cause}) again when run once more, so it is not a verdict. Run it again when no other Gradle build " +
                    "holds a lock, and check the timeout of the test task."
            } else if (isTimeout(again)) {
                // 끝나지 않은 것은 PC가 너무 바쁜 탓일 수도 있음. 남은 상태만 탓하면 없는 파일을 찾아 헤맴.
                "mutakt: tests did not finish within ${timeoutMillis.milliseconds} even without any mutant, nor within " +
                    "${cappedMultiply(timeoutMillis, CONTROL_RETRY_FACTOR).milliseconds} when run once more, " +
                    "after the test JVM of mutant ${mutant.id} $cause. " +
                    "The machine may be too busy, or state it left behind, such as a lock file, makes a test hang."
            } else {
                // flaky 테스트도 두 번 연달아 실패할 수 있어 함께 알림.
                val retryFailure = if (again is RunResult.Finished && again.failed == 0L && again.succeeded == 0L) {
                    "No test passed (all skipped, disabled or aborted) when run once more. "
                } else {
                    "They failed again when run once more. "
                }
                "mutakt: tests no longer pass without any mutant after the test JVM of mutant ${mutant.id} $cause. " +
                    retryFailure + "The mutant may have left state behind, such as files or " +
                    "database tables, or a test is flaky. Make tests tolerate leftovers or keep their files under " +
                    "@TempDir, and fix flaky tests."
            }
        }
    }

    /**
     * 시간 초과를 변이체 없는 대조 실행과 비교해 확정함. 부하는 대조 실행도 같이 늦춰서 판정에 남지 않음.
     *
     * 대조 실행(C1) → 혼자 돈 반복 실행(M′) → 대조 실행(C2)을 한 라운드로 돌려, M′이 제한에 걸리고 그 제한이 C2 시간의
     * [TIMEOUT_CONFIRM_RATIO]배 이상이면 그 라운드가 시간 초과를 확인함. [TIMEOUT_CONFIRM_ROUNDS]번 연달아 확인되어야 `TIMED_OUT`임.
     * 앞 라운드의 C2가 다음 라운드의 C1을 겸하고, 라운드마다 M′ 뒤에 새 대조 실행을 돌려 비교함. 확인하지 못한 라운드가
     * 있으면 연속 횟수를 처음부터 세고 한 번만 더 돌아 보고 그래도 안 되면 `UNSTABLE`로 둠.
     *
     * 확인되면 `TIMED_OUT`이 될 라운드는 M′ 바로 뒤에 대조 실행 없이 반복(M″)을 한 번 더 돌림(C1 → M′ → M″ → C2). 대조와
     * 반복이 번갈아 돌기만 하면, 실행마다 번갈아 바뀌는 상태(끝까지 돈 실행이 남긴 파일이 다음 실행을 늦추고 늦은 실행이
     * 그 파일을 치우는 등)가 늘 반복만 늦춰 바뀌지 않은 변이체도 `TIMED_OUT`이 됨. M″이 제한 전에 끝나면 시간 초과가 재현되지
     * 않은 것이라 `UNSTABLE`임. 정말 끝나지 않는 변이체는 M″도 제한에 걸림. `failureRepeats`와 상관없이 늘 돌림. 이 상태는
     * 실패를 다시 돌리는 설정과 무관하게 시간 초과만으로 드러나고, 끝나지 않는 변이체만 반복 한 번(2L 이상)을 더 씀.
     */
    private fun confirmTimeout(mutant: Mutant, first: RunResult, timeoutMillis: Long): Pair<Status, List<String>> {
        fun unstable(reason: String): Pair<Status, List<String>> {
            warn("mutakt: mutant ${mutant.id} is UNSTABLE: $reason; the mutation score is unavailable")
            return Status.UNSTABLE to (listOf("verification: $reason") + testsRunningWhenInterrupted(mutant.id))
        }
        val controlLimit = cappedMultiply(timeoutMillis, 2)
        var before = runControl(mutant, controlLimit)
        if (!passes(before.result)) {
            checkNothingLeftBehind(mutant, first, controlLimit, before.result)
            return unstable("the control run without mutants did not pass before timeout verification")
        }
        var confirmed = 0
        var retried = false
        while (true) {
            val limit = repeatLimit(timeoutMillis, before)
            val repeated = runWatched(mutant.id, limit)
            if (!isTimeout(repeated)) {
                // 첫 실행을 Gradle이 멈춘 것이면 병렬 부하의 시간 초과가 아님. 혼자 돈 반복을 직렬일 때와 똑같이 판정함.
                if (maxParallelForks > 1 && first !is RunResult.StoppedByGradle) return unstable("the parallel timeout did not reproduce in isolation ($repeated)")
                if (repeated is RunResult.Finished && repeated.failed > 0) return verifyFailure(mutant, repeated, timeoutMillis)
                if (repeated is RunResult.Crashed) checkNothingLeftBehind(mutant, repeated, controlLimit)
                return verdictOf(mutant, repeated)
            }
            // 확인되면 판정이 끝나는 라운드는 대조 실행 없이 한 번 더 돌림.
            val backToBack = if (confirmed + 1 >= TIMEOUT_CONFIRM_ROUNDS) runWatched(mutant.id, limit) else null
            val after = runControl(mutant, controlLimit)
            if (!passes(after.result)) {
                checkNothingLeftBehind(mutant, backToBack?.takeIf { it !is RunResult.Finished } ?: repeated, controlLimit, after.result)
                return unstable("the control run without mutants did not pass after timeout verification")
            }
            if (backToBack != null && !isTimeout(backToBack)) {
                return unstable(
                    "the timeout did not reproduce when the mutant ran again right after its timed-out repeat ($backToBack); " +
                        "state that changes between runs, not the mutant, may make every other run slow",
                )
            }
            val repeats = listOfNotNull(repeated, backToBack)
            val stopped = repeats.firstOrNull { it is RunResult.StoppedByGradle } as RunResult.StoppedByGradle?
            val reason = when {
                stopped != null ->
                    "the timeout was not confirmed: Gradle stopped the repeat (${stopped.cause}), not mutakt's limit"
                RunResult.TimedOutBeforeTests in repeats ->
                    "the timeout was not confirmed: the repeat timed out before its tests started"
                limit < cappedMultiply(after.millis, TIMEOUT_CONFIRM_RATIO) ->
                    "the timeout was not confirmed: the repeat was stopped at ${limit.milliseconds}, but the run without mutants " +
                        "after it took ${after.millis.milliseconds}, more than a quarter of that; the machine may have slowed down"
                else -> null
            }
            if (reason == null) {
                if (++confirmed >= TIMEOUT_CONFIRM_ROUNDS) return Status.TIMED_OUT to testsRunningWhenInterrupted(mutant.id)
            } else {
                confirmed = 0
                if (retried) return unstable(reason)
                retried = true
            }
            before = after
        }
    }

    /** 끝까지 돈 [run]의 판정과 그 근거. 시간 초과는 [confirmTimeout]이 판정함. */
    private fun verdictOf(mutant: Mutant, run: RunResult): Pair<Status, List<String>> =
        judge(run) to ((run as? RunResult.Finished)?.failedTests ?: buildList {
            if (run is RunResult.InvalidResult) add("invalid test result: ${run.reason}")
            if (run is RunResult.Crashed && run.beforeTests) {
                add("nested Gradle build ended before the test task started its tests: exit code ${run.exitCode}")
            } else if (run is RunResult.Crashed) {
                add("JVM exited without results: exit code ${run.exitCode}; cause unconfirmed")
            }
            addAll(testsRunningWhenInterrupted(mutant.id))
        })

    /**
     * 실패 확인은 다른 변이 실행과 겹치지 않음. 대조 실행 → 변이 반복 [failureRepeats]번(연달아) → 대조 실행 순서로 돎.
     * 반복은 처음 어긋난 곳에서 멈추지만 뒤 대조 실행은 그대로 돎. 모든 반복이 첫 실패를 그대로 되풀이해야 `KILLED`이고
     * 아니면 점수를 확정하지 않음. 반복의 제한은 바로 앞 대조 실행에 맞춘 [repeatLimit]임. 첫 실패에 [NO_STABLE_IDENTITY]가
     * 붙은 식별자가 있으면 반복 없이 `UNSTABLE`임.
     *
     * 대조 실행이 통과하지 않으면 그 결과를 [checkNothingLeftBehind]의 첫 확인으로 넘김. [confirmTimeout]과 같음.
     */
    private fun verifyFailure(mutant: Mutant, first: RunResult.Finished, baseTimeoutMillis: Long): Pair<Status, List<String>> {
        val timeoutMillis = cappedMultiply(baseTimeoutMillis, 2)
        fun unstable(reason: String): Pair<Status, List<String>> {
            warn("mutakt: mutant ${mutant.id} is UNSTABLE: $reason; the mutation score is unavailable")
            return Status.UNSTABLE to (first.failedTests + "verification: $reason")
        }
        // 반복이 같은 실패를 되풀이했는지 가릴 수 없으면 반복을 돌려도 확정하지 못함.
        first.failedTests.firstOrNull { it.startsWith(NO_STABLE_IDENTITY) }?.let {
            return unstable("a failing test has no identity that stays the same between runs, so a repeat cannot show the same failure ($it)")
        }
        val before = runControl(mutant, timeoutMillis)
        // 받은 대조 결과를 첫 확인으로 넘김. 시간 초과 확인과 같은 횟수만 돌고, 두 번 틀린 대조 결과는 판정 없이 멈춤.
        if (!passes(before.result)) {
            checkNothingLeftBehind(mutant, first, timeoutMillis, before.result)
            return unstable("the control run without mutants did not pass before verification")
        }
        val limit = repeatLimit(baseTimeoutMillis, before)
        var mismatch: RunResult? = null
        var last: RunResult = first
        var gradleStopped = false
        for (k in 1..failureRepeats) {
            last = runWatched(mutant.id, limit)
            // Gradle이 멈춘 반복은 판정이 아님. 그 반복만 한 번 더 돌고, 또 멈추면 점수를 확정하지 않음.
            if (last is RunResult.StoppedByGradle) last = runWatched(mutant.id, limit)
            if (last is RunResult.StoppedByGradle) {
                gradleStopped = true
                mismatch = last
                break
            }
            if (!sameFailure(first, last)) {
                mismatch = last
                break
            }
        }
        val after = runControl(mutant, timeoutMillis)
        if (!passes(after.result)) {
            checkNothingLeftBehind(mutant, last, timeoutMillis, after.result)
            return unstable("the control run without mutants did not pass after verification")
        }
        if (mismatch == null) return Status.KILLED to first.failedTests
        val reason = if (gradleStopped) {
            "Gradle stopped the isolated repeat twice ($mismatch), not mutakt's limit; the failure could not be reproduced"
        } else {
            "the isolated repeat did not reproduce the same test failures ($mismatch)"
        }
        return unstable(reason).let { (status, diagnostics) ->
            status to (diagnostics + if (mismatch is RunResult.Finished) emptyList() else testsRunningWhenInterrupted(mutant.id))
        }
    }

    private fun sameFailure(first: RunResult.Finished, repeated: RunResult) =
        repeated is RunResult.Finished && repeated.failed > 0 &&
            repeated.failed == first.failed && repeated.succeeded == first.succeeded &&
            repeated.failedTests.toSet() == first.failedTests.toSet()

    /**
     * 변이체 없는 대조 실행. 시간 초과이거나 결과 파일이 틀리면 제한을 [CONTROL_RETRY_FACTOR]배로 올려 한 번만 다시 돌림.
     * 잠깐의 부하로 긴 실행 전체가 멈추지 않게 함. 측정값으로 제한을 바꾸지 않아 판정이 부하에 더 기대지 않음.
     *
     * 걸린 시간은 시도마다 잰 값의 최댓값임. 시간 초과로 버린 첫 시도도 넣어 "대조 실행도 그만큼 걸렸다"는 증거를 남김.
     */
    private fun runControl(mutant: Mutant, timeoutMillis: Long): Control {
        var millis = 0L
        fun attempt(limit: Long): RunResult {
            val start = nanoTime()
            val result = runWatched(NO_MUTANT, limit) { runControlTests(mutant.id, limit) }
            millis = maxOf(millis, TimeUnit.NANOSECONDS.toMillis(nanoTime() - start))
            return result
        }
        val first = attempt(timeoutMillis)
        // 결과 파일이 틀린 실행(제한에 걸린 순간 결과를 옮기던 중이었고 그 뒤에도 옮기지 못함 등)도 판정 근거가 아니라
        // 시간 초과처럼 한 번 더 돌림. 또 틀리면 호출한 쪽이 멈춤.
        if (!isTimeout(first) && first !is RunResult.InvalidResult) return Control(first, millis)
        val escalated = cappedMultiply(timeoutMillis, CONTROL_RETRY_FACTOR)
        val again = attempt(escalated)
        if (passes(again)) warn(
            if (first is RunResult.InvalidResult) {
                "mutakt: the run without mutants after mutant ${mutant.id} left an invalid test result (${first.reason}) " +
                    "but passed when run once more, so judging goes on."
            } else if (first is RunResult.StoppedByGradle) {
                "mutakt: the run without mutants after mutant ${mutant.id} was stopped by Gradle (${first.cause}) " +
                    "but passed when run once more, so judging goes on. Another Gradle build may have held a lock."
            } else {
                "mutakt: the run without mutants after mutant ${mutant.id} did not finish within ${timeoutMillis.milliseconds} " +
                    "but passed within ${escalated.milliseconds} when run once more, so judging goes on. The machine may have been busy."
            },
        )
        return Control(again, millis)
    }

    /** 시간 초과를 확인하는 반복 실행의 제한. 2L 이상이고, 바로 앞 대조 실행 시간의 [REPEAT_LIMIT_RATIO]배에 여유를 더한 값 이상임. */
    private fun repeatLimit(timeoutMillis: Long, control: Control): Long =
        maxOf(
            cappedMultiply(timeoutMillis, 2),
            cappedAdd(cappedMultiply(control.millis, REPEAT_LIMIT_RATIO), timeoutFloorMillis),
        )

    private fun passes(run: RunResult) = run is RunResult.Finished && run.failed == 0L && run.succeeded > 0L

    /**
     * [runTests]로 테스트를 한 번 돌림. 실행이 [heartbeatMillis]보다 오래 걸리면 그 간격마다 [stillRunning]에 알림.
     *
     * 끝나지 않는 변이체는 판정까지 L, 대조 실행 세 번, 2L 이상의 반복 세 번이 걸림([confirmTimeout]). 판정은 목록
     * 순서대로 찍어서 뒤의 판정도 그동안 찍히지 않음. 아무것도 찍지 않으면 출력 없는 작업을 10분 뒤에 끝내는 CI가 실행을 끊음.
     * 사용자도 멈춘 것과 구별하지 못함.
     */
    private fun runWatched(
        mutant: String, timeoutMillis: Long?, execute: () -> RunResult = { runTests(mutant, timeoutMillis) },
    ): RunResult {
        val what = if (mutant == NO_MUTANT) "the test run without mutants" else "mutant $mutant"
        // 1분마다 찍는 줄이라 초 아래는 버림.
        val limit = timeoutMillis?.let { "time limit ${(it / 1000).seconds}" } ?: "no time limit"
        val start = nanoTime()
        val finished = CountDownLatch(1)
        // 실행을 부른 스레드는 결과를 기다리느라 막혀 있어 따로 띄운 스레드가 알림. 데몬이라 러너 JVM이 끝나는 것을
        // 막지 않음.
        thread(isDaemon = true) {
            while (!awaitHeartbeat(finished, heartbeatMillis)) {
                val elapsed = TimeUnit.NANOSECONDS.toSeconds(nanoTime() - start).seconds
                stillRunning("mutakt: $what is still running after $elapsed ($limit)")
            }
        }
        try {
            return execute()
        } finally {
            finished.countDown()
        }
    }

    /**
     * 변이체 실행 한 번의 시간 제한. 기준 실행 시간의 3배에 여유를 더함.
     *
     * 병렬로 돌면 실행끼리 CPU를 나눠 써서 혼자 돈 기준 실행보다 느려짐. 잘못된 시간 초과를 막으려고 병렬 수만큼 더
     * 늘림. 대신 정말 끝나지 않는 변이체는 그만큼 늦게 판정됨.
     * 계산이 Long 범위를 넘으면 가장 긴 제한으로 둠.
     */
    internal fun timeoutFor(baselineMillis: Long): Long {
        return cappedAdd(cappedMultiply(cappedMultiply(baselineMillis, 3), maxParallelForks.toLong()), timeoutFloorMillis)
    }

    private fun judge(run: RunResult): Status = when (run) {
        RunResult.NoTestClasses -> error("mutakt: test classes disappeared after the baseline; cannot judge mutants")
        RunResult.NoTestsDiscovered -> error("mutakt: no tests were discovered after a passing baseline; cannot judge mutants")
        RunResult.TestTaskSkipped -> error(TEST_TASK_SKIPPED_MESSAGE)
        // 변이체 때문에 테스트가 건너뛰어지기만 하면 실패가 아니므로 놓친 것으로 셈.
        is RunResult.Finished -> if (run.failed > 0) Status.KILLED else Status.SURVIVED
        RunResult.TimedOut -> Status.TIMED_OUT
        RunResult.TimedOutBeforeTests -> Status.UNSTABLE
        // Gradle이 스스로 멈춘 실행은 변이 코드의 동작이 아니라 판정 근거가 아님.
        is RunResult.StoppedByGradle -> Status.UNSTABLE
        is RunResult.InvalidResult -> Status.UNSTABLE
        // 종료 코드만으로 변이 결함과 JVM 기동/메모리/외부 환경 실패를 구분할 수 없음.
        is RunResult.Crashed -> Status.CRASHED
    }
}

/** 변이체 없는 실행 한 번의 결과와, 그 실행(시간 초과로 버린 시도 포함)이 걸린 시간(밀리초). */
private class Control(val result: RunResult, val millis: Long)

/** 시간 제한에 걸렸거나, 판정 근거가 아니라 확인해야 하는 실행. Gradle이 스스로 멈춘 실행도 포함함. */
private fun isTimeout(run: RunResult) =
    run == RunResult.TimedOut || run == RunResult.TimedOutBeforeTests || run is RunResult.StoppedByGradle

private fun cappedAdd(value: Long, addend: Long): Long = if (value > Long.MAX_VALUE - addend) Long.MAX_VALUE else value + addend

/** 양수인 시간 제한을 늘리다가 Long 범위를 넘으면 음수 대신 표현할 수 있는 가장 긴 제한을 씀. */
private fun cappedMultiply(value: Long, factor: Long): Long =
    if (value > Long.MAX_VALUE / factor) Long.MAX_VALUE else value * factor

/**
 * 변이체 없이 처음 돌린 실행(기준 실행)이 통과하지 못해 판정을 멈출 때 던짐.
 *
 * 러너는 이때만 `test` 태스크에서 따르지 못하는 설정을 살펴보라고 안내함. 강제로 끝난 실행 뒤의 확인처럼 기준 실행이
 * 이미 통과한 뒤의 실패에는 맞지 않는 안내임.
 */
internal class BaselineFailedException(message: String) : IllegalStateException(message)

/** 실행할 테스트 클래스가 없어서 판정을 건너뜀. 실행했지만 전부 중단된 테스트와 구별함. */
internal class NoTestClassesException : IllegalStateException()
internal class NoTestsDiscoveredException : IllegalStateException()

/** `test` 태스크의 `onlyIf`가 거짓이라 기준 실행에서 태스크가 건너뛰어져 판정을 건너뜀. */
internal class TestTaskSkippedException : IllegalStateException()

private const val TEST_TASK_SKIPPED_MESSAGE = "mutakt: the test task was skipped during mutation testing although it ran " +
    "without mutants; an onlyIf condition of the test task changed between runs"

/** [check]처럼 조건이 거짓이면 멈추되 [BaselineFailedException]을 던짐. */
private inline fun checkBaseline(value: Boolean, message: () -> String) {
    if (!value) throw BaselineFailedException(message())
}
