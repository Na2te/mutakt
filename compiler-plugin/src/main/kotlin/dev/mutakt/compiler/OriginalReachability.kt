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
import org.jetbrains.kotlin.ir.expressions.IrCatch
import org.jetbrains.kotlin.ir.expressions.IrThrow
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.kotlinFqName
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

/**
 * A missing fact permits every value or ordering. A null path cannot complete normally.
 *
 * [cases] keeps what ranges lose when two paths meet: the stable Boolean values can still be exactly one of these
 * assignments together, so after `x || y` the pair (false, false) is excluded. Null says nothing.
 */
private data class PathFacts(
    val ranges: Map<IrValueSymbol, List<LongRange>> = emptyMap(),
    val relations: ValueRelations = ValueRelations.EMPTY,
    val cases: List<Map<IrValueSymbol, Boolean>>? = null,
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

private const val MAX_CASES = 8

/** Only the facts that name values in [keep]. */
private fun PathFacts.restrictedTo(keep: Set<IrValueSymbol>): PathFacts {
    val kept = ranges.filterKeys { it in keep }
    val related = relations.restrictedTo(keep)
    val assignments = cases?.map { cube -> cube.filterKeys { it in keep } }?.let { unionCases(it, emptyList()) }
    return if (kept.isEmpty() && related === ValueRelations.EMPTY && assignments == null) unrestricted else PathFacts(kept, related, assignments)
}
private val exceptionName = org.jetbrains.kotlin.name.FqName("java.lang.Exception")

/** The Boolean a single-value range pins, or null. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun pinned(symbol: IrValueSymbol, ranges: List<LongRange>): Boolean? =
    ranges.singleOrNull()?.takeIf { it.first == it.last && symbol.owner.type.isBoolean() }?.let { it.first == 1L }

/** The assignments of stable Booleans this path allows, one per way it can hold. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun PathFacts.assignments(): List<Map<IrValueSymbol, Boolean>> =
    cases ?: listOf(ranges.mapNotNull { (symbol, list) -> pinned(symbol, list)?.let { symbol to it } }.toMap())

/**
 * Either assignment list may hold. Two that differ in one value merge into one without it, and one that says less
 * covers one that says more. Null when the result says nothing or is too long to keep.
 */
private fun unionCases(left: List<Map<IrValueSymbol, Boolean>>, right: List<Map<IrValueSymbol, Boolean>>): List<Map<IrValueSymbol, Boolean>>? {
    var all = (left + right).distinct()
    var changed = true
    while (changed) {
        changed = false
        all = all.filterNot { more -> all.any { less -> less !== more && less.size < more.size && more.entries.containsAll(less.entries) } }
        for (a in all) for (b in all) {
            if (a === b || a.keys != b.keys) continue
            val differing = a.keys.filter { a[it] != b[it] }
            if (differing.size == 1) {
                all = (all - a - b + (a - differing.single())).distinct()
                changed = true
                break
            }
        }
    }
    return all.takeIf { cases -> cases.isNotEmpty() && cases.none { it.isEmpty() } && cases.size <= MAX_CASES }
}

/** The assignments that remain once [symbol] is known to be [value]. Empty when none does. */
private fun List<Map<IrValueSymbol, Boolean>>.assume(symbol: IrValueSymbol, value: Boolean) =
    filter { it[symbol] != !value }.map { it + (symbol to value) }.distinct()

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
    val cases = when {
        a.cases == null -> b.cases
        b.cases == null -> a.cases
        else -> a.cases.flatMap { x -> b.cases.mapNotNull { y -> if (x.all { (k, v) -> y[k] == null || y[k] == v }) x + y else null } }
            .distinct().also { if (it.isEmpty()) return null }.takeIf { it.size <= MAX_CASES } ?: a.cases
    }
    return PathFacts(ranges, a.relations.meet(b.relations) ?: return null, cases)
}

internal class OriginalCodeFacts(
    val unreachable: Set<IrExpression>,
    val doWhileFallThrough: Set<IrDoWhileLoop>,
    val equivalentBoundaries: Set<IrCall>,
    val zeroReturns: Set<IrReturn>,
)

