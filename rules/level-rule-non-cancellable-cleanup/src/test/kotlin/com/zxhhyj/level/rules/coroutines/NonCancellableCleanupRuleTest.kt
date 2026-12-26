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

class NonCancellableCleanupRuleTest {

    @Test
    fun `allows suspending NonCancellable in finally or catch and rejects misuse`() {
        val good = """
            package testdata
            import kotlinx.coroutines.CancellationException
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.NonCancellable
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.withContext

            suspend fun goodFinally(id: String?) {
                try {
                    delay(10)
                } finally {
                    id?.let {
                        withContext(NonCancellable) {
                            delay(5)
                        }
                    }
                }
            }

            suspend fun goodCatchRollback() {
                try {
                    delay(10)
                } catch (e: CancellationException) {
                    withContext(NonCancellable + Dispatchers.Default) {
                        delay(5)
                    }
                    throw e
                }
            }

            suspend fun normalWithContext() {
                withContext(Dispatchers.Default) {
                    delay(10)
                }
            }
        """.trimIndent()
        val ok = compile(good)
        assertEquals(ExitCode.OK, ok.exitCode, ok.formatted())

        val badOutside = """
            package testdata
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.NonCancellable
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.withContext

            suspend fun badBusinessPath() {
                withContext(Dispatchers.Default + NonCancellable) {
                    delay(10)
                }
            }
        """.trimIndent()
        val failOutside = compile(badOutside)
        assertEquals(ExitCode.COMPILATION_ERROR, failOutside.exitCode, failOutside.formatted())
        assertTrue(failOutside.errors().any { it.contains("only inside finally or catch") }, failOutside.formatted())

        val badNoSuspend = """
            package testdata
            import kotlinx.coroutines.NonCancellable
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.withContext

            suspend fun badSyncCleanup() {
                try {
                    delay(10)
                } finally {
                    withContext(NonCancellable) {
                        println("sync only")
                    }
                }
            }
        """.trimIndent()
        val failSync = compile(badNoSuspend)
        assertEquals(ExitCode.COMPILATION_ERROR, failSync.exitCode, failSync.formatted())
        assertTrue(failSync.errors().any { it.contains("has no suspending calls") }, failSync.formatted())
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
