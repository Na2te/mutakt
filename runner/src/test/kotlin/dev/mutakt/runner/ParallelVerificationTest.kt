package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ParallelVerificationTest {
    private val mutants = listOf("#0", "#1").map { Mutant(it, "NegateComparison", "A.kt", 1, 1) }
    private val pass = RunResult.Finished(1, 0)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a shared file collision does not become a confirmed kill`(timeout: Boolean, @TempDir dir: File) {
        val acquired = CountDownLatch(1)
        val collided = CountDownLatch(1)
        val runs = AtomicInteger()
        val active = AtomicInteger()
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ ->
            val concurrency = active.incrementAndGet()
            try {
                if (id == NO_MUTANT) {
                    assertEquals(1, concurrency, "control must run alone")
                    pass
                } else if (id == "#0") {
                    FileChannel.open(File(dir, "shared.lock").toPath(), CREATE, WRITE).use { channel ->
                        channel.lock().use {
                            acquired.countDown()
                            check(collided.await(2, TimeUnit.MINUTES))
                        }
                    }
                    pass
                } else if (runs.incrementAndGet() == 1) {
                    check(acquired.await(2, TimeUnit.MINUTES))
                    try {
                        FileChannel.open(File(dir, "shared.lock").toPath(), CREATE, WRITE).use { channel ->
                            assertThrows(OverlappingFileLockException::class.java) { channel.tryLock() }
                        }
                        if (timeout) RunResult.TimedOut else RunResult.Finished(0, 1, listOf("shared lock"))
                    } finally { collided.countDown() }
                } else {
                    assertEquals(1, concurrency, "retry must run alone")
                    FileChannel.open(File(dir, "shared.lock").toPath(), CREATE, WRITE).use { it.lock().close() }
                    pass
                }
            } finally { active.decrementAndGet() }
        }, maxParallelForks = 2).run(mutants, report)
        assertEquals(listOf(Status.SURVIVED, Status.UNSTABLE), MutationReport.read(report).map { it.status })
        assertEquals(2, runs.get())
    }

    @Test
    fun `a parallel timeout must reproduce alone between passing controls`(@TempDir dir: File) {
        val active = AtomicInteger()
        val repeats = AtomicInteger()
        val sequence = java.util.Collections.synchronizedList(mutableListOf<String>())
        val report = File(dir, "report.tsv")
        MutationRunner({ id, _ ->
            val concurrency = active.incrementAndGet()
            sequence += id
            try {
                if (id == NO_MUTANT) { assertEquals(1, concurrency); pass }
                else if (id == "#0") {
                    if (repeats.incrementAndGet() == 2) assertEquals(1, concurrency)
                    RunResult.TimedOut
                } else { Thread.sleep(30); pass }
            } finally { active.decrementAndGet() }
        }, maxParallelForks = 2).run(mutants, report)
        assertEquals(listOf(Status.TIMED_OUT, Status.SURVIVED), MutationReport.read(report).map { it.status })
        // 마지막 라운드는 대조 실행 사이에 반복을 연달아 두 번 돌림.
        val repeated = sequence.indexOfLast { it == "#0" }
        assertEquals(listOf(NO_MUTANT, "#0", "#0", NO_MUTANT), sequence.subList(repeated - 2, repeated + 2))
    }
}
