package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.IrWhileLoop
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isTrueConst
import org.jetbrains.kotlin.ir.visitors.IrVisitor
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

/** A missing entry permits the full type range. A null path cannot complete normally. */
private typealias PathFacts = Map<IrValueSymbol, List<LongRange>>
private data class Outcomes(val yes: PathFacts?, val no: PathFacts?)

/** Add a sorted interval, coalescing overlap or adjacency without overflowing at Long.MAX_VALUE. */
private fun MutableList<LongRange>.appendRange(range: LongRange) {
    val last = lastOrNull()
    if (last != null && (range.first <= last.last || range.first == last.last + 1)) {
        this[lastIndex] = last.first..maxOf(last.last, range.last)
    } else add(range)
}

// Switches can exclude thousands of scattered keys. Widening loses precision, never a possible input.
private fun List<LongRange>.bounded() = if (size <= 16) this else listOf(first().first..last().last)

private fun joinPaths(a: PathFacts?, b: PathFacts?): PathFacts? {
    if (a == null || a === b) return b
    if (b == null) return a
    if (a.isEmpty() || b.isEmpty()) return emptyMap()
    return buildMap {
        for ((symbol, left) in a) {
            val right = b[symbol] ?: continue
            put(symbol, if (left == right) left else buildList<LongRange> {
                (left + right).sortedBy { it.first }.forEach { appendRange(it) }
            }.bounded())
        }
    }
}

