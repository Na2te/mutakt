package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class CleanupDeadlineTest {
    @Test
    fun deadlinesExpireAtTheExactTickEvenAcrossClockWraparound() {
        assertFalse(RunTempDirectories.deadlineReached(9, 10))
        assertTrue(RunTempDirectories.deadlineReached(10, 10))
        assertTrue(RunTempDirectories.deadlineReached(11, 10))
        assertFalse(RunTempDirectories.deadlineReached(Long.MAX_VALUE, Long.MIN_VALUE))
        assertTrue(RunTempDirectories.deadlineReached(Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun cleanupBudgetsAreAddedToTheMonotonicClockInNanoseconds() {
        fun checkBudget(nanos: Long, calculate: () -> Long) {
            val before = System.nanoTime()
            val origin = calculate() - nanos
            val after = System.nanoTime()
            assertTrue(origin in before..after, "Deadline should be $nanos ns after the clock reading")
        }
        checkBudget(137_000_000) { RunTempDirectories.deadlineAfter(137) }
        checkBudget(1_000_000_000) { RunTempDirectories.deadlineAfterOneSecond() }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun expiredCleanupStopsOnABusyFileButStillAttemptsTheFirstDelete(@TempDir base: Path) {
        val file = Files.writeString(base.resolve("busy"), "test")
        val deadline = System.nanoTime()
        FileInputStream(file.toFile()).use {
            val task = FutureTask { RunTempDirectories.deleteUntil(file, deadline) }
            val worker = Thread(task, "expired-cleanup").apply { start() }
            try {
                assertFalse(task.get(5, TimeUnit.SECONDS))
                assertTrue(Files.exists(file))
            } finally {
                worker.interrupt()
                worker.join(5_000)
            }
        }
        assertTrue(RunTempDirectories.deleteUntil(file, deadline))
        assertTrue(Files.notExists(file))
    }
}
