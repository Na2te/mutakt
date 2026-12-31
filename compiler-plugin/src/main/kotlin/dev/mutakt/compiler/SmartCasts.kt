package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrAnonymousInitializer
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.IrWhileLoop
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrFieldSymbol
import org.jetbrains.kotlin.ir.symbols.IrReturnableBlockSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeSystemContextImpl
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.isNullableString
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isNullConst
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isSubtypeOf
import org.jetbrains.kotlin.ir.util.isSubtypeOfClass
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.ClassId

/** K2 lowers both ?. and ?: to a temporary followed by a two-arm null check.
 * A preceding plugin can simplify the statements while leaving their origin intact. */
internal fun IrContainerExpression.leadingInitializer(): IrExpression? =
    (statements.firstOrNull() as? IrVariable)?.initializer

internal fun IrContainerExpression.nullCheckBranches(): List<IrBranch> =
    (statements.lastOrNull() as? IrWhen)?.branches.orEmpty()

internal fun IrContainerExpression.nonNullBranch(): IrExpression? = nullCheckBranches().lastOrNull()?.result

/** Reads and writes must agree about a property's backing field and a standalone field. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrFieldSymbol.storageSymbol(): IrSymbol = owner.correspondingPropertySymbol ?: this

/** An earlier IR plugin can wrap an expression in a block with labelled exits. A nested
 * return contributes only to its target block. Collect those exits once per file. */
internal class BlockResults {
    private val exits = mutableMapOf<IrReturnableBlockSymbol, MutableList<IrExpression>>()

    fun record(expression: IrReturn) {
        val target = expression.returnTargetSymbol as? IrReturnableBlockSymbol ?: return
        exits.getOrPut(target, ::mutableListOf).add(expression.value)
    }

    fun forEach(block: IrContainerExpression, visit: (IrExpression) -> Unit) {
        if (block is IrReturnableBlock) exits[block.symbol].orEmpty().forEach(visit)
        val last = block.statements.lastOrNull() as? IrExpression ?: return
        if (!last.type.isNothing()) visit(last)
    }
}

/**
 * 파일 안에서 널이 될 수 있는 값을 스마트 캐스트로 널이 아닌 타입으로 바꿔 쓴 자리.
 *
 * `if (count != null) "count=$count"`의 `count`는 `Int`로 컴파일되어 언박싱함. 이 비교를 뒤집은 변이체는 `null`을 그
 * 코드로 보내 NPE를 내는데, 같은 비교를 손으로 고친 소스는 스마트 캐스트가 없어 `"count=null"`을 냄. 그래서 이런 값을
 * 읽는 `==`는 [castedAt]으로 가려 NegateEquality를 만들지 않음.
 *
 * 비교가 그 캐스트의 근거인지는 IR에 남지 않아, 같은 값에 캐스트가 하나라도 있으면 보통 뺌.
 * [indexGuardedComparisons]는 앞선 널 검사만으로 충분한 문자열 비교를 따로 구분함.
 * 다만 `null`도 그대로 다루는 두 쓰임은 셈하지 않음. 참조 타입으로 캐스트한 값을 `?.`·`?:`의 임시 변수에 담는 것
 * (`s?.length`)과 문자열 템플릿에 넣는 것(`"in:$s"`)임. 기본형·값 클래스로의 캐스트는 언박싱이라 늘 셈.
 */
