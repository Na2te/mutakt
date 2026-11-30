package dev.mutakt.gradle

import dev.mutakt.jvm.clearCrashLogs
import dev.mutakt.jvm.crashLogCollision
import org.gradle.api.GradleException
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.security.DigestInputStream
import java.util.HexFormat
import java.util.Properties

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
    private val destinations = linkedMapOf("report" to report, "not-judged" to reason, "failure log" to failures, "run metadata" to metadata)

    fun withdraw(catalogs: Collection<File>) {
        val outputs = checkDestinations(catalogs)
        // Consumers stop seeing a completed run before a report or reason can disappear.
        for (file in outputs + listOf(workingReport, workingReason, workingMetadata, workingFailures)) {
            Files.deleteIfExists(file.toPath())
        }
        clearCrashLogs(work)
    }

    fun checkDestinations(catalogs: Collection<File>): List<File> {
        val previous = Properties()
        if (receipt.isFile) receipt.inputStream().use(previous::load)
        val outputs = destinations.toList() + retiredOutputs(previous)
        val compiler = catalogs.distinct().flatMap { listOf("catalog" to it) + scopeFiles(it).map { file -> file.name to file } }
        val protected = compiler + listOf(workingReport, workingReason, workingMetadata, workingFailures, receipt).map { "working file" to it }
        crashLogCollision(work, (outputs + compiler).map { it.second })?.let {
            throw GradleException("mutakt: mutation inputs and outputs must use files outside the crash log directory: $it")
        }
        val seen = mutableListOf<Pair<String, File>>()
        for ((role, file) in outputs + protected) {
            val clash = seen.firstOrNull { (other, prior) ->
                other in destinations && (file.canonicalFile == prior.canonicalFile ||
                    (file.exists() && prior.exists() && Files.isSameFile(file.toPath(), prior.toPath())))
            }
            if (clash != null) throw GradleException("mutakt: ${clash.first} and $role must use different files: $file")
            seen += role to file
        }
        val legacy = if (previous.isEmpty() && metadata.isFile && metadata.length() <= 1_048_576) {
            val lines = metadata.readLines()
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
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile || !(owns(previous, role, file) || legacyOutput)) {
                throw GradleException("mutakt: cannot establish ownership of $role at $file; choose a separate output path")
            }
        }
        return outputs.sortedBy { (role, _) -> role != "run metadata" }.map { it.second }
    }

    /** A relocated output can leave an externally visible completion marker at its old path. */
    private fun retiredOutputs(previous: Properties): List<Pair<String, File>> {
        val moved = destinations.mapNotNull { (role, current) ->
            val old = previous.getProperty("$role.path")?.let(::File) ?: return@mapNotNull null
            if (old == current.canonicalFile) null else role to old
        }
        if (moved.isEmpty()) return emptyList()
        val oldMarker = previous.getProperty("run metadata.path")?.let(::File)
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
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && digest(file) == sha256) Files.deleteIfExists(file.toPath())
        }
        return false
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
                if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) throw GradleException("mutakt: output appeared during mutation testing: $target")
                if ((role == "not-judged" || role == "failure log") && !source.exists()) continue
                Files.createDirectories(target.parentFile.toPath())
                val partial = Files.createTempFile(target.parentFile.toPath(), ".mutakt-", ".part").toFile()
                staged[target] = partial
                Files.copy(source.toPath(), partial.toPath(), REPLACE_EXISTING)
                ownership["$role.path"] = target.canonicalPath
                ownership["$role.sha256"] = digest(partial).also { digests[target] = it }
            }
            Files.createDirectories(receipt.parentFile.toPath())
            val nextReceipt = Files.createTempFile(receipt.parentFile.toPath(), ".ownership-", ".part")
            try {
                Files.newOutputStream(nextReceipt).use { ownership.store(it, null) }
                Files.move(nextReceipt, receipt.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(nextReceipt)
            }
            for ((target, partial) in staged) {
                Files.move(partial.toPath(), target.toPath(), ATOMIC_MOVE)
                published += target
            }
            return digests
        } catch (failure: Throwable) {
            for (file in published.asReversed()) {
                try { Files.deleteIfExists(file.toPath()) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            throw failure
        } finally {
            staged.values.forEach { Files.deleteIfExists(it.toPath()) }
        }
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

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), hash).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(hash.digest())
    }
}
