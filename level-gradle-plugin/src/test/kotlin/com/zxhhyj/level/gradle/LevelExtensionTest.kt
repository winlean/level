package com.zxhhyj.level.gradle

import com.zxhhyj.level.api.RuleRef
import com.zxhhyj.level.api.Severity
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LevelExtensionTest {

    @Test
    fun `extension records enabled rule severities and package filters`() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply(LevelGradlePlugin::class.java)
        val ext = project.extensions.getByType(LevelExtension::class.java)
        val rule = RuleRef("demo.SampleRules.noDivByZero", packClassName = "demo.SampleRules", defaultSeverity = Severity.ERROR)

        assertTrue(ext.rules.severities.get().isEmpty())

        ext.rules.enable(rule)
        assertEquals(mapOf(rule.id to Severity.ERROR), ext.rules.severities.get())
        assertEquals(mapOf(rule.id to "demo.SampleRules"), ext.rules.packClassNames.get())

        ext.rules.warn(rule)
        assertEquals(Severity.WARN, ext.rules.severities.get()[rule.id])

        ext.rules.error(rule)
        assertEquals(Severity.ERROR, ext.rules.severities.get()[rule.id])

        ext.rules.rule(rule, Severity.WARN)
        assertEquals(Severity.WARN, ext.rules.severities.get()[rule.id])

        ext.rules.disable(rule)
        assertEquals(Severity.OFF, ext.rules.severities.get()[rule.id])

        val ruleId = "com.example.rules.MyRules.noSystemExit"
        ext.rules.rule(ruleId, Severity.ERROR)
        assertEquals(Severity.ERROR, ext.rules.severities.get()[ruleId])
        assertEquals("com.example.rules.MyRules", ext.rules.packClassNames.get()[ruleId])

        ext.rules.warn(ruleId)
        assertEquals(Severity.WARN, ext.rules.severities.get()[ruleId])

        ext.rules.disable(ruleId)
        assertEquals(Severity.OFF, ext.rules.severities.get()[ruleId])

        ext.rules.enable(ruleId)
        assertEquals(Severity.ERROR, ext.rules.severities.get()[ruleId])

        ext.rules.enable(ruleId, Severity.WARN)
        assertEquals(Severity.WARN, ext.rules.severities.get()[ruleId])

        ext.include("com.example.core", "com.example.shared")
        ext.exclude("com.example.generated")
        assertEquals(listOf("com.example.core", "com.example.shared"), ext.includes.get())
        assertEquals(listOf("com.example.generated"), ext.excludes.get())

        assertFalse(ext.requireExplicitApi.get())
        val levelImplementation = project.configurations.findByName(LevelGradlePlugin.LEVEL_IMPLEMENTATION_CONFIGURATION)
        assertNotNull(levelImplementation)
        assertTrue(levelImplementation.isCanBeResolved)
        assertFalse(levelImplementation.isCanBeConsumed)    }

    @Test
    fun `plugin exposes compiler plugin id and level-core artifact`() {
        val plugin = LevelGradlePlugin()
        assertEquals(LevelGradlePlugin.PLUGIN_ID, plugin.getCompilerPluginId())
        val artifact = plugin.getPluginArtifact()
        assertEquals("com.zxhhyj", artifact.groupId)
        assertEquals("level-core", artifact.artifactId)
        assertTrue(!artifact.version.isNullOrBlank())
    }

    @Test
    fun `requireExplicitApi rejects kotlin module without strict explicit api`() {
        val project = kotlinProjectWithLevel()
        project.extensions.getByType(LevelExtension::class.java).requireExplicitApi.set(true)
        val failure = assertFailsWith<GradleException> { project.evaluateProject() }
        val messages = generateSequence<Throwable>(failure) { it.cause }
            .mapNotNull { it.message }
            .joinToString("\n")
        assertTrue(messages.contains("explicitApi()"), messages)
    }

    @Test
    fun `requireExplicitApi accepts kotlin module with strict explicit api`() {
        val project = kotlinProjectWithLevel()
        project.kotlinExplicitApi()
        project.extensions.getByType(LevelExtension::class.java).requireExplicitApi.set(true)
        project.evaluateProject()
    }

    private fun kotlinProjectWithLevel(): Project {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("org.jetbrains.kotlin.jvm")
        project.pluginManager.apply(LevelGradlePlugin::class.java)
        return project
    }

    private fun Project.kotlinExplicitApi() {
        val kotlinExt = extensions.getByName("kotlin")
        val explicitApi = kotlinExt.javaClass.getMethod("explicitApi")
        explicitApi.invoke(kotlinExt)
    }

    private fun Project.evaluateProject() {
        (this as ProjectInternal).evaluate()
    }
}