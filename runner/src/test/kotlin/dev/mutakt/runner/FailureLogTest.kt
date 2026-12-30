package dev.mutakt.runner

import dev.mutakt.jvm.DIAGNOSTIC_ATTEMPT_BYTES
import dev.mutakt.jvm.FAILURE_LOG_BYTES
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.Executors

class FailureLogTest {
    @Test
    fun `only accepted identities get details with escaped fields and ambiguous nested labels`(@TempDir dir: File) {
        val escaped = "Test#two\\trows"
        val failure = AssertionError("raw secret").also {
            it.stackTrace = arrayOf(
                StackTraceElement("TestHarness", "assertResult", "/secret/helper.kt", 8),
                StackTraceElement("Test", "nativeCheck", null, -2),
                StackTraceElement("Test", "generatedCheck", "Test.kt", 0),
                StackTraceElement("Test", "supplied name", "/secret/path.kt", 24),
            )
        }
        FailureDetails().apply {
            record(escaped, "java.lang.AssertionError", failure, "Test")
            record(escaped, "java.lang.IllegalStateException", null, "Test")
            record("Other", "java.lang.AssertionError", failure, "OtherTest")
            record("ignored", "unverified/exception", failure, "Test")
            write(dir) { it == escaped }
        }
        val id = NO_STABLE_IDENTITY + "Test#two\trows"
        val log = FailureLog()
        log.record(":module#7", 2, listOf(id, "Other", "Missing"), dir)
        val output = File(dir, "out")
        log.write(output)
        assertEquals(listOf(
            listOf("failure", ":module#7", "2", escapeField(id), "java.lang.AssertionError", "Test:24"),
            listOf("failure", ":module#7", "2", "Other", "java.lang.AssertionError", "unknown"),
            listOf("failure", ":module#7", "2", "Missing", "unknown", "unknown"),
        ), output.readLines().drop(1).map { it.split('\t') })
        assertFalse("secret" in output.readText())
    }

