package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irFalse
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irTrue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid

/** One source edit inside an expression the ordinary Kotlin backend evaluates as a whole. */
internal class FoldedSite(val source: IrExpression, val operator: MutationOperator?, val reachable: Boolean) {
    val name = operator?.toString() ?: ReplaceLogical.toString()
    val symbol = (source as? IrCall)?.symbol

    fun variant(original: IrExpression, builder: IrBuilderWithScope): IrExpression =
        original.deepCopyWithSymbols().transform(object : IrElementTransformerVoid() {
            override fun visitExpression(expression: IrExpression): IrExpression {
                expression.transformChildrenVoid()
                if (expression.startOffset != source.startOffset || expression.endOffset != source.endOffset) return expression
                if (operator != null && expression is IrCall && expression.symbol == symbol) {
                    return with(operator) { builder.mutate(expression) { expression.arguments[it]!!.deepCopyWithSymbols() } }
                }
                if (operator == null && expression is IrWhen && expression.origin == (source as IrWhen).origin) {
                    val operands = ReplaceLogical.operands(expression) ?: return expression
                    return with(builder) {
                        if (operands.isOr) irIfThenElse(expression.type, operands.left, operands.right, irFalse(), IrStatementOrigin.ANDAND)
                        else irIfThenElse(expression.type, operands.left, irTrue(), operands.right, IrStatementOrigin.OROR)
                    }
                }
                return expression
            }
        }, null)
}

internal class FoldedExpression(
    val sites: List<FoldedSite>,
    private val nodes: Long,
) {
    // Several operators can share one source point. Only emitted alternatives consume method space.
    val reachablePoints = sites.asSequence().filter { it.reachable }.distinctBy { it.source }.toList()
    // Bound the total number of IR nodes copied before Kotlin folds each alternative.
    val exceedsCopyBudget = nodes * sites.count { it.reachable } > 65_536L

    companion object {
        fun collect(
            root: IrExpression,
            booleanValue: (IrExpression) -> Boolean?,
            sitesAt: (IrExpression, Boolean) -> List<FoldedSite>,
        ): FoldedExpression {
            val sites = mutableListOf<FoldedSite>()
            var nodes = 0L
            root.acceptVoid(object : IrVisitorVoid() {
                var reachable = true

                override fun visitElement(element: IrElement) {
                    nodes++
                    element.acceptChildrenVoid(this)
                    if (element is IrExpression) sites += sitesAt(element, reachable)
                }

                override fun visitWhen(expression: IrWhen) {
                    nodes++
                    val atEntry = reachable
                    var fallThrough = atEntry
                    for (branch in expression.branches) {
                        nodes++
                        reachable = fallThrough
                        branch.condition.acceptVoid(this)
                        val matches = if (fallThrough) booleanValue(branch.condition) else null
                        reachable = fallThrough && matches != false
                        branch.result.acceptVoid(this)
                        fallThrough = fallThrough && matches != true
                    }
                    reachable = atEntry
                    sites += sitesAt(expression, atEntry)
                }
            })
            return FoldedExpression(sites, nodes)
        }
    }
}
