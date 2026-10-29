package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/** `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b`. */
object NegateComparison : MutationOperator {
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
        return irCall(tables[3 - index].getValue(operandType)).apply {
            arguments[0] = copy(call.arguments[0]!!)
            arguments[1] = copy(call.arguments[1]!!)
        }
    }
}
