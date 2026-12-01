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
    fun `short empty and inconsistent publications are inconclusive`(@TempDir dir: File) {
        val result = File(dir, "result.txt")
        for (invalid in listOf("", "1 1", "0 1 1 5", "0 2 2 1\nx", "0 2 2 3\nx\nx", "0 2 1 8\nshort", "0 0\n",
            "no-tests-discover", "no-tests-discovered\n")) {
            result.writeText(invalid)
            assertInstanceOf(RunResult.InvalidResult::class.java, readTestResult(result), invalid)
        }
    }
}
