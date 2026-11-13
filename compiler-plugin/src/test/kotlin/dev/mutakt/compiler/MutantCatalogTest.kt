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
        assertEquals(listOf("#0" to "NegateComparison", "#1" to "ConditionalBoundary"), mutants.map { it.id to it.operator })
        assertEquals(listOf(3, 3), mutants.map { it.line })
    }

    @Test
    fun `comparisons on one line are told apart by their column`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("fun twoOnALine(a: Int, b: Int) = a > 100 && b > 200", catalog)
        // 열 번호는 맨 끝 열임. 34는 `a > 100`과 `&&` 식 전체, 45는 `b > 200`이 시작하는 자리임.
        assertEquals(listOf("34", "34", "45", "45", "34"), catalog.readLines().drop(1).map { it.split('\t').last() })
    }

    @Test
    fun `members generated for a data class are not mutated`(@TempDir dir: File) {
        val catalog = File(dir, "mutants.tsv")
        compile("data class Point(val x: Int, val y: Int)", catalog)
        assertEquals(emptyList<Mutant>(), MutantCatalog.read(catalog))
    }
}
