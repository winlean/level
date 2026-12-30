package com.zxhhyj.level.gradle

import org.gradle.api.Action
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

abstract class LevelExtension @Inject constructor(objects: ObjectFactory) {

    /** 规则启用配置；默认全部关闭，只运行显式启用的规则。Rule enablement; everything is off by default and only explicitly enabled rules run. */
    val rules: LevelRulesExtension = objects.newInstance(LevelRulesExtension::class.java)

    /**
     * 要求当前 Kotlin 库模块启用严格的 `explicitApi()`，避免显式 API 约束退化为文本约定。
     * Require strict `explicitApi()` for the current Kotlin library module so explicit API rules are enforced by the build.
     */
    val requireExplicitApi: Property<Boolean> =
        objects.property(Boolean::class.java).convention(false)

    val includes: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    val excludes: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    /** 配置规则启用项。Configure rule enablement. */
    fun rules(action: Action<LevelRulesExtension>) {
        action.execute(rules)
    }

    fun include(vararg packagePrefixes: String) {
        includes.addAll(*packagePrefixes)
    }

    fun exclude(vararg packagePrefixes: String) {
        excludes.addAll(*packagePrefixes)
    }
}
