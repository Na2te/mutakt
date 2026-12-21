package dev.mutakt.compiler

import org.jetbrains.kotlin.contracts.description.LogicOperationKind
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.fir.contracts.FirResolvedContractDescription
import org.jetbrains.kotlin.fir.contracts.description.ConeBinaryLogicExpression
import org.jetbrains.kotlin.fir.contracts.description.ConeBooleanExpression
import org.jetbrains.kotlin.fir.contracts.description.ConeBooleanValueParameterReference
import org.jetbrains.kotlin.fir.contracts.description.ConeConditionalEffectDeclaration
import org.jetbrains.kotlin.fir.contracts.description.ConeIsInstancePredicate
import org.jetbrains.kotlin.fir.contracts.description.ConeIsNullPredicate
import org.jetbrains.kotlin.fir.contracts.description.ConeLogicalNot
import org.jetbrains.kotlin.fir.declarations.FirContractDescriptionOwner
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.lazy.AbstractFir2IrLazyDeclaration
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBreak
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrDoWhileLoop
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrSetField
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrSpreadElement
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.IrWhileLoop
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeSystemContextImpl
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isSubtypeOf
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.text
import java.util.BitSet
import java.util.PriorityQueue
import java.util.TreeMap

/** The positions must be sorted. Both endpoints belong to the evaluated region. */
internal fun IntArray.hasPositionIn(region: IntRange): Boolean {
    val found = binarySearch(region.first)
    val first = if (found < 0) found.inv() else found
    return first < size && this[first] <= region.last
}

/** A source edit can introduce a smart cast where the original IR has no cast to inspect.
 * For example, in `if (flag || x is String) f(x)`, changing OR to AND lets FIR resolve
 * `f(x)` with a String argument. Reusing the original overload would test a different edit. */
internal fun indexGainedSmartCasts(
    file: IrFile,
    builtIns: IrBuiltIns,
    pathOf: (IrExpression) -> SmartCasts.StablePath?,
    immutableSource: (IrGetValue) -> IrExpression?,
    changes: MutableSet<IrExpression>,
    findClass: (ClassId) -> IrClassSymbol?,
    originalCode: OriginalCodeFacts,
    blockResults: BlockResults,
) {
    val index = GainedSmartCasts(file, builtIns, pathOf, immutableSource, changes, findClass, originalCode, blockResults)
    file.acceptVoid(index)
    index.analyze()
}

/** A dependency uses lazy FIR-to-IR declarations; a declaration in this compilation has source metadata. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrCall.firContractOwner(): FirContractDescriptionOwner? {
    val callee = symbol.owner
    val fir = (callee.metadata as? FirMetadataSource.Function)?.fir ?: (callee as? AbstractFir2IrLazyDeclaration<*>)?.fir
    return fir as? FirContractDescriptionOwner
}

/** Local IR variables have no FIR metadata to distinguish an inferred type from an
 * explicit widening. Only a colon in the declaration itself fixes the source type.
 * Keep tracking a possible inference if a preceding plugin supplied no usable range. */
