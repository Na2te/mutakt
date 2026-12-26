@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

private const val INPUT = "fun keep(a: Boolean, b: Boolean) = a && b\nfun take(n: Int) = n.plus(2)"

@OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
class InspectSourceRanges : TestFileRegistrar() {
    override fun change(file: IrFile) {
        val lookup = SourceLogicalOperators(file)
        val dot = INPUT.indexOf('.')
        val name = INPUT.indexOf("plus")
        val logical = INPUT.indexOf("&&")
        assertEquals(name, lookup.operatorOffset(dot, INPUT.length))
        assertEquals(logical, lookup.operatorOffset(logical, logical + 2))
        assertNull(lookup.operatorOffset(-1, name))
        assertNull(lookup.operatorOffset(name, dot))
        assertNull(lookup.operatorOffset(name, name))
        assertNull(lookup.operatorOffset(dot, INPUT.length + 1))

        val function = file.declarations.filterIsInstance<IrSimpleFunction>().single { it.name.asString() == "keep" }
        val body = function.body as IrBlockBody
        val expr = (body.statements.single() as IrReturn).value as IrWhen
        assertTrue(expr in lookup)
        val branch = expr.branches.first()
        val original = branch.result
        val left = branch.condition
        fun matches(start: Int, end: Int, limit: Int): Boolean {
            val wrapped = IrWhenImpl(expr.startOffset, limit, expr.type, expr.origin)
            wrapped.branches.addAll(expr.branches)
            branch.condition = IrBlockImpl(left.startOffset, start, left.type, null, listOf(left))
            branch.result = IrBlockImpl(end, end + 1, original.type, null, listOf(original))
            return try {
                wrapped in lookup
            } finally {
                branch.condition = left
                branch.result = original
            }
        }
        assertFalse(matches(-1, original.startOffset, expr.endOffset))
        assertFalse(matches(left.endOffset, original.startOffset, logical))
        assertFalse(matches(left.endOffset, INPUT.length + 1, INPUT.length + 2))
        assertTrue(matches(left.endOffset, original.startOffset, original.startOffset))
        assertTrue(matches(left.endOffset, INPUT.length, INPUT.length + 1))
    }
}

class SourceRangeTest {
    @Test
    fun locationsRespectTheAvailableSourceAndExpressionBoundaries(@TempDir dir: File) {
        compile(INPUT, File(dir, "operators.tsv"), precedingPlugin = testFilePlugin(dir, InspectSourceRanges::class.java))
    }
}
