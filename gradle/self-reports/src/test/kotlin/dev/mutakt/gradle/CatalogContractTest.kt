package dev.mutakt.gradle

import dev.mutakt.compiler.Mutant
import dev.mutakt.compiler.MutantCatalog as CompilerCatalog
import dev.mutakt.runner.InvalidCatalogException
import dev.mutakt.runner.MutantCatalog as RunnerCatalog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CatalogContractTest {
    @Test
    fun `a compiler catalog identifies the same mutants in the runner and in the Gradle report`(@TempDir dir: File) {
        val file = File(dir, "mutants.tsv")
        val original = listOf(
            Mutant("#0", "ZeroReturn", "src/값.kt", 1, 9),
            Mutant(":app#debug#2147483647", "NegateComparison", "src/A B.kt", 17, 1),
        )
        CompilerCatalog.write(file, original)
        assertEquals(original, CompilerCatalog.read(file))
        val catalog = TaskCatalog.parse(file.readLines())
        assertNull(catalog.problem)
        val mutants = RunnerCatalog.read(file)
        assertEquals(original, mutants.map { Mutant(it.id, it.operator, it.file, it.line, it.column) })
        val rows = mutants.map { listOf(it.id, it.operator, it.file, it.line, "KILLED", it.column).joinToString("\t") }
        checkTaskReport(":app:mutate", catalog, rows)
        assertEquals(original.map { it.id }.toSet(), catalog.points.keys)
    }

    @Test
    fun `all three readers reject the same malformed catalogs`(@TempDir dir: File) {
        val file = File(dir, "mutants.tsv")
        val row = "#0\tZeroReturn\tFile.kt\t1\t1"
        for (bad in listOf(
            row.replace("#0", "#01"), row.replace("#0", "#-1"), row.replace("#0", "#2147483648"),
            row.replace("ZeroReturn", ""), row.replace("File.kt", ""), row.replace("\t1\t", "\t0\t"),
            row.dropLast(1) + "0", row + "\textra", "$row\n$row",
        )) {
            file.writeText("$CATALOG_HEADER\n$bad")
            assertThrows(IllegalArgumentException::class.java, { CompilerCatalog.read(file) }, bad)
            assertThrows(InvalidCatalogException::class.java, { RunnerCatalog.read(file) }, bad)
            assertNotNull(TaskCatalog.parse(file.readLines()).problem, bad)
        }
    }
}
