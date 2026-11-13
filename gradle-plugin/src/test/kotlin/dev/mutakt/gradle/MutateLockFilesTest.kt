package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutateLockFilesTest {
    @Test
    fun `the lock key follows the rule shared with the runner`() {
        // 러너의 WorkDirLockTest가 같은 입력에 같은 값을 확인함. 직접 띄운 러너가 같은 태스크 잠금을 찾는 근거임.
        assertEquals("083013889f7d3d57", MutateLockFiles.keyOf("/project/build/tmp/mutate"))
        assertEquals("5035ccb40aaaad14", MutateLockFiles.keyOf("/프로젝트/build/tmp/mutate"))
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
