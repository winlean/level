package com.zxhhyj.level.gradle

import com.zxhhyj.level.api.RuleRef
import com.zxhhyj.level.api.Severity
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

abstract class LevelExtension @Inject constructor(objects: ObjectFactory) {

    val ruleSeverities: MapProperty<String, Severity> =
        objects.mapProperty(String::class.java, Severity::class.java).convention(emptyMap())

    val explicitRulesOnly: Property<Boolean> =
        objects.property(Boolean::class.java).convention(false)

    val includes: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    val excludes: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    fun enable(rule: RuleRef, severity: Severity = rule.defaultSeverity) {
        ruleSeverities.put(rule.id, severity)
    }

    fun disable(rule: RuleRef) {
        ruleSeverities.put(rule.id, Severity.OFF)
    }

    fun rule(rule: RuleRef, severity: Severity) {
        ruleSeverities.put(rule.id, severity)
    }

    fun include(vararg packagePrefixes: String) {
        includes.addAll(*packagePrefixes)
    }

    fun exclude(vararg packagePrefixes: String) {
        excludes.addAll(*packagePrefixes)
    }
}
