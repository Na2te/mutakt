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

    private fun cat(id: String = ":core#1") = "$id\tNegateComparison\tCore.kt\t3\t7"
    private val header = CATALOG_HEADER

    private fun failure(task: String = "t", catalog: List<String>?, report: List<String>) =
        assertThrows(GradleException::class.java) { checkTaskReport(task, catalog?.let(TaskCatalog::parse), report) }.message!!

    @Test
    fun `a catalog accepts index zero and identifies a malformed id at its file line`() {
        val valid = cat(":core#0")
        checkTaskReport("t", TaskCatalog.parse(listOf(header, valid)), listOf(row(":core#0")))
        for (id in listOf("missing-index", ":core#-1", ":core#01", ":core#2147483648")) {
            assertEquals("mutakt: invalid catalog for t: line 3: invalid mutant id '$id'",
                failure(catalog = listOf(header, valid, cat(id)), report = emptyList()))
        }
    }

    @Test
    fun `both report readers identify the malformed row after a valid row`() {
        val rows = listOf(row(), "too\tfew")
        val reason = "expected at least 6 tab-separated fields"
        assertEquals("mutakt: malformed mutation report row 2 of task t: $reason",
            failure(catalog = listOf(header, cat()), report = rows))
        val aggregate = assertThrows(GradleException::class.java) { aggregateMutationRows(rows) }
        assertEquals("mutakt: malformed mutation report row 2: $reason", aggregate.message)
    }

    @Test
    fun `a task report is checked against its own catalog before merging`() {
        // Legitimate: the same ID in two tasks (different suites over one module) each match their own catalog.
        checkTaskReport("a", TaskCatalog.parse(listOf(header, cat())), listOf(row(status = "KILLED")))
        checkTaskReport("b", TaskCatalog.parse(listOf(header, cat())), listOf(row(status = "SURVIVED")))
        checkTaskReport("c", null, emptyList())
        // Duplicate IDs inside one task's report are not a cross-suite merge.
        assertTrue("duplicate report row" in failure(catalog = listOf(header, cat()), report = listOf(row(), row(status = "KILLED"))))
        // A catalog with a duplicate ID or a bad header is rejected even when the report is empty.
        assertTrue("duplicate mutant id" in failure(catalog = listOf(header, cat(), cat()), report = emptyList()))
        assertTrue("invalid header" in failure(catalog = listOf("id\toperator", cat()), report = emptyList()))
        assertTrue("exactly 5 fields" in failure(catalog = listOf(header, cat() + "\tx"), report = emptyList()))
        // An ID that only another task's catalog lists is not this task's mutant.
        assertTrue("absent from its own catalog" in failure(catalog = listOf(header, cat(":other#1")), report = listOf(row())))
        assertTrue("catalog is missing" in failure(catalog = null, report = listOf(row())))
        // Same ID, different source point.
        val moved = row().replace("\t3\t", "\t4\t")
        assertTrue("catalog identity conflict" in failure(catalog = listOf(header, cat()), report = listOf(moved)))
        assertTrue("(task t)" in failure(catalog = listOf(header, cat()), report = listOf(moved)))
        // Malformed positions and blank operator/file fail even though the ID exists.
        assertTrue("column must be" in failure(catalog = listOf(header, cat()), report = listOf(row().replace("\t7", "\t"))))
        assertTrue("operator is blank" in failure(catalog = listOf(header, cat()), report = listOf(row().replace("NegateComparison", ""))))
        assertTrue("file is blank" in failure(catalog = listOf(header, cat()), report = listOf(row().replace("Core.kt", " "))))
    }

    @Test
    fun `blank lines are ignored and rows are sorted by mutant id`() {
        val lines = listOf(row(":z#1"), "", "  ", row(":a#2"), row(":a#1"))
        assertEquals(listOf(":a#1", ":a#2", ":z#1"), aggregateMutationRows(lines).map { it[0] })
        assertEquals(emptyList<List<String>>(), aggregateMutationRows(listOf("", "\t")))
        val padded = row().replace("\t3\t", "\t+3\t").replace("\t7", "\t07")
        assertEquals(listOf(row().split('\t')), aggregateMutationRows(listOf(padded, row())))
    }
}
