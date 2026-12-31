package dev.mutakt.runner

import dev.mutakt.jvm.DIAGNOSTIC_ATTEMPT_BYTES
import dev.mutakt.jvm.FAILURE_LOG_BYTES
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.function.Predicate

private const val UNKNOWN = "unknown"
private const val DETAILS_FILE = "assertions.tsv"

/** Shared with the nested Gradle listener through its runner class loader. Only the first exception per ID is retained. */
class FailureDetails {
    private val rows = linkedMapOf<String, ByteArray>()
    private var bytes = 0

    @Synchronized
    fun record(escapedId: String, exceptionType: String?, exception: Throwable?, testClass: String?) {
        val remaining = DIAGNOSTIC_ATTEMPT_BYTES - bytes
        if (escapedId in rows || escapedId.length > remaining) return
        val type = exceptionType?.takeIf(::binaryName) ?: UNKNOWN
        val prefix = "$escapedId\t$type\t"
        val testFrame = testClass?.takeIf(::binaryName)?.let { owner ->
            // getStackTrace can run user code. Even the shortest possible frame must fit with the final LF.
            val shortest = minOf(UNKNOWN.length, "$owner:1".toByteArray().size)
            if (prefix.toByteArray().size + shortest + 1 > remaining) return
            exception?.stackTrace?.firstOrNull { it.className == owner && it.lineNumber > 0 }?.let { "$owner:${it.lineNumber}" }
        } ?: UNKNOWN
        val row = "$prefix$testFrame\n".toByteArray()
        if (row.size <= remaining) {
            rows[escapedId] = row
            bytes += row.size
        }
    }

    @Synchronized @JvmOverloads
    fun write(runDir: File, ambiguous: Predicate<String> = Predicate { false }) {
        if (rows.isNotEmpty()) Files.newOutputStream(File(runDir, DETAILS_FILE).toPath(), CREATE_NEW).use { out ->
            var written = 0
            for ((id, row) in rows) {
                // Gradle knows whether an ID also passed/skipped only after the suite finished.
                val prefix = if (ambiguous.test(id)) NO_STABLE_IDENTITY.toByteArray() else byteArrayOf()
                if (prefix.size + row.size <= DIAGNOSTIC_ATTEMPT_BYTES - written) {
                    out.write(prefix)
                    out.write(row)
                    written += prefix.size + row.size
                }
            }
        }
    }
}

private fun binaryName(value: String) = value.length in 1..512 && value.split('.').all { part ->
    part.isNotEmpty() && part.first().isJavaIdentifierStart() && part.all { it.isJavaIdentifierPart() && !Character.isIdentifierIgnorable(it) }
}

/** Kept in the runner until verdicts are complete. Neither result comparison nor TSV verdict rows read these records. */
internal class FailureLog {
    private val contents = ByteArrayOutputStream()
    private var truncated = false

    @Synchronized
    fun record(mutant: String, attempt: Int, failedTests: List<String>, runDir: File, control: Boolean = false) {
        if (contents.size() == 0) contents.write("record\tmutant\tattempt\ttest_id\texception\ttest_frame\n".toByteArray())
        val details = try { readDetails(runDir) } catch (_: IOException) { emptyMap() }
        val record = if (control) "control_failure" else "failure"
        var attemptBytes = 0
        for (id in failedTests) {
            val available = minOf(DIAGNOSTIC_ATTEMPT_BYTES - attemptBytes, FAILURE_LOG_BYTES - contents.size() - TRUNCATED.size)
            if (id.length.toLong() + mutant.length + 8 > available) {
                truncated = true
                continue
            }
            val escaped = escapeField(id)
            val detail = details[escaped] ?: "$UNKNOWN\t$UNKNOWN"
            val row = "$record\t${escapeField(mutant)}\t$attempt\t$escaped\t$detail\n".toByteArray()
            if (row.size <= available) {
                contents.write(row)
                attemptBytes += row.size
            } else truncated = true
        }
    }

    /** The task stages this file before publishing the run metadata. Missing means no assertion records. */
    fun write(file: File, checksum: File? = null) {
        if (contents.size() == 0) {
            if (listOfNotNull(file, checksum).any { Files.exists(it.toPath(), NOFOLLOW_LINKS) }) {
                throw IOException("mutakt: unexpected staged assertion diagnostics with no recorded failures: $file")
            }
            return
        }
        val digest = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(Files.newOutputStream(file.toPath(), CREATE_NEW), digest).use { out ->
            contents.writeTo(out)
            if (truncated) out.write(TRUNCATED)
        }
        checksum?.let { Files.write(it.toPath(), digest.digest(), CREATE_NEW) }
    }

    private fun readDetails(runDir: File): Map<String, String> {
        val path = File(runDir, DETAILS_FILE).toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return emptyMap()
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(DIAGNOSTIC_ATTEMPT_BYTES + 1) }
        if (bytes.size > DIAGNOSTIC_ATTEMPT_BYTES) return emptyMap()
        return buildMap {
            for (line in bytes.toString(Charsets.UTF_8).lineSequence()) {
                val fields = line.split('\t')
                if (fields.size != 3 || !binaryName(fields[1])) continue
                val frame = fields[2]
                if (frame == UNKNOWN || (binaryName(frame.substringBeforeLast(':')) && (frame.substringAfterLast(':').toIntOrNull() ?: 0) > 0)) {
                    putIfAbsent(fields[0], "${fields[1]}\t$frame")
                }
            }
        }
    }

    private companion object {
        val TRUNCATED = "truncated\t\t\t\t\t\n".toByteArray()
    }
}
