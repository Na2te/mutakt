package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.isBoolean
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
 *
 * Both dispatch trees only pick an integer tag. Every branch result is emitted once, after the tags, where the
 * original when had it, so a local class, anonymous object or lambda in a result is never defined twice.
 * Kotlin also examines comparisons of the subject inside a result. Those are the only parts of a result that
 * both trees repeat: a nested when is split into its own conditions and results, and a Boolean expression that
 * instrumentation reshaped (such as a rewritten `&&`) selects a true or false tag.
 */
internal class MixedEnumWhen(
    private val builder: DeclarationIrBuilder,
    private val subject: IrVariable,
    private val choice: IrWhen,
) {
    private val eqeq = builder.context.irBuiltIns.eqeqSymbol
    private fun comparisonsIn(expression: IrExpression) = comparisonsIn(expression, subject, eqeq)

    val resultComparisons = resultComparisons(choice, subject, eqeq)
    private val cases = choice.branches.beforeDefault()
    private val int = builder.context.irBuiltIns.intType

    /**
     * What one branch needs from the two trees. [condition], [nested] and [whole] are copied before any child is
     * instrumented, so they hold the conditions and comparisons as the regular build has them. [condition] is null
     * for an else branch, [nested] is the split of a result that is itself a when with a comparison, and [whole]
     * is a copy of a Boolean result that instrumentation might rewrite into other code.
     */
    private class Slot(val branch: IrBranch, val condition: IrExpression?, val nested: Plan?, val whole: IrExpression?)

    private class Plan(val node: IrWhen, val slots: List<Slot>)

    private val plan = planOf(choice)

    private fun planOf(node: IrWhen): Plan = with(builder) {
        val parent = scope.getLocalDeclarationParent()
        Plan(node, node.branches.map { branch ->
            val condition = if (isElseBranch(branch)) null else branch.condition.deepCopyWithSymbols(parent)
            val result = branch.result
            val holdsComparison = (result is IrWhen || result is IrCall) && comparisonsIn(result).isNotEmpty()
            when {
                result is IrWhen && holdsComparison ->
                    Slot(branch, condition, planOf(result), result.takeIf { isLogical(it) }?.deepCopyWithSymbols(parent))
                result is IrCall && holdsComparison -> Slot(branch, condition, null, result.deepCopyWithSymbols(parent))
                else -> Slot(branch, condition, null, null)
            }
        })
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

    private sealed interface Resolved
    private class Leaf(val tag: Int) : Resolved
    private class Decision(val yes: Int, val no: Int, val gated: IrExpression, val copy: IrExpression) : Resolved
    private class Branching(val plan: Plan, val parts: List<Resolved>, val missing: Int?) : Resolved

    /** Decides, after instrumentation, which tag each result stands for and what each tag evaluates to. */
    private inner class Tags {
        private var next = 0
        val values = sortedMapOf<Int, IrExpression>()

        fun resolve(plan: Plan): Branching = with(builder) {
            val parts = plan.slots.map { slot ->
                val current = slot.branch.result
                val nested = slot.nested
                when {
                    nested != null && current === nested.node && nested.node.branches.size == nested.slots.size -> resolve(nested)
                    slot.whole != null && current.type.isBoolean() -> {
                        val decision = Decision(next++, next++, current, slot.whole)
                        values[decision.yes] = irTrue()
                        values[decision.no] = irFalse()
                        decision
                    }
                    // Not reachable with the current emitters: a `when` that would be rewritten to something else is
                    // not dispatched here (see the skip in MutationTransformer). The result is still emitted once.
                    else -> Leaf(next++).also { values[it.tag] = current }
                }
            }
            val missing = if (plan.node.branches.lastOrNull()?.let(::isElseBranch) == true) null else next++
            if (missing != null) {
                values[missing] = if (plan.node.type.isUnit()) irUnit() else irCall(context.irBuiltIns.noWhenBranchMatchedExceptionSymbol)
            }
            Branching(plan, parts, missing)
        }
    }

    /** The when that picks a tag: with the instrumented conditions if [gated], else with the unchanged copies. */
    private fun tree(source: Branching, gated: Boolean): IrWhen = with(builder) {
        val branches = source.plan.slots.zip(source.parts).map { (slot, part) ->
            val value = when (part) {
                is Leaf -> irInt(part.tag)
                is Decision -> irWhen(int, listOf(
                    irBranch(if (gated) part.gated else part.copy, irInt(part.yes)), irElseBranch(irInt(part.no)),
                ))
                is Branching -> tree(part, gated)
            }
            if (isElseBranch(slot.branch)) irElseBranch(value)
            else irBranch(if (gated) slot.branch.condition else slot.condition!!, value)
        }
        val missing = source.missing?.let { irElseBranch(irInt(it)) }
        irWhen(int, branches + listOfNotNull(missing)).apply {
            origin = if (source.plan.node === choice) IrStatementOrigin.WHEN else source.plan.node.origin
        }
    }

    fun emit(enabled: IrExpression): IrExpression = with(builder) {
        val tags = Tags()
        val resolved = tags.resolve(plan)
        val gated = tree(resolved, gated = true)
        val native = tree(resolved, gated = false)
        irBlock(resultType = choice.type) {
            +subject
            val active = irTemporary(enabled, nameHint = "mutantInModule")
            native.branches.add(0, irBranch(irGet(active), gated))
            val decision = irBlock(origin = IrStatementOrigin.WHEN, resultType = native.type) {
                val key = irTemporary(irGet(subject), irType = subject.type)
                +native.transform(object : IrElementTransformerVoid() {
                    override fun visitGetValue(expression: IrGetValue): IrExpression {
                        if (expression.symbol == subject.symbol) expression.symbol = key.symbol
                        return expression
                    }
                }, null)
            }
            val tag = irTemporary(decision)
            val atMost = context.irBuiltIns.lessOrEqualFunByOperandType.getValue(context.irBuiltIns.intClass)
            val entries = tags.values.entries.toList()
            val bodies = entries.dropLast(1).map { (id, result) ->
                irBranch(irCall(atMost).apply { arguments[0] = irGet(tag); arguments[1] = irInt(id) }, result)
            }
            +irWhen(choice.type, bodies + irElseBranch(entries.last().value))
        }
    }

    companion object {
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

        private fun isLogical(expression: IrWhen) =
            (expression.origin == IrStatementOrigin.ANDAND || expression.origin == IrStatementOrigin.OROR) && expression.type.isBoolean()

        /** Whens nested in branch results of [choice], at any depth, that hold a comparison with [subject]. */
        fun nestedComparisonWhens(choice: IrWhen, subject: IrVariable, eqeq: IrSimpleFunctionSymbol): List<IrWhen> = buildList {
            fun visit(node: IrWhen) {
                for (branch in node.branches) {
                    val result = branch.result
                    if (result is IrWhen && comparisonsIn(result, subject, eqeq).isNotEmpty()) {
                        add(result)
                        visit(result)
                    }
                }
            }
            visit(choice)
        }

        /** Whether [element] defines a class, function or lambda, which a second copy would define again. */
        private fun declaresCode(element: IrElement): Boolean {
            var found = false
            element.acceptVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (element is IrClass || element is IrFunction || element is IrFunctionExpression || element is IrCallableReference<*>) {
                        found = true
                    } else if (!found) {
                        element.acceptChildrenVoid(this)
                    }
                }
            })
            return found
        }

        /**
         * Whether dispatching [choice] through two trees would copy a declaration. The trees repeat every condition,
         * the comparisons in results, and a Boolean result that instrumentation may rewrite. Results are never copied.
         * Such a when keeps its ordinary dispatch, so it can still define each class and lambda once.
         */
        fun copiesDeclaration(choice: IrWhen, subject: IrVariable, eqeq: IrSimpleFunctionSymbol): Boolean {
            fun holdsComparison(result: IrExpression) = comparisonsIn(result, subject, eqeq).isNotEmpty()
            fun whenCopies(node: IrWhen): Boolean = node.branches.any { branch ->
                val result = branch.result
                (!isElseBranch(branch) && declaresCode(branch.condition)) || when {
                    result is IrWhen && holdsComparison(result) -> (isLogical(result) && declaresCode(result)) || whenCopies(result)
                    result is IrCall && holdsComparison(result) -> declaresCode(result)
                    else -> false
                }
            }
            return whenCopies(choice)
        }
    }
}
