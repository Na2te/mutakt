package dev.mutakt.compiler

import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.text

/** Check the original token between the operands. Commas, guard keywords and comments can share their IR shape. */
internal class SourceLogicalOperators(file: IrFile) {
    private val source by lazy(LazyThreadSafetyMode.NONE) {
        (file.metadata as? FirMetadataSource.File)?.fir?.source?.text
    }

    operator fun contains(expression: IrWhen): Boolean {
        val operands = ReplaceLogical.operands(expression) ?: return false
        val start = operands.left.endOffset
        val end = operands.right.startOffset
        if (start < 0 || start >= end || end > expression.endOffset) return false
        val text = source ?: return false
        if (end > text.length) return false
        val token = if (operands.isOr) KtTokens.OROR else KtTokens.ANDAND
        val lexer = KotlinLexer()
        lexer.start(text, start, end)
        while (lexer.tokenType != null) {
            if (lexer.tokenType == token) return true
            lexer.advance()
        }
        return false
    }
}
