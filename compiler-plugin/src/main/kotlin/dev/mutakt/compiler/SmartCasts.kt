package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrElement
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
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.types.isPrimitiveType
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
internal class SmartCasts(file: IrFile) {
    private val casted = mutableSetOf<StablePath>()

    init {
        val tolerated = mutableSetOf<IrTypeOperatorCall>()
        fun tolerate(value: IrExpression?) {
            if (value is IrTypeOperatorCall && value.operator == IrTypeOperator.IMPLICIT_CAST && value.type.isReference()) {
                tolerated += value
            }
        }
        file.acceptVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitBlock(expression: IrBlock) {
                // `?.`·`?:`는 `{ val tmp = 왼쪽; when { tmp == null -> ...; else -> ... } }`라 `null`이면 `tmp`를 쓰지 않음.
                if (expression.origin == IrStatementOrigin.SAFE_CALL || expression.origin == IrStatementOrigin.ELVIS) {
                    tolerate((expression.statements.firstOrNull() as? IrVariable)?.initializer)
                }
                super.visitBlock(expression)
            }

            override fun visitStringConcatenation(expression: IrStringConcatenation) {
                expression.arguments.forEach(::tolerate)
                super.visitStringConcatenation(expression)
            }

            override fun visitTypeOperator(expression: IrTypeOperatorCall) {
                if (expression.operator == IrTypeOperator.IMPLICIT_CAST && expression !in tolerated &&
                    expression.argument.type.isNullable() && !expression.type.isNullable()
                ) {
                    path(expression.argument)?.let { casted += it }
                }
                super.visitTypeOperator(expression)
            }
        })
    }

    /** [value]가 이 파일 어딘가에서 널이 아닌 타입으로 스마트 캐스트되는 값인지. */
    fun castedAt(value: IrExpression?): Boolean = value != null && path(value)?.let { it in casted } == true

    /** 스마트 캐스트가 걸릴 수 있는 값의 경로. 변수, 그리고 그 위에서 읽은 프로퍼티·필드·`object`임. */
    private sealed interface StablePath
    private data class ValuePath(val symbol: IrSymbol) : StablePath
    private data class MemberPath(val member: IrSymbol, val receivers: List<StablePath?>) : StablePath

    /**
     * [expression]이 가리키는 값의 경로. 경로가 아니면 `null`.
     *
     * `val y = x`처럼 다른 값을 그대로 담은 `val`(`when (x)`의 주제 변수 포함)은 담은 값의 경로로 봄. K2는 이런 별칭에도
     * 스마트 캐스트를 옮겨서, 한쪽을 비교하고 다른 쪽을 캐스트할 수 있음.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun path(expression: IrExpression): StablePath? = when (expression) {
        is IrGetValue -> {
            val variable = expression.symbol.owner as? IrVariable
            val alias = variable?.initializer?.takeIf { !variable.isVar }
            alias?.let(::path) ?: ValuePath(expression.symbol)
        }
        is IrGetObjectValue -> ValuePath(expression.symbol)
        is IrGetField -> {
            val receiver = expression.receiver
            val receiverPath = receiver?.let(::path)
            if (receiver != null && receiverPath == null) null else MemberPath(expression.symbol, listOf(receiverPath))
        }
        is IrCall -> {
            val receivers = expression.arguments.map { it?.let(::path) }
            val getter = expression.symbol.owner.correspondingPropertySymbol != null &&
                expression.symbol.owner.parameters.none { it.kind == IrParameterKind.Regular }
            if (!getter || expression.arguments.indices.any { expression.arguments[it] != null && receivers[it] == null }) null
            else MemberPath(expression.symbol, receivers)
        }
        else -> null
    }

    /** JVM에서 `null`을 그대로 담는 참조 타입인지. 기본형과 값 클래스는 언박싱함. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrType.isReference() = !isPrimitiveType() && getClass()?.isValue != true
}
