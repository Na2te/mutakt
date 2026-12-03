package dev.mutakt.compiler

import org.jetbrains.kotlin.contracts.description.LogicOperationKind
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.fir.contracts.FirResolvedContractDescription
import org.jetbrains.kotlin.fir.contracts.description.ConeBinaryLogicExpression
import org.jetbrains.kotlin.fir.contracts.description.ConeBooleanExpression
import org.jetbrains.kotlin.fir.contracts.description.ConeBooleanValueParameterReference
import org.jetbrains.kotlin.fir.contracts.description.ConeConditionalEffectDeclaration
import org.jetbrains.kotlin.fir.contracts.description.ConeContractConstantValues
import org.jetbrains.kotlin.fir.contracts.description.ConeIsInstancePredicate
import org.jetbrains.kotlin.fir.contracts.description.ConeIsNullPredicate
import org.jetbrains.kotlin.fir.contracts.description.ConeLogicalNot
import org.jetbrains.kotlin.fir.contracts.description.ConeReturnsEffectDeclaration
import org.jetbrains.kotlin.fir.declarations.FirContractDescriptionOwner
import org.jetbrains.kotlin.fir.lazy.AbstractFir2IrLazyDeclaration
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrDoWhileLoop
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrSpreadElement
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.IrWhileLoop
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeSystemContextImpl
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isSubtypeOf
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.ClassId

/** A source edit can introduce a smart cast where the original IR has no cast to inspect.
 * For example, in `if (flag || x is String) f(x)`, changing OR to AND lets FIR resolve
 * `f(x)` with a String argument. Reusing the original overload would test a different edit. */
internal fun indexGainedSmartCasts(
    file: IrFile,
    builtIns: IrBuiltIns,
    pathOf: (IrExpression) -> SmartCasts.StablePath?,
    changes: MutableSet<IrExpression>,
    findClass: (ClassId) -> IrClassSymbol?,
) {
    file.acceptVoid(GainedSmartCasts(builtIns, pathOf, changes, findClass))
}

