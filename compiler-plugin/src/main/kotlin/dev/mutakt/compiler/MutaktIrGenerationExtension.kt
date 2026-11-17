package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import java.io.File

/**
 * 모듈 하나의 IR이 만들어진 직후 불려 변이체를 넣는 자리.
 *
 * IR은 컴파일러가 소스를 바이트코드로 바꾸기 전의 중간 트리임. 이 시점에는 아직 소스 파일에 적힌 코드만 있고
 * 널 검사·코루틴 상태 기계 같은 컴파일러 생성 코드가 붙기 전이라, 쓸모없는 변이체가 생기지 않음.
 *
 * @param catalog 변이체 목록을 쓸 파일. `null`이면 쓰지 않음.
 * @param module 변이체 번호 앞에 붙는 모듈 경로.
 * @param excludedRoots 이 디렉터리들 아래의 소스 파일은 변이하지 않음.
 * @param messages 컴파일러 출력. 너무 커서 변이하지 않은 코드를 여기에 경고로 알림.
 */
class MutaktIrGenerationExtension(
    private val catalog: File?,
    private val module: String = "",
    private val excludedRoots: List<File> = emptyList(),
    private val messages: MessageCollector,
) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val operators = listOf(NegateComparison, ConditionalBoundary, NegateEquality, ReplaceArithmetic, RemoveBooleanNegation, RemoveUnitCall)
        val scope = ScopeRecord()
        (operators.map { it.toString() } + ReplaceLogical.toString() + RETURN_OPERATORS.map { it.toString() })
            .forEach { scope.add("operator", name = it) }
        scope.add("kotlin", name = KotlinCompilerVersion.VERSION)
        val transformer = MutationTransformer(pluginContext, operators, module, excludedRoots, messages, scope)
        moduleFragment.transformChildrenVoid(transformer)
        catalog?.let {
            MutantCatalog.write(it, transformer.mutants)
            // 코드 생성 단계의 [OversizedMethodFallback]이 이 파일에 되돌림을 덧붙이므로 항상 새로 씀.
            scope.write(it.resolveSibling(SCOPE_FILE_NAME))
        }
    }
}
