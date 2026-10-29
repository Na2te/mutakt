package dev.mutakt.runner

import dev.mutakt.runtime.MUTANT_PROPERTY
import dev.mutakt.runtime.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/** [ForkedTestsTest]가 띄우는 가짜 테스트 JVM. 켜진 변이체 번호에 따라 정해진 대로 끝남. */
object FakeTestRun {
    @JvmStatic
    fun main(args: Array<String>) {
        val result = File(args.toList().chunked(2).associate { (name, value) -> name to value }.getValue("--result"))
        when (System.getProperty(MUTANT_PROPERTY)) {
            "1" -> Thread.sleep(Long.MAX_VALUE)
            "2" -> exitProcess(0)
            "3" -> result.writeText("1 1")
            // 작업 번호를 성공 수 자리에, 번호에 맞는 임시 디렉터리·Gradle 프로퍼티를 받았는지를 실패 수 자리에 적음.
            "4" -> {
                val worker = System.getProperty("mutakt.worker")
                val tmpDir = File(System.getProperty("java.io.tmpdir"))
                val ownTmpDir = tmpDir.parentFile == result.parentFile && tmpDir.name.startsWith("tmp-$worker-")
                val gradleWorker = System.getProperty("org.gradle.test.worker") == worker
                Thread.sleep(500)
                result.writeText("$worker ${if (ownTmpDir && gradleWorker) 0 else 1}")
            }
            // 임시 디렉터리 안에 바깥 디렉터리(작업 디렉터리 옆의 outside)를 가리키는 링크를 남김.
            "5" -> {
                val outside = File(result.parentFile.parentFile, "outside")
                val linked = createDirectoryLink(File(System.getProperty("java.io.tmpdir"), "link"), outside)
                result.writeText(if (linked) "1 0" else "0 1")
            }
            else -> result.writeText("2 0")
        }
    }
}

/** [link]에 [target]을 가리키는 디렉터리 링크를 만듦. Windows는 관리자 권한 없이 되는 junction, 그 밖은 심볼릭 링크. */
fun createDirectoryLink(link: File, target: File): Boolean =
    if (System.getProperty("os.name").startsWith("Windows")) {
        ProcessBuilder("cmd", "/c", "mklink", "/J", link.path, target.path).redirectErrorStream(true).start().waitFor() == 0
    } else {
        runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess
    }

class ForkedTestsTest {
    private fun forkedTests(workDir: File, maxParallelForks: Int = 1) = ForkedTests(
        java = File(ProcessHandle.current().info().command().get()),
        classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
        testClasses = "",
        workDir = workDir,
        maxParallelForks = maxParallelForks,
        mainClass = FakeTestRun::class.java.name,
    )

    @Test
    fun `finished runs, timeouts and JVMs that exit without results are told apart`(@TempDir dir: File) {
        val tests = forkedTests(dir)

        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))
        assertEquals(RunResult.Finished(succeeded = 1, failed = 1), tests.run(3, 30_000))
        assertEquals(RunResult.TimedOut, tests.run(1, 1_000))
        assertEquals(RunResult.Crashed(exitCode = 0), tests.run(2, 30_000))
        // 기준 실행의 출력만 남김.
        assertTrue(tests.baselineLog.exists())
    }

    @Test
    fun `runs at the same time get their own worker number and temp directory`(@TempDir dir: File) {
        val tests = forkedTests(dir, maxParallelForks = 2)
        val threads = Executors.newFixedThreadPool(2)

        val results = try {
            List(2) { threads.submit(Callable { tests.run(4, 30_000) }) }.map { it.get() }
        } finally {
            threads.shutdown()
        }

        assertEquals(setOf(RunResult.Finished(1, 0), RunResult.Finished(2, 0)), results.toSet())
    }

    @Test
    fun `a link left in the temp directory does not lead to deleting what it points to`(@TempDir dir: File) {
        val keep = File(dir, "outside/keep.txt").apply { parentFile.mkdirs() }.apply { writeText("keep") }
        val work = File(dir, "work").apply { mkdirs() }
        val tests = forkedTests(work)

        // 첫 실행이 링크를 남기고, 실행이 끝날 때마다 임시 디렉터리가 지워짐.
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), tests.run(5, 30_000))
        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))

        assertTrue(keep.exists(), "the file the link points to was deleted")
        assertEquals(emptyList<String>(), work.list()!!.filter { it.startsWith("tmp-") }, "temp directories or the link were left behind")
    }
}
