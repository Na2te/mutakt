package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TestResultFileTest {
    @Test
    fun `finished results preserve all distinct identifiers and an empty success`(@TempDir dir: File) {
        val result = File(dir, "result.txt")
        writeTestResult(result, 5, 0, listOf("discarded failure from a test retry"))
        assertEquals(RunResult.Finished(5, 0), readTestResult(result))
        val ids = (1..128).map { "실패 $it\n표시" }
        writeTestResult(result, 0, 130, ids.map(::escapeField))
        assertEquals(RunResult.Finished(0, 130, ids), readTestResult(result))
        val bytes = result.readBytes()
        result.writeBytes(bytes.copyOf(bytes.size - 1))
        assertInstanceOf(RunResult.InvalidResult::class.java, readTestResult(result))
        result.writeBytes(bytes.apply { this[lastIndex] = 0xff.toByte() })
        assertInstanceOf(RunResult.InvalidResult::class.java, readTestResult(result))
    }

    @Test
    fun `only complete discovery and skip markers carry a test state`(@TempDir dir: File) {
        val result = File(dir, "result.txt")
        for ((marker, state) in listOf(
            "no-test-classes" to RunResult.NoTestClasses,
            "no-tests-discovered" to RunResult.NoTestsDiscovered,
            "test-task-skipped" to RunResult.TestTaskSkipped,
        )) {
            result.writeText(marker)
            assertEquals(state, readTestResult(result))
            for (invalid in listOf(marker.dropLast(1), "$marker\n")) {
                result.writeText(invalid)
                assertInstanceOf(RunResult.InvalidResult::class.java, readTestResult(result), invalid)
            }
        }
    }

    @Test
    fun `invalid counts and incomplete evidence cannot publish a success or failure`(@TempDir dir: File) {
        val result = File(dir, "result.txt")
        val invalidResults = mapOf(
            "invalid test result header" to listOf("", "1", "-1 0", "0 -1", "0 9223372036854775808"),
            "incomplete test failure payload" to listOf(
                "0 0\n", "0 0 0 0", "1 1", "0 1 1 5", "0 1 ? 1\nx", "0 1 0 1\nx",
                "0 1 2 3\nx\ny", "0 1 1 -1\nx", "0 2 1 8\nshort", "0 1 1\nx", "0 1 1 1 9\nx",
            ),
            "test failure identifiers do not match the header" to listOf("0 2 2 1\nx", "0 2 2 3\nx\nx", "0 2 2 3\nx\n "),
        )
        for ((reason, publications) in invalidResults) for (publication in publications) {
            result.writeText(publication)
            assertEquals(RunResult.InvalidResult(reason), readTestResult(result), publication)
        }
    }
}
