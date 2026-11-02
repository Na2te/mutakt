package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/**
 * 같음 비교를 뒤집음. `a == b` → `!(a == b)`.
 *
 * IR에는 `!=`가 따로 없고 `!(a == b)`로 들어 있음. 그래서 안쪽 `==`만 바꿔도 `!=`는 `==`로 바뀜.
 * 실수(`Float`·`Double`, nullable 포함)의 `==`는 IEEE 754 규칙(NaN·-0.0)을 따르는 별도 내장 함수로 들어 있어
 * 그것도 대상임.
 */
data object NegateEquality : MutationOperator {
    override fun targets(call: IrCall, builtIns: IrBuiltIns): Boolean =
        call.symbol == builtIns.eqeqSymbol || call.symbol in builtIns.ieee754equalsFunByOperandType.values

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression {
        val equal = irCall(call.symbol).apply {
            arguments[0] = operand(0)
            arguments[1] = operand(1)
        }
        return irCall(context.irBuiltIns.booleanNotSymbol).apply { arguments[0] = equal }
    }
}
