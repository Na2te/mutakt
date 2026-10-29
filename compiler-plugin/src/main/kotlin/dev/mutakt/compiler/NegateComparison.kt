package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/**
 * 비교를 반대로 뒤집음. `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b`.
 *
 * IR에서 `<`·`<=`·`>`·`>=`는 피연산자 타입(Int·Long·Double…)마다 따로 있는 내장 함수 호출임. `compareTo`를
 * 거치는 비교(String 등)도 `compareTo(a, b) < 0`으로 바뀌어 있어 같은 내장 함수로 잡힘.
 */
object NegateComparison : MutationOperator {
    override fun IrBuilderWithScope.mutate(call: IrCall, copy: (IrExpression) -> IrExpression): IrExpression? {
        val builtIns = context.irBuiltIns
        // 순서가 계약임: 0 `<`, 1 `<=`, 2 `>`, 3 `>=`. 반대 비교는 `3 - 번호`로 구함.
        val tables = listOf(
            builtIns.lessFunByOperandType,
            builtIns.lessOrEqualFunByOperandType,
            builtIns.greaterFunByOperandType,
            builtIns.greaterOrEqualFunByOperandType,
        )
        val index = tables.indexOfFirst { call.symbol in it.values }
        if (index < 0) return null
        // 같은 피연산자 타입의 반대 비교 함수를 골라야 타입이 맞음.
        val operandType = tables[index].entries.first { it.value == call.symbol }.key
        return irCall(tables[3 - index].getValue(operandType)).apply {
            arguments[0] = copy(call.arguments[0]!!)
            arguments[1] = copy(call.arguments[1]!!)
        }
    }
}
