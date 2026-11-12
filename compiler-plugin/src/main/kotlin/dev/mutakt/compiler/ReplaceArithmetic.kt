package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.functions

/** Signed primitive numeric arithmetic only; overload resolution must preserve the whole signature. */
data object ReplaceArithmetic : MutationOperator {
    private val replacements = mapOf("plus" to "minus", "minus" to "plus", "times" to "div", "div" to "times", "rem" to "times")

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun replacement(call: IrCall, builtIns: IrBuiltIns) = run {
        val function = call.symbol.owner
        val name = replacements[function.name.asString()] ?: return@run null
        val owner = function.parent as? IrClass ?: return@run null
        val numericClasses = listOf(builtIns.byteClass, builtIns.shortClass, builtIns.intClass,
            builtIns.longClass, builtIns.floatClass, builtIns.doubleClass)
        if (owner.symbol !in numericClasses || function.parameters.size != 2 || call.arguments.any { it == null }) return@run null
        owner.functions.singleOrNull { candidate ->
            candidate.name.asString() == name && candidate.returnType == function.returnType &&
                candidate.parameters.map { it.type } == function.parameters.map { it.type }
        }?.symbol
    }

    override fun targets(call: IrCall, builtIns: IrBuiltIns) = replacement(call, builtIns) != null

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression =
        irCall(checkNotNull(replacement(call, context.irBuiltIns))).apply {
            arguments[0] = operand(0)
            arguments[1] = operand(1)
        }
}
