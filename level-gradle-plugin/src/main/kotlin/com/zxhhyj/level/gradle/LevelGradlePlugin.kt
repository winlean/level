package com.zxhhyj.level.gradle

import org.gradle.api.Project
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.tasks.BaseKotlinCompile

class LevelGradlePlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) {
        target.extensions.create("level", LevelExtension::class.java)
        target.configurations.maybeCreate(LEVEL_RULE_CONFIGURATION).apply {
            isCanBeResolved = true
            isCanBeConsumed = false
            description = "External LevelRulePack JARs loaded into the level K2 compiler plugin."
            attributes { attrs ->
                attrs.attribute(Usage.USAGE_ATTRIBUTE, target.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                attrs.attribute(Category.CATEGORY_ATTRIBUTE, target.objects.named(Category::class.java, Category.LIBRARY))
                attrs.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, target.objects.named(LibraryElements::class.java, LibraryElements.JAR))
                attrs.attribute(
                    TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
                    target.objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM)
                )
            }
        }
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean = true

    override fun getCompilerPluginId(): String = PLUGIN_ID

    override fun getPluginArtifact(): SubpluginArtifact {
        val version = this::class.java.`package`?.implementationVersion ?: "0.1.0-SNAPSHOT"
        return SubpluginArtifact(
            groupId = "com.zxhhyj",
            artifactId = "level-core",
            version = version
        )
    }

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val ext = project.extensions.getByType(LevelExtension::class.java)
        val levelRuleConfig = project.configurations.getByName(LEVEL_RULE_CONFIGURATION)

        kotlinCompilation.compileTaskProvider.configure { task ->
            task.inputs.files(levelRuleConfig)
                .withPropertyName("levelRuleClasspath")
                .withPathSensitivity(PathSensitivity.RELATIVE)
            if (task is BaseKotlinCompile) {
                task.pluginClasspath.from(levelRuleConfig)
            } else {
                task.compilerOptions.freeCompilerArgs.addAll(
                    project.provider {
                        levelRuleConfig.files.map { jar -> "-Xplugin=${jar.absolutePath}" }
                    }
                )
            }
        }

        return project.provider {
            val options = mutableListOf<SubpluginOption>()
            options += SubpluginOption("explicitOnly", ext.explicitRulesOnly.get().toString())
            for ((ruleId, severity) in ext.ruleSeverities.get()) {
                options += SubpluginOption("rule", "$ruleId:${severity.name}")
            }
            for (inc in ext.includes.get()) {
                options += SubpluginOption("include", inc)
            }
            for (exc in ext.excludes.get()) {
                options += SubpluginOption("exclude", exc)
            }
            options
        }
    }

    companion object {
        const val PLUGIN_ID = "com.zxhhyj.level"
        const val LEVEL_RULE_CONFIGURATION = "levelRule"
    }
}
