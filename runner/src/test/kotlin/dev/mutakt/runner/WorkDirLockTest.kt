package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** 작업 디렉터리를 잠근 뒤 [FakeRunner]처럼 실행 하나를 띄우고 기다리는 러너. 실제 러너처럼 잠금을 쥔 채 실행함. */
object FakeLockedRunner {
    private var lease: WorkDirLock? = null

    @JvmStatic
    fun main(args: Array<String>) {
        lease = checkNotNull(WorkDirLock.acquire(File(args[0], WorkDirLock.FILE_NAME)))
        FakeRunner.main(args)
    }
}

/**
 * [WorkDirLockTest]가 직접 띄운 러너로 돌리는 테스트. 표식을 남기고 풀어 줄 때까지 기다림. 이 모듈의 `test` 태스크에서
 * 돌면 끝나지 않아 표식 경로를 받았을 때만 돎.
 */
@EnabledIfSystemProperty(named = "mutakt.test.release", matches = ".+")
class BlocksUntilReleased {
    @Test
    fun run() {
        val release = File(System.getProperty("mutakt.test.release"))
        File(release.parentFile, "started").writeText("started")
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (!release.exists() && System.nanoTime() < deadline) Thread.sleep(20)
    }
}

/**
 * 다른 프로세스에서 [WorkDirLock]을 잡아 봄. 잡으면 놓고 `ACQUIRED`를 찍고 0, 못 잡으면 `BUSY`를 찍고 [PROBE_BUSY]로 끝남. 예외로
 * 끝나면 둘 다 아니어서 시험이 잠금이 지켜졌다고 잘못 보지 않음.
 */
object LockProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val lock = WorkDirLock.acquire(File(args[0]))
        lock?.close()
        println(if (lock != null) "ACQUIRED" else "BUSY")
        kotlin.system.exitProcess(if (lock != null) 0 else PROBE_BUSY)
    }
}

/** [LockProbe]가 잠금을 잡지 못했을 때의 종료 코드. 예외로 끝난 JVM의 1과 가름. */
internal const val PROBE_BUSY = 3

class WorkDirLockTest {
    @Test
    fun `a held lock stays held for other processes, also after failed attempts in this JVM`(@TempDir dir: File) {
        // POSIX의 잠금은 프로세스에 걸려, 같은 파일의 기술자를 하나라도 닫으면 풀림. 잡은 뒤 이름 확인이나 같은 JVM의 실패한
        // 시도가 기술자를 닫으면 다른 프로세스가 잡을 수 있게 됨. 같은 JVM 안에서는 보이지 않아 다른 프로세스로 확인함.
        val lockFile = File(dir, "locks/a.lock")
        val held = checkNotNull(WorkDirLock.acquire(lockFile))
        try {
            assertEquals("BUSY", probe(lockFile), "another process took the lock right after it was taken")
            assertNull(WorkDirLock.acquire(lockFile))
            assertNull(WorkDirLock.acquire(File(dir, "locks/../locks/a.lock")))
            val alias = File(dir, "alias")
            if (createDirectoryLink(alias, lockFile.parentFile)) assertNull(WorkDirLock.acquire(File(alias, "a.lock")))
            assertEquals("BUSY", probe(lockFile), "a failed attempt in this JVM released the lock")
        } finally {
            held.close()
        }
        assertEquals("ACQUIRED", probe(lockFile), "the lock was not released")
        held.close()
        assertEquals("ACQUIRED", probe(lockFile), "closing twice changed the lock")
    }

