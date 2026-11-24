package dev.mutakt.compiler

import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

private val SUPPRESS_ID = ClassId(FqName("kotlin"), Name.identifier("Suppress"))

/**
 * [file]에서 `@Suppress("mutakt")`를 붙인 식·문장의 소스 범위. 선언에 붙인 것은 IR에 남아 [MutationTransformer]가 따로 봄.
 *
 * IR의 식에는 애너테이션이 없어서 IR을 만든 같은 파일의 FIR에서 읽음. 애너테이션이 붙는 대상은 Kotlin 문법을 따름. 문장 앞에
 * 붙이면 문장 전체에, 식 안에 붙이면 바로 뒤의 단항 식에만 붙음. `@Suppress("mutakt") a + b`는 `a`만 가리키므로
 * `@Suppress("mutakt") (a + b)`로 씀.
 */
internal fun suppressedExpressionRanges(file: IrFile): List<IntRange> {
    val fir = (file.metadata as? FirMetadataSource.File)?.fir ?: return emptyList()
    val ranges = mutableListOf<IntRange>()
    fir.accept(object : FirVisitorVoid() {
        override fun visitElement(element: FirElement) {
            if (element is FirStatement && element !is FirDeclaration && element.annotations.any(::suppressesMutakt)) {
                element.source?.let { ranges += it.startOffset until it.endOffset }
            }
            element.acceptChildren(this)
        }
    })
    return ranges
}

/** [annotation]이 이름 목록에 `"mutakt"`가 든 `kotlin.Suppress`인지. */
private fun suppressesMutakt(annotation: FirAnnotation): Boolean {
    val type = (annotation.annotationTypeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType
    if (type?.lookupTag?.classId != SUPPRESS_ID) return false
    var named = false
    annotation.acceptChildren(object : FirVisitorVoid() {
        override fun visitElement(element: FirElement) {
            if (element is FirLiteralExpression && element.value == "mutakt") named = true
            element.acceptChildren(this)
        }
    })
    return named
}
