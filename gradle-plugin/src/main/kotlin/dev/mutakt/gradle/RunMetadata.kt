package dev.mutakt.gradle

import java.io.File

/** Longest value written to the run metadata file. Longer values are cut so the file stays small. */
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
private val KNOWN_VERDICTS = UNRESOLVED_VERDICTS + setOf("KILLED", "SURVIVED", "TIMED_OUT")

/**
 * Per-task run metadata, written beside `report.tsv` as `key<TAB>value` rows under a `key<TAB>value` header.
 *
 * Only bounded facts mutakt itself decided are recorded. Environment variables, system properties, JVM arguments,
 * command lines and test output are never written. Values are cut to [METADATA_VALUE_LIMIT] characters.
 */
internal fun renderRunMetadata(entries: List<Pair<String, String>>): String =
    (listOf("key\tvalue") + entries.map { (key, value) -> "$key\t${escapeMetadata(value)}" }).joinToString("\n", postfix = "\n")

private fun escapeMetadata(value: String): String {
    val cut = if (value.length > METADATA_VALUE_LIMIT) value.take(METADATA_VALUE_LIMIT) + "...(truncated)" else value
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

/**
 * The relationship between the catalog's mutant IDs [catalogIds] and the report [rows] (tab-split report rows).
 *
 * The score is never a coverage claim: it only covers the catalog's mutants. It is withheld, with a reason, for
 * anything that could make a percentage misleading: nothing judged, a catalog without mutation points, unresolved or
 * unknown verdicts, malformed or duplicate rows, report IDs the catalog does not list, or catalog IDs without a row.
 * [notJudgedReason] is the reason file's text when the run did not judge anything.
 */
internal fun reportRelationship(catalogIds: List<String>, rows: List<List<String>>, notJudgedReason: String?): List<Pair<String, String>> {
    fun verdict(row: List<String>) = if (row.size >= 6) row[4] else METADATA_UNKNOWN
    val verdicts = rows.groupingBy(::verdict).eachCount()
    val unresolved = rows.count { verdict(it) in UNRESOLVED_VERDICTS }
    val unknown = rows.count { verdict(it) !in KNOWN_VERDICTS }
    val caught = (verdicts["KILLED"] ?: 0) + (verdicts["TIMED_OUT"] ?: 0)
    val catalog = catalogIds.toSet()
    val reported = rows.map { it.firstOrNull().orEmpty() }
    val unjudged = (catalog - reported.toSet()).size
    val extra = (reported.toSet() - catalog).size
    val duplicates = reported.size - reported.toSet().size
    val (score, reason) = when {
        rows.isEmpty() && notJudgedReason != null -> "unavailable" to "not judged: $notJudgedReason"
        rows.isEmpty() && catalog.isEmpty() -> "unavailable" to "no mutation points in catalog; this is not 100% coverage"
        rows.isEmpty() -> "unavailable" to "no mutants judged"
        unknown > 0 -> "unavailable" to "$unknown report rows are malformed or have an unknown verdict"
        duplicates > 0 -> "unavailable" to "$duplicates duplicate report rows"
        extra > 0 -> "unavailable" to "$extra report rows are not in the catalog"
        unresolved > 0 -> "unavailable" to "$unresolved unresolved results"
        unjudged > 0 -> "unavailable" to "$unjudged catalog mutants have no report row"
        else -> "available" to ""
    }
    return listOf(
        "catalog_mutants" to catalog.size.toString(),
        "report_rows" to rows.size.toString(),
        "unjudged_mutants" to unjudged.toString(),
        "unlisted_report_rows" to extra.toString(),
        "verdicts" to verdicts.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" },
        "unresolved" to unresolved.toString(),
        "score" to if (score == "available") "${caught.toLong() * 100 / rows.size}%" else "unavailable",
        "score_unavailable_reason" to reason,
    )
}

/**
 * Scope and limits of the run, from what mutakt actually knows. Facts the compiler does not persist are `unknown`
 * rather than guessed; [catalogOperators] are the operators that have at least one mutant, not the full operator set.
 *
 * Catalog coverage (which mutants were judged) is kept apart from source coverage (which code could have mutants):
 * the second is only known as far as the catalog goes.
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
): List<Pair<String, String>> = listOf(
    "operators_in_catalog" to catalogOperators.groupingBy { it }.eachCount().toSortedMap().entries
        .joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none" },
    "operator_contract" to "$METADATA_UNKNOWN: the compiler does not report its operator set; only operators with a mutant are listed",
    "excluded_roots" to excludedRoots.joinToString(",") { projectRelativePath(it, base) }.ifEmpty { "none" },
    "excluded_roots_reason" to "intentional: sources under these roots (generated code) are not mutated",
    "suppressed_declarations" to "$METADATA_UNKNOWN: @Suppress(\"mutakt\") skips are not recorded by the compiler",
    "compiler_skipped_code" to "$METADATA_UNKNOWN: skipped code is not persisted as ranges (oversized-method fallback only drops catalog IDs, initializer skips are not recorded)",
    "source_coverage" to "$METADATA_UNKNOWN: only files with mutants are known; this is catalog coverage, not source coverage",
    "variant" to (variant ?: "none"),
    "target_project" to (targetProject ?: "none"),
    "os_name" to (osName ?: METADATA_UNKNOWN),
    "native_encoding" to (nativeEncoding ?: METADATA_UNKNOWN),
    "log_charset" to logCharset,
    "documented_limits" to "see README 'Known limits' for unsupported platforms and sources",
)
