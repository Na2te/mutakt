package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.util.functions

/** Signed primitive numeric arithmetic only; overload resolution must preserve the whole signature. */
data object ReplaceArithmetic : MutationOperator {
    private val replacements = mapOf("plus" to "minus", "minus" to "plus", "times" to "div", "div" to "times", "rem" to "times")

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun replacement(call: IrCall, builtIns: IrBuiltIns) = run {
        val function = call.symbol.owner
        val name = replacements[function.name.asString()] ?: return@run null
        val owner = function.parent as? IrClass ?: return@run null
        val numericClasses = listOf(builtIns.byteClass, builtIns.shortClass, builtIns.intClass,
            builtIns.longClass, builtIns.floatClass, builtIns.doubleClass)
        if (owner.symbol !in numericClasses || function.parameters.size != 2 || call.arguments.any { it == null }) return@run null
        owner.functions.singleOrNull { candidate ->
            candidate.name.asString() == name && candidate.returnType == function.returnType &&
                candidate.parameters.map { it.type } == function.parameters.map { it.type }
        }?.symbol
    }

    override fun targets(call: IrCall, builtIns: IrBuiltIns) = replacement(call, builtIns) != null && !alwaysSame(call, builtIns)

    /**
     * 오른쪽 상수 때문에 바꿔도 늘 같은 값을 내는지. 이런 변이체는 어떤 테스트로도 잡을 수 없어 점수만 낮춤.
     *
     * - 두 피연산자가 정수형이면 `x + 0`↔`x - 0`, `x * 1`↔`x / 1`, `x * -1`↔`x / -1`. 넘침(`Int.MIN_VALUE / -1`도 JVM에서
     *   그대로 `Int.MIN_VALUE`)을 포함한 모든 입력에서 같고 `x`를 똑같이 한 번 평가함.
     * - 한쪽이라도 부동소수(`Float`·`Double`)이면 `* 1`↔`/ 1`, `* -1`↔`/ -1`. IEEE 754에서 둘 다 정확히 `x`·`-x`라
     *   `-0.0`·무한대·NaN·비정규수도 같음.
     * - 왼쪽이 정수형이고 오른쪽이 부동소수 `± 0.0`이면 `x + 0.0`↔`x - 0.0`(`Byte + 0.0` 등). 정수를 바꾼 부동소수는
     *   `-0.0`·NaN이 아니라 둘 다 비트까지 같은 그 값임. 왼쪽이 부동소수면 `-0.0 + 0.0`은 `0.0`, `-0.0 - 0.0`은 `-0.0`이라
     *   빼지 않음.
     *
     * 상수는 값이 정확히 0·±1일 때만 셈. `n + 0.5`·`price * 1.1`·`n * -1.5f`는 대상임.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun alwaysSame(call: IrCall, builtIns: IrBuiltIns): Boolean {
        val function = call.symbol.owner
        val floatingLeft = function.parameters[0].type.let { it.isFloat() || it.isDouble() }
        val right = numericConstant(call.arguments[1]) ?: return false
        return when (function.name.asString()) {
            "plus", "minus" -> !floatingLeft && right == 0.0
            "times", "div" -> right == 1.0 || right == -1.0
            else -> false
        }
    }

    /**
     * 수 상수의 값. 정수 상수도 `Double`로 바꿔 셈. 0·±1과 같은지만 보므로 큰 `Long`이 반올림돼도 결과가 같음.
     * Kotlin은 `-1`은 상수로 접지만 `-1L`은 `1L.unaryMinus()` 호출로 남김.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun numericConstant(expression: IrExpression?): Double? = when {
        expression is IrConst -> (expression.value as? Number)?.toDouble()
        expression is IrCall && expression.symbol.owner.name.asString() == "unaryMinus" && expression.arguments.size == 1 ->
            numericConstant(expression.arguments[0])?.let { -it }
        else -> null
    }

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression =
        irCall(checkNotNull(replacement(call, context.irBuiltIns))).apply {
            arguments[0] = operand(0)
            arguments[1] = operand(1)
        }
}
