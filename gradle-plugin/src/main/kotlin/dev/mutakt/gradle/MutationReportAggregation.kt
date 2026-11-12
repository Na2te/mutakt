package dev.mutakt.gradle

import org.gradle.api.GradleException

/** Merge suite reports without allowing an unresolved result to become a confirmed verdict. */
internal fun aggregateMutationRows(lines: List<String>): List<List<String>> {
    val precedence = listOf("SURVIVED", "TIMED_OUT", "KILLED", "CRASHED", "UNSTABLE")
    val rows = lines.filter { it.isNotBlank() }.mapIndexed { index, line ->
        val fields = line.split('\t')
        fun malformed(reason: String): Nothing =
            throw GradleException("mutakt: malformed mutation report row ${index + 1}: $reason")
        if (fields.size < 6) malformed("expected at least 6 tab-separated fields")
        if (fields[0].isBlank()) malformed("mutant id is blank")
        if (fields[3].toIntOrNull()?.let { it > 0 } != true) malformed("line must be a positive integer")
        if (fields[5].toIntOrNull()?.let { it > 0 } != true) malformed("column must be a positive integer")
        if (fields[4] !in precedence) malformed("unknown verdict '${fields[4]}'")
        fields
    }
    return rows.groupBy { it[0] }.toSortedMap().map { (id, duplicates) ->
        val first = duplicates.first()
        val identityColumns = listOf(1, 2, 3, 5)
        if (duplicates.any { row -> identityColumns.any { row[it] != first[it] } }) {
            throw GradleException("mutakt: catalog identity conflict for mutant $id: operator, file, line and column must agree")
        }
        val verdict = duplicates.maxBy { precedence.indexOf(it[4]) }[4]
        val diagnostics = duplicates.flatMap { it.drop(6) }.distinct().sorted()
        first.take(6).toMutableList().apply { this[4] = verdict }.toList() + diagnostics
    }
}
