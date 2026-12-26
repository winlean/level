package com.zxhhyj.level.rules.safety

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

class RequireAndCheckRuleTest {

    @Test
    fun `enforces check and callee require contracts`() {
        val bad = """
            package testdata

            fun needPositive(n: Int): Int {
                require(n > 0)
                return n
            }

            fun badCaller(x: Int): Int = needPositive(x)
        """.trimIndent()
        val fail = compile(bad)
        assertEquals(ExitCode.COMPILATION_ERROR, fail.exitCode, fail.formatted())
        assertTrue(fail.errors().any { it.contains("[CallRequires]") }, fail.formatted())

        val good = """
            package testdata

            class Installer {
                private var installed: String? = null

                fun install(v: String) {
                    check(installed == null) { "already installed" }
                    installed = v
                }
            }

            fun needPositive(n: Int): Int {
                require(n > 0)
                check(n >= 1)
                return n
            }

            fun goodCaller(x: Int): Int {
                require(x >= 1)
                return needPositive(x)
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
            )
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
