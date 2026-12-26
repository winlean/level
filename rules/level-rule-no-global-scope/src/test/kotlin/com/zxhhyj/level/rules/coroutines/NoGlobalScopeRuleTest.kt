package com.zxhhyj.level.rules.coroutines

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NoGlobalScopeRuleTest {

    @Test
    fun `rejects GlobalScope launch and async while allowing structured CoroutineScope`() {
        val badLaunch = """
            package testdata
            import kotlinx.coroutines.DelicateCoroutinesApi
            import kotlinx.coroutines.GlobalScope
            import kotlinx.coroutines.launch

            @OptIn(DelicateCoroutinesApi::class)
            fun startBad() {
                GlobalScope.launch { }
            }
        """.trimIndent()
        val failLaunch = compile(badLaunch)
        assertEquals(ExitCode.COMPILATION_ERROR, failLaunch.exitCode, failLaunch.formatted())
        assertTrue(failLaunch.errors().any { it.contains("Avoid GlobalScope.launch") }, failLaunch.formatted())

        val badAsync = """
            package testdata
            import kotlinx.coroutines.DelicateCoroutinesApi
            import kotlinx.coroutines.GlobalScope
            import kotlinx.coroutines.async

            @OptIn(DelicateCoroutinesApi::class)
            fun startBadAsync() {
                val gs = GlobalScope
                gs.async { 42 }
            }
        """.trimIndent()
        val failAsync = compile(badAsync)
        assertEquals(ExitCode.COMPILATION_ERROR, failAsync.exitCode, failAsync.formatted())
        assertTrue(failAsync.errors().any { it.contains("Avoid GlobalScope.async") }, failAsync.formatted())

        val good = """
            package testdata
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.async
            import kotlinx.coroutines.launch

            fun startGood(scope: CoroutineScope) {
                scope.launch { }
                scope.async { 42 }
            }
        """.trimIndent()
        val ok = compile(good)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())
    }

    private data class Outcome(
        val exitCode: ExitCode,
        val messages: List<Pair<CompilerMessageSeverity, String>>
    ) {
        fun errors() = messages.filter { it.first.isError }.map { it.second }
        fun formatted() = messages.joinToString("\n") { "[${it.first}] ${it.second}" }
    }

    private fun compile(source: String): Outcome {
        val tmpDir = Files.createTempDirectory("level-rule-test").toFile()
        return try {
            val src = File(tmpDir, "Sample.kt").apply { writeText(source) }
            val out = File(tmpDir, "classes").apply { mkdirs() }
            val messages = mutableListOf<Pair<CompilerMessageSeverity, String>>()
            val collector = object : MessageCollector {
                override fun clear() { messages.clear() }
                override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
                    messages += severity to message
                }
                override fun hasErrors() = messages.any { it.first.isError }
            }
            val cp = System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }
            val plugins = listOfNotNull(
                System.getProperty("level.core.jar"),
                System.getProperty("level.api.jar"),
                System.getProperty("level.rule.jar")
            ) + cp.filter { it.contains("kotlinx-coroutines") }
            val args = K2JVMCompilerArguments().apply {
                freeArgs = listOf(src.absolutePath)
                destination = out.absolutePath
                classpath = cp.joinToString(File.pathSeparator)
                pluginClasspaths = plugins.toTypedArray()
                noStdlib = true
                noReflect = true
                jvmTarget = "17"
            }
            Outcome(K2JVMCompiler().exec(collector, Services.EMPTY, args), messages)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
