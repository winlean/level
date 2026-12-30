package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid

@OptIn(UnsafeDuringIrConstructionAPI::class)
class SymbolicAnalyzer(
    private val configuredRules: List<ConfiguredRule>,
    private val messageCollector: MessageCollector
) {
    private val analyzedLambdas = LinkedHashSet<IrFunction>()
    private val calleeContractsCache = HashMap<IrFunction, Pair<List<Formula>, List<Formula>>?>()

    fun analyzeFunction(fn: IrFunction, fnView: FunctionView, file: IrFile) {
        if (!fnView.hasBody) return
        if (fn in analyzedLambdas) return

        val activeRules = filterActiveRules(fn, fnView, file)
        if (activeRules.isEmpty()) return
        if (!hasRelevantEvents(fn, activeRules)) return

        val body = fn.body ?: return
        val valueParams = fn.parameters.filter {
            it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context
        }
        val paramNames = valueParams.map { it.name.asString() }.toSet()
        val initialEnv = LinkedHashMap<IrValueDeclaration, SymExpr>()
        for (p in valueParams) {
            initialEnv[p] = SymVar(p.name.asString())
        }
        val initialState = SymState(env = initialEnv, pathConditions = emptyList(), terminated = false)
        val explorer = SymbolicExplorer(
            analyzer = this,
            messageCollector = messageCollector,
            currentFn = fn,
            fnView = fnView,
            file = file,
            paramNames = paramNames,
            activeRules = activeRules
        )

        when (body) {
            is IrBlockBody -> explorer.execStatements(body.statements, initialState)
            is IrExpressionBody -> explorer.evalExpr(body.expression, initialState)
            else -> Unit
        }
    }

    internal fun isLambdaAnalyzed(fn: IrFunction): Boolean = fn in analyzedLambdas

    internal fun markLambdaAnalyzed(fn: IrFunction) {
        analyzedLambdas.add(fn)
    }

    internal fun filterActiveRules(fn: IrFunction, fnView: FunctionView, file: IrFile): List<ConfiguredRule> =
        configuredRules.filter { cfg ->
            val r = cfg.rule as SymbolicRule
            (r.predicates.isEmpty() || r.predicates.all { it(fnView) }) &&
                !DiagnosticHelper.isSuppressed(fn, file, r.ref.id)
        }

    internal fun hasRelevantEvents(fn: IrFunction, activeRules: List<ConfiguredRule>): Boolean {
        val body = fn.body ?: return false
        var needsNumeric = false
        var needsDivOrRem = false
        var needsCheck = false
        var needsCalleePre = false
        var needsLoopInv = false
        var needsPost = false
        val watchedCalls = mutableListOf<CallableRef>()

        for (cfg in activeRules) {
            val r = cfg.rule as SymbolicRule
            if (r.numericHandlers.isNotEmpty()) needsNumeric = true
            if (r.divOrRemHandlers.isNotEmpty()) needsDivOrRem = true
            if (r.checkHandlers.isNotEmpty()) needsCheck = true
            if (r.calleePreconditionHandlers.isNotEmpty()) needsCalleePre = true
            if (r.loopInvariantHandlers.isNotEmpty()) needsLoopInv = true
            if (r.postconditionHandlers.isNotEmpty()) needsPost = true
            for ((matcher, _) in r.callHandlers) watchedCalls += matcher
        }

        var found = false
        body.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (found) return
                    element.acceptChildren(this, null)
                }

                override fun visitCall(expression: IrCall) {
                    if (found) return
                    val callee = expression.symbol.owner
                    val fq = callee.fqNameWhenAvailable?.asString() ?: ""
                    val name = callee.name.asString()

                    if (needsCheck && fq == KOTLIN_CHECK_FQ) {
                        found = true
                        return
                    }
                    if (needsLoopInv && fq == LEVEL_INVARIANT_FQ) {
                        found = true
                        return
                    }
                    if (needsPost && fq == LEVEL_ENSURES_FQ) {
                        found = true
                        return
                    }
                    if ((needsNumeric || needsDivOrRem) && expression.arguments.size >= 2) {
                        val args = expression.arguments.filterNotNull()
                        if (args.size == 2 && isBuiltinNumericOp(fq, name, args[0].type, args[1].type)) {
                            if (needsNumeric || name == "div" || name == "rem") {
                                found = true
                                return
                            }
                        }
                    }
                    if (watchedCalls.isNotEmpty() && watchedCalls.any { SymbolMatcher.matchesCallable(callee, it) }) {
                        found = true
                        return
                    }
                    if (needsCalleePre && callee != fn) {
                        val contracts = getCachedCalleeContracts(callee)
                        if (contracts != null && contracts.first.isNotEmpty()) {
                            found = true
                            return
                        }
                    }

                    super.visitCall(expression)
                }
            },
            null
        )
        return found
    }

    internal fun getCachedCalleeContracts(fn: IrFunction): Pair<List<Formula>, List<Formula>>? {
        if (calleeContractsCache.containsKey(fn)) return calleeContractsCache[fn]
        val computed = computeStdlibCalleeContracts(fn)
        calleeContractsCache[fn] = computed
        return computed
    }

    private fun computeStdlibCalleeContracts(fn: IrFunction): Pair<List<Formula>, List<Formula>>? {
        val block = fn.body as? IrBlockBody ?: return null
        val paramEnv = LinkedHashMap<IrValueDeclaration, SymExpr>()
        for (p in fn.parameters) {
            if (p.kind == IrParameterKind.Regular || p.kind == IrParameterKind.Context) {
                paramEnv[p] = SymVar(p.name.asString())
            }
        }
        val helperExplorer = SymbolicExplorer(
            analyzer = this,
            messageCollector = messageCollector,
            currentFn = fn,
            fnView = FunctionView(
                name = fn.name.asString(),
                fqName = fn.fqNameWhenAvailable?.asString() ?: fn.name.asString(),
                isSuspend = (fn as? IrSimpleFunction)?.isSuspend == true,
                hasBody = true,
                element = object : LevelElement {
                    override val location: SourceLocation? = null
                    override val description: String = fn.name.asString()
                }
            ),
            file = null,
            paramNames = paramEnv.keys.map { it.name.asString() }.toSet(),
            activeRules = emptyList()
        )
        val helperState = SymState(env = paramEnv, pathConditions = emptyList(), terminated = false)
        val reqs = mutableListOf<Formula>()
        for (stmt in block.statements) {
            val call = stmt as? IrCall ?: break
            if (call.symbol.owner.fqNameWhenAvailable?.asString() != KOTLIN_REQUIRE_FQ) break
            val condArg = call.arguments.firstOrNull() ?: break
            val cond = helperExplorer.formulas.analyzeCondition(condArg, helperState)
            if (cond.positive.isEmpty()) break
            reqs += cond.positive
        }

        val enss = mutableListOf<Formula>()
        val stmts = block.statements
        val retStmt = stmts.lastOrNull() as? IrReturn
        val retCall = retStmt?.value as? IrCall
        if (retCall != null && retCall.symbol.owner.fqNameWhenAvailable?.asString() == LEVEL_ENSURES_FQ) {
            val args = retCall.arguments.filterNotNull()
            if (args.size >= 2) {
                val lambda = args[1] as? IrFunctionExpression
                if (lambda != null) {
                    helperExplorer.formulas.extractOneArgLambdaFormula(lambda, SymVar("result"), helperState)?.let { enss += it }
                }
            } else if (args.size == 1) {
                helperExplorer.formulas.extractZeroArgPredicateFormula(retCall, helperState)?.let { enss += it }
            }
        }
        val retVarDecl = (retStmt?.value as? IrGetValue)?.symbol?.owner
        if (retVarDecl != null) {
            val checkEnv = LinkedHashMap(paramEnv)
            checkEnv[retVarDecl] = SymVar("result")
            val checkState = helperState.copy(env = checkEnv)
            for (i in stmts.size - 2 downTo 0) {
                val call = stmts[i] as? IrCall ?: break
                if (call.symbol.owner.fqNameWhenAvailable?.asString() != KOTLIN_CHECK_FQ) break
                val condArg = call.arguments.firstOrNull() ?: break
                val cond = helperExplorer.formulas.analyzeCondition(condArg, checkState)
                if (cond.positive.isEmpty()) break
                enss += cond.positive
            }
        }
        if (reqs.isEmpty() && enss.isEmpty()) return null
        return reqs to enss
    }
}
