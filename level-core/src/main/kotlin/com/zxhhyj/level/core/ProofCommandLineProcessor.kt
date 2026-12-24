package com.zxhhyj.level.core

import com.zxhhyj.level.api.Severity
import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

data class LevelPluginConfig(
    val ruleSeverities: Map<String, Severity> = emptyMap(),
    val explicitRulesOnly: Boolean = false,
    val includes: List<String> = emptyList(),
    val excludes: List<String> = emptyList()
)

object LevelConfigurationKeys {
    val CONFIG_KEY = CompilerConfigurationKey.create<LevelPluginConfig>("com.zxhhyj.level.config")
}

@OptIn(ExperimentalCompilerApi::class)
class LevelCommandLineProcessor : CommandLineProcessor {
    override val pluginId: String = PLUGIN_ID

    override val pluginOptions: Collection<AbstractCliOption> = listOf(
        CliOption(
            optionName = OPT_RULE,
            valueDescription = "<ruleId>:<OFF|WARN|ERROR>",
            description = "Configure severity for a rule ID",
            required = false,
            allowMultipleOccurrences = true
        ),
        CliOption(
            optionName = OPT_EXPLICIT_ONLY,
            valueDescription = "<true|false>",
            description = "Only execute rules explicitly configured via rule options",
            required = false,
            allowMultipleOccurrences = false
        ),
        CliOption(
            optionName = OPT_INCLUDE,
            valueDescription = "<package-prefix>",
            description = "Package/FQN prefix to include in verification",
            required = false,
            allowMultipleOccurrences = true
        ),
        CliOption(
            optionName = OPT_EXCLUDE,
            valueDescription = "<package-prefix>",
            description = "Package/FQN prefix to exclude from verification",
            required = false,
            allowMultipleOccurrences = true
        )
    )

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration
    ) {
        val current = configuration.get(LevelConfigurationKeys.CONFIG_KEY) ?: LevelPluginConfig()
        val updated = when (option.optionName) {
            OPT_RULE -> {
                val idx = value.lastIndexOf(':')
                require(idx > 0 && idx < value.length - 1) {
                    "Invalid level rule option '$value'. Expected '<ruleId>:<OFF|WARN|ERROR>'."
                }
                val ruleId = value.substring(0, idx)
                val sev = Severity.valueOf(value.substring(idx + 1).uppercase())
                current.copy(ruleSeverities = current.ruleSeverities + (ruleId to sev))
            }
            OPT_EXPLICIT_ONLY -> current.copy(explicitRulesOnly = value.toBooleanStrict())
            OPT_INCLUDE -> current.copy(includes = current.includes + value)
            OPT_EXCLUDE -> current.copy(excludes = current.excludes + value)
            else -> current
        }
        configuration.put(LevelConfigurationKeys.CONFIG_KEY, updated)
    }

    companion object {
        const val PLUGIN_ID = "com.zxhhyj.level"
        const val OPT_RULE = "rule"
        const val OPT_EXPLICIT_ONLY = "explicitOnly"
        const val OPT_INCLUDE = "include"
        const val OPT_EXCLUDE = "exclude"
    }
}
