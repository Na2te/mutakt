package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 테스트가 [tick]할 때만 heartbeat 한 간격이 지나는 시계. 벽시계를 읽지 않음. */
private class FakeClock {
    @Volatile var nanos = 0L
    private val ticks = Semaphore(0)
    fun tick() = ticks.release()
    fun nanoTime() = nanos
    fun await(done: CountDownLatch, millis: Long): Boolean {
        while (true) {
            if (done.await(10, TimeUnit.MILLISECONDS)) return true
            if (ticks.tryAcquire()) {
                // 이미 끝난 실행의 스레드가 다음 실행의 tick을 가져가면 돌려줌.
                if (done.count == 0L) { ticks.release(); return true }
                nanos += TimeUnit.MILLISECONDS.toNanos(millis); return false
            }
        }
    }
}

/** 실행마다 정한 시간만큼만 가는 시계. 제한에 걸린 실행은 제한만큼 감. 벽시계를 읽지 않음. */
private class RunClock {
    val nanos = AtomicLong()
    fun nanoTime() = nanos.get()

    /** [millis] 걸리는 실행을 [limit] 아래에서 돌린 셈 치고, 제한에 걸렸으면 참. */
    fun spend(millis: Long, limit: Long?): Boolean {
        val timedOut = limit != null && millis >= limit
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(if (timedOut) limit!! else millis))
        return timedOut
    }
}

/** 끝나지 않는 실행이 쓰는 시간(밀리초). 어떤 제한보다 김. */
private const val NEVER_MILLIS = 1_000_000_000L

class MutationRunnerTest {
    private val mutants = (0..3).map { Mutant("#$it", "NegateComparison", "A.kt", it + 1, 1) }
    private val passing = RunResult.Finished(succeeded = 2, failed = 0)
    private val failing = RunResult.Finished(succeeded = 1, failed = 1)

    @Test
    fun `both timeout multipliers must be positive and neither duration can be negative`() {
        val execute = { _: String, _: Long? -> passing }
        assertThrows<IllegalArgumentException> { MutationRunner(execute, testMaxParallelForks = 0, testFilterTimeoutMultiplier = 2) }
        assertThrows<IllegalArgumentException> { MutationRunner(execute, testMaxParallelForks = 2, testFilterTimeoutMultiplier = 0) }
        assertThrows<IllegalArgumentException> { MutationRunner(execute, timeoutFloorMillis = -1) }
        assertThrows<IllegalArgumentException> { MutationRunner(execute, timeoutFloorMillis = 0, testTimeoutMillis = -1) }
    }

    @Test
    fun `a zero test timeout is passed to the baseline`(@TempDir dir: File) {
        val report = dir.resolve("report.tsv")
        val limits = mutableListOf<Long?>()
        MutationRunner(
            runTests = { _, limit -> limits += limit; passing },
            timeoutFloorMillis = 0, testTimeoutMillis = 0, nanoTime = { 0L },
        ).run(mutants.take(1), report)
        assertEquals(0L, limits.first())
        assertEquals(Status.SURVIVED, MutationReport.read(report).single().status)
    }

    @Test
    fun `a nested build that crashes before any test starts records the stage of the failure`(@TempDir dir: File) {
        val crashed = RunResult.Crashed(exitCode = 23, beforeTests = true)
        val baseline = File(dir, "baseline.tsv")
        val failure = assertThrows<BaselineFailedException> {
            MutationRunner({ _, _ -> crashed }).run(mutants, baseline)
        }
        assertTrue("before the test task started its tests" in failure.message.orEmpty())
        assertTrue(MutationReport.read(baseline).isEmpty())

        val report = File(dir, "mutant.tsv")
        MutationRunner({ id, _ -> if (id == NO_MUTANT) passing else crashed }).run(mutants.take(1), report)
        val row = MutationReport.read(report).single()
        assertEquals(Status.CRASHED, row.status)
        assertEquals(listOf("nested Gradle build ended before the test task started its tests: exit code 23"), row.killedBy)
    }

    @Test
    fun `invalid results leave individual mutants unresolved and stop invalid baselines or controls`(@TempDir dir: File) {
        val invalid = RunResult.InvalidResult("truncated identifier")
        val report = File(dir, "mutants.tsv")
        MutationRunner(runTests = { id, _ -> if (id == "#1") invalid else passing }).run(mutants, report)
        val results = MutationReport.read(report)
        assertEquals(listOf(Status.SURVIVED, Status.UNSTABLE, Status.SURVIVED, Status.SURVIVED), results.map { it.status })
        assertTrue(results[1].killedBy.single().contains(invalid.reason))
        val baseline = assertThrows<BaselineFailedException> {
            MutationRunner(runTests = { _, _ -> invalid }).run(mutants, File(dir, "baseline.tsv"))
        }
        assertTrue(baseline.message.orEmpty().contains(invalid.reason))
        var started = false
        val control = assertThrows<IllegalStateException> {
            MutationRunner(runTests = { id, _ ->
                if (id != NO_MUTANT) { started = true; failing } else if (started) invalid else passing
            }).run(mutants.take(1), File(dir, "control.tsv"))
        }
        assertTrue(control.message.orEmpty().contains("invalid control result"))
    }