internal class SmartCasts(
    file: IrFile,
    private val builtIns: IrBuiltIns,
    findClass: (ClassId) -> IrClassSymbol?,
    originalCode: OriginalCodeFacts,
) {
    private val casted = mutableSetOf<StablePath>()
    private val typeNarrowed = mutableSetOf<StablePath>()
    private val castDependencies = HashMap<IrVariable, Boolean>()
    private val flowDependent = mutableSetOf<IrExpression>()
    private val guardedStringReads = mutableSetOf<IrExpression>()
    private val blockResults = BlockResults()

    /** `val` 별칭마다 한 번 구한 [path]. 앞 값을 여러 번 담는 별칭 사슬도 변수마다 한 번만 따라감. */
    private val aliasPaths = HashMap<IrVariable, StablePath?>()

    // Resolve delayed initializers before caching any alias path that depends on one.
    // A val with assignments in several branches has no single source.
    private val deferredValues by lazy(LazyThreadSafetyMode.NONE) {
        val values = mutableMapOf<IrValueSymbol, IrExpression?>()
        file.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrSetValue) {
                    val local = element.symbol
                    values[local] = if (local in values) null else element.value
                }
                element.acceptChildrenVoid(this)
            }
        })
        values
    }

    init {
        val narrowingReads = mutableMapOf<IrTypeOperatorCall, StablePath>()
        val widened = mutableSetOf<IrTypeOperatorCall>()
        val types = IrTypeSystemContextImpl(builtIns)
        val tolerated = mutableSetOf<IrTypeOperatorCall>()
        val guards = ArrayDeque<Guard>()
        // `?.`·`?:`가 만든 임시 변수. `null`이 아닐 때 고르는 갈래에서만 이 변수를 캐스트함.
        val temporaries = mutableSetOf<IrSymbol>()
        fun tolerate(value: IrExpression?) {
            if (value is IrTypeOperatorCall && value.operator == IrTypeOperator.IMPLICIT_CAST && value.type.isReference()) {
                tolerated += value
            }
        }
        file.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitReturn(expression: IrReturn) {
                blockResults.record(expression)
                super.visitReturn(expression)
            }

            private fun visitStatements(statements: List<IrStatement>) {
                val prior = guards.size
                for (statement in statements) {
                    statement.acceptVoid(this)
                    // A single assignment reached unconditionally here can establish its
                    // own type. An earlier contract on the old value cannot remove it.
                    if (statement is IrSetValue && deferredValues[statement.symbol] === statement.value) {
                        guards.addLast(Guard(ValuePath(statement.symbol), statement.value.type, emptyList()))
                    }
                    // A subjectless when with one test and an optional else can guard the
                    // continuation just like an if. Only one arm may reach the next statement.
                    val guard = statement as? IrWhen ?: continue
                    if (!guard.isSourceConditional() || guard.branches.size !in 1..2) continue
                    val first = guard.branches.first()
                    val second = guard.branches.getOrNull(1)
                    if (second != null && !isElseBranch(second)) continue
                    val trueExits = first.result.type.isNothing()
                    val falseExits = second?.result?.type?.isNothing() == true
                    if (trueExits == falseExits) continue
                    collectGuards(first.condition, falseExits, guards)
                }
                while (guards.size > prior) guards.removeLast()
            }

            override fun visitBlockBody(body: IrBlockBody) = visitStatements(body.statements)

            override fun visitWhileLoop(loop: IrWhileLoop) {
                loop.body?.let { indexGuardedComparisons(loop.condition, it) }
                super.visitWhileLoop(loop)
            }

            override fun visitWhen(expression: IrWhen) {
                if (!expression.isSourceConditional()) return super.visitWhen(expression)
                if (expression.origin == IrStatementOrigin.IF) {
                    expression.branches.firstOrNull()?.let { indexGuardedComparisons(it.condition, it.result) }
                }
                var preceding: IrExpression? = null
                for (branch in expression.branches) {
                    branch.condition.acceptVoid(this)
                    val prior = guards.size
                    if (isElseBranch(branch)) {
                        preceding?.let { collectGuards(it, false, guards) }
                    } else collectGuards(branch.condition, true, guards)
                    branch.result.acceptVoid(this)
                    while (guards.size > prior) guards.removeLast()
                    preceding = branch.condition
                }
            }

            override fun visitBlock(expression: IrBlock) {
                // `?.`·`?:`는 `{ val tmp = 왼쪽; when { tmp == null -> ...; else -> ... } }`라 `null`이면 `tmp`를 쓰지 않음.
                // 그 `else`의 `tmp` 캐스트도 `null`을 받지 않아 셈하지 않음. 세면 `b?.n`만 써도 `b`가 캐스트된 값이 됨.
                if (expression.origin == IrStatementOrigin.SAFE_CALL || expression.origin == IrStatementOrigin.ELVIS) {
                    val temporary = expression.statements.firstOrNull() as? IrVariable
                    tolerate(temporary?.initializer)
                    temporary?.let { temporaries += it.symbol }
                }
                visitStatements(expression.statements)
            }

            override fun visitStringConcatenation(expression: IrStringConcatenation) {
                expression.arguments.forEach(::tolerate)
                super.visitStringConcatenation(expression)
            }

            override fun visitTypeOperator(expression: IrTypeOperatorCall) {
                // An explicit upcast chooses the same overload with or without the guard. FIR
                // still wraps the argument in an implicit cast even though the JVM needs neither.
                if (expression.operator == IrTypeOperator.CAST) {
                    val inner = expression.argument as? IrTypeOperatorCall
                    if (inner?.operator == IrTypeOperator.IMPLICIT_CAST && inner.type.isReference() &&
                        inner.argument.type.isReference() && inner.argument.type.isSubtypeOf(expression.typeOperand, types)) {
                        widened += inner
                    }
                }
                if (expression.operator == IrTypeOperator.IMPLICIT_CAST &&
                    (expression.argument as? IrGetValue)?.symbol.let { it == null || it !in temporaries }
                ) {
                    val input = expression.argument.type
                    val target = expression.type.classOrNull
                    val nullCheck = expression !in tolerated && input.isNullable() && !expression.type.isNullable()
                    val typeCheck = target != null && target != input.classOrNull && !input.isSubtypeOfClass(target)
                    if (nullCheck || typeCheck) path(expression.argument)?.let { path ->
                        if (nullCheck) casted += path
                        if (typeCheck) typeNarrowed += path
                        if (expression !in widened) {
                            val proof = guards.filter { it.path == path && it.type.isSubtypeOf(expression.type, types) }
                                .minByOrNull { it.links.size }
                            if (proof == null) narrowingReads[expression] = path else flowDependent.addAll(proof.links)
                        }
                    }
                }
                super.visitTypeOperator(expression)
            }
        })
        if (narrowingReads.isNotEmpty()) file.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
            // Include captures in local declarations, but keep separate methods' reads of the same property independent.
            override fun visitFunction(declaration: IrFunction) = indexControlFlow(declaration, narrowingReads, types)
            override fun visitField(declaration: IrField) = indexControlFlow(declaration, narrowingReads, types)
            override fun visitAnonymousInitializer(declaration: IrAnonymousInitializer) = indexControlFlow(declaration, narrowingReads, types)
        })
        indexGainedSmartCasts(file, builtIns, ::receiverPath, ::immutableSource, flowDependent, findClass, originalCode, blockResults)
    }

    /** Work on the original IR while the operands and the compiler's implicit casts are still intact. */
    fun changesSmartCast(expression: IrExpression): Boolean = expression in flowDependent

    /** In `while (s != null && ...) { if (s == "end") ... }` the outer check already
     * supplies everything the string comparison can prove. Keep this local to direct
     * tests in the guarded block. A nested function can run after the guard expires. */
    private fun indexGuardedComparisons(condition: IrExpression, body: IrExpression) {
        var first = condition
        while (first is IrWhen) {
            val operands = ReplaceLogical.operands(first) ?: return
            if (operands.isOr) return
            first = operands.left
        }
        val value = negatedEquality(first)?.localComparedWith { it.value == null } ?: return
        if (!value.type.isNullableString()) return
        val statements = (body as? IrBlock)?.statements ?: listOf(body)
        // A single direct assignment ends the proof. Reject all other writes, including
        // writes in the condition, captured writes and assignments hidden in branches.
        if (value.symbol in deferredValues) {
            val write = deferredValues[value.symbol] ?: return
            if (statements.none { it is IrSetValue && it.symbol == value.symbol && it.value === write }) return
        }
        for (statement in statements) {
            if (statement is IrSetValue && statement.symbol == value.symbol) break
            if (statement !is IrWhen || statement.origin != IrStatementOrigin.IF) continue
            val test = statement.branches.firstOrNull()?.condition as? IrCall ?: continue
            val comparison = if (test.symbol == builtIns.eqeqSymbol) test else negatedEquality(test) ?: continue
            val read = comparison.localComparedWith { it.value is String } ?: continue
            if (read.symbol == value.symbol) guardedStringReads += read
        }
    }

    private fun IrCall.localComparedWith(matches: (IrConst) -> Boolean): IrGetValue? {
        val left = arguments[0]
        val right = arguments[1]
        return when {
            left is IrConst && matches(left) -> right as? IrGetValue
            right is IrConst && matches(right) -> left as? IrGetValue
            else -> null
        }
    }

    private fun negatedEquality(condition: IrExpression): IrCall? {
        if (condition !is IrCall || condition.symbol != builtIns.booleanNotSymbol) return null
        return (condition.arguments[0] as? IrCall)?.takeIf { it.symbol == builtIns.eqeqSymbol }
    }

    private data class Guard(val path: ValuePath, val type: IrType, val links: List<IrExpression>)

    private fun IrWhen.isSourceConditional() = origin == IrStatementOrigin.IF || origin == IrStatementOrigin.WHEN

    /** A true conjunction or false disjunction establishes both operand facts. An edit to a
     * link of that guard can invalidate the proof; a later, independent logical edit cannot. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun collectGuards(condition: IrExpression, truth: Boolean, into: ArrayDeque<Guard>, links: MutableList<IrExpression> = mutableListOf()) {
        if (condition is IrCall && condition.symbol == builtIns.booleanNotSymbol) {
            // An explicit ! can be removed. A synthetic negation (for example !=) only flips the guard.
            val removable = RemoveBooleanNegation.targets(condition, builtIns)
            if (removable) links.add(condition)
            // Boolean.not and the built-in equality have no optional operands.
            collectGuards(condition.arguments[0]!!, !truth, into, links)
            if (removable) links.removeAt(links.lastIndex)
            return
        }
        if (condition is IrWhen) {
            val operands = ReplaceLogical.operands(condition) ?: return
            if (operands.isOr == truth) return
            links.add(condition)
            collectGuards(operands.left, truth, into, links)
            collectGuards(operands.right, truth, into, links)
            links.removeAt(links.lastIndex)
            return
        }
        val value: IrExpression
        val type: IrType
        when {
            condition is IrTypeOperatorCall &&
                (condition.operator == IrTypeOperator.INSTANCEOF || condition.operator == IrTypeOperator.NOT_INSTANCEOF) -> {
                if ((condition.operator == IrTypeOperator.INSTANCEOF) != truth) return
                value = condition.argument
                type = condition.typeOperand
            }
            condition is IrCall && condition.symbol == builtIns.eqeqSymbol -> {
                val left = condition.arguments[0]!!
                val right = condition.arguments[1]!!
                val leftBoolean = (left as? IrConst)?.value as? Boolean
                val rightBoolean = (right as? IrConst)?.value as? Boolean
                val constant = leftBoolean ?: rightBoolean
                if (constant != null) {
                    val predicate = if (leftBoolean != null) right else left
                    links.add(condition)
                    collectGuards(predicate, truth == constant, into, links)
                    links.removeAt(links.lastIndex)
                    return
                }
                if (truth) return
                value = if (left.isNullConst()) right else if (right.isNullConst()) left else return
                type = value.type.makeNotNull()
            }
            else -> return
        }
        val path = path(value) as? ValuePath ?: return
        if ((path.symbol.owner as? IrVariable)?.isVar != true) into.addLast(Guard(path, type, links.toList()))
    }

    /** Local declarations carry FIR metadata; dependencies are lazy FIR-to-IR declarations.
     * Unknown metadata must leave a possibly contract-bearing call eligible for the safety check. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrCall.mayHaveContract(): Boolean {
        val owner = firContractOwner() ?: return true
        return owner.contractDescription != null
    }

    /** A nullable or non-Boolean result can carry returns(null) or returnsNotNull()
     * through an alias. An ordinary getter without a contract cannot refine its inputs. */
    private fun IrCall.canRefineArguments(): Boolean = origin == IrStatementOrigin.EXCLEXCL || symbol == builtIns.booleanNotSymbol ||
        symbol == builtIns.eqeqSymbol || symbol == builtIns.eqeqeqSymbol || mayHaveContract()

    /** Comparisons and negation narrow a value through their Boolean result. Merely
     * evaluating them and passing their result to an ordinary call establishes no fact. */
    private fun IrCall.canRefineOnReturn(): Boolean = when {
        origin == IrStatementOrigin.EXCLEXCL -> true
        symbol == builtIns.booleanNotSymbol || symbol == builtIns.eqeqSymbol || symbol == builtIns.eqeqeqSymbol -> false
        else -> mayHaveContract()
    }

    private data class Position(val end: Int, val parent: IrExpression?)

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun indexControlFlow(root: IrElement, narrowingReads: Map<IrTypeOperatorCall, StablePath>, types: IrTypeSystemContextImpl) {
        val positions = linkedMapOf<IrExpression, Position>()
        val lastRead = mutableMapOf<StablePath, Int>()
        root.acceptVoid(object : IrVisitorVoid() {
            private var parent: IrExpression? = null
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
            override fun visitExpression(expression: IrExpression) {
                val enclosing = parent
                parent = expression
                expression.acceptChildrenVoid(this)
                parent = enclosing
                val end = positions.size + 1
                positions[expression] = Position(end, enclosing)
                if (expression is IrTypeOperatorCall) narrowingReads[expression]?.let { lastRead[it] = end }
            }
        })
        if (lastRead.isEmpty()) return

        // A condition or contract can refine a stable argument (including a receiver), a Boolean
        // alias, or the receiver of a safe call. Cache overlapping operands in long logical chains.
        val dependencies = mutableMapOf<IrExpression, Int>()
        fun lastDependentRead(value: IrExpression?): Int {
            if (value == null) return 0
            return dependencies.getOrPut(value) {
                val direct = lastRead[path(value)] ?: 0
                val indirect = when (value) {
                    is IrGetValue -> immutableSource(value)?.let(::lastDependentRead) ?: 0
                    is IrTypeOperatorCall -> lastDependentRead(value.argument)
                    is IrCall -> if (value.canRefineArguments()) {
                        value.arguments.fold(0) { last, arg -> maxOf(last, lastDependentRead(arg)) }
                    } else 0
                    is IrWhen -> value.branches.fold(0) { last, branch ->
                        maxOf(last, lastDependentRead(branch.condition), lastDependentRead(branch.result))
                    }
                    is IrContainerExpression -> {
                        var latest = lastDependentRead(value.leadingInitializer())
                        blockResults.forEach(value) { latest = maxOf(latest, lastDependentRead(it)) }
                        latest
                    }
                    else -> 0
                }
                maxOf(direct, indirect)
            }
        }
        // Changing short-circuit evaluation can skip a successful !!, checked cast, contract
        // or guard clause even when it sits inside an ordinary call's receiver or argument.
        // Flipping an already evaluated Boolean with ! or == still evaluates these checks.
        val checkedDuringEvaluation = mutableMapOf<IrExpression, Int>()
        for ((expression, position) in positions) {
            val end = position.end
            val checked = when (expression) {
                is IrCall -> {
                    val read = expression.arguments.fold(0) { last, arg -> maxOf(last, lastDependentRead(arg)) }
                    if (read > end && expression.canRefineOnReturn()) read else 0
                }
                is IrTypeOperatorCall -> if (expression.operator == IrTypeOperator.CAST &&
                    !expression.argument.type.isSubtypeOf(expression.typeOperand, types)) lastDependentRead(expression.argument) else 0
                is IrWhen -> if (expression.branches.any { it.result.type.isNothing() })
                    expression.branches.fold(0) { last, branch -> maxOf(last, lastDependentRead(branch.condition)) } else 0
                else -> 0
            }
            val nested = maxOf(checked, checkedDuringEvaluation[expression] ?: 0)
            if (nested > 0) {
                checkedDuringEvaluation[expression] = nested
                position.parent?.let { parent ->
                    checkedDuringEvaluation[parent] = maxOf(nested, checkedDuringEvaluation[parent] ?: 0)
                }
            }
            when (expression) {
                is IrWhen -> {
                    val operands = ReplaceLogical.operands(expression) ?: continue
                    // The left operand can refine the RHS. Either operand can refine subsequent
                    // code, including a then branch or the continuation after an early return.
                    if (lastDependentRead(operands.left) > positions.getValue(operands.left).end ||
                        maxOf(lastDependentRead(operands.right), checkedDuringEvaluation[operands.right] ?: 0) > end) {
                        flowDependent += expression
                    }
                }
                is IrCall -> {
                    val predicate = RemoveBooleanNegation.targets(expression, builtIns) ||
                        NegateEquality.targets(expression, builtIns)
                    if ((predicate || RemoveUnitCall.targets(expression, builtIns)) &&
                        expression.arguments.any { it !in guardedStringReads && lastDependentRead(it) > end } &&
                        (predicate || expression.mayHaveContract())) flowDependent += expression
                }
            }
        }
    }

    /**
     * [value]가 이 파일 어딘가에서 널이 아닌 타입으로 스마트 캐스트되는 값인지.
     *
     * 타입이 이미 널이 아닌 값은 셈하지 않음. 비교를 뒤집어도 그 값이 `null`이 되지 않음. 캐스트한 값을 담은 별칭
     * (`when (ne)`의 주제가 `E`로 캐스트한 `ne`를 담은 것)은 경로가 같아도 이렇게 걸러 뒤집음.
     *
     * `s.isNullOrEmpty() == false`처럼 계약이 있는 Boolean 호출은 인자를 좁힐 수 있음. 계약 정보를 읽을 수 없는 호출도 함께 검사함.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun castedAt(value: IrExpression?): Boolean {
        if (value == null || value in guardedStringReads || (!value.type.isNullable() && !value.type.isBoolean())) return false
        if (value.type.isNullable() && readsCasted(value, path(value))) return true
        return when {
            value is IrGetValue -> {
                val variable = value.symbol.owner as? IrVariable ?: return false
                castDependencies.getOrPut(variable) { castedAt(immutableSource(variable)) }
            }
            // A successful safe cast establishes both the receiver's type and its non-nullness.
            value is IrTypeOperatorCall && value.operator == IrTypeOperator.SAFE_CAST ->
                receiverPath(value.argument) in typeNarrowed || castedAt(value.argument)
            value is IrCall && value.symbol == builtIns.booleanNotSymbol -> castedAt(value.arguments[0])
            value is IrCall && value.type.isBoolean() && value.canRefineArguments() ->
                value.arguments.any(::castedAt)
            else -> false
        }
    }

    /**
     * [expression]이나, 그것이 `?.`이면 그 receiver 사슬 중 하나가 캐스트되는 값인지. [path]는 [expression]의 경로.
     *
     * `s?.length == 3`이 참이면 `s`도 `null`이 아니라 K2가 `s`를 캐스트함. 뒤집은 변이체는 `null`인 `s`를 그 코드로 보냄.
     */
    private fun readsCasted(expression: IrExpression, path: StablePath?): Boolean {
        if (path != null && path in casted) return true
        if (expression !is IrBlock || expression.origin != IrStatementOrigin.SAFE_CALL) return false
        val receiver = expression.leadingInitializer() ?: return false
        val bare = if (receiver is IrTypeOperatorCall && receiver.operator == IrTypeOperator.IMPLICIT_CAST) receiver.argument else receiver
        return readsCasted(bare, receiverPath(receiver))
    }

    /** 스마트 캐스트가 걸릴 수 있는 값의 경로. 변수, 그리고 그 위에서 읽은 프로퍼티·필드·`object`임. */
    internal sealed interface StablePath {
        /** Assigning a receiver also replaces the value reached through its members. */
        fun forEachStorage(visit: (IrSymbol) -> Unit)
    }
    private data class ValuePath(val symbol: IrSymbol) : StablePath {
        override fun forEachStorage(visit: (IrSymbol) -> Unit) = visit(symbol)
    }
    // Keep a getter and a direct field read distinct, but invalidate both on a property write.
    private data class MemberPath(val member: IrSymbol, val receivers: List<StablePath?>, val storage: IrSymbol) : StablePath {
        override fun forEachStorage(visit: (IrSymbol) -> Unit) {
            visit(storage)
            receivers.forEach { it?.forEachStorage(visit) }
        }
    }

    /**
     * [expression]이 가리키는 값의 경로. 경로가 아니면 `null`.
     *
     * `val y = x`처럼 다른 값을 그대로 담은 `val`(`when (x)`의 주제 변수 포함)은 담은 값의 경로로 봄. K2는 이런 별칭에도
     * 스마트 캐스트를 옮겨서, 한쪽을 비교하고 다른 쪽을 캐스트할 수 있음.
     *
     * 프로퍼티·필드를 읽는 쪽(receiver)에 걸린 스마트 캐스트는 벗겨서 봄. `b == null`을 거른 뒤의 `b.n`은 receiver가
     * `b`를 `Box`로 캐스트한 식이라, 벗기지 않으면 비교의 `b.n`과 캐스트한 `b.n`이 같은 값인지 알 수 없음.
     *
     * 호출은 getter인지 먼저 보고 getter일 때만 receiver를 따라감. 일반 함수 인자까지 따라가면 앞 값을 두 번 넘기는
     * `val v2 = f(v1, v1)` 사슬에서 같은 초기화 식을 지수적으로 다시 봄.
     *
     * `b?.n`은 `null`이 아닐 때 고르는 갈래의 `tmp.n`으로 봄. `tmp`는 `b`의 별칭이라 `b?.n != null` 뒤에 캐스트한 `b.n`과
     * 같은 경로가 됨.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun path(expression: IrExpression): StablePath? = when (expression) {
        is IrGetValue -> {
            val variable = expression.symbol.owner as? IrVariable
            variable?.let(::aliasPath) ?: ValuePath(expression.symbol)
        }
        is IrGetObjectValue -> ValuePath(expression.symbol)
        is IrGetField -> {
            val receiver = expression.receiver
            val receiverPath = receiver?.let(::receiverPath)
            if (receiver != null && receiverPath == null) null
            else MemberPath(expression.symbol, listOf(receiverPath), expression.symbol.storageSymbol())
        }
        is IrCall -> {
            val function = expression.symbol.owner
            val property = function.correspondingPropertySymbol
            if (property == null || function.parameters.any { it.kind == IrParameterKind.Regular }) null
            else {
                val receivers = expression.arguments.map { it?.let(::receiverPath) }
                if (expression.arguments.indices.any { expression.arguments[it] != null && receivers[it] == null }) null
                else MemberPath(expression.symbol, receivers, property)
            }
        }
        is IrBlock ->
            if (expression.origin != IrStatementOrigin.SAFE_CALL) null
            else expression.nonNullBranch()?.let(::path)
        else -> null
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun immutableSource(value: IrGetValue): IrExpression? =
        (value.symbol.owner as? IrVariable)?.let(::immutableSource)

    private fun immutableSource(variable: IrVariable): IrExpression? =
        if (variable.isVar) null else variable.initializer ?: deferredValues[variable.symbol]

    /**
     * `val` [variable]이 그대로 담은 값의 경로. `var`이거나 경로가 아닌 값을 담았으면 `null`.
     *
     * 초기화 식의 스마트 캐스트와 `!!`는 벗김. `val c = b`(`b`는 캐스트됨)·`val c = b!!`의 `c`도 `b`와 같은 값임.
     */
    private fun aliasPath(variable: IrVariable): StablePath? {
        if (variable in aliasPaths) return aliasPaths[variable]
        val alias = immutableSource(variable)
        return alias?.let(::receiverPath).also { aliasPaths[variable] = it }
    }

    /**
     * receiver [expression]의 경로. 스마트 캐스트(`IMPLICIT_CAST`)와 `!!`는 벗김.
     *
     * `b!!.n`은 `b.n`과 같은 값을 읽음. 비교하는 값 자체의 `!!`(`x!! != null`)는 벗기지 않음. 그 값은 `null`일 수 없어
     * 뒤집어도 캐스트한 코드로 `null`을 보내지 않음.
     */
    private fun receiverPath(expression: IrExpression): StablePath? = when {
        expression is IrTypeOperatorCall && expression.operator == IrTypeOperator.IMPLICIT_CAST -> receiverPath(expression.argument)
        expression is IrCall && expression.origin == IrStatementOrigin.EXCLEXCL ->
            expression.arguments.singleOrNull()?.let(::receiverPath)
        else -> path(expression)
    }

    /** JVM에서 `null`을 그대로 담는 참조 타입인지. 기본형과 값 클래스는 언박싱함. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrType.isReference() = !isPrimitiveType() && getClass()?.isValue != true
}
