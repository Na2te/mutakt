package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irFalse
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irTrue
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isByte
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isNullableNothing
import org.jetbrains.kotlin.ir.types.isShort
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
    override fun alwaysEquals(value: IrExpression) = value.isNullConst() || value.type.isNullableNothing()
    override fun IrBuilderWithScope.constant(type: IrType): IrExpression = irNull(type)
}

/** 반환값 변이 연산자 모두. 같은 반환에 여럿이 걸리면 이 순서로 번호를 받음. */
val RETURN_OPERATORS: List<ReturnOperator> = listOf(TrueReturn, FalseReturn, ZeroReturn, NullReturn)
