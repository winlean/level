package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid

/**
 * Single-state SSA symbolic execution engine for a single function body.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class SymbolicExplorer(
    private val analyzer: SymbolicAnalyzer,
    private val messageCollector: MessageCollector,
    private val currentFn: IrFunction,
    private val fnView: FunctionView,
    private val file: IrFile?,
    val paramNames: Set<String>,
    private val activeRules: List<ConfiguredRule>
) {
    private var opaqueCounter = 0
    val formulas = SymbolicFormulaExtractor(this)

    fun freshOpaque(prefix: String): SymVar =
        SymVar("${prefix}_${opaqueCounter++}", isOpaque = true)

    fun freshCalleeVar(prefix: String): SymVar =
        SymVar("${prefix}_${opaqueCounter++}", isOpaque = false)

    fun freshQuantifierVar(prefix: String): String =
        "${prefix}_q_${opaqueCounter++}"

    fun isNullVar(v: SymVar): SymVar =
        SymVar("__isnull_${v.name}", isOpaque = v.isOpaque)

    fun markLambdaAnalyzed(fn: IrFunction) {
        analyzer.markLambdaAnalyzed(fn)
    }

    fun execStatements(statements: List<IrStatement>, state: SymState): SymState {
        var current = state
        for (stmt in statements) {
            if (current.terminated) break
            current = execStatement(stmt, current)
        }
        return current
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
            val condAnalysis = formulas.analyzeCondition(loop.condition, bodyBase)
            val bodyStart = bodyBase.copy(
                pathConditions = invariantOuterConditions + condAnalysis.positive
            )
            execStatements(bodyStmts, bodyStart)

            val postEnv = LinkedHashMap(state.env)
            for (decl in assignedDecls) {
                postEnv[decl] = SymVar("${decl.name.asString()}_post_${opaqueCounter++}")
            }
            val postBase = state.copy(env = postEnv, pathConditions = invariantOuterConditions)
            val postCond = formulas.analyzeCondition(loop.condition, postBase).negative
            return postBase.copy(pathConditions = invariantOuterConditions + postCond)
        }

        val entryGoal = formulas.extractZeroArgPredicateFormula(invCall, state) ?: return state

        val havocEnv = LinkedHashMap(state.env)
        for (decl in assignedDecls) {
            havocEnv[decl] = SymVar("${decl.name.asString()}_loop_${opaqueCounter++}")
        }
        val preStepBase = state.copy(env = havocEnv, pathConditions = invariantOuterConditions)
        val invAssume = formulas.extractZeroArgPredicateFormula(invCall, preStepBase) ?: return state
        val condAssume = formulas.analyzeCondition(loop.condition, preStepBase).positive
        val stepStart = preStepBase.copy(
            pathConditions = invariantOuterConditions + listOf(invAssume) + condAssume
        )
        val postStepState = execStatements(bodyStmts.drop(1), stepStart)
        val stepObligations = mutableListOf<LoopStepObligation>()
        if (!postStepState.terminated) {
            val stepGoal = formulas.extractZeroArgPredicateFormula(invCall, postStepState)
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
        val postInv = formulas.extractZeroArgPredicateFormula(invCall, postBase)
        val postCond = formulas.analyzeCondition(loop.condition, postBase).negative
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

            val condAnalysis = formulas.analyzeCondition(branch.condition, runningState)
            if (condAnalysis.exact == null && condAnalysis.positive.isEmpty() && condAnalysis.negative.isEmpty()) {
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
            val cond = formulas.analyzeCondition(args[0], state)
            val next = if (cond.positive.isNotEmpty()) {
                state.copy(pathConditions = state.pathConditions + cond.positive)
            } else {
                state
            }
            return next to freshOpaque("unit")
        }

        if (fq == KOTLIN_CHECK_FQ && args.isNotEmpty()) {
            val cond = formulas.analyzeCondition(args[0], state)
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
            if (lambda != null) markLambdaAnalyzed(lambda.function)
            val cond = formulas.extractZeroArgPredicateFormula(call, state)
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

        if (args.size == 1 && isLosslessIntegerConversion(name, args[0].type, call.type)) {
            return evalExpr(args[0], state)
        }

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

        val stdlibMath = formulas.tryEvalStdlibIntegerBound(fq, name, args, call.type, state)
        if (stdlibMath != null) return stdlibMath

        handleScopeCall(call, callee, fq, args, state)?.let { return it }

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

        val calleeContracts = if (callee != currentFn) analyzer.getCachedCalleeContracts(callee) else null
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

    private fun handleEnsuresCall(
        call: IrCall,
        args: List<IrExpression>,
        state: SymState
    ): Pair<SymState, SymExpr> {
        if (args.size == 1) {
            val lambda = args[0] as? IrFunctionExpression
            if (lambda != null) markLambdaAnalyzed(lambda.function)
            val cond = formulas.extractZeroArgPredicateFormula(call, state)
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
            if (lambda != null) markLambdaAnalyzed(lambda.function)
            val (st, valueExpr) = evalExpr(args[0], state)
            val cond = if (lambda != null) {
                formulas.extractOneArgLambdaFormula(lambda, valueExpr, st)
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

    /**
     * 处理 `also` / `let` / `apply` / `with` / `run` / `takeIf` / `takeUnless` / `use` 等作用域函数，
     * 将 lambda 参数绑定到接收者值，避免把 `it` / `this` 当成与接收者无关的自由变量而误报。
     * Handles stdlib scope functions by binding their lambda parameter to the receiver value so `it` / `this`
     * is not treated as an unrelated free variable.
     */
    private fun handleScopeCall(
        call: IrCall,
        callee: IrFunction,
        fq: String,
        args: List<IrExpression>,
        state: SymState
    ): Pair<SymState, SymExpr>? {
        val bindsValueParam = when (fq) {
            "kotlin.also", "kotlin.let", "kotlin.takeIf", "kotlin.takeUnless", "kotlin.use", "kotlin.io.use" -> true
            "kotlin.apply", "kotlin.with", "kotlin.run" -> false
            else -> return null
        }
        val lambdaArg = args.lastOrNull { it is IrFunctionExpression } as? IrFunctionExpression ?: return null
        val receiverParam = callee.parameters.firstOrNull {
            it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.DispatchReceiver
        }
        val receiverExpr = receiverParam?.let { call.arguments.getOrNull(it.indexInParameters) }
            ?: if (fq == "kotlin.with") args.firstOrNull { it !is IrFunctionExpression } else null
        val (nextState, receiverSym) = receiverExpr?.let { evalExpr(it, state) } ?: (state to freshOpaque("scope"))

        val lambdaFn = lambdaArg.function
        val targetParam = if (bindsValueParam) {
            lambdaFn.parameters.firstOrNull { it.kind == IrParameterKind.Regular }
        } else {
            lambdaFn.parameters.firstOrNull {
                it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.DispatchReceiver
            } ?: lambdaFn.parameters.firstOrNull { it.kind == IrParameterKind.Regular }
        }
        val bindings: Map<IrValueDeclaration, SymExpr> =
            if (targetParam != null) mapOf<IrValueDeclaration, SymExpr>(targetParam to receiverSym) else emptyMap()
        analyzeNestedLambda(lambdaArg, nextState, bindings)

        val returnsReceiver = fq == "kotlin.also" || fq == "kotlin.apply" ||
            fq == "kotlin.takeIf" || fq == "kotlin.takeUnless"
        return nextState to (if (returnsReceiver) receiverSym else freshOpaque("scope"))
    }

    private fun analyzeNestedLambda(
        fnExpr: IrFunctionExpression,
        enclosingState: SymState,
        paramBindings: Map<IrValueDeclaration, SymExpr> = emptyMap()
    ) {
        val targetFile = file ?: return
        val lambdaFn = fnExpr.function
        if (lambdaFn.body == null || analyzer.isLambdaAnalyzed(lambdaFn)) return
        markLambdaAnalyzed(lambdaFn)

        val fqName = lambdaFn.fqNameWhenAvailable?.asString()
            ?: "${targetFile.packageFqName.asString()}.${lambdaFn.name.asString()}"
        val lambdaView = FunctionView(
            name = lambdaFn.name.asString(),
            fqName = fqName,
            isSuspend = lambdaFn.isSuspend,
            hasBody = true,
            element = IrLevelElement(lambdaFn, targetFile)
        )
        val lambdaRules = analyzer.filterActiveRules(lambdaFn, lambdaView, targetFile)
        if (lambdaRules.isEmpty() || !analyzer.hasRelevantEvents(lambdaFn, lambdaRules)) return

        val lambdaEnv = LinkedHashMap<IrValueDeclaration, SymExpr>()
        for ((decl, sym) in enclosingState.env) {
            if (decl is IrVariable && decl.isVar) {
                lambdaEnv[decl] = SymVar("${decl.name.asString()}_cap_${opaqueCounter++}")
            } else {
                lambdaEnv[decl] = sym
            }
        }
        val lambdaParams = lambdaFn.parameters.filter {
            it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context ||
                it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.DispatchReceiver
        }
        val lambdaParamNames = LinkedHashSet(paramNames)
        for (p in lambdaParams) {
            val bound = paramBindings[p]
            if (bound != null) {
                lambdaEnv[p] = bound
            } else if (p.kind == IrParameterKind.Regular || p.kind == IrParameterKind.Context) {
                val pName = p.name.asString()
                lambdaEnv[p] = SymVar(pName)
                lambdaParamNames += pName
            }
        }

        val lambdaState = SymState(
            env = lambdaEnv,
            pathConditions = enclosingState.pathConditions,
            terminated = false
        )
        val childExplorer = SymbolicExplorer(
            analyzer = analyzer,
            messageCollector = messageCollector,
            currentFn = lambdaFn,
            fnView = lambdaView,
            file = targetFile,
            paramNames = lambdaParamNames,
            activeRules = lambdaRules
        )
        when (val body = lambdaFn.body) {
            is IrBlockBody -> childExplorer.execStatements(body.statements, lambdaState)
            is IrExpressionBody -> childExplorer.evalExpr(body.expression, lambdaState)
            else -> Unit
        }
    }
}
