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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MutationRunnerTest {
    private val mutants = (0..3).map { Mutant("#$it", "NegateComparison", "A.kt", it + 1, 1) }
    private val passing = RunResult.Finished(succeeded = 2, failed = 0)
    private val failing = RunResult.Finished(succeeded = 1, failed = 1)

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
        // 끝까지 돌지 못한 실행 바로 뒤에만 변이체 없이 다시 돌림. 시간 초과한 변이체는 한 번 더 돌림.
        assertEquals(
            listOf(NO_MUTANT, "#0", "#1", NO_MUTANT, "#1", NO_MUTANT, "#2", NO_MUTANT, "#3"),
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

        MutationRunner(runTests).run(mutants, report)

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

        MutationRunner(runTests).run(mutants, report)

        assertEquals(Status.SURVIVED, MutationReport.read(report)[1].status)
    }

    @Test
    fun `a run without mutants that times out too says the machine may be too busy`(@TempDir dir: File) {
        var runsWithoutMutants = 0
        // 기준 실행 뒤로 PC가 아주 바빠져 시간 제한이 있는 실행은 모두 시간을 넘김.
        val busy = MutationRunner(runTests = { mutant, limit ->
            if (mutant == NO_MUTANT) runsWithoutMutants++
            if (limit == null) passing else RunResult.TimedOut
        })

        // 판정을 멈추는 사이에도 다음 변이체가 돌아 변이체 없는 실행이 늘 수 있어 변이체를 하나만 둠.
        val error = assertThrows<IllegalStateException> { busy.run(mutants.take(1), File(dir, "report.tsv")) }

        assertTrue("too busy" in error.message!!, error.message)
        // 테스트가 실패하지는 않았으니 남은 상태 탓으로만 알리지 않음.
        assertFalse("no longer pass" in error.message!!, error.message)
        // 기준 실행과 #0 뒤에 한 번뿐임. 변이체 없는 실행이 시간을 넘기면 다시 돌리지 않음.
        assertEquals(2, runsWithoutMutants)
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

        // 처음 기준 실행도, 시간 초과한 #0의 두 실행 뒤마다 다시 돌린 실행도 다른 실행과 겹치지 않음.
        assertEquals(List(3) { listOf(NO_MUTANT) }, runningAtStart.filter { NO_MUTANT in it })
    }

    @Test
    fun `a suite where no test passes stops before judging mutants`(@TempDir dir: File) {
        val skippedOnly = MutationRunner(runTests = { _, _ -> RunResult.Finished(succeeded = 0, failed = 0) })

        val error = assertThrows<IllegalStateException> { skippedOnly.run(mutants, File(dir, "report.tsv")) }

        assertTrue("no test passed" in error.message!!, error.message)
        assertTrue(error is BaselineFailedException)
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
        val runner = MutationRunner(
            runTests = { _, limit -> limits += limit; RunResult.TimedOut },
            testTimeoutMillis = Long.MAX_VALUE / 2 + 1,
            testMaxParallelForks = 2,
        )

        assertThrows<IllegalStateException> { runner.run(mutants.take(1), File(dir, "report.tsv")) }
        assertEquals(listOf(Long.MAX_VALUE), limits)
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
        assertEquals(listOf(null, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE), limits)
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
    fun `each verdict is reported while the rest still run`(@TempDir dir: File) {
        val firstReported = CountDownLatch(1)
        val reported = mutableListOf<Pair<Int, Int>>()
        val runTests = { mutant: String, _: Long? ->
            // 마지막 변이체는 첫 판정을 알린 뒤에야 끝남. 다 판정한 뒤에 몰아서 알리면 여기서 기다리다 실패함.
            if (mutant == "#3") assertTrue(firstReported.await(10, TimeUnit.SECONDS), "the first verdict was not reported")
            passing
        }

        MutationRunner(runTests, progress = { judged, total -> reported += judged to total; firstReported.countDown() })
            .run(mutants, File(dir, "report.tsv"))

        assertEquals(listOf(1 to 4, 2 to 4, 3 to 4, 4 to 4), reported)
    }

    @Test
    fun `a long run is reported every interval while short runs stay quiet`(@TempDir dir: File) {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val reported = Semaphore(0)
        val runTests = { mutant: String, _: Long? ->
            // 오래 걸리는 기준 실행. 알림을 두 번 받은 뒤에야 끝남. 알리지 않으면 여기서 기다리다 실패함.
            if (mutant == NO_MUTANT) assertTrue(reported.tryAcquire(2, 10, TimeUnit.SECONDS), "not reported")
            passing
        }

        MutationRunner(runTests, stillRunning = { lines += it; reported.release() }, heartbeatMillis = 1_000)
            .run(mutants, File(dir, "report.tsv"))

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
        var tries = 0
        val runTests = { mutant: String, timeoutMillis: Long? ->
            // 기준 실행 뒤의 실행은 모두 오래 걸림. 알림을 한 번 받은 뒤에야 끝남.
            if (timeoutMillis != null) assertTrue(reported.tryAcquire(10, TimeUnit.SECONDS), "not reported")
            // #0은 처음 실행만 시간 제한을 넘김.
            if (mutant == "#0" && ++tries == 1) RunResult.TimedOut else passing
        }

        MutationRunner(runTests, stillRunning = { lines += it; reported.release() }, heartbeatMillis = 1_000)
            .run(mutants.take(1), File(dir, "report.tsv"))

        // 처음 실행, 남긴 상태를 보는 변이체 없는 실행, 두 배의 제한으로 다시 돌린 실행 순임. 기준 실행이 바로 끝나
        // 시간 제한은 여유 5초뿐임.
        assertEquals(
            listOf(
                "mutakt: mutant #0 is still running after 1s (time limit 5s)",
                "mutakt: the test run without mutants is still running after 1s (time limit 10s)",
                "mutakt: mutant #0 is still running after 1s (time limit 10s)",
            ),
            lines,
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
}