    @Test
    fun `a lock held by other code in this JVM is not released by attempts and is taken once it is let go`(@TempDir dir: File) {
        // 다른 클래스로더에 올라온 같은 클래스처럼 이 잠금의 기록 밖에서 같은 파일을 잠근 코드.
        val lockFile = File(dir, "locks/a.lock").apply { parentFile.mkdirs(); writeText("") }
        val outside = java.nio.channels.FileChannel.open(lockFile.toPath(), java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)
        val outsideLock = outside.lock(0, Long.MAX_VALUE, false)
        repeat(3) { assertNull(WorkDirLock.acquire(lockFile), "the lock was taken while other code held it") }
        assertEquals("BUSY", probe(lockFile), "an attempt released the lock other code held")

        outsideLock.release()
        outside.close()
        val held = WorkDirLock.acquire(lockFile)!!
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
                ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
                LockProbe::class.java.name, lockFile.path,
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
    fun `the lock key follows the rule shared with the Gradle plugin`() {
        // gradle-plugin의 MutateLockFilesTest가 같은 입력에 같은 값을 확인함.
        assertEquals("083013889f7d3d57", MutateLockPaths.keyOf("/project/build/tmp/mutate"))
        assertEquals("5035ccb40aaaad14", MutateLockPaths.keyOf("/프로젝트/build/tmp/mutate"))
    }

    @Test
    fun `a runner started by hand while mutate prepares its files stops before changing them`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        // mutate 태스크가 태스크 잠금을 쥐고 결과 파일을 지우거나 인자 파일을 쓰는 중인 상황.
        val working = mapOf(
            File(work, "java-0.args") to "written by mutate",
            File(work, "test-classpath.txt") to "written by mutate",
            File(work, "run-other/command.bin") to "mutate's runner",
        ).onEach { (file, text) -> file.parentFile.mkdirs(); file.writeText(text) }
        val gate = checkNotNull(WorkDirLock.acquire(MutateLockPaths(dir, work).task))
        val output = gate.use {
            val manual = java("dev.mutakt.runner.MainKt", *runnerArgs(dir, work)).start()
            val output = manual.inputStream.reader(nativeCharset).use { it.readText() }
            assertTrue(manual.waitFor(60, TimeUnit.SECONDS))
            working.forEach { (file, text) -> assertEquals(text, file.readText(), "$file was changed") }
            assertEquals(EXIT_WORK_DIR_BUSY, manual.exitValue(), output)
            output
        }
        assertTrue("another mutation run is using" in output, output)
    }

    @Test
    fun `a runner started by hand holds the task lock while it runs and then releases it`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val release = File(dir, "inputs/release")
        val manual = java(
            "dev.mutakt.runner.MainKt",
            *runnerArgs(dir, work, testClass = BlocksUntilReleased::class.java.name, jvmArgs = "-Dmutakt.test.release=$release"),
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (!File(release.parentFile, "started").exists() && manual.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(File(release.parentFile, "started").exists(), "the manual run did not start its tests")
            // 도는 동안에는 mutate가 태스크 잠금을 잡지 못함.
            assertNull(WorkDirLock.acquire(MutateLockPaths(dir, work).task), "a manual run does not hold the task lock")
            release.writeText("go")
            assertTrue(manual.waitFor(120, TimeUnit.SECONDS))
            assertEquals(0, manual.exitValue())
        } finally {
            release.writeText("go")
            if (manual.isAlive) manual.destroyForcibly().waitFor()
        }
        WorkDirLock.acquire(MutateLockPaths(dir, work).task)!!.close()
    }

    @ParameterizedTest
    @ValueSource(strings = ["started by hand", "started by mutate with its own lock file"])
    fun `a second runner on a work directory in use stops before deleting or overwriting anything`(second: String, @TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val tmp = File(dir, "tmp")
        val first = java(FakeLockedRunner::class.java.name, work.path, tmp.path).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val marker = waitForMarker(tmp)
            val before = snapshot(work)
            assertTrue(before.keys.any { it.startsWith("run-") }, "the first runner has no run directory: $before")

            // 실제 러너의 진입점에 실행할 수 있는 옵션을 모두 줌. 잠금이 없으면 시작하며 앞 러너의 실행 디렉터리를 지움.
            // 앞 러너는 작업 디렉터리의 잠금을 쥠. 뒤 러너가 mutate처럼 다른 곳의 잠금 파일을 받아도 막혀야 함.
            val managed = if (second == "started by hand") emptyArray<String>() else arrayOf("--lock-file", File(dir, "gradle-locks/x.runner.lock").path)
            val secondRunner = java("dev.mutakt.runner.MainKt", *runnerArgs(dir, work), *managed).start()
            val output = secondRunner.inputStream.reader(nativeCharset).use { it.readText() }
            assertTrue(secondRunner.waitFor(60, TimeUnit.SECONDS))

            assertEquals(before, snapshot(work), "the second runner changed the first runner's files")
            assertTrue(marker.exists(), "the second runner deleted the first runner's temp directory")
            assertEquals(EXIT_WORK_DIR_BUSY, secondRunner.exitValue(), output)
            assertTrue("another mutation run is using" in output, output)
        } finally {
            first.destroyForcibly().waitFor()
        }

