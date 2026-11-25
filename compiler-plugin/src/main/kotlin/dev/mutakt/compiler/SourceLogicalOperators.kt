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

    /**
     * 왼쪽 피연산자가 끝난 [start]와 오른쪽이 시작하는 [end] 사이에 쓴 이항 연산자의 자리. 괄호·공백·주석은 건너뜀.
     * `a.plus(b)`처럼 이름으로 부른 것은 이름 자리임. 처음 만난 것이 연산자가 아니면 null.
     */
    fun operatorOffset(start: Int, end: Int): Int? {
        val text = source ?: return null
        if (start < 0 || start >= end || end > text.length) return null
        val lexer = KotlinLexer()
        lexer.start(text, start, end)
        var named = false
        while (true) {
            val type = lexer.tokenType ?: return null
            when {
                type in KtTokens.WHITE_SPACE_OR_COMMENT_BIT_SET || type == KtTokens.RPAR || type == KtTokens.LPAR -> Unit
                named -> return lexer.tokenStart.takeIf { type == KtTokens.IDENTIFIER }
                type == KtTokens.DOT || type == KtTokens.SAFE_ACCESS -> named = true
                type in BINARY_OPERATORS -> return lexer.tokenStart
                else -> return null
            }
            lexer.advance()
        }
    }

    private companion object {
        val BINARY_OPERATORS = setOf(
            KtTokens.PLUS, KtTokens.MINUS, KtTokens.MUL, KtTokens.DIV, KtTokens.PERC,
            KtTokens.PLUSEQ, KtTokens.MINUSEQ, KtTokens.MULTEQ, KtTokens.DIVEQ, KtTokens.PERCEQ,
            KtTokens.LT, KtTokens.GT, KtTokens.LTEQ, KtTokens.GTEQ, KtTokens.EQEQ, KtTokens.EXCLEQ,
            KtTokens.ANDAND, KtTokens.OROR,
        )
    }
}