/** A dependency uses lazy FIR-to-IR declarations; a declaration in this compilation has source metadata. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrCall.firContractOwner(): FirContractDescriptionOwner? {
    val callee = symbol.owner
    val fir = (callee.metadata as? FirMetadataSource.Function)?.fir ?: (callee as? AbstractFir2IrLazyDeclaration<*>)?.fir
    return fir as? FirContractDescriptionOwner
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class GainedSmartCasts(
    private val builtIns: IrBuiltIns,
    private val pathOf: (IrExpression) -> SmartCasts.StablePath?,
    private val changes: MutableSet<IrExpression>,
    private val findClass: (ClassId) -> IrClassSymbol?,
) : IrVisitorVoid() {
    private data class Fact(val path: SmartCasts.StablePath, val type: IrType)
    private data class Flow(val yes: Set<Fact> = emptySet(), val no: Set<Fact> = emptySet()) {
        fun at(truth: Boolean) = if (truth) yes else no
        fun reversed() = Flow(no, yes)
    }
    private data class Choices(val original: Flow = Flow(), val edits: Map<IrExpression, Flow> = emptyMap())
    private data class Read(val position: Int, val type: IrType)

    private val types = IrTypeSystemContextImpl(builtIns)
    private val choices = hashMapOf<IrExpression, Choices>()
    private val ranges = hashMapOf<IrElement, IntRange>()
    private val reads = hashMapOf<SmartCasts.StablePath, MutableList<Read>>()
    private val contracts = hashMapOf<IrSimpleFunctionSymbol, List<ConeConditionalEffectDeclaration>>()
    private var position = 0

    override fun visitElement(element: IrElement) {
        val start = ++position
        when (element) {
            is IrFunctionAccessExpression -> if (element !is IrCall || (
                element.origin != IrStatementOrigin.EXCLEXCL && element.symbol != builtIns.booleanNotSymbol &&
                    element.symbol != builtIns.eqeqSymbol && element.symbol != builtIns.eqeqeqSymbol
                )) element.arguments.forEach { indexArgument(it, start) }
            is IrGetField -> indexArgument(element.receiver, start)
        }
        element.acceptChildrenVoid(this)
        ranges[element] = start..position
        when (element) {
            is IrWhen -> inspectWhen(element)
            is IrWhileLoop -> element.body?.let { inspectBranch(element.condition, true, ranges.getValue(it)) }
            is IrBlockBody -> inspectContinuations(element.statements)
            is IrContainerExpression -> inspectContinuations(element.statements)
        }
    }

    private fun indexArgument(value: IrExpression?, at: Int) {
        if (value == null) return
        if (value is IrVararg) {
            for (element in value.elements) {
                indexArgument(if (element is IrSpreadElement) element.expression else element as? IrExpression, at)
            }
        } else {
            pathOf(value)?.let { reads.getOrPut(it, ::mutableListOf).add(Read(at, value.type)) }
        }
    }

    private fun inspectWhen(expression: IrWhen) {
        ReplaceLogical.operands(expression)?.let { logical ->
            val left = condition(logical.left)
            val rhs = ranges.getValue(logical.right)
            val evaluateRight = !logical.isOr
            inspectGain(expression, left.original.at(evaluateRight), left.original.at(!evaluateRight), rhs)
            inspectBranch(logical.left, evaluateRight, rhs)
            // Memoize bottom-up, including when a long chain is only used as a return value.
            condition(expression)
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

    private fun inspectContinuations(statements: List<IrStatement>) {
        if (statements.size < 2) return
        val end = ranges.getValue(statements.last()).last
        for (i in 0 until statements.lastIndex) {
            val statement = statements[i]
            val after = ranges.getValue(statements[i + 1]).first..end
            when (statement) {
                is IrWhen -> {
                    if (statement.origin != IrStatementOrigin.IF || statement.branches.size !in 1..2) continue
                    val first = statement.branches.first()
                    val other = statement.branches.getOrNull(1)
                    if (other != null && !isElseBranch(other)) continue
                    val trueExits = first.result.type.isNothing()
                    val falseExits = other?.result?.type?.isNothing() == true
                    if (trueExits != falseExits) inspectBranch(first.condition, falseExits, after)
                }
                is IrWhileLoop -> inspectBranch(statement.condition, false, after)
                is IrDoWhileLoop -> inspectBranch(statement.condition, false, after)
            }
        }
    }

    private fun inspectBranch(guard: IrExpression, truth: Boolean, region: IntRange) {
        val options = condition(guard)
        for ((site, edited) in options.edits) inspectGain(site, options.original.at(truth), edited.at(truth), region)
    }

    private fun inspectGain(site: IrExpression, original: Set<Fact>, edited: Set<Fact>, region: IntRange) {
        if (site in changes) return
        for (fact in edited) {
            if (fact in original) continue
            val uses = reads[fact.path] ?: continue
            // Uses are recorded in preorder, so unrelated methods and branches need no scan.
            var i = uses.binarySearch { if (it.position < region.first) -1 else 1 }.inv()
            while (i < uses.size && uses[i].position <= region.last) {
                val type = uses[i++].type
                // FIR can also intersect two unrelated interfaces. The argument is already
                // protected only when its actual type at the call implies the gained fact.
                if (!type.isSubtypeOf(fact.type, types)) {
                    changes += site
                    return
                }
            }
        }
    }

    private fun condition(value: IrExpression): Choices = choices.getOrPut(value) {
        when (value) {
            is IrWhen -> ReplaceLogical.operands(value)?.let { logical ->
                val left = condition(logical.left)
                val right = condition(logical.right)
                val original = combine(left.original, right.original, logical.isOr)
                val edits = mutableMapOf<IrExpression, Flow>()
                fun record(site: IrExpression, edited: Flow) { if (edited != original) edits[site] = edited }
                record(value, combine(left.original, right.original, !logical.isOr))
                for ((site, edited) in left.edits) record(site, combine(edited, right.edits[site] ?: right.original, logical.isOr))
                for ((site, edited) in right.edits) {
                    if (site !in left.edits) record(site, combine(left.original, edited, logical.isOr))
                }
                Choices(original, edits)
            } ?: Choices()
            is IrTypeOperatorCall -> when (value.operator) {
                IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF -> {
                    val test = instanceCheck(value.argument, value.typeOperand)
                    withEvaluation(value.argument, if (value.operator == IrTypeOperator.INSTANCEOF) test else test.reversed())
                }
                IrTypeOperator.CAST -> withEvaluation(value.argument, Flow().adding(fact(value.argument, value.typeOperand)))
                IrTypeOperator.IMPLICIT_CAST, IrTypeOperator.IMPLICIT_NOTNULL -> condition(value.argument)
                else -> Choices()
            }
            is IrGetValue -> {
                val variable = value.symbol.owner as? IrVariable
                if (variable != null && !variable.isVar && value.type.isBoolean()) variable.initializer?.let(::condition) ?: Choices()
                else Choices()
            }
            is IrCall -> call(value)
            else -> Choices()
        }
    }

    private fun call(value: IrCall): Choices {
        val first = value.arguments.firstOrNull()
        if (value.symbol == builtIns.booleanNotSymbol && first != null) {
            val operand = condition(first)
            val result = operand.reversed()
            return if (RemoveBooleanNegation.targets(value, builtIns)) result.withEdit(value, operand.original) else result
        }
        if (value.symbol == builtIns.eqeqSymbol || value.symbol == builtIns.eqeqeqSymbol) {
            val second = value.arguments.getOrNull(1)
            if (first != null && second != null) {
                val left = (first as? IrConst)?.value as? Boolean
                val right = (second as? IrConst)?.value as? Boolean
                val literal = left ?: right
                val nullable = when { first.isNullConst() -> second; second.isNullConst() -> first; else -> null }
                val equality = when {
                    literal != null -> {
                        val predicate = if (left != null) second else first
                        val operand = condition(predicate)
                        val matches = if (literal) operand else operand.reversed()
                        if (predicate.type.isNullable()) {
                            // Matching true or false proves the result wasn't null. A mismatch
                            // can be the opposite Boolean or null, so neither one is guaranteed.
                            val notNull = nullCheck(predicate).no
                            Choices(Flow(yes = matches.original.yes + notNull),
                                matches.edits.mapValues { Flow(yes = it.value.yes + notNull) })
                        } else matches
                    }
                    nullable != null -> withEvaluation(nullable, nullCheck(nullable))
                    else -> null
                }
                if (equality != null) return if (value.symbol == builtIns.eqeqSymbol) equality.withEdit(value, equality.original.reversed()) else equality
            }
        }
        // A successfully evaluated !! or explicit cast can refine an argument even when the
        // enclosing predicate is an ordinary function, e.g. flag || x!!.isNotEmpty().
        val guaranteed = value.arguments.filterNotNull().flatMapTo(mutableSetOf()) { guaranteed(it) }
        if (value.origin == IrStatementOrigin.EXCLEXCL && first != null) guaranteed += nullCheck(first).no
        return Choices(contractFlow(value).adding(guaranteed))
    }

    private fun instanceCheck(argument: IrExpression, type: IrType): Flow {
        val nonNull = nullCheck(argument).no
        return if (type.isNullable()) Flow(fact(argument, type), nonNull)
        else Flow(yes = fact(argument, type) + nonNull)
    }

    private fun nullCheck(argument: IrExpression): Flow {
        val contract = if (argument is IrCall) contractFlow(argument, testNull = true) else Flow()
        val knownNull = if (argument.type.isNullable()) fact(argument, builtIns.nothingNType) else emptySet()
        return Flow(contract.yes + knownNull, contract.no + fact(argument, argument.type.makeNotNull()))
    }

    private fun contractFlow(call: IrCall, testNull: Boolean = false): Flow {
        val effects = contracts.getOrPut(call.symbol) {
            val description = call.firContractOwner()?.contractDescription as? FirResolvedContractDescription
            description?.effects.orEmpty().mapNotNull { it.effect as? ConeConditionalEffectDeclaration }
        }
        var flow = Flow()
        for (effect in effects) {
            val returns = (effect.effect as? ConeReturnsEffectDeclaration)?.value ?: continue
            val facts = contractCondition(call, effect.condition).yes
            flow = when (returns) {
                ConeContractConstantValues.TRUE -> if (testNull) flow else Flow(flow.yes + facts, flow.no)
                ConeContractConstantValues.FALSE -> if (testNull) flow else Flow(flow.yes, flow.no + facts)
                ConeContractConstantValues.WILDCARD -> flow.adding(facts)
                ConeContractConstantValues.NULL -> if (testNull) Flow(flow.yes + facts, flow.no) else flow
                ConeContractConstantValues.NOT_NULL -> when {
                    testNull -> Flow(flow.yes, flow.no + facts)
                    !call.type.isNullable() -> flow.adding(facts)
                    else -> flow
                }
                else -> flow
            }
        }
        return flow
    }

    private fun contractCondition(call: IrCall, predicate: ConeBooleanExpression): Flow = when (predicate) {
        is ConeLogicalNot -> contractCondition(call, predicate.arg).reversed()
        is ConeBinaryLogicExpression -> combine(contractCondition(call, predicate.left), contractCondition(call, predicate.right),
            predicate.kind == LogicOperationKind.OR)
        is ConeBooleanValueParameterReference -> call.contractArgument(predicate.parameterIndex)?.let { condition(it).original } ?: Flow()
        is ConeIsNullPredicate -> call.contractArgument(predicate.arg.parameterIndex)?.let {
            val test = nullCheck(it)
            if (predicate.isNegated) test.reversed() else test
        } ?: Flow()
        is ConeIsInstancePredicate -> {
            val argument = call.contractArgument(predicate.arg.parameterIndex)
            val type = call.contractType(predicate.type)
            if (argument == null || type == null) Flow() else {
                val test = instanceCheck(argument, type)
                if (predicate.isNegated) test.reversed() else test
            }
        }
        else -> Flow()
    }

    private fun IrCall.contractType(type: ConeKotlinType): IrType? {
        val resolved = when (type) {
            is ConeClassLikeType -> findClass(type.lookupTag.classId)?.starProjectedType
            is ConeTypeParameterType -> {
                val index = symbol.owner.typeParameters.indexOfFirst { it.name == type.lookupTag.name }
                typeArguments.getOrNull(index)
            }
            else -> null
        } ?: return null
        return if (type.isMarkedNullable) resolved.makeNullable() else resolved
    }

    private fun IrCall.contractArgument(index: Int): IrExpression? {
        val parameters = symbol.owner.parameters
        // FIR indexes extension receiver as -1, then value parameters followed by context parameters.
        val parameter = if (index == -1) parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver } else {
            val regular = parameters.filter { it.kind == IrParameterKind.Regular }
            regular.getOrNull(index) ?: parameters.filter { it.kind == IrParameterKind.Context }.getOrNull(index - regular.size)
        }
        return parameter?.let { arguments[it.indexInParameters] }
    }

    private fun fact(value: IrExpression, type: IrType): Set<Fact> =
        pathOf(value)?.let { setOf(Fact(it, type)) } ?: emptySet()

    private fun guaranteed(value: IrExpression): Set<Fact> = condition(value).original.let { it.yes intersect it.no }

    private fun withEvaluation(value: IrExpression, flow: Flow) = Choices(flow.adding(guaranteed(value)))
    private fun Flow.adding(both: Set<Fact>) = Flow(yes + both, no + both)
    private fun Choices.reversed() = Choices(original.reversed(), edits.mapValues { it.value.reversed() })
    private fun Choices.withEdit(site: IrExpression, edited: Flow) =
        if (original == edited) this else Choices(original, edits + (site to edited))

    /** At a short-circuit join only facts present on both ways to obtain that result survive. */
    private fun combine(left: Flow, right: Flow, or: Boolean): Flow = if (or) {
        Flow(left.yes intersect (left.no + right.yes), left.no + right.no)
    } else {
        Flow(left.yes + right.yes, left.no intersect (left.yes + right.no))
    }
}
