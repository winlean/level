package com.zxhhyj.level.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LevelGradlePluginTest {

    @Test
    fun `Gradle plugin applies level kernel and external rule pack via levelRule and fails on violation`() {
        val projectDir = Files.createTempDirectory("level-gradle-test").toFile()
        try {
            val testRepoDir = File(System.getProperty("level.test.repo")).canonicalFile
            val levelVersion = System.getProperty("level.version")
            val repoFile = File("../gradle/repositories.txt").canonicalFile
            val repoPathEscaped = repoFile.absolutePath.replace("\\", "/")

            fun repoBlock(includeTestRepo: Boolean): String = buildString {
                if (includeTestRepo) {
                    appendLine("""maven(url = uri("${testRepoDir.toURI()}"))""")
                    appendLine("mavenLocal()")
                }
                appendLine("""val repoCatalog = file("$repoPathEscaped").readLines()""")
                appendLine("""    .map { it.substringBefore('#').trim() }""")
                appendLine("""    .filter { it.contains('=') }""")
                appendLine("""    .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }""")
                appendLine("""listOf("aliyun-plugins", "aliyun-public", "jetbrains-cache", "maven-central")""")
                appendLine("""    .forEach { maven(repoCatalog.getValue(it)) }""")
            }

            File(projectDir, "settings.gradle.kts").writeText(
                """
                pluginManagement {
                    repositories {
                        ${repoBlock(true)}
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories {
                        ${repoBlock(true)}
                    }
                }
                rootProject.name = "test-consumer"
                """.trimIndent()
            )

            // Putting the plugin + rule pack in buildSrc shares one classloader so RuleRef types match with zero strings!
            val buildSrcDir = File(projectDir, "buildSrc").apply { mkdirs() }
            File(buildSrcDir, "settings.gradle.kts").writeText(
                """
                pluginManagement {
                    repositories {
                        ${repoBlock(false)}
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories {
                        ${repoBlock(true)}
                    }
                }
                """.trimIndent()
            )
            File(buildSrcDir, "build.gradle.kts").writeText(
                """
                plugins {
                    `kotlin-dsl`
                }
                dependencies {
                    implementation("com.zxhhyj:level-gradle-plugin:$levelVersion")
                    implementation("com.zxhhyj:level-rules-sample:$levelVersion")
                }
                """.trimIndent()
            )

            File(projectDir, "build.gradle.kts").writeText(
                """
                import com.zxhhyj.level.api.Severity
                import com.zxhhyj.level.samples.SafetyRules

                plugins {
                    kotlin("jvm") version "2.4.21"
                    id("com.zxhhyj.level")
                }

                dependencies {
                    levelRule("com.zxhhyj:level-rules-sample:$levelVersion")
                }

                level {
                    explicitRulesOnly.set(true)
                    enable(SafetyRules.noDivByZero, Severity.ERROR)
                }
                """.trimIndent()
            )

            val srcDir = File(projectDir, "src/main/kotlin/demo").apply { mkdirs() }
            File(srcDir, "SafeMath.kt").writeText(
                """
                package demo

                fun divSafe(a: Int, b: Int): Int {
                    require(b != 0)
                    return a / b
                }
                """.trimIndent()
            )

            val okResult = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("compileKotlin", "--stacktrace")
                .build()
            assertEquals(TaskOutcome.SUCCESS, okResult.task(":compileKotlin")?.outcome)

            File(srcDir, "UnsafeMath.kt").writeText(
                """
                package demo

                fun divUnsafe(a: Int, b: Int): Int = a / b
                """.trimIndent()
            )

            val failResult = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("compileKotlin")
                .buildAndFail()
            assertTrue(failResult.output.contains("[DivByZero]") && failResult.output.contains("b = 0"), failResult.output)
        } finally {
            projectDir.deleteRecursively()
        }
    }
}
