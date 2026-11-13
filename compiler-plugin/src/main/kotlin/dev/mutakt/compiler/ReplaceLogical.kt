package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isFalseConst
import org.jetbrains.kotlin.ir.util.isTrueConst

/**
 * `a && b` ↔ `a || b`.
 *
 * 다른 연산자와 달리 호출이 아니라 `when`이라 [MutationOperator]를 쓰지 않음. 바꾼 식은 [MutationTransformer]가 만듦.
 * `b`를 복사하지 않고 한 번만 두려고 `&&`는 `{ val t = a; if (t == isMutantActive(id)) t else b }`로, `||`는
 * `{ val t = a; if (t == isMutantActive(id)) b else t }`로 바꿈. 변이체가 꺼져 있으면 원래 연산자, 켜져 있으면 다른
 * 연산자처럼 `b`를 계산하거나 건너뜀. `a`는 언제나 먼저 한 번만 계산함.
 */
data object ReplaceLogical {
    /** 소스의 `&&`·`||`이면 왼쪽과 오른쪽 식. `&&`가 아니면 null. `||`면 [isOr]가 참. */
    class Operands(val left: IrExpression, val right: IrExpression, val isOr: Boolean)

    /**
     * [expression]이 `&&`나 `||`를 푼 모양이면 그 피연산자.
     *
     * `a && b`는 `when { a -> b; else -> false }`, `a || b`는 `when { a -> true; else -> b }`임. 모양이 다르면 null.
     */
    fun operands(expression: IrWhen): Operands? {
        if (!expression.type.isBoolean() || expression.branches.size != 2) return null
        val (first, second) = expression.branches
        if (!isElseBranch(second)) return null
        return when (expression.origin) {
            IrStatementOrigin.ANDAND ->
                if (second.result.isFalseConst()) Operands(first.condition, first.result, isOr = false) else null
            IrStatementOrigin.OROR ->
                if (first.result.isTrueConst()) Operands(first.condition, second.result, isOr = true) else null
            else -> null
        }
    }
}
