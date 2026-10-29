package dev.mutakt.runner

import dev.mutakt.runtime.MUTANT_PROPERTY
import dev.mutakt.runtime.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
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
                val ownTmpDir = File(System.getProperty("java.io.tmpdir")) == File(result.parentFile, "tmp-$worker")
                val gradleWorker = System.getProperty("org.gradle.test.worker") == worker
                Thread.sleep(500)
                result.writeText("$worker ${if (ownTmpDir && gradleWorker) 0 else 1}")
            }
            else -> result.writeText("2 0")
        }
    }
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
}
