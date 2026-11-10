package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.ProcessBuilder.Redirect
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
        Thread { Thread.sleep(Long.MAX_VALUE) }.start()
        throw OutOfMemoryError("simulated")
    }
}

class TestRunMainErrorTest {
    @Test
    fun `an error JUnit rethrows ends the test JVM without a result, even with a thread left running`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(ThrowsOutOfMemoryLeavingThread::class.java.name) }
        val result = File(dir, "result.txt")
        val testJvm = ProcessBuilder(
            java, "-cp", classpath, "-D$OUT_OF_MEMORY_PROPERTY=true",
            "dev.mutakt.runner.TestRunMain", "--result", result.path, "--test-class-names-file", names.path,
        ).redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start()

        val ended = testJvm.waitFor(30, TimeUnit.SECONDS)
        testJvm.destroyForcibly()

        // 결과 파일이 없으면 러너는 결과 없이 끝난 실행으로 보고, 기준 실행이면 바로 멈추고 변이체면 잡은 것으로 셈.
        assertTrue(ended, "the test JVM kept running after an OutOfMemoryError")
        assertFalse(result.exists())
    }
}