    @Test
    fun `per-attempt and per-task byte limits hold with parallel retries and multibyte IDs`(@TempDir dir: File) {
        val ids = (1..80).map { "검".repeat(650) + it }
        var ambiguityLookups = 0
        FailureDetails().apply {
            ids.forEach { record(escapeField(it), "java.lang.AssertionError", null, null) }
            write(dir) {
                ambiguityLookups++
                false
            }
        }
        val details = File(dir, "assertions.tsv")
        assertTrue(details.length() in 60_000..DIAGNOSTIC_ATTEMPT_BYTES.toLong())
        assertEquals(details.readLines().size, ambiguityLookups, "retained failure IDs beyond the per-attempt limit")
        val log = FailureLog()
        val pool = Executors.newFixedThreadPool(4)
        try {
            (0..19).map { mutant ->
                pool.submit { (1..2).forEach { attempt -> log.record(":#$mutant", attempt, ids, dir) } }
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val file = File(dir, "out")
        log.write(file)
        val lines = file.readLines()
        val data = lines.drop(1).dropLast(1)
        assertEquals("truncated\t\t\t\t\t", lines.last())
        assertEquals(1, lines.count { it.startsWith("truncated\t") })
        assertTrue(data.all { it.split('\t')[3] in ids })
        assertTrue(file.length() in (FAILURE_LOG_BYTES - 3_000).toLong()..FAILURE_LOG_BYTES.toLong(), "bytes=${file.length()}")
        val attempts = data.groupBy { it.split('\t').take(3) }
        assertTrue(attempts.values.all { rows -> rows.sumOf { it.toByteArray().size + 1 } <= DIAGNOSTIC_ATTEMPT_BYTES })
        assertEquals(data.size, data.distinct().size)
    }

    @Test
    fun `rejecting a row that exceeds the remaining bytes leaves room for a later failure`(@TempDir dir: File) {
        val first = "a".repeat(DIAGNOSTIC_ATTEMPT_BYTES - 128)
        FailureDetails().apply {
            record(first, "java.lang.AssertionError", null, null)
            record("검".repeat(64), "java.lang.AssertionError", null, null)
            record("last", "java.lang.AssertionError", null, null)
            write(dir)
        }
        val rows = File(dir, "assertions.tsv").readLines()
        assertEquals(2, rows.size)
        assertEquals(first, rows.first().substringBefore('\t'))
        assertEquals("last\tjava.lang.AssertionError\tunknown", rows.last())
    }

    @Test
    fun `marking the last failure ambiguous cannot push the file past its byte limit`(@TempDir dir: File) {
        val suffix = "\tjava.lang.AssertionError\tunknown\n"
        val first = "first$suffix"
        val lastId = "x".repeat(DIAGNOSTIC_ATTEMPT_BYTES - first.length - suffix.length)
        val unambiguous = File(dir, "unambiguous").apply { mkdir() }
        FailureDetails().apply {
            record("first", "java.lang.AssertionError", null, null)
            record(lastId, "java.lang.AssertionError", null, null)
            write(unambiguous)
            write(dir) { it == lastId }
        }
        assertEquals(DIAGNOSTIC_ATTEMPT_BYTES.toLong(), File(unambiguous, "assertions.tsv").length())
        val details = File(dir, "assertions.tsv")
        assertEquals(first.length.toLong(), details.length(), "the ambiguity prefix must fit in the remaining bytes")
        assertEquals(first, details.readText())
    }

    @Test
    fun `a full detail buffer skips the next throwable without reading its stack`(@TempDir dir: File) {
        val suffix = "\tunknown\tunknown\n"
        val first = "x".repeat(DIAGNOSTIC_ATTEMPT_BYTES - suffix.length)
        var stackReads = 0
        val exception = object : RuntimeException() {
            override fun getStackTrace(): Array<StackTraceElement> {
                stackReads++
                return emptyArray()
            }
        }
        FailureDetails().apply {
            record(first, null, null, null)
            record("overflow", "java.lang.RuntimeException", exception, "ExampleTest")
            write(dir)
        }
        assertEquals(DIAGNOSTIC_ATTEMPT_BYTES.toLong(), File(dir, "assertions.tsv").length())
        assertEquals(0, stackReads)
    }

    @Test
    fun `an ID that leaves no room for a detail row skips the stack and preserves the remaining bytes`(@TempDir dir: File) {
        val failure = object : RuntimeException() {
            override fun getStackTrace(): Array<StackTraceElement> = error("read stack for an oversized detail")
        }
        val suffix = "\tunknown\tunknown\n"
        val last = "1234567\tunknown\tunknown\n"
        val first = "a".repeat(DIAGNOSTIC_ATTEMPT_BYTES - last.length - suffix.length)
        FailureDetails().apply {
            record(first, null, null, null)
            record("b".repeat(last.length), "Error", failure, "ExampleTest")
            record("검".repeat(8), "Error", failure, "ExampleTest")
            record("c".repeat(18), "E", failure, "T")
            record("검".repeat(6), "E", failure, "T")
            record("d".repeat(17), "E", failure, "테")
            record("1234567", null, null, null)
            write(dir)
        }
        assertEquals("$first$suffix$last", File(dir, "assertions.tsv").readText())
    }

    @Test
    fun `an exact fit with a short test frame keeps the failure location`(@TempDir dir: File) {
        val suffix = "\tE\tT:1\n"
        val id = "x".repeat(DIAGNOSTIC_ATTEMPT_BYTES - suffix.length)
        val failure = RuntimeException().apply {
            stackTrace = arrayOf(StackTraceElement("T", "check", "Test.kt", 1))
        }
        FailureDetails().apply {
            record(id, "E", failure, "T")
            write(dir)
        }
        assertEquals(id + suffix, File(dir, "assertions.tsv").readText())
    }

    @Test
    fun `a missing frame can fit even when the requested class name cannot`(@TempDir dir: File) {
        val suffix = "\tE\tunknown\n"
        val id = "x".repeat(DIAGNOSTIC_ATTEMPT_BYTES - suffix.length)
        val failure = RuntimeException().apply { stackTrace = emptyArray() }
        FailureDetails().apply {
            record(id, "E", failure, "ExampleTest")
            write(dir)
        }
        assertEquals(id + suffix, File(dir, "assertions.tsv").readText())
    }

    @Test
    fun `foreign failure details require binary class names and positive source lines`(@TempDir dir: File) {
        val supplied = mapOf(
            "valid" to "pkg.Problem\tpkg.Test:9",
            "digit" to "pkg.3Problem\tpkg.Test:9",
            "zero" to "pkg.Problem\tpkg.Test:0",
            "noLine" to "pkg.Problem\tpkg.Test:invalid",
        )
        File(dir, "assertions.tsv").writeText(supplied.entries.joinToString("\n") { (id, detail) -> "$id\t$detail" })
        val file = File(dir, "failures.tsv")
        FailureLog().apply {
            record(":#1", 1, supplied.keys.toList(), dir)
            write(file)
        }
        val details = file.readLines().drop(1).associate { row ->
            val fields = row.split('\t')
            fields[3] to fields.drop(4)
        }
        assertEquals(supplied.keys, details.keys)
        assertEquals(listOf("pkg.Problem", "pkg.Test:9"), details.getValue("valid"))
        for (id in supplied.keys - "valid") {
            assertEquals(listOf("unknown", "unknown"), details.getValue(id), id)
        }
    }

    private fun FailureLog.recordSizedRow(bytes: Int, mutant: String, dir: File) {
        val emptyRow = "failure\t$mutant\t1\t\tunknown\tunknown\n"
        record(mutant, 1, listOf("x".repeat(bytes - emptyRow.length)), dir)
    }

    @Test
    fun `a failure row that exactly fills its attempt budget is retained`(@TempDir dir: File) {
        val file = File(dir, "failures.tsv")
        val sizes = listOf(DIAGNOSTIC_ATTEMPT_BYTES - 1, DIAGNOSTIC_ATTEMPT_BYTES, DIAGNOSTIC_ATTEMPT_BYTES + 1)
        FailureLog().apply {
            sizes.forEachIndexed { i, size -> recordSizedRow(size, ":#$i", dir) }
            write(file)
        }
        val rows = file.readLines().drop(1)
        assertEquals("truncated\t\t\t\t\t", rows.last())
        assertEquals(sizes.take(2), rows.dropLast(1).map { it.toByteArray().size + 1 })
    }

    @Test
    fun `a full failure log reserves space for its truncation marker`(@TempDir dir: File) {
        val header = "record\tmutant\tattempt\ttest_id\texception\ttest_frame\n"
        val marker = "truncated\t\t\t\t\t\n"
        val fullRows = FAILURE_LOG_BYTES / DIAGNOSTIC_ATTEMPT_BYTES - 1
        val remaining = FAILURE_LOG_BYTES - header.length - marker.length - fullRows * DIAGNOSTIC_ATTEMPT_BYTES
        val file = File(dir, "failures.tsv")
        FailureLog().apply {
            repeat(fullRows) { i -> recordSizedRow(DIAGNOSTIC_ATTEMPT_BYTES, ":#$i", dir) }
            recordSizedRow(remaining + 1, ":#last", dir)
            recordSizedRow(DIAGNOSTIC_ATTEMPT_BYTES + 1, ":#oversized", dir)
            write(file)
        }
        assertTrue(file.length() <= FAILURE_LOG_BYTES, "bytes=${file.length()}")
        val rows = file.readLines()
        assertEquals(fullRows, rows.size - 2)
        assertEquals(marker.trimEnd('\n'), rows.last())
    }

    @Test
    fun `assertion details are accepted up to the per-attempt byte limit`(@TempDir dir: File) {
        val details = File(dir, "assertions.tsv")
        val log = FailureLog()
        for (delta in -1..1) {
            val size = DIAGNOSTIC_ATTEMPT_BYTES + delta
            details.writeText("id\tpkg.Problem\tpkg.Test:7\n".padEnd(size, 'x'))
            log.record(":#1", delta + 2, listOf("id"), dir)
        }
        val report = File(dir, "failures.tsv")
        log.write(report)
        val exceptions = report.readLines().drop(1).map { it.split('\t')[4] }
        assertEquals(listOf("pkg.Problem", "pkg.Problem", "unknown"), exceptions)
    }

    @Test
    fun `oversized and foreign details cannot invent evidence`(@TempDir dir: File) {
        val bytes = File(dir, "assertions.tsv")
        bytes.writeText("id\tjava.lang.AssertionError\tunknown\n" + "x".repeat(DIAGNOSTIC_ATTEMPT_BYTES))
        val log = FailureLog()
        log.record(":#1", 1, listOf("id"), dir)
        bytes.writeText("id\tExample contains private data\tsecret:5\nid\tValid\tsome/secret/path:30\n")
        log.record(":#1", 2, listOf("id"), dir, control = true)
        val file = File(dir, "out")
        log.write(file)
        assertEquals(listOf("failure\t:#1\t1\tid\tunknown\tunknown", "control_failure\t:#1\t2\tid\tunknown\tunknown"),
            file.readLines().drop(1))
        val unused = File(dir, "clean")
        FailureLog().write(unused)
        assertFalse(unused.exists())
        unused.writeText("private test output at the staging path")
        assertThrows(java.io.IOException::class.java) { FailureLog().write(unused) }
        assertEquals("private test output at the staging path", unused.readText())
    }
}
