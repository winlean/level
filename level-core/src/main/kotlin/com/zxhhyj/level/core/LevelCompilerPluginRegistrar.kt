package com.zxhhyj.level.core

import com.zxhhyj.level.api.LevelRule
import com.zxhhyj.level.api.LevelRuleProvider
import com.zxhhyj.level.api.Severity
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.MessageCollectorAccess
import java.util.ServiceLoader

data class ConfiguredRule(
    val rule: LevelRule,
    val severity: Severity
)

@OptIn(ExperimentalCompilerApi::class, MessageCollectorAccess::class)
class LevelCompilerPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = LevelCommandLineProcessor.PLUGIN_ID

    override val supportsK2: Boolean = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val messageCollector = configuration.get(
            CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY,
            MessageCollector.NONE
        )
        val config = configuration.get(LevelConfigurationKeys.CONFIG_KEY) ?: LevelPluginConfig()
        val configuredRules = loadConfiguredRules(config, messageCollector)
        IrGenerationExtension.registerExtension(
            LevelIrExtension(configuredRules, config, messageCollector)
        )
    }

    private fun loadConfiguredRules(config: LevelPluginConfig, messageCollector: MessageCollector): List<ConfiguredRule> {
        val discovered = LinkedHashMap<String, LevelRule>()
        val loader = ServiceLoader.load(LevelRuleProvider::class.java, this::class.java.classLoader)
        for (provider in loader) {
            for (rule in provider.rules()) {
                discovered[rule.ref.id] = rule
            }
        }

        // Also support loading Kotlin object LevelRulePack instances directly by rule ID prefix
        for (ruleId in config.ruleSeverities.keys) {
            if (ruleId !in discovered) {
                val lastDot = ruleId.lastIndexOf('.')
                if (lastDot > 0) {
                    val packClassName = ruleId.substring(0, lastDot)
                    loadPackByClassName(packClassName)?.forEach { r ->
                        discovered.putIfAbsent(r.ref.id, r)
                    }
                }
            }
        }

        val result = mutableListOf<ConfiguredRule>()
        for ((id, rule) in discovered) {
            val override = config.ruleSeverities[id]
            val severity = when {
                override != null -> override
                config.explicitRulesOnly -> Severity.OFF
                else -> rule.ref.defaultSeverity
            }
            if (severity != Severity.OFF) {
                result += ConfiguredRule(rule, severity)
            }
        }
        for (ruleId in config.ruleSeverities.keys) {
            if (config.ruleSeverities[ruleId] != Severity.OFF && ruleId !in discovered) {
                messageCollector.report(
                    CompilerMessageSeverity.ERROR,
                    "Unknown level rule '$ruleId': no loaded rule pack declares this rule id."
                )
            }
        }
        return result
    }

    private fun loadPackByClassName(className: String): List<LevelRule>? {
        return runCatching {
            val cls = Class.forName(className, true, this::class.java.classLoader)
            val instance = runCatching { cls.getField("INSTANCE").get(null) }.getOrNull()
                ?: cls.getDeclaredConstructor().newInstance()
            (instance as? LevelRuleProvider)?.rules()
        }.getOrNull()
    }
}
