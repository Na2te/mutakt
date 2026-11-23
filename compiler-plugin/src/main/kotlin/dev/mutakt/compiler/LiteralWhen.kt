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
import org.jetbrains.kotlin.ir.builders.irNotEquals
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irUnit
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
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
import org.jetbrains.kotlin.ir.types.isNullableString
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.types.isUInt
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid

/**
 * Kotlin's original switch finds the first matching key. A flipped match resumes at the next equal key,
 * which can share the same branch or select a later one. Every branch body is emitted once.
 */
internal class LiteralWhen private constructor(
    private val subject: IrValueDeclaration,
    private val choice: IrWhen,
    val casesByBranch: List<List<IrCall>>,
    val joinsByBranch: List<List<IrWhen>>,
    private val keyValues: List<Any?>,
) {
    val cases: List<IrCall> = casesByBranch.flatten()

    companion object {
        /**
         * @param rewritten the comparisons the transformer found the backend would rewrite; any other key rejects the `when`.
         * @param constant the constant value of a key the compiler can fold, or null.
         */
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun from(
            subject: IrValueDeclaration,
            choice: IrWhen,
            rewritten: Collection<IrExpression>,
            constant: (IrExpression) -> IrConst?,
            written: SourceLogicalOperators,
        ): LiteralWhen? {
            val type = subject.type
            val enumType = type.makeNotNull().getClass()?.takeIf { it.isEnumClass }
            val strings = type.isString() || type.isNullableString()
            if (enumType == null && !strings && !(type.isInt() || type.isUInt() || type.isChar())) return null
            val keys = mutableListOf<Any?>()
            val byBranch = mutableListOf<List<IrCall>>()
            val joinsByBranch = mutableListOf<List<IrWhen>>()
            for (branch in choice.branches.beforeDefault()) {
                val joins = mutableListOf<IrWhen>()
                val calls = caseComparisons(branch.condition, subject) { join ->
                    if (join in written) joins += join
                } ?: return null
                for (call in calls) {
                    if (call !in rewritten) return null
                    val operand = call.arguments[1] ?: return null
                    keys += when {
                        operand is IrGetEnumValue && enumType != null -> operand.symbol
                        else -> {
                            val literal = constant(operand) ?: return null
                            val value = literal.value
                            val supported = when (value) {
                                null -> type.isNullable()
                                is String -> strings
                                is Int -> type.isInt() || type.isUInt()
                                is Char -> type.isChar()
                                else -> false
                            }
                            if (!supported) return null
                            value
                        }
                    }
                }
                byBranch += calls
                joinsByBranch += joins
            }
            return if (byBranch.isEmpty()) null else LiteralWhen(subject, choice, byBranch, joinsByBranch, keys)
        }
    }

    /** @param ids one entry per key of [cases], null for a key that gets no mutant. */
    fun emit(builder: DeclarationIrBuilder, ids: List<Int?>, joins: Map<IrWhen, Int>, active: (Int) -> IrExpression): IrExpression = with(builder) {
        val int = context.irBuiltIns.intType
        val miss = cases.size
        val nextMatch = IntArray(miss) { miss }
        val nextByValue = mutableMapOf<Any?, Int>()
        for (i in keyValues.indices.reversed()) {
            nextMatch[i] = nextByValue.put(keyValues[i], i) ?: miss
        }
        val lessOrEqual = context.irBuiltIns.lessOrEqualFunByOperandType.getValue(context.irBuiltIns.intClass)
        fun atMost(left: IrExpression, right: IrExpression) = irCall(lessOrEqual).apply {
            arguments[0] = left
            arguments[1] = right
        }
        irBlock(resultType = choice.type) outer@{
            // Keep the backend's ordinary WHEN block shape, including eager enum ordinal/null handling.
            val tag = irTemporary(irBlock(origin = IrStatementOrigin.WHEN, resultType = int) {
                val key = irTemporary(irGet(subject), irType = subject.type)
                val labels = cases.mapIndexed { index, case ->
                    val test = case.deepCopyWithSymbols().apply { arguments[0] = irGet(key) }
                    irBranch(test, irInt(index))
                }
                +irWhen(int, labels + irElseBranch(irInt(miss))).apply { origin = IrStatementOrigin.WHEN }
            })
            if (joins.isNotEmpty()) {
                // A switch tag identifies the value even when several keys are equal. Reuse it at
                // each comparison and preserve the written OR tree. This emits one test per source
                // occurrence, including when every key occurs again after a long chain of joins.
                val indices = cases.withIndex().associate { (i, call) -> call to i }
                val boolean = context.irBuiltIns.booleanType
                val tests = object : IrElementTransformerVoid() {
                    override fun visitCall(expression: IrCall): IrExpression {
                        val i = indices.getValue(expression)
                        val matches = irEquals(irGet(tag), irInt(nextByValue.getValue(keyValues[i])))
                        return ids[i]?.let { irNotEquals(matches, active(it)) } ?: matches
                    }
                    override fun visitWhen(expression: IrWhen): IrExpression {
                        val id = joins[expression] ?: return super.visitWhen(expression)
                        expression.transformChildrenVoid()
                        val leftBranches = expression.branches.dropLast(1)
                        val left = if (leftBranches.size == 1) leftBranches.single().condition
                            else irWhen(boolean, leftBranches + irElseBranch(irFalse()))
                        return irBlock(resultType = boolean) {
                            val first = irTemporary(left)
                            +irIfThenElse(boolean, irEquals(irGet(first), active(id)), expression.branches.last().result, irGet(first))
                        }
                    }
                }
                choice.branches.beforeDefault().forEach { it.condition = it.condition.transform(tests, null) }
                +choice
                return@outer
            }
            +irBlock(origin = IrStatementOrigin.WHEN, resultType = choice.type) {
                val checks = buildList {
                    val lastGate = ids.indexOfLast { it != null }
                    // An earlier match wins. Flipping the first match resumes at its next occurrence.
                    for (index in 0..lastGate) {
                        val id = ids[index]
                        if (id != null) add(irBranch(active(id),
                            irIfThenElse(int, irEquals(irGet(tag), irInt(index)), irInt(nextMatch[index]), irInt(index))))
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
