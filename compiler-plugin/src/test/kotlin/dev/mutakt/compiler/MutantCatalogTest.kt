package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutantCatalogTest {
    @Test
    fun `every mutant is listed with its operator and line`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile(
            """
            fun isAdult(age: Int) =
                age >= 18
            """,
            catalog,
        )
        val mutants = MutantCatalog.read(catalog)
        assertEquals(
            listOf("#0" to "NegateComparison", "#1" to "ConditionalBoundary", "#2" to "TrueReturn", "#3" to "FalseReturn"),
            mutants.map { it.id to it.operator },
        )
        // 식 본문의 반환값 변이체도 `=` 줄이 아니라 돌려줄 식이 시작하는 줄을 가리킴.
        assertEquals(listOf(3, 3, 3, 3), mutants.map { it.line })
    }

    @Test
    fun `comparisons on one line are told apart by their column`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("fun twoOnALine(a: Int, b: Int) = a > 100 && b > 200", catalog)
        // 열 번호는 맨 끝 열임. 34는 `a > 100`과 `&&` 식 전체, 45는 `b > 200`이 시작하는 자리임.
        // 마지막 둘은 식 전체를 돌려주는 반환값 변이체로, 돌려줄 식이 시작하는 34를 가리킴.
        assertEquals(listOf("34", "34", "45", "45", "34", "34", "34"), catalog.readLines().drop(1).map { it.split('\t').last() })
    }

    @Test
    fun `members generated for a data class are not mutated`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("data class Point(val x: Int, val y: Int)", catalog)
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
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
