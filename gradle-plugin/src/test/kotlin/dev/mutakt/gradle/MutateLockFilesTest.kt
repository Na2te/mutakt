package dev.mutakt.gradle

import dev.mutakt.testing.checkLockFailures
import dev.mutakt.testing.checkLockHandoff
import dev.mutakt.testing.checkLockIO
import dev.mutakt.testing.checkLockVerificationFailure
import dev.mutakt.testing.checkReleaseFailure
import dev.mutakt.testing.checkReplacedLockFile
import dev.mutakt.testing.checkStalledLockRead
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * 다른 프로세스에서 [MutateFileLock]을 잡아 봄. 잡으면 놓고 `ACQUIRED`를 찍고 0, 못 잡으면 `BUSY`를 찍고 [PROBE_BUSY]로 끝남. 예외로
 * 끝나면 둘 다 아니어서 시험이 잠금이 지켜졌다고 잘못 보지 않음.
 */
object MutateLockProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val lock = MutateFileLock.acquire(File(args[0]))
        lock?.close()
        println(if (lock != null) "ACQUIRED" else "BUSY")
        kotlin.system.exitProcess(if (lock != null) 0 else PROBE_BUSY)
    }
}

/** [MutateLockProbe]가 잠금을 잡지 못했을 때의 종료 코드. 예외로 끝난 JVM의 1과 가름. */
internal const val PROBE_BUSY = 3

class MutateLockFilesTest {
    @Test
    fun `a replacement of the same length cannot stand in for the locked file`(@TempDir dir: File) =
        checkReplacedLockFile(dir) { file, tryLock -> MutateFileLock.acquire(file, tryLock) }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `an empty replacement is rejected at EOF and the lock can be retried`(@TempDir dir: File) =
        checkReplacedLockFile(dir, empty = true) { file, tryLock -> MutateFileLock.acquire(file, tryLock) }

    @Test
    fun `a change of lock owner preserves other byte ranges`(@TempDir dir: File) =
        checkLockHandoff(dir) { MutateFileLock.acquire(it) }

    @Test
    fun `failed lock attempts preserve ownership and permit retries`(@TempDir dir: File) =
        checkLockFailures(dir) { file, tryLock -> MutateFileLock.acquire(file, tryLock) }

    @Test
    fun `a failed lock release is reported after closing the channel and permits a retry`(@TempDir dir: File) =
        checkReleaseFailure(dir) { file, tryLock -> MutateFileLock.acquire(file, tryLock) }

    @Test
    fun `a lock can be read in pieces and a failed flush cannot leave it held`(@TempDir dir: File) =
        checkLockIO(dir) { MutateFileLock.acquire(it) }

