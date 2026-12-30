package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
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
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

internal data class FlowPathState(
    val flags: MutableMap<String, Any?>,
    val terminated: Boolean
) {
    fun copyState(): FlowPathState = FlowPathState(LinkedHashMap(flags), terminated)
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object FlowIrViews {

    fun buildCallView(
        call: IrCall,
        inFinallyBlock: Boolean,
        inCatchBlock: Boolean,
        file: IrFile
    ): CallView {
        val callee = call.symbol.owner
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
        return object : CallView {
            override val callableFqName: String =
                callee.fqNameWhenAvailable?.asString() ?: callee.name.asString()
            override val name: String = callee.name.asString()
            override val lambdaArg: LambdaArgView? = lambdaArg
            override val element: LevelElement = IrLevelElement(call, file)
            override val receiverType: TypeRef? = receiverIrType?.let { SymbolMatcher.toTypeRef(it) }
            override val inFinallyBlock: Boolean = inFinallyBlock
            override val inCatchBlock: Boolean = inCatchBlock

            override fun hasReceiverType(type: TypeRef): Boolean =
                receiverIrType != null && SymbolMatcher.isSubtypeOf(receiverIrType, type)

            override fun hasArgType(type: TypeRef): Boolean =
                valueArgs.any { containsExprType(it, type) }
        }
    }

    fun buildTryCatchView(
        tryExpr: IrTry,
        enclosingFn: IrFunction,
        pluginContext: IrPluginContext?,
        file: IrFile
    ): TryCatchView {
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
            IrCatchClauseView(catchClause, exVar, caughtTypeRef, enclosingFn, pluginContext, file)
        }
        return IrTryCatchView(tryBlockView, catchViews, finallyView, IrLevelElement(tryExpr, file))
    }

    fun createTryCatchContext(
        state: FlowPathState,
        fnView: FunctionView,
        tryCatchView: TryCatchView,
        configuredRule: ConfiguredRule,
        messageCollector: MessageCollector,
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
                configuredRule.rule.ref.id,
                message,
                at,
                file,
                details
            )
        }
    }

    fun createCallContext(
        state: FlowPathState,
        fnView: FunctionView,
        callView: CallView,
        configuredRule: ConfiguredRule,
        messageCollector: MessageCollector,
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
                configuredRule.rule.ref.id,
                message,
                at,
                file,
                details
            )
        }
    }

    fun containsExprType(expr: IrExpression, target: TypeRef): Boolean {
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

    fun containsSuspendCall(element: IrElement?): Boolean {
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

    private class IrTryCatchView(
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

    private class IrCatchClauseView(
        private val irCatch: IrCatch,
        override val exception: ExceptionVar?,
        override val caughtType: TypeRef,
        private val enclosingFn: IrFunction,
        private val pluginContext: IrPluginContext?,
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
            val exits = CatchExitCollector(irCatch.catchParameter, assume, enclosingFn, pluginContext, file)
                .collectExits(irCatch.result, initialPath)
            if (exits.isEmpty()) return true
            return exits.all { exit -> predicate(IrExitPathView(exit)) }
        }
    }
}
