package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.ir.evaluation.evaluate
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression

internal class BackendConstants(private val file: IrFile, private val builtIns: IrBuiltIns) {
    // Match JVM ConstEvaluationLowering. Probing a source expression must not record incremental inputs.
    fun value(expression: IrExpression): IrConst? = evaluate(expression, file, builtIns, null, true) as? IrConst
    fun folds(expression: IrExpression) = value(expression) != null
}

/** Kotlin 2.5 OptimizationClassBuilder.newMethod checks the emitted JVM name. */
internal fun mandatoryOptimizationsOnly(declaration: IrFunction?, name: String) = name.endsWith("\$\$forInline")
