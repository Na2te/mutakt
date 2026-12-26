package dev.mutakt.compiler

import dev.mutakt.compiler.OrderMask.EQUAL
import dev.mutakt.compiler.OrderMask.GREATER
import dev.mutakt.compiler.OrderMask.LESS
import dev.mutakt.compiler.OrderMask.ORDERED
import dev.mutakt.compiler.OrderMask.UNORDERED
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ValueRelationsTest {
    @Test
    fun reversedOrdersMatchSwappingTheComparedValues() {
        val values = listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
        fun order(a: Int, b: Int) = when {
            a < b -> LESS
            a > b -> GREATER
            else -> EQUAL
        }
        for (a in values) for (b in values) {
            val observed = OrderMask.of(a.compareTo(b))
            assertEquals(order(a, b), observed)
            assertEquals(order(b, a), OrderMask.reversed(observed))
        }
        assertEquals(UNORDERED or GREATER, OrderMask.reversed(UNORDERED or LESS))
    }

    @Test
    fun aStrictComparisonPropagatesAcrossANonStrictOneOnlyWhileBothFactsAreInScope() {
        val a = IrVariableSymbolImpl()
        val b = IrVariableSymbolImpl()
        val c = IrVariableSymbolImpl()
        val path = ValueRelations.EMPTY.with(a, b, LESS).with(b, c, LESS or EQUAL)
        assertEquals(LESS, path.from(a, ORDERED)[c])
        assertEquals(GREATER, path.from(c, ORDERED)[a])
        assertNull(path.restrictedTo(setOf(a, c)).from(a, ORDERED)[c])
    }

    @Test
    fun intersectingAndMergingPathsPreserveOnlyTheSupportedOrders() {
        val a = IrVariableSymbolImpl()
        val b = IrVariableSymbolImpl()
        fun relation(mask: Int) = ValueRelations.EMPTY.with(a, b, mask)
        val left = relation(LESS or EQUAL)
        val right = relation(GREATER or EQUAL)
        assertEquals(EQUAL, left.meet(right)?.from(a, ORDERED)?.get(b))
        assertNull(left.meet(relation(GREATER)))
        assertEquals(LESS or EQUAL, left.meet(ValueRelations.EMPTY)?.from(a, ORDERED)?.get(b))
        assertNull(left.join(right) { ORDERED }.from(a, ORDERED)[b])
        assertEquals(LESS or EQUAL, left.join(relation(LESS)) { ORDERED }.from(a, ORDERED)[b])
    }
}
