package dev.mutakt.gradle

import org.gradle.api.GradleException

internal const val CATALOG_HEADER = "id\toperator\tfile\tline\tcolumn"

private val REPORT_VERDICTS = listOf("SURVIVED", "TIMED_OUT", "KILLED", "CRASHED", "UNSTABLE")

private fun isPositive(value: String) = value.toIntOrNull()?.let { it > 0 } == true

internal data class SourcePoint(val operator: String, val file: String, val line: Int, val column: Int)

/** Catalog and report TSVs put the column number in different fields. */
internal fun List<String>.sourcePoint(columnIndex: Int) = SourcePoint(this[1], this[2], this[3].toInt(), this[columnIndex].toInt())

/**
 * The shared rule for a report row (`id, operator, file, line, verdict, column, diagnostics...`): the reason it is
 * invalid, or null. Module metadata, the summary and the aggregate task all judge rows with this.
 */
internal fun reportRowProblem(fields: List<String>): String? = when {
    fields.size < 6 -> "expected at least 6 tab-separated fields"
    fields[0].isBlank() -> "mutant id is blank"
    fields[1].isBlank() -> "operator is blank"
    fields[2].isBlank() -> "file is blank"
    !isPositive(fields[3]) -> "line must be a positive integer"
    !isPositive(fields[5]) -> "column must be a positive integer"
    fields[4] !in REPORT_VERDICTS -> "unknown verdict '${fields[4]}'"
    else -> null
}

/** Read the catalog once so counting, judging and summarizing use the same source points. */
internal class TaskCatalog private constructor(val points: Map<String, SourcePoint>, val problem: String?) {
    companion object {
        fun parse(lines: List<String>): TaskCatalog {
            fun invalid(message: String) = TaskCatalog(emptyMap(), message)
            if (lines.firstOrNull() != CATALOG_HEADER) return invalid("invalid header")
            val points = LinkedHashMap<String, SourcePoint>()
            for (index in 1 until lines.size) {
                val line = lines[index]
                if (line.isBlank()) continue
                val fields = line.split('\t')
                val problem = when {
                    fields.size != 5 -> "must have exactly 5 fields"
                    !canonicalId(fields[0]) -> "invalid mutant id '${fields[0]}'"
                    fields[1].isBlank() -> "operator is blank"
                    fields[2].isBlank() -> "file is blank"
                    !isPositive(fields[3]) -> "line must be a positive integer"
                    !isPositive(fields[4]) -> "column must be a positive integer"
                    points.containsKey(fields[0]) -> "duplicate mutant id ${fields[0]}"
                    else -> null
                }
                if (problem != null) return invalid("line ${index + 1}: $problem")
                points[fields[0]] = fields.sourcePoint(4)
            }
            return TaskCatalog(points, null)
        }

        private fun canonicalId(id: String): Boolean {
            val suffix = id.substringAfterLast('#', "")
            val index = suffix.toIntOrNull() ?: return false
            return index >= 0 && suffix == index.toString()
        }
    }
}

/**
 * Checks one task's report against that same task's [catalog] (null when absent)
 * before anything is merged across tasks. The same ID in two different tasks is a legitimate cross-suite merge, so only
 * an invalid or duplicate-ID catalog (even when the report is empty), duplicate IDs inside the report, report IDs
 * missing from the task's own catalog, and IDs naming another source point than the catalog's are rejected here.
 */
internal fun checkTaskReport(task: String, catalog: TaskCatalog?, reportLines: List<String>): List<List<String>> {
    catalog?.problem?.let { throw GradleException("mutakt: invalid catalog for $task: $it") }
    val seen = HashSet<String>()
    return reportLines.filter { it.isNotBlank() }.mapIndexed { index, line ->
        val row = line.split('\t')
        reportRowProblem(row)?.let { throw GradleException("mutakt: malformed mutation report row ${index + 1} of task $task: $it") }
        val id = row[0]
        if (!seen.add(id)) throw GradleException("mutakt: duplicate report row for mutant $id in task $task")
        val expected = (catalog ?: throw GradleException("mutakt: catalog is missing for $task, which has report rows")).points[id]
            ?: throw GradleException("mutakt: report of task $task contains mutant $id absent from its own catalog")
        if (expected != row.sourcePoint(5)) {
            throw GradleException("mutakt: catalog identity conflict for mutant $id: operator, file, line and column must agree (task $task)")
        }
        row
    }
}

/** Merge suite reports without allowing an unresolved result to become a confirmed verdict. */
internal fun aggregateMutationRows(lines: List<String>): List<List<String>> {
    val precedence = REPORT_VERDICTS
    val rows = lines.filter { it.isNotBlank() }.mapIndexed { index, line ->
        val fields = line.split('\t')
        reportRowProblem(fields)?.let { throw GradleException("mutakt: malformed mutation report row ${index + 1}: $it") }
        fields
    }
    return rows.groupBy { it[0] }.toSortedMap().map { (id, duplicates) ->
        val first = duplicates.first()
        val point = first.sourcePoint(5)
        if (duplicates.any { row -> row.sourcePoint(5) != point }) {
            throw GradleException("mutakt: catalog identity conflict for mutant $id: operator, file, line and column must agree")
        }
        val verdict = duplicates.maxBy { precedence.indexOf(it[4]) }[4]
        val diagnostics = duplicates.flatMap { it.drop(6) }.distinct().sorted()
        listOf(id, point.operator, point.file, point.line.toString(), verdict, point.column.toString()) + diagnostics
    }
}
