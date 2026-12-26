package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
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
    fun namedArithmeticPointsAtTheMethodEvenAcrossCommentsAndSafeCalls(@TempDir dir: File) {
        val source = """
            fun direct(n: Int) = (n) /* + */ . /* - */ plus(2)
            fun safe(n: Int?) = n?.minus(2)
            fun grouped(n: Int) = ((n)) /* * */ + (2)
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        compile(source, catalog)
        val points = MutantCatalog.read(catalog).filter { it.operator == "ReplaceArithmetic" }
        val tokens = listOf("plus", "minus", "+")
        val expected = source.lines().mapIndexed { index, line -> index + 1 to line.indexOf(tokens[index]) + 1 }
        assertEquals(expected, points.map { it.line to it.column })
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
}
