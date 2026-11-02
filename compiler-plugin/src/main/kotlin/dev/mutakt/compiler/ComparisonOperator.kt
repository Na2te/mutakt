package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/**
 * 대소 비교 하나를 같은 피연산자 타입의 다른 대소 비교로 바꿈.
 *
 * IR에서 `<`·`<=`·`>`·`>=`는 피연산자 타입(Int·Long·Double…)마다 따로 있는 내장 함수 호출임. `compareTo`를
 * 거치는 비교(String 등)도 `compareTo(a, b) < 0`으로 바뀌어 있어 같은 내장 함수로 잡힘.
 *
 * @param replace 비교 번호(0 `<`, 1 `<=`, 2 `>`, 3 `>=`)를 바꿀 비교 번호로 옮기는 함수.
 */
sealed class ComparisonOperator(private val replace: (Int) -> Int) : MutationOperator {
    // 순서가 replace의 번호임. 바꾸면 두 연산자의 뜻이 함께 바뀜.
    private fun tables(builtIns: IrBuiltIns) = listOf(
        builtIns.lessFunByOperandType,
        builtIns.lessOrEqualFunByOperandType,
        builtIns.greaterFunByOperandType,
        builtIns.greaterOrEqualFunByOperandType,
    )

    override fun targets(call: IrCall, builtIns: IrBuiltIns): Boolean = tables(builtIns).any { call.symbol in it.values }

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression {
        val tables = tables(context.irBuiltIns)
        val index = tables.indexOfFirst { call.symbol in it.values }
        // 같은 피연산자 타입의 비교 함수를 골라야 타입이 맞음.
        val operandType = tables[index].entries.first { it.value == call.symbol }.key
        return irCall(tables[replace(index)].getValue(operandType)).apply {
            arguments[0] = operand(0)
            arguments[1] = operand(1)
        }
    }
}

/**
 * 비교를 반대로 뒤집음. `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b`.
 *
 * `data object`라 `toString()`이 이름 그대로 나오고, 그 이름이 변이체 목록·보고서의 연산자 이름이 됨.
 */
data object NegateComparison : ComparisonOperator({ 3 - it })

/**
 * 경계를 한 칸 옮김. `a < b` ↔ `a <= b`, `a > b` ↔ `a >= b`.
 *
 * 경계값(`age >= 18`의 18)을 확인하는 테스트가 없으면 살아남는 변이체임.
 */
data object ConditionalBoundary : ComparisonOperator({ it xor 1 })
