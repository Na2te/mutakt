package dev.mutakt.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

private const val INPUT = "fun keep(a: Boolean, b: Boolean) = a && b\nfun take(n: Int) = n.plus(2)"

class SourceRangeTest {
    @Test
    fun `only nonempty operator ranges inside the source limit can be scanned`() {
        assertTrue(validOperatorRange(0, 1, 1))
        assertTrue(validOperatorRange(1, 3, 4))
        assertFalse(validOperatorRange(-1, 1, 2))
        assertFalse(validOperatorRange(0, 0, 1))
        assertFalse(validOperatorRange(2, 1, 3))
        assertFalse(validOperatorRange(1, 3, 2))
    }

    @Test
    fun locationsRespectTheAvailableSourceAndExpressionBoundaries() {
        val lookup = SourceLogicalOperators { INPUT }
        val dot = INPUT.indexOf('.')
        val name = INPUT.indexOf("plus")
        val logical = INPUT.indexOf("&&")
        assertEquals(name, lookup.operatorOffset(dot, INPUT.length))
        assertEquals(logical, lookup.operatorOffset(logical, logical + 2))
        assertNull(lookup.operatorOffset(-1, name))
        assertNull(lookup.operatorOffset(name, dot))
        assertNull(lookup.operatorOffset(name, name))
        assertNull(lookup.operatorOffset(dot, INPUT.length + 1))

        val leftEnd = logical - 1
        val rightStart = logical + 3
        fun matches(start: Int, end: Int, limit: Int) = lookup.hasLogicalOperator(start, end, limit, isOr = false)
        assertFalse(matches(-1, rightStart, rightStart + 1))
        assertFalse(matches(leftEnd, rightStart, logical))
        assertFalse(matches(leftEnd, INPUT.length + 1, INPUT.length + 2))
        assertTrue(matches(leftEnd, rightStart, rightStart))
        assertTrue(matches(leftEnd, INPUT.length, INPUT.length + 1))
        assertFalse(lookup.hasLogicalOperator(leftEnd, rightStart, rightStart, isOr = true))
    }

    @Test
    fun `missing source cannot establish the position or presence of an operator`() {
        val missing = SourceLogicalOperators { null }
        assertNull(missing.operatorOffset(0, 2))
        assertFalse(missing.hasLogicalOperator(0, 2, 2, isOr = true))
    }

    @Test
    fun `the first written operator wins over comments and grouping parentheses`() {
        val grouped = "(a) /* - */ + (b)"
        val lookup = SourceLogicalOperators { grouped }
        assertEquals(grouped.indexOf('+'), lookup.operatorOffset(grouped.indexOf(')'), grouped.indexOf('b')))
        assertNull(lookup.operatorOffset(0, grouped.indexOf('+')))
    }

    @Test
    fun `a safe call needs the dot and a name inside the requested range`() {
        val safe = "value?.plus(other)"
        val lookup = SourceLogicalOperators { safe }
        val start = safe.indexOf('?')
        assertEquals(safe.indexOf("plus"), lookup.operatorOffset(start, safe.indexOf('(')))
        assertNull(lookup.operatorOffset(start, safe.indexOf('.')))
        assertNull(lookup.operatorOffset(start, safe.indexOf("plus")))
        val elvis = "value ?: other"
        assertNull(SourceLogicalOperators { elvis }.operatorOffset(elvis.indexOf('?'), elvis.indexOf("other")))
    }

    @Test
    fun `a safe arithmetic call points to its name in the catalog`(@TempDir dir: File) {
        val source = "fun add(value: Int?, other: Int) = value?.plus(other)"
        val catalog = File(dir, "safe.tsv")
        compile(source, catalog)
        val plus = MutantCatalog.read(catalog).single { it.operator == "ReplaceArithmetic" }
        assertEquals(1 to source.indexOf("plus") + 1, plus.line to plus.column)
    }

    @Test
    fun `the catalog points to the written logical operator and named call`(@TempDir dir: File) {
        val catalog = File(dir, "operators.tsv")
        compile(INPUT, catalog)
        val sites = MutantCatalog.read(catalog)
        val logic = sites.single { it.operator == "ReplaceLogical" }
        val plus = sites.single { it.operator == "ReplaceArithmetic" }
        assertEquals(1 to INPUT.indexOf("&&") + 1, logic.line to logic.column)
        assertEquals(2 to INPUT.substringAfter('\n').indexOf("plus") + 1, plus.line to plus.column)
    }
}
