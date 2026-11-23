package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrBreak
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrDoWhileLoop
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFieldAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrGetClass
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrInlinedFunctionBlock
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrRichCallableReference
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrSpreadElement
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrThrow
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isNothing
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
    onJoin: ((IrWhen) -> Unit)? = null,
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
        for (branch in test.branches.dropLast(1)) {
            if (!branch.result.isTrueConst() || !collect(branch.condition)) return false
        }
        if (!collect(last.result)) return false
        onJoin?.invoke(test)
        return true
    }
    return if (collect(condition)) calls else null
}

/** A missing fact permits every value or ordering. A null path cannot complete normally. */
private data class PathFacts(
    val ranges: Map<IrValueSymbol, List<LongRange>> = emptyMap(),
    val relations: ValueRelations = ValueRelations.EMPTY,
)
private val unrestricted = PathFacts()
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

private fun intersect(left: List<LongRange>, right: List<LongRange>): List<LongRange> = buildList {
    for (a in left) for (b in right) {
        val first = maxOf(a.first, b.first)
        val last = minOf(a.last, b.last)
        if (first <= last) add(first..last)
    }
}.sortedBy { it.first }

/** Facts that hold on both paths. Null when no value can satisfy both, so the two paths exclude each other. */
private fun meetPaths(a: PathFacts?, b: PathFacts?): PathFacts? {
    if (a == null || b == null) return null
    if (a === b || b === unrestricted) return a
    if (a === unrestricted) return b
    val ranges = HashMap(a.ranges)
    for ((symbol, right) in b.ranges) {
        val both = a.ranges[symbol]?.let { intersect(it, right) } ?: right
        if (both.isEmpty()) return null
        ranges[symbol] = both.bounded()
    }
    return PathFacts(ranges, a.relations.meet(b.relations) ?: return null)
}

