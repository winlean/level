package com.zxhhyj.level.core

import com.zxhhyj.level.api.LevelElement
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.SourceLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.dumpKotlinLike
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

class IrLevelElement(
    val irElement: IrElement,
    val file: IrFile
) : LevelElement {
    override val location: SourceLocation? by lazy {
        if (irElement is IrDeclaration || irElement.startOffset >= 0) {
            val info = file.fileEntry.getSourceRangeInfo(irElement.startOffset, irElement.endOffset)
            SourceLocation(
                filePath = file.fileEntry.name,
                line = info.startLineNumber + 1,
                column = info.startColumnNumber + 1
            )
        } else {
            null
        }
    }

    override val description: String by lazy {
        runCatching { irElement.dumpKotlinLike().trim().lineSequence().firstOrNull()?.take(120) ?: "" }
            .getOrDefault("")
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
object DiagnosticHelper {

    fun isSuppressed(fn: IrFunction, file: IrFile, ruleId: String): Boolean {
        val suppressedNames = collectSuppressedNames(fn) + collectSuppressedNames(file)
        if (ruleId in suppressedNames) return true
        val shortName = ruleId.substringAfterLast('.')
        return "level:$ruleId" in suppressedNames ||
            "level:$shortName" in suppressedNames ||
            "level:*" in suppressedNames ||
            "level" in suppressedNames
    }

    private fun collectSuppressedNames(target: org.jetbrains.kotlin.ir.declarations.IrAnnotationContainer): Set<String> {
        val out = mutableSetOf<String>()
        for (ann in target.annotations) {
            val fq = ann.classSymbol.owner.fqNameWhenAvailable?.asString()
            if (fq == "kotlin.Suppress") {
                val vararg = ann.arguments.firstOrNull() as? IrVararg ?: continue
                for (el in vararg.elements) {
                    val str = (el as? IrConst)?.value as? String ?: continue
                    out += str
                }
            }
        }
        return out
    }

    fun matchesPackageFilter(fqName: String, config: LevelPluginConfig): Boolean {
        if (config.excludes.any { matchesPattern(fqName, it) }) return false
        if (config.includes.isEmpty()) return true
        return config.includes.any { matchesPattern(fqName, it) }
    }

    private fun matchesPattern(fqName: String, pattern: String): Boolean {
        val clean = pattern.removeSuffix(".*").removeSuffix("*")
        return fqName == clean || fqName.startsWith("$clean.")
    }

    fun report(
        collector: MessageCollector,
        severity: Severity,
        ruleId: String,
        message: String,
        element: LevelElement?,
        fallbackFile: IrFile,
        details: String? = null
    ) {
        if (severity == Severity.OFF) return
        val compilerSeverity = when (severity) {
            Severity.ERROR -> CompilerMessageSeverity.ERROR
            Severity.WARN -> CompilerMessageSeverity.WARNING
            Severity.OFF -> return
        }
        val loc = element?.location?.let {
            CompilerMessageLocation.create(it.filePath, it.line, it.column, null)
        } ?: CompilerMessageLocation.create(fallbackFile.fileEntry.name)

        val fullMsg = buildString {
            append("[$ruleId] ")
            append(message)
            if (!details.isNullOrBlank()) {
                append('\n')
                append(details)
            }
        }
        collector.report(compilerSeverity, fullMsg, loc)
    }
}
