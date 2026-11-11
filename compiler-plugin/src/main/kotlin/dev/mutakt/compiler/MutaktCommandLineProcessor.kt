package dev.mutakt.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey
import java.net.URLDecoder

/** 컴파일러가 플러그인 옵션을 구분하는 ID. `-P plugin:dev.mutakt:<옵션>=<값>` 꼴로 쓰임. */
const val PLUGIN_ID = "dev.mutakt"

/** `enabled` 옵션 값. `true`일 때만 변이체를 넣음. */
val ENABLED_KEY = CompilerConfigurationKey<Boolean>("mutakt enabled")
/** `catalog` 옵션 값. 변이체 목록을 쓸 파일 경로이고, 없으면 목록을 쓰지 않음. */
/** `module` 옵션 값을 [asciiModulePath]로 바꾼 것. 변이체 번호 앞에 붙고 없으면 빈 문자열임. */
val MODULE_KEY = CompilerConfigurationKey<String>("mutakt module path")

val CATALOG_KEY = CompilerConfigurationKey<String>("mutakt catalog path")

/** `exclude` 옵션 값. 이 디렉터리들 아래의 소스 파일은 변이하지 않음. */
val EXCLUDED_ROOTS_KEY = CompilerConfigurationKey<List<String>>("mutakt excluded roots")
val ORIGINAL_CLASSES_KEY = CompilerConfigurationKey<List<String>>("mutakt original class directories")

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
        CliOption("module", "<path>", "Path of this module, the first part of its mutant ids", required = false),
        CliOption("catalog", "<path>", "File that lists every inserted mutant", required = false),
        CliOption("exclude", "<dir>", "Directory whose sources are not mutated", required = false, allowMultipleOccurrences = true),
        CliOption("original-classes", "<dir>", "Original bytecode for oversized method fallback", required = false, allowMultipleOccurrences = true),
    )

    override fun processOption(option: AbstractCliOption, value: String, configuration: CompilerConfiguration) {
        when (option.optionName) {
            "enabled" -> configuration.put(ENABLED_KEY, value.toBooleanStrict())
            "catalog" -> configuration.put(CATALOG_KEY, decodeOptionValue(value))
            "module" -> configuration.put(MODULE_KEY, asciiModulePath(decodeOptionValue(value)))
            "exclude" -> configuration.appendList(EXCLUDED_ROOTS_KEY, decodeOptionValue(value))
            "original-classes" -> configuration.appendList(ORIGINAL_CLASSES_KEY, decodeOptionValue(value))
            else -> error("Unknown mutakt option: ${option.optionName}")
        }
    }
}

/** Gradle 플러그인이 URL 인코딩해 넘긴 옵션 값을 되돌림. 컴파일러가 `-P` 값을 쉼표에서 나눠서 경로는 인코딩해 받음. */
private fun decodeOptionValue(value: String): String = URLDecoder.decode(value, Charsets.UTF_8)

/**
 * 모듈 경로를 변이체 번호에 넣을 꼴로 바꿈. 인쇄 가능한 ASCII는 그대로 두고 나머지 글자와 `%`는 `%`와 UTF-16 코드
 * 네 자리로 바꿈(`é`는 `%00E9`).
 *
 * 러너는 번호를 테스트 JVM의 명령줄로 넘김. Windows의 `java`는 명령줄을 시스템 코드 페이지로 읽어 거기 없는 글자를
 * `?` 등으로 바꿈. 그러면 켠 번호와 맞는 변이 지점이 없어 모든 변이체가 놓친 것으로 판정됨. `%`까지 바꿔야
 * `:café`와 `:caf%00E9`가 같은 번호가 되지 않음.
 */
private fun asciiModulePath(path: String): String = buildString {
    for (char in path) {
        if (char in ' '..'~' && char != '%') append(char) else append('%').append("%04X".format(char.code))
    }
}
