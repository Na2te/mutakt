package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

/** Omit an ordinary Unit invocation after MutationTransformer has captured its operands. */
data object RemoveUnitCall : MutationOperator {
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun targets(call: IrCall, builtIns: IrBuiltIns): Boolean {
        val function = call.symbol.owner
        if (call.type != builtIns.unitType || function.returnType != builtIns.unitType || call.origin != null) return false
        if (function.isInline || function.isSuspend || function.isFakeOverride || function.correspondingPropertySymbol != null) return false
        if (function.typeParameters.isNotEmpty() || (function.parent as? IrClass)?.typeParameters?.isNotEmpty() == true) return false
        if (function.name.isSpecial || call.arguments.any { it == null }) return false
        if (function.isOperator && function.name.asString() == "invoke") return false
        // Kotlin runtime intrinsics/control-flow helpers are deliberately outside this initial scope.
        if (function.fqNameWhenAvailable?.asString()?.startsWith("kotlin.") == true) return false
        return true
    }

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression =
        irGetObject(context.irBuiltIns.unitClass)
}
