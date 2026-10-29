package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/** `a == b` → `!(a == b)`; `!=` is `!(a == b)` in IR, so it turns into `==`. */
data object NegateEquality : MutationOperator {
    override fun IrBuilderWithScope.mutate(call: IrCall, copy: (IrExpression) -> IrExpression): IrExpression? {
        if (call.symbol != context.irBuiltIns.eqeqSymbol) return null
        return irCall(context.irBuiltIns.booleanNotSymbol).apply { arguments[0] = copy(call) }
    }
}
