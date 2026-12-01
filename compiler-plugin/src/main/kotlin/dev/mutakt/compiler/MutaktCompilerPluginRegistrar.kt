package dev.mutakt.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.jvm.extensions.ClassGeneratorExtension
import org.jetbrains.kotlin.codegen.extensions.ClassFileFactoryFinalizerExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import java.io.File

/**
 * 컴파일러 플러그인의 진입점. 컴파일러가 `META-INF/services`에서 찾아 만듦.
 *
 * `enabled=true`일 때만 IR 확장을 등록함. 등록하지 않으면 플러그인을 걸어도 컴파일 결과가 그대로임.
 */
class MutaktCompilerPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId = PLUGIN_ID

    // K2(새 컴파일러 프런트엔드)에서 돌 수 있다고 알림. false면 K2 컴파일러가 이 플러그인을 거부함.
    override val supportsK2 = true

    @OptIn(MessageCollectorAccess::class)
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        if (configuration.get(ENABLED_KEY) != true) return
        FirExtensionRegistrarAdapter.registerExtension(ExpressionSuppressionRegistrar)
        val catalog = configuration.get(CATALOG_KEY)?.let(::File)
        val excludedRoots = configuration.getList(EXCLUDED_ROOTS_KEY).map(::File)
        val module = configuration.get(MODULE_KEY) ?: ""
        val originals = configuration.getList(ORIGINAL_CLASSES_KEY).map(::File)
        // 목록 파일이 없어도 원본에서 되돌린 코드는 최종 출력과 대조해야 해서 마무리 훅을 둠.
        val finalizer = if (catalog != null || originals.isNotEmpty()) {
            MutationCatalogFinalizer(catalog, module, configuration.messageCollector)
        } else null
        if (finalizer != null) ClassFileFactoryFinalizerExtension.registerExtension(finalizer)
        IrGenerationExtension.registerExtension(
            MutaktIrGenerationExtension(finalizer, module, excludedRoots, configuration.messageCollector),
        )
        if (originals.isNotEmpty()) {
            ClassGeneratorExtension.registerExtension(OversizedMethodFallback(originals, finalizer, configuration.messageCollector))
        }
    }
}
