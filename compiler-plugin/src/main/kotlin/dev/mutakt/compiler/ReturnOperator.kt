package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irFalse
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irTrue
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isByte
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.isNullableNothing
import org.jetbrains.kotlin.ir.types.isShort
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isNullConst

/**
 * 반환값을 상수로 바꾸는 변이 연산자 하나.
 *
 * 원래 식은 그대로 한 번 계산하고 그 값 대신 상수를 돌려줌. 계산의 부작용과 예외는 남음. 대상인지는 반환하는 함수에
 * 선언한 타입으로 가름. 상수가 그 타입의 값이어야 해서 식의 타입은 보지 않음.
 */
sealed interface ReturnOperator {
    /** 선언한 반환 타입이 [type]인 함수의 반환값을 바꾸는지. */
    fun targets(type: IrType): Boolean

    /** [value]가 바꿀 상수와 늘 같은지. 그런 변이체는 어떤 테스트로도 잡을 수 없어 만들지 않음. */
    fun alwaysEquals(value: IrExpression): Boolean

    /** 반환 타입이 [type]일 때 돌려줄 상수. */
    fun IrBuilderWithScope.constant(type: IrType): IrExpression
}

/** `Boolean`을 반환하면 `true`를 돌려줌. */
data object TrueReturn : ReturnOperator {
    override fun targets(type: IrType) = type.isBoolean()
    override fun alwaysEquals(value: IrExpression) = (value as? IrConst)?.value == true
    override fun IrBuilderWithScope.constant(type: IrType): IrExpression = irTrue()
}

/** `Boolean`을 반환하면 `false`를 돌려줌. */
data object FalseReturn : ReturnOperator {
    override fun targets(type: IrType) = type.isBoolean()
    override fun alwaysEquals(value: IrExpression) = (value as? IrConst)?.value == false
    override fun IrBuilderWithScope.constant(type: IrType): IrExpression = irFalse()
}

/**
 * 널이 될 수 없는 부호 있는 수(`Byte`·`Short`·`Int`·`Long`·`Float`·`Double`)를 반환하면 0을 돌려줌.
 *
 * `-0.0`은 `1 / x` 등으로 0.0과 구별되어 바꿈. `Char`·부호 없는 수·값 클래스는 대상이 아님.
 */
data object ZeroReturn : ReturnOperator {
    override fun targets(type: IrType) =
        type.isByte() || type.isShort() || type.isInt() || type.isLong() || type.isFloat() || type.isDouble()

    // 박싱한 값의 equals라 같은 타입의 0만 같고, -0.0은 0.0과 다름.
    override fun alwaysEquals(value: IrExpression) = (value as? IrConst)?.value.let {
        it == 0.toByte() || it == 0.toShort() || it == 0 || it == 0L || it == 0f || it == 0.0
    }

    override fun IrBuilderWithScope.constant(type: IrType): IrExpression = when {
        type.isByte() -> IrConstImpl.byte(startOffset, endOffset, type, 0)
        type.isShort() -> IrConstImpl.short(startOffset, endOffset, type, 0)
        type.isInt() -> IrConstImpl.int(startOffset, endOffset, type, 0)
        type.isLong() -> IrConstImpl.long(startOffset, endOffset, type, 0)
        type.isFloat() -> IrConstImpl.float(startOffset, endOffset, type, 0f)
        else -> IrConstImpl.double(startOffset, endOffset, type, 0.0)
    }
}

/**
 * `?`를 붙여 선언한 타입(`String?`·`Int?`·`T?`)을 반환하면 `null`을 돌려줌.
 *
 * `?` 없이 선언한 타입 매개변수 `T`는 호출하는 쪽에서 널이 될 수 없는 타입일 수 있어 대상이 아님.
 */
data object NullReturn : ReturnOperator {
    override fun targets(type: IrType) = type.isMarkedNullable()

    // null을 as 또는 as?로 변환해도 정상적으로 끝났을 때의 값은 여전히 null임.
    override fun alwaysEquals(value: IrExpression): Boolean = when {
        value.isNullConst() || value.type.isNullableNothing() -> true
        value is IrTypeOperatorCall && (value.operator == IrTypeOperator.CAST || value.operator == IrTypeOperator.SAFE_CAST) ->
            alwaysEquals(value.argument)
        else -> false
    }

    override fun IrBuilderWithScope.constant(type: IrType): IrExpression = irNull(type)
}

/** 반환값 변이 연산자 모두. 같은 반환에 여럿이 걸리면 이 순서로 번호를 받음. */
val RETURN_OPERATORS: List<ReturnOperator> = listOf(TrueReturn, FalseReturn, ZeroReturn, NullReturn)

/**
 * [value]가 정상으로 끝나는 모든 길에서 [matches]인 식으로 끝나는지. 그렇다면 반환값을 그 상수로 바꿔도 결과가 같음.
 *
 * `Nothing` 타입 식(`throw`·`error()`·`TODO()`)은 끝나지 않아 따지지 않음. `if`·`when`은 모든 갈래를, `try`는 본문과
 * 모든 `catch`를 봄. `finally`는 값을 바꾸지 않음. 블록은 마지막 식을 봄. 그 밖의 식은 [matches]로 가름.
 * 예: `if (x > 0) true else error("neg")`는 `true`로만 끝나 TrueReturn이 같음. `if (c) true else false`는 아님.
 */
internal fun completesOnlyWith(value: IrExpression, matches: (IrExpression) -> Boolean): Boolean = when {
    value.type.isNothing() -> true
    // `else`가 없는 `when`은 어느 갈래도 타지 않고 끝날 수 있음.
    value is IrWhen -> value.branches.lastOrNull()?.let(::isElseBranch) == true &&
        value.branches.all { completesOnlyWith(it.result, matches) }
    value is IrTry -> completesOnlyWith(value.tryResult, matches) && value.catches.all { completesOnlyWith(it.result, matches) }
    // 펼친 inline 함수의 블록은 안쪽 `return`이 블록의 값이 되어 마지막 식만으로는 모름.
    value is IrContainerExpression && value !is IrReturnableBlock ->
        (value.statements.lastOrNull() as? IrExpression)?.let { completesOnlyWith(it, matches) } == true
    value is IrTypeOperatorCall && value.operator == IrTypeOperator.IMPLICIT_CAST -> completesOnlyWith(value.argument, matches)
    else -> matches(value)
}