        // 앞 러너가 끝나면 잠금이 풀려 다음 러너가 시작함(옵션이 모자라 그 뒤에 실패함).
        val next = java("dev.mutakt.runner.MainKt", "--work-dir", work.path).start()
        val output = next.inputStream.reader(nativeCharset).use { it.readText() }
        assertTrue(next.waitFor(60, TimeUnit.SECONDS))
        assertNotEquals(EXIT_WORK_DIR_BUSY, next.exitValue(), output)
    }

    @Test
    fun `the lock cannot be taken twice in one JVM, even through another path to the same file`(@TempDir dir: File) {
        val lockFile = File(dir, "locks/a.lock")
        val first = checkNotNull(WorkDirLock.acquire(lockFile))
        try {
            assertNull(WorkDirLock.acquire(lockFile), "the same JVM took the lock twice")
            assertNull(WorkDirLock.acquire(File(dir, "locks/../locks/./a.lock")), "a relative alias took the lock")
            val alias = File(dir, "alias")
            if (createDirectoryLink(alias, lockFile.parentFile)) {
                assertNull(WorkDirLock.acquire(File(alias, "a.lock")), "a linked directory alias took the lock")
            }
        } finally {
            first.close()
        }
        WorkDirLock.acquire(lockFile)!!.close()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a held lock file cannot be deleted, so no second lock is taken on a new file of the same name`(@TempDir dir: File) {
        val lockFile = File(dir, "a.lock")
        WorkDirLock.acquire(lockFile)!!.use {
            assertThrows(IOException::class.java) { Files.delete(lockFile.toPath()) }
            assertNull(WorkDirLock.acquire(lockFile))
        }
    }

    /**
     * [work]를 작업 디렉터리로, [dir]을 빌드 루트로 쓰는 실제 러너의 옵션. [testClass]를 기준 실행과 변이체 하나로 돌림.
     * 기본값은 없는 클래스라 테스트 없이 끝남.
     */
    private fun runnerArgs(
        dir: File, work: File, testClass: String = "dev.mutakt.runner.NoSuchTestClass", jvmArgs: String = "",
    ): Array<String> {
        val inputs = File(dir, "inputs").apply { mkdirs() }
        val catalog = File(inputs, "catalog.tsv").apply { writeText("id\toperator\tfile\tline\tcolumn\n:#1\tGT\tAge.kt\t1\t1\n") }
        val classpath = File(inputs, "classpath.txt").apply { writeText(System.getProperty("java.class.path").replace(File.pathSeparator, "\n")) }
        val jvmArgsFile = File(inputs, "jvm-args.txt").apply { writeText(jvmArgs) }
        val classNames = File(inputs, "classes.txt").apply { writeText(testClass) }
        return arrayOf(
            "--catalog", catalog.path, "--report", File(inputs, "report.tsv").path,
            "--test-class-names-file", classNames.path, "--classpath-file", classpath.path, "--jvm-args-file", jvmArgsFile.path,
            "--java", ProcessHandle.current().info().command().get(), "--work-dir", work.path, "--root-dir", dir.path,
        )
    }

    /** [work] 아래 파일의 상대 경로와 내용. */
    private fun snapshot(work: File): Map<String, String> = work.walkTopDown().filter { it.isFile && it.name != WorkDirLock.FILE_NAME }
        .associate { it.relativeTo(work).invariantSeparatorsPath to runCatching { it.readText() }.getOrDefault("<unreadable>") }

    private fun java(vararg args: String) = ProcessBuilder(
        listOf(ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path")) + args,
    ).redirectErrorStream(true)

    private fun waitForMarker(dir: File): File {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            dir.walkTopDown().firstOrNull { it.name == "marker" }?.let { return it }
            Thread.sleep(50)
        }
        error("the test JVM did not leave its marker")
    }
}