/** Operands or bodies that a single mutation inside them cannot reach in the original program. */
internal fun unreachableExpressions(file: IrFile, builtIns: IrBuiltIns, constant: (IrExpression) -> IrConst?): Set<IrExpression> =
    OriginalReachability(builtIns, constant).apply { file.acceptChildren(this, unrestricted) }.unreachable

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

    /** Merge only normal exits. Forget bounds covering the whole type so successive tests do not accumulate them. */
    private fun joinPaths(a: PathFacts?, b: PathFacts?): PathFacts? {
        if (a == null || a === b) return b
        if (b == null) return a
        if (a === unrestricted || b === unrestricted) return unrestricted
        val ranges = if (a.ranges === b.ranges) a.ranges else buildMap {
            for ((symbol, left) in a.ranges) {
                val right = b.ranges[symbol] ?: continue
                val union = if (left == right) left else buildList<LongRange> {
                    (left + right).sortedBy { it.first }.forEach { appendRange(it) }
                }.bounded()
                if (union.singleOrNull() != domains.getValue(symbol.owner.type)) put(symbol, union)
            }
        }
        val relations = a.relations.join(b.relations) { symbol ->
            if (symbol.owner.type in nanRanks) OrderMask.ALL else OrderMask.ORDERED
        }
        return if (ranges.isEmpty() && relations === ValueRelations.EMPTY) unrestricted else PathFacts(ranges, relations)
    }

    private val integerWidenings = mapOf(
        builtIns.byteClass to setOf("toShort", "toInt", "toLong"),
        builtIns.shortClass to setOf("toInt", "toLong"),
        builtIns.intClass to setOf("toLong"),
    )
    private val orderedCompareToOwners = integerWidenings.keys + setOf(builtIns.longClass, builtIns.charClass, builtIns.booleanClass)

    private sealed interface Operand {
        data class Literal(val value: Long) : Operand
        data class Read(val symbol: IrValueSymbol) : Operand
    }

    private val stableReads = mutableMapOf<IrValueSymbol, Operand>()
    private class LoopJumps(var breaks: PathFacts? = null, var continues: PathFacts? = null)
    private val jumps = mutableMapOf<IrLoop, LoopJumps>()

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
        // Kotlin widens Byte and Short before comparing them. A lossless built-in conversion preserves the exact rank.
        if (expression is IrCall && expression.arguments.size == 1) {
            val function = expression.symbol.owner
            val conversions = integerWidenings[(function.parent as? IrClass)?.symbol]
            if (conversions != null && function.name.asString() in conversions) {
                return expression.arguments[0]?.let(::operand)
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

    override fun visitExpression(expression: IrExpression, data: PathFacts) { afterStatement(expression, data) }

    override fun visitFunction(declaration: IrFunction, data: PathFacts) = declaration.acceptChildren(this, unrestricted)

    override fun visitBlockBody(body: IrBlockBody, data: PathFacts) {
        sequence(body.statements, data)
    }

    override fun visitContainerExpression(expression: IrContainerExpression, data: PathFacts) {
        sequence(expression.statements, data)
    }

    private fun sequence(statements: List<IrStatement>, entry: PathFacts): PathFacts? {
        var path: PathFacts? = entry
        for (statement in statements) {
            // A declaration's position does not determine when its methods run.
            if (statement is IrFunction || statement is IrClass) statement.accept(this, unrestricted)
            else if (path == null) statement.acceptVoid(markDead)
            else path = afterStatement(statement, path)
        }
        return path
    }

    /** Facts reaching the next statement in the same block. Jumps exit this sequence. */
    private fun afterStatement(statement: IrStatement, path: PathFacts): PathFacts? = when (statement) {
        is IrReturn, is IrThrow -> {
            afterOperands(statement, path)
            null
        }
        is IrBreakContinue -> {
            visitBreakContinue(statement, path)
            null
        }
        is IrTry -> afterTry(statement, path)
        is IrLoop -> afterLoop(statement, path)
        is IrVariable -> statement.initializer.let { if (it == null) path else afterStatement(it, path) }
        is IrWhen -> {
            var normal: PathFacts? = null
            val fallThrough = visitBranches(statement, path) { body, matched ->
                normal = joinPaths(normal, afterStatement(body, matched))
            }
            // Evaluating a condition can itself jump or throw before either branch begins.
            joinPaths(normal, fallThrough)
        }
        is IrContainerExpression -> {
            val next = sequence(statement.statements, path)
            // A labelled return may resume at the end of the block.
            if (statement is IrReturnableBlock || statement is IrInlinedFunctionBlock) path else next
        }
        is IrMemberAccessExpression<*>, is IrRichCallableReference<*>, is IrTypeOperatorCall, is IrSetValue,
        is IrFieldAccessExpression, is IrGetClass, is IrStringConcatenation, is IrVararg -> afterOperands(statement, path)
        else -> {
            // Declarations and expressions without a known evaluation order do not narrow a later operand.
            statement.acceptChildren(this, path)
            if (statement is IrExpression && statement.type.isNothing()) null else path
        }
    }

    /**
     * Evaluate immediate operands in IR order. Calls, assignments, string templates and varargs stop at the first
     * operand that cannot complete. Only bound values of a callable reference run now; its function runs later.
     */
    private fun afterOperands(statement: IrStatement, path: PathFacts): PathFacts? {
        var next: PathFacts? = path
        statement.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                when (element) {
                    is IrExpression -> {
                        val reached = next
                        if (reached == null) element.acceptVoid(markDead) else next = afterStatement(element, reached)
                    }
                    is IrSpreadElement -> visitElement(element.expression)
                    else -> element.accept(this@OriginalReachability, unrestricted)
                }
            }
        })
        return if (statement is IrExpression && statement.type.isNothing()) null else next
    }

    override fun visitBreakContinue(jump: IrBreakContinue, data: PathFacts) {
        val target = jumps[jump.loop] ?: return
        if (jump is IrBreak) target.breaks = joinPaths(target.breaks, data)
        else target.continues = joinPaths(target.continues, data)
    }

    override fun visitLoop(loop: IrLoop, data: PathFacts) {
        afterLoop(loop, data)
    }

    private fun afterLoop(loop: IrLoop, entry: PathFacts): PathFacts? {
        val exits = LoopJumps()
        jumps[loop] = exits
        fun body(path: PathFacts?): PathFacts? {
            val body = loop.body ?: return path
            if (path != null) return afterStatement(body, path)
            body.acceptVoid(markDead)
            return null
        }
        val onFalse = if (loop is IrDoWhileLoop) {
            val atTest = joinPaths(body(entry), exits.continues)
            if (atTest != null) condition(loop.condition, atTest).no else {
                loop.condition.acceptVoid(markDead)
                null
            }
        } else {
            // The condition can run on any iteration. Only stable reads carry facts across it.
            val test = condition(loop.condition, entry)
            body(test.yes)
            test.no
        }
        jumps.remove(loop)
        return joinPaths(onFalse, exits.breaks)
    }

    override fun visitTry(aTry: IrTry, data: PathFacts) {
        afterTry(aTry, data)
    }

    private fun afterTry(aTry: IrTry, entry: PathFacts): PathFacts? {
        val cleanup = aTry.finallyExpression
        // A break or continue out of the try or its catches runs the finally first. Collect those apart from the jumps
        // already pending at their loops, which the finally does not touch.
        val outer: Map<LoopJumps, Pair<PathFacts?, PathFacts?>> =
            if (cleanup == null) emptyMap() else jumps.values.associateWith { it.breaks to it.continues }
        for (exits in outer.keys) {
            exits.breaks = null
            exits.continues = null
        }
        var normal = afterStatement(aTry.tryResult, entry)
        // Any operation in the try can throw before a guard completes.
        for (handler in aTry.catches) normal = joinPaths(normal, afterStatement(handler.result, entry))
        if (cleanup == null) return normal
        val pending = outer.keys.associateWith { it.breaks to it.continues }
        for ((exits, saved) in outer) {
            exits.breaks = saved.first
            exits.continues = saved.second
        }
        // Analyze the cleanup once, at the entry, so a narrower path never eliminates what another path reaches. Jumps
        // inside it go straight to their loops. A pending jump continues only on facts where the cleanup can complete.
        val afterCleanup = afterStatement(cleanup, entry)
        for ((exits, jump) in pending) {
            exits.breaks = joinPaths(exits.breaks, meetPaths(jump.first, afterCleanup))
            exits.continues = joinPaths(exits.continues, meetPaths(jump.second, afterCleanup))
        }
        return meetPaths(normal, afterCleanup)
    }

    override fun visitWhen(expression: IrWhen, data: PathFacts) {
        visitBranches(expression, data) { body, matched -> body.accept(this, matched) }
    }

    private inline fun visitBranches(choice: IrWhen, entry: PathFacts, onMatch: (IrExpression, PathFacts) -> Unit): PathFacts? {
        var fallThrough: PathFacts? = entry
        for (branch in choice.branches) {
            val path = fallThrough
            if (path == null) {
                branch.acceptVoid(markDead)
                continue
            }
            val matches = condition(branch.condition, path)
            fallThrough = matches.no
            if (matches.yes == null) branch.result.acceptVoid(markDead) else onMatch(branch.result, matches.yes)
        }
        return fallThrough
    }

    private fun condition(expression: IrExpression, path: PathFacts): Outcomes {
        // In particular, && and || have exactly the evaluation order of their original IR branches.
        if (expression is IrWhen) {
            var yes: PathFacts? = null
            var no: PathFacts? = null
            val fallThrough = visitBranches(expression, path) { body, matched ->
                val result = condition(body, matched)
                yes = joinPaths(yes, result.yes)
                no = joinPaths(no, result.no)
            }
            return Outcomes(joinPaths(yes, fallThrough), joinPaths(no, fallThrough))
        }
        if (expression is IrCall && expression.symbol == builtIns.booleanNotSymbol) {
            val (yes, no) = condition(expression.arguments[0]!!, path)
            return Outcomes(no, yes)
        }
        val reached = afterStatement(expression, path) ?: return Outcomes(null, null)
        if (expression is IrCall) comparison(expression, reached)?.let { return it }
        return when (val value = operand(expression)) {
            is Operand.Literal -> if (value.value != 0L) Outcomes(reached, null) else Outcomes(null, reached)
            is Operand.Read -> split(reached, value, 1L, OrderMask.EQUAL)
            null -> Outcomes(reached, reached)
        }
    }

    private fun comparison(call: IrCall, path: PathFacts): Outcomes? {
        if (call.arguments.size != 2) return null
        val left = call.arguments[0] ?: return null
        val right = call.arguments[1] ?: return null
        if (left.type != right.type || left.type !in domains) return null
        val nan = nanRanks[left.type]
        val accepted = when (call.symbol) {
            builtIns.eqeqSymbol -> if (nan == null) OrderMask.EQUAL else return null
            in builtIns.ieee754equalsFunByOperandType.values -> OrderMask.EQUAL
            in builtIns.lessFunByOperandType.values -> OrderMask.LESS
            in builtIns.lessOrEqualFunByOperandType.values -> OrderMask.LESS or OrderMask.EQUAL
            in builtIns.greaterFunByOperandType.values -> OrderMask.GREATER
            in builtIns.greaterOrEqualFunByOperandType.values -> OrderMask.GREATER or OrderMask.EQUAL
            else -> return null
        }
        // In particular, Kotlin lowers char ordering to x.compareTo(y) compared with zero.
        primitiveCompareToZero(left, right)?.let { (a, b) -> return compareValues(a, b, accepted, path) }
        primitiveCompareToZero(right, left)?.let { (a, b) -> return compareValues(a, b, OrderMask.reversed(accepted), path) }
        return compareValues(left, right, accepted, path)
    }

    private fun primitiveCompareToZero(expression: IrExpression, zero: IrExpression): Pair<IrExpression, IrExpression>? {
        if (expression !is IrCall || (zero as? IrConst)?.value != 0 || expression.arguments.size != 2) return null
        val function = expression.symbol.owner
        if (function.name.asString() != "compareTo" || (function.parent as? IrClass)?.symbol !in orderedCompareToOwners) return null
        val receiver = expression.arguments[0] ?: return null
        val argument = expression.arguments[1] ?: return null
        return if (receiver.type == argument.type) receiver to argument else null
    }

    private fun compareValues(left: IrExpression, right: IrExpression, accepted: Int, path: PathFacts): Outcomes? {
        val nan = nanRanks[left.type]
        val a = operand(left) ?: return null
        val b = operand(right) ?: return null
        if ((a is Operand.Literal && a.value == nan) || (b is Operand.Literal && b.value == nan)) return Outcomes(null, path)
        if (a is Operand.Read && b is Operand.Literal) return split(path, a, b.value, accepted)
        if (a is Operand.Literal && b is Operand.Read) return split(path, b, a.value, OrderMask.reversed(accepted))
        if (a is Operand.Read && b is Operand.Read && a != b) return splitPair(path, a.symbol, b.symbol, accepted, nan)
        if (nan != null && a is Operand.Read && accepted and OrderMask.EQUAL != 0) return split(path, a, nan, OrderMask.LESS)
        val order = if (a is Operand.Literal && b is Operand.Literal) OrderMask.of(a.value.compareTo(b.value)) else OrderMask.EQUAL
        return if (accepted and order != 0) Outcomes(path, null) else Outcomes(null, path)
    }

    private fun ranges(path: PathFacts, symbol: IrValueSymbol) =
        path.ranges[symbol] ?: listOf(domains.getValue(symbol.owner.type))

    /** Ranks include both signed zeros at zero and keep NaN outside every ordered interval. */
    private fun rangeOrders(left: List<LongRange>, right: List<LongRange>, nan: Long?): Int {
        var result = if (nan != null && (left.last().last == nan || right.last().last == nan)) OrderMask.UNORDERED else 0
        val top = nan?.minus(1) ?: Long.MAX_VALUE
        val leftEnd = left.lastOrNull { it.first <= top } ?: return result
        val rightEnd = right.lastOrNull { it.first <= top } ?: return result
        if (left.first().first < minOf(rightEnd.last, top)) result = result or OrderMask.LESS
        if (right.first().first < minOf(leftEnd.last, top)) result = result or OrderMask.GREATER
        if (left.any { a -> right.any { b -> maxOf(a.first, b.first) <= minOf(a.last, b.last, top) } })
            result = result or OrderMask.EQUAL
        return result
    }

    private fun boundsAgree(path: PathFacts, symbol: IrValueSymbol, nan: Long?): Boolean {
        if (path.relations === ValueRelations.EMPTY) return true
        val universe = if (nan == null) OrderMask.ORDERED else OrderMask.ALL
        val mine = ranges(path, symbol)
        return path.relations.from(symbol, universe).all { (other, mask) ->
            mask and rangeOrders(mine, ranges(path, other), nan) != 0
        }
    }

    private fun splitPair(path: PathFacts, left: IrValueSymbol, right: IrValueSymbol, accepted: Int, nan: Long?): Outcomes {
        val universe = if (nan == null) OrderMask.ORDERED else OrderMask.ALL
        val relation = path.relations.from(left, universe)[right] ?: universe
        val possible = relation and rangeOrders(ranges(path, left), ranges(path, right), nan)
        fun narrowed(mask: Int): PathFacts? {
            val allowed = possible and mask
            if (allowed == 0) return null
            if (allowed == possible) return path
            val next = path.copy(relations = path.relations.with(left, right, allowed))
            if (path.ranges.isNotEmpty()) {
                // The new edge may connect two already bounded values through intermediate operands.
                val related = next.relations.from(left, universe)
                for (symbol in path.ranges.keys) {
                    if ((symbol == left || symbol in related) && !boundsAgree(next, symbol, nan)) return null
                }
            }
            return next
        }
        return Outcomes(narrowed(accepted), narrowed(universe xor accepted))
    }

    /** Split only the possible inputs. Even a test with a fixed result is still evaluated and can itself be mutated. */
    private fun split(path: PathFacts, read: Operand.Read, pivot: Long, accepted: Int): Outcomes {
        val type = read.symbol.owner.type
        val previous = ranges(path, read.symbol)
        val nan = nanRanks[type]
        val yes = mutableListOf<LongRange>()
        val no = mutableListOf<LongRange>()
        fun add(order: Int, range: LongRange) = (if (accepted and order != 0) yes else no).appendRange(range)
        for (range in previous) {
            val last = if (nan == range.last) range.last - 1 else range.last
            if (range.first <= last) {
                if (range.first < pivot) add(OrderMask.LESS, range.first..minOf(last, pivot - 1))
                if (pivot in range.first..last) add(OrderMask.EQUAL, pivot..pivot)
                if (last > pivot) add(OrderMask.GREATER, maxOf(range.first, pivot + 1)..last)
            }
            if (nan == range.last) no.appendRange(nan..nan)
        }
        fun narrowed(ranges: List<LongRange>): PathFacts? = when {
            ranges.isEmpty() -> null
            ranges == previous -> path
            else -> path.copy(ranges = path.ranges + (read.symbol to ranges.bounded())).takeIf { boundsAgree(it, read.symbol, nan) }
        }
        return Outcomes(narrowed(yes), narrowed(no))
    }
}
