package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isByte
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isShort
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid

private const val KOTLIN_REQUIRE_FQ = "kotlin.require"
private const val KOTLIN_CHECK_FQ = "kotlin.check"
private const val LEVEL_INVARIANT_FQ = "com.zxhhyj.level.contracts.invariant"
private const val LEVEL_ENSURES_FQ = "com.zxhhyj.level.contracts.ensures"
private const val LEVEL_FORALL_FQ = "com.zxhhyj.level.contracts.forAll"

private val NULL_SENTINEL = SymVar("__level_null_const", isOpaque = true)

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
        val explorer = Explorer(fn, fnView, file, paramNames, activeRules)

        when (body) {
            is IrBlockBody -> explorer.execStatements(body.statements, initialState)
            is IrExpressionBody -> explorer.evalExpr(body.expression, initialState)
            else -> Unit
        }
    }

    private fun filterActiveRules(fn: IrFunction, fnView: FunctionView, file: IrFile): List<ConfiguredRule> =
        configuredRules.filter { cfg ->
            val r = cfg.rule as SymbolicRule
            (r.predicates.isEmpty() || r.predicates.all { it(fnView) }) &&
                !DiagnosticHelper.isSuppressed(fn, file, r.ref.id)
        }

    private fun hasRelevantEvents(fn: IrFunction, activeRules: List<ConfiguredRule>): Boolean {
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

    private fun getCachedCalleeContracts(fn: IrFunction): Pair<List<Formula>, List<Formula>>? {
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
        val helperExplorer = Explorer(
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
            val cond = helperExplorer.analyzeCondition(condArg, helperState)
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
                    helperExplorer.extractOneArgLambdaFormula(lambda, SymVar("result"), helperState)?.let { enss += it }
                }
            } else if (args.size == 1) {
                helperExplorer.extractZeroArgPredicateFormula(retCall, helperState)?.let { enss += it }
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
                val cond = helperExplorer.analyzeCondition(condArg, checkState)
                if (cond.positive.isEmpty()) break
                enss += cond.positive
            }
        }
        if (reqs.isEmpty() && enss.isEmpty()) return null
        return reqs to enss
    }

    private fun isBuiltinNumericOp(
        fqName: String,
        name: String,
        leftType: IrType,
        rightType: IrType
    ): Boolean {
        if (name !in setOf("plus", "minus", "times", "div", "rem")) return false
        if (fqName.startsWith("kotlin.Int.") ||
            fqName.startsWith("kotlin.Long.") ||
            fqName.startsWith("kotlin.Short.") ||
            fqName.startsWith("kotlin.Byte.")
        ) {
            return true
        }
        return leftType.isIntegerType() && rightType.isIntegerType()
    }

    private fun IrType.isIntegerType(): Boolean =
        isInt() || isLong() || isShort() || isByte()

    private fun IrType.isIntegerOrNullableInteger(): Boolean {
        val nn = makeNotNull()
        return nn.isInt() || nn.isLong() || nn.isShort() || nn.isByte()
    }

    private data class SymState(
        val env: Map<IrValueDeclaration, SymExpr>,
        val pathConditions: List<Formula>,
        val terminated: Boolean
    )

    private data class ConditionAnalysis(
        val exact: Formula?,
        val positive: List<Formula>,
        val negative: List<Formula>
    )

    private data class BranchOutcome(
        val guard: Formula?,
        val deltaConds: List<Formula>,
        val state: SymState,
        val result: SymExpr
    )

    private class MutableStateHolder(var state: SymState)

    private inner class Explorer(
        private val currentFn: IrFunction,
        private val fnView: FunctionView,
        private val file: IrFile?,
        private val paramNames: Set<String>,
        private val activeRules: List<ConfiguredRule>
    ) {
        private var opaqueCounter = 0

        private fun freshOpaque(prefix: String): SymVar =
            SymVar("${prefix}_${opaqueCounter++}", isOpaque = true)

        private fun freshCalleeVar(prefix: String): SymVar =
            SymVar("${prefix}_${opaqueCounter++}", isOpaque = false)

        private fun isNullVar(v: SymVar): SymVar =
            SymVar("__isnull_${v.name}", isOpaque = v.isOpaque)

        private fun makeContext(
            cfg: ConfiguredRule,
            mutableState: MutableStateHolder
        ): SymbolicContext = object : SymbolicContext {
            override val fn: FunctionView = fnView

            override fun prove(
                goal: Formula,
                at: LevelElement,
                message: String,
                kind: String,
                extraAssumptions: List<Formula>,
                overrideAssumptions: List<Formula>?,
                reportUnknown: Boolean?
            ): ProofResult {
                val assumptions = (overrideAssumptions ?: mutableState.state.pathConditions) + extraAssumptions
                val rule = cfg.rule as SymbolicRule
                val res = SmtSolver.prove(assumptions, goal, paramNames, rule.solverMode)
                val targetFile = file ?: return res
                when (res) {
                    is ProofResult.Proved -> Unit
                    is ProofResult.Disproved -> {
                        val ceText = res.counterexample.entries.joinToString(", ") { "${it.key} = ${it.value}" }
                        val details = buildString {
                            appendLine("  Kind:             $kind")
                            appendLine("  Path assumptions: ${assumptions.joinToString(" && ") { it.toPrettyString() }.ifEmpty { "true" }}")
                            appendLine("  Required goal:    ${goal.toPrettyString()}")
                            append("  Counterexample:   $ceText")
                        }
                        DiagnosticHelper.report(
                            messageCollector,
                            cfg.severity,
                            cfg.rule.ref.id,
                            "${currentFn.name.asString()} FAILED [$kind]: $message",
                            at,
                            targetFile,
                            details
                        )
                    }
                    is ProofResult.Unknown -> {
                        val shouldReport = reportUnknown ?: rule.reportUnknown
                        if (shouldReport) {
                            DiagnosticHelper.report(
                                messageCollector,
                                Severity.WARN,
                                cfg.rule.ref.id,
                                "${currentFn.name.asString()} UNPROVED [$kind]: $message (${res.reason})",
                                at,
                                targetFile
                            )
                        }
                    }
                }
                return res
            }

            override fun assume(formula: Formula) {
                mutableState.state = mutableState.state.copy(
                    pathConditions = mutableState.state.pathConditions + formula
                )
            }

            override fun report(at: LevelElement, message: String, details: String?) {
                val targetFile = file ?: return
                DiagnosticHelper.report(
                    messageCollector,
                    cfg.severity,
                    cfg.rule.ref.id,
                    message,
                    at,
                    targetFile,
                    details
                )
            }
        }

        private fun levelElement(el: IrElement): LevelElement {
            val f = file
            return if (f != null) {
                IrLevelElement(el, f)
            } else {
                object : LevelElement {
                    override val location: SourceLocation? = null
                    override val description: String = el.toString()
                }
            }
        }

        fun execStatements(statements: List<IrStatement>, state: SymState): SymState {
            var current = state
            for (stmt in statements) {
                if (current.terminated) break
                current = execStatement(stmt, current)
            }
            return current
        }

        private fun execStatement(stmt: IrStatement, state: SymState): SymState = when (stmt) {
            is IrVariable -> {
                val init = stmt.initializer
                if (init == null) {
                    state.copy(env = state.env + (stmt to freshOpaque(stmt.name.asString())))
                } else {
                    val (st, expr) = evalExpr(init, state)
                    if (st.terminated) st else st.copy(env = st.env + (stmt to expr))
                }
            }
            is IrSetValue -> {
                val target = stmt.symbol.owner
                val (st, expr) = evalExpr(stmt.value, state)
                if (st.terminated) st else st.copy(env = st.env + (target to expr))
            }
            is IrReturn -> {
                if (stmt.returnTargetSymbol != currentFn.symbol) {
                    state
                } else {
                    val (st, _) = evalExpr(stmt.value, state)
                    st.copy(terminated = true)
                }
            }
            is IrThrow -> {
                val (st, _) = evalExpr(stmt.value, state)
                st.copy(terminated = true)
            }
            is IrWhileLoop -> execWhileLoop(stmt, state)
            is IrExpression -> evalExpr(stmt, state).first
            else -> state
        }

        private fun execWhileLoop(loop: IrWhileLoop, state: SymState): SymState {
            val bodyStmts = when (val b = loop.body) {
                is IrBlock -> b.statements
                null -> emptyList()
                else -> listOf(b)
            }
            val assignedDecls = collectAssignedDecls(loop.body)
            val mutatedVarNames = assignedDecls.flatMap { decl ->
                val mapped = (state.env[decl] as? SymVar)?.name
                listOfNotNull(decl.name.asString(), mapped)
            }.toSet()
            val invariantOuterConditions = state.pathConditions.filter { cond ->
                val vars = linkedSetOf<String>()
                collectFormulaVarNames(cond, vars)
                vars.none { it in mutatedVarNames }
            }

            val invCall = bodyStmts.firstOrNull() as? IrCall
            val hasInvariant = invCall?.symbol?.owner?.fqNameWhenAvailable?.asString() == LEVEL_INVARIANT_FQ

            if (!hasInvariant) {
                val havocEnv = LinkedHashMap(state.env)
                for (decl in assignedDecls) {
                    havocEnv[decl] = SymVar("${decl.name.asString()}_loop_${opaqueCounter++}")
                }
                val bodyBase = state.copy(env = havocEnv, pathConditions = invariantOuterConditions)
                val condAnalysis = analyzeCondition(loop.condition, bodyBase)
                // Analyze loop body once under havoc'd mutated variables so checks/divisions inside
                // loops without explicit invariants are still inspected.
                val bodyStart = bodyBase.copy(
                    pathConditions = invariantOuterConditions + condAnalysis.positive
                )
                execStatements(bodyStmts, bodyStart)

                val postEnv = LinkedHashMap(state.env)
                for (decl in assignedDecls) {
                    postEnv[decl] = SymVar("${decl.name.asString()}_post_${opaqueCounter++}")
                }
                val postBase = state.copy(env = postEnv, pathConditions = invariantOuterConditions)
                val postCond = analyzeCondition(loop.condition, postBase).negative
                return postBase.copy(pathConditions = invariantOuterConditions + postCond)
            }

            val entryGoal = extractZeroArgPredicateFormula(invCall, state) ?: return state

            val havocEnv = LinkedHashMap(state.env)
            for (decl in assignedDecls) {
                havocEnv[decl] = SymVar("${decl.name.asString()}_loop_${opaqueCounter++}")
            }
            val preStepBase = state.copy(env = havocEnv, pathConditions = invariantOuterConditions)
            val invAssume = extractZeroArgPredicateFormula(invCall, preStepBase) ?: return state
            val condAssume = analyzeCondition(loop.condition, preStepBase).positive
            val stepStart = preStepBase.copy(
                pathConditions = invariantOuterConditions + listOf(invAssume) + condAssume
            )
            val postStepState = execStatements(bodyStmts.drop(1), stepStart)
            val stepObligations = mutableListOf<LoopStepObligation>()
            if (!postStepState.terminated) {
                val stepGoal = extractZeroArgPredicateFormula(invCall, postStepState)
                if (stepGoal != null) {
                    stepObligations += LoopStepObligation(postStepState.pathConditions, stepGoal)
                }
            }

            val holder = MutableStateHolder(state)
            val loopEv = LoopInvariantEvent(
                entryGoal = entryGoal,
                stepObligations = stepObligations,
                element = levelElement(invCall)
            )
            for (cfg in activeRules) {
                val rRule = cfg.rule as SymbolicRule
                val ctx = makeContext(cfg, holder)
                rRule.loopInvariantHandlers.forEach { it(ctx, loopEv) }
            }

            val postEnv = LinkedHashMap(state.env)
            for (decl in assignedDecls) {
                postEnv[decl] = SymVar("${decl.name.asString()}_post_${opaqueCounter++}")
            }
            val postBase = state.copy(env = postEnv)
            val postInv = extractZeroArgPredicateFormula(invCall, postBase)
            val postCond = analyzeCondition(loop.condition, postBase).negative
            return postBase.copy(
                pathConditions = invariantOuterConditions + listOfNotNull(postInv) + postCond
            )
        }

        private fun collectAssignedDecls(root: IrElement?): Set<IrValueDeclaration> {
            if (root == null) return emptySet()
            val out = linkedSetOf<IrValueDeclaration>()
            root.accept(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildren(this, null)
                    }

                    override fun visitSetValue(expression: IrSetValue) {
                        out += expression.symbol.owner
                        super.visitSetValue(expression)
                    }
                },
                null
            )
            return out
        }

        fun evalExpr(expr: IrExpression, state: SymState): Pair<SymState, SymExpr> {
            if (state.terminated) return state to freshOpaque("dead")
            return when (expr) {
                is IrConst -> {
                    val raw = expr.value
                    if (raw == null) return state to NULL_SENTINEL
                    val v = when (raw) {
                        is Int -> raw.toLong()
                        is Long -> raw
                        is Short -> raw.toLong()
                        is Byte -> raw.toLong()
                        else -> return state to freshOpaque("const")
                    }
                    state to SymConst(v)
                }
                is IrGetValue -> {
                    val sym = state.env[expr.symbol.owner] ?: SymVar(expr.symbol.owner.name.asString())
                    state to sym
                }
                is IrTypeOperatorCall -> evalExpr(expr.argument, state)
                is IrReturn -> execStatement(expr, state) to freshOpaque("ret")
                is IrThrow -> execStatement(expr, state) to freshOpaque("throw")
                is IrBlock -> evalBlock(expr, state)
                is IrWhen -> evalWhen(expr, state)
                is IrCall -> evalCall(expr, state)
                is IrTry -> evalTry(expr, state)
                is IrFunctionExpression -> {
                    analyzeNestedLambda(expr, state)
                    state to freshOpaque("lambda")
                }
                else -> state to freshOpaque("expr")
            }
        }

        private fun evalTry(tryExpr: IrTry, state: SymState): Pair<SymState, SymExpr> {
            val (tryState, tryRes) = evalExpr(tryExpr.tryResult, state)
            for (catchClause in tryExpr.catches) {
                evalExpr(catchClause.result, state)
            }
            val finallyExpr = tryExpr.finallyExpression
            if (finallyExpr != null) {
                val (finState, _) = evalExpr(finallyExpr, if (tryState.terminated) state else tryState)
                return finState to tryRes
            }
            return tryState to tryRes
        }

        private fun evalBlock(block: IrBlock, state: SymState): Pair<SymState, SymExpr> {
            val stmts = block.statements
            if (stmts.isEmpty()) return state to freshOpaque("empty")
            val afterPrefix = execStatements(stmts.dropLast(1), state)
            if (afterPrefix.terminated) return afterPrefix to freshOpaque("dead")
            return when (val last = stmts.last()) {
                is IrExpression -> evalExpr(last, afterPrefix)
                else -> execStatement(last, afterPrefix) to freshOpaque("unit")
            }
        }

        private fun evalWhen(whenExpr: IrWhen, state: SymState): Pair<SymState, SymExpr> {
            val baseCondCount = state.pathConditions.size
            val outcomes = mutableListOf<BranchOutcome>()
            var runningState = state
            val prevNegations = mutableListOf<Formula>()
            var exhausted = false

            for (branch in whenExpr.branches) {
                if (runningState.terminated) {
                    exhausted = true
                    break
                }
                val isElse = branch is IrElseBranch || (branch.condition as? IrConst)?.value == true
                if (isElse) {
                    val branchBaseCount = runningState.pathConditions.size
                    val (bState, bRes) = evalExpr(branch.result, runningState)
                    if (!bState.terminated) {
                        outcomes += BranchOutcome(
                            guard = if (prevNegations.isEmpty()) null else conjoin(prevNegations),
                            deltaConds = bState.pathConditions.drop(branchBaseCount),
                            state = bState,
                            result = bRes
                        )
                    }
                    exhausted = true
                    break
                }

                val condAnalysis = analyzeCondition(branch.condition, runningState)
                if (condAnalysis.exact == null && condAnalysis.positive.isEmpty() && condAnalysis.negative.isEmpty()) {
                    // Ensure side-effecting expressions/calls inside unmodeled conditions are still checked.
                    val (condSt, _) = evalExpr(branch.condition, runningState)
                    runningState = condSt
                    if (runningState.terminated) {
                        exhausted = true
                        break
                    }
                }

                val trueConds = if (condAnalysis.positive.isEmpty()) {
                    runningState.pathConditions
                } else {
                    runningState.pathConditions + condAnalysis.positive
                }
                val trueReachable = condAnalysis.positive.isEmpty() || SmtSolver.isSatisfiable(trueConds)
                if (trueReachable) {
                    val branchBaseCount = trueConds.size
                    val branchStart = runningState.copy(pathConditions = trueConds)
                    val (bState, bRes) = evalExpr(branch.result, branchStart)
                    if (!bState.terminated) {
                        val guardParts = prevNegations + condAnalysis.positive
                        outcomes += BranchOutcome(
                            guard = if (guardParts.isEmpty()) null else conjoin(guardParts),
                            deltaConds = bState.pathConditions.drop(branchBaseCount),
                            state = bState,
                            result = bRes
                        )
                    }
                }

                if (condAnalysis.negative.isNotEmpty()) {
                    val falseConds = runningState.pathConditions + condAnalysis.negative
                    if (!SmtSolver.isSatisfiable(falseConds)) {
                        exhausted = true
                        break
                    }
                    runningState = runningState.copy(pathConditions = falseConds)
                    prevNegations += condAnalysis.negative
                }
            }

            if (!exhausted && !runningState.terminated) {
                outcomes += BranchOutcome(
                    guard = if (prevNegations.isEmpty()) null else conjoin(prevNegations),
                    deltaConds = emptyList(),
                    state = runningState,
                    result = freshOpaque("unit")
                )
            }

            return mergeBranchOutcomes(whenExpr, state, baseCondCount, outcomes)
        }

        private fun mergeBranchOutcomes(
            whenExpr: IrWhen,
            baseState: SymState,
            baseCondCount: Int,
            outcomes: List<BranchOutcome>
        ): Pair<SymState, SymExpr> {
            if (outcomes.isEmpty()) {
                return baseState.copy(terminated = true) to freshOpaque("dead")
            }
            if (outcomes.size == 1) {
                return outcomes[0].state to outcomes[0].result
            }

            // Collect outer-scope variables modified differently across surviving branches.
            val mergedEnv = LinkedHashMap(baseState.env)
            val interestingVars = LinkedHashMap<IrValueDeclaration, SymVar>()
            for (decl in baseState.env.keys) {
                val values = outcomes.map { it.state.env[decl] ?: baseState.env.getValue(decl) }
                if (values.all { it == values[0] }) {
                    mergedEnv[decl] = values[0]
                    continue
                }
                val constrainedVarNames = linkedSetOf<String>()
                for (o in outcomes) {
                    o.deltaConds.forEach { collectFormulaVarNames(it, constrainedVarNames) }
                    o.guard?.let { collectFormulaVarNames(it, constrainedVarNames) }
                }
                val isInteresting = values.any { v -> isMeaningfulExpr(v, constrainedVarNames) }
                if (isInteresting) {
                    val phi = SymVar("${decl.name.asString()}_phi_${opaqueCounter++}", isOpaque = false)
                    mergedEnv[decl] = phi
                    interestingVars[decl] = phi
                } else {
                    mergedEnv[decl] = freshOpaque("${decl.name.asString()}_phi")
                }
            }

            // Decide how to merge the `when` expression result.
            val results = outcomes.map { it.result }
            val resultIsUnit = whenExpr.type.isUnit()
            val resultIsIntLike = whenExpr.type.isIntegerOrNullableInteger()
            val anyNullResult = results.any { it == NULL_SENTINEL }
            val trackResNull = !resultIsUnit && resultIsIntLike && (anyNullResult || whenExpr.type.isNullable())

            val constrainedInOutcomes = linkedSetOf<String>()
            for (o in outcomes) {
                o.deltaConds.forEach { collectFormulaVarNames(it, constrainedInOutcomes) }
                o.guard?.let { collectFormulaVarNames(it, constrainedInOutcomes) }
            }

            val mergedRes: SymExpr
            val resPhi: SymVar?
            if (results.all { it == results[0] }) {
                mergedRes = results[0]
                resPhi = null
            } else if (!resultIsUnit && resultIsIntLike &&
                (trackResNull || results.any { isMeaningfulExpr(it, constrainedInOutcomes) })
            ) {
                val phi = SymVar("when_${opaqueCounter++}", isOpaque = false)
                mergedRes = phi
                resPhi = phi
            } else {
                mergedRes = freshOpaque("when")
                resPhi = null
            }

            val hasAnyDelta = outcomes.any { it.deltaConds.isNotEmpty() }
            if (interestingVars.isEmpty() && resPhi == null && !hasAnyDelta) {
                // None of the surviving branches changed any tracked integer/nullable state.
                return SymState(
                    env = mergedEnv,
                    pathConditions = baseState.pathConditions.take(baseCondCount),
                    terminated = false
                ) to mergedRes
            }

            val branchDisjuncts = mutableListOf<Formula>()
            for (o in outcomes) {
                val parts = mutableListOf<Formula>()
                if (o.guard != null && o.guard !is FTrue) parts += o.guard
                parts += o.deltaConds

                for ((decl, phi) in interestingVars) {
                    val branchVal = o.state.env[decl] ?: baseState.env.getValue(decl)
                    if (branchVal == NULL_SENTINEL) {
                        parts += isNullVar(phi) eq 1L
                    } else {
                        parts += phi eq branchVal
                    }
                }

                if (resPhi != null) {
                    if (o.result == NULL_SENTINEL) {
                        parts += isNullVar(resPhi) eq 1L
                    } else {
                        if (trackResNull) {
                            parts += isNullVar(resPhi) eq 0L
                        }
                        parts += resPhi eq o.result
                    }
                }

                branchDisjuncts += if (parts.isEmpty()) FTrue else conjoin(parts)
            }

            val mergedConds = ArrayList<Formula>(baseCondCount + 1)
            mergedConds.addAll(baseState.pathConditions.take(baseCondCount))
            if (branchDisjuncts.none { it is FTrue }) {
                mergedConds += disjoin(branchDisjuncts)
            }

            return SymState(env = mergedEnv, pathConditions = mergedConds, terminated = false) to mergedRes
        }

        private fun isMeaningfulExpr(expr: SymExpr, referencedVars: Set<String>): Boolean = when (expr) {
            is SymConst -> true
            is SymVar -> expr != NULL_SENTINEL && (!expr.isOpaque || expr.name in referencedVars)
            is SymNeg, is SymAdd, is SymSub, is SymMul, is SymDiv, is SymMod -> true
        }

        private fun evalCall(call: IrCall, state: SymState): Pair<SymState, SymExpr> {
            val callee = call.symbol.owner
            val fq = callee.fqNameWhenAvailable?.asString() ?: ""
            val name = callee.name.asString()
            val args = call.arguments.filterNotNull()

            if (fq == KOTLIN_REQUIRE_FQ && args.isNotEmpty()) {
                val cond = analyzeCondition(args[0], state)
                val next = if (cond.positive.isNotEmpty()) {
                    state.copy(pathConditions = state.pathConditions + cond.positive)
                } else {
                    state
                }
                return next to freshOpaque("unit")
            }

            if (fq == KOTLIN_CHECK_FQ && args.isNotEmpty()) {
                val cond = analyzeCondition(args[0], state)
                val checkFormula = cond.exact ?: if (cond.positive.isNotEmpty()) conjoin(cond.positive) else null
                if (checkFormula != null) {
                    val holder = MutableStateHolder(state)
                    val ev = StdlibCheckEvent(checkFormula, levelElement(call))
                    for (cfg in activeRules) {
                        val r = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        r.checkHandlers.forEach { it(ctx, ev) }
                    }
                    return holder.state.copy(
                        pathConditions = holder.state.pathConditions + cond.positive
                    ) to freshOpaque("unit")
                }
                return state to freshOpaque("unit")
            }

            if (fq == LEVEL_ENSURES_FQ && args.isNotEmpty()) {
                return handleEnsuresCall(call, args, state)
            }

            if (fq == LEVEL_INVARIANT_FQ && args.isNotEmpty()) {
                val lambda = args.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression
                if (lambda != null) analyzedLambdas.add(lambda.function)
                val cond = extractZeroArgPredicateFormula(call, state)
                val next = if (cond != null) state.copy(pathConditions = state.pathConditions + cond) else state
                return next to freshOpaque("unit")
            }

            if (args.size == 1 && name == "unaryMinus") {
                val (st, a) = evalExpr(args[0], state)
                return st to SymNeg(a)
            }
            if (args.size == 1 && name == "unaryPlus") {
                return evalExpr(args[0], state)
            }

            // Lossless integer widening conversions (e.g. Int.toLong(), Short.toInt()).
            if (args.size == 1 && isLosslessIntegerConversion(name, args[0].type, call.type)) {
                return evalExpr(args[0], state)
            }

            // Builtin integer arithmetic ops.
            if (args.size == 2 && isBuiltinNumericOp(fq, name, args[0].type, args[1].type)) {
                val bitWidth = if (args[0].type.isLong() || args[1].type.isLong()) 64 else 32
                val (st1, l) = evalExpr(args[0], state)
                val (st2, r) = evalExpr(args[1], st1)
                val kind = when (name) {
                    "plus" -> NumericOpKind.ADD
                    "minus" -> NumericOpKind.SUB
                    "times" -> NumericOpKind.MUL
                    "div" -> NumericOpKind.DIV
                    "rem" -> NumericOpKind.REM
                    else -> null
                }
                val holder = MutableStateHolder(st2)
                if (kind != null) {
                    val ev = NumericOpEvent(kind, bitWidth, l, r, levelElement(call))
                    for (cfg in activeRules) {
                        val rRule = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        rRule.numericHandlers.forEach { it(ctx, ev) }
                        if (kind == NumericOpKind.DIV || kind == NumericOpKind.REM) {
                            rRule.divOrRemHandlers.forEach { it(ctx, ev) }
                        }
                    }
                }
                val resExpr = when (kind) {
                    NumericOpKind.ADD -> SymAdd(l, r)
                    NumericOpKind.SUB -> SymSub(l, r)
                    NumericOpKind.MUL -> SymMul(l, r)
                    NumericOpKind.DIV -> SymDiv(l, r)
                    NumericOpKind.REM -> {
                        val divisorPositive = SmtSolver.prove(
                            holder.state.pathConditions,
                            r gt 0L,
                            paramNames
                        ) is ProofResult.Proved
                        if (divisorPositive) {
                            val remVar = freshOpaque("rem")
                            val dividendNonNeg = SmtSolver.prove(
                                holder.state.pathConditions,
                                l ge 0L,
                                paramNames
                            ) is ProofResult.Proved
                            val bounds = if (dividendNonNeg) {
                                listOf(remVar ge 0L, remVar lt r)
                            } else {
                                listOf(remVar gt -r, remVar lt r)
                            }
                            holder.state = holder.state.copy(
                                pathConditions = holder.state.pathConditions + bounds
                            )
                            remVar
                        } else {
                            SymMod(l, r)
                        }
                    }
                    null -> freshOpaque(name)
                }
                return holder.state to resExpr
            }

            // Common Kotlin stdlib integer bounding functions: coerceAtLeast / coerceAtMost / coerceIn / max / min / abs.
            val stdlibMath = tryEvalStdlibIntegerBound(fq, name, args, call.type, state)
            if (stdlibMath != null) return stdlibMath

            // Evaluate arguments (inheriting enclosing state into nested lambdas), dispatch custom
            // symbolic call handlers, and apply callee stdlib contracts.
            val (st, symArgs) = evalArgList(args, state)
            val holder = MutableStateHolder(st)
            val symCallEv = SymbolicCallEvent(callee.name.asString(), symArgs, levelElement(call))
            for (cfg in activeRules) {
                val rRule = cfg.rule as SymbolicRule
                val ctx = makeContext(cfg, holder)
                for ((matcher, handler) in rRule.callHandlers) {
                    if (SymbolMatcher.matchesCallable(callee, matcher)) {
                        ctx.handler(symCallEv)
                    }
                }
            }

            val calleeContracts = if (callee != currentFn) getCachedCalleeContracts(callee) else null
            if (calleeContracts != null && symArgs.size == callee.parameters.size) {
                val paramMap = callee.parameters.mapIndexed { idx, p ->
                    p.name.asString() to symArgs[idx]
                }.toMap()

                for (req in calleeContracts.first) {
                    val instantiated = req.substitute(paramMap)
                    val preEv = CalleePreconditionEvent(
                        calleeName = callee.name.asString(),
                        requiredFormula = instantiated,
                        element = levelElement(call)
                    )
                    for (cfg in activeRules) {
                        val rRule = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        rRule.calleePreconditionHandlers.forEach { it(ctx, preEv) }
                    }
                }

                val retSym = freshCalleeVar("ret_${callee.name.asString()}")
                val ensEnv = paramMap + ("result" to retSym)
                val assumedEns = calleeContracts.second.map { it.substitute(ensEnv) }
                return holder.state.copy(pathConditions = holder.state.pathConditions + assumedEns) to retSym
            }
            return holder.state to freshOpaque("call_$name")
        }

        private fun isLosslessIntegerConversion(name: String, fromType: IrType, toType: IrType): Boolean {
            if (!fromType.isIntegerType() || !toType.isIntegerType()) return false
            return when (name) {
                "toLong" -> true
                "toInt" -> fromType.isByte() || fromType.isShort() || fromType.isInt()
                "toShort" -> fromType.isByte() || fromType.isShort()
                "toByte" -> fromType.isByte()
                else -> false
            }
        }

        private fun tryEvalStdlibIntegerBound(
            fq: String,
            name: String,
            args: List<IrExpression>,
            returnType: IrType,
            state: SymState
        ): Pair<SymState, SymExpr>? {
            if (!returnType.isIntegerType()) return null

            if (args.size == 2 &&
                (fq == "kotlin.ranges.coerceAtLeast" || fq == "kotlin.math.max") &&
                args[0].type.isIntegerType() && args[1].type.isIntegerType()
            ) {
                val (st1, l) = evalExpr(args[0], state)
                val (st2, r) = evalExpr(args[1], st1)
                val res = freshCalleeVar(name)
                val conds = mutableListOf<Formula>(res ge l, res ge r)
                if (!containsOpaqueExpr(l) && !containsOpaqueExpr(r)) {
                    conds += FOr(res eq l, res eq r)
                }
                return st2.copy(pathConditions = st2.pathConditions + conds) to res
            }

            if (args.size == 2 &&
                (fq == "kotlin.ranges.coerceAtMost" || fq == "kotlin.math.min") &&
                args[0].type.isIntegerType() && args[1].type.isIntegerType()
            ) {
                val (st1, l) = evalExpr(args[0], state)
                val (st2, r) = evalExpr(args[1], st1)
                val res = freshCalleeVar(name)
                val conds = mutableListOf<Formula>(res le l, res le r)
                if (!containsOpaqueExpr(l) && !containsOpaqueExpr(r)) {
                    conds += FOr(res eq l, res eq r)
                }
                return st2.copy(pathConditions = st2.pathConditions + conds) to res
            }

            if (args.size == 3 &&
                fq == "kotlin.ranges.coerceIn" &&
                args[0].type.isIntegerType() && args[1].type.isIntegerType() && args[2].type.isIntegerType()
            ) {
                val (st1, v) = evalExpr(args[0], state)
                val (st2, lo) = evalExpr(args[1], st1)
                val (st3, hi) = evalExpr(args[2], st2)
                val res = freshCalleeVar("coerceIn")
                val conds = mutableListOf<Formula>()
                val loLeHi = SmtSolver.prove(st3.pathConditions, lo le hi, paramNames) is ProofResult.Proved
                if (loLeHi) {
                    conds += (res ge lo)
                    conds += (res le hi)
                } else {
                    conds += FImplies(lo le hi, FAnd(res ge lo, res le hi))
                }
                if (!containsOpaqueExpr(v) && !containsOpaqueExpr(lo) && !containsOpaqueExpr(hi)) {
                    conds += FOr(res eq v, FOr(res eq lo, res eq hi))
                }
                return st3.copy(pathConditions = st3.pathConditions + conds) to res
            }

            if (args.size == 1 && fq == "kotlin.math.abs" && args[0].type.isIntegerType()) {
                val (st1, x) = evalExpr(args[0], state)
                val res = freshCalleeVar("abs")
                val conds = mutableListOf<Formula>(res ge 0L, res ge x, res ge -x)
                if (!containsOpaqueExpr(x)) {
                    conds += FOr(res eq x, res eq -x)
                }
                return st1.copy(pathConditions = st1.pathConditions + conds) to res
            }

            return null
        }

        private fun containsOpaqueExpr(e: SymExpr): Boolean = when (e) {
            is SymConst -> false
            is SymVar -> e.isOpaque
            is SymNeg -> containsOpaqueExpr(e.inner)
            is SymAdd -> containsOpaqueExpr(e.left) || containsOpaqueExpr(e.right)
            is SymSub -> containsOpaqueExpr(e.left) || containsOpaqueExpr(e.right)
            is SymMul -> containsOpaqueExpr(e.left) || containsOpaqueExpr(e.right)
            is SymDiv -> true
            is SymMod -> true
        }

        private fun evalArgList(args: List<IrExpression>, state: SymState): Pair<SymState, List<SymExpr>> {
            var current = state
            val symArgs = ArrayList<SymExpr>(args.size)
            for (arg in args) {
                val (nextState, expr) = evalExpr(arg, current)
                current = nextState
                symArgs += expr
            }
            return current to symArgs
        }

        private fun analyzeNestedLambda(fnExpr: IrFunctionExpression, enclosingState: SymState) {
            val targetFile = file ?: return
            val lambdaFn = fnExpr.function
            if (lambdaFn.body == null || lambdaFn in analyzedLambdas) return
            analyzedLambdas.add(lambdaFn)

            val fqName = lambdaFn.fqNameWhenAvailable?.asString()
                ?: "${targetFile.packageFqName.asString()}.${lambdaFn.name.asString()}"
            val lambdaView = FunctionView(
                name = lambdaFn.name.asString(),
                fqName = fqName,
                isSuspend = lambdaFn.isSuspend,
                hasBody = true,
                element = IrLevelElement(lambdaFn, targetFile)
            )
            val lambdaRules = filterActiveRules(lambdaFn, lambdaView, targetFile)
            if (lambdaRules.isEmpty() || !hasRelevantEvents(lambdaFn, lambdaRules)) return

            // Inherit immutable outer bindings and path constraints; havoc captured mutable `var`s.
            val lambdaEnv = LinkedHashMap<IrValueDeclaration, SymExpr>()
            for ((decl, sym) in enclosingState.env) {
                if (decl is IrVariable && decl.isVar) {
                    lambdaEnv[decl] = SymVar("${decl.name.asString()}_cap_${opaqueCounter++}")
                } else {
                    lambdaEnv[decl] = sym
                }
            }
            val lambdaParams = lambdaFn.parameters.filter {
                it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context
            }
            val lambdaParamNames = LinkedHashSet(paramNames)
            for (p in lambdaParams) {
                val pName = p.name.asString()
                lambdaEnv[p] = SymVar(pName)
                lambdaParamNames += pName
            }

            val lambdaState = SymState(
                env = lambdaEnv,
                pathConditions = enclosingState.pathConditions,
                terminated = false
            )
            val childExplorer = Explorer(lambdaFn, lambdaView, targetFile, lambdaParamNames, lambdaRules)
            when (val body = lambdaFn.body) {
                is IrBlockBody -> childExplorer.execStatements(body.statements, lambdaState)
                is IrExpressionBody -> childExplorer.evalExpr(body.expression, lambdaState)
                else -> Unit
            }
        }

        fun analyzeCondition(expr: IrExpression, state: SymState): ConditionAnalysis {
            if (expr is IrConst) {
                val b = expr.value as? Boolean
                if (b != null) {
                    val f = if (b) FTrue else FFalse
                    val nf = if (b) FFalse else FTrue
                    return ConditionAnalysis(f, listOf(f), listOf(nf))
                }
            }
            if (expr is IrTypeOperatorCall) return analyzeCondition(expr.argument, state)
            if (expr is IrWhen && expr.branches.size == 2) {
                val b0 = expr.branches[0]
                val b1 = expr.branches[1]
                // Short-circuit `a && b`: when { a -> b; else -> false }
                if ((b1.result as? IrConst)?.value == false) {
                    val ca = analyzeCondition(b0.condition, state)
                    val rhsState = if (ca.positive.isEmpty()) state else state.copy(
                        pathConditions = state.pathConditions + ca.positive
                    )
                    val cb = analyzeCondition(b0.result, rhsState)
                    val exact = if (ca.exact != null && cb.exact != null) FAnd(ca.exact, cb.exact) else null
                    val positive = ca.positive + cb.positive
                    val negative = if (exact != null) listOf(FNot(exact)) else emptyList()
                    return ConditionAnalysis(exact, positive, negative)
                }
                // Short-circuit `a || b`: when { a -> true; else -> b }
                if ((b0.result as? IrConst)?.value == true) {
                    val ca = analyzeCondition(b0.condition, state)
                    val rhsState = if (ca.negative.isEmpty()) state else state.copy(
                        pathConditions = state.pathConditions + ca.negative
                    )
                    val cb = analyzeCondition(b1.result, rhsState)
                    val exact = if (ca.exact != null && cb.exact != null) FOr(ca.exact, cb.exact) else null
                    val positive = if (exact != null) listOf(exact) else emptyList()
                    val negative = ca.negative + cb.negative
                    return ConditionAnalysis(exact, positive, negative)
                }
                return ConditionAnalysis(null, emptyList(), emptyList())
            }
            if (expr !is IrCall) return ConditionAnalysis(null, emptyList(), emptyList())

            val callee = expr.symbol.owner
            val fq = callee.fqNameWhenAvailable?.asString() ?: ""
            val name = callee.name.asString()
            val args = expr.arguments.filterNotNull()

            if (fq == LEVEL_FORALL_FQ && args.size == 2) {
                val f = extractForAllFormula(args[0], args[1], state)
                return if (f != null) ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
                else ConditionAnalysis(null, emptyList(), emptyList())
            }
            if (args.size == 1 && name == "not") {
                val inner = analyzeCondition(args[0], state)
                return ConditionAnalysis(
                    exact = inner.exact?.let(::FNot),
                    positive = inner.negative,
                    negative = inner.positive
                )
            }
            if (args.size == 2) {
                val cmpOp = when (fq) {
                    "kotlin.internal.ir.less" -> CmpOp.LT
                    "kotlin.internal.ir.lessOrEqual" -> CmpOp.LE
                    "kotlin.internal.ir.greater" -> CmpOp.GT
                    "kotlin.internal.ir.greaterOrEqual" -> CmpOp.GE
                    "kotlin.internal.ir.EQEQ" -> CmpOp.EQ
                    else -> null
                }
                if (cmpOp != null) {
                    // Null equality checks (`x == null` / `null == x`).
                    if (cmpOp == CmpOp.EQ) {
                        val a0Null = (args[0] as? IrConst)?.value == null && args[0] is IrConst
                        val a1Null = (args[1] as? IrConst)?.value == null && args[1] is IrConst
                        if (a0Null || a1Null) {
                            val f = if (a0Null && a1Null) {
                                FTrue
                            } else {
                                val nonNullArg = if (a0Null) args[1] else args[0]
                                val (_, sym) = evalExpr(nonNullArg, state)
                                when (sym) {
                                    NULL_SENTINEL -> FTrue
                                    is SymVar -> isNullVar(sym) eq 1L
                                    else -> FFalse
                                }
                            }
                            return ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
                        }
                    }

                    val arg0Call = args[0] as? IrCall
                    val arg1Const = args[1] as? IrConst
                    if (arg0Call != null && arg0Call.symbol.owner.name.asString() == "compareTo" &&
                        arg1Const?.value == 0
                    ) {
                        val cmpArgs = arg0Call.arguments.filterNotNull()
                        if (cmpArgs.size == 2) {
                            val (st1, l) = evalExpr(cmpArgs[0], state)
                            val (_, r) = evalExpr(cmpArgs[1], st1)
                            val f = FCmp(l, cmpOp, r)
                            return ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
                        }
                    }
                    val (st1, l) = evalExpr(args[0], state)
                    val (_, r) = evalExpr(args[1], st1)
                    val f = FCmp(l, cmpOp, r)
                    return ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
                }
            }
            return ConditionAnalysis(null, emptyList(), emptyList())
        }

        private fun handleEnsuresCall(
            call: IrCall,
            args: List<IrExpression>,
            state: SymState
        ): Pair<SymState, SymExpr> {
            if (args.size == 1) {
                val lambda = args[0] as? IrFunctionExpression
                if (lambda != null) analyzedLambdas.add(lambda.function)
                val cond = extractZeroArgPredicateFormula(call, state)
                if (cond != null) {
                    val holder = MutableStateHolder(state)
                    val ev = PostconditionEvent(cond, levelElement(call))
                    for (cfg in activeRules) {
                        val rRule = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        rRule.postconditionHandlers.forEach { it(ctx, ev) }
                    }
                    return holder.state.copy(pathConditions = holder.state.pathConditions + cond) to freshOpaque("unit")
                }
                return state to freshOpaque("unit")
            }

            if (args.size >= 2) {
                val lambda = args[1] as? IrFunctionExpression
                if (lambda != null) analyzedLambdas.add(lambda.function)
                val (st, valueExpr) = evalExpr(args[0], state)
                val cond = if (lambda != null) {
                    extractOneArgLambdaFormula(lambda, valueExpr, st)
                } else {
                    null
                }
                if (cond != null) {
                    val holder = MutableStateHolder(st)
                    val ev = PostconditionEvent(cond, levelElement(call))
                    for (cfg in activeRules) {
                        val rRule = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        rRule.postconditionHandlers.forEach { it(ctx, ev) }
                    }
                    return holder.state.copy(pathConditions = holder.state.pathConditions + cond) to valueExpr
                }
                return st to valueExpr
            }
            return state to freshOpaque("unit")
        }

        fun extractZeroArgPredicateFormula(call: IrCall, state: SymState): Formula? {
            val lambda = call.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression
                ?: return null
            return extractLambdaReturnFormula(lambda, state)
        }

        fun extractOneArgLambdaFormula(
            lambda: IrFunctionExpression,
            argValue: SymExpr,
            state: SymState
        ): Formula? {
            val param = lambda.function.parameters.firstOrNull {
                it.kind == IrParameterKind.Regular
            } ?: return extractLambdaReturnFormula(lambda, state)
            val childState = state.copy(env = state.env + (param to argValue))
            return extractLambdaReturnFormula(lambda, childState)
        }

        private fun extractLambdaReturnFormula(lambda: IrFunctionExpression, state: SymState): Formula? {
            val body = lambda.function.body
            val retExpr = when (body) {
                is IrExpressionBody -> body.expression
                is IrBlockBody -> (body.statements.singleOrNull() as? IrReturn)?.value
                else -> null
            } ?: return null
            val cond = analyzeCondition(retExpr, state)
            return cond.exact ?: if (cond.positive.isNotEmpty()) conjoin(cond.positive) else null
        }

        private fun extractForAllFormula(
            rangeExpr: IrExpression,
            lambdaExpr: IrExpression,
            state: SymState
        ): Formula? {
            val lambda = lambdaExpr as? IrFunctionExpression ?: return null
            analyzedLambdas.add(lambda.function)
            val param = lambda.function.parameters.firstOrNull {
                it.kind == IrParameterKind.Regular
            } ?: return null
            val (lo, hi) = extractIntRangeBounds(rangeExpr, state) ?: return null
            val varName = "${param.name.asString()}_q_${opaqueCounter++}"
            val childState = state.copy(env = state.env + (param to SymVar(varName)))
            val bodyFormula = extractLambdaReturnFormula(lambda, childState) ?: return null
            return FForAll(varName, lo, hi, bodyFormula)
        }

        private fun extractIntRangeBounds(rangeExpr: IrExpression, state: SymState): Pair<SymExpr, SymExpr>? {
            val call = rangeExpr as? IrCall ?: return null
            val fq = call.symbol.owner.fqNameWhenAvailable?.asString() ?: ""
            val args = call.arguments.filterNotNull()
            if (args.size != 2) return null
            val (st1, lo) = evalExpr(args[0], state)
            val (_, hi) = evalExpr(args[1], st1)
            return when (fq) {
                "kotlin.ranges.until" -> {
                    val loVal = lo.evaluate(emptyMap())?.let(::SymConst) ?: lo
                    val hiVal = hi.evaluate(emptyMap())?.let(::SymConst) ?: hi
                    loVal to hiVal
                }
                "kotlin.Int.rangeTo", "kotlin.Long.rangeTo" -> {
                    val loVal = lo.evaluate(emptyMap())?.let(::SymConst) ?: lo
                    val hiVal = hi.evaluate(emptyMap())?.let { SymConst(it + 1L) } ?: (hi + 1L)
                    loVal to hiVal
                }
                else -> null
            }
        }

        private fun collectFormulaVarNames(f: Formula, out: MutableSet<String>) {
            when (f) {
                is FTrue, is FFalse -> Unit
                is FNot -> collectFormulaVarNames(f.inner, out)
                is FAnd -> { collectFormulaVarNames(f.left, out); collectFormulaVarNames(f.right, out) }
                is FOr -> { collectFormulaVarNames(f.left, out); collectFormulaVarNames(f.right, out) }
                is FImplies -> { collectFormulaVarNames(f.premise, out); collectFormulaVarNames(f.conclusion, out) }
                is FCmp -> { collectExprVarNames(f.left, out); collectExprVarNames(f.right, out) }
                is FForAll -> {
                    collectExprVarNames(f.lower, out)
                    collectExprVarNames(f.upperExclusive, out)
                    val inner = linkedSetOf<String>()
                    collectFormulaVarNames(f.body, inner)
                    inner.remove(f.variable)
                    out.addAll(inner)
                }
            }
        }

        private fun collectExprVarNames(e: SymExpr, out: MutableSet<String>) {
            when (e) {
                is SymConst -> Unit
                is SymVar -> out.add(e.name)
                is SymNeg -> collectExprVarNames(e.inner, out)
                is SymAdd -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
                is SymSub -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
                is SymMul -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
                is SymDiv -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
                is SymMod -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
            }
        }
    }
}
