package com.zxhhyj.level.core

import com.zxhhyj.level.api.FlowRule
import com.zxhhyj.level.api.FunctionView
import com.zxhhyj.level.api.SymbolicRule
import com.zxhhyj.level.api.TheoremRule
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

@OptIn(UnsafeDuringIrConstructionAPI::class)
class LevelIrExtension(
    private val configuredRules: List<ConfiguredRule>,
    private val config: LevelPluginConfig,
    private val messageCollector: MessageCollector
) : IrGenerationExtension {

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        if (configuredRules.isEmpty()) return

        val flowAnalyzers = configuredRules
            .filter { it.rule is FlowRule }
            .map { FlowAnalyzer(it, messageCollector, pluginContext) }

        val symbolicRules = configuredRules.filter { it.rule is SymbolicRule }
        val symbolicAnalyzer = if (symbolicRules.isNotEmpty()) {
            SymbolicAnalyzer(symbolicRules, messageCollector)
        } else {
            null
        }

        val theoremRules = configuredRules.filter { it.rule is TheoremRule }
        val theoremFunctions = mutableListOf<TheoremAnalyzer.ModuleFunction>()

        for (file in moduleFragment.files) {
            file.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitFunction(declaration: IrFunction) {
                    val fqName = declaration.fqNameWhenAvailable?.asString()
                        ?: "${file.packageFqName.asString()}.${declaration.name.asString()}"
                    if (DiagnosticHelper.matchesPackageFilter(fqName, config)) {
                        val fnView = FunctionView(
                            name = declaration.name.asString(),
                            fqName = fqName,
                            isSuspend = (declaration as? IrSimpleFunction)?.isSuspend == true,
                            hasBody = declaration.body != null,
                            element = IrLevelElement(declaration, file)
                        )
                        for (analyzer in flowAnalyzers) {
                            analyzer.analyzeFunction(declaration, fnView, file)
                        }
                        symbolicAnalyzer?.analyzeFunction(declaration, fnView, file)
                        if (theoremRules.isNotEmpty()) {
                            theoremFunctions += TheoremAnalyzer.ModuleFunction(declaration, file)
                        }
                    }
                    super.visitFunction(declaration)
                }
            })
        }

        if (theoremRules.isNotEmpty()) {
            TheoremAnalyzer(theoremRules, messageCollector).verifyModuleTheorems(theoremFunctions)
        }
    }
}
