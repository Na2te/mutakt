package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isTrueConst
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/** Only a trailing true branch is the default. An earlier `else if DEBUG` may also be IrConst(true). */
internal fun List<IrBranch>.beforeDefault(): List<IrBranch> =
    if (lastOrNull()?.let(::isElseBranch) == true) subList(0, lastIndex) else this

/** Equality tests for a subject key or a comma-separated group, in Kotlin evaluation order. */
internal fun caseComparisons(
    condition: IrExpression,
    subject: IrValueDeclaration,
    onJoin: ((IrWhen, IntRange, Int) -> Unit)? = null,
): List<IrCall>? {
    val calls = mutableListOf<IrCall>()
    fun collect(test: IrExpression): Boolean {
        if (test is IrCall && test.origin == IrStatementOrigin.EQEQ &&
            (test.arguments[0] as? IrGetValue)?.symbol == subject.symbol) {
            calls += test
            return true
        }
        if (test !is IrWhen || test.origin != IrStatementOrigin.OROR) return false
        val last = test.branches.lastOrNull() ?: return false
        if (!isElseBranch(last)) return false
        val first = calls.size
        for (branch in test.branches.dropLast(1)) {
            if (!branch.result.isTrueConst() || !collect(branch.condition)) return false
        }
        val rightStart = calls.size
        if (!collect(last.result)) return false
        onJoin?.invoke(test, first until calls.size, rightStart)
        return true
    }
    return if (collect(condition)) calls else null
}

/** Operands or bodies that a single mutation *inside them* cannot reach in the original program. */
internal fun unreachableExpressions(file: IrFile, constant: (IrExpression) -> IrConst?): Set<IrExpression> {
    val unreachable = mutableSetOf<IrExpression>()
    val knownKeys = mutableMapOf<IrExpression, Boolean>()
    val markDead = object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrExpression) unreachable += element
            element.acceptChildrenVoid(this)
        }
    }

    fun booleanValue(expression: IrExpression): Boolean? {
        knownKeys[expression]?.let { return it }
        if (expression is IrWhen && (expression.origin == IrStatementOrigin.ANDAND || expression.origin == IrStatementOrigin.OROR)) {
            for (branch in expression.branches) {
                val matches = booleanValue(branch.condition) ?: return null
                if (matches) return booleanValue(branch.result)
            }
            return null
        }
        return constant(expression)?.value as? Boolean
    }

    fun bindIntKeys(block: IrBlock) {
        if (block.origin != IrStatementOrigin.WHEN || block.statements.size != 2) return
        val subject = block.statements[0] as? IrVariable ?: return
        if (subject.isVar || !subject.type.isInt()) return
        val value = subject.initializer?.let(constant)?.value as? Int ?: return
        val choice = block.statements[1] as? IrWhen ?: return
        val comparisons = choice.branches.beforeDefault().flatMap {
            caseComparisons(it.condition, subject) ?: return
        }
        val keys = comparisons.map { it.arguments[1]?.let(constant)?.value as? Int ?: return }
        if (keys.distinct().size == keys.size) {
            comparisons.forEachIndexed { index, comparison -> knownKeys[comparison] = keys[index] == value }
        }
    }

    file.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitBlock(expression: IrBlock) {
            bindIntKeys(expression)
            super.visitBlock(expression)
        }

        override fun visitWhen(expression: IrWhen) {
            var fallThrough = true
            for (branch in expression.branches) {
                if (!fallThrough) {
                    branch.acceptVoid(markDead)
                    continue
                }
                branch.condition.acceptVoid(this)
                val matches = booleanValue(branch.condition)
                branch.result.acceptVoid(if (matches == false) markDead else this)
                fallThrough = matches != true
            }
        }
    })
    return unreachable
}
