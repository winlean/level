package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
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
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isByte
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isShort
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

private const val KOTLIN_REQUIRE_FQ = "kotlin.require"
private const val KOTLIN_CHECK_FQ = "kotlin.check"
private const val LEVEL_INVARIANT_FQ = "com.zxhhyj.level.contracts.invariant"
private const val LEVEL_ENSURES_FQ = "com.zxhhyj.level.contracts.ensures"
private const val LEVEL_FORALL_FQ = "com.zxhhyj.level.contracts.forAll"

@OptIn(UnsafeDuringIrConstructionAPI::class)
class SymbolicAnalyzer(
    private val configuredRules: List<ConfiguredRule>,
    private val messageCollector: MessageCollector
) {
    fun analyzeFunction(fn: IrFunction, fnView: FunctionView, file: IrFile) {
        if (!fnView.hasBody) return
        val activeRules = configuredRules.filter { cfg ->
            val r = cfg.rule as SymbolicRule
            (r.predicates.isEmpty() || r.predicates.all { it(fnView) }) &&
                !DiagnosticHelper.isSuppressed(fn, file, r.ref.id)
        }
        if (activeRules.isEmpty()) return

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
            is IrBlockBody -> explorer.execStatements(body.statements, listOf(initialState))
            is IrExpressionBody -> explorer.evalExpr(body.expression, initialState)
            else -> Unit
        }
    }

    private data class SymState(
        val env: Map<IrValueDeclaration, SymExpr>,
        val pathConditions: List<Formula>,
        val terminated: Boolean
    )

    private class MutableStateHolder(var state: SymState)

    private inner class Explorer(
        private val currentFn: IrFunction,
        private val fnView: FunctionView,
        private val file: IrFile,
        private val paramNames: Set<String>,
        private val activeRules: List<ConfiguredRule>
    ) {
        private var opaqueCounter = 0

        private fun freshOpaque(prefix: String): SymVar =
            SymVar("${prefix}_${opaqueCounter++}", isOpaque = true)

        private fun freshCalleeVar(prefix: String): SymVar =
            SymVar("${prefix}_${opaqueCounter++}", isOpaque = false)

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
                overrideAssumptions: List<Formula>?
            ): ProofResult {
                val assumptions = (overrideAssumptions ?: mutableState.state.pathConditions) + extraAssumptions
                val solverMode = (cfg.rule as SymbolicRule).solverMode
                val res = SmtSolver.prove(assumptions, goal, paramNames, solverMode)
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
                            file,
                            details
                        )
                    }
                    is ProofResult.Unknown -> {
                        DiagnosticHelper.report(
                            messageCollector,
                            Severity.WARN,
                            cfg.rule.ref.id,
                            "${currentFn.name.asString()} UNPROVED [$kind]: $message (${res.reason})",
                            at,
                            file
                        )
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
                DiagnosticHelper.report(
                    messageCollector,
                    cfg.severity,
                    cfg.rule.ref.id,
                    message,
                    at,
                    file,
                    details
                )
            }
        }

        fun execStatements(statements: List<IrStatement>, states: List<SymState>): List<SymState> {
            var current = states
            for (stmt in statements) {
                val next = mutableListOf<SymState>()
                for (st in current) {
                    if (st.terminated) next += st else next += execStatement(stmt, st)
                }
                current = next
            }
            return current
        }

        private fun execStatement(stmt: IrStatement, state: SymState): List<SymState> = when (stmt) {
            is IrVariable -> {
                val init = stmt.initializer
                if (init == null) {
                    listOf(state.copy(env = state.env + (stmt to freshOpaque(stmt.name.asString()))))
                } else {
                    evalExpr(init, state).map { (st, expr) ->
                        if (st.terminated) st else st.copy(env = st.env + (stmt to expr))
                    }
                }
            }
            is IrSetValue -> {
                val target = stmt.symbol.owner
                evalExpr(stmt.value, state).map { (st, expr) ->
                    if (st.terminated) st else st.copy(env = st.env + (target to expr))
                }
            }
            is IrReturn -> {
                if (stmt.returnTargetSymbol != currentFn.symbol) {
                    listOf(state)
                } else {
                    evalExpr(stmt.value, state).map { (st, _) -> st.copy(terminated = true) }
                }
            }
            is IrThrow -> evalExpr(stmt.value, state).map { (st, _) -> st.copy(terminated = true) }
            is IrWhileLoop -> execWhileLoop(stmt, state)
            is IrExpression -> evalExpr(stmt, state).map { it.first }
            else -> listOf(state)
        }

        private fun execWhileLoop(loop: IrWhileLoop, state: SymState): List<SymState> {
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
                    havocEnv[decl] = SymVar("${decl.name.asString()}_post_${opaqueCounter++}")
                }
                return listOf(state.copy(env = havocEnv, pathConditions = invariantOuterConditions))
            }

            val entryGoal = extractZeroArgPredicateFormula(invCall, state) ?: return listOf(state)

            val havocEnv = LinkedHashMap(state.env)
            for (decl in assignedDecls) {
                havocEnv[decl] = SymVar("${decl.name.asString()}_loop_${opaqueCounter++}")
            }
            val preStepBase = state.copy(env = havocEnv, pathConditions = invariantOuterConditions)
            val invAssume = extractZeroArgPredicateFormula(invCall, preStepBase) ?: return listOf(state)
            val condAssume = evalFormula(loop.condition, preStepBase)
            val stepStart = preStepBase.copy(
                pathConditions = invariantOuterConditions + listOfNotNull(invAssume, condAssume)
            )
            val postStepStates = execStatements(bodyStmts.drop(1), listOf(stepStart))
            val stepObligations = mutableListOf<LoopStepObligation>()
            for (stepSt in postStepStates) {
                if (stepSt.terminated) continue
                val stepGoal = extractZeroArgPredicateFormula(invCall, stepSt) ?: continue
                stepObligations += LoopStepObligation(stepSt.pathConditions, stepGoal)
            }

            val holder = MutableStateHolder(state)
            val loopEv = LoopInvariantEvent(
                entryGoal = entryGoal,
                stepObligations = stepObligations,
                element = IrLevelElement(invCall, file)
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
            val postCond = evalFormula(loop.condition, postBase)?.let { FNot(it) }
            return listOf(
                postBase.copy(
                    pathConditions = invariantOuterConditions + listOfNotNull(postInv, postCond)
                )
            )
        }

        private fun collectAssignedDecls(root: IrElement?): Set<IrValueDeclaration> {
            if (root == null) return emptySet()
            val out = linkedSetOf<IrValueDeclaration>()
            root.accept(
                object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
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

        fun evalExpr(expr: IrExpression, state: SymState): List<Pair<SymState, SymExpr>> {
            if (state.terminated) return listOf(state to freshOpaque("dead"))
            return when (expr) {
                is IrConst -> {
                    val v = when (val raw = expr.value) {
                        is Int -> raw.toLong()
                        is Long -> raw
                        is Short -> raw.toLong()
                        is Byte -> raw.toLong()
                        else -> return listOf(state to freshOpaque("const"))
                    }
                    listOf(state to SymConst(v))
                }
                is IrGetValue -> {
                    val sym = state.env[expr.symbol.owner] ?: SymVar(expr.symbol.owner.name.asString())
                    listOf(state to sym)
                }
                is IrTypeOperatorCall -> evalExpr(expr.argument, state)
                is IrReturn -> execStatement(expr, state).map { it to freshOpaque("ret") }
                is IrThrow -> execStatement(expr, state).map { it to freshOpaque("throw") }
                is IrBlock -> evalBlock(expr, state)
                is IrWhen -> evalWhen(expr, state)
                is IrCall -> evalCall(expr, state)
                else -> listOf(state to freshOpaque("expr"))
            }
        }

        private fun evalBlock(block: IrBlock, state: SymState): List<Pair<SymState, SymExpr>> {
            val stmts = block.statements
            if (stmts.isEmpty()) return listOf(state to freshOpaque("empty"))
            val afterPrefix = execStatements(stmts.dropLast(1), listOf(state))
            val last = stmts.last()
            val results = mutableListOf<Pair<SymState, SymExpr>>()
            for (st in afterPrefix) {
                if (st.terminated) results += st to freshOpaque("dead")
                else if (last is IrExpression) results += evalExpr(last, st)
                else results += execStatement(last, st).map { it to freshOpaque("unit") }
            }
            return results
        }

        private fun evalWhen(whenExpr: IrWhen, state: SymState): List<Pair<SymState, SymExpr>> {
            val results = mutableListOf<Pair<SymState, SymExpr>>()
            var runningState = state
            for (branch in whenExpr.branches) {
                if (runningState.terminated) break
                val condFormula = evalFormula(branch.condition, runningState)
                if (condFormula != null) {
                    val trueConds = runningState.pathConditions + condFormula
                    if (SmtSolver.isSatisfiable(trueConds)) {
                        results += evalExpr(branch.result, runningState.copy(pathConditions = trueConds))
                    }
                    val falseConds = runningState.pathConditions + FNot(condFormula)
                    if (!SmtSolver.isSatisfiable(falseConds)) return results
                    runningState = runningState.copy(pathConditions = falseConds)
                } else {
                    results += evalExpr(branch.result, runningState)
                }
            }
            return results
        }

        private fun evalCall(call: IrCall, state: SymState): List<Pair<SymState, SymExpr>> {
            val callee = call.symbol.owner
            val fq = callee.fqNameWhenAvailable?.asString() ?: ""
            val name = callee.name.asString()
            val args = call.arguments.filterNotNull()

            if (fq == KOTLIN_REQUIRE_FQ && args.isNotEmpty()) {
                val cond = evalFormula(args[0], state)
                val next = if (cond != null) state.copy(pathConditions = state.pathConditions + cond) else state
                return listOf(next to freshOpaque("unit"))
            }

            if (fq == KOTLIN_CHECK_FQ && args.isNotEmpty()) {
                val cond = evalFormula(args[0], state)
                if (cond != null) {
                    val holder = MutableStateHolder(state)
                    val ev = StdlibCheckEvent(cond, IrLevelElement(call, file))
                    for (cfg in activeRules) {
                        val r = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        r.checkHandlers.forEach { it(ctx, ev) }
                    }
                    return listOf(
                        holder.state.copy(pathConditions = holder.state.pathConditions + cond) to freshOpaque("unit")
                    )
                }
                return listOf(state to freshOpaque("unit"))
            }

            if (fq == LEVEL_ENSURES_FQ && args.isNotEmpty()) {
                return handleEnsuresCall(call, args, state)
            }

            if (fq == LEVEL_INVARIANT_FQ && args.isNotEmpty()) {
                val cond = extractZeroArgPredicateFormula(call, state)
                val next = if (cond != null) state.copy(pathConditions = state.pathConditions + cond) else state
                return listOf(next to freshOpaque("unit"))
            }

            if (args.size == 1 && name == "unaryMinus") {
                return evalExpr(args[0], state).map { (st, a) -> st to SymNeg(a) }
            }
            if (args.size == 1 && name == "unaryPlus") {
                return evalExpr(args[0], state)
            }

            if (args.size == 2 && isBuiltinNumericOp(fq, name, args[0].type, args[1].type)) {
                val bitWidth = if (args[0].type.isLong() || args[1].type.isLong()) 64 else 32
                return evalPair(args[0], args[1], state) { st, l, r ->
                    val kind = when (name) {
                        "plus" -> NumericOpKind.ADD
                        "minus" -> NumericOpKind.SUB
                        "times" -> NumericOpKind.MUL
                        "div" -> NumericOpKind.DIV
                        "rem" -> NumericOpKind.REM
                        else -> null
                    }
                    val holder = MutableStateHolder(st)
                    if (kind != null) {
                        val ev = NumericOpEvent(kind, bitWidth, l, r, IrLevelElement(call, file))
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
                    holder.state to resExpr
                }
            }

            // Evaluate arguments, dispatch custom symbolic call handlers, and apply callee stdlib contracts
            return evalArgList(args, state).map { (st, symArgs) ->
                val holder = MutableStateHolder(st)
                val symCallEv = SymbolicCallEvent(callee.name.asString(), symArgs, IrLevelElement(call, file))
                for (cfg in activeRules) {
                    val rRule = cfg.rule as SymbolicRule
                    val ctx = makeContext(cfg, holder)
                    for ((matcher, handler) in rRule.callHandlers) {
                        if (SymbolMatcher.matchesCallable(callee, matcher)) {
                            ctx.handler(symCallEv)
                        }
                    }
                }

                val calleeContracts = extractStdlibCalleeContracts(callee)
                if (calleeContracts != null && symArgs.size == callee.parameters.size) {
                    val paramMap = callee.parameters.mapIndexed { idx, p ->
                        p.name.asString() to symArgs[idx]
                    }.toMap()

                    for (req in calleeContracts.first) {
                        val instantiated = req.substitute(paramMap)
                        val preEv = CalleePreconditionEvent(
                            calleeName = callee.name.asString(),
                            requiredFormula = instantiated,
                            element = IrLevelElement(call, file)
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
                    holder.state.copy(pathConditions = holder.state.pathConditions + assumedEns) to retSym
                } else {
                    holder.state to freshOpaque("call_$name")
                }
            }
        }

        private fun evalArgList(args: List<IrExpression>, state: SymState): List<Pair<SymState, List<SymExpr>>> {
            var current = listOf(state to emptyList<SymExpr>())
            for (arg in args) {
                val next = mutableListOf<Pair<SymState, List<SymExpr>>>()
                for ((st, acc) in current) {
                    for ((st2, expr) in evalExpr(arg, st)) {
                        next += st2 to (acc + expr)
                    }
                }
                current = next
            }
            return current
        }

        private fun evalPair(
            a: IrExpression,
            b: IrExpression,
            state: SymState,
            combine: (SymState, SymExpr, SymExpr) -> Pair<SymState, SymExpr>
        ): List<Pair<SymState, SymExpr>> {
            val out = mutableListOf<Pair<SymState, SymExpr>>()
            for ((st1, l) in evalExpr(a, state)) {
                for ((st2, r) in evalExpr(b, st1)) {
                    out += combine(st2, l, r)
                }
            }
            return out
        }

        private fun evalFormula(expr: IrExpression, state: SymState): Formula? {
            if (expr is IrConst) {
                val b = expr.value as? Boolean
                if (b != null) return if (b) FTrue else FFalse
            }
            if (expr is IrTypeOperatorCall) return evalFormula(expr.argument, state)
            if (expr is IrWhen && expr.branches.size == 2) {
                val b0 = expr.branches[0]
                val b1 = expr.branches[1]
                val c0 = evalFormula(b0.condition, state)
                if (c0 != null && (b1.result as? IrConst)?.value == false) {
                    val r0 = evalFormula(b0.result, state)
                    if (r0 != null) return FAnd(c0, r0)
                }
                if (c0 != null && (b0.result as? IrConst)?.value == true) {
                    val r1 = evalFormula(b1.result, state)
                    if (r1 != null) return FOr(c0, r1)
                }
                return null
            }
            if (expr !is IrCall) return null

            val callee = expr.symbol.owner
            val fq = callee.fqNameWhenAvailable?.asString() ?: ""
            val name = callee.name.asString()
            val args = expr.arguments.filterNotNull()

            if (fq == LEVEL_FORALL_FQ && args.size == 2) {
                return extractForAllFormula(args[0], args[1], state)
            }
            if (args.size == 1 && name == "not") {
                return evalFormula(args[0], state)?.let { FNot(it) }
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
                    val arg0Call = args[0] as? IrCall
                    val arg1Const = args[1] as? IrConst
                    if (arg0Call != null && arg0Call.symbol.owner.name.asString() == "compareTo" &&
                        arg1Const?.value == 0
                    ) {
                        val cmpArgs = arg0Call.arguments.filterNotNull()
                        if (cmpArgs.size == 2) {
                            val lRes = evalExpr(cmpArgs[0], state).singleOrNull()
                            val rRes = evalExpr(cmpArgs[1], state).singleOrNull()
                            if (lRes != null && rRes != null) return FCmp(lRes.second, cmpOp, rRes.second)
                        }
                    }
                    val lRes = evalExpr(args[0], state).singleOrNull()
                    val rRes = evalExpr(args[1], state).singleOrNull()
                    if (lRes != null && rRes != null) return FCmp(lRes.second, cmpOp, rRes.second)
                }
            }
            return null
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

        private fun handleEnsuresCall(
            call: IrCall,
            args: List<IrExpression>,
            state: SymState
        ): List<Pair<SymState, SymExpr>> {
            if (args.size == 1) {
                val cond = extractZeroArgPredicateFormula(call, state)
                if (cond != null) {
                    val holder = MutableStateHolder(state)
                    val ev = PostconditionEvent(cond, IrLevelElement(call, file))
                    for (cfg in activeRules) {
                        val rRule = cfg.rule as SymbolicRule
                        val ctx = makeContext(cfg, holder)
                        rRule.postconditionHandlers.forEach { it(ctx, ev) }
                    }
                    return listOf(
                        holder.state.copy(pathConditions = holder.state.pathConditions + cond) to freshOpaque("unit")
                    )
                }
                return listOf(state to freshOpaque("unit"))
            }

            if (args.size >= 2) {
                val lambda = args[1] as? IrFunctionExpression
                return evalExpr(args[0], state).map { (st, valueExpr) ->
                    val cond = if (lambda != null) {
                        extractOneArgLambdaFormula(lambda, valueExpr, st)
                    } else {
                        null
                    }
                    if (cond != null) {
                        val holder = MutableStateHolder(st)
                        val ev = PostconditionEvent(cond, IrLevelElement(call, file))
                        for (cfg in activeRules) {
                            val rRule = cfg.rule as SymbolicRule
                            val ctx = makeContext(cfg, holder)
                            rRule.postconditionHandlers.forEach { it(ctx, ev) }
                        }
                        holder.state.copy(pathConditions = holder.state.pathConditions + cond) to valueExpr
                    } else {
                        st to valueExpr
                    }
                }
            }
            return listOf(state to freshOpaque("unit"))
        }

        private fun extractZeroArgPredicateFormula(call: IrCall, state: SymState): Formula? {
            val lambda = call.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression
                ?: return null
            return extractLambdaReturnFormula(lambda, state)
        }

        private fun extractOneArgLambdaFormula(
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
            return evalFormula(retExpr, state)
        }

        private fun extractForAllFormula(
            rangeExpr: IrExpression,
            lambdaExpr: IrExpression,
            state: SymState
        ): Formula? {
            val lambda = lambdaExpr as? IrFunctionExpression ?: return null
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
            val lo = evalExpr(args[0], state).singleOrNull()?.second ?: return null
            val hi = evalExpr(args[1], state).singleOrNull()?.second ?: return null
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

        private fun extractStdlibCalleeContracts(fn: IrFunction): Pair<List<Formula>, List<Formula>>? {
            if (fn == currentFn) return null
            val block = fn.body as? IrBlockBody ?: return null
            val paramEnv = LinkedHashMap<IrValueDeclaration, SymExpr>()
            for (p in fn.parameters) {
                if (p.kind == IrParameterKind.Regular || p.kind == IrParameterKind.Context) {
                    paramEnv[p] = SymVar(p.name.asString())
                }
            }
            val helperState = SymState(env = paramEnv, pathConditions = emptyList(), terminated = false)
            val reqs = mutableListOf<Formula>()
            for (stmt in block.statements) {
                val call = stmt as? IrCall ?: break
                if (call.symbol.owner.fqNameWhenAvailable?.asString() != KOTLIN_REQUIRE_FQ) break
                val condArg = call.arguments.firstOrNull() ?: break
                val f = evalFormula(condArg, helperState) ?: break
                reqs += f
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
                        extractOneArgLambdaFormula(lambda, SymVar("result"), helperState)?.let { enss += it }
                    }
                } else if (args.size == 1) {
                    extractZeroArgPredicateFormula(retCall, helperState)?.let { enss += it }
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
                    val f = evalFormula(condArg, checkState) ?: break
                    enss += f
                }
            }
            if (reqs.isEmpty() && enss.isEmpty()) return null
            return reqs to enss
        }
    }
}
