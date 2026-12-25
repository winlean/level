package com.zxhhyj.level.core

import com.zxhhyj.level.api.ProofResult
import java.io.File
import java.util.concurrent.TimeUnit

internal object Z3Backend {

    private val defineFunIntRegex = Regex(
        """\(define-fun\s+([^\s()]+)\s+\(\)\s+Int\s+((?:\(-\s*\d+\)|\d+))\)"""
    )

    fun solve(smtLib2: String, inputParams: Set<String>, fallbackReason: String): ProofResult {
        val executable = resolveZ3Executable()
            ?: return ProofResult.Unknown("$fallbackReason (z3 not available)", smtLib2)

        return try {
            val process = ProcessBuilder(executable, "-in", "-smt2")
                .redirectErrorStream(true)
                .start()
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(smtLib2)
                writer.newLine()
                writer.write("(get-model)")
                writer.newLine()
            }
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return ProofResult.Unknown("$fallbackReason (z3 timed out)", smtLib2)
            }
            val output = process.inputStream.bufferedReader().readText().trim()
            val firstLine = output.lineSequence().firstOrNull()?.trim() ?: ""
            when (firstLine) {
                "unsat" -> ProofResult.Proved(smtLib2)
                "sat" -> {
                    val model = parseModel(output)
                    val filtered = model.filterKeys { it in inputParams || it == "result" }
                        .ifEmpty { model }
                    ProofResult.Disproved(filtered, smtLib2)
                }
                else -> ProofResult.Unknown("$fallbackReason (z3 returned '$firstLine')", smtLib2)
            }
        } catch (t: Throwable) {
            ProofResult.Unknown("$fallbackReason (z3 error: ${t.message})", smtLib2)
        }
    }

    private fun resolveZ3Executable(): String? {
        val propPath = System.getProperty("level.z3.path")?.takeIf { it.isNotBlank() }
        if (propPath != null && File(propPath).canExecute()) return propPath

        val envPath = System.getenv("LEVEL_Z3_PATH")?.takeIf { it.isNotBlank() }
        if (envPath != null && File(envPath).canExecute()) return envPath

        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator).orEmpty()
        for (dir in pathDirs) {
            val candidate = File(dir, "z3")
            if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
        }
        return null
    }

    internal fun parseModel(output: String): Map<String, Long> {
        val model = LinkedHashMap<String, Long>()
        for (match in defineFunIntRegex.findAll(output)) {
            val name = match.groupValues[1]
            val rawVal = match.groupValues[2].trim()
            val parsed = if (rawVal.startsWith("(-")) {
                rawVal.removePrefix("(-").removeSuffix(")").trim().toLongOrNull()?.let { -it }
            } else {
                rawVal.toLongOrNull()
            }
            if (parsed != null) {
                model[name] = parsed
            }
        }
        return model
    }
}
