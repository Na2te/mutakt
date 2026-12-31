package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutantCatalogFormatTest {
    @Test
    fun `writing rejects each column and row separator without overwriting the previous file`(@TempDir dir: File) {
        val file = File(dir, "nested/catalog.tsv")
        val original = Mutant(":app#0", "ZeroReturn", "A.kt", 1, 1)
        MutantCatalog.write(file, listOf(original))
        for ((separator, escaped) in listOf("\t" to "\\t", "\n" to "\\n", "\r" to "\\r")) {
            val bad = original.copy(file = "a${separator}b.kt")
            val failure = assertThrows(IllegalArgumentException::class.java) {
                MutantCatalog.write(file, listOf(bad))
            }
            assertTrue("a${escaped}b.kt" in failure.message.orEmpty(), failure.message)
            assertEquals(listOf(original), MutantCatalog.read(file))
        }
    }

    private val header = "id\toperator\tfile\tline\tcolumn"

    private fun read(dir: File, vararg lines: String) = MutantCatalog.read(File(dir, "catalog.tsv").apply { writeText(lines.joinToString("\n")) })

    @Test
    fun `a catalog with a header, the default module, a hash in the module and loose positions is read`(@TempDir dir: File) {
        val mutants = read(dir, header, "#0\tZeroReturn\tA.kt\t1\t2", "a#b#3\tZeroReturn\tB.kt\t+4\t05", "")
        assertEquals(listOf("#0", "a#b#3"), mutants.map { it.id })
        assertEquals(listOf(1 to 2, 4 to 5), mutants.map { it.line to it.column })
        assertEquals(emptyList<Mutant>(), read(dir, header))
    }

    @Test
    fun `a malformed row reports its physical line after blank rows`(@TempDir dir: File) {
        val catalog = File(dir, "catalog.tsv")
        val error = assertThrows(IllegalArgumentException::class.java) {
            read(dir, header, "#0\tZeroReturn\tA.kt\t1\t1", "", "incomplete")
        }
        assertTrue("$catalog, line 4:" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `a missing header, a malformed line, a bad or repeated id and a bad position are rejected`(@TempDir dir: File) {
        val row = "#0\tZeroReturn\tA.kt\t1\t1"
        val bad = listOf(
            arrayOf(row, "#1\tZeroReturn\tA.kt\t2\t1"), emptyArray<String>(), arrayOf(header, "#0\tZeroReturn\tA.kt\t1"),
            arrayOf(header, "$row\textra"), arrayOf(header, row, row.replace("ZeroReturn", "NullReturn")),
            arrayOf(header, "#0\t \tA.kt\t1\t1"), arrayOf(header, "#0\tZeroReturn\t\t1\t1"),
        ) + listOf("", ":app", ":app#", ":app#-1", ":app#+3", ":app#03", ":app#2147483648", ":app#3x").map { arrayOf(header, row.replace("#0", it)) } +
            listOf("0", "-1", "x", "", "2147483648").flatMap { listOf(arrayOf(header, "#0\tZeroReturn\tA.kt\t$it\t1"), arrayOf(header, "#0\tZeroReturn\tA.kt\t1\t$it")) }
        for (lines in bad) assertThrows(IllegalArgumentException::class.java, { read(dir, *lines) }, lines.joinToString("|"))
    }
}
