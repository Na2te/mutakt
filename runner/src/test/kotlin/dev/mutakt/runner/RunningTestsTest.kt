package dev.mutakt.runner

import dev.mutakt.testing.FileOperations
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.launcher.TestIdentifier
import java.io.File
import java.util.concurrent.TimeUnit

private class FakeTest(id: UniqueId, name: String) : AbstractTestDescriptor(id, name) {
    override fun getType() = TestDescriptor.Type.TEST
}

class RunningTestsTest {
    private fun test(index: Int, name: String = "test $index"): TestIdentifier =
        TestIdentifier.from(FakeTest(UniqueId.forEngine("fake").append("test", "#$index"), name))

    /** [ForkedTests]가 테스트 JVM이 끝난 뒤 읽는 것과 같게 읽음. */
    private fun recorded(file: File) = file.readLines().filter { it.isNotBlank() }.map(::unescapeField)

    @Test
    fun `short writes preserve every running test and erase stale bytes`(@TempDir dir: File) {
        val file = File(dir, "running-tests.txt")
        val running = RunningTests(FileOperations(maxWrite = 7).file(file))
        val first = test(1, "긴 이름으로 시작한 테스트")
        val second = test(2)
        running.executionStarted(first)
        running.executionStarted(second)
        assertEquals(listOf("${first.uniqueId} ${first.displayName}", "${second.uniqueId} ${second.displayName}"), recorded(file))
        running.executionFinished(first, TestExecutionResult.successful())
        assertEquals(listOf("${second.uniqueId} ${second.displayName}"), recorded(file))
        running.executionFinished(second, TestExecutionResult.successful())
        assertTrue(recorded(file).isEmpty())
    }

    @Test
    fun `the checkpoint lists exactly the tests still running`(@TempDir dir: File) {
        val file = File(dir, "running-tests.txt")
        val running = RunningTests(file)
        val name = "a much longer first name\twith a tab\r\nand a literal \\n"
        val first = test(1, name)
        val second = test(2)
        running.executionStarted(first)
        running.executionStarted(second)
        assertEquals(listOf("[engine:fake]/[test:#1] $name", "[engine:fake]/[test:#2] test 2"), recorded(file))
        running.executionFinished(first, TestExecutionResult.successful())
        assertEquals(listOf("[engine:fake]/[test:#2] test 2"), recorded(file))
        running.executionFinished(second, TestExecutionResult.successful())
        assertEquals(emptyList<String>(), recorded(file))
        running.executionStarted(test(3))
        assertEquals(listOf("[engine:fake]/[test:#3] test 3"), recorded(file))
    }

    @Test
    fun `5000 tests do not each pay for a new file`(@TempDir dir: File) {
        val running = RunningTests(File(dir, "running-tests.txt"))
        val tests = (1..5000).map { test(it) }
        val start = System.nanoTime()
        for (test in tests) {
            running.executionStarted(test)
            running.executionFinished(test, TestExecutionResult.successful())
        }
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        println("checkpoints for 5000 tests: $millis ms")
        // 테스트마다 파일을 새로 쓰고 이름을 바꾸던 때는 백신이 있는 Windows에서 30초를 넘었음.
        assertTrue(millis < 10_000, "checkpoints for 5000 tests took $millis ms")
    }
}
