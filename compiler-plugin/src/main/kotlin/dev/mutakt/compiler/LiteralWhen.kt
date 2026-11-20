package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irEquals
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
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.getClass
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.isElseBranch
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.isNullable

/** Distinct single-key cases. Negating a matched key falls through to the original default. */
internal class LiteralWhen private constructor(
    private val subject: IrVariable,
    private val choice: IrWhen,
    val cases: List<IrCall>,
) {
    companion object {
        @OptIn(UnsafeDuringIrConstructionAPI::class)
        fun from(subject: IrVariable, choice: IrWhen, rewritten: Collection<IrExpression>): LiteralWhen? {
            val type = subject.type
            if (type.isNullable()) return null
            if (!type.isInt()) {
                val enumClass = type.getClass() ?: return null
                if (!enumClass.isEnumClass || enumClass.origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB) return null
            }
            val keys = mutableSetOf<Any>()
            val cases = mutableListOf<IrCall>()
            for (branch in choice.branches) {
                if (isElseBranch(branch)) continue
                val call = branch.condition as? IrCall ?: return null
                if (call !in rewritten || call.origin != IrStatementOrigin.EQEQ ||
                    (call.arguments[0] as? IrGetValue)?.symbol != subject.symbol) return null
                val operand = call.arguments[1]
                val key = if (type.isInt()) (operand as? IrConst)?.value as? Int
                    else (operand as? IrGetEnumValue)?.symbol
                if (key == null || !keys.add(key)) return null
                cases += call
            }
            return if (cases.isEmpty()) null else LiteralWhen(subject, choice, cases)
        }
    }

    fun emit(builder: DeclarationIrBuilder, ids: List<Int?>, active: (Int) -> IrExpression): IrExpression = with(builder) {
        val int = context.irBuiltIns.intType
        val miss = cases.size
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
                val bodies = cases.indices.map { index ->
                    irBranch(irEquals(irGet(selected), irInt(index)), choice.branches[index].result)
                }
                val otherwise = choice.branches.lastOrNull()?.takeIf(::isElseBranch)?.result
                    ?: if (choice.type.isUnit()) irUnit() else irCall(context.irBuiltIns.noWhenBranchMatchedExceptionSymbol)
                +irWhen(choice.type, bodies + irElseBranch(otherwise)).apply { origin = IrStatementOrigin.WHEN }
            }
        }
    }
}
