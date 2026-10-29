package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/**
 * 같음 비교를 뒤집음. `a == b` → `!(a == b)`.
 *
 * IR에는 `!=`가 따로 없고 `!(a == b)`로 들어 있음. 그래서 안쪽 `==`만 바꿔도 `!=`는 `==`로 바뀜.
 */
data object NegateEquality : MutationOperator {
    override fun IrBuilderWithScope.mutate(call: IrCall, copy: (IrExpression) -> IrExpression): IrExpression? {
        if (call.symbol != context.irBuiltIns.eqeqSymbol) return null
        return irCall(context.irBuiltIns.booleanNotSymbol).apply { arguments[0] = copy(call) }
    }
}
