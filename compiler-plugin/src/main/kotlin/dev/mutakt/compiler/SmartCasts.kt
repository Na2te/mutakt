package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isSubtypeOfClass
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * 파일 안에서 널이 될 수 있는 값을 스마트 캐스트로 널이 아닌 타입으로 바꿔 쓴 자리.
 *
 * `if (count != null) "count=$count"`의 `count`는 `Int`로 컴파일되어 언박싱함. 이 비교를 뒤집은 변이체는 `null`을 그
 * 코드로 보내 NPE를 내는데, 같은 비교를 손으로 고친 소스는 스마트 캐스트가 없어 `"count=null"`을 냄. 그래서 이런 값을
 * 읽는 `==`는 [castedAt]으로 가려 NegateEquality를 만들지 않음.
 *
 * 비교가 그 캐스트의 근거인지는 IR에 남지 않아, 같은 값에 캐스트가 하나라도 있으면 뺌(다른 검사로 생긴 캐스트도 셈).
 * 다만 `null`도 그대로 다루는 두 쓰임은 셈하지 않음. 참조 타입으로 캐스트한 값을 `?.`·`?:`의 임시 변수에 담는 것
 * (`s?.length`)과 문자열 템플릿에 넣는 것(`"in:$s"`)임. 기본형·값 클래스로의 캐스트는 언박싱이라 늘 셈.
 */
internal class SmartCasts(file: IrFile, private val builtIns: IrBuiltIns) {
    private val casted = mutableSetOf<StablePath>()
    private val typeNarrowed = mutableSetOf<StablePath>()
    private val castDependencies = HashMap<IrVariable, Boolean>()

    /** `val` 별칭마다 한 번 구한 [path]. 앞 값을 여러 번 담는 별칭 사슬도 변수마다 한 번만 따라감. */
    private val aliasPaths = HashMap<IrVariable, StablePath?>()

    init {
        val tolerated = mutableSetOf<IrTypeOperatorCall>()
        // `?.`·`?:`가 만든 임시 변수. `null`이 아닐 때 고르는 갈래에서만 이 변수를 캐스트함.
        val temporaries = mutableSetOf<IrSymbol>()
        fun tolerate(value: IrExpression?) {
            if (value is IrTypeOperatorCall && value.operator == IrTypeOperator.IMPLICIT_CAST && value.type.isReference()) {
                tolerated += value
            }
        }
        file.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitBlock(expression: IrBlock) {
                // `?.`·`?:`는 `{ val tmp = 왼쪽; when { tmp == null -> ...; else -> ... } }`라 `null`이면 `tmp`를 쓰지 않음.
                // 그 `else`의 `tmp` 캐스트도 `null`을 받지 않아 셈하지 않음. 세면 `b?.n`만 써도 `b`가 캐스트된 값이 됨.
                if (expression.origin == IrStatementOrigin.SAFE_CALL || expression.origin == IrStatementOrigin.ELVIS) {
                    val temporary = expression.statements.firstOrNull() as? IrVariable
                    tolerate(temporary?.initializer)
                    temporary?.let { temporaries += it.symbol }
                }
                super.visitBlock(expression)
            }

            override fun visitStringConcatenation(expression: IrStringConcatenation) {
                expression.arguments.forEach(::tolerate)
                super.visitStringConcatenation(expression)
            }

            override fun visitTypeOperator(expression: IrTypeOperatorCall) {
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
                    }
                }
                super.visitTypeOperator(expression)
            }
        })
    }

    /**
     * [value]가 이 파일 어딘가에서 널이 아닌 타입으로 스마트 캐스트되는 값인지.
     *
     * 타입이 이미 널이 아닌 값은 셈하지 않음. 비교를 뒤집어도 그 값이 `null`이 되지 않음. 캐스트한 값을 담은 별칭
     * (`when (ne)`의 주제가 `E`로 캐스트한 `ne`를 담은 것)은 경로가 같아도 이렇게 걸러 뒤집음.
     *
     * 다만 `Boolean`을 내는 호출은 널이 될 수 있는 인자 중 하나라도 캐스트되면 셈. `s.isNullOrEmpty() == false`처럼 계약
     * (`contract`)이 인자를 캐스트하는데, 계약은 IR에 남지 않아 계약이 없는 호출도 함께 뺌.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun castedAt(value: IrExpression?): Boolean {
        if (value == null || (!value.type.isNullable() && !value.type.isBoolean())) return false
        if (value.type.isNullable() && readsCasted(value, path(value))) return true
        return when {
            value is IrGetValue -> {
                val variable = value.symbol.owner as? IrVariable ?: return false
                !variable.isVar && castDependencies.getOrPut(variable) { castedAt(variable.initializer) }
            }
            // A successful safe cast establishes both the receiver's type and its non-nullness.
            value is IrTypeOperatorCall && value.operator == IrTypeOperator.SAFE_CAST ->
                receiverPath(value.argument) in typeNarrowed || castedAt(value.argument)
            value is IrCall && value.symbol == builtIns.booleanNotSymbol -> castedAt(value.arguments[0])
            value is IrCall && value.type.isBoolean() -> value.arguments.any { it != null && it.type.isNullable() && castedAt(it) }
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
        val receiver = (expression.statements.firstOrNull() as? IrVariable)?.initializer ?: return false
        val bare = if (receiver is IrTypeOperatorCall && receiver.operator == IrTypeOperator.IMPLICIT_CAST) receiver.argument else receiver
        return readsCasted(bare, receiverPath(receiver))
    }

    /** 스마트 캐스트가 걸릴 수 있는 값의 경로. 변수, 그리고 그 위에서 읽은 프로퍼티·필드·`object`임. */
    private sealed interface StablePath
    private data class ValuePath(val symbol: IrSymbol) : StablePath
    private data class MemberPath(val member: IrSymbol, val receivers: List<StablePath?>) : StablePath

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
            if (receiver != null && receiverPath == null) null else MemberPath(expression.symbol, listOf(receiverPath))
        }
        is IrCall -> {
            val function = expression.symbol.owner
            val getter = function.correspondingPropertySymbol != null && function.parameters.none { it.kind == IrParameterKind.Regular }
            if (!getter) null
            else {
                val receivers = expression.arguments.map { it?.let(::receiverPath) }
                if (expression.arguments.indices.any { expression.arguments[it] != null && receivers[it] == null }) null
                else MemberPath(expression.symbol, receivers)
            }
        }
        is IrBlock ->
            if (expression.origin != IrStatementOrigin.SAFE_CALL) null
            else (expression.statements.lastOrNull() as? IrWhen)?.branches?.lastOrNull()?.result?.let(::path)
        else -> null
    }

    /**
     * `val` [variable]이 그대로 담은 값의 경로. `var`이거나 경로가 아닌 값을 담았으면 `null`.
     *
     * 초기화 식의 스마트 캐스트와 `!!`는 벗김. `val c = b`(`b`는 캐스트됨)·`val c = b!!`의 `c`도 `b`와 같은 값임.
     */
    private fun aliasPath(variable: IrVariable): StablePath? {
        if (variable in aliasPaths) return aliasPaths[variable]
        val alias = variable.initializer?.takeIf { !variable.isVar }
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
