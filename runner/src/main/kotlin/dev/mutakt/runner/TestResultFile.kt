package dev.mutakt.runner

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal fun writeTestResult(file: File, succeeded: Long, failed: Long, escapedIds: List<String>) {
    if (failed == 0L) return writeResult(file, "$succeeded 0")
    val body = escapedIds.joinToString("\n").toByteArray(Charsets.UTF_8)
    writeResult(file, "$succeeded $failed ${escapedIds.size} ${body.size}\n", body)
}

internal fun writeResult(file: File, header: String, body: ByteArray = byteArrayOf()) {
    val partial = File(file.path + ".part")
    partial.outputStream().use {
        it.write(header.toByteArray(Charsets.UTF_8))
        it.write(body)
    }
    Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
}

/** A failure is complete only if both the number of distinct identifiers and the encoded payload length match. */
internal fun readTestResult(file: File): RunResult {
    return try {
        val bytes = Files.readAllBytes(file.toPath())
        val newline = bytes.indexOf('\n'.code.toByte())
        val header = String(bytes, 0, if (newline < 0) bytes.size else newline, Charsets.US_ASCII)
        if (newline < 0 && header == NO_TEST_CLASSES_RESULT) return RunResult.NoTestClasses
        if (newline < 0 && header == NO_TESTS_DISCOVERED_RESULT) return RunResult.NoTestsDiscovered
        if (newline < 0 && header == TEST_TASK_SKIPPED_RESULT) return RunResult.TestTaskSkipped
        val counts = header.split(' ').map { it.toLongOrNull()?.takeIf { n -> n >= 0 } }
        val succeeded = counts.getOrNull(0)
        val failed = counts.getOrNull(1)
        if (succeeded == null || failed == null) return RunResult.InvalidResult("invalid test result header")
        if (failed == 0L && counts.size == 2 && newline < 0) return RunResult.Finished(succeeded, 0)
        val idCount = counts.getOrNull(2)
        val length = bytes.size - newline - 1
        if (failed == 0L || counts.size != 4 || idCount == null || idCount !in 1..failed ||
            newline < 0 || counts[3] != length.toLong()) return RunResult.InvalidResult("incomplete test failure payload")
        val body = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, newline + 1, length)).toString()
        val ids = body.split('\n')
        if (ids.size.toLong() != idCount || ids.any { it.isBlank() } || ids.toSet().size != ids.size) {
            return RunResult.InvalidResult("test failure identifiers do not match the header")
        }
        RunResult.Finished(succeeded, failed, ids.map(::unescapeField))
    } catch (failure: IOException) {
        RunResult.InvalidResult("could not read the UTF-8 test result: ${failure.message}")
    }
}
