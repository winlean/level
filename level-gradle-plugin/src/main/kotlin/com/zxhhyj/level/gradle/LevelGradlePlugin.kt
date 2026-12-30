package com.zxhhyj.level.gradle

import com.zxhhyj.level.api.Severity
import org.gradle.api.GradleException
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
import org.jetbrains.kotlin.gradle.dsl.ExplicitApiMode
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import java.io.File
import java.util.zip.ZipFile

class LevelGradlePlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) {
        target.extensions.create("level", LevelExtension::class.java)
        target.configurations.maybeCreate(LEVEL_IMPLEMENTATION_CONFIGURATION).apply {
            isCanBeResolved = true
            isCanBeConsumed = false
            description = "Level rule pack dependencies loaded into the level K2 compiler plugin."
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
        target.afterEvaluate {
            val ext = target.extensions.findByType(LevelExtension::class.java) ?: return@afterEvaluate
            if (!ext.requireExplicitApi.get()) return@afterEvaluate
            val kotlinPluginApplied = target.plugins.hasPlugin("org.jetbrains.kotlin.jvm") ||
                target.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform") ||
                target.plugins.hasPlugin("org.jetbrains.kotlin.android") ||
                target.plugins.hasPlugin("com.android.kotlin.multiplatform.library")
            if (!kotlinPluginApplied) return@afterEvaluate
            val kotlinExt = target.extensions.findByType(KotlinProjectExtension::class.java) ?: return@afterEvaluate
            if (kotlinExt.explicitApi != ExplicitApiMode.Strict) {
                throw GradleException(
                    "Level requireExplicitApi is enabled for ${target.path}, but kotlin { explicitApi() } is not configured in strict mode " +
                        "(current: ${kotlinExt.explicitApi}). Add explicitApi() or remove the level { requireExplicitApi.set(true) } opt-in."
                )
            }
        }
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean = true

    override fun getCompilerPluginId(): String = PLUGIN_ID

    override fun getPluginArtifact(): SubpluginArtifact {
        val version = this::class.java.`package`?.implementationVersion ?: FALLBACK_VERSION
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

        val enabledRules = project.provider {
            ext.rules.severities.get().filterValues { it != Severity.OFF }
        }
        val rulePackFiles = project.provider {
            project.resolveRulePackFiles(enabledRules.get(), ext.rules.packClassNames.get())
        }

        kotlinCompilation.compileTaskProvider.configure { task ->
            task.inputs.files(rulePackFiles)
                .withPropertyName("levelRuleClasspath")
                .withPathSensitivity(PathSensitivity.RELATIVE)
            if (task is BaseKotlinCompile) {
                task.pluginClasspath.from(rulePackFiles)
            } else {
                task.compilerOptions.freeCompilerArgs.addAll(
                    project.provider { rulePackFiles.get().map { jar -> "-Xplugin=${jar.absolutePath}" } }
                )
            }
        }

        return project.provider {
            val options = mutableListOf<SubpluginOption>()
            // 规则全部由显式配置驱动，未启用的规则即使已加载也不会运行。
            // Rules are driven solely by explicit configuration; loaded but disabled rules never run.
            options += SubpluginOption("explicitOnly", "true")
            for ((ruleId, severity) in enabledRules.get()) {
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

    private fun Project.resolveRulePackFiles(
        enabledRules: Map<String, Severity>,
        packClassNames: Map<String, String>
    ): Set<File> {
        if (enabledRules.isEmpty()) return emptySet()
        val files = configurations.getByName(LEVEL_IMPLEMENTATION_CONFIGURATION).files
        val rulePackJars = linkedSetOf<File>()
        val supportFiles = linkedSetOf<File>()
        for (file in files) {
            if (file.isFile && file.name.endsWith(".jar") && file.zipContains(LEVEL_RULE_PROVIDER_SERVICE)) {
                rulePackJars += file
            } else {
                supportFiles += file
            }
        }
        val requiredPacks = linkedSetOf<File>()
        for (ruleId in enabledRules.keys) {
            val packClassName = packClassNames[ruleId] ?: ruleId.substringBeforeLast('.')
            val classEntry = packClassName.replace('.', '/') + ".class"
            val packJar = rulePackJars.firstOrNull { it.zipContains(classEntry) }
                ?: throw GradleException(
                    "Level rule '$ruleId' is enabled for $path, but rule pack '$packClassName' is not imported. " +
                        "Add the rule pack to dependencies { levelImplementation(...) } or remove the rule."
                )
            requiredPacks += packJar
        }
        return requiredPacks + supportFiles
    }

    private fun File.zipContains(entryName: String): Boolean =
        runCatching { ZipFile(this).use { it.getEntry(entryName) != null } }.getOrDefault(false)

    companion object {
        const val PLUGIN_ID = "com.zxhhyj.level"
        const val LEVEL_IMPLEMENTATION_CONFIGURATION = "levelImplementation"
        private const val LEVEL_RULE_PROVIDER_SERVICE =
            "META-INF/services/com.zxhhyj.level.api.LevelRuleProvider"
        private const val FALLBACK_VERSION = "0.1.0-alpha.1"
    }
}
