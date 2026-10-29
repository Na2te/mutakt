package dev.mutakt.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

const val PLUGIN_ID = "dev.mutakt"

val ENABLED_KEY = CompilerConfigurationKey<Boolean>("mutakt enabled")

class MutaktCommandLineProcessor : CommandLineProcessor {
    override val pluginId = PLUGIN_ID

    override val pluginOptions = listOf(
        CliOption("enabled", "true|false", "Insert mutants into the compiled code", required = false),
    )

    override fun processOption(option: AbstractCliOption, value: String, configuration: CompilerConfiguration) {
        when (option.optionName) {
            "enabled" -> configuration.put(ENABLED_KEY, value.toBooleanStrict())
            else -> error("Unknown mutakt option: ${option.optionName}")
        }
    }
}
