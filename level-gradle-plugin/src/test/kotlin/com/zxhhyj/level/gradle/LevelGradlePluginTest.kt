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
    fun `Gradle plugin applies level kernel, imports a rule pack and fails on violation`() {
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

            File(projectDir, "build.gradle.kts").writeText(
                """
                import com.zxhhyj.level.rules.safety.NoDivByZeroRule

                plugins {
                    kotlin("jvm") version "2.4.21"
                    id("com.zxhhyj.level") version "$levelVersion"
                }

                dependencies {
                    levelImplementation("com.zxhhyj:level-rule-no-div-by-zero:$levelVersion")
                }

                level {
                    rules {
                        enable(NoDivByZeroRule.noDivByZero)
                    }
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
            assertTrue(failResult.output.contains("[DivByZero]") && failResult.output.contains("may be zero"), failResult.output)
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `Gradle plugin verifies KMP commonMain and all KMP target platforms`() {
        val projectDir = Files.createTempDirectory("level-kmp-gradle-test").toFile()
        try {
            val testRepoDir = File(System.getProperty("level.test.repo")).canonicalFile
            val levelVersion = System.getProperty("level.version")
            val repoFile = File("../gradle/repositories.txt").canonicalFile
            val repoPathEscaped = repoFile.absolutePath.replace("\\", "/")

            fun repoBlock(includeTestRepo: Boolean, isPluginManagement: Boolean): String = buildString {
                if (includeTestRepo) {
                    appendLine("""maven(url = uri("${testRepoDir.toURI()}"))""")
                    appendLine("mavenLocal()")
                }
                val keys = if (isPluginManagement) {
                    """listOf("aliyun-plugins", "aliyun-public", "jetbrains-cache")"""
                } else {
                    """listOf("aliyun-public", "jetbrains-cache", "maven-central")"""
                }
                appendLine("""val repoCatalog = file("$repoPathEscaped").readLines()""")
                appendLine("""    .map { it.substringBefore('#').trim() }""")
                appendLine("""    .filter { it.contains('=') }""")
                appendLine("""    .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }""")
                appendLine("""$keys""")
                appendLine("""    .forEach { maven(repoCatalog.getValue(it)) }""")
            }

            File(projectDir, "gradle.properties").writeText(
                """
                kotlin.native.ignoreDisabledTargets=true
                """.trimIndent()
            )

            File(projectDir, "settings.gradle.kts").writeText(
                """
                pluginManagement {
                    repositories {
                        ${repoBlock(true, isPluginManagement = true)}
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories {
                        ${repoBlock(true, isPluginManagement = false)}
                    }
                }
                rootProject.name = "test-kmp-consumer"
                """.trimIndent()
            )

            File(projectDir, "build.gradle.kts").writeText(
                """
                import com.zxhhyj.level.rules.contracts.ContractsRule
                import com.zxhhyj.level.rules.coroutines.NoSwallowCancellationRule
                import com.zxhhyj.level.rules.safety.NoDivByZeroRule
                import com.zxhhyj.level.rules.safety.RequireAndCheckRule
                import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

                plugins {
                    kotlin("multiplatform") version "2.4.21"
                    id("com.zxhhyj.level") version "$levelVersion"
                }

                kotlin {
                    jvm()
                    js { nodejs() }
                    @OptIn(ExperimentalWasmDsl::class)
                    wasmJs { nodejs() }
                    @OptIn(ExperimentalWasmDsl::class)
                    wasmWasi { nodejs() }
                    macosArm64()
                    iosArm64()
                    iosSimulatorArm64()
                    tvosArm64()
                    tvosSimulatorArm64()
                    watchosArm64()
                    watchosSimulatorArm64()
                    linuxX64()
                    linuxArm64()
                    mingwX64()
                    androidNativeArm64()
                    androidNativeX64()

                    sourceSets {
                        commonMain.dependencies {
                            implementation("com.zxhhyj:level-api:$levelVersion")
                            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                        }
                    }
                }

                dependencies {
                    levelImplementation("com.zxhhyj:level-rule-no-swallow-cancellation:$levelVersion")
                    levelImplementation("com.zxhhyj:level-rule-no-div-by-zero:$levelVersion")
                    levelImplementation("com.zxhhyj:level-rule-require-and-check:$levelVersion")
                    levelImplementation("com.zxhhyj:level-rule-contracts:$levelVersion")
                }

                level {
                    rules {
                        enable(NoSwallowCancellationRule.noSwallowCancellation)
                        enable(NoDivByZeroRule.noDivByZero)
                        enable(RequireAndCheckRule.requireAndCheck)
                        enable(ContractsRule.loopAndPostcondition)
                    }
                }
                """.trimIndent()
            )

            val commonDir = File(projectDir, "src/commonMain/kotlin/demo").apply { mkdirs() }
            File(commonDir, "CommonSafe.kt").writeText(
                """
                package demo

                import com.zxhhyj.level.contracts.ensures
                import com.zxhhyj.level.contracts.forAll
                import com.zxhhyj.level.contracts.invariant
                import kotlinx.coroutines.CancellationException
                import kotlinx.coroutines.delay

                suspend fun commonFetch(): String? {
                    return try {
                        delay(1)
                        "ok"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }

                fun commonSafeDiv(a: Int, b: Int): Int {
                    require(b > 0)
                    val res = a / b
                    check(b > 0)
                    return res
                }

                fun commonBoundedLoop(m: Int, steps: Int): Int {
                    require(m >= 3 && steps >= 0)
                    check(forAll(0..2) { c -> c >= 0 })
                    var i = 0
                    var cur = 0
                    while (i < steps) {
                        invariant { i >= 0 && i <= steps && cur >= 0 && cur < m }
                        cur = ensures((cur + 1) % m) { r -> r >= 0 && r < m }
                        i += 1
                    }
                    return ensures(cur) { r -> r >= 0 && r < m }
                }
                """.trimIndent()
            )

            val compileTasks = listOf(
                "compileCommonMainKotlinMetadata",
                "compileKotlinJvm",
                "compileKotlinJs",
                "compileKotlinWasmJs",
                "compileKotlinWasmWasi",
                "compileKotlinMacosArm64",
                "compileKotlinIosArm64",
                "compileKotlinIosSimulatorArm64",
                "compileKotlinTvosArm64",
                "compileKotlinTvosSimulatorArm64",
                "compileKotlinWatchosArm64",
                "compileKotlinWatchosSimulatorArm64",
                "compileKotlinLinuxX64",
                "compileKotlinLinuxArm64",
                "compileKotlinMingwX64",
                "compileKotlinAndroidNativeArm64",
                "compileKotlinAndroidNativeX64"
            )

            val okResult = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments(compileTasks + "--stacktrace")
                .build()
            for (taskName in compileTasks) {
                assertEquals(TaskOutcome.SUCCESS, okResult.task(":$taskName")?.outcome, "Expected $taskName to succeed")
            }

            // Verify violations in commonMain are caught across non-JVM targets (JS, WasmJs, Native)
            File(commonDir, "CommonUnsafe.kt").writeText(
                """
                package demo

                import kotlinx.coroutines.delay

                suspend fun unsafeSwallow(): String? {
                    return try {
                        delay(1)
                        "ok"
                    } catch (_: Exception) {
                        null
                    }
                }

                fun unsafeDiv(a: Int, b: Int): Int = a / b
                """.trimIndent()
            )

            for (targetTask in listOf("compileKotlinJs", "compileKotlinWasmJs", "compileKotlinMacosArm64", "compileKotlinLinuxX64")) {
                val failResult = GradleRunner.create()
                    .withProjectDir(projectDir)
                    .withArguments(targetTask)
                    .buildAndFail()
                assertTrue(
                    failResult.output.contains("may swallow CancellationException"),
                    "Expected noSwallowCancellation failure on $targetTask:\n${failResult.output}"
                )
                assertTrue(
                    failResult.output.contains("[DivByZero]") && failResult.output.contains("may be zero"),
                    "Expected DivByZero failure on $targetTask:\n${failResult.output}"
                )
            }
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `rules stay disabled until explicitly enabled`() {
        val projectDir = Files.createTempDirectory("level-default-off-test").toFile()
        try {
            val levelVersion = System.getProperty("level.version")
            File(projectDir, "settings.gradle.kts").writeText(
                """
                pluginManagement {
                    repositories {
                        ${repoBlock(true, listOf("aliyun-plugins", "aliyun-public", "jetbrains-cache"))}
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories {
                        ${repoBlock(true, listOf("aliyun-public", "jetbrains-cache", "maven-central"))}
                    }
                }
                rootProject.name = "test-default-off"
                """.trimIndent()
            )
            File(projectDir, "build.gradle.kts").writeText(
                """
                plugins {
                    kotlin("jvm") version "2.4.21"
                    id("com.zxhhyj.level") version "$levelVersion"
                }

                dependencies {
                    levelImplementation("com.zxhhyj:level-rule-no-div-by-zero:$levelVersion")
                }
                """.trimIndent()
            )
            val srcDir = File(projectDir, "src/main/kotlin/demo").apply { mkdirs() }
            File(srcDir, "UnsafeMath.kt").writeText(
                """
                package demo

                fun divUnsafe(a: Int, b: Int): Int = a / b
                """.trimIndent()
            )
            val result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("compileKotlin", "--stacktrace")
                .build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":compileKotlin")?.outcome)
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `enabling a rule without importing its pack fails`() {
        val projectDir = Files.createTempDirectory("level-missing-pack-test").toFile()
        try {
            val levelVersion = System.getProperty("level.version")
            File(projectDir, "settings.gradle.kts").writeText(
                """
                pluginManagement {
                    repositories {
                        ${repoBlock(true, listOf("aliyun-plugins", "aliyun-public", "jetbrains-cache"))}
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories {
                        ${repoBlock(true, listOf("aliyun-public", "jetbrains-cache", "maven-central"))}
                    }
                }
                rootProject.name = "test-missing-pack"
                """.trimIndent()
            )
            File(projectDir, "build.gradle.kts").writeText(
                """
                import com.zxhhyj.level.rules.safety.NoDivByZeroRule

                plugins {
                    kotlin("jvm") version "2.4.21"
                    id("com.zxhhyj.level") version "$levelVersion"
                }

                level {
                    rules {
                        enable(NoDivByZeroRule.noDivByZero)
                    }
                }
                """.trimIndent()
            )
            val srcDir = File(projectDir, "src/main/kotlin/demo").apply { mkdirs() }
            File(srcDir, "UnsafeMath.kt").writeText(
                """
                package demo

                fun divUnsafe(a: Int, b: Int): Int = a / b
                """.trimIndent()
            )
            val result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("compileKotlin")
                .buildAndFail()
            assertTrue(result.output.contains("is not imported"), result.output)
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `unknown rule id in an imported pack fails compilation`() {
        val projectDir = Files.createTempDirectory("level-unknown-rule-test").toFile()
        try {
            val levelVersion = System.getProperty("level.version")
            File(projectDir, "settings.gradle.kts").writeText(
                """
                pluginManagement {
                    repositories {
                        ${repoBlock(true, listOf("aliyun-plugins", "aliyun-public", "jetbrains-cache"))}
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories {
                        ${repoBlock(true, listOf("aliyun-public", "jetbrains-cache", "maven-central"))}
                    }
                }
                rootProject.name = "test-unknown-rule"
                """.trimIndent()
            )
            File(projectDir, "build.gradle.kts").writeText(
                """
                import com.zxhhyj.level.api.RuleRef
                import com.zxhhyj.level.api.Severity

                plugins {
                    kotlin("jvm") version "2.4.21"
                    id("com.zxhhyj.level") version "$levelVersion"
                }

                dependencies {
                    levelImplementation("com.zxhhyj:level-rule-no-div-by-zero:$levelVersion")
                }

                val unknownRule = RuleRef(
                    id = "com.zxhhyj.level.rules.safety.NoDivByZeroRule.noSuchRule",
                    packClassName = "com.zxhhyj.level.rules.safety.NoDivByZeroRule",
                )

                level {
                    rules {
                        rule(unknownRule, Severity.ERROR)
                    }
                }
                """.trimIndent()
            )
            val srcDir = File(projectDir, "src/main/kotlin/demo").apply { mkdirs() }
            File(srcDir, "Math.kt").writeText(
                """
                package demo

                fun safe(a: Int, b: Int): Int {
                    require(b != 0)
                    return a / b
                }
                """.trimIndent()
            )
            val result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("compileKotlin")
                .buildAndFail()
            assertTrue(result.output.contains("Unknown level rule"), result.output)
        } finally {
            projectDir.deleteRecursively()
        }
    }

    private fun repoBlock(includeTestRepo: Boolean, keys: List<String>): String {
        val testRepoDir = File(System.getProperty("level.test.repo")).canonicalFile
        val repoFile = File("../gradle/repositories.txt").canonicalFile
        val repoPathEscaped = repoFile.absolutePath.replace("\\", "/")
        return buildString {
            if (includeTestRepo) {
                appendLine("""maven(url = uri("${testRepoDir.toURI()}"))""")
                appendLine("mavenLocal()")
            }
            appendLine("""val repoCatalog = file("$repoPathEscaped").readLines()""")
            appendLine("""    .map { it.substringBefore('#').trim() }""")
            appendLine("""    .filter { it.contains('=') }""")
            appendLine("""    .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }""")
            appendLine("""listOf(${keys.joinToString(", ") { "\"$it\"" }})""")
            appendLine("""    .forEach { maven(repoCatalog.getValue(it)) }""")
        }
    }
}