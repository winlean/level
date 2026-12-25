package com.zxhhyj.level.core

import com.zxhhyj.level.api.CallableRef
import com.zxhhyj.level.api.CicOps
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.TheoremRule
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI

@OptIn(UnsafeDuringIrConstructionAPI::class)
class TheoremAnalyzer(
    private val configuredRules: List<ConfiguredRule>,
    private val messageCollector: MessageCollector
) {
    data class ModuleFunction(
        val irFunction: IrFunction,
        val file: IrFile
    )

    fun verifyModuleTheorems(functions: List<ModuleFunction>) {
        if (configuredRules.isEmpty()) return

        var env = CicPrelude.baseEnv
        val extracted = mutableSetOf<String>()
        val matchedMap = LinkedHashMap<IrFunction, CallableRef>()

        // Pre-match all target CallableRefs to IrFunctions in this module
        val theoremTargets = configuredRules
            .mapNotNull { it.rule as? TheoremRule }
            .flatMap { it.targets }
            .distinctBy { CicNamesKey(it) }

        val resolvedTargets = LinkedHashMap<String, Pair<CallableRef, ModuleFunction>>()
        for (ref in theoremTargets) {
            val found = functions.firstOrNull { modFn ->
                val irFn = modFn.irFunction
                irFn.body != null && (
                    SymbolMatcher.matchesCallable(irFn, ref) ||
                        (irFn as? IrSimpleFunction)?.overriddenSymbols?.any {
                            SymbolMatcher.matchesCallable(it.owner, ref)
                        } == true
                    )
            }
            if (found != null) {
                resolvedTargets[CicNamesKey(ref)] = ref to found
                matchedMap[found.irFunction] = ref
            }
        }

        for (cfg in configuredRules) {
            val rule = cfg.rule as TheoremRule
            var ruleEnv = env
            var extractionFailed = false

            for (ref in rule.targets) {
                val key = CicNamesKey(ref)
                val resolved = resolvedTargets[key]
                if (resolved == null) {
                    reportError(
                        cfg.severity,
                        rule.ref.id,
                        "Theorem '${rule.ref.id}' could not find target function '${ref.ownerClassFqName ?: ref.packageName ?: "<top>"}.${ref.name}' in compiled module",
                        null,
                        functions.firstOrNull()?.file
                    )
                    extractionFailed = true
                    break
                }
                val (_, modFn) = resolved
                if (DiagnosticHelper.isSuppressed(modFn.irFunction, modFn.file, rule.ref.id)) {
                    extractionFailed = true
                    break
                }
                val defName = com.zxhhyj.level.api.CicNames.kotlinDefName(ref)
                if (defName !in extracted) {
                    try {
                        val defDecl = CicIrExtractor.extractFunction(modFn.irFunction, ref, ruleEnv, matchedMap)
                        ruleEnv = ruleEnv.withDef(defDecl)
                        extracted += defName
                    } catch (e: Throwable) {
                        DiagnosticHelper.report(
                            messageCollector,
                            cfg.severity,
                            rule.ref.id,
                            "Theorem '${rule.ref.id}' failed to extract '${ref.name}': ${e.message}",
                            IrLevelElement(modFn.irFunction, modFn.file),
                            modFn.file
                        )
                        extractionFailed = true
                        break
                    }
                }
            }
            if (extractionFailed) continue

            try {
                TacticEngine.prove(ruleEnv, rule.goal, rule.proofSteps)
                env = ruleEnv
            } catch (e: Throwable) {
                val anchorFn = rule.targets.firstNotNullOfOrNull { resolvedTargets[CicNamesKey(it)]?.second }
                reportError(
                    cfg.severity,
                    rule.ref.id,
                    "Theorem '${rule.ref.id}' failed kernel verification for goal '${CicOps.pretty(rule.goal)}': ${e.message}",
                    anchorFn?.let { IrLevelElement(it.irFunction, it.file) },
                    anchorFn?.file ?: functions.firstOrNull()?.file
                )
            }
        }
    }

    private fun reportError(
        severity: Severity,
        ruleId: String,
        message: String,
        element: com.zxhhyj.level.api.LevelElement?,
        fallbackFile: IrFile?
    ) {
        if (fallbackFile != null) {
            DiagnosticHelper.report(messageCollector, severity, ruleId, message, element, fallbackFile)
        } else if (severity != Severity.OFF) {
            val compilerSeverity = if (severity == Severity.ERROR) {
                CompilerMessageSeverity.ERROR
            } else {
                CompilerMessageSeverity.WARNING
            }
            messageCollector.report(compilerSeverity, "[$ruleId] $message")
        }
    }

    private fun CicNamesKey(ref: CallableRef): String =
        "${ref.ownerClassFqName ?: ref.packageName ?: ""}.${ref.name}:${ref.jvmSignature ?: ""}"
}
