package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/** Produces the mutated replacement of a call, or `null` when the call is not a target. */
interface MutationOperator {
    /** Builds the replacement from copies of [call]'s parts; [call] itself stays in the original branch. */
    fun IrBuilderWithScope.mutate(call: IrCall, copy: (IrExpression) -> IrExpression): IrExpression?
}
