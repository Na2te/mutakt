package dev.mutakt.compiler

import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.com.intellij.lang.LighterASTNode
import org.jetbrains.kotlin.com.intellij.openapi.util.Ref
import org.jetbrains.kotlin.com.intellij.util.diff.FlyweightCapableTreeStructure
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.parsing.KotlinLightParser
import org.jetbrains.kotlin.text

private val SUPPRESS = Name.identifier("Suppress")
private val KOTLIN_SUPPRESS = "kotlin.Suppress"

/**
 * [file]에서 `@Suppress("mutakt")`를 붙인 식·문장의 소스 범위. 선언에 붙인 것은 IR에 남아 [MutationTransformer]가 따로 봄.
 *
 * IR의 식에는 애너테이션이 없고, IR을 만들 때는 FIR의 함수 본문도 이미 비어 있음. 그래서 컴파일러가 읽은 것과 같은 소스를
 * 같은 Kotlin 파서로 다시 읽음. 애너테이션이 붙는 대상도 Kotlin을 그대로 따름. 한 줄을 따로 차지하면 다음 문장 전체에,
 * 뒤에 같은 줄로 이어지거나 식 안에 있으면 바로 뒤의 피연산자에만 붙음. `@Suppress("mutakt") a + b`는 `a`만 가리키므로
 * `@Suppress("mutakt") (a + b)`로 씀.
 *
 * 이름은 Kotlin의 우선순위대로 풂: 명시적 import(별칭 포함) → 같은 패키지 → `*` import → 기본 `kotlin.*`. 같은 패키지나 `*`
 * import에 `Suppress` 클래스가 있는지는 [classExists]로 확인함. `kotlin.Suppress`가 아닌 것으로 풀리는 이름은 보지 않음.
 */
internal fun suppressedExpressionRanges(file: IrFile, classExists: (ClassId) -> Boolean): List<IntRange> {
    val text = (file.metadata as? FirMetadataSource.File)?.fir?.source?.text ?: return emptyList()
    if (!text.contains("\"mutakt\"")) return emptyList()
    val tree = KotlinLightParser.buildLightTree(text, null, null)
    val names = suppressNames(tree, file.packageFqName, classExists)
    val ranges = mutableListOf<IntRange>()
    fun visit(node: LighterASTNode) {
        val children = tree.childrenOf(node)
        if (node.tokenType == KtNodeTypes.ANNOTATED_EXPRESSION && children.any { tree.suppressesMutakt(it, names) }) {
            children.lastOrNull { it.tokenType !in ANNOTATION_PARTS && it.tokenType !in KtTokens.WHITESPACES && it.tokenType !in KtTokens.COMMENTS }
                ?.let { ranges += it.startOffset until it.endOffset }
        }
        children.forEach(::visit)
    }
    visit(tree.root)
    return ranges
}

/** 이 파일에서 `kotlin.Suppress`를 가리키는 애너테이션 이름. 공백과 백틱은 뺀 소스 표기로 비교함. */
private fun suppressNames(
    tree: FlyweightCapableTreeStructure<LighterASTNode>, pkg: FqName, classExists: (ClassId) -> Boolean,
): Set<String> {
    val imports = mutableListOf<List<String>>()
    fun collect(node: LighterASTNode) {
        if (node.tokenType == KtNodeTypes.IMPORT_DIRECTIVE) {
            imports += tree.toString(node).toString().replace("`", "").trim().split(Regex("\\s+"))
        } else {
            tree.childrenOf(node).forEach(::collect)
        }
    }
    collect(tree.root)
    val names = mutableSetOf(KOTLIN_SUPPRESS)
    var explicit: String? = null
    val starPackages = mutableListOf<String>()
    for (parts in imports) {
        val path = parts.getOrNull(1) ?: continue
        val alias = if (parts.getOrNull(2) == "as") parts.getOrNull(3) else null
        if (path.endsWith(".*")) {
            starPackages += path.removeSuffix(".*")
            continue
        }
        val visible = alias ?: path.substringAfterLast('.')
        if (path == KOTLIN_SUPPRESS) names += visible
        if (visible == SUPPRESS.asString()) explicit = path
    }
    val plain = when {
        explicit != null -> explicit == KOTLIN_SUPPRESS
        pkg.asString() != "kotlin" && classExists(ClassId(pkg, SUPPRESS)) -> false
        starPackages.any { it != "kotlin" && classExists(ClassId(FqName(it), SUPPRESS)) } -> false
        else -> true
    }
    if (plain) names += SUPPRESS.asString()
    return names
}

private val ANNOTATION_PARTS = setOf(KtNodeTypes.ANNOTATION_ENTRY, KtNodeTypes.ANNOTATION)

private fun FlyweightCapableTreeStructure<LighterASTNode>.childrenOf(node: LighterASTNode): List<LighterASTNode> {
    val ref = Ref<Array<LighterASTNode?>>()
    val count = getChildren(node, ref)
    return (0 until count).mapNotNull { ref.get()[it] }
}

/** [node]가 이름 목록에 `"mutakt"`가 든 [names]의 애너테이션 항목이거나 그런 항목을 담은 `@[…]`인지. */
private fun FlyweightCapableTreeStructure<LighterASTNode>.suppressesMutakt(node: LighterASTNode, names: Set<String>): Boolean =
    when (node.tokenType) {
        KtNodeTypes.ANNOTATION_ENTRY -> {
            val entry = toString(node).toString()
            val name = entry.removePrefix("@").substringBefore('(').replace(Regex("\\s|`"), "")
            name in names && entry.contains('(') && "\"mutakt\"" in entry.substringAfter('(')
        }
        KtNodeTypes.ANNOTATION -> childrenOf(node).any { suppressesMutakt(it, names) }
        else -> false
    }
