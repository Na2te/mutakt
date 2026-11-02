package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledForJreRange
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.condition.JRE
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.security.Permission
import java.util.concurrent.TimeUnit

private val java = ProcessHandle.current().info().command().get()
private val classpath = System.getProperty("java.class.path")

/**
 * [TestRunMainTest]가 띄운 테스트 JVM에서만 아래 테스트를 돌리게 하는 시스템 프로퍼티. 이 모듈의 `test` 태스크에서
 * 돌면 그 JVM에 SecurityManager가 남음.
 */
private const val EXIT_TRAP_PROPERTY = "mutakt.test.exitTrap"

/** `System.exit`을 막는 SecurityManager를 둠. `System.exit`을 부르는 코드를 시험할 때 흔히 쓰는 방법임. */
@Suppress("DEPRECATION")
private fun trapExit() = System.setSecurityManager(object : SecurityManager() {
    override fun checkPermission(perm: Permission) {}
    override fun checkExit(status: Int) = throw SecurityException("exit($status) trapped by test")
})

/** SecurityManager와 끝나지 않는 일반 스레드를 남기고 끝나는 테스트. */
@EnabledIfSystemProperty(named = EXIT_TRAP_PROPERTY, matches = ".+")
class LeavesExitTrap {
    @Test
    fun run() {
        trapExit()
        Thread { Thread.sleep(Long.MAX_VALUE) }.start()
    }
}

@EnabledForJreRange(max = JRE.JAVA_23, disabledReason = "JDK 24 and later cannot install a SecurityManager")
class TestRunMainTest {
    @Test
    fun `a SecurityManager a test leaves does not keep the test JVM running`(@TempDir dir: File) {
        val testJvm = ProcessBuilder(testRun(dir, LeavesExitTrap::class.java))
            .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start()
        val ended = testJvm.waitFor(30, TimeUnit.SECONDS)
        testJvm.destroyForcibly()

        assertTrue(ended, "the test JVM kept running after writing its result")
        assertEquals("1 0", File(dir, "result.txt").readText())
    }

    /** [testClass]를 `TestRunMain`으로 돌리는 명령. 결과 파일은 [dir]의 `result.txt`임. */
    private fun testRun(dir: File, testClass: Class<*>): List<String> {
        val names = File(dir, "names.txt").apply { writeText(testClass.name) }
        return listOf(
            java, "-cp", classpath,
            // JDK 18~23은 이 값이 있어야 테스트가 SecurityManager를 둘 수 있음.
            "-Djava.security.manager=allow", "-D$EXIT_TRAP_PROPERTY=true",
            "dev.mutakt.runner.TestRunMain", "--result", File(dir, "result.txt").path,
            "--test-class-names-file", names.path,
        )
    }
}
