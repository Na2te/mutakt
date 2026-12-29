package dev.mutakt.gradle

import dev.mutakt.jvm.FAILURE_LOG_BYTES
import dev.mutakt.jvm.clearCrashLogs
import dev.mutakt.jvm.crashLogCollision
import org.gradle.api.GradleException
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.security.DigestInputStream
import java.util.HexFormat
import java.util.Properties

private val ARTIFACT_ROLES = listOf("report", "not-judged", "failure log")
private const val FINGERPRINT_FIELD = "output_fingerprints"

/** The metadata is the commit marker. The private receipt also proves ownership after an interrupted publication. */
internal class MutationOutputs(
    private val taskPath: String,
    private val base: File?,
    private val defaults: File,
    private val work: File,
    private val report: File,
    private val reason: File,
    private val metadata: File,
    private val receipt: File,
    private val failures: File = File(defaults, "failures.tsv"),
) {
    val workingReport = File(work, "report.tsv")
    val workingReason = File(work, "not-judged.txt")
    val workingMetadata = File(work, "pending-metadata.tsv")
    val workingFailures = File(work, "failures.tsv")
    val workingFailureChecksum = File(work, "failures.sha256")
    private val destinations = linkedMapOf("report" to report, "not-judged" to reason, "failure log" to failures, "run metadata" to metadata)

    /** The output paths also shape the published metadata. Hash them so settings outside the project stay private. */
    fun layoutFingerprints(): List<String> = destinations.map { (role, file) -> fingerprint(role, file, "") }

    /** Changing destinations must execute the withdrawal even if another build cached the new layout. */
    fun usesPreviousPaths(): Boolean {
        val previous = readReceipt()
        return destinations.all { (role, file) -> previous.getProperty("$role.path")?.let { it == file.canonicalPath } != false }
    }

    private fun readReceipt() = Properties().apply {
        if (receipt.isFile) receipt.inputStream().use(::load)
        getProperty("task")?.let { if (it != taskPath) throw GradleException("mutakt: another mutation task owns the receipt at $receipt") }
    }

    /** A first cache hit has no task action. Remember which local paths its outputs will occupy for later relocation. */
    fun rememberCheckedLayout() {
        if (receipt.exists()) return
        val ownership = Properties()
        for ((role, file) in destinations) {
            ownership.setProperty("$role.path", file.canonicalPath)
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) ownership.setProperty("$role.sha256", digest(file))
        }
        saveReceipt(ownership)
    }

    fun withdraw(catalogs: Collection<File>) {
        val outputs = checkDestinations(catalogs)
        // Consumers stop seeing a completed run before a report or reason can disappear.
        for (file in outputs + listOf(workingReport, workingReason, workingMetadata, workingFailures, workingFailureChecksum)) {
            Files.deleteIfExists(file.toPath())
        }
        clearCrashLogs(work)
    }

    fun checkDestinations(catalogs: Collection<File>): List<File> {
        val previous = readReceipt()
        val outputs = destinations.toList() + retiredOutputs(previous)
        val compiler = catalogs.distinct().flatMap { listOf("catalog" to it) + scopeFiles(it).map { file -> file.name to file } }
        val protected = compiler + listOf(workingReport, workingReason, workingMetadata, workingFailures, workingFailureChecksum, receipt)
            .map { "working file" to it }
        crashLogCollision(work, (outputs + compiler).map { it.second })?.let {
            throw GradleException("mutakt: mutation inputs and outputs must use files outside the crash log directory: $it")
        }
        val seen = mutableListOf<Pair<String, File>>()
        for ((role, file) in outputs + protected) {
            val clash = seen.firstOrNull { (other, prior) ->
                (other in destinations || role == "working file") && (file.canonicalFile == prior.canonicalFile ||
                    (file.exists() && prior.exists() && Files.isSameFile(file.toPath(), prior.toPath())))
            }
            if (clash != null) throw GradleException("mutakt: ${clash.first} and $role must use different files: $file")
            seen += role to file
        }
        val text = markerText(metadata)
        val fingerprints = restoredFingerprints(metadata, text)
        val legacy = if (previous.isEmpty() && fingerprints == null && "\n$FINGERPRINT_FIELD\t" !in text) {
            val lines = text.lineSequence().toList()
            if (lines.firstOrNull() == "key\tvalue") lines.drop(1).associate { it.substringBefore('\t') to it.substringAfter('\t') }
            else emptyMap()
        } else emptyMap()
        val legacyOwner = legacy["schema"] == "1" && legacy["task"] == taskPath &&
            legacy["status"] in setOf("completed", "not_judged")
        val conventional = mapOf("report" to File(defaults, "report.tsv"), "not-judged" to File(defaults, "not-judged.txt"),
            "run metadata" to File(defaults, "run-metadata.tsv"))
        for ((role, file) in destinations) {
            if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) continue
            val legacyPath = projectRelativePath(file, base)
            val legacyOutput = legacyOwner && (file == conventional[role] ||
                (role in setOf("report", "failure log") && legacyPath !in setOf(METADATA_EXTERNAL, METADATA_UNKNOWN, "none") &&
                    legacy[if (role == "report") "report" else "failure_log"] == legacyPath))
            val owned = if (fingerprints != null) matches(fingerprints, role, file)
            else Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && (owns(previous, role, file) || legacyOutput)
            if (!owned) {
                throw GradleException("mutakt: cannot establish ownership of $role at $file; choose a separate output path")
            }
        }
        return outputs.sortedBy { (role, _) -> role != "run metadata" }.map { it.second }
    }

    /** A cache restore can replace all public files while the local receipt still describes another generation. */
    private fun markerText(file: File) =
        if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() <= 1_048_576) file.readText() else ""

    private fun matches(fingerprints: Map<String, String>, role: String, file: File): Boolean =
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            (role == "run metadata" || fingerprints[role] == fingerprint(role, file, digest(file)))

    private fun restoredFingerprints(file: File, text: String): Map<String, String>? {
        if (!text.endsWith('\n')) return null
        val last = text.dropLast(1).substringAfterLast('\n')
        if (!last.startsWith("$FINGERPRINT_FIELD\t")) return null
        val values = last.substringAfter('\t').split(' ')
        if (values.size != ARTIFACT_ROLES.size + 1 || values.last().length != 64) return null
        if (values.last() != fingerprint("run metadata", file, text.dropLast(65))) return null
        return ARTIFACT_ROLES.zip(values).toMap()
    }

    /** Bind the task, role, canonical destination and bytes without putting absolute paths in the marker. */
    private fun fingerprint(role: String, file: File, content: String): String {
        val value = "$taskPath\u0000$role\u0000${file.canonicalPath}\u0000$content"
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
    }

    private fun sealMetadata(partial: File, digests: Map<File, String>) {
        val text = partial.readText()
        if (!text.startsWith("key\tvalue\n") || !text.endsWith('\n')) return
        val values = ARTIFACT_ROLES.map { role ->
            val target = destinations.getValue(role)
            digests[target]?.let { fingerprint(role, target, it) } ?: "-"
        }
        val prefix = "$FINGERPRINT_FIELD\t" + values.joinToString(" ", postfix = " ")
        partial.appendText(prefix + fingerprint("run metadata", metadata, text + prefix) + "\n")
    }

    /** A relocated output can leave an externally visible completion marker at its old path. */
    private fun retiredOutputs(previous: Properties): List<Pair<String, File>> {
        val moved = destinations.mapNotNull { (role, current) ->
            val old = previous.getProperty("$role.path")?.let(::File) ?: return@mapNotNull null
            if (old == current.canonicalFile) null else role to old
        }
        if (moved.isEmpty()) return emptyList()
        val oldMarker = previous.getProperty("run metadata.path")?.let(::File)
        if (oldMarker != null) {
            val restored = restoredFingerprints(oldMarker, markerText(oldMarker))
            if (restored != null) return moved.filter { (role, file) -> matches(restored, role, file) }
        }
        if (oldMarker != null && Files.exists(oldMarker.toPath(), NOFOLLOW_LINKS) && !owns(previous, "run metadata", oldMarker)) return emptyList()
        return moved.filter { (role, file) -> owns(previous, role, file) }
    }

    private fun owns(previous: Properties, role: String, file: File): Boolean =
        file.isFile && !Files.isSymbolicLink(file.toPath()) && previous.getProperty("$role.path") == file.canonicalPath &&
            previous.getProperty("$role.sha256") == digest(file)

    /**
     * [stillHeld]가 참일 때만 내놓고 참을 돌려줌. 내놓기 전에 거짓이면 아무것도 내놓지 않음. 내놓은 뒤 거짓이면 내놓은 것을
     * 완료 표시(메타데이터)부터 거둬 완료된 실행을 남기지 않음. 그사이 내용이 바뀐 파일은 다른 실행이 내놓은 것이라 남김.
     */
    fun publishWhile(nestedInputs: Map<String, String>? = null, stillHeld: () -> Boolean): Boolean {
        if (!stillHeld()) return false
        val published = publish(nestedInputs)
        if (stillHeld()) return true
        for ((file, sha256) in published.entries.sortedBy { it.key != metadata }) {
            deleteIfUnchanged(file, sha256)
        }
        return false
    }

    private fun deleteIfUnchanged(file: File, sha256: String) {
        val path = file.toPath()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS) && digest(file) == sha256) Files.deleteIfExists(path)
    }

    private fun vacantPath(target: File): Path {
        val path = target.toPath()
        if (Files.exists(path, NOFOLLOW_LINKS)) throw GradleException("mutakt: output appeared during mutation testing: $target")
        return path
    }

    /** 결과를 내놓고, 내놓은 파일과 그 SHA-256을 돌려줌. 메타데이터를 마지막에 옮김. */
    fun publish(nestedInputs: Map<String, String>? = null): Map<File, String> {
        val sources = listOf("report" to workingReport, "not-judged" to workingReason, "failure log" to workingFailures,
            "run metadata" to workingMetadata)
        val staged = linkedMapOf<File, File>()
        val digests = linkedMapOf<File, String>()
        val published = mutableListOf<File>()
        try {
            val ownership = Properties()
            if (nestedInputs != null) {
                ownership.setProperty("nestedInputs", "1")
                nestedInputs.forEach { (path, hash) -> ownership.setProperty("input:$path", hash) }
            }
            for ((role, source) in sources) {
                val target = destinations.getValue(role)
                ownership["$role.path"] = target.canonicalPath
                vacantPath(target)
                if ((role == "not-judged" || role == "failure log") && !Files.exists(source.toPath(), NOFOLLOW_LINKS)) {
                    if (role == "failure log" && Files.exists(workingFailureChecksum.toPath(), NOFOLLOW_LINKS)) {
                        throw GradleException("mutakt: the runner's staged assertion log is missing")
                    }
                    continue
                }
                Files.createDirectories(target.parentFile.toPath())
                val partial = Files.createTempFile(target.parentFile.toPath(), ".mutakt-", ".part").toFile()
                staged[target] = partial
                if (role == "failure log") copyFailureLog(source, partial)
                else Files.copy(source.toPath(), partial.toPath(), REPLACE_EXISTING)
                if (role == "run metadata") sealMetadata(partial, digests)
                ownership["$role.sha256"] = digest(partial).also { digests[target] = it }
            }
            saveReceipt(ownership)
            for ((target, partial) in staged) {
                // ATOMIC_MOVE can replace a file that appeared while we staged the other outputs.
                Files.move(partial.toPath(), vacantPath(target), ATOMIC_MOVE)
                published += target
            }
            return digests
        } catch (failure: Throwable) {
            for (file in published.asReversed()) {
                try {
                    deleteIfUnchanged(file, digests.getValue(file))
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
            }
            throw failure
        } finally {
            staged.values.forEach { Files.deleteIfExists(it.toPath()) }
        }
    }

    private fun copyFailureLog(source: File, partial: File) {
        val bytes = Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use { it.readNBytes(FAILURE_LOG_BYTES + 1) }
        if (bytes.size > FAILURE_LOG_BYTES) throw GradleException("mutakt: the staged assertion log exceeds $FAILURE_LOG_BYTES bytes")
        val proof = workingFailureChecksum.toPath()
        val expected = if (Files.isRegularFile(proof, NOFOLLOW_LINKS)) Files.newInputStream(proof, NOFOLLOW_LINKS).use { it.readNBytes(33) } else null
        if (expected == null || !MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(bytes))) {
            throw GradleException("mutakt: the staged assertion log does not match the runner's checksum")
        }
        partial.writeBytes(bytes)
    }

    private fun saveReceipt(ownership: Properties) {
        ownership.setProperty("task", taskPath)
        Files.createDirectories(receipt.parentFile.toPath())
        val next = Files.createTempFile(receipt.parentFile.toPath(), ".ownership-", ".part")
        try {
            Files.newOutputStream(next).use { ownership.store(it, null) }
            Files.move(next, receipt.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(next) }
    }

    fun nestedInputsUnchanged(): Boolean = try {
        val previous = Properties().apply { receipt.inputStream().use(::load) }
        previous.getProperty("nestedInputs") == "1" && previous.stringPropertyNames().filter { it.startsWith("input:") }.all { name ->
            val file = File(name.removePrefix("input:"))
            file.isAbsolute && file.isFile && digest(file) == previous.getProperty(name)
        }
    } catch (_: java.io.IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** 입력과 출력 모두 파일 크기에 관계없이 버퍼 단위로 읽음. */
internal fun digest(file: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    DigestInputStream(file.inputStream(), hash).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(hash.digest())
}
