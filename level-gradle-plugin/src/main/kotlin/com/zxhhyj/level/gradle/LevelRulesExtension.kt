package com.zxhhyj.level.gradle

import com.zxhhyj.level.api.RuleRef
import com.zxhhyj.level.api.Severity
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.MapProperty
import javax.inject.Inject

/**
 * `level { rules { ... } }` 规则级别配置。默认不加载、不启用任何规则，只有显式启用的规则才会运行。
 * Rule configuration for `level { rules { ... } }`. No rule is loaded or enabled by default; only explicitly enabled rules run.
 */
abstract class LevelRulesExtension @Inject constructor(objects: ObjectFactory) {

    /** 已配置的规则级别；未出现的规则保持 OFF。Configured rule severities; rules not listed remain OFF. */
    val severities: MapProperty<String, Severity> =
        objects.mapProperty(String::class.java, Severity::class.java).convention(emptyMap())

    /** 规则 ID 到规则包类名的映射，用于关联已导入的规则包。Maps rule IDs to rule pack class names for matching imported packs. */
    val packClassNames: MapProperty<String, String> =
        objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

    /** 按规则自身默认级别启用。Enable the rule with its own default severity. */
    fun enable(rule: RuleRef) {
        put(rule, rule.defaultSeverity)
    }

    /** 以指定级别启用规则。Enable the rule with the given severity. */
    fun enable(rule: RuleRef, severity: Severity) {
        put(rule, severity)
    }

    /** 以 ERROR 级别启用规则。Enable the rule at ERROR severity. */
    fun error(rule: RuleRef) {
        put(rule, Severity.ERROR)
    }

    /** 以 WARN 级别启用规则。Enable the rule at WARN severity. */
    fun warn(rule: RuleRef) {
        put(rule, Severity.WARN)
    }

    /** 关闭规则。Turn the rule off. */
    fun disable(rule: RuleRef) {
        put(rule, Severity.OFF)
    }

    /** 以指定级别配置规则。Configure the rule with the given severity. */
    fun rule(rule: RuleRef, severity: Severity) {
        put(rule, severity)
    }

    private fun put(rule: RuleRef, severity: Severity) {
        severities.put(rule.id, severity)
        packClassNames.put(rule.id, rule.packClassName ?: rule.id.substringBeforeLast('.'))
    }
}
