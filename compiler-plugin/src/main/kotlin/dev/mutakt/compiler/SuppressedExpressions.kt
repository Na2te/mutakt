package dev.mutakt.compiler

import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirAnnotationCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.unwrapVarargValue
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.toAnnotationClassIdSafe
import org.jetbrains.kotlin.fir.expressions.FirAnnotationCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.util.getChildren

private object SuppressedRangesKey : FirDeclarationDataKey()
private var FirFile.suppressedRanges: MutableSet<IntRange>? by FirDeclarationDataRegistry.data(SuppressedRangesKey)

/** 식의 애너테이션은 IR에 남지 않으므로 FIR에서 인수를 해석한 뒤 파일에 적용 범위를 기록함. */
internal object ExpressionSuppressionRegistrar : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +::SuppressionCheckers
    }
}

private class SuppressionCheckers(session: FirSession) : FirAdditionalCheckersExtension(session) {
    override val expressionCheckers = object : ExpressionCheckers() {
        override val annotationCallCheckers = setOf(ExpressionSuppressionChecker)
    }
}

private object ExpressionSuppressionChecker : FirAnnotationCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    @OptIn(SymbolInternals::class)
    override fun check(expression: FirAnnotationCall) {
        if (expression.toAnnotationClassIdSafe(context.session) != StandardClassIds.Annotations.Suppress) return
        val names = expression.findArgumentByName(StandardClassIds.Annotations.ParameterNames.suppressNames) ?: return
        if (names.unwrapVarargValue().none { (it as? FirLiteralExpression)?.value == "mutakt" }) return
        val range = expression.source?.annotatedExpressionRange() ?: return
        val file = context.containingFileSymbol?.fir ?: return
        val ranges = file.suppressedRanges ?: mutableSetOf<IntRange>().also { file.suppressedRanges = it }
        ranges.add(range)
    }
}

/** 애너테이션 뒤의 피연산자 범위는 괄호를 포함함. `@[…]`는 항목을 감싸는 노드가 하나 더 있음. */
private fun KtSourceElement.annotatedExpressionRange(): IntRange? {
    val tree = treeStructure
    val parent = tree.getParent(lighterASTNode) ?: return null
    val expression = if (parent.tokenType == KtNodeTypes.ANNOTATION) tree.getParent(parent) else parent
    if (expression?.tokenType != KtNodeTypes.ANNOTATED_EXPRESSION) return null
    val operand = expression.getChildren(tree).lastOrNull {
        it.tokenType != KtNodeTypes.ANNOTATION_ENTRY && it.tokenType != KtNodeTypes.ANNOTATION &&
            it.tokenType !in KtTokens.WHITE_SPACE_OR_COMMENT_BIT_SET
    } ?: return null
    return tree.getStartOffset(operand) until tree.getEndOffset(operand)
}

internal fun suppressedExpressionRanges(file: IrFile): Set<IntRange> =
    (file.metadata as? FirMetadataSource.File)?.fir?.suppressedRanges.orEmpty()
