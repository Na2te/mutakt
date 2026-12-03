package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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
        // 열 번호는 맨 끝 열임. 비교와 `&&`는 연산자 자리(36 `>`, 47 `>`, 42 `&&`)임.
        // 마지막 둘은 식 전체를 돌려주는 반환값 변이체로, 돌려줄 식이 시작하는 34를 가리킴.
        assertEquals(listOf("36", "36", "47", "47", "42", "34", "34"), catalog.readLines().drop(1).map { it.split('\t').last() })
    }

    @Test
    fun `operators whose left operands start together point at their own tokens`(@TempDir dir: File) {
        val source = """
            fun inner(y: Int, x: Int): Int = y * x + 1
            fun scan(xs: IntArray, i: Int) = i < xs.size && xs[i] > 0 && i >= 0
            fun named(a: Int) = a.plus(1)
            fun spread(xs: List<Int>, a: Int) = (a - 1) * xs
                .sum() >
                10
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        compile(source, catalog)
        val lines = source.lines()
        val operators = setOf("ReplaceArithmetic", "NegateComparison", "ReplaceLogical")
        val points = MutantCatalog.read(catalog).filter { it.operator in operators }
            .map { "${it.operator} ${it.line}:${lines[it.line - 1].substring(it.column - 1).substringBefore(' ')}" }
        // 왼쪽 피연산자가 같은 자리에서 시작하는 `*`와 `+`, 두 `&&`도 열이 다름. 여러 줄이면 연산자가 있는 줄임.
        assertEquals(
            listOf(
                "ReplaceArithmetic 1:*", "ReplaceArithmetic 1:+",
                "NegateComparison 2:<", "NegateComparison 2:>", "ReplaceLogical 2:&&", "NegateComparison 2:>=", "ReplaceLogical 2:&&",
                "ReplaceArithmetic 3:plus(1)",
                "ReplaceArithmetic 4:-", "ReplaceArithmetic 4:*", "NegateComparison 5:>",
            ),
            points,
        )
        val logical = MutantCatalog.read(catalog).filter { it.operator == "ReplaceLogical" }
        assertEquals(2, logical.map { it.line to it.column }.distinct().size)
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
