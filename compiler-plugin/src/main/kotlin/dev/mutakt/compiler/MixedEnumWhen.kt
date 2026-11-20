package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * EnumWhenLowering examines top-level conditions after property lowering. A call to a getter can
 * block an eager ordinal read, while a read of its backing field can allow it. Give the backend
 * the original conditions and the instrumented choice in the same subjectful when. This lets
 * Kotlin apply its own decision to both, including at a method's mutation budget boundary.
 */
internal class MixedEnumWhen(
    private val builder: DeclarationIrBuilder,
    private val subject: IrVariable,
    private val choice: IrWhen,
) {
    val resultComparisons = buildList {
        fun collect(expression: IrExpression) {
            when (expression) {
                is IrCall -> if (expression.symbol == builder.context.irBuiltIns.eqeqSymbol) {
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
        choice.branches.forEach { collect(it.result) }
    }
    private val cases = choice.branches.beforeDefault()
    private val int = builder.context.irBuiltIns.intType

    // Normally both paths only select a branch index and every body is emitted once. Kotlin
    // also examines comparisons directly in a branch result. Retain that decision tree when
    // moving it out of the when would change the original ordinal read.
    private val nativeChoice = with(builder) {
        val parent = scope.getLocalDeclarationParent()
        if (resultComparisons.isNotEmpty()) choice.deepCopyWithSymbols(parent)
        else selector(cases.map { it.condition.deepCopyWithSymbols(parent) })
    }

    private fun selector(conditions: List<IrExpression>): IrWhen = with(builder) {
        irWhen(int, conditions.mapIndexed { index, condition -> irBranch(condition, irInt(index)) } +
                irElseBranch(irInt(cases.size))).apply { origin = IrStatementOrigin.WHEN }
    }

    /** A method with no room for a key or guard can keep its original dispatch unchanged. */
    fun hasGate(gate: IrSimpleFunctionSymbol): Boolean {
        var found = false
        val visitor = object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }
            override fun visitCall(expression: IrCall) {
                if (expression.symbol == gate) found = true else super.visitCall(expression)
            }
        }
        if (resultComparisons.isEmpty()) cases.forEach { it.condition.acceptVoid(visitor) }
        else choice.acceptVoid(visitor)
        return found
    }

    fun emit(enabled: IrExpression): IrExpression = with(builder) {
        irBlock(resultType = choice.type) {
            +subject
            val active = irTemporary(enabled, nameHint = "mutantInModule")
            val gated = if (resultComparisons.isEmpty()) selector(cases.map { it.condition }) else choice
            nativeChoice.branches.add(0, irBranch(irGet(active), gated))
            val decision = irBlock(origin = IrStatementOrigin.WHEN, resultType = nativeChoice.type) {
                val key = irTemporary(irGet(subject), irType = subject.type)
                +nativeChoice.transform(object : IrElementTransformerVoid() {
                    override fun visitGetValue(expression: IrGetValue): IrExpression {
                        if (expression.symbol == subject.symbol) expression.symbol = key.symbol
                        return expression
                    }
                }, null)
            }
            if (resultComparisons.isNotEmpty()) {
                +decision
            } else {
                val tag = irTemporary(decision)
                val atMost = context.irBuiltIns.lessOrEqualFunByOperandType.getValue(context.irBuiltIns.intClass)
                val bodies = cases.mapIndexed { i, branch ->
                    val selected = irCall(atMost).apply {
                        arguments[0] = irGet(tag)
                        arguments[1] = irInt(i)
                    }
                    irBranch(selected, branch.result)
                }
                val otherwise = choice.branches.lastOrNull()?.takeIf(::isElseBranch)?.result
                    ?: if (choice.type.isUnit()) irUnit() else irCall(context.irBuiltIns.noWhenBranchMatchedExceptionSymbol)
                +irWhen(choice.type, bodies + irElseBranch(otherwise))
            }
        }
    }
}
