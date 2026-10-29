package dev.mutakt.runner

import dev.mutakt.runtime.MUTANT_PROPERTY
import dev.mutakt.runtime.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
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
            else -> result.writeText("2 0")
        }
    }
}

class ForkedTestsTest {
    @Test
    fun `finished runs, timeouts and JVMs that exit without results are told apart`(@TempDir dir: File) {
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            testClasses = "",
            workDir = dir,
            mainClass = FakeTestRun::class.java.name,
        )

        assertEquals(RunResult.Finished(succeeded = 2, failed = 0), tests.run(NO_MUTANT, null))
        assertEquals(RunResult.Finished(succeeded = 1, failed = 1), tests.run(3, 30_000))
        assertEquals(RunResult.TimedOut, tests.run(1, 1_000))
        assertEquals(RunResult.Crashed(exitCode = 0), tests.run(2, 30_000))
        // 기준 실행의 출력만 남김.
        assertTrue(tests.baselineLog.exists())
    }
}
