package dev.mutakt.gradle

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.HexFormat

internal fun scopeFiles(catalog: File) = listOf(catalog.resolveSibling("scope.tsv"), catalog.resolveSibling("scope.sha256"))

internal class CompilerScope private constructor(
    private val reason: String?,
    private val rows: List<List<String>>,
) {
    val partialIds = rows.filter { it[0] == "partial" }.mapTo(linkedSetOf()) { it[3] }

    fun entries(verdicts: Map<String, String>): List<Pair<String, String>> {
        fun sourceFiles(state: String) = rows.filter { it[0] == "source" && it[4] == state }.mapTo(mutableSetOf()) { it[1] }
        val suppressed = rows.filter { it[0] == "suppressed" }
        val suppressedFiles = sourceFiles("suppressed") + suppressed.filter { it[3] == "file" }.map { it[1] }
        val sizeLimits = rows.count { it[0] == "size_limit" }
        val restored = rows.count { it[0] == "bytecode_fallback" }
        // Individual rows of code the compiler left as written. A kind appears only when there is at least one row, so
        // a compilation without them keeps the exact `compiler_skipped_code` value it always had.
        val skippedKinds = EXPLICIT_SKIP_KINDS.associateWith { kind -> rows.count { it[0] == kind } }.filterValues { it > 0 }
        val operators = rows.filter { it[0] == "operator" }.map { it[3] }.sorted()
        val partialVerdicts = partialIds.groupingBy { verdicts[it] ?: "NOT_JUDGED" }.eachCount().toSortedMap()
        val entries = listOf(
            "operator_contract" to operators.joinToString(","),
            "active_operators" to operators.size.toString(),
            "source_files_included" to sourceFiles("included").size.toString(),
            "source_files_excluded" to sourceFiles("excluded").size.toString(),
            "source_files_suppressed" to suppressedFiles.size.toString(),
            "suppressed_declarations" to suppressed.count { it[3] != "file" }.toString(),
            "size_limit" to sizeLimits.toString(),
            "bytecode_fallback" to restored.toString(),
            "compiler_skipped_code" to "size_limit=$sizeLimits,bytecode_fallback=$restored" +
                skippedKinds.entries.joinToString("") { ",${it.key}=${it.value}" },
            "partial_mutants" to partialIds.size.toString(),
            "partial_verdicts" to partialVerdicts.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none" },
        )
        // An unverified scope cannot say that there were none, so every kind is reported as unknown.
        val kindEntries = if (reason == null) skippedKinds.map { it.key to it.value.toString() } else EXPLICIT_SKIP_KINDS.map { it to "" }
        return listOf("compiler_scope" to (reason?.let { "unknown: $it" } ?: "verified")) +
            if (reason == null) entries + kindEntries else (entries + kindEntries).map { it.first to "unknown: $reason" }
    }

    companion object {
        /** Rows by which the compiler records code it deliberately did not mutate: one row per skipped place. */
        private val EXPLICIT_SKIP_KINDS = listOf("suspend_return", "dispatch_skipped", "smart_cast_skipped")

        fun unavailable(reason: String) = CompilerScope(reason, emptyList())

        fun read(catalog: File, module: String?): CompilerScope {
            val (scope, manifest) = scopeFiles(catalog)
            if (!catalog.isFile || !scope.isFile) return unavailable("compiler catalog or scope.tsv is missing")
            return try {
                val bytes = scope.readBytes()
                val lines = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence().filter { it.isNotEmpty() }.iterator()
                if (!lines.hasNext() || lines.next() != "kind\tfile\tline\tname\tdetail") return unavailable("invalid scope.tsv header")
                val rows = lines.asSequence().map { line -> line.split('\t').map(::unescape) }.toList()
                if (rows.any { it.size != 5 }) return unavailable("invalid scope.tsv row")
                fun field(kind: String) = rows.singleOrNull { it[0] == kind }?.get(3)
                if (field("format") != "1") return unavailable("legacy or unsupported scope format")
                if (module == null || module != field("module")) return unavailable("scope module or variant does not match")
                if (!manifest.isFile) return unavailable("scope.sha256 is missing")
                val hash = digest(catalog.readBytes())
                if (field("catalog_sha256") != hash) return unavailable("scope catalog hash does not match")
                if (manifest.readLines() != listOf("catalog\t$hash", "scope\t${digest(bytes)}")) return unavailable("scope.sha256 does not match the catalog and scope")
                val operators = rows.filter { it[0] == "operator" }.map { it[3] }
                if (operators.isEmpty() || operators.distinct().size != operators.size || rows.any { it[0] == "source" && it[4] !in setOf("included", "excluded", "suppressed") }) {
                    return unavailable("invalid compiler scope facts")
                }
                CompilerScope(null, rows)
            } catch (_: IOException) {
                unavailable("compiler scope files could not be read")
            } catch (_: IllegalArgumentException) {
                unavailable("invalid scope.tsv encoding")
            }
        }

        private fun digest(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun unescape(field: String) = buildString {
            val chars = field.iterator()
            while (chars.hasNext()) {
                val ch = chars.nextChar()
                if (ch != '\\') append(ch) else {
                    require(chars.hasNext())
                    append(when (chars.nextChar()) {
                        '\\' -> '\\'
                        't' -> '\t'
                        'n' -> '\n'
                        'r' -> '\r'
                        else -> throw IllegalArgumentException("invalid escape")
                    })
                }
            }
        }
    }
}
