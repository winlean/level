package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType

internal object ExitPathExplorer {
    sealed interface ExitKind {
        data object NORMAL : ExitKind
        data object NormalReturn : ExitKind
        data class Throw(
            val isCaughtExceptionAlias: Boolean,
            val thrownType: IrType?
        ) : ExitKind
    }

    data class PathTrace(
        val calls: List<IrFunction>,
        val aliasVars: Set<IrValueDeclaration>,
        val exitKind: ExitKind,
        val terminated: Boolean = false
    )
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class IrExitPathView(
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

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CatchExitCollector(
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
                        if (SymbolMatcher.isTypeRefSubtypeOf(assumption.targetType, cond.typeOperand, pluginContext, file)) {
                            return true
                        }
                        if (SymbolMatcher.isDisjointConcreteClass(assumption.targetType, cond.typeOperand, pluginContext, file)) {
                            return false
                        }
                    }
                    IrTypeOperator.NOT_INSTANCEOF -> {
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