    @Test
    fun `a run without mutants that leaves an invalid result once is run again like a timeout`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        val limits = mutableListOf<Long?>()
        var controls = 0
        MutationRunner(runTests = { id, limit ->
            when {
                id == "#1" -> failing
                id != NO_MUTANT -> passing
                // 실패 확인 앞의 대조 실행(기준 뒤 첫 대조)만 결과를 옮기다 제한에 걸린 것처럼 틀린 결과를 남김.
                ++controls == 2 -> RunResult.InvalidResult("test result publication did not finish")
                else -> passing.also { if (controls == 3) limits += limit }
            }
        }, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED), MutationReport.read(report).map { it.status })
        assertTrue(warnings.any { "invalid test result" in it && "mutant #1" in it }, warnings.toString())
        // 다시 돌린 대조 실행은 시간 초과 뒤처럼 2L의 3배를 받음. 기준 실행이 0초라 L = 5_000임.
        assertEquals(listOf<Long?>(30_000), limits)
    }

    @Test
    fun `tests that fail under a mutant kill it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")

        val failure = failing.copy(failedTests = listOf("[class:AgeTest]/[method:boundary()] boundary"))
        MutationRunner(runTests = { mutant, _ -> if (mutant == "#1") failure else passing }).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(failure.failedTests, MutationReport.read(report)[1].killedBy)
    }

    @Test
    fun `a verdict is written only after the check right before it passes`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        var checks = 0
        // 러너는 이 확인에서 잠금을 잃었으면 멈춤(LockWatch). 여기서는 세 번째 판정을 적기 전에 멈춤.
        val stop = assertThrows<IllegalStateException> {
            MutationRunner(runTests = { _, _ -> passing }, beforeReport = { check(++checks < 3) { "lock lost" } }).run(mutants, report)
        }

        assertEquals("lock lost", stop.message)
        assertEquals(listOf("#0", "#1"), MutationReport.read(report).map { it.id })
    }

    @Test
    fun `runs that time out or end without results are judged and the rest still run`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        val runTests = { mutant: String, timeoutMillis: Long? ->
            calls += mutant to timeoutMillis
            when (mutant) {
                "#1" -> RunResult.TimedOut
                "#2" -> RunResult.Crashed(exitCode = 0)
                else -> passing
            }
        }

        MutationRunner(runTests).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.TIMED_OUT, Status.CRASHED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        // 끝까지 돌지 못한 실행 바로 뒤에만 변이체 없이 다시 돌림. 시간 초과한 변이체는 대조 실행 사이에서 두 라운드 확인하고,
        // 마지막 라운드는 반복을 연달아 두 번 돌림.
        assertEquals(
            listOf(NO_MUTANT, "#0", "#1", NO_MUTANT, "#1", NO_MUTANT, "#1", "#1", NO_MUTANT, "#2", NO_MUTANT, "#3"),
            calls.map { it.first },
        )
        // 처음 기준 실행에만 시간 제한이 없음. 다시 돌리는 실행은 남은 상태에 걸려 멈출 수 있어 제한이 있음.
        assertEquals(null, calls.first().second)
        assertTrue(calls.drop(1).all { it.second != null }, calls.toString())
    }

    @Test
    fun `a run that times out is tried once more with twice the time limit`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val limits = mutableListOf<Long?>()
        val runTests = { mutant: String, timeoutMillis: Long? ->
            if (mutant == "#1") limits += timeoutMillis
            // 바쁜 PC에서 첫 실행만 CPU를 받지 못해 시간 제한을 넘김.
            if (mutant == "#1" && limits.size == 1) RunResult.TimedOut else passing
        }

        MutationRunner(runTests, nanoTime = { 0L }).run(mutants, report)

        assertEquals(Status.SURVIVED, MutationReport.read(report)[1].status)
        assertEquals(listOf(limits[0], limits[0]!! * 2), limits)
    }

    @Test
    fun `the run without mutants after a timeout also gets twice the time limit`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        var firstLimit = 0L
        val runTests = { mutant: String, timeoutMillis: Long? ->
            when {
                mutant == "#1" && firstLimit == 0L -> RunResult.TimedOut.also { firstLimit = timeoutMillis!! }
                // 바쁜 상태가 첫 실행 뒤에도 이어져 변이체 없는 실행도 두 배의 제한을 다 써야 끝남.
                mutant == NO_MUTANT && timeoutMillis != null && timeoutMillis < firstLimit * 2 -> RunResult.TimedOut
                else -> passing
            }
        }

        MutationRunner(runTests, nanoTime = { 0L }).run(mutants, report)

        assertEquals(Status.SURVIVED, MutationReport.read(report)[1].status)
    }

    @Test
    fun `a run without mutants that times out too says the machine may be too busy`(@TempDir dir: File) {
        val limits = mutableListOf<Long?>()
        // 기준 실행 뒤로 PC가 아주 바빠져 시간 제한이 있는 실행은 모두 시간을 넘김.
        val busy = MutationRunner(
            runTests = { mutant, limit ->
                if (mutant == NO_MUTANT) limits += limit
                if (limit == null) passing else RunResult.TimedOut
            },
            nanoTime = { 0L },
        )

        // 판정을 멈추는 사이에도 다음 변이체가 돌아 변이체 없는 실행이 늘 수 있어 변이체를 하나만 둠.
        val error = assertThrows<IllegalStateException> { busy.run(mutants.take(1), File(dir, "report.tsv")) }

        assertTrue("too busy" in error.message!!, error.message)
        assertTrue("within 10s" in error.message!!, error.message)
        assertTrue("nor within 30s" in error.message!!, error.message)
        // 테스트가 실패하지는 않았으니 남은 상태 탓으로만 알리지 않음.
        assertFalse("no longer pass" in error.message!!, error.message)
        // 기준 실행, 그리고 #0 뒤의 대조 실행과 ×3으로 다시 돌린 실행.
        assertEquals(listOf(null, 10_000L, 30_000L), limits)
    }

    @Test
    fun `a run without mutants that times out is run once more with three times the limit and judging goes on`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        val controlLimits = mutableListOf<Long?>()
        var firstTry = true
        val runTests = { mutant: String, limit: Long? ->
            when {
                mutant == NO_MUTANT -> {
                    controlLimits += limit
                    if (limit != null && limit < 30_000) RunResult.TimedOut else passing
                }
                mutant == "#1" && firstTry -> { firstTry = false; RunResult.TimedOut }
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(List(4) { Status.SURVIVED }, MutationReport.read(report).map { it.status })
        assertEquals(listOf(null, 10_000L, 30_000L), controlLimits)
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("mutant #1" in warnings[0] && "10s" in warnings[0] && "30s" in warnings[0], warnings[0])
    }

    @Test
    fun `a control run that times out during failure verification is run once more before judging`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        var controlsWithLimit = 0
        val runTests = { mutant: String, limit: Long? ->
            when {
                mutant == "#1" -> failing
                // 검증 전 대조(제한 10_000)만 시간을 넘김.
                mutant == NO_MUTANT && limit != null && ++controlsWithLimit == 1 -> RunResult.TimedOut
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("did not finish within" in warnings[0], warnings[0])
    }

    @Test
    fun `a control run that times out during isolated timeout verification is run once more`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val controlsWithLimit = AtomicInteger()
        val runTests = { mutant: String, limit: Long? ->
            when {
                mutant == "#0" -> RunResult.TimedOut
                // 제한이 있는 변이체 없는 실행 중 둘째(첫 반복 뒤의 대조 C2)만 시간을 넘김.
                mutant == NO_MUTANT && limit != null && controlsWithLimit.incrementAndGet() == 2 -> RunResult.TimedOut
                else -> passing
            }
        }

        MutationRunner(runTests, maxParallelForks = 2, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(
            listOf(Status.TIMED_OUT, Status.SURVIVED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("did not finish within" in warnings[0], warnings[0])
    }

    @Test
    fun `escalated control limits saturate`(@TempDir dir: File) {
        val limits = mutableListOf<Long?>()
        var mutantRuns = 0
        val runTests = { mutant: String, limit: Long? ->
            if (mutant == NO_MUTANT) limits += limit
            when {
                mutant == "#0" && ++mutantRuns == 1 -> RunResult.TimedOut
                mutant == NO_MUTANT && limit != null && limits.size == 2 -> RunResult.TimedOut
                else -> passing
            }
        }

        MutationRunner(runTests, timeoutFloorMillis = Long.MAX_VALUE, nanoTime = { 0L }).run(mutants.take(1), File(dir, "report.tsv"))

        assertEquals(listOf(null, Long.MAX_VALUE, Long.MAX_VALUE), limits)
    }

    @Test
    fun `a test failing once in the extra run without mutants warns and judging goes on`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        var runsWithoutMutants = 0
        val runTests = { mutant: String, _: Long? ->
            when {
                // 변이체가 테스트 JVM을 끝냄. 남긴 상태는 없음.
                mutant == "#1" -> RunResult.Crashed(exitCode = 2)
                // flaky 테스트가 그 뒤의 변이체 없는 실행에서 한 번만 실패함.
                mutant == NO_MUTANT && ++runsWithoutMutants == 2 -> failing
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.CRASHED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(3, runsWithoutMutants)
        assertTrue(warnings.single().let { "mutant #1" in it && "flaky" in it }, warnings.toString())
    }

    @Test
    fun `a recheck with no passing tests stops judging after a crash or timeout`(@TempDir dir: File) {
        listOf(RunResult.Crashed(exitCode = 2), RunResult.TimedOut).forEachIndexed { index, stopped ->
            val report = File(dir, "report-$index.tsv")
            var runsWithoutMutants = 0
            val runTests = { mutant: String, _: Long? ->
                when {
                    mutant != NO_MUTANT -> stopped
                    ++runsWithoutMutants == 1 -> passing
                    // 남은 상태 때문에 assumption이 실패해 테스트가 모두 중단됨.
                    else -> RunResult.Finished(succeeded = 0, failed = 0)
                }
            }

            val error = assertThrows<IllegalStateException> {
                MutationRunner(runTests).run(mutants.take(1), report)
            }

            assertTrue("mutant #0" in error.message!!, error.message)
            assertTrue("No test passed" in error.message!!, error.message)
            assertFalse(error is BaselineFailedException)
            assertEquals(3, runsWithoutMutants)
            assertFalse(report.exists(), "a failed recheck must not produce a mutant verdict")
        }
    }

    @Test
    fun `an empty recheck that passes on retry warns and judging goes on`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        var runsWithoutMutants = 0
        val runTests = { mutant: String, _: Long? ->
            when {
                mutant == "#1" -> RunResult.Crashed(exitCode = 2)
                mutant == NO_MUTANT && ++runsWithoutMutants == 2 -> RunResult.Finished(succeeded = 0, failed = 0)
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }).run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.CRASHED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(3, runsWithoutMutants)
        assertTrue(warnings.single().let { "mutant #1" in it && "flaky" in it }, warnings.toString())
    }

    @Test
    fun `a stopped run that leaves state behind stops judging instead of killing the next mutant`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        var leftover = false
        val runTests = { mutant: String, _: Long? ->
            when {
                // 강제로 끝나 정리 코드가 돌지 못하고 상태를 남김.
                mutant == "#1" -> RunResult.TimedOut.also { leftover = true }
                // 그 상태를 치우는 코드가 없어 다음 실행은 몇 번을 돌려도 실패함.
                leftover -> failing
                else -> passing
            }
        }

        val error = assertThrows<IllegalStateException> { MutationRunner(runTests).run(mutants, report) }

        assertTrue("mutant #1" in error.message!!, error.message)
        // 두 번 연달아 실패해도 flaky 테스트일 수 있어 남은 상태와 함께 알림.
        assertTrue("left state behind" in error.message!! && "flaky" in error.message!!, error.message)
        // 기준 실행은 통과했으니 test 태스크의 설정을 살펴보라는 안내(Main.kt)를 붙이지 않음.
        assertFalse(error is BaselineFailedException)
        // 앞서 판정한 변이체는 결과 파일에 남음.
        assertEquals(listOf("#0"), MutationReport.read(report).map { it.id })
    }

    @Test
    fun `a run still going when judging stops has ended before the error is reported`(@TempDir dir: File) {
        var leftover = false
        val running = AtomicInteger()
        val runTests = { mutant: String, _: Long? ->
            running.incrementAndGet()
            try {
                when {
                    mutant == "#0" -> RunResult.TimedOut.also { leftover = true }
                    mutant == NO_MUTANT -> if (leftover) failing else passing
                    // 멈출 때 막 시작한 실행. 중단돼도 테스트 JVM을 끝내는 데 시간이 걸림.
                    else -> try { Thread.sleep(10_000); passing } finally { Thread.sleep(200) }
                }
            } finally {
                running.decrementAndGet()
            }
        }

        assertThrows<IllegalStateException> { MutationRunner(runTests).run(mutants, File(dir, "report.tsv")) }

        assertEquals(0, running.get())
    }

    @Test
    fun `with parallel runs the extra run without mutants runs alone`(@TempDir dir: File) {
        val running = mutableListOf<String>()
        val runningAtStart = mutableListOf<List<String>>()
        val runTests = { mutant: String, _: Long? ->
            synchronized(running) {
                running += mutant
                runningAtStart += running.toList()
            }
            Thread.sleep(100)
            synchronized(running) { running -= mutant }
            if (mutant == "#0") RunResult.TimedOut else passing
        }

        MutationRunner(runTests, maxParallelForks = 2).run(mutants, File(dir, "report.tsv"))

        // 기준 실행과 시간 초과 확인의 대조 실행 셋(C1, C2, C3)은 모두 혼자 돎.
        assertEquals(List(4) { listOf(NO_MUTANT) }, runningAtStart.filter { NO_MUTANT in it })
    }

    @Test
    fun `a suite where no test passes stops before judging mutants`(@TempDir dir: File) {
        val skippedOnly = MutationRunner(runTests = { _, _ -> RunResult.Finished(succeeded = 0, failed = 0) })

        val error = assertThrows<IllegalStateException> { skippedOnly.run(mutants, File(dir, "report.tsv")) }

        assertTrue("no test passed" in error.message!!, error.message)
        assertTrue(error is BaselineFailedException)
    }

    @Test
    fun `empty discovery is accepted only as a baseline while skipped mutant tests survive`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        assertThrows<NoTestClassesException> {
            MutationRunner(runTests = { _, _ -> RunResult.NoTestClasses }).run(mutants, report)
        }
        val disappeared = assertThrows<IllegalStateException> {
            MutationRunner(runTests = { id, _ -> if (id == NO_MUTANT) passing else RunResult.NoTestClasses }).run(mutants, report)
        }
        assertTrue("classes disappeared" in disappeared.message.orEmpty(), disappeared.message)
        assertThrows<NoTestsDiscoveredException> {
            MutationRunner(runTests = { _, _ -> RunResult.NoTestsDiscovered }).run(mutants, report)
        }
        val missing = assertThrows<IllegalStateException> {
            MutationRunner(runTests = { id, _ -> if (id == NO_MUTANT) passing else RunResult.NoTestsDiscovered }).run(mutants, report)
        }
        assertTrue("after a passing baseline" in missing.message.orEmpty(), missing.message)
        MutationRunner(runTests = { id, _ -> if (id == NO_MUTANT) passing else RunResult.Finished(0, 0) }).run(mutants.take(1), report)
        assertEquals(Status.SURVIVED, MutationReport.read(report).single().status)
    }

    @Test
    fun `a suite that ends the JVM stops before judging mutants`(@TempDir dir: File) {
        val exiting = MutationRunner(runTests = { _, _ -> RunResult.Crashed(exitCode = 0) })

        val error = assertThrows<IllegalStateException> { exiting.run(mutants, File(dir, "report.tsv")) }

        assertTrue("System.exit" in error.message!!, error.message)
    }

    @Test
    fun `a suite that runs past the timeout of the test task stops before judging mutants`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val limits = mutableListOf<Long?>()
        val runTests = { mutant: String, timeoutMillis: Long? ->
            limits += timeoutMillis
            if (mutant == NO_MUTANT) RunResult.TimedOut else passing
        }

        val error = assertThrows<IllegalStateException> {
            MutationRunner(runTests, testTimeoutMillis = 20_000).run(mutants, report)
        }

        // 기준 실행에 받은 시간 제한을 그대로 주고 변이체는 하나도 돌리지 않음.
        assertEquals(listOf<Long?>(20_000), limits)
        assertTrue("did not finish within 20s" in error.message!!, error.message)
        assertTrue("The limit is the timeout of the test task (20s)" in error.message!!, error.message)
        assertFalse("maxParallelForks" in error.message!!, error.message)
        assertFalse("filter" in error.message!!, error.message)
        assertFalse(report.exists())
    }

    @Test
    fun `the run without mutants gets the timeout of the test task times its maxParallelForks`(@TempDir dir: File) {
        val limits = mutableListOf<Long?>()
        val runTests = { mutant: String, timeoutMillis: Long? ->
            limits += timeoutMillis
            if (mutant == NO_MUTANT) RunResult.TimedOut else passing
        }
        val runner = MutationRunner(runTests, testTimeoutMillis = 16_000, testMaxParallelForks = 2)

        val error = assertThrows<IllegalStateException> { runner.run(mutants, File(dir, "report.tsv")) }

        // `test`가 JVM 둘에 나눠 돌리던 클래스를 JVM 하나에서 차례로 돌려 두 배를 줌. 메시지는 그 값을 얻은 방법도 알림.
        assertEquals(listOf<Long?>(32_000), limits)
        val message = error.message!!
        assertTrue("did not finish within 32s" in message, message)
        assertTrue("the timeout of the test task (16s) times its maxParallelForks (2)" in message, message)
    }

    @Test
    fun `a larger budget for tests outside the Gradle filter explains the multiplier`(@TempDir dir: File) {
        val runner = MutationRunner(
            runTests = { _, limit -> assertEquals(60_000L, limit); RunResult.TimedOut },
            testTimeoutMillis = 20_000, testFilterTimeoutMultiplier = 3,
        )
        val error = assertThrows<BaselineFailedException> { runner.run(mutants, File(dir, "report.tsv")) }
        assertTrue("times 3 because the test filter is not applied" in error.message.orEmpty(), error.message)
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
    fun `very large baseline time limits saturate instead of overflowing`(@TempDir dir: File) {
        val limits = mutableListOf<Long?>()
        for (timeout in listOf(Long.MAX_VALUE / 2, Long.MAX_VALUE / 2 + 1)) {
            val runner = MutationRunner(
                runTests = { _, limit -> limits += limit; RunResult.TimedOut },
                testTimeoutMillis = timeout, testMaxParallelForks = 2,
            )
            assertThrows<BaselineFailedException> { runner.run(mutants.take(1), File(dir, "report.tsv")) }
        }
        assertEquals(listOf(Long.MAX_VALUE - 1, Long.MAX_VALUE), limits)
    }

    @Test
    fun `large mutant and retry limits stay positive and saturate`(@TempDir dir: File) {
        val limits = mutableListOf<Long?>()
        var attempts = 0
        val runner = MutationRunner(
            runTests = { mutant, limit ->
                limits += limit
                if (mutant != NO_MUTANT && ++attempts == 1) RunResult.TimedOut else passing
            },
            timeoutFloorMillis = Long.MAX_VALUE,
            maxParallelForks = 2,
        )

        runner.run(mutants.take(1), File(dir, "report.tsv"))

        assertEquals(Long.MAX_VALUE, runner.timeoutFor(Long.MAX_VALUE))
        // 기준 실행, 첫 실행, 대조 실행, 끝까지 돈 반복 실행.
        assertEquals(listOf(null) + List(3) { Long.MAX_VALUE }, limits)
    }

    @Test
    fun `parallel runs overlap but the report keeps the catalog order`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val running = AtomicInteger()
        val mostAtOnce = AtomicInteger()
        val oneDone = CountDownLatch(1)
        val zeroStarted = CountDownLatch(1)
        val runTests = { mutant: String, _: Long? ->
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            if (mutant == "#0") zeroStarted.countDown()
            // #0은 #1이 끝나기를, #1은 #0이 시작하기를 기다려 둘이 반드시 겹치고, 뒤 변이체가 먼저 끝남.
            if (mutant == "#0") assertTrue(oneDone.await(2, TimeUnit.MINUTES), "#1 did not run beside #0")
            if (mutant == "#1") assertTrue(zeroStarted.await(2, TimeUnit.MINUTES), "#0 did not run beside #1")
            running.decrementAndGet()
            if (mutant == "#1") oneDone.countDown()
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
    fun `each verdict is reported while the rest still run`(@TempDir dir: File) {
        val firstReported = CountDownLatch(1)
        val reported = mutableListOf<Pair<Int, Int>>()
        val runTests = { mutant: String, _: Long? ->
            // 마지막 변이체는 첫 판정을 알린 뒤에야 끝남. 다 판정한 뒤에 몰아서 알리면 여기서 기다리다 실패함.
            if (mutant == "#3") assertTrue(firstReported.await(2, TimeUnit.MINUTES), "the first verdict was not reported")
            passing
        }

        MutationRunner(runTests, progress = { judged, total -> reported += judged to total; firstReported.countDown() })
            .run(mutants, File(dir, "report.tsv"))

        assertEquals(listOf(1 to 4, 2 to 4, 3 to 4, 4 to 4), reported)
    }

    @Test
    fun `heartbeat waiters are released when the run returns or throws`(@TempDir dir: File) {
        for (abort in listOf(false, true)) {
            val waiting = ArrayBlockingQueue<CountDownLatch>(1)
            val signals = mutableListOf<CountDownLatch>()
            val failure = IllegalStateException("test run aborted")
            val runner = MutationRunner(
                awaitHeartbeat = { finished, _ -> waiting.offer(finished) },
                runTests = { mutant, _ ->
                    // The waiter registers before the run ends. Its completion can then be checked synchronously.
                    val signal = checkNotNull(waiting.poll(10, TimeUnit.SECONDS)) { "heartbeat waiter did not start" }
                    assertEquals(1L, signal.count, "heartbeat waiter was released before the run ended")
                    signals += signal
                    if (abort && mutant != NO_MUTANT) throw failure
                    passing
                },
            )
            val report = dir.resolve("heartbeat-$abort.tsv")
            if (abort) assertEquals(failure, assertThrows<IllegalStateException> { runner.run(mutants.take(1), report) })
            else runner.run(mutants.take(1), report)

            assertEquals(2, signals.size)
            assertTrue(signals.all { it.count == 0L }, "heartbeat waiters still pending after the run")
        }
    }

    @Test
    fun `a long run is reported every interval while short runs stay quiet`(@TempDir dir: File) {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val reported = Semaphore(0)
        val clock = FakeClock()
        val runTests = { mutant: String, _: Long? ->
            // 오래 걸리는 기준 실행. 간격이 두 번 지나 알림을 받은 뒤에야 끝남. 알리지 않으면 여기서 기다리다 실패함.
            if (mutant == NO_MUTANT) {
                clock.tick()
                assertTrue(reported.tryAcquire(1, 2, TimeUnit.MINUTES), "not reported")
                clock.tick()
                assertTrue(reported.tryAcquire(1, 2, TimeUnit.MINUTES), "not reported")
            }
            passing
        }

        MutationRunner(
            runTests,
            stillRunning = { lines += it; reported.release() },
            heartbeatMillis = 1_000,
            nanoTime = clock::nanoTime,
            awaitHeartbeat = clock::await,
        ).run(mutants, File(dir, "report.tsv"))

        // 바로 끝난 변이체 실행은 알리지 않음. 기준 실행은 시간 제한이 없음.
        assertEquals(
            listOf(
                "mutakt: the test run without mutants is still running after 1s (no time limit)",
                "mutakt: the test run without mutants is still running after 2s (no time limit)",
            ),
            lines,
        )
    }

    @Test
    fun `the second try after a timeout and the run without mutants before it are reported too`(@TempDir dir: File) {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val reported = Semaphore(0)
        val clock = FakeClock()
        var tries = 0
        val runTests = { mutant: String, timeoutMillis: Long? ->
            // 기준 실행 뒤의 실행은 모두 오래 걸림. 알림을 한 번 받은 뒤에야 끝남.
            if (timeoutMillis != null) {
                clock.tick()
                assertTrue(reported.tryAcquire(2, TimeUnit.MINUTES), "not reported")
            }
            // #0은 처음 실행만 시간 제한을 넘김.
            if (mutant == "#0" && ++tries == 1) RunResult.TimedOut else passing
        }

        MutationRunner(
            runTests,
            stillRunning = { lines += it; reported.release() },
            heartbeatMillis = 1_000,
            nanoTime = clock::nanoTime,
            awaitHeartbeat = clock::await,
        ).run(mutants.take(1), File(dir, "report.tsv"))

        // 처음 실행, 남긴 상태를 보는 변이체 없는 실행, 반복 실행 순임. 기준 실행이 바로 끝나 시간 제한은 여유 5초뿐임.
        // 대조 실행이 1초 걸려 반복 실행의 제한은 max(2L = 10s, 6 × 1s + 5s) = 11s임.
        assertEquals(
            listOf(
                "mutakt: mutant #0 is still running after 1s (time limit 5s)",
                "mutakt: the test run without mutants is still running after 1s (time limit 10s)",
                "mutakt: mutant #0 is still running after 1s (time limit 11s)",
            ),
            lines,
        )
    }

    /**
     * 기준 실행이 1초라 L = 8_000, 2L = 16_000임. 변이체 실행의 시간은 [duration]이 정함. 변이체 없는 실행은 시도가 아니라
     * 한 번의 대조 실행마다 번호를 매겨(기준 실행이 1, 첫 대조 실행이 2) 제한을 넘겨 올려 돌린 시도가 같은 번호를 씀.
     */
    private fun clocked(
        clock: RunClock,
        calls: MutableList<Pair<String, Long?>> = mutableListOf(),
        warnings: MutableList<String> = mutableListOf(),
        duration: (mutant: String, index: Int) -> Long,
        outcome: (mutant: String) -> RunResult = { passing },
    ): MutationRunner {
        val counts = mutableMapOf<String, Int>()
        var lastControlTimedOut = false
        val runTests = { mutant: String, limit: Long? ->
            calls += mutant to limit
            val retry = mutant == NO_MUTANT && lastControlTimedOut
            val index = if (retry) counts.getValue(mutant) else counts.merge(mutant, 1, Int::plus)!!
            val timedOut = clock.spend(if (limit == null) 1_000 else duration(mutant, index), limit)
            if (mutant == NO_MUTANT) lastControlTimedOut = timedOut
            if (timedOut) RunResult.TimedOut else outcome(mutant)
        }
        return MutationRunner(runTests, warn = { warnings += it }, nanoTime = clock::nanoTime)
    }

    @Test
    fun `a mutant as slow as the busy runs without mutants around it is not timed out`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        val warnings = mutableListOf<String>()
        // 기준 실행 뒤의 모든 실행이 20초 걸림. 변이체도 대조 실행과 같은 속도임.
        clocked(RunClock(), calls, warnings, duration = { _, _ -> 20_000 }).run(mutants, report)

        assertEquals(List(4) { Status.SURVIVED }, MutationReport.read(report).map { it.status })
        assertEquals(listOf<Long?>(8_000, 125_000), calls.filter { it.first == "#1" }.map { it.second })
        assertEquals(4, warnings.count { "did not finish within" in it }, warnings.toString())
    }

    @Test
    fun `the monotonic clock origin does not change a slow mutant's time limit or verdict`(@TempDir dir: File) {
        for (origin in listOf(0L, TimeUnit.DAYS.toMillis(1))) {
            val clock = RunClock()
            clock.spend(origin, null)
            val calls = mutableListOf<Pair<String, Long?>>()
            val report = dir.resolve("origin-$origin.tsv")
            clocked(clock, calls, duration = { mutant, _ -> if (mutant == NO_MUTANT) 1_000 else 20_000 })
                .run(mutants.take(1), report)

            assertEquals(Status.TIMED_OUT, MutationReport.read(report).single().status, "clock origin $origin")
            assertEquals(8_000L, calls.first { it.first != NO_MUTANT }.second, "clock origin $origin")
        }
    }

    @Test
    fun `a repeat exactly four times as long as its following control confirms a timeout`(@TempDir dir: File) {
        // The first repeat gets 16,000 ms. The second gets 29,000 or 29,006 ms
        // depending on the preceding control. Both controls have to meet the ratio.
        val scenarios = listOf(
            listOf(1_000L, 4_000L, 7_250L) to Status.TIMED_OUT,
            listOf(1_000L, 4_001L, 7_252L) to Status.UNSTABLE,
        )
        for ((controls, expected) in scenarios) {
            val report = dir.resolve("$expected.tsv")
            clocked(RunClock(), duration = { mutant, index ->
                if (mutant == NO_MUTANT) controls.getOrElse(index - 2) { controls.last() } else NEVER_MILLIS
            }).run(mutants.take(1), report)

            assertEquals(expected, MutationReport.read(report).single().status)
        }
    }

    @Test
    fun `a mutant that never ends is timed out when it outlasts the runs without mutants around it four times`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        val runner = clocked(
            RunClock(), calls,
            duration = { mutant, _ -> if (mutant == "#1") NEVER_MILLIS else if (mutant == NO_MUTANT) 10_000 else 1_000 },
                    )

        runner.run(mutants, report)

        assertEquals(
            listOf(Status.SURVIVED, Status.TIMED_OUT, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        // 대조 실행이 10초라 반복의 제한은 6 × 10s + 5s = 65s임. 첫 실행, 앞 대조, 반복, 뒤 대조 라운드가 연달아 두 번 확인되어야 함. 앞 라운드의 뒤 대조가 다음 라운드의 앞 대조를 겸함.
        // 마지막 라운드는 대조 실행 없이 반복을 연달아 두 번 돌림.
        assertEquals(
            listOf(NO_MUTANT, "#0", "#1", NO_MUTANT, "#1", NO_MUTANT, "#1", "#1", NO_MUTANT, "#2", "#3"),
            calls.map { it.first },
        )
        assertEquals(listOf<Long?>(8_000, 65_000, 65_000, 65_000), calls.filter { it.first == "#1" }.map { it.second })
    }

    @Test
    fun `a timeout caused by state that alternates between runs is unstable, never timed out`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        val clock = RunClock()
        // 끝까지 돈 실행이 표식을 남기고, 표식을 본 다음 실행은 그것을 치우고 끝나지 않음. 변이체와 상관없이 실행 순서만으로
        // 느려짐. 대조와 반복이 번갈아 돌면 반복만 늘 표식을 봄.
        var marker = false
        val runner = MutationRunner(
            runTests = { mutant, limit ->
                calls += mutant to limit
                val slow = marker
                marker = !slow
                if (clock.spend(if (slow) NEVER_MILLIS else 1_000, limit)) RunResult.TimedOut else passing
            },
            nanoTime = clock::nanoTime,
            failureRepeats = 5,
        )

        runner.run(mutants.take(1), report)

        val verdict = MutationReport.read(report).single()
        assertEquals(Status.UNSTABLE, verdict.status, verdict.killedBy.toString())
        assertTrue(verdict.killedBy.any { "right after its timed-out repeat" in it }, verdict.killedBy.toString())
        // 첫 실행, 앞 대조, 반복, 뒤 대조, 반복 두 번(대조 없이 연달아), 뒤 대조(표식 탓에 한 번 더).
        assertEquals(
            listOf(NO_MUTANT, "#0", NO_MUTANT, "#0", NO_MUTANT, "#0", "#0", NO_MUTANT, NO_MUTANT),
            calls.map { it.first },
        )
    }

    @Test
    fun `a run without mutants that slows down after the repeat gets one more round`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        // 대조 실행 10s, 40s, 40s, 40s. 둘째 대조가 느려져 첫 라운드는 확인하지 못함. 그 뒤 두 라운드가 확인함.
        val controls = listOf(10_000L, 40_000L, 40_000L, 40_000L)
        val runner = clocked(
            RunClock(), calls,
            duration = { mutant, index -> if (mutant == "#1") NEVER_MILLIS else if (mutant == NO_MUTANT) controls[index - 2] else 1_000 },
                    )

        runner.run(mutants.take(2), report)

        assertEquals(Status.TIMED_OUT, MutationReport.read(report)[1].status)
        assertEquals(listOf<Long?>(8_000, 65_000, 245_000, 245_000, 245_000), calls.filter { it.first == "#1" }.map { it.second })
    }

    @Test
    fun `a round that is not confirmed after a confirmed one starts counting again`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        // 대조 실행 10s, 10s, 40s, 40s, 40s. 첫 라운드는 확인하지만 둘째 라운드(반복 두 번)는 대조가 느려 확인하지 못함.
        val controls = listOf(10_000L, 10_000L, 40_000L, 40_000L, 40_000L)
        val runner = clocked(
            RunClock(), calls,
            duration = { mutant, index -> if (mutant == "#1") NEVER_MILLIS else if (mutant == NO_MUTANT) controls[index - 2] else 1_000 },
                    )

        runner.run(mutants.take(2), report)

        assertEquals(Status.TIMED_OUT, MutationReport.read(report)[1].status)
        assertEquals(
            listOf<Long?>(8_000, 65_000, 65_000, 65_000, 245_000, 245_000, 245_000),
            calls.filter { it.first == "#1" }.map { it.second },
        )
    }

    @Test
    fun `a timeout confirmed in only one round is not a timeout`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        // 첫 실행과 첫 반복은 끝나지 않지만 둘째 반복은 끝남. 한 라운드만 확인된 것은 시간 초과가 아님.
        val runner = clocked(
            RunClock(), calls,
            duration = { mutant, index -> if (mutant == "#1" && index <= 2) NEVER_MILLIS else 1_000 },
                    )

        runner.run(mutants.take(2), report)

        assertEquals(Status.SURVIVED, MutationReport.read(report)[1].status)
        assertEquals(3, calls.count { it.first == "#1" })
    }

    @Test
    fun `a timeout is not judged while the runs without mutants keep slowing down`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        val warnings = mutableListOf<String>()
        val controls = listOf(2_000L, 10_000L, 40_000L)
        val runner = clocked(
            RunClock(), calls, warnings,
            duration = { mutant, index -> if (mutant == "#1") NEVER_MILLIS else if (mutant == NO_MUTANT) controls[index - 2] else 1_000 },
                    )

        runner.run(mutants.take(2), report)

        val verdict = MutationReport.read(report)[1]
        assertEquals(Status.UNSTABLE, verdict.status)
        assertTrue(verdict.killedBy.any { "the timeout was not confirmed" in it }, verdict.killedBy.toString())
        assertTrue(warnings.any { "the timeout was not confirmed" in it }, warnings.toString())
        assertEquals(3, calls.count { it.first == "#1" })
    }

    @Test
    fun `the attempt of a run without mutants that timed out counts toward its time`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val limits = mutableListOf<Long?>()
        val clock = RunClock()
        val runner = MutationRunner(
            runTests = { mutant, limit ->
                if (mutant == "#1") limits += limit
                // 대조 실행은 첫 시도(제한 16_000)에 시간을 넘기고 ×3으로 올린 시도는 1초에 끝남.
                val millis = when {
                    limit == null -> 1_000
                    mutant == "#1" -> NEVER_MILLIS
                    mutant == NO_MUTANT -> if (limit < 30_000) 100_000 else 1_000
                    else -> 1_000
                }
                if (clock.spend(millis, limit)) RunResult.TimedOut else passing
            },
            nanoTime = clock::nanoTime,
        )

        runner.run(mutants.take(2), report)

        assertEquals(Status.TIMED_OUT, MutationReport.read(report)[1].status)
        // 대조 실행이 첫 시도에 16_000을 쓴 것도 센 6 × 16_000 + 5_000.
        assertEquals(listOf<Long?>(8_000, 101_000, 101_000, 101_000), limits)
    }

    @Test
    fun `a repeat that timed out before its tests started is never a timeout`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        val warnings = mutableListOf<String>()
        var mutantRuns = 0
        val clock = RunClock()
        val runner = MutationRunner(
            runTests = { mutant, limit ->
                clock.spend(1_000, limit)
                calls += mutant to limit
                when {
                    mutant != "#1" -> passing
                    ++mutantRuns == 1 -> RunResult.TimedOut
                    else -> RunResult.TimedOutBeforeTests
                }
            },
            warn = { warnings += it },
            nanoTime = clock::nanoTime,
        )

        runner.run(mutants.take(2), report)

        val verdict = MutationReport.read(report)[1]
        assertEquals(Status.UNSTABLE, verdict.status)
        assertTrue(verdict.killedBy.any { "before its tests started" in it }, verdict.killedBy.toString())
        // 첫 실행과 두 라운드.
        assertEquals(3, mutantRuns)
    }

    @Test
    fun `failure verification gives the repeat a limit relative to the run without mutants before it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val calls = mutableListOf<Pair<String, Long?>>()
        // 첫 실행만 1초에 실패하고, 그 뒤의 대조·반복 실행은 모두 30초 걸림.
        val runner = clocked(
            RunClock(), calls,
            duration = { mutant, index -> if (mutant == NO_MUTANT || (mutant == "#1" && index > 1)) 30_000 else 1_000 },
            outcome = { mutant -> if (mutant == "#1") failing else passing },
        )

        runner.run(mutants, report)

        // 지금까지 규칙이면 반복이 2L = 16_000에 걸려 UNSTABLE이 됨.
        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(report).map { it.status },
        )
        assertEquals(listOf<Long?>(8_000, 185_000), calls.filter { it.first == "#1" }.map { it.second })
    }

    @Test
    fun `a run without mutants that fails once during timeout verification leaves the mutant unstable`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        var controls = 0
        val runTests = { mutant: String, _: Long? ->
            when {
                mutant == "#1" -> RunResult.TimedOut
                // 시간 초과 뒤의 첫 대조(C1)만 한 번 실패함.
                mutant == NO_MUTANT && ++controls == 2 -> failing
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(Status.UNSTABLE, MutationReport.read(report)[1].status)
        assertTrue(warnings.any { "flaky" in it }, warnings.toString())
        assertTrue(warnings.any { "did not pass before timeout verification" in it }, warnings.toString())
    }

    @Test
    fun `parallel timeout and assertion verification associate controls with their own mutant`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val started = CountDownLatch(2)
        val attempts = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val controls = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val runner = MutationRunner(runTests = { id, _ ->
            if (id == NO_MUTANT) passing else {
                if (attempts.merge(id, 1, Int::plus) == 1) {
                    started.countDown()
                    check(started.await(30, TimeUnit.SECONDS))
                }
                if (id == "#0") RunResult.TimedOut else RunResult.Finished(1, 1, listOf("mutant-test"))
            }
        }, maxParallelForks = 2, runControlTests = { owner, _ ->
            val attempt = controls.merge(owner, 1, Int::plus)
            if (owner == "#0" && attempt == 1) RunResult.Finished(1, 1, listOf("timeout-control-test")) else passing
        })
        runner.run(mutants.take(2), report)
        assertEquals(listOf(Status.UNSTABLE, Status.KILLED), MutationReport.read(report).map { it.status })
        assertEquals(mapOf("#0" to 2, "#1" to 2), controls.toMap())
    }

    @Test
    fun `a parallel timeout is confirmed alone with one run without mutants before and after`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val running = mutableListOf<String>()
        val log = mutableListOf<Pair<String, List<String>>>()
        val runTests = { mutant: String, _: Long? ->
            synchronized(running) {
                running += mutant
                log += mutant to running.toList()
            }
            Thread.sleep(50)
            synchronized(running) { running -= mutant }
            if (mutant == "#0") RunResult.TimedOut else passing
        }

        MutationRunner(runTests, maxParallelForks = 2).run(mutants, report)

        assertEquals(Status.TIMED_OUT, MutationReport.read(report)[0].status)
        // 기준 실행과 확인의 대조 실행(C1, C2, C3)은 혼자 돌고, 반복 실행도 혼자 돎.
        assertEquals(List(4) { listOf(NO_MUTANT) }, log.filter { it.first == NO_MUTANT }.map { it.second })
        val own = log.filter { it.first == "#0" }
        assertEquals(4, own.size)
        assertTrue(own.drop(1).all { it.second == listOf("#0") }, own.toString())
        assertEquals(
            listOf(NO_MUTANT, "#0", NO_MUTANT, "#0", NO_MUTANT, "#0", "#0", NO_MUTANT),
            log.map { it.first }.filter { it == NO_MUTANT || it == "#0" },
        )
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

    @Test
    fun `a test task skipped without mutants leaves the mutants unjudged`(@TempDir dir: File) {
        assertThrows<TestTaskSkippedException> {
            MutationRunner({ _, _ -> RunResult.TestTaskSkipped }).run(listOf(Mutant("#0", "NegateComparison", "A.kt", 1, 1)), File(dir, "report.tsv"))
        }
    }

    @Test
    fun `a test task skipped during mutation runs stops judging`(@TempDir dir: File) {
        val failure = assertThrows<IllegalStateException> {
            MutationRunner({ id, _ -> if (id == NO_MUTANT) RunResult.Finished(1, 0) else RunResult.TestTaskSkipped })
                .run(listOf(Mutant("#0", "NegateComparison", "A.kt", 1, 1)), File(dir, "report.tsv"))
        }
        assertTrue("onlyIf" in failure.message!!, failure.message)
    }

    @Test
    fun `a baseline stopped by the task timeout is told apart from a JVM that ended without results`(@TempDir dir: File) {
        val failure = assertThrows<BaselineFailedException> {
            MutationRunner({ _, _ -> RunResult.StoppedByGradle(GradleStop.TASK_TIMEOUT, 5_000) }, testTimeoutMillis = 10_000)
                .run(mutants, File(dir, "report.tsv"))
        }
        assertTrue("did not finish within 5s" in failure.message!!, failure.message)
        assertFalse("System.exit" in failure.message!!, failure.message)
    }

    @Test
    fun `a Gradle timeout without a recorded duration uses the configured limit when available`(@TempDir dir: File) {
        val stopped = RunResult.StoppedByGradle(GradleStop.TASK_TIMEOUT, null)
        val report = File(dir, "report.tsv")
        fun message(limit: Long?): String {
            val failure = assertThrows<BaselineFailedException> {
                MutationRunner({ _, _ -> stopped }, testTimeoutMillis = limit).run(mutants, report)
            }
            assertFalse(report.exists())
            return failure.message!!
        }

        val configured = message(125)
        assertTrue("did not finish within 125ms" in configured, configured)
        val unknown = message(null)
        assertTrue("test task timed out" in unknown, unknown)
        assertFalse("null" in unknown, unknown)
    }

    @Test
    fun `a baseline stopped by a lock wait is run once more and then judging goes on`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        var baselineRuns = 0
        MutationRunner({ mutant, _ ->
            if (mutant == NO_MUTANT && baselineRuns++ == 0) RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null) else passing
        }).run(mutants, report)
        assertEquals(List(4) { Status.SURVIVED }, MutationReport.read(report).map { it.status })

        val failure = assertThrows<BaselineFailedException> {
            MutationRunner({ _, _ -> RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null) }).run(mutants, File(dir, "again.tsv"))
        }
        assertTrue("waiting for a lock held by another Gradle build" in failure.message!!, failure.message)
        assertFalse("System.exit" in failure.message!!, failure.message)
    }

    @Test
    fun `a mutant run stopped by a lock wait is not a verdict and a passing repeat judges it`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        var firstTry = true
        val runTests = { mutant: String, _: Long? ->
            if (mutant == "#1" && firstTry) { firstTry = false; RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null) } else passing
        }

        MutationRunner(runTests, nanoTime = { 0L }).run(mutants, report)

        assertEquals(List(4) { Status.SURVIVED }, MutationReport.read(report).map { it.status })
    }

    @Test
    fun `a repeat that Gradle keeps stopping is unstable, never a confirmed timeout`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        val runTests = { mutant: String, _: Long? ->
            if (mutant == "#1") RunResult.StoppedByGradle(GradleStop.TASK_TIMEOUT, 5_000) else passing
        }

        MutationRunner(runTests, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(listOf(Status.SURVIVED, Status.UNSTABLE, Status.SURVIVED, Status.SURVIVED), MutationReport.read(report).map { it.status })
        assertTrue(warnings.any { "Gradle stopped the repeat" in it && "not mutakt's limit" in it }, warnings.toString())
    }

    @Test
    fun `a control run stopped by Gradle once warns and judging goes on`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        val warnings = mutableListOf<String>()
        var controls = 0
        val runTests = { mutant: String, _: Long? ->
            when {
                mutant == NO_MUTANT -> if (controls++ == 1) RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null) else passing
                mutant == "#1" -> failing
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, report)

        assertEquals(listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED), MutationReport.read(report).map { it.status })
        assertTrue(warnings.any { "stopped by Gradle" in it && "mutant #1" in it }, warnings.toString())
    }

    @Test
    fun `with parallel runs a first run stopped by Gradle is judged by its isolated repeat like a serial run`(@TempDir dir: File) {
        val runsOfFirstMutant = AtomicInteger()
        val runTests = { mutant: String, _: Long? ->
            if (mutant == "#1" && runsOfFirstMutant.incrementAndGet() == 1) RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null) else passing
        }

        MutationRunner(runTests, maxParallelForks = 2, nanoTime = { 0L }).run(mutants, File(dir, "report.tsv"))

        assertEquals(List(4) { Status.SURVIVED }, MutationReport.read(File(dir, "report.tsv")).map { it.status })
    }

    @Test
    fun `a failure repeat stopped by Gradle once is run again and the failure still kills`(@TempDir dir: File) {
        val runsOfFirstMutant = AtomicInteger()
        val runTests = { mutant: String, _: Long? ->
            when {
                // 첫 실행과 둘째 반복의 재실행은 같은 실패, 첫 반복은 Gradle이 멈춤.
                mutant == "#1" -> if (runsOfFirstMutant.incrementAndGet() == 2) RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null) else failing
                else -> passing
            }
        }

        MutationRunner(runTests, nanoTime = { 0L }).run(mutants, File(dir, "report.tsv"))

        assertEquals(
            listOf(Status.SURVIVED, Status.KILLED, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(File(dir, "report.tsv")).map { it.status },
        )
    }

    @Test
    fun `a failure repeat that Gradle stops twice is unstable and names the Gradle stop`(@TempDir dir: File) {
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val runsOfFirstMutant = AtomicInteger()
        val runTests = { mutant: String, _: Long? ->
            when {
                mutant == "#1" -> if (runsOfFirstMutant.incrementAndGet() == 1) failing else RunResult.StoppedByGradle(GradleStop.LOCK_TIMEOUT, null)
                else -> passing
            }
        }

        MutationRunner(runTests, warn = { warnings += it }, nanoTime = { 0L }).run(mutants, File(dir, "report.tsv"))

        assertEquals(
            listOf(Status.SURVIVED, Status.UNSTABLE, Status.SURVIVED, Status.SURVIVED),
            MutationReport.read(File(dir, "report.tsv")).map { it.status },
        )
        assertTrue(warnings.any { "Gradle stopped the isolated repeat" in it }, warnings.toString())
    }
}
