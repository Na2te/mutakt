package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.FqName

/**
 * Preserve Kotlin's decision to read an enum ordinal before evaluating the first key. That decision is made
 * after property lowering: a getter may become a field, and a comparison in a branch result can trigger it.
 * Only the original top-level conditions and literal comparisons participate. The user's dispatch, including
 * any inlined or local declarations, executes at a single site for every mutant.
 */
internal class MixedEnumWhen(
    private val builder: DeclarationIrBuilder,
    private val subject: IrVariable,
    private val choice: IrWhen,
) {
    private val eqeq = builder.context.irBuiltIns.eqeqSymbol
    val resultComparisons = resultComparisons(choice, subject, eqeq)
    private val conditions = nativeConditions(choice, subject, eqeq).map {
        it.deepCopyWithSymbols(builder.scope.getLocalDeclarationParent())
    }.toList()

    fun emit(original: IrBlock, gate: IrSimpleFunctionSymbol): IrExpression = with(builder) {
        var instrumented = false
        choice.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!instrumented) element.acceptChildrenVoid(this)
            }
            override fun visitCall(expression: IrCall) {
                if (expression.symbol == gate) instrumented = true else super.visitCall(expression)
            }
        })
        if (!instrumented) return original
        irBlock(resultType = choice.type) {
            // A local read survives until EnumWhenLowering. The optimizer discards the trailing branches.
            val selected = irTemporary(irTrue(), nameHint = "dispatch")
            +irBlock(origin = IrStatementOrigin.WHEN, resultType = choice.type) {
                +subject
                val checks = mutableListOf(irBranch(irGet(selected), irBlock(resultType = choice.type) { +choice }))
                fun unused() = irCall(context.irBuiltIns.noWhenBranchMatchedExceptionSymbol)
                for (condition in conditions) checks += irBranch(condition, unused())
                for (comparison in resultComparisons) {
                    checks += irBranch(comparison.deepCopyWithSymbols(scope.getLocalDeclarationParent()), unused())
                }
                +irWhen(choice.type, checks + irElseBranch(unused()))
            }
        }
    }

    companion object {
        private val jvmField = FqName("kotlin.jvm.JvmField")

        /**
         * Kotlin's enum lowering ignores a subject comparison against a JVM field. Its receiver may itself expand
         * an inline function. Keep that receiver exclusively in the user's dispatch.
         */
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        private fun nativeConditions(choice: IrWhen, subject: IrVariable, eqeq: IrSimpleFunctionSymbol) =
            choice.branches.asSequence().filterNot { isElseBranch(it) }.map { it.condition }.filterNot { test ->
                if (test !is IrCall || test.symbol != eqeq || (test.arguments[0] as? IrGetValue)?.symbol != subject.symbol)
                    return@filterNot false
                when (val key = test.arguments[1]) {
                    is IrGetField -> key.symbol.owner.hasAnnotation(jvmField)
                    is IrCall -> key.symbol.owner.correspondingPropertySymbol?.owner?.backingField?.hasAnnotation(jvmField) == true
                    else -> false
                }
            }

        /** Comparisons of [subject] with an enum entry or null in [expression], following nested whens. */
        fun comparisonsIn(expression: IrExpression, subject: IrVariable, eqeq: IrSimpleFunctionSymbol): List<IrCall> = buildList {
            fun collect(expression: IrExpression) {
                when (expression) {
                    is IrCall -> if (expression.symbol == eqeq) {
                        val (left, right) = expression.arguments
                        val other = when (subject.symbol) {
                            (left as? IrGetValue)?.symbol -> right
                            (right as? IrGetValue)?.symbol -> left
                            else -> null
                        }
                        if (other is IrGetEnumValue || other?.isNullConst() == true) add(expression)
                    }
                    is IrWhen -> for (branch in expression.branches) {
                        collect(branch.condition)
                        collect(branch.result)
                    }
                    else -> Unit
                }
            }
            collect(expression)
        }

        fun resultComparisons(choice: IrWhen, subject: IrVariable, eqeq: IrSimpleFunctionSymbol) =
            choice.branches.flatMap { comparisonsIn(it.result, subject, eqeq) }

        /** An ordinary function call used as a key prevents enum switch lowering, including after property lowering. */
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun hasSequentialKey(choice: IrWhen, subject: IrVariable, eqeq: IrSimpleFunctionSymbol, constant: (IrExpression) -> Boolean): Boolean =
            choice.branches.any { branch ->
                val comparison = branch.condition as? IrCall ?: return@any false
                if (comparison.symbol != eqeq || (comparison.arguments[0] as? IrGetValue)?.symbol != subject.symbol) return@any false
                val key = comparison.arguments[1] as? IrCall ?: return@any false
                val function = key.symbol.owner
                key.origin == null && !function.isInline && !function.isSuspend && function.correspondingPropertySymbol == null && !constant(key)
            }

        /** An external inline body can contain an anonymous class even if the call has no lambda arguments. */
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun conditionDeclaresCode(choice: IrWhen, subject: IrVariable, eqeq: IrSimpleFunctionSymbol): Boolean {
            var found = false
            val visitor = object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (element is IrClass || element is IrFunction || element is IrCallableReference<*> ||
                        element is IrCall && element.symbol.owner.isInline) found = true
                    else if (!found) element.acceptChildrenVoid(this)
                }
            }
            nativeConditions(choice, subject, eqeq).forEach { it.acceptVoid(visitor) }
            return found
        }
    }
}