    @Test
    fun `failure to reopen the lock for verification does not leave it held`(@TempDir dir: File) =
        checkLockVerificationFailure(dir) { MutateFileLock.acquire(it) }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a stalled lock token read returns without claiming the file and permits a retry`(@TempDir dir: File) =
        checkStalledLockRead(dir) { MutateFileLock.acquire(it) }

    @Test
    fun `a held lock stays held for other processes, also after failed attempts in this JVM`(@TempDir dir: File) {
        // POSIX의 잠금은 프로세스에 걸려, 같은 파일의 기술자를 하나라도 닫으면 풀림. 다른 프로세스로 확인함.
        val lockFile = File(dir, ".gradle/mutakt/locks/a.mutate.lock")
        val held = MutateFileLock.acquire(lockFile)!!
        try {
            assertEquals("BUSY", probe(lockFile), "another process took the lock right after it was taken")
            assertNull(MutateFileLock.acquire(lockFile))
            assertNull(MutateFileLock.acquire(File(dir, ".gradle/mutakt/locks/../locks/a.mutate.lock")))
            assertEquals("BUSY", probe(lockFile), "a failed attempt in this JVM released the lock")
        } finally {
            held.close()
        }
        assertEquals("ACQUIRED", probe(lockFile), "the lock was not released")
    }

    @Test
    fun `a lock held by other code in this JVM is not released by attempts and is taken once it is let go`(@TempDir dir: File) {
        // 다른 클래스로더에 올라온 같은 클래스처럼 이 잠금의 기록 밖에서 같은 파일을 잠근 코드.
        val lockFile = File(dir, "locks/a.lock").apply { parentFile.mkdirs(); writeText("") }
        val outside = java.nio.channels.FileChannel.open(lockFile.toPath(), java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)
        val outsideLock = outside.lock(0, Long.MAX_VALUE, false)
        repeat(3) { assertNull(MutateFileLock.acquire(lockFile), "the lock was taken while other code held it") }
        assertEquals("BUSY", probe(lockFile), "an attempt released the lock other code held")

        outsideLock.release()
        outside.close()
        val held = MutateFileLock.acquire(lockFile)!!
        try {
            assertEquals("BUSY", probe(lockFile), "the lock taken after other code let go is not held")
        } finally {
            held.close()
        }
        assertEquals("ACQUIRED", probe(lockFile))
    }

    /**
     * 다른 JVM에서 [lockFile]을 잡아 보고 `ACQUIRED`나 `BUSY`를 돌려줌. 출력은 파일로 받아 기다림이 시간 제한을 지킴. 표식과
     * 종료 코드가 맞지 않으면(예외로 끝난 JVM 등) 시험을 실패시킴.
     */
    private fun probe(lockFile: File): String {
        val output = File.createTempFile("probe", ".txt", lockFile.parentFile.parentFile)
        try {
            val process = ProcessBuilder(
                listOfNotNull(
                    ProcessHandle.current().info().command().get(), System.getProperty("mutakt.testCoverageAgent"),
                    "-cp", System.getProperty("java.class.path"), MutateLockProbe::class.java.name, lockFile.path,
                ),
            ).redirectErrorStream(true).redirectOutput(output).start()
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor()
                error("the probe did not finish: ${output.readText()}")
            }
            val marker = output.readLines().lastOrNull { it == "ACQUIRED" || it == "BUSY" }
            val expectedExit = when (marker) {
                "ACQUIRED" -> 0
                "BUSY" -> PROBE_BUSY
                else -> error("the probe failed (exit ${process.exitValue()}): ${output.readText()}")
            }
            assertEquals(expectedExit, process.exitValue(), output.readText())
            return marker
        } finally {
            output.delete()
        }
    }

    @Test
    fun `the lock key follows the rule shared with the runner`() {
        // 러너의 WorkDirLockTest가 같은 입력에 같은 값을 확인함. 직접 띄운 러너가 같은 태스크 잠금을 찾는 근거임.
        assertEquals("083013889f7d3d57", MutateLockFiles.keyOf("/project/build/tmp/mutate"))
        assertEquals("5035ccb40aaaad14", MutateLockFiles.keyOf("/프로젝트/build/tmp/mutate"))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a held lock sees when its file is deleted or replaced, without releasing it`(@TempDir dir: File) {
        val lockFile = File(dir, ".gradle/mutakt/locks/a.mutate.lock")
        // 러너는 이 값이 그 이름의 파일에 그대로인지로 태스크 잠금을 지켜봄. 쥔 JVM이 읽으면 닫을 때 잠금이 풀려 놓은 뒤에 읽음.
        val token = MutateFileLock.acquire(lockFile)!!.use { it.token }
        assertEquals(token, lockFile.readText(Charsets.US_ASCII))
        MutateFileLock.acquire(lockFile)!!.use { held ->
            assertTrue(held.stillHeld())
            assertEquals("BUSY", probe(lockFile), "checking the lock released it")
            Files.delete(lockFile.toPath())
            assertFalse(held.stillHeld(), "a deleted lock file still counts as held")
            lockFile.writeText(held.token)
            assertFalse(held.stillHeld(), "a new file of the same name with the same value counts as the held one")
        }
        val other = File(dir, ".gradle/mutakt/locks/b.mutate.lock")
        MutateFileLock.acquire(other)!!.use { held ->
            val replacement = File(dir, "replacement").apply { writeText("") }
            Files.move(replacement.toPath(), other.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            assertFalse(held.stillHeld(), "a file moved over the lock file counts as the held one")
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a held lock file cannot be deleted, so it stays held`(@TempDir dir: File) {
        val lockFile = File(dir, ".gradle/mutakt/locks/a.mutate.lock")
        MutateFileLock.acquire(lockFile)!!.use { held ->
            assertThrows(IOException::class.java) { Files.delete(lockFile.toPath()) }
            assertTrue(held.stillHeld())
        }
    }

    @Test
    fun `lock files live outside the build directory and the task lock cannot be taken twice`(@TempDir dir: File) {
        val locks = MutateLockFiles(dir, File(dir, "build/tmp/mutate"))
        val key = MutateLockFiles.keyOf(File(dir, "build/tmp/mutate").canonicalPath)
        assertEquals(File(dir, ".gradle/mutakt/locks/$key.mutate.lock"), locks.task)
        assertEquals(File(dir, ".gradle/mutakt/locks/$key.runner.lock"), locks.runner)
        MutateFileLock.acquire(locks.task)!!.use { assertNull(MutateFileLock.acquire(locks.task)) }
        MutateFileLock.acquire(locks.task)!!.close()
    }
}
