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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.streams.toList

private val java = ProcessHandle.current().info().command().get()
private val classpath = System.getProperty("java.class.path")

/**
 * [TestRunMainTest]가 띄운 테스트 JVM에서만 아래 테스트를 돌리게 하는 시스템 프로퍼티. 이 모듈의 `test` 태스크에서
 * 돌면 그 JVM에 SecurityManager가 남음. 값은 [WaitsBehindExitTrap]이 표식을 남길 디렉터리.
 */
private const val EXIT_TRAP_PROPERTY = "mutakt.test.exitTrap"

/** `System.exit`을 막는 SecurityManager를 둠. `System.exit`을 부르는 코드를 시험할 때 흔히 쓰는 방법임. */
@Suppress("DEPRECATION")
internal fun trapExit() = System.setSecurityManager(object : SecurityManager() {
    override fun checkPermission(perm: Permission) {}
    override fun checkExit(status: Int) = throw SecurityException("exit($status) trapped by test")
})

/** SecurityManager와 끝나지 않는 일반 스레드를 남기고 끝나는 테스트. */
@EnabledIfSystemProperty(named = EXIT_TRAP_PROPERTY, matches = ".+")
class LeavesExitTrap {
    @Test
    fun run() {
        trapExit()
        WaitingHelper.start(File(System.getProperty(EXIT_TRAP_PROPERTY), "helper.pid"))
        Thread { Thread.sleep(Long.MAX_VALUE) }.start()
    }
}

/** SecurityManager를 두고 표식을 남긴 뒤 러너가 끝날 때까지 기다리는 테스트. */
@EnabledIfSystemProperty(named = EXIT_TRAP_PROPERTY, matches = ".+")
class WaitsBehindExitTrap {
    @Test
    fun run() {
        trapExit()
        WaitingHelper.start(File(System.getProperty(EXIT_TRAP_PROPERTY), "helper.pid"))
        File(System.getProperty(EXIT_TRAP_PROPERTY), "marker").writeText("trapped")
        Thread.sleep(Long.MAX_VALUE)
    }
}

/** [TestRunMainTest]가 띄웠다가 강제로 끝내는 러너 대역. 받은 명령으로 테스트 JVM을 띄우고 기다림. */
object RunnerStandIn {
    @JvmStatic
    fun main(args: Array<String>) {
        ProcessBuilder(*args).inheritIO().start().waitFor()
    }
}

@EnabledIfSystemProperty(named = EXIT_TRAP_PROPERTY, matches = ".+")
class RefusesManagerReset {
    @Test
    @Suppress("DEPRECATION")
    fun run() {
        System.setSecurityManager(object : SecurityManager() {
            override fun checkPermission(perm: Permission) {
                if (perm is RuntimePermission && perm.name == "setSecurityManager") {
                    throw SecurityException("reset refused by fixture")
                }
            }
        })
    }
}

@EnabledForJreRange(max = JRE.JAVA_23, disabledReason = "JDK 24 and later cannot install a SecurityManager")
class TestRunMainTest {
    @Test
    fun `a refused reset is diagnosed even when the test still allows exit`(@TempDir dir: File) {
        val log = File(dir, "output.txt")
        val child = ProcessBuilder(testRun(dir, RefusesManagerReset::class.java))
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue(), log.readText())
            assertEquals("1 0", File(dir, "result.txt").readText())
            assertTrue(log.readLines().any { "cannot remove the SecurityManager" in it && "reset refused by fixture" in it })
        } finally {
            child.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `a SecurityManager a test leaves does not keep the test JVM running`(@TempDir dir: File) {
        val testJvm = ProcessBuilder(testRun(dir, LeavesExitTrap::class.java))
            .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start()
        val ended = testJvm.waitFor(30, TimeUnit.SECONDS)
        testJvm.destroyForcibly()

        assertTrue(ended, "the test JVM kept running after writing its result")
        assertEquals("1 0", File(dir, "result.txt").readText())
        WaitingHelper.assertStopped(File(dir, "helper.pid"))
    }

    @Test
    fun `the test JVM ends with its killed runner even if a test installed a SecurityManager`(@TempDir dir: File) {
        val runnerCommand = listOf(java, "-cp", classpath, RunnerStandIn::class.java.name)
        val runner = ProcessBuilder(runnerCommand + testRun(dir, WaitsBehindExitTrap::class.java))
            .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start()
        // 테스트가 SecurityManager를 둔 뒤에 러너를 끝냄. 테스트 JVM은 러너가 끝난 것을 보고 스스로 끝나야 함.
        val started = try {
            waitForMarker(File(dir, "marker"))
            runner.descendants().toList()
        } finally {
            runner.destroyForcibly().waitFor()
        }

        // The fixture's helper exits by itself after 60 s. Check before it can hide a missed cleanup.
        runCatching { CompletableFuture.allOf(*started.map { it.onExit() }.toTypedArray()).get(30, TimeUnit.SECONDS) }
        val left = started.filter { it.isAlive }
        destroyAll(left)
        assertEquals(emptyList<ProcessHandle>(), left, "the test JVM kept running after its runner was killed")
    }

    /** [testClass]를 `TestRunMain`으로 돌리는 명령. 결과 파일은 [dir]의 `result.txt`임. */
    private fun testRun(dir: File, testClass: Class<*>): List<String> {
        val names = File(dir, "names.txt").apply { writeText(testClass.name) }
        return listOfNotNull(
            java, System.getProperty("mutakt.testCoverageAgent"), "-cp", classpath,
            // JDK 18~23은 이 값이 있어야 테스트가 SecurityManager를 둘 수 있음.
            "-Djava.security.manager=allow".takeIf { Runtime.version().feature() >= 18 }, "-D$EXIT_TRAP_PROPERTY=$dir",
            "dev.mutakt.runner.TestRunMain", "--result", File(dir, "result.txt").path,
            "--test-class-names-file", names.path,
        )
    }

    private fun waitForMarker(marker: File) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!marker.exists()) {
            check(System.nanoTime() < deadline) { "the test did not install its SecurityManager" }
            Thread.sleep(50)
        }
    }
}
