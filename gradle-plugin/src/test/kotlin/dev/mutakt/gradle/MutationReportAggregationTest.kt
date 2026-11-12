package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MutationReportAggregationTest {
    private fun row(id: String = ":core#1", status: String = "SURVIVED", diagnostics: String = "") =
        "$id\tNegateComparison\tCore.kt\t3\t$status\t7$diagnostics"

    @Test
    fun `a kill from one suite wins over survivors and diagnostics are combined deterministically`() {
        val lines = listOf(row(status = "SURVIVED", diagnostics = "\tzeta"),
            row(status = "KILLED", diagnostics = "\tbeta\tzeta"), row(status = "KILLED", diagnostics = "\talpha"))
        val expected = listOf(row(status = "KILLED").split('\t') + listOf("alpha", "beta", "zeta"))
        assertEquals(expected, aggregateMutationRows(lines))
        assertEquals(expected, aggregateMutationRows(lines.reversed()))
    }

    @Test
    fun `unresolved results are not masked by kills`() {
        for (unresolved in listOf("CRASHED", "UNSTABLE")) {
            val merged = aggregateMutationRows(listOf(row(status = "KILLED"), row(status = unresolved)))
            assertEquals(unresolved, merged.single()[4])
        }
        assertEquals("UNSTABLE", aggregateMutationRows(listOf(row(status = "CRASHED"), row(status = "UNSTABLE"))).single()[4])
        assertEquals("KILLED", aggregateMutationRows(listOf(row(status = "TIMED_OUT"), row(status = "KILLED"))).single()[4])
        assertEquals("TIMED_OUT", aggregateMutationRows(listOf(row(), row(status = "TIMED_OUT"))).single()[4])
    }

    @Test
    fun `conflicting catalog identity is rejected for every identity field`() {
        for (column in listOf(1, 2, 3, 5)) {
            val changed = row().split('\t').toMutableList().apply {
                this[column] = if (column == 3 || column == 5) "9" else "different"
            }.joinToString("\t")
            val failure = assertThrows(GradleException::class.java) { aggregateMutationRows(listOf(row(), changed)) }
            assertTrue(failure.message!!.contains("catalog identity conflict for mutant :core#1"))
        }
    }

    @Test
    fun `malformed rows fail with a clear reason`() {
        val invalid = mapOf(
            "few\tfields" to "at least 6",
            row(id = " ") to "id is blank",
            row(status = "UNKNOWN") to "unknown verdict",
            row().replace("\t3\t", "\t0\t") to "line must be a positive integer",
            row().replace("\t7", "\t-1") to "column must be a positive integer",
            row().replace("\t3\t", "\t2147483648\t") to "line must be a positive integer",
        )
        invalid.forEach { (line, reason) ->
            val failure = assertThrows(GradleException::class.java) { aggregateMutationRows(listOf(line)) }
            assertTrue(failure.message!!.contains(reason), failure.message)
        }
    }

    @Test
    fun `blank lines are ignored and rows are sorted by mutant id`() {
        val lines = listOf(row(":z#1"), "", "  ", row(":a#2"), row(":a#1"))
        assertEquals(listOf(":a#1", ":a#2", ":z#1"), aggregateMutationRows(lines).map { it[0] })
        assertEquals(emptyList<List<String>>(), aggregateMutationRows(listOf("", "\t")))
    }
}
