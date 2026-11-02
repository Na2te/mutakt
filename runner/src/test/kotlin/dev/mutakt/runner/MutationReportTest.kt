package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutationReportTest {
    @Test
    fun `appended results read back in order`(@TempDir dir: File) {
        val report = File(dir, "out/report.tsv")
        assertEquals(emptyList<MutantResult>(), MutationReport.read(report))

        val first = Mutant("#0", "NegateComparison", "A.kt", 3)
        val second = Mutant("#1", "ConditionalBoundary", "A.kt", 3)
        MutationReport.append(report, first, Status.KILLED)
        MutationReport.append(report, second, Status.SURVIVED)

        assertEquals(
            listOf(MutantResult(first, Status.KILLED), MutantResult(second, Status.SURVIVED)),
            MutationReport.read(report),
        )
    }
}
