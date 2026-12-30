package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI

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
            is IrThrow -> evalExpr(stmt.value, state, fn, fnView, file).copy(terminated = true)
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
                val tryView = FlowIrViews.buildTryCatchView(expr, fn, pluginContext, file)
                if (rule.tryCatchHandlers.isNotEmpty()) {
                    val ctx = FlowIrViews.createTryCatchContext(
                        state,
                        fnView,
                        tryView,
                        configuredRule,
                        messageCollector,
                        file
                    )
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
                mergeStates(listOf(state.copyState(), afterCond))
            }
            is IrCall -> {
                var cur = state
                for (arg in expr.arguments) {
                    if (arg != null && !cur.terminated) {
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
                val view = FlowIrViews.buildCallView(
                    call = call,
                    inFinallyBlock = finallyDepth > 0,
                    inCatchBlock = catchDepth > 0,
                    file = file
                )
                val ctx = FlowIrViews.createCallContext(
                    state,
                    fnView,
                    view,
                    configuredRule,
                    messageCollector,
                    file
                )
                ctx.handler(view)
            }
        }
    }
}