internal fun hasInferredLocalType(text: CharSequence?, start: Int, end: Int): Boolean {
    if (text == null || start < 0 || end !in start..text.length) return true
    val lexer = KotlinLexer()
    lexer.start(text, start, end, 0)
    var declaration = false
    while (lexer.tokenType != null) {
        when (lexer.tokenType) {
            KtTokens.VAL_KEYWORD, KtTokens.VAR_KEYWORD -> declaration = true
            KtTokens.COLON -> if (declaration) return false
            KtTokens.EQ -> if (declaration) return true
        }
        lexer.advance()
    }
    return true
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class GainedSmartCasts(
    file: IrFile,
    private val builtIns: IrBuiltIns,
    private val pathOf: (IrExpression) -> SmartCasts.StablePath?,
    private val immutableSource: (IrGetValue) -> IrExpression?,
    private val changes: MutableSet<IrExpression>,
    private val findClass: (ClassId) -> IrClassSymbol?,
    private val originalCode: OriginalCodeFacts,
    private val blockResults: BlockResults,
) : IrVisitorVoid() {
    private data class Fact(val path: SmartCasts.StablePath, val type: IrType)
    // Published bit sets are immutable. Each bit represents a fact with at least one call
    // where the original argument type did not already establish that fact.
    private data class Flow(val yes: BitSet = EMPTY, val no: BitSet = EMPTY) {
        fun at(truth: Boolean) = if (truth) yes else no
        fun reversed() = Flow(no, yes)
    }
    private data class Read(val position: Int, val type: IrType)
    private data class Accesses(val reads: IntArray, val writes: IntArray)
    private class Contract(val source: FirFunction, val effects: List<ConeConditionalEffectDeclaration>)
    private data class Branch(val truth: Boolean?, val region: IntRange)
    private class Jump(val instruction: IrBreakContinue, val position: Int) {
        val guards = mutableListOf<Pair<IrExpression, Branch>>()
    }
    private data class Original(val flow: Flow, val order: Int)
    private companion object { val EMPTY = BitSet() }

    private val types = IrTypeSystemContextImpl(builtIns)
    private val ranges = hashMapOf<IrElement, IntRange>()
    private val argumentPaths = hashMapOf<IrExpression, SmartCasts.StablePath>()
    private val indexedArguments = mutableSetOf<IrExpression>()
    private val sourceText by lazy(LazyThreadSafetyMode.NONE) { (file.metadata as? FirMetadataSource.File)?.fir?.source.text }
    private val reads = hashMapOf<SmartCasts.StablePath, MutableList<Read>>()
    private val factIds = hashMapOf<Fact, Int>()
    private val accesses = mutableListOf<Accesses>()
    private val assignments = hashMapOf<IrSymbol, MutableList<Int>>()
    private val contracts = hashMapOf<IrSimpleFunctionSymbol, Contract>()
    private val branches = linkedMapOf<IrExpression, MutableList<Branch>>()
    private val loopJumps = hashMapOf<IrLoop, MutableList<Jump>>()
    private val pendingJumps = TreeMap<Int, Jump>()
    private val rightOperand = hashMapOf<IrExpression, ReplaceLogical.Operands>()
    private val originals = hashMapOf<IrExpression, Original>()
    private val parents = hashMapOf<IrExpression, MutableSet<IrExpression>>()
    private val sites = mutableSetOf<IrExpression>()
    private val changedFlows = hashMapOf<IrExpression, Flow>()
    private var currentParent: IrExpression? = null
    private var selected: IrExpression? = null
    private var position = 0

    override fun visitElement(element: IrElement) {
        val start = ++position
        val written = when (element) {
            is IrSetValue -> element.symbol
            is IrSetField -> element.symbol.storageSymbol()
            is IrCall -> element.symbol.owner.correspondingPropertySymbol?.takeIf { it.owner.setter?.symbol == element.symbol }
            else -> null
        }
        if (written != null) assignments.getOrPut(written, ::mutableListOf).add(start)
        when (element) {
            is IrFunctionAccessExpression -> if (element !is IrCall || (
                element.origin != IrStatementOrigin.EXCLEXCL && element.symbol != builtIns.booleanNotSymbol &&
                    !element.isEquality()
                )) element.arguments.forEach(::indexArgument)
            is IrGetField -> indexArgument(element.receiver)
            is IrBreakContinue -> {
                val jump = Jump(element, start)
                loopJumps.getOrPut(element.loop, ::mutableListOf).add(jump)
                pendingJumps[start] = jump
            }
        }
        element.acceptChildrenVoid(this)
        ranges[element] = start..position
        when (element) {
            is IrWhen -> inspectWhen(element)
            is IrLoop -> {
                if (element is IrWhileLoop) element.body?.let { inspectBranch(element.condition, true, ranges.getValue(it)) }
                // A labelled jump to an outer loop is still pending when we leave the inner loop.
                for (jump in loopJumps[element].orEmpty()) pendingJumps.remove(jump.position)
            }
            is IrBlockBody -> inspectContinuations(element.statements)
            is IrContainerExpression -> inspectContinuations(element.statements)
        }
    }

    /** The result of a selection contributes to overload resolution. Record each contributing
     * expression at its own position so facts from its enclosing guard apply there. */
    private fun indexArgument(value: IrExpression?) {
        if (value == null || value.type.isNothing() || !indexedArguments.add(value)) return
        inferredInitializer(value)?.let(::indexArgument)
        pathOf(value)?.let {
            argumentPaths[value] = it
            return
        }
        when (value) {
            is IrVararg -> for (element in value.elements) {
                indexArgument(if (element is IrSpreadElement) element.expression else element as IrExpression)
            }
            is IrWhen -> if (ReplaceLogical.operands(value) == null) value.branches.forEach { indexArgument(it.result) }
            is IrContainerExpression -> blockResults.forEach(value, ::indexArgument)
            is IrTry -> {
                indexArgument(value.tryResult)
                value.catches.forEach { indexArgument(it.result) }
            }
            // An explicit cast fixes the argument type written in source. Only an implicit
            // wrapper around a compound result can reveal additional contributing paths.
            is IrTypeOperatorCall -> if (value.operator == IrTypeOperator.IMPLICIT_CAST) indexArgument(value.argument)
        }
    }

    private fun inferredInitializer(value: IrExpression): IrExpression? {
        fun withoutImplicitCasts(expression: IrExpression): IrExpression {
            var result = expression
            while (result is IrTypeOperatorCall && result.operator == IrTypeOperator.IMPLICIT_CAST) result = result.argument
            return result
        }
        var read = withoutImplicitCasts(value)
        while (read is IrGetValue) {
            val variable = read.symbol.owner as? IrVariable ?: return null
            val initializer = variable.initializer ?: return null
            val result = withoutImplicitCasts(initializer)
            val temporary = variable.origin == IrDeclarationOrigin.IR_TEMPORARY_VARIABLE && !variable.isVar
            if (temporary && result is IrGetValue) {
                // In x?.member, the receiver read already has the non-null type. A compiler
                // copy of x adds no independent nullable argument to overload resolution.
                read = result
                continue
            }
            if (result !is IrContainerExpression && result !is IrWhen && result !is IrTry && result !is IrGetValue) return null
            // Source locals (including when subjects) infer their type at the initializer.
            return result.takeIf {
                temporary || variable.origin == IrDeclarationOrigin.DEFINED &&
                    hasInferredLocalType(sourceText, variable.startOffset, initializer.startOffset)
            }
        }
        return null
    }

    private fun inspectWhen(expression: IrWhen) {
        ReplaceLogical.operands(expression)?.let { logical ->
            rightOperand[expression] = logical
            inspectBranch(logical.left, !logical.isOr, ranges.getValue(logical.right))
            return
        }
        if (expression.origin != IrStatementOrigin.IF && expression.origin != IrStatementOrigin.WHEN) return
        for ((index, branch) in expression.branches.withIndex()) {
            if (isElseBranch(branch)) break
            inspectBranch(branch.condition, true, ranges.getValue(branch.result))
            val next = expression.branches.getOrNull(index + 1) ?: continue
            // A later when condition or result is reached only if this condition was false.
            inspectBranch(branch.condition, false, ranges.getValue(next.condition).first..ranges.getValue(expression).last)
        }
    }

    private fun IrStatement.evaluatedExpression() = if (this is IrVariable) initializer else this as? IrExpression

    private fun inspectContinuations(statements: List<IrStatement>) {
        if (statements.size < 2) return
        val end = ranges.getValue(statements.last()).last
        for (i in 0 until statements.lastIndex) {
            val statement = statements[i]
            val after = ranges.getValue(statements[i + 1]).first..end
            val evaluated = statement.evaluatedExpression()
            if (evaluated != null && !evaluated.type.isNothing()) inspectBranch(evaluated, null, after)
        }
    }

    private fun inspectBranch(guard: IrExpression, truth: Boolean?, region: IntRange) {
        val branch = Branch(truth, region)
        branches.getOrPut(guard, ::mutableListOf).add(branch)
        // We visit branches inside out. Keep guards up to the target loop, even when
        // a branch contains only a jump and will be pruned for having no argument reads.
        if (pendingJumps.isEmpty()) return
        for (jump in pendingJumps.subMap(region.first, true, region.last, true).values) {
            jump.guards += guard to branch
        }
    }

    fun analyze() {
        // A call can depend on a val whose initializer was visited before the call. Index all
        // value contributions at their original offsets before discarding unrelated regions.
        val readPositions = IntArray(argumentPaths.size)
        for ((index, entry) in argumentPaths.entries.withIndex()) {
            val (value, path) = entry
            val at = ranges.getValue(value).first
            reads.getOrPut(path, ::mutableListOf).add(Read(at, value.type))
            readPositions[index] = at
        }
        readPositions.sort()
        reads.values.forEach { it.sortBy(Read::position) }
        branches.values.forEach { group -> group.removeAll { !readPositions.hasPositionIn(it.region) } }
        branches.entries.removeAll { it.value.isEmpty() }
        rightOperand.entries.removeAll { !readPositions.hasPositionIn(ranges.getValue(it.value.right)) }
        for (guard in branches.keys) condition(guard)
        if (accesses.isEmpty()) return
        // Keep the original condition graph, then propagate one edit at a time. A shared
        // Boolean alias can affect both inputs, so process children before their parents.
        // Prefixes of a long chain never retain every other prefix's hypothetical results.
        for (site in sites + rightOperand.keys) {
            if (site in changes) continue
            val logical = rightOperand[site]
            if (logical != null) {
                val original = originals.getValue(logical.left).flow
                if (gains(original.at(!logical.isOr), original.at(logical.isOr), ranges.getValue(logical.right))) {
                    changes += site
                    continue
                }
            }
            if (site !in originals) continue
            selected = site
            val pending = PriorityQueue<IrExpression>(compareBy { originals.getValue(it).order })
            val scheduled = mutableSetOf(site)
            pending += site
            while (pending.isNotEmpty()) {
                val node = pending.remove()
                val edited = evaluate(node)
                val original = originals.getValue(node).flow
                if (original == edited) continue
                changedFlows[node] = edited
                if (branches[node].orEmpty().any { gains(original.observed(it), edited.observed(it), it.region) }) {
                    changes += site
                    break
                }
                for (parent in parents[node].orEmpty()) if (scheduled.add(parent)) pending += parent
            }
            changedFlows.clear()
        }
    }

    /** A call such as require(predicate) proves the predicate on *every* normal return.
     * Ignoring a Boolean result is sufficient only for facts common to both outcomes. */
    private fun Flow.observed(branch: Branch): BitSet = branch.truth?.let(::at) ?: (yes intersect no)

    private fun gains(original: BitSet, edited: BitSet, region: IntRange): Boolean {
        var id = edited.nextSetBit(0)
        while (id >= 0) {
            if (!original[id] && accesses[id].reads.hasPositionIn(region)) return true
            id = edited.nextSetBit(id + 1)
        }
        return false
    }

    private fun condition(value: IrExpression): Flow {
        if (selected != null) return changedFlows[value] ?: originals.getValue(value).flow
        currentParent?.let { parents.getOrPut(value, ::mutableSetOf).add(it) }
        originals[value]?.let { return it.flow }
        val enclosing = currentParent
        currentParent = value
        val result = evaluate(value)
        currentParent = enclosing
        originals[value] = Original(result, originals.size)
        return result
    }

    private fun editedHere(value: IrExpression): Boolean {
        if (selected == null) sites += value
        return selected === value
    }

    private fun evaluate(value: IrExpression): Flow =
        when (value) {
            is IrWhen -> ReplaceLogical.operands(value)?.let { logical ->
                val left = condition(logical.left)
                val right = condition(logical.right)
                combine(left, right, logical.isOr != editedHere(value))
            } ?: completingBranches(value)
            is IrReturnableBlock -> {
                var joined: Flow? = null
                blockResults.forEach(value) { joined = joined.commonWith(condition(it)) }
                joined ?: Flow()
            }
            is IrContainerExpression -> completingBlock(value)
            is IrLoop -> loopExit(value)
            is IrTypeOperatorCall -> when (value.operator) {
                IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF -> {
                    val test = instanceCheck(value.argument, value.typeOperand)
                    withEvaluation(value.argument, if (value.operator == IrTypeOperator.INSTANCEOF) test else test.reversed())
                }
                IrTypeOperator.CAST -> withEvaluation(value.argument, Flow().adding(fact(value.argument, value.typeOperand)))
                IrTypeOperator.IMPLICIT_CAST, IrTypeOperator.IMPLICIT_NOTNULL ->
                    if (value.type.isBoolean()) observedResult(value.argument) else condition(value.argument)
                IrTypeOperator.IMPLICIT_COERCION_TO_UNIT -> Flow().adding(guaranteed(value.argument))
                else -> Flow()
            }
            is IrGetValue -> if (value.type.makeNotNull().isBoolean()) {
                immutableSource(value)?.let { source -> condition(source).atRead(source, value) } ?: Flow()
            } else Flow()
            is IrCall -> call(value)
            else -> Flow()
        }

    private fun factsAt(jump: Jump): BitSet {
        var facts = EMPTY
        for ((guard, arm) in jump.guards) {
            val proven = condition(guard).observed(arm)
            facts += afterWrites(proven, arm.region.first..jump.position)
        }
        return facts
    }

    /** Only facts shared by all exits can change overload resolution after the loop.
     * A break bypasses the false test. In a do-while, a continue still reaches the
     * test, possibly bypassing checks at the end of the body. */
    private fun loopExit(loop: IrLoop): Flow {
        val jumps = loopJumps[loop].orEmpty()
        var common: BitSet? = null
        fun include(facts: BitSet) { common = common?.intersect(facts) ?: facts }
        if ((loop.condition as? IrConst)?.value != true) {
            if (loop is IrDoWhileLoop) {
                if (loop in originalCode.doWhileFallThrough) include(loop.body?.let(::guaranteed) ?: EMPTY)
                for (jump in jumps) if (jump.instruction !is IrBreak) include(factsAt(jump))
                common = common?.let { afterWrites(it, loop.condition) }
            } else include(EMPTY)
            // K2 does not carry the test's refinement past a loop with a break.
            if (jumps.none { it.instruction is IrBreak }) common = common?.plus(condition(loop.condition).no)
        }
        for (jump in jumps) if (jump.instruction is IrBreak) include(factsAt(jump))
        return Flow().adding(common ?: EMPTY)
    }

    /** Every earlier statement returned normally before the last expression produced its value.
     * In particular, a subjectful when is a block containing the subject val and the choice. */
    private fun completingBlock(block: IrContainerExpression): Flow {
        if (block.origin == IrStatementOrigin.ELVIS) {
            val left = block.leadingInitializer()
            val fallback = block.nullCheckBranches().firstOrNull()?.result
            if (left != null && fallback != null) {
                // Returning or throwing on null leaves only the non-null path. A Boolean
                // constant rules out the null path only for the opposite result. FIR does
                // not forward returns(true/false) from the left operand through Elvis.
                if (fallback.type.isNothing()) return withEvaluation(left, Flow().adding(nullCheck(left).no))
                val constant = (fallback as? IrConst)?.value
                if (constant is Boolean) {
                    val nonNull = nullCheck(left).no
                    return withEvaluation(left, if (constant) Flow(no = nonNull) else Flow(yes = nonNull))
                }
            }
        }
        var previous = EMPTY
        for (statement in block.statements) {
            previous = afterWrites(previous, statement)
            val expression = statement.evaluatedExpression() ?: continue
            if (expression === block.statements.last()) return condition(expression).adding(previous)
            previous += guaranteed(expression)
        }
        return Flow().adding(previous)
    }

    /** A check on the old value is no proof about the value after an assignment. */
    private fun afterWrites(facts: BitSet, statement: IrElement) = afterWrites(facts, ranges.getValue(statement))

    private fun Flow.atRead(source: IrExpression, read: IrExpression): Flow {
        if (source === read) return this
        val between = ranges.getValue(source).last..ranges.getValue(read).first
        return Flow(afterWrites(yes, between), afterWrites(no, between))
    }

    private fun afterWrites(facts: BitSet, range: IntRange): BitSet {
        if (facts.isEmpty || assignments.isEmpty()) return facts
        var remaining = facts
        var id = facts.nextSetBit(0)
        while (id >= 0) {
            if (accesses[id].writes.hasPositionIn(range)) {
                if (remaining === facts) remaining = facts.clone() as BitSet
                remaining.clear(id)
            }
            id = facts.nextSetBit(id + 1)
        }
        return remaining
    }

    private fun Flow?.commonWith(result: Flow): Flow = this?.let {
        Flow(it.yes intersect result.yes, it.no intersect result.no)
    } ?: result

    /** A return, throw or loop jump cannot reach the statement following this choice.
     * A normally returning arm may itself have required an inner guard to pass. */
    private fun completingBranches(value: IrWhen): Flow {
        if (value.origin != IrStatementOrigin.IF && value.origin != IrStatementOrigin.WHEN) return Flow()
        var precedingConditionsFalse = EMPTY
        var joined: Flow? = null
        for (branch in value.branches) {
            precedingConditionsFalse = afterWrites(precedingConditionsFalse, branch.condition)
            val test = condition(branch.condition)
            if (!branch.result.type.isNothing()) {
                joined = joined.commonWith(condition(branch.result).adding(afterWrites(precedingConditionsFalse + test.yes, branch.result)))
            }
            if (isElseBranch(branch)) return joined ?: Flow()
            precedingConditionsFalse += test.no
        }
        return joined.commonWith(Flow().adding(precedingConditionsFalse))
    }

    private fun IrCall.isEquality() = symbol == builtIns.eqeqeqSymbol || NegateEquality.targets(this, builtIns)

    /** A Boolean match or !! proves the selector of a safe call ran. Merely evaluating
     * the safe call (e.g. before ?: true) does not, even for a returns() contract. */
    private fun observedResult(value: IrExpression): Flow {
        var source = value
        while (source is IrGetValue && source.type.makeNotNull().isBoolean()) {
            source = immutableSource(source) ?: break
        }
        if (source is IrContainerExpression && source.origin == IrStatementOrigin.SAFE_CALL) {
            val selector = source.nonNullBranch() ?: return Flow()
            return condition(selector).atRead(source, value)
        }
        return condition(value)
    }

    private fun call(value: IrCall): Flow {
        val first = value.arguments.firstOrNull()
        if (first != null) {
            if (value.origin == IrStatementOrigin.EXCLEXCL) return observedResult(first).adding(nullCheck(first).no)
            if (value.symbol == builtIns.booleanNotSymbol) {
                val operand = observedResult(first)
                return if (RemoveBooleanNegation.targets(value, builtIns) && editedHere(value)) operand else operand.reversed()
            }
            val second = value.arguments.getOrNull(1)
            if (second != null && value.isEquality()) {
                val left = (first as? IrConst)?.value as? Boolean
                val right = (second as? IrConst)?.value as? Boolean
                val literal = left ?: right
                val nullable = when { first.isNullConst() -> second; second.isNullConst() -> first; else -> null }
                val equality = when {
                    literal != null -> {
                        val predicate = if (left != null) second else first
                        val operand = observedResult(predicate)
                        val matches = if (literal) operand else operand.reversed()
                        if (predicate.type.isNullable()) {
                            // Matching true or false proves the result wasn't null. A mismatch
                            // can be the opposite Boolean or null, so neither one is guaranteed.
                            val notNull = nullCheck(predicate).no
                            Flow(yes = matches.yes + notNull)
                        } else matches
                    }
                    nullable != null -> withEvaluation(nullable, nullCheck(nullable))
                    first.type.isNullable() != second.type.isNullable() -> {
                        val tested = if (first.type.isNullable()) first else second
                        // Equality to a statically non-null operand excludes null. Inequality
                        // leaves both possibilities open, even for a literal on the left.
                        Flow(yes = nullCheck(tested).no).adding(guaranteed(first) + guaranteed(second))
                    }
                    else -> null
                }
                if (equality != null) return if (value.symbol != builtIns.eqeqeqSymbol && editedHere(value)) equality.reversed() else equality
            }
        }
        // A successfully evaluated !! or explicit cast can refine an argument even when the
        // enclosing predicate is an ordinary function, e.g. flag || x!!.isNotEmpty().
        var guaranteed = EMPTY
        for (argument in value.arguments) if (argument != null) guaranteed += guaranteed(argument)
        return contractFlow(value).adding(guaranteed)
    }

    private fun instanceCheck(argument: IrExpression, type: IrType): Flow {
        val nonNull = nullCheck(argument).no
        return if (type.isNullable()) Flow(fact(argument, type), nonNull)
        else Flow(yes = fact(argument, type) + nonNull)
    }

    private fun nullCheck(argument: IrExpression): Flow {
        var knownNull = if (argument.type.isNullable()) fact(argument, builtIns.nothingNType) else EMPTY
        var facts = EMPTY
        var value = argument
        var sameNull = true
        while (true) {
            facts += fact(value, value.type.makeNotNull())
            val next = when (value) {
                is IrCall -> {
                    val effect = contractFlow(value, testNull = true)
                    if (sameNull) knownNull += effect.yes
                    facts += effect.no
                    null
                }
                is IrGetValue -> immutableSource(value)
                is IrContainerExpression -> if (value.origin == IrStatementOrigin.SAFE_CALL) {
                    // A non-null result requires a receiver. A null result can come from
                    // the selector itself, so it cannot prove returns(null) on the receiver.
                    val selector = value.nonNullBranch()
                    if (selector is IrCall) facts += contractFlow(selector, testNull = true).no
                    sameNull = false
                    value.leadingInitializer()
                } else null
                is IrTypeOperatorCall -> when (value.operator) {
                    IrTypeOperator.CAST, IrTypeOperator.SAFE_CAST -> {
                        if (value.operator == IrTypeOperator.SAFE_CAST) sameNull = false
                        facts += fact(value.argument, value.typeOperand.makeNotNull())
                        value.argument
                    }
                    IrTypeOperator.IMPLICIT_CAST -> value.argument
                    else -> null
                }
                else -> null
            } ?: break
            value = next
        }
        return Flow(knownNull, facts).atRead(value, argument)
    }

    private fun contractFlow(call: IrCall, testNull: Boolean = false): Flow {
        val contract = contracts.getOrPut(call.symbol) {
            val source = call.firContractOwner()
            if (source !is FirFunction) return Flow()
            val description = source.contractDescription as? FirResolvedContractDescription
            val effects = description?.effects.orEmpty().mapNotNull { it.effect as? ConeConditionalEffectDeclaration }
            Contract(source, effects)
        }
        var flow = Flow()
        for (effect in contract.effects) {
            val outcome = contractOutcome(effect.effect, testNull, call.type.isNullable()) ?: continue
            val facts = contractCondition(call, contract.source, effect.condition).yes
            flow = Flow(
                if (outcome.onTrue) flow.yes + facts else flow.yes,
                if (outcome.onFalse) flow.no + facts else flow.no,
            )
        }
        return flow
    }

    private fun contractCondition(call: IrCall, source: FirFunction, predicate: ConeBooleanExpression): Flow = when (predicate) {
        is ConeLogicalNot -> contractCondition(call, source, predicate.arg).reversed()
        is ConeBinaryLogicExpression -> combine(
            contractCondition(call, source, predicate.left), contractCondition(call, source, predicate.right),
            predicate.kind == LogicOperationKind.OR,
        )
        is ConeBooleanValueParameterReference -> call.contractArgument(source, predicate.parameterIndex)?.let(::condition) ?: Flow()
        is ConeIsNullPredicate -> call.contractArgument(source, predicate.arg.parameterIndex)?.let {
            val test = nullCheck(it)
            if (predicate.isNegated) test.reversed() else test
        } ?: Flow()
        is ConeIsInstancePredicate -> {
            val argument = call.contractArgument(source, predicate.arg.parameterIndex)
            val type = resolveContractType(predicate.type, findClass) { name ->
                // Contract names refer to FIR. An earlier IR plugin may rename a type
                // parameter without changing the position of its actual type argument.
                val index = source.typeParameters.indexOfFirst { it.symbol.name == name }
                call.typeArguments.getOrNull(index)
            }
            if (argument == null) Flow() else {
                // A dependency can mention a class absent from the consumer's compile classpath.
                // Even without that class, x is T and x !is T? still prove x is non-null.
                val test = when {
                    type != null -> instanceCheck(argument, type)
                    predicate.type.isMarkedNullable -> Flow(no = nullCheck(argument).no)
                    else -> Flow(yes = nullCheck(argument).no)
                }
                if (predicate.isNegated) test.reversed() else test
            }
        }
        else -> Flow()
    }

    private fun IrCall.contractArgument(source: FirFunction, index: Int): IrExpression? {
        // FIR numbers the extension receiver -1, then value parameters, then context parameters.
        // IR places context arguments before the extension receiver and values. An earlier plugin
        // can lower either kind to regular parameters without changing that order.
        val values = source.valueParameters.size
        val slot = if (index >= values) {
            index - values
        } else {
            source.contextParameters.size + index + (if (source.receiverParameter != null) 1 else 0)
        }
        val dispatch = symbol.owner.parameters.count { it.kind == IrParameterKind.DispatchReceiver }
        return arguments.getOrNull(dispatch + slot)
    }

    private fun fact(value: IrExpression, type: IrType): BitSet {
        val path = pathOf(value) ?: return EMPTY
        val uses = reads[path] ?: return EMPTY
        val id = factIds.getOrPut(Fact(path, type)) {
            // FIR can intersect unrelated interfaces. Only an argument whose original type
            // already implies this fact is protected against that change in resolution.
            val positions = uses.filterNot { it.type.isSubtypeOf(type, types) }.map { it.position }.toIntArray()
            if (positions.isEmpty()) -1 else {
                val writes = mutableListOf<Int>()
                path.forEachStorage { assignments[it]?.let(writes::addAll) }
                accesses.size.also { accesses += Accesses(positions, writes.sorted().toIntArray()) }
            }
        }
        return if (id < 0) EMPTY else BitSet().apply { set(id) }
    }

    private fun guaranteed(value: IrExpression): BitSet = condition(value).let { it.yes intersect it.no }
    private fun withEvaluation(value: IrExpression, flow: Flow) = flow.adding(guaranteed(value))
    private fun Flow.adding(both: BitSet) = Flow(yes + both, no + both)
    private operator fun BitSet.plus(other: BitSet): BitSet = when {
        isEmpty -> other
        other.isEmpty || this === other -> this
        else -> (clone() as BitSet).also { it.or(other) }
    }
    private infix fun BitSet.intersect(other: BitSet): BitSet = when {
        isEmpty || other.isEmpty -> EMPTY
        this === other -> this
        else -> (clone() as BitSet).also { it.and(other) }
    }

    /** At a short-circuit join only facts present on both ways to obtain that result survive. */
    private fun combine(left: Flow, right: Flow, or: Boolean): Flow = if (or) {
        Flow(left.yes intersect (left.no + right.yes), left.no + right.no)
    } else {
        Flow(left.yes + right.yes, left.no intersect (left.yes + right.no))
    }
}
