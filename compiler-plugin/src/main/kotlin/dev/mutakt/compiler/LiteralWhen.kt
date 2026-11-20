package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irFalse
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irUnit
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.types.isChar
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.isNullable

/**
 * Distinct single-key cases, alone or comma-joined in one branch. Negating a matched key falls through to the original default.
 *
 * [casesByBranch] lists the key comparisons of each non-else branch in source order; [cases] is the same list flattened.
 * Every key is tagged on its own and the branch body is emitted once, so keys of one branch share it.
 */
internal class LiteralWhen private constructor(
    private val subject: IrVariable,
    private val choice: IrWhen,
    val casesByBranch: List<List<IrCall>>,
    val joinsByBranch: List<List<LogicalJoin>>,
) {
    val cases: List<IrCall> = casesByBranch.flatten()
    class LogicalJoin(val source: IrWhen, val keys: IntRange)

    companion object {
        private val NULL_KEY = Any()

        /**
         * @param rewritten the comparisons the transformer found the backend would rewrite; any other key rejects the `when`.
         * @param constant the constant value of a key the compiler can fold, or null.
         */
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun from(
            subject: IrVariable,
            choice: IrWhen,
            rewritten: Collection<IrExpression>,
            constant: (IrExpression) -> IrConst?,
            written: SourceLogicalOperators,
        ): LiteralWhen? {
            val type = subject.type
            val enumType = type.makeNotNull().getClass()?.takeIf { it.isEnumClass }
            if (enumType != null) {
                if (enumType.origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB) return null
            } else if (type.isNullable() || !(type.isInt() || type.isChar())) {
                return null
            }
            val keys = mutableSetOf<Any>()
            val byBranch = mutableListOf<List<IrCall>>()
            val joinsByBranch = mutableListOf<List<LogicalJoin>>()
            for (branch in choice.branches) {
                if (isElseBranch(branch)) continue
                val firstKey = keys.size
                val joins = mutableListOf<LogicalJoin>()
                val calls = caseComparisons(branch.condition, subject) { join, range ->
                    if (join in written && ReplaceLogical.operands(join) != null) {
                        joins += LogicalJoin(join, (firstKey + range.first)..(firstKey + range.last))
                    }
                } ?: return null
                for (call in calls) {
                    if (call !in rewritten) return null
                    val operand = call.arguments[1] ?: return null
                    val key: Any? = when {
                        enumType != null -> when {
                            operand is IrGetEnumValue -> operand.symbol
                            operand is IrConst && operand.value == null && type.isNullable() -> NULL_KEY
                            else -> null
                        }
                        else -> {
                            val value = constant(operand)?.value
                            if (type.isInt()) value as? Int else value as? Char
                        }
                    }
                    if (key == null || !keys.add(key)) return null
                }
                byBranch += calls
                joinsByBranch += joins
            }
            return if (byBranch.isEmpty()) null else LiteralWhen(subject, choice, byBranch, joinsByBranch)
        }
    }

    /** @param ids one entry per key of [cases], null for a key that gets no mutant. */
    fun emit(builder: DeclarationIrBuilder, ids: List<Int?>, joins: Map<Int, IntRange>, active: (Int) -> IrExpression): IrExpression = with(builder) {
        val int = context.irBuiltIns.intType
        val boolean = context.irBuiltIns.booleanType
        val miss = cases.size
        val lessOrEqual = context.irBuiltIns.lessOrEqualFunByOperandType.getValue(context.irBuiltIns.intClass)
        fun atMost(left: IrExpression, right: IrExpression) = irCall(lessOrEqual).apply {
            arguments[0] = left
            arguments[1] = right
        }
        irBlock(resultType = choice.type) {
            +subject
            // Keep the backend's ordinary WHEN block shape, including eager enum ordinal/null handling.
            val tag = irTemporary(irBlock(origin = IrStatementOrigin.WHEN, resultType = int) {
                val key = irTemporary(irGet(subject), irType = subject.type)
                val labels = cases.mapIndexed { index, case ->
                    val test = case.deepCopyWithSymbols().apply { arguments[0] = irGet(key) }
                    irBranch(test, irInt(index))
                }
                +irWhen(int, labels + irElseBranch(irInt(miss))).apply { origin = IrStatementOrigin.WHEN }
            })
            +irBlock(origin = IrStatementOrigin.WHEN, resultType = choice.type) {
                val checks = buildList {
                    // Distinct keys on the two sides of a written || cannot both match.
                    for ((id, keys) in joins) {
                        val aboveStart = atMost(irInt(keys.first), irGet(tag))
                        val belowEnd = atMost(irGet(tag), irInt(keys.last))
                        val inGroup = irIfThenElse(boolean, aboveStart, belowEnd, irFalse())
                        add(irBranch(active(id), irIfThenElse(int, inGroup, irInt(miss), irGet(tag))))
                    }
                    val lastGate = ids.indexOfLast { it != null }
                    // An earlier match wins. Flipping the matching key falls through every later distinct key.
                    for (index in 0..lastGate) {
                        val id = ids[index]
                        if (id != null) add(irBranch(active(id),
                            irIfThenElse(int, irEquals(irGet(tag), irInt(index)), irInt(miss), irInt(index))))
                        if (index < lastGate) add(irBranch(irEquals(irGet(tag), irInt(index)), irGet(tag)))
                    }
                    add(irElseBranch(irGet(tag)))
                }
                val selected = irTemporary(irWhen(int, checks))
                var end = 0
                val bodies = casesByBranch.mapIndexed { branchIndex, calls ->
                    end += calls.size
                    // Tags are consecutive. Earlier arms already handled every tag below this group's first.
                    val last = irInt(end - 1)
                    val condition = if (calls.size == 1) irEquals(irGet(selected), last) else atMost(irGet(selected), last)
                    irBranch(condition, choice.branches[branchIndex].result)
                }
                val otherwise = choice.branches.lastOrNull()?.takeIf(::isElseBranch)?.result
                    ?: if (choice.type.isUnit()) irUnit() else irCall(context.irBuiltIns.noWhenBranchMatchedExceptionSymbol)
                +irWhen(choice.type, bodies + irElseBranch(otherwise)).apply { origin = IrStatementOrigin.WHEN }
            }
        }
    }
}
