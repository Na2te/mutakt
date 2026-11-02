package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

/**
 * 변이 연산자 하나. 호출 하나를 보고, 대상이면 그 호출을 바꾼 식을 만들어 줌.
 *
 * 연산자는 바꾼 식만 만듦. 피연산자를 한 번만 계산하게 하고 원래 식과 `if`로 묶는 일은 [MutationTransformer]가 맡음.
 */
interface MutationOperator {
    /** [call]이 이 연산자의 변이 대상인지 알려 줌. */
    fun targets(call: IrCall, builtIns: IrBuiltIns): Boolean

    /**
     * 대상인 [call]을 바꾼 식을 만듦.
     *
     * 피연산자는 [operand]로 읽음. 부를 때마다 새 식을 돌려줌. IR 노드 하나는 트리의 한 자리에만 있을 수 있어서
     * [call]의 인자를 그대로 쓰면 안 됨.
     */
    fun IrBuilderWithScope.mutate(call: IrCall, operand: (Int) -> IrExpression): IrExpression
}
