package dev.mutakt.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

/** 컴파일러가 플러그인 옵션을 구분하는 ID. `-P plugin:dev.mutakt:<옵션>=<값>` 꼴로 쓰임. */
const val PLUGIN_ID = "dev.mutakt"

/** `enabled` 옵션 값. `true`일 때만 변이체를 넣음. */
val ENABLED_KEY = CompilerConfigurationKey<Boolean>("mutakt enabled")
/** `catalog` 옵션 값. 변이체 목록을 쓸 파일 경로이고, 없으면 목록을 쓰지 않음. */
/** `idBase` 옵션 값. 이 모듈의 변이체 번호가 시작하는 값이고, 없으면 0임. */
val ID_BASE_KEY = CompilerConfigurationKey<Long>("mutakt mutant id base")

val CATALOG_KEY = CompilerConfigurationKey<String>("mutakt catalog path")

/**
 * 컴파일러 명령줄의 플러그인 옵션을 읽어 [CompilerConfiguration]에 옮김.
 *
 * 컴파일러는 `META-INF/services`에 적힌 이 클래스를 찾아 만듦. 여기서 넣은 값은
 * [MutaktCompilerPluginRegistrar]가 꺼내 씀.
 */
class MutaktCommandLineProcessor : CommandLineProcessor {
    override val pluginId = PLUGIN_ID

    override val pluginOptions = listOf(
        CliOption("enabled", "true|false", "Insert mutants into the compiled code", required = false),
        CliOption("idBase", "<long>", "First mutant id of this module", required = false),
        CliOption("catalog", "<path>", "File that lists every inserted mutant", required = false),
    )

    override fun processOption(option: AbstractCliOption, value: String, configuration: CompilerConfiguration) {
        when (option.optionName) {
            "enabled" -> configuration.put(ENABLED_KEY, value.toBooleanStrict())
            "catalog" -> configuration.put(CATALOG_KEY, value)
            "idBase" -> configuration.put(ID_BASE_KEY, value.toLong())
            else -> error("Unknown mutakt option: ${option.optionName}")
        }
    }
}
