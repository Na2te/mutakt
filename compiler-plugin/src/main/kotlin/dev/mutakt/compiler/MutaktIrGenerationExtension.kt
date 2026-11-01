package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import java.io.File

/**
 * 모듈 하나의 IR이 만들어진 직후 불려 변이체를 넣는 자리.
 *
 * IR은 컴파일러가 소스를 바이트코드로 바꾸기 전의 중간 트리임. 이 시점에는 아직 사용자가 쓴 코드만 있고
 * 널 검사·코루틴 상태 기계 같은 컴파일러 생성 코드가 붙기 전이라, 쓸모없는 변이체가 생기지 않음.
 *
 * @param catalog 변이체 목록을 쓸 파일. `null`이면 쓰지 않음.
 * @param idBase 이 모듈의 첫 변이체 번호.
 */
class MutaktIrGenerationExtension(private val catalog: File?, private val idBase: Long = 0L) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val operators = listOf(NegateComparison, ConditionalBoundary, NegateEquality)
        val transformer = MutationTransformer(pluginContext, operators, idBase)
        moduleFragment.transformChildrenVoid(transformer)
        catalog?.let { MutantCatalog.write(it, transformer.mutants) }
    }
}
