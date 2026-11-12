package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin

/** Source `!` and `.not()`; lowered !=, !in and custom operators have different symbols or origins. */
data object RemoveBooleanNegation : MutationOperator {
    override fun targets(call: IrCall, builtIns: IrBuiltIns): Boolean =
        call.symbol == builtIns.booleanNotSymbol && (call.origin == null || call.origin == IrStatementOrigin.EXCL)

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression = operand(0)
}
