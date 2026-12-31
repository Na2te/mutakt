package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

class LockWatchTest {
    @Test
    fun `losing a second lock reports its path and stops the run immediately`(@TempDir dir: File) {
        val log = File(dir, "watch.log")
        val child = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
            LostLockRunner::class.java.name, dir.path,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS))
            assertEquals(EXIT_LOCK_LOST, child.exitValue(), log.readText())
            assertTrue(log.readLines().any {
                "second.lock was deleted or replaced" in it && "no further mutants are judged" in it
            })
        } finally {
            child.destroyForcibly().waitFor()
        }
    }
}

internal object LostLockRunner {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args.single())
        val held = File(dir, "first.lock") to { true }
        val lost = File(dir, "second.lock") to { false }
        LockWatch(listOf(held, lost), dir).check()
        error("run continued after the lock was lost")
    }
}
