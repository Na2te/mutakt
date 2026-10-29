package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

private val IS_MUTANT_ACTIVE = CallableId(FqName("dev.mutakt.runtime"), Name.identifier("isMutantActive"))

/** Only code the user wrote; members the compiler generates (data class, delegation, …) are left alone. */
private val MUTABLE_ORIGINS = setOf(
    IrDeclarationOrigin.DEFINED,
    IrDeclarationOrigin.LOCAL_FUNCTION,
    IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA,
)

/**
 * Rewrites each target `call` into `if (isMutantActive(id)) mutated else call`,
 * giving every mutant a module-wide unique id in visiting order.
 */
class MutationTransformer(
    private val context: IrPluginContext,
    private val operators: List<MutationOperator>,
) : IrElementTransformerVoid() {
    private var nextId = 0
    private lateinit var isMutantActive: IrSimpleFunctionSymbol
    private val functions = ArrayDeque<IrFunction>()

    override fun visitFile(declaration: IrFile): IrFile {
        isMutantActive = context.finderForSource(declaration).findFunctions(IS_MUTANT_ACTIVE).singleOrNull()
            ?: error("mutakt: dev.mutakt:runtime must be on the compile classpath")
        return super.visitFile(declaration)
    }

    override fun visitFunction(declaration: IrFunction): IrStatement {
        if (declaration.origin !in MUTABLE_ORIGINS) return declaration
        functions.addLast(declaration)
        try {
            return super.visitFunction(declaration)
        } finally {
            functions.removeLast()
        }
    }

    override fun visitCall(expression: IrCall): IrExpression {
        expression.transformChildrenVoid()
        val function = functions.lastOrNull() ?: return expression
        if (expression.startOffset == UNDEFINED_OFFSET) return expression

        val builder = DeclarationIrBuilder(context, function.symbol, expression.startOffset, expression.endOffset)
        val copy = { e: IrExpression -> e.deepCopyWithSymbols(function) }
        return operators.fold<MutationOperator, IrExpression>(expression) { current, operator ->
            val mutated = with(operator) { builder.mutate(expression, copy) } ?: return@fold current
            builder.irIfThenElse(
                expression.type,
                builder.irCall(isMutantActive).apply { arguments[0] = builder.irInt(nextId++) },
                mutated,
                current,
            )
        }
    }
}
