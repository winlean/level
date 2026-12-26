package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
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
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

@OptIn(UnsafeDuringIrConstructionAPI::class)
class FlowAnalyzer(
    private val configuredRule: ConfiguredRule,
    private val messageCollector: MessageCollector,
    private val pluginContext: IrPluginContext? = null
) {
    private val rule = configuredRule.rule as FlowRule
    private val analyzedInlineLambdas = LinkedHashSet<IrFunction>()
    private var finallyDepth = 0
    private var catchDepth = 0

    fun analyzeFunction(fn: IrFunction, fnView: FunctionView, file: IrFile) {
        if (!fnView.hasBody) return
        if (fn in analyzedInlineLambdas) return
        if (rule.predicates.isNotEmpty() && !rule.predicates.all { it(fnView) }) return
        if (DiagnosticHelper.isSuppressed(fn, file, rule.ref.id)) return

        val body = fn.body ?: return
        val initialFlags = rule.flags.associate { it.id to it.defaultValue }.toMutableMap()
        val initialState = FlowPathState(flags = initialFlags, terminated = false)

        when (body) {
            is IrBlockBody -> execStatements(body.statements, initialState, fn, fnView, file)
            is IrExpressionBody -> evalExpr(body.expression, initialState, fn, fnView, file)
            else -> Unit
        }
    }

    private data class FlowPathState(
        val flags: MutableMap<String, Any?>,
        val terminated: Boolean
    ) {
        fun copyState(): FlowPathState = FlowPathState(LinkedHashMap(flags), terminated)
    }

    private fun mergeStates(states: List<FlowPathState>): FlowPathState {
        val alive = states.filter { !it.terminated }
        if (alive.isEmpty()) {
            return FlowPathState(LinkedHashMap(), terminated = true)
        }
        if (alive.size == 1) return alive.single()
        val merged = LinkedHashMap<String, Any?>()
        for (flag in rule.flags) {
            val vals = alive.map { it.flags[flag.id] }.distinct()
            merged[flag.id] = if (vals.size == 1) vals.single() else flag.defaultValue
        }
        return FlowPathState(merged, terminated = false)
    }

    private fun execStatements(
        statements: List<IrStatement>,
        state: FlowPathState,
        fn: IrFunction,
        fnView: FunctionView,
        file: IrFile
    ): FlowPathState {
        var cur = state
        for (stmt in statements) {
            if (cur.terminated) break
            cur = execStatement(stmt, cur, fn, fnView, file)
        }
        return cur
    }

    private fun execStatement(
        stmt: IrStatement,
        state: FlowPathState,
        fn: IrFunction,
        fnView: FunctionView,
        file: IrFile
    ): FlowPathState {
        if (state.terminated) return state
        return when (stmt) {
            is IrVariable -> {
                val init = stmt.initializer
                if (init != null) evalExpr(init, state, fn, fnView, file) else state
            }
            is IrSetValue -> evalExpr(stmt.value, state, fn, fnView, file)
            is IrReturn -> {
                val afterVal = evalExpr(stmt.value, state, fn, fnView, file)
                if (stmt.returnTargetSymbol == fn.symbol) {
                    afterVal.copy(terminated = true)
                } else {
                    afterVal
                }
            }
            is IrThrow -> {
                evalExpr(stmt.value, state, fn, fnView, file).copy(terminated = true)
            }
            is IrExpression -> evalExpr(stmt, state, fn, fnView, file)
            else -> state
        }
    }

    private fun evalExpr(
        expr: IrExpression,
        state: FlowPathState,
        fn: IrFunction,
        fnView: FunctionView,
        file: IrFile
    ): FlowPathState {
        if (state.terminated) return state
        return when (expr) {
            is IrTypeOperatorCall -> evalExpr(expr.argument, state, fn, fnView, file)
            is IrReturn -> execStatement(expr, state, fn, fnView, file)
            is IrThrow -> execStatement(expr, state, fn, fnView, file)
            is IrBlock -> execStatements(expr.statements, state, fn, fnView, file)
            is IrWhen -> {
                val outcomes = mutableListOf<FlowPathState>()
                var running = state
                var hasUnconditionalElse = false
                for (branch in expr.branches) {
                    if (running.terminated) break
                    val cond = branch.condition
                    if (cond is IrConst && cond.value == true) {
                        hasUnconditionalElse = true
                    }
                    val afterCond = evalExpr(cond, running.copyState(), fn, fnView, file)
                    val afterRes = evalExpr(branch.result, afterCond.copyState(), fn, fnView, file)
                    outcomes += afterRes
                    running = afterCond
                }
                if (!hasUnconditionalElse && !running.terminated) {
                    outcomes += running
                }
                mergeStates(outcomes)
            }
            is IrTry -> {
                val tryView = buildTryCatchView(expr, fn, file)
                if (rule.tryCatchHandlers.isNotEmpty()) {
                    val ctx = createTryCatchContext(state, fnView, tryView, file)
                    for (handler in rule.tryCatchHandlers) {
                        ctx.handler(tryView)
                    }
                }
                val afterTry = evalExpr(expr.tryResult, state.copyState(), fn, fnView, file)
                val catchOutcomes = expr.catches.map { c ->
                    catchDepth++
                    try {
                        evalExpr(c.result, state.copyState(), fn, fnView, file)
                    } finally {
                        catchDepth--
                    }
                }
                var merged = mergeStates(listOf(afterTry) + catchOutcomes)
                val fin = expr.finallyExpression
                if (fin != null) {
                    finallyDepth++
                    try {
                        val finState = if (merged.terminated) state.copyState() else merged
                        val afterFin = evalExpr(fin, finState, fn, fnView, file)
                        if (!merged.terminated) merged = afterFin
                    } finally {
                        finallyDepth--
                    }
                }
                merged
            }
            is IrLoop -> {
                val afterCond = evalExpr(expr.condition, state.copyState(), fn, fnView, file)
                expr.body?.let { evalExpr(it, afterCond.copyState(), fn, fnView, file) }
                // Conservative: keep pre-loop flags unless loop body always preserves them
                mergeStates(listOf(state.copyState(), afterCond))
            }
            is IrCall -> {
                var cur = state
                for (arg in expr.arguments) {
                    if (arg != null && !cur.terminated) {
                        // Inline lambda arguments execute as part of the call flow
                        if (arg is IrFunctionExpression && expr.symbol.owner.isInline) {
                            analyzedInlineLambdas.add(arg.function)
                            val lambdaBody = arg.function.body
                            when (lambdaBody) {
                                is IrBlockBody -> cur = execStatements(lambdaBody.statements, cur, fn, fnView, file)
                                is IrExpressionBody -> cur = evalExpr(lambdaBody.expression, cur, fn, fnView, file)
                                else -> Unit
                            }
                        } else {
                            cur = evalExpr(arg, cur, fn, fnView, file)
                        }
                    }
                }
                if (!cur.terminated) {
                    dispatchCall(expr, cur, fnView, file)
                }
                cur
            }
            else -> state
        }
    }

    private fun dispatchCall(
        call: IrCall,
        state: FlowPathState,
        fnView: FunctionView,
        file: IrFile
    ) {
        if (rule.callHandlers.isEmpty()) return
        val callee = call.symbol.owner
        for ((matcher, handler) in rule.callHandlers) {
            if (SymbolMatcher.matchesCallable(callee, matcher)) {
                val lambdaArg = call.arguments
                    .filterIsInstance<IrFunctionExpression>()
                    .lastOrNull()
                    ?.let { fnExpr ->
                        LambdaArgView(
                            isSuspend = fnExpr.function.isSuspend,
                            hasSuspendCall = containsSuspendCall(fnExpr.function.body),
                            element = IrLevelElement(fnExpr, file)
                        )
                    }
                val receiverParam = callee.parameters.firstOrNull {
                    it.kind == IrParameterKind.ExtensionReceiver
                } ?: callee.parameters.firstOrNull {
                    it.kind == IrParameterKind.DispatchReceiver
                }
                val receiverIrType = receiverParam?.let { p ->
                    call.arguments.getOrNull(p.indexInParameters)?.type
                }
                val valueArgs = callee.parameters
                    .filter { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }
                    .mapNotNull { p -> call.arguments.getOrNull(p.indexInParameters) }
                val inFinallySnapshot = finallyDepth > 0
                val inCatchSnapshot = catchDepth > 0
                val view = object : CallView {
                    override val callableFqName: String =
                        callee.fqNameWhenAvailable?.asString() ?: callee.name.asString()
                    override val name: String = callee.name.asString()
                    override val lambdaArg: LambdaArgView? = lambdaArg
                    override val element: LevelElement = IrLevelElement(call, file)
                    override val receiverType: TypeRef? = receiverIrType?.let { SymbolMatcher.toTypeRef(it) }
                    override val inFinallyBlock: Boolean = inFinallySnapshot
                    override val inCatchBlock: Boolean = inCatchSnapshot

                    override fun hasReceiverType(type: TypeRef): Boolean =
                        receiverIrType != null && SymbolMatcher.isSubtypeOf(receiverIrType, type)

                    override fun hasArgType(type: TypeRef): Boolean =
                        valueArgs.any { containsExprType(it, type) }
                }
                val ctx = createCallContext(state, fnView, view, file)
                ctx.handler(view)
            }
        }
    }

    private fun containsExprType(expr: IrExpression, target: TypeRef): Boolean {
        if (SymbolMatcher.isSubtypeOf(expr.type, target)) return true
        return when (expr) {
            is IrTypeOperatorCall -> containsExprType(expr.argument, target)
            is IrCall -> {
                if (expr.symbol.owner.name.asString() == "plus") {
                    expr.arguments.filterNotNull().any { containsExprType(it, target) }
                } else {
                    false
                }
            }
            else -> false
        }
    }

    private fun containsSuspendCall(element: IrElement?): Boolean {
        if (element == null) return false
        var found = false
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(el: IrElement) {
                if (!found) el.acceptChildrenVoid(this)
            }

            override fun visitFunction(declaration: IrFunction) {
                // Do not descend into non-inline nested function declarations
            }

            override fun visitFunctionExpression(expression: IrFunctionExpression) {
                // Inline lambda bodies are traversed via their enclosing IrCall below
            }

            override fun visitCall(expression: IrCall) {
                if (found) return
                val callee = expression.symbol.owner
                if ((callee as? IrSimpleFunction)?.isSuspend == true) {
                    found = true
                    return
                }
                for (arg in expression.arguments) {
                    if (arg is IrFunctionExpression && callee.isInline) {
                        if (containsSuspendCall(arg.function.body)) {
                            found = true
                            return
                        }
                    } else if (arg != null) {
                        arg.acceptChildrenVoid(this)
                        if (arg is IrCall) visitCall(arg)
                    }
                }
            }
        })
        if (!found && element is IrCall && (element.symbol.owner as? IrSimpleFunction)?.isSuspend == true) {
            return true
        }
        return found
    }

    private fun buildTryCatchView(tryExpr: IrTry, enclosingFn: IrFunction, file: IrFile): TryCatchView {
        val tryBlockView = BlockView(
            hasSuspendCall = containsSuspendCall(tryExpr.tryResult),
            element = IrLevelElement(tryExpr.tryResult, file)
        )
        val finallyView = tryExpr.finallyExpression?.let {
            BlockView(hasSuspendCall = containsSuspendCall(it), element = IrLevelElement(it, file))
        }
        val catchViews = tryExpr.catches.map { catchClause ->
            val param = catchClause.catchParameter
            val caughtTypeRef = SymbolMatcher.toTypeRef(param.type)
            val exVar = ExceptionVar(param.name.asString(), caughtTypeRef)
            IrCatchClauseView(catchClause, exVar, caughtTypeRef, enclosingFn, file)
        }
        return IrTryCatchView(tryExpr, tryBlockView, catchViews, finallyView, IrLevelElement(tryExpr, file))
    }

    private inner class IrTryCatchView(
        private val tryExpr: IrTry,
        override val tryBlock: BlockView,
        override val catches: List<CatchClauseView>,
        override val finallyBlock: BlockView?,
        override val element: LevelElement
    ) : TryCatchView {
        override fun alreadyRethrowsBefore(type: TypeRef, clause: CatchClauseView): Boolean {
            val idx = catches.indexOf(clause)
            if (idx <= 0) return false
            for (i in 0 until idx) {
                val prev = catches[i]
                if (prev.canCatchType(type)) {
                    val prevEx = prev.exception ?: continue
                    val rethrowsAll = prev.forAllExitPaths(assume = TypeCondition(prevEx, type)) { path ->
                        path.exitsByThrowing(prevEx) || path.exitsByThrowingType(type)
                    }
                    if (rethrowsAll) return true
                }
            }
            return false
        }
    }

    private inner class IrCatchClauseView(
        private val irCatch: IrCatch,
        override val exception: ExceptionVar?,
        override val caughtType: TypeRef,
        private val enclosingFn: IrFunction,
        private val file: IrFile
    ) : CatchClauseView {
        override val element: LevelElement = IrLevelElement(irCatch, file)

        override fun canCatchType(type: TypeRef): Boolean =
            SymbolMatcher.isTypeRefSubtypeOf(type, irCatch.catchParameter.type, pluginContext, file)

        override fun catchesExactlyType(type: TypeRef): Boolean =
            SymbolMatcher.isSameType(irCatch.catchParameter.type, type)

        override fun forAllExitPaths(
            assume: TypeCondition?,
            predicate: (ExitPathView) -> Boolean
        ): Boolean {
            val aliasVars = linkedSetOf<IrValueDeclaration>(irCatch.catchParameter)
            val initialPath = ExitPathExplorer.PathTrace(
                calls = emptyList(),
                aliasVars = aliasVars,
                exitKind = ExitPathExplorer.ExitKind.NORMAL
            )
            val exits = ExitPathExplorer(irCatch.catchParameter, assume, enclosingFn, pluginContext, file)
                .collectExits(irCatch.result, initialPath)
            if (exits.isEmpty()) return true
            return exits.all { exit -> predicate(IrExitPathView(exit)) }
        }
    }

    private class IrExitPathView(
        private val trace: ExitPathExplorer.PathTrace
    ) : ExitPathView {
        override fun exitsByThrowing(exception: ExceptionVar?): Boolean {
            val thrown = trace.exitKind as? ExitPathExplorer.ExitKind.Throw ?: return false
            return thrown.isCaughtExceptionAlias
        }

        override fun exitsByThrowingType(type: TypeRef): Boolean {
            val thrown = trace.exitKind as? ExitPathExplorer.ExitKind.Throw ?: return false
            val irType = thrown.thrownType ?: return false
            return SymbolMatcher.isSubtypeOf(irType, type)
        }

        override fun calls(callable: CallableRef): Boolean =
            trace.calls.any { SymbolMatcher.matchesCallable(it, callable) }

        override fun returnsNormally(): Boolean =
            trace.exitKind is ExitPathExplorer.ExitKind.NormalReturn ||
                trace.exitKind is ExitPathExplorer.ExitKind.NORMAL
    }

    private object ExitPathExplorer {
        sealed interface ExitKind {
            data object NORMAL : ExitKind
            data object NormalReturn : ExitKind
            data class Throw(
                val isCaughtExceptionAlias: Boolean,
                val thrownType: org.jetbrains.kotlin.ir.types.IrType?
            ) : ExitKind
        }

        data class PathTrace(
            val calls: List<IrFunction>,
            val aliasVars: Set<IrValueDeclaration>,
            val exitKind: ExitKind,
            val terminated: Boolean = false
        )
    }

    private inner class ExitPathExplorerInstance(
        private val catchParam: IrVariable,
        private val assume: TypeCondition?
    )

    private fun ExitPathExplorer(
        catchParam: IrVariable,
        assume: TypeCondition?,
        enclosingFn: IrFunction,
        pluginContext: IrPluginContext?,
        file: IrFile
    ) = CatchExitCollector(catchParam, assume, enclosingFn, pluginContext, file)

    private class CatchExitCollector(
        private val catchParam: IrVariable,
        private val assume: TypeCondition?,
        private val enclosingFn: IrFunction,
        private val pluginContext: IrPluginContext?,
        private val file: IrFile
    ) {
        fun collectExits(
            expr: IrExpression,
            trace: ExitPathExplorer.PathTrace
        ): List<ExitPathExplorer.PathTrace> = eval(expr, trace)

        private fun execStatements(
            stmts: List<IrStatement>,
            traces: List<ExitPathExplorer.PathTrace>
        ): List<ExitPathExplorer.PathTrace> {
            var cur = traces
            for (s in stmts) {
                val next = mutableListOf<ExitPathExplorer.PathTrace>()
                for (t in cur) {
                    if (t.terminated) next += t else next += execStmt(s, t)
                }
                cur = next
            }
            return cur
        }

        private fun execStmt(
            stmt: IrStatement,
            trace: ExitPathExplorer.PathTrace
        ): List<ExitPathExplorer.PathTrace> = when (stmt) {
            is IrVariable -> {
                val init = stmt.initializer
                if (init == null) {
                    listOf(trace)
                } else {
                    val unwrapped = unwrapCast(init)
                    val isAlias = unwrapped is IrGetValue && unwrapped.symbol.owner in trace.aliasVars
                    eval(init, trace).map { t ->
                        if (isAlias) t.copy(aliasVars = t.aliasVars + stmt) else t
                    }
                }
            }
            is IrSetValue -> {
                val unwrapped = unwrapCast(stmt.value)
                val isAlias = unwrapped is IrGetValue && unwrapped.symbol.owner in trace.aliasVars
                eval(stmt.value, trace).map { t ->
                    val target = stmt.symbol.owner
                    if (isAlias) t.copy(aliasVars = t.aliasVars + target)
                    else t.copy(aliasVars = t.aliasVars - target)
                }
            }
            is IrReturn -> {
                eval(stmt.value, trace).map { t ->
                    if (t.terminated || stmt.returnTargetSymbol != enclosingFn.symbol) {
                        t
                    } else {
                        t.copy(exitKind = ExitPathExplorer.ExitKind.NormalReturn, terminated = true)
                    }
                }
            }
            is IrThrow -> {
                eval(stmt.value, trace).map { t ->
                    if (t.terminated) {
                        t
                    } else {
                        val thrownVal = unwrapCast(stmt.value)
                        val isAlias = thrownVal is IrGetValue && thrownVal.symbol.owner in t.aliasVars
                        t.copy(
                            exitKind = ExitPathExplorer.ExitKind.Throw(
                                isCaughtExceptionAlias = isAlias,
                                thrownType = stmt.value.type
                            ),
                            terminated = true
                        )
                    }
                }
            }
            is IrExpression -> eval(stmt, trace)
            else -> listOf(trace)
        }

        private fun eval(
            expr: IrExpression,
            trace: ExitPathExplorer.PathTrace
        ): List<ExitPathExplorer.PathTrace> {
            if (trace.terminated) return listOf(trace)
            return when (expr) {
                is IrTypeOperatorCall -> eval(expr.argument, trace)
                is IrReturn -> execStmt(expr, trace)
                is IrThrow -> execStmt(expr, trace)
                is IrBlock -> execStatements(expr.statements, listOf(trace))
                is IrWhen -> evalWhen(expr, trace)
                is IrTry -> {
                    val tryExits = eval(expr.tryResult, trace)
                    val out = mutableListOf<ExitPathExplorer.PathTrace>()
                    val fin = expr.finallyExpression
                    for (t in tryExits) {
                        if (fin != null && !t.terminated) {
                            out += eval(fin, t)
                        } else {
                            out += t
                        }
                    }
                    out
                }
                is IrCall -> {
                    var cur = listOf(trace)
                    for (arg in expr.arguments) {
                        if (arg != null) {
                            val next = mutableListOf<ExitPathExplorer.PathTrace>()
                            for (t in cur) {
                                if (t.terminated) {
                                    next += t
                                } else if (arg is IrFunctionExpression && expr.symbol.owner.isInline) {
                                    val lb = arg.function.body
                                    when (lb) {
                                        is IrBlockBody -> next += execStatements(lb.statements, listOf(t))
                                        is IrExpressionBody -> next += eval(lb.expression, t)
                                        else -> next += t
                                    }
                                } else {
                                    next += eval(arg, t)
                                }
                            }
                            cur = next
                        }
                    }
                    val callee = expr.symbol.owner
                    cur.map { t -> if (t.terminated) t else t.copy(calls = t.calls + callee) }
                }
                else -> listOf(trace)
            }
        }

        private fun evalWhen(
            whenExpr: IrWhen,
            trace: ExitPathExplorer.PathTrace
        ): List<ExitPathExplorer.PathTrace> {
            val results = mutableListOf<ExitPathExplorer.PathTrace>()
            var running = trace
            for (branch in whenExpr.branches) {
                if (running.terminated) break
                val staticTruth = evaluateTypeAssumption(branch.condition, running)
                when (staticTruth) {
                    true -> {
                        val afterCond = eval(branch.condition, running)
                        for (t in afterCond) {
                            results += eval(branch.result, t)
                        }
                        return results
                    }
                    false -> {
                        val afterCond = eval(branch.condition, running)
                        running = afterCond.firstOrNull() ?: running
                    }
                    null -> {
                        val afterCond = eval(branch.condition, running)
                        for (t in afterCond) {
                            results += eval(branch.result, t)
                        }
                        running = afterCond.firstOrNull() ?: running
                    }
                }
            }
            if (!running.terminated) {
                results += running
            }
            return results
        }

        private fun evaluateTypeAssumption(
            cond: IrExpression,
            trace: ExitPathExplorer.PathTrace
        ): Boolean? {
            val assumption = assume ?: return null
            if (cond is IrConst && cond.value == true) return true
            if (cond is IrConst && cond.value == false) return false
            if (cond is IrTypeOperatorCall) {
                val arg = unwrapCast(cond.argument)
                if (arg is IrGetValue && arg.symbol.owner in trace.aliasVars) {
                    when (cond.operator) {
                        IrTypeOperator.INSTANCEOF -> {
                            // `e is TargetType`: true if assumed type is a subtype of typeOperand
                            if (SymbolMatcher.isTypeRefSubtypeOf(assumption.targetType, cond.typeOperand, pluginContext, file)) {
                                return true
                            }
                            if (SymbolMatcher.isDisjointConcreteClass(assumption.targetType, cond.typeOperand, pluginContext, file)) {
                                return false
                            }
                        }
                        IrTypeOperator.NOT_INSTANCEOF -> {
                            // `e !is TargetType`: false if assumed type is a subtype of typeOperand
                            if (SymbolMatcher.isTypeRefSubtypeOf(assumption.targetType, cond.typeOperand, pluginContext, file)) {
                                return false
                            }
                            if (SymbolMatcher.isDisjointConcreteClass(assumption.targetType, cond.typeOperand, pluginContext, file)) {
                                return true
                            }
                        }
                        else -> Unit
                    }
                }
            }
            if (cond is IrCall && cond.symbol.owner.name.asString() == "not" && cond.arguments.size == 1) {
                val inner = cond.arguments[0]?.let { evaluateTypeAssumption(it, trace) }
                if (inner != null) return !inner
            }
            return null
        }

        private fun unwrapCast(expr: IrExpression): IrExpression =
            if (expr is IrTypeOperatorCall &&
                (expr.operator == IrTypeOperator.IMPLICIT_CAST ||
                    expr.operator == IrTypeOperator.CAST ||
                    expr.operator == IrTypeOperator.SAFE_CAST)
            ) {
                unwrapCast(expr.argument)
            } else {
                expr
            }
    }

    private fun createTryCatchContext(
        state: FlowPathState,
        fnView: FunctionView,
        tryCatchView: TryCatchView,
        file: IrFile
    ): TryCatchContext = object : TryCatchContext {
        override val tryCatch: TryCatchView = tryCatchView
        override val fn: FunctionView = fnView

        override fun <T> PathFlag<T>.get(): T {
            @Suppress("UNCHECKED_CAST")
            return state.flags[id] as T
        }

        override fun <T> PathFlag<T>.set(value: T) {
            state.flags[id] = value
        }

        override fun report(at: LevelElement, message: String, details: String?) {
            DiagnosticHelper.report(
                messageCollector,
                configuredRule.severity,
                rule.ref.id,
                message,
                at,
                file,
                details
            )
        }
    }

    private fun createCallContext(
        state: FlowPathState,
        fnView: FunctionView,
        callView: CallView,
        file: IrFile
    ): CallContext = object : CallContext {
        override val call: CallView = callView
        override val fn: FunctionView = fnView

        override fun <T> PathFlag<T>.get(): T {
            @Suppress("UNCHECKED_CAST")
            return state.flags[id] as T
        }

        override fun <T> PathFlag<T>.set(value: T) {
            state.flags[id] = value
        }

        override fun report(at: LevelElement, message: String, details: String?) {
            DiagnosticHelper.report(
                messageCollector,
                configuredRule.severity,
                rule.ref.id,
                message,
                at,
                file,
                details
            )
        }
    }
}
