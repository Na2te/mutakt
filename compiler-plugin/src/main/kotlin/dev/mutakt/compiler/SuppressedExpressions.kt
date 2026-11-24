package dev.mutakt.compiler

import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.com.intellij.lang.LighterASTNode
import org.jetbrains.kotlin.com.intellij.openapi.util.Ref
import org.jetbrains.kotlin.com.intellij.util.diff.FlyweightCapableTreeStructure
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.parsing.KotlinLightParser
import org.jetbrains.kotlin.text

/** `@Suppress("mutakt")`, `@kotlin.Suppress("x", "mutakt")`, 그리고 `@[…]` 묶음 안의 `Suppress("mutakt")`. */
private val SUPPRESS_ENTRY = Regex("""^@?(kotlin\s*\.\s*)?Suppress\s*\(""")

/**
 * [file]에서 `@Suppress("mutakt")`를 붙인 식·문장의 소스 범위. 선언에 붙인 것은 IR에 남아 [MutationTransformer]가 따로 봄.
 *
 * IR의 식에는 애너테이션이 없고, IR을 만들 때는 FIR의 함수 본문도 이미 비어 있음. 그래서 컴파일러가 읽은 것과 같은 소스를
 * 같은 Kotlin 파서로 다시 읽음. 애너테이션이 붙는 대상도 Kotlin을 그대로 따름. 한 줄을 따로 차지하면 다음 문장 전체에,
 * 뒤에 같은 줄로 이어지거나 식 안에 있으면 바로 뒤의 피연산자에만 붙음. `@Suppress("mutakt") a + b`는 `a`만 가리키므로
 * `@Suppress("mutakt") (a + b)`로 씀. 이름은 소스 그대로 비교하므로 `kotlin.Suppress`를 다른 이름으로 들여오면 보지 못함.
 */
internal fun suppressedExpressionRanges(file: IrFile): List<IntRange> {
    val text = (file.metadata as? FirMetadataSource.File)?.fir?.source?.text ?: return emptyList()
    if (!text.contains("\"mutakt\"")) return emptyList()
    val tree = KotlinLightParser.buildLightTree(text, null, null)
    val ranges = mutableListOf<IntRange>()
    fun visit(node: LighterASTNode) {
        val children = tree.childrenOf(node)
        if (node.tokenType == KtNodeTypes.ANNOTATED_EXPRESSION && children.any { tree.suppressesMutakt(it) }) {
            children.lastOrNull { it.tokenType !in ANNOTATION_PARTS && it.tokenType !in KtTokens.WHITESPACES && it.tokenType !in KtTokens.COMMENTS }
                ?.let { ranges += it.startOffset until it.endOffset }
        }
        children.forEach(::visit)
    }
    visit(tree.root)
    return ranges
}

private val ANNOTATION_PARTS = setOf(KtNodeTypes.ANNOTATION_ENTRY, KtNodeTypes.ANNOTATION)

private fun FlyweightCapableTreeStructure<LighterASTNode>.childrenOf(node: LighterASTNode): List<LighterASTNode> {
    val ref = Ref<Array<LighterASTNode?>>()
    val count = getChildren(node, ref)
    return (0 until count).mapNotNull { ref.get()[it] }
}

/** [node]가 이름 목록에 `"mutakt"`가 든 `Suppress` 항목이거나 그런 항목을 담은 `@[…]`인지. */
private fun FlyweightCapableTreeStructure<LighterASTNode>.suppressesMutakt(node: LighterASTNode): Boolean = when (node.tokenType) {
    KtNodeTypes.ANNOTATION_ENTRY -> toString(node).toString().let { SUPPRESS_ENTRY.containsMatchIn(it) && "\"mutakt\"" in it }
    KtNodeTypes.ANNOTATION -> childrenOf(node).any { suppressesMutakt(it) }
    else -> false
}
