package dev.mutakt.gradle

import java.io.File

/** Maximum UTF-16 code units from a metadata value before escaping and the truncation marker. */
internal const val METADATA_VALUE_LIMIT = 300

/** Most test class names listed in the run metadata; the total count is always recorded separately. */
internal const val METADATA_CLASS_NAME_LIMIT = 20

/**
 * Version of the rule that judges a timeout: the verification against runs without mutants around the repeat. Raise it
 * whenever the ratios or the number of rounds change.
 */
internal const val TIMEOUT_RULE = "relative-1"

/** Marks a fact that mutakt cannot determine accurately. It is never replaced by a guess. */
internal const val METADATA_UNKNOWN = "unknown"

/** Written instead of a path that is not inside the project, so no outside location is recorded. */
internal const val METADATA_EXTERNAL = "external"

private val UNRESOLVED_VERDICTS = setOf("CRASHED", "UNSTABLE")

/**
 * Per-task run metadata, written beside `report.tsv` as `key<TAB>value` rows under a `key<TAB>value` header.
 *
 * Only bounded facts mutakt itself decided are recorded. Environment variables, system properties, JVM arguments,
 * command lines and test output are never written. Truncation preserves complete surrogate pairs.
 */
internal fun renderRunMetadata(entries: List<Pair<String, String>>): String =
    (listOf("key\tvalue") + entries.map { (key, value) -> "$key\t${escapeMetadata(value)}" }).joinToString("\n", postfix = "\n")

private fun escapeMetadata(value: String): String {
    val cut = if (value.length > METADATA_VALUE_LIMIT) {
        value.take(METADATA_VALUE_LIMIT).dropLastWhile { it.isHighSurrogate() } + "...(truncated)"
    } else value
    return cut.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")
}

/**
 * [file] as a path relative to [base] when it lies inside [base], else [METADATA_EXTERNAL] (a different drive or a
 * location above [base] is not recorded). [METADATA_UNKNOWN] when [base] is not known.
 */
internal fun projectRelativePath(file: File, base: File?): String {
    if (base == null) return METADATA_UNKNOWN
    val root = base.toPath().toAbsolutePath().normalize()
    val target = file.toPath().toAbsolutePath().normalize()
    if (target.root != root.root || !target.startsWith(root)) return METADATA_EXTERNAL
    return root.relativize(target).joinToString("/")
}

internal class ReportAssessment(val entries: List<Pair<String, String>>, val identityProblem: String?)

/**
 * The relationship between the task's [catalog] and its tab-split report [rows].
 *
 * The score is never a coverage claim: it only covers the catalog's mutants. It is withheld, with a reason, for
 * anything that could make a percentage misleading: nothing judged, a catalog without mutation points or with an
 * invalid header, row or duplicate ID, unresolved or unknown verdicts, malformed or duplicate report rows, report IDs the
 * catalog does not list or places it does not name, or catalog IDs without a row.
 * [notJudgedReason] is the reason file's text when the run did not judge anything.
 */
internal fun reportRelationship(catalog: TaskCatalog?, rows: List<List<String>>, notJudgedReason: String?): ReportAssessment {
    val points = catalog?.points.orEmpty()
    fun verdict(row: List<String>) = if (reportRowProblem(row) == null) row[4] else METADATA_UNKNOWN
    val verdicts = rows.groupingBy(::verdict).eachCount()
    val unresolved = UNRESOLVED_VERDICTS.sumOf { verdicts[it] ?: 0 }
    val unknown = verdicts[METADATA_UNKNOWN] ?: 0
    val caught = (verdicts["KILLED"] ?: 0) + (verdicts["TIMED_OUT"] ?: 0)
    val reported = rows.mapTo(HashSet()) { it.firstOrNull().orEmpty() }
    val unjudged = (points.keys - reported).size
    val extra = (reported - points.keys).size
    val duplicates = rows.size - reported.size
    // The same ID must name the same source point: a stale report whose IDs happen to exist is not this catalog's.
    val conflicting = rows.count { row ->
        val expected = points[row.firstOrNull()] ?: return@count false
        reportRowProblem(row) == null && row.sourcePoint(5) != expected
    }
    val identityProblem = when {
        catalog?.problem != null -> "invalid catalog: ${catalog.problem}"
        catalog == null && rows.isNotEmpty() -> "catalog is missing"
        unknown > 0 -> "$unknown report rows are malformed or have an unknown verdict"
        duplicates > 0 -> "$duplicates duplicate report rows"
        extra > 0 -> "$extra report rows are not in the catalog"
        conflicting > 0 -> "$conflicting report rows name a different source point than the catalog"
        else -> null
    }
    val reason = identityProblem ?: when {
        rows.isEmpty() && notJudgedReason != null -> "not judged: $notJudgedReason"
        catalog == null -> "catalog is missing"
        rows.isEmpty() && points.isEmpty() -> "no mutation points in catalog; this is not 100% coverage"
        rows.isEmpty() -> "no mutants judged"
        unresolved > 0 -> "$unresolved unresolved results"
        unjudged > 0 -> "$unjudged catalog mutants have no report row"
        else -> ""
    }
    return ReportAssessment(listOf(
        "catalog_mutants" to points.size.toString(),
        "report_rows" to rows.size.toString(),
        "unjudged_mutants" to unjudged.toString(),
        "unlisted_report_rows" to extra.toString(),
        "verdicts" to verdicts.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" },
        "unresolved" to unresolved.toString(),
        "score" to if (reason.isEmpty()) "${caught.toLong() * 100 / rows.size}%" else "unavailable",
        "score_unavailable_reason" to reason,
    ), identityProblem)
}

internal fun File?.readTaskCatalog(): TaskCatalog? = this?.takeIf { it.isFile }?.let { TaskCatalog.parse(it.readLines()) }

/**
 * Catalog operators, compiler scope and execution coverage have independent sources of evidence.
 */
internal fun scopeEntries(
    catalogOperators: List<String>,
    excludedRoots: List<File>,
    base: File?,
    variant: String?,
    targetProject: String?,
    osName: String?,
    nativeEncoding: String?,
    logCharset: String,
    scope: CompilerScope = CompilerScope.unavailable("compiler scope is missing"),
    verdicts: Map<String, String> = emptyMap(),
): List<Pair<String, String>> = listOf(
    "operators_in_catalog" to catalogOperators.groupingBy { it }.eachCount().toSortedMap().entries
        .joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none" },
    "excluded_roots" to excludedRoots.joinToString(",") { projectRelativePath(it, base) }.ifEmpty { "none" },
    "excluded_roots_reason" to "intentional: sources under these roots (generated code) are not mutated",
    "source_coverage" to "$METADATA_UNKNOWN: executed source lines are not measured",
    "variant" to (variant ?: "none"),
    "target_project" to (targetProject ?: "none"),
    "os_name" to (osName ?: METADATA_UNKNOWN),
    "native_encoding" to (nativeEncoding ?: METADATA_UNKNOWN),
    "log_charset" to logCharset,
    "documented_limits" to "see README 'Known limits' for unsupported platforms and sources",
) + scope.entries(verdicts)
