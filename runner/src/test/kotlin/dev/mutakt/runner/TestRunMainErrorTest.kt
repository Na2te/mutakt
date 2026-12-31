package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

private val java = ProcessHandle.current().info().command().get()
private val classpath = System.getProperty("java.class.path")

/** [TestRunMainErrorTest]가 띄운 테스트 JVM에서만 아래 테스트를 돌리게 하는 시스템 프로퍼티. */
private const val OUT_OF_MEMORY_PROPERTY = "mutakt.test.outOfMemory"

/** 끝나지 않는 일반 스레드를 남기고 메모리 부족 오류를 내는 테스트. JUnit은 이 오류를 실패로 바꾸지 않고 다시 던짐. */
@EnabledIfSystemProperty(named = OUT_OF_MEMORY_PROPERTY, matches = "true")
class ThrowsOutOfMemoryLeavingThread {
    @Test
    fun run() {
        if (Runtime.version().feature() <= 23) trapExit()
        WaitingHelper.start(File(System.getProperty(OUT_OF_MEMORY_PROPERTY + ".pid")))
        Thread { Thread.sleep(Long.MAX_VALUE) }.start()
        throw OutOfMemoryError("simulated")
    }
}

/** The helper also exits on its own if a faulty runner leaves it behind. */
internal object WaitingHelper {
    fun start(pid: File) {
        val helper = ProcessBuilder(java, "-cp", classpath, WaitingHelper::class.java.name).start()
        pid.writeText(helper.pid().toString())
    }

    fun assertStopped(pid: File) {
        assertFalse(ProcessHandle.of(pid.readText().toLong()).map { it.isAlive }.orElse(false), "test helper survived")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        Thread.sleep(60_000)
    }
}

class TestRunMainErrorTest {
    @Test
    fun `an error JUnit rethrows ends the test JVM without a result, even with a thread left running`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(ThrowsOutOfMemoryLeavingThread::class.java.name) }
        val result = File(dir, "result.txt")
        val log = File(dir, "output.txt")
        val pid = File(dir, "helper.pid")
        val testJvm = ProcessBuilder(listOfNotNull(
            java, "-cp", classpath, "-D$OUT_OF_MEMORY_PROPERTY=true", "-D$OUT_OF_MEMORY_PROPERTY.pid=$pid",
            "-Djava.security.manager=allow".takeIf { Runtime.version().feature() in 18..23 },
            "dev.mutakt.runner.TestRunMain", "--result", result.path, "--test-class-names-file", names.path,
        )).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(testJvm.waitFor(30, TimeUnit.SECONDS), "the test JVM kept running after an OutOfMemoryError")
            assertEquals(3, testJvm.exitValue(), log.readText())
            assertTrue(log.readText().contains("OutOfMemoryError: simulated"))
            WaitingHelper.assertStopped(pid)
        } finally {
            testJvm.destroyForcibly().waitFor()
        }

        // 결과 파일이 없으면 러너는 결과 없이 끝난 실행으로 보고, 기준 실행이면 바로 멈추고 변이체면 잡은 것으로 셈.
        assertFalse(result.exists())
    }
}
