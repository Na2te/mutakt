package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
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
     * 정수형에서 오른쪽 상수 때문에 바꿔도 늘 같은 값을 내는지. `x + 0`↔`x - 0`, `x * 1`↔`x / 1`, `x * -1`↔`x / -1`은
     * 넘침(`Int.MIN_VALUE / -1`도 JVM에서 그대로 `Int.MIN_VALUE`)을 포함한 모든 입력에서 같은 값을 내고 `x`를 똑같이 한 번
     * 평가함. 이런 변이체는 어떤 테스트로도 잡을 수 없어 점수만 낮춤. 부동소수는 `-0.0 + 0.0`이 `0.0`이라 빼지 않음.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun alwaysSame(call: IrCall, builtIns: IrBuiltIns): Boolean {
        val owner = (call.symbol.owner.parent as? IrClass)?.symbol
        if (owner !in listOf(builtIns.byteClass, builtIns.shortClass, builtIns.intClass, builtIns.longClass)) return false
        val right = integerConstant(call.arguments[1]) ?: return false
        return when (call.symbol.owner.name.asString()) {
            "plus", "minus" -> right == 0L
            "times", "div" -> right == 1L || right == -1L
            else -> false
        }
    }

    /** 정수 상수의 값. Kotlin은 `-1`은 상수로 접지만 `-1L`은 `1L.unaryMinus()` 호출로 남김. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun integerConstant(expression: IrExpression?): Long? = when {
        expression is IrConst -> (expression.value as? Number)?.toLong()
        expression is IrCall && expression.symbol.owner.name.asString() == "unaryMinus" && expression.arguments.size == 1 ->
            integerConstant(expression.arguments[0])?.let { -it }
        else -> null
    }

    override fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression =
        irCall(checkNotNull(replacement(call, context.irBuiltIns))).apply {
            arguments[0] = operand(0)
            arguments[1] = operand(1)
        }
}