internal fun analyzeOriginalCode(file: IrFile, builtIns: IrBuiltIns, constant: (IrExpression) -> IrConst?): OriginalCodeFacts {
    val first = OriginalReachability(builtIns, constant).apply { analyze(file) }
    // A second pass can use what the first learned about every assignment to a local that a test needs an assignment for.
    // Without a complete local whose assignments give a fact, or none, it would find nothing new.
    val flags = first.flagResults(file)
    val analysis = if (flags.isEmpty()) first else OriginalReachability(builtIns, constant, flags).apply { analyze(file) }
    return OriginalCodeFacts(
        analysis.unreachable, analysis.doWhileFallThrough,
        analysis.boundaryCanDiffer.filterValues { !it }.keys, analysis.zeroReturns,
    )
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class OriginalReachability(
    private val builtIns: IrBuiltIns,
    private val constant: (IrExpression) -> IrConst?,
    // A key means that every write was accounted for. A null value means no write can complete.
    private val guardedWrites: Map<IrValueSymbol, PathFacts?> = emptyMap(),
) : IrVisitor<Unit, PathFacts>() {
    val unreachable = mutableSetOf<IrExpression>()
    val doWhileFallThrough = mutableSetOf<IrDoWhileLoop>()

    // Locals that start at an integer literal, with the facts at each assignment to them, for the flag proof below.
    private class FlagInfo(val initial: Long, val visible: Set<IrValueSymbol>) {
        var writes: PathFacts? = null
        val seen = HashSet<IrSetValue>()
    }
    private val flags = HashMap<IrValueSymbol, FlagInfo>()
    private val scope = ArrayList<IrValueSymbol>()
    // Locals with a test that their starting value fails: only an assignment can make it pass.
    private val needed = HashSet<IrValueSymbol>()

    fun analyze(file: IrFile) {
        file.acceptChildren(this, unrestricted)
    }

    /** What a second pass can use: for each needed local whose assignments were all seen, their facts or that there are none. */
    fun flagResults(file: IrFile): Map<IrValueSymbol, PathFacts?> {
        if (needed.isEmpty()) return emptyMap()
        val assignments = HashMap<IrValueSymbol, MutableList<IrSetValue>>()
        file.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
            override fun visitSetValue(expression: IrSetValue) {
                if (expression.symbol in needed) assignments.getOrPut(expression.symbol) { mutableListOf() } += expression
                super.visitSetValue(expression)
            }
        })
        return needed.mapNotNull { symbol ->
            val info = flags.getValue(symbol)
            val complete = assignments[symbol].orEmpty().all { it in info.seen || it in unreachable }
            if (complete && info.writes !== unrestricted) symbol to info.writes else null
        }.toMap()
    }
    val boundaryCanDiffer = mutableMapOf<IrCall, Boolean>()
    val zeroReturns = mutableSetOf<IrReturn>()
    private val integerComparisons = listOf(
        builtIns.lessFunByOperandType, builtIns.lessOrEqualFunByOperandType,
        builtIns.greaterFunByOperandType, builtIns.greaterOrEqualFunByOperandType,
    ).flatMap { comparisons ->
        listOfNotNull(comparisons[builtIns.intClass], comparisons[builtIns.longClass],
            comparisons[builtIns.byteClass], comparisons[builtIns.shortClass], comparisons[builtIns.charClass])
    }.toSet()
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
        val cases = unionCases(a.assignments(), b.assignments())
        return if (ranges.isEmpty() && relations === ValueRelations.EMPTY && cases == null) unrestricted else PathFacts(ranges, relations, cases)
    }

    private val integerWidenings = mapOf(
        builtIns.byteClass to setOf("toShort", "toInt", "toLong"),
        builtIns.shortClass to setOf("toInt", "toLong"),
        builtIns.intClass to setOf("toLong"),
    )
    private val integerOwners = setOf(builtIns.byteClass, builtIns.shortClass, builtIns.intClass, builtIns.longClass)
    private val wrappingArithmetic = setOf("plus", "minus", "times")
    private val orderedCompareToOwners = integerWidenings.keys + setOf(builtIns.longClass, builtIns.charClass, builtIns.booleanClass)

    private fun IrFunction.isIntegerMember() = (parent as? IrClass)?.symbol in integerOwners

    private sealed interface Operand {
        data class Literal(val value: Long) : Operand
        data class Read(val symbol: IrValueSymbol) : Operand
    }

    private val stableReads = mutableMapOf<IrValueSymbol, Operand>()
    private class LoopJumps(var breaks: PathFacts? = null, var continues: PathFacts? = null)
    private val jumps = mutableMapOf<IrLoop, LoopJumps>()

    // Kotlin inserts these before comparisons, including equality on Byte and Short flags.
    // Only lossless built-in conversions preserve both equality and ordering.
    private tailrec fun withoutWidening(expression: IrExpression): IrExpression {
        if (expression !is IrCall) return expression
        val input = expression.arguments.singleOrNull() ?: return expression
        val function = expression.symbol.owner
        val conversions = integerWidenings[(function.parent as? IrClass)?.symbol] ?: return expression
        if (function.name.asString() !in conversions) return expression
        return withoutWidening(input)
    }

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
        val source = withoutWidening(expression)
        if (source !== expression) return operand(source)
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

    /** Facts at every point of a try body that can throw, joined. Nested try bodies feed every enclosing one. */
    private class ThrowSink(var facts: PathFacts? = null, val recorded: MutableSet<IrStatement> = HashSet())
    private val throwSinks = ArrayDeque<ThrowSink>()

    // Comparisons and negation of values the types already prove are primitive and non-null.
    private val inertFunctions: Set<IrSymbol> = buildSet {
        add(builtIns.booleanNotSymbol)
        addAll(builtIns.ieee754equalsFunByOperandType.values)
        addAll(builtIns.lessFunByOperandType.values)
        addAll(builtIns.lessOrEqualFunByOperandType.values)
        addAll(builtIns.greaterFunByOperandType.values)
        addAll(builtIns.greaterOrEqualFunByOperandType.values)
    }

    /**
     * Whether evaluating [node] itself, after its operands, can throw. Only a small set cannot: constants, reads of
     * locals, assignments, plain control flow, an explicit discard or type test, built-in comparisons and wrapping integer
     * arithmetic. Other calls, unboxing, field accesses and casts may throw. Even an implicit cast
     * can fail on a forged generic value.
     */
    private fun mayThrow(node: IrStatement): Boolean = when (node) {
        is IrConst, is IrSetValue, is IrReturn, is IrBreakContinue, is IrWhen, is IrLoop, is IrContainerExpression,
        is IrTry -> false
        is IrGetValue -> (node.symbol.owner as? IrVariable)?.isLateinit == true
        is IrTypeOperatorCall -> node.operator !in setOf(
            IrTypeOperator.IMPLICIT_COERCION_TO_UNIT, IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF,
        )
        is IrCall -> when {
            node.symbol in inertFunctions -> false
            node.symbol == builtIns.eqeqSymbol -> node.arguments.any { it?.type !in domains }
            // Overflow wraps. Operands have their own throw sites, including calls and unboxing.
            node.symbol.owner.name.asString() in wrappingArithmetic -> !node.symbol.owner.isIntegerMember()
            else -> true
        }
        else -> true
    }

    /** Every expression in [root] that can throw, for checking that the traversal saw all of them. */
    private fun throwingExpressions(root: IrElement): List<IrExpression> = buildList {
        root.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrExpression && mayThrow(element)) add(element)
                element.acceptChildrenVoid(this)
            }
        })
    }

    private fun recordThrow(node: IrStatement, path: PathFacts?) {
        if (throwSinks.isEmpty() || !mayThrow(node)) return
        for (sink in throwSinks) {
            // An operand that never completes has its own throw sites. The enclosing operation cannot throw again.
            sink.recorded += node
            sink.facts = joinPaths(sink.facts, path)
        }
    }

    /** A handler of [Exception] subclasses runs only after a throw expression or call, never from an asynchronous error. */
    private fun catchesOnlyExceptions(handler: IrCatch): Boolean {
        val seen = mutableSetOf<IrClass>()
        fun isException(type: IrType): Boolean {
            val owner = type.classOrNull?.owner ?: return false
            return seen.add(owner) && (owner.kotlinFqName == exceptionName || owner.superTypes.any(::isException))
        }
        return isException(handler.catchParameter.type)
    }

    /** `x - x` with the same stable operand twice. Narrowing conversions are not operands, so `x - x.toShort()` is not one. */
    private fun isSelfDifference(expression: IrExpression): Boolean {
        if (expression !is IrCall || expression.arguments.size != 2) return false
        if (expression.type != builtIns.intType && expression.type != builtIns.longType) return false
        val function = expression.symbol.owner
        if (function.name.asString() != "minus" || !function.isIntegerMember()) return false
        val left = operand(expression.arguments[0] ?: return false) ?: return false
        return left == operand(expression.arguments[1] ?: return false)
    }

    override fun visitElement(element: IrElement, data: PathFacts) = element.acceptChildren(this, data)

    // A property initializer or a parameter default can enter directly through the visitor.
    // Use the same transfer rules as for expressions reached from a block.
    override fun visitExpression(expression: IrExpression, data: PathFacts) { afterStatement(expression, data) }

    override fun visitFunction(declaration: IrFunction, data: PathFacts) {
        val mark = scope.size
        declaration.parameters.mapTo(scope) { it.symbol }
        declaration.acceptChildren(this, unrestricted)
        while (scope.size > mark) scope.removeAt(scope.lastIndex)
    }

    override fun visitBlockBody(body: IrBlockBody, data: PathFacts) {
        sequence(body.statements, data)
    }

    private fun sequence(statements: List<IrStatement>, entry: PathFacts): PathFacts? {
        val mark = scope.size
        var path: PathFacts? = entry
        for (statement in statements) {
            // A declaration's position does not determine when its methods run.
            if (statement is IrFunction || statement is IrClass) statement.accept(this, unrestricted)
            else if (path == null) statement.acceptVoid(markDead)
            else path = afterStatement(statement, path)
        }
        while (scope.size > mark) scope.removeAt(scope.lastIndex)
        return path
    }

    /** Remember a `var` that starts at an integer literal. Only values bound before it can be named by facts about its writes. */
    private fun registerFlag(variable: IrVariable) {
        if (!variable.isVar || variable.isLateinit) return
        val type = variable.type
        if (type != builtIns.intType && type != builtIns.longType && type != builtIns.shortType && type != builtIns.byteType) return
        val initial = (variable.initializer?.let(::operand) as? Operand.Literal)?.value ?: return
        flags[variable.symbol] = FlagInfo(initial, scope.toHashSet())
    }

    private fun recordWrite(assignment: IrSetValue, path: PathFacts?) {
        val info = flags[assignment.symbol] ?: return
        // A failing right-hand side accounts for the assignment without writing the variable.
        info.seen += assignment
        if (path == null) return
        info.writes = joinPaths(info.writes, path.restrictedTo(info.visible))
    }

    /** Facts reaching the next statement in the same block. Jumps exit this sequence. */
    private fun afterStatement(statement: IrStatement, path: PathFacts): PathFacts? = when (statement) {
        is IrReturn, is IrThrow -> {
            if (statement is IrReturn && isSelfDifference(statement.value)) zeroReturns += statement
            afterOperands(statement, path)
            null
        }
        is IrBreakContinue -> {
            visitBreakContinue(statement, path)
            null
        }
        is IrTry -> afterTry(statement, path)
        is IrLoop -> afterLoop(statement, path)
        is IrVariable -> {
            val next = statement.initializer.let { if (it == null) path else afterStatement(it, path) }
            registerFlag(statement)
            if (!statement.isVar) scope += statement.symbol
            next
        }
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
            recordThrow(statement, path)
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
        val reached = next
        if (reached != null && statement is IrCall && statement.symbol in integerComparisons && boundaryCanDiffer[statement] != true) {
            // Strict and inclusive comparisons differ only on equality. Keep the gate if any visit allows equality,
            // or if a getter, call, mutable read or conversion prevents proving the comparison's operands.
            val left = statement.arguments[0]!!
            val right = statement.arguments[1]!!
            val equal = compareOperands(left, right, OrderMask.EQUAL, reached)
            boundaryCanDiffer[statement] = equal == null || equal.yes != null
        }
        recordThrow(statement, next)
        if (statement is IrSetValue) recordWrite(statement, next)
        return if (statement is IrExpression && statement.type.isNothing()) null else next
    }

    override fun visitBreakContinue(jump: IrBreakContinue, data: PathFacts) {
        val target = jumps[jump.loop] ?: return
        if (jump is IrBreak) target.breaks = joinPaths(target.breaks, data)
        else target.continues = joinPaths(target.continues, data)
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
            // A continue can reach the test even if the body never reaches its end.
            val normal = body(entry)
            if (normal != null) doWhileFallThrough += loop
            val atTest = joinPaths(normal, exits.continues)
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
        val thrown = ThrowSink()
        val expected = throwingExpressions(aTry.tryResult)
        throwSinks.addLast(thrown)
        var normal = afterStatement(aTry.tryResult, entry)
        throwSinks.removeLast()
        // A handler of exceptions starts with the facts of the places that can throw in the try, joined, provided the
        // traversal saw every such place or knows it is dead. Any other handler can also run on an asynchronous error
        // at any point, so it starts with the facts at the try, as does one after a place the traversal skipped.
        val seenAll = expected.all { it in thrown.recorded || it in unreachable }
        for (handler in aTry.catches) {
            val start = if (seenAll && catchesOnlyExceptions(handler)) thrown.facts ?: entry else entry
            normal = joinPaths(normal, afterStatement(handler.result, start))
        }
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
        val nan = nanRanks[left.type]
        val accepted = acceptedOrders(call, nan) ?: return null
        flagComparison(left, right, accepted, path)?.let { return it }
        return compareOperands(left, right, accepted, path)
    }

    private fun compareOperands(left: IrExpression, right: IrExpression, accepted: Int, path: PathFacts): Outcomes? {
        if (left.type != right.type || left.type !in domains) return null
        // Kotlin lowers Char ordering to x.compareTo(y) compared with zero.
        primitiveCompareToZero(left, right)?.let { (a, b) -> return compareValues(a, b, accepted, path) }
        primitiveCompareToZero(right, left)?.let { (a, b) -> return compareValues(a, b, OrderMask.reversed(accepted), path) }
        return compareValues(left, right, accepted, path)
    }

    /** The orders of left to right for which a built-in comparison is true. Null for any other call. */
    private fun acceptedOrders(call: IrCall, nan: Long?): Int? = when (call.symbol) {
        builtIns.eqeqSymbol -> if (nan == null) OrderMask.EQUAL else null
        in builtIns.ieee754equalsFunByOperandType.values -> OrderMask.EQUAL
        in builtIns.lessFunByOperandType.values -> OrderMask.LESS
        in builtIns.lessOrEqualFunByOperandType.values -> OrderMask.LESS or OrderMask.EQUAL
        in builtIns.greaterFunByOperandType.values -> OrderMask.GREATER
        in builtIns.greaterOrEqualFunByOperandType.values -> OrderMask.GREATER or OrderMask.EQUAL
        else -> null
    }

    /**
     * `flag OP literal` for a local that starts at a literal and is only changed by assignments. The outcome the starting
     * value is not on can happen only after some assignment ran, so the facts at every assignment hold there. The facts
     * name only values bound before the local, so a binding of a later loop iteration or a lambda is never confused. The
     * outcome the starting value is on tells nothing.
     */
    private fun flagComparison(left: IrExpression, right: IrExpression, accepted: Int, path: PathFacts): Outcomes? {
        if (left.type != right.type) return null
        val a = withoutWidening(left)
        val b = withoutWidening(right)
        val (read, literal, orders) = when {
            a is IrGetValue && flags.containsKey(a.symbol) -> Triple(a, operand(right), accepted)
            b is IrGetValue && flags.containsKey(b.symbol) -> Triple(b, operand(left), OrderMask.reversed(accepted))
            else -> return null
        }
        if (literal !is Operand.Literal) return null
        // The side the starting value is not on can only be reached after an assignment.
        val satisfied = orders and OrderMask.of(flags.getValue(read.symbol).initial.compareTo(literal.value)) != 0
        needed += read.symbol
        if (read.symbol !in guardedWrites) return null
        val afterWrite = meetPaths(path, guardedWrites[read.symbol])
        return if (satisfied) Outcomes(path, afterWrite) else Outcomes(afterWrite, path)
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
                ?.let { next ->
                    val value = pinned(read.symbol, ranges)
                    val cases = next.cases
                    if (value == null || cases == null) next
                    else cases.assume(read.symbol, value).takeIf { it.isNotEmpty() }?.let { next.copy(cases = it) }
                }
        }
        return Outcomes(narrowed(yes), narrowed(no))
    }
}
