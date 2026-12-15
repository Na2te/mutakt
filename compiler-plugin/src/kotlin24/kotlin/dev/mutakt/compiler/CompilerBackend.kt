package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.jvm.extensions.descriptorOrigin
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.interpreter.IrInterpreter
import org.jetbrains.kotlin.ir.interpreter.checker.EvaluationMode
import org.jetbrains.kotlin.ir.interpreter.checker.IrInterpreterCheckerData
import org.jetbrains.kotlin.ir.interpreter.checker.IrInterpreterCommonChecker
import org.jetbrains.kotlin.resolve.jvm.diagnostics.JvmDeclarationOrigin
import org.jetbrains.kotlin.resolve.jvm.diagnostics.JvmDeclarationOriginKind

internal class BackendConstants(private val file: IrFile, builtIns: IrBuiltIns) {
    private val checker = IrInterpreterCommonChecker()
    private val data = IrInterpreterCheckerData(file, EvaluationMode.OnlyIntrinsicConst(), builtIns)
    private val interpreter by lazy { IrInterpreter(builtIns) }

    fun folds(expression: IrExpression) = expression.accept(checker, data)
    fun value(expression: IrExpression): IrConst? =
        if (folds(expression)) interpreter.interpret(expression, file) as? IrConst else null
}

/** Kotlin 2.4 OptimizationClassBuilder uses the descriptor origin passed by ClassGeneratorAdapter. */
internal fun mandatoryOptimizationsOnly(declaration: IrFunction?, name: String): Boolean {
    val origin = declaration?.descriptorOrigin ?: JvmDeclarationOrigin.NO_ORIGIN
    return origin.originKind == JvmDeclarationOriginKind.INLINE_VERSION_OF_SUSPEND_FUN
}