/** Operands or bodies that a single mutation inside them cannot reach in the original program. */
internal fun unreachableExpressions(file: IrFile, builtIns: IrBuiltIns, constant: (IrExpression) -> IrConst?): Set<IrExpression> =
    OriginalReachability(builtIns, constant).apply { file.acceptChildren(this, emptyMap()) }.unreachable

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class OriginalReachability(
    private val builtIns: IrBuiltIns,
    private val constant: (IrExpression) -> IrConst?,
) : IrVisitor<Unit, PathFacts>() {
    val unreachable = mutableSetOf<IrExpression>()
    private val markDead = object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrExpression) unreachable += element
            element.acceptChildrenVoid(this)
        }
    }

    // IEEE numbers use increasing integer ranks, with both zeros at 0 and one extra rank for all NaNs.
    private val nanRanks = mapOf(
        builtIns.floatType to Float.POSITIVE_INFINITY.toRawBits().toLong() + 1,
        builtIns.doubleType to Double.POSITIVE_INFINITY.toRawBits() + 1,
    )
    private val domains = mapOf(
        builtIns.booleanType to 0L..1L,
        builtIns.byteType to Byte.MIN_VALUE.toLong()..Byte.MAX_VALUE.toLong(),
        builtIns.shortType to Short.MIN_VALUE.toLong()..Short.MAX_VALUE.toLong(),
        builtIns.charType to 0L..Char.MAX_VALUE.code.toLong(),
        builtIns.intType to Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong(),
        builtIns.longType to Long.MIN_VALUE..Long.MAX_VALUE,
    ) + nanRanks.mapValues { (_, nan) -> (1L - nan)..nan }

    private sealed interface Operand {
        data class Literal(val value: Long) : Operand
        data class Read(val symbol: IrValueSymbol) : Operand
    }

    private val stableReads = mutableMapOf<IrValueSymbol, Operand>()

    private fun operand(expression: IrExpression): Operand? {
        if (expression.type !in domains) return null
        if (expression is IrGetValue) {
            val owner = expression.symbol.owner
            if (owner.type != expression.type || (owner is IrVariable && owner.isVar) ||
                (owner is IrValueParameter && owner.isAssignable)) return null
            return stableReads.getOrPut(expression.symbol) {
                // A val snapshots its initializer. Only follow aliases of other stable values or constants.
                val init = (owner as? IrVariable)?.initializer
                init?.takeIf { it.type == expression.type }?.let(::operand) ?: Operand.Read(expression.symbol)
            }
        }
        val value = when (val literal = constant(expression)?.value) {
            is Boolean -> if (literal) 1L else 0L
            is Char -> literal.code.toLong()
            is Byte -> literal.toLong()
            is Short -> literal.toLong()
            is Int -> literal.toLong()
            is Long -> literal
            is Float -> when {
                literal.isNaN() -> nanRanks.getValue(builtIns.floatType)
                literal < 0 -> -(literal.toRawBits() and Int.MAX_VALUE).toLong()
                else -> (literal.toRawBits() and Int.MAX_VALUE).toLong()
            }
            is Double -> when {
                literal.isNaN() -> nanRanks.getValue(builtIns.doubleType)
                literal < 0 -> -(literal.toRawBits() and Long.MAX_VALUE)
                else -> literal.toRawBits() and Long.MAX_VALUE
            }
            else -> return null
        }
        return Operand.Literal(value)
    }

    override fun visitElement(element: IrElement, data: PathFacts) = element.acceptChildren(this, data)

    override fun visitFunction(declaration: IrFunction, data: PathFacts) = declaration.acceptChildren(this, emptyMap())

    private fun visitArm(expression: IrExpression, path: PathFacts?) {
        if (path == null) expression.acceptVoid(markDead) else expression.accept(this, path)
    }

    override fun visitWhileLoop(loop: IrWhileLoop, data: PathFacts) {
        val enter = condition(loop.condition, data).yes
        loop.body?.let { visitArm(it, enter) }
    }

    override fun visitWhen(expression: IrWhen, data: PathFacts) {
        branches(expression, data, collectResult = false)
    }

    private fun branches(choice: IrWhen, entry: PathFacts, collectResult: Boolean): Outcomes {
        var fallThrough: PathFacts? = entry
        var yes: PathFacts? = null
        var no: PathFacts? = null
        for (branch in choice.branches) {
            val path = fallThrough
            if (path == null) {
                branch.acceptVoid(markDead)
                continue
            }
            val matches = condition(branch.condition, path)
            fallThrough = matches.no
            if (collectResult && matches.yes != null) {
                val result = condition(branch.result, matches.yes)
                yes = joinPaths(yes, result.yes)
                no = joinPaths(no, result.no)
            } else visitArm(branch.result, matches.yes)
        }
        return Outcomes(joinPaths(yes, fallThrough), joinPaths(no, fallThrough))
    }

    private fun condition(expression: IrExpression, path: PathFacts): Outcomes {
        // In particular, && and || have exactly the evaluation order of their original IR branches.
        if (expression is IrWhen) return branches(expression, path, collectResult = true)
        if (expression is IrCall && expression.symbol == builtIns.booleanNotSymbol) {
            val (yes, no) = condition(expression.arguments[0]!!, path)
            return Outcomes(no, yes)
        }
        expression.accept(this, path)
        if (expression is IrCall) comparison(expression, path)?.let { return it }
        return when (val value = operand(expression)) {
            is Operand.Literal -> if (value.value != 0L) Outcomes(path, null) else Outcomes(null, path)
            is Operand.Read -> split(path, value, 1L) { it == 0 }
            null -> Outcomes(path, path)
        }
    }

    private fun comparison(call: IrCall, path: PathFacts): Outcomes? {
        if (call.arguments.size != 2) return null
        val left = call.arguments[0] ?: return null
        val right = call.arguments[1] ?: return null
        if (left.type != right.type || left.type !in domains) return null
        val nan = nanRanks[left.type]
        val matches: (Int) -> Boolean = when (call.symbol) {
            builtIns.eqeqSymbol -> if (nan == null) ({ order -> order == 0 }) else return null
            in builtIns.ieee754equalsFunByOperandType.values -> { order -> order == 0 }
            in builtIns.lessFunByOperandType.values -> { order -> order < 0 }
            in builtIns.lessOrEqualFunByOperandType.values -> { order -> order <= 0 }
            in builtIns.greaterFunByOperandType.values -> { order -> order > 0 }
            in builtIns.greaterOrEqualFunByOperandType.values -> { order -> order >= 0 }
            else -> return null
        }
        val a = operand(left) ?: return null
        val b = operand(right) ?: return null
        if ((a is Operand.Literal && a.value == nan) || (b is Operand.Literal && b.value == nan)) return Outcomes(null, path)
        if (a is Operand.Read && b is Operand.Literal) return split(path, a, b.value, matches)
        if (a is Operand.Literal && b is Operand.Read) return split(path, b, a.value) { matches(-it) }
        if (nan != null && a is Operand.Read && a == b && matches(0)) return split(path, a, nan) { it < 0 }
        val order = if (a == b) 0 else if (a is Operand.Literal && b is Operand.Literal) a.value.compareTo(b.value) else return null
        return if (matches(order)) Outcomes(path, null) else Outcomes(null, path)
    }

    /** Split only the possible inputs. Even a test with a fixed result is still evaluated and can itself be mutated. */
    private fun split(path: PathFacts, read: Operand.Read, pivot: Long, matches: (Int) -> Boolean): Outcomes {
        val type = read.symbol.owner.type
        val previous = path[read.symbol] ?: listOf(domains.getValue(type))
        val nan = nanRanks[type]
        val yes = mutableListOf<LongRange>()
        val no = mutableListOf<LongRange>()
        fun add(order: Int, range: LongRange) = (if (matches(order)) yes else no).appendRange(range)
        for (range in previous) {
            val last = if (nan == range.last) range.last - 1 else range.last
            if (range.first <= last) {
                if (range.first < pivot) add(-1, range.first..minOf(last, pivot - 1))
                if (pivot in range.first..last) add(0, pivot..pivot)
                if (last > pivot) add(1, maxOf(range.first, pivot + 1)..last)
            }
            if (nan == range.last) no.appendRange(nan..nan)
        }
        fun narrowed(ranges: List<LongRange>): PathFacts? = when {
            ranges.isEmpty() -> null
            ranges == previous -> path
            else -> path + (read.symbol to ranges.bounded())
        }
        return Outcomes(narrowed(yes), narrowed(no))
    }
}
