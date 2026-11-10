package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutationReportTest {
    @Test
    fun `appended results read back in order`(@TempDir dir: File) {
        val report = File(dir, "out/report.tsv")
        assertEquals(emptyList<MutantResult>(), MutationReport.read(report))

        val first = Mutant("#0", "NegateComparison", "A.kt", 3, 5)
        val second = Mutant("#1", "ConditionalBoundary", "A.kt", 3, 5)
        MutationReport.append(report, first, Status.KILLED)
        MutationReport.append(report, second, Status.SURVIVED)

        assertEquals(
            listOf(MutantResult(first, Status.KILLED), MutantResult(second, Status.SURVIVED)),
            MutationReport.read(report),
        )
    }

    @Test
    fun `the column comes last so the status stays the fifth field`(@TempDir dir: File) {
        val report = File(dir, "report.tsv")
        MutationReport.append(report, Mutant("#0", "NegateComparison", "A.kt", 3, 5), Status.SURVIVED)
        assertEquals(listOf("#0\tNegateComparison\tA.kt\t3\tSURVIVED\t5"), report.readLines())
    }
}
