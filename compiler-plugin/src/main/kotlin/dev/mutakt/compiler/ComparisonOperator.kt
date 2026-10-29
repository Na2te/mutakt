package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/**
 * Swaps one ordering comparison for another of the same operand type.
 * [replace] maps an index of `<`, `<=`, `>`, `>=` (0‥3) to the index of its replacement.
 */
sealed class ComparisonOperator(private val replace: (Int) -> Int) : MutationOperator {
    override fun IrBuilderWithScope.mutate(call: IrCall, copy: (IrExpression) -> IrExpression): IrExpression? {
        val builtIns = context.irBuiltIns
        val tables = listOf(
            builtIns.lessFunByOperandType,
            builtIns.lessOrEqualFunByOperandType,
            builtIns.greaterFunByOperandType,
            builtIns.greaterOrEqualFunByOperandType,
        )
        val index = tables.indexOfFirst { call.symbol in it.values }
        if (index < 0) return null
        val operandType = tables[index].entries.first { it.value == call.symbol }.key
        return irCall(tables[replace(index)].getValue(operandType)).apply {
            arguments[0] = copy(call.arguments[0]!!)
            arguments[1] = copy(call.arguments[1]!!)
        }
    }
}

/** `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b`. */
data object NegateComparison : ComparisonOperator({ 3 - it })

/** `a < b` ↔ `a <= b`, `a > b` ↔ `a >= b`. */
data object ConditionalBoundary : ComparisonOperator({ it xor 1 })
