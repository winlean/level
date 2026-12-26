package com.zxhhyj.level.api

import kotlin.reflect.KClass
import kotlin.reflect.KFunction

sealed interface ProofResult {
    data class Proved(val smtLib2: String) : ProofResult
    data class Disproved(val counterexample: Map<String, Long>, val smtLib2: String) : ProofResult
    data class Unknown(val reason: String, val smtLib2: String) : ProofResult
}

data class FunctionView(
    val name: String,
    val fqName: String,
    val isSuspend: Boolean,
    val hasBody: Boolean,
    val element: LevelElement
)

data class BlockView(
    val hasSuspendCall: Boolean,
    val element: LevelElement
)

data class ExceptionVar(
    val name: String,
    val type: TypeRef
)

data class TypeCondition(
    val variable: ExceptionVar,
    val targetType: TypeRef
)

infix fun ExceptionVar.isTypeOf(kClass: KClass<*>): TypeCondition =
    TypeCondition(this, TypeRef.from(kClass))

interface ExitPathView {
    fun exitsByThrowing(exception: ExceptionVar?): Boolean
    fun exitsByThrowingType(type: TypeRef): Boolean
    fun calls(callable: CallableRef): Boolean
    fun returnsNormally(): Boolean
}

inline fun <reified T : Any> ExitPathView.exitsByThrowing(): Boolean =
    exitsByThrowingType(TypeRef.of<T>())

fun ExitPathView.calls(fn: KFunction<*>): Boolean =
    calls(CallableRef.from(fn))

interface CatchClauseView {
    val exception: ExceptionVar?
    val caughtType: TypeRef
    val element: LevelElement

    fun canCatchType(type: TypeRef): Boolean
    fun catchesExactlyType(type: TypeRef): Boolean

    fun forAllExitPaths(
        assume: TypeCondition? = null,
        predicate: (ExitPathView) -> Boolean
    ): Boolean
}

inline fun <reified T : Any> CatchClauseView.canCatch(): Boolean =
    canCatchType(TypeRef.of<T>())

inline fun <reified T : Any> CatchClauseView.catchesExactly(): Boolean =
    catchesExactlyType(TypeRef.of<T>())

interface TryCatchView {
    val tryBlock: BlockView
    val catches: List<CatchClauseView>
    val finallyBlock: BlockView?
    val element: LevelElement

    fun alreadyRethrowsBefore(type: TypeRef, clause: CatchClauseView): Boolean
}

inline fun <reified T : Any> TryCatchView.alreadyRethrowsBefore(clause: CatchClauseView): Boolean =
    alreadyRethrowsBefore(TypeRef.of<T>(), clause)

data class LambdaArgView(
    val isSuspend: Boolean,
    val hasSuspendCall: Boolean,
    val element: LevelElement
)

interface CallView {
    val callableFqName: String
    val name: String
    val lambdaArg: LambdaArgView?
    val element: LevelElement
    val receiverType: TypeRef?
    val inFinallyBlock: Boolean
    val inCatchBlock: Boolean

    fun hasReceiverType(type: TypeRef): Boolean
    fun hasArgType(type: TypeRef): Boolean
}

inline fun <reified T : Any> CallView.hasReceiver(): Boolean =
    hasReceiverType(TypeRef.of<T>())

inline fun <reified T : Any> CallView.hasArg(): Boolean =
    hasArgType(TypeRef.of<T>())

class PathFlag<T>(
    val id: String,
    val defaultValue: T
)

interface FlowDiagnosticSink {
    fun report(at: LevelElement, message: String, details: String? = null)
}

interface FlowPathContext : FlowDiagnosticSink {
    val fn: FunctionView
    fun <T> PathFlag<T>.get(): T
    fun <T> PathFlag<T>.set(value: T)
}

interface TryCatchContext : FlowPathContext {
    val tryCatch: TryCatchView
}

interface CallContext : FlowPathContext {
    val call: CallView
}

@DslMarker
annotation class LevelDsl

@LevelDsl
class FlowRuleBuilder internal constructor(
    private val ruleId: String,
    private val defaultSeverity: Severity
) {
    private val predicates = mutableListOf<(FunctionView) -> Boolean>()
    private val tryCatchHandlers = mutableListOf<TryCatchContext.(TryCatchView) -> Unit>()
    private val callHandlers = mutableListOf<Pair<CallableRef, CallContext.(CallView) -> Unit>>()
    private val flags = mutableListOf<PathFlag<*>>()
    private var flagSeq = 0

    fun where(predicate: FunctionFilterScope.() -> Boolean) {
        predicates += { fn -> FunctionFilterScope(fn).predicate() }
    }

    fun <T> pathFlag(default: T): PathFlag<T> {
        val flag = PathFlag("$ruleId#flag${flagSeq++}", default)
        flags += flag
        return flag
    }

    fun onTryCatch(handler: TryCatchContext.(TryCatchView) -> Unit) {
        tryCatchHandlers += handler
    }

    fun onCall(callable: KFunction<*>, handler: CallContext.(CallView) -> Unit) {
        callHandlers += CallableRef.from(callable) to handler
    }

    fun onCallAllOverloads(callable: KFunction<*>, handler: CallContext.(CallView) -> Unit) {
        callHandlers += CallableRef.from(callable).allOverloads() to handler
    }

    fun onCall(callable: CallableRef, handler: CallContext.(CallView) -> Unit) {
        callHandlers += callable to handler
    }

    internal fun build(packClassName: String): FlowRule = FlowRule(
        ref = RuleRef(ruleId, packClassName, defaultSeverity),
        predicates = predicates.toList(),
        flags = flags.toList(),
        tryCatchHandlers = tryCatchHandlers.toList(),
        callHandlers = callHandlers.toList()
    )
}

class FunctionFilterScope(val fn: FunctionView)

// ---------- Symbolic Rule DSL ----------

enum class NumericOpKind { ADD, SUB, MUL, DIV, REM }

data class NumericOpEvent(
    val kind: NumericOpKind,
    val bitWidth: Int,
    val left: SymExpr,
    val right: SymExpr,
    val element: LevelElement
) {
    val dividend: SymExpr get() = left
    val divisor: SymExpr get() = right
    val isRemainder: Boolean get() = kind == NumericOpKind.REM
}

data class StdlibCheckEvent(
    val condition: Formula,
    val element: LevelElement
)

data class CalleePreconditionEvent(
    val calleeName: String,
    val requiredFormula: Formula,
    val element: LevelElement
)

enum class SolverMode {
    BUILTIN_ONLY,
    AUTO_Z3_FALLBACK
}

data class LoopStepObligation(
    val assumptions: List<Formula>,
    val goal: Formula
)

data class LoopInvariantEvent(
    val entryGoal: Formula,
    val stepObligations: List<LoopStepObligation>,
    val element: LevelElement
)

data class PostconditionEvent(
    val ensuredFormula: Formula,
    val element: LevelElement
)

data class SymbolicCallEvent(
    val calleeName: String,
    val args: List<SymExpr>,
    val element: LevelElement
)

interface SymbolicContext : FlowDiagnosticSink {
    val fn: FunctionView
    fun prove(
        goal: Formula,
        at: LevelElement,
        message: String,
        kind: String = "Proof",
        extraAssumptions: List<Formula> = emptyList(),
        overrideAssumptions: List<Formula>? = null,
        reportUnknown: Boolean? = null
    ): ProofResult

    fun assume(formula: Formula)
}

@LevelDsl
class SymbolicRuleBuilder internal constructor(
    private val ruleId: String,
    private val defaultSeverity: Severity
) {
    private val predicates = mutableListOf<(FunctionView) -> Boolean>()
    private val numericHandlers = mutableListOf<SymbolicContext.(NumericOpEvent) -> Unit>()
    private val divOrRemHandlers = mutableListOf<SymbolicContext.(NumericOpEvent) -> Unit>()
    private val checkHandlers = mutableListOf<SymbolicContext.(StdlibCheckEvent) -> Unit>()
    private val calleePreconditionHandlers = mutableListOf<SymbolicContext.(CalleePreconditionEvent) -> Unit>()
    private val loopInvariantHandlers = mutableListOf<SymbolicContext.(LoopInvariantEvent) -> Unit>()
    private val postconditionHandlers = mutableListOf<SymbolicContext.(PostconditionEvent) -> Unit>()
    private val callHandlers = mutableListOf<Pair<CallableRef, SymbolicContext.(SymbolicCallEvent) -> Unit>>()
    private var solverMode: SolverMode = SolverMode.BUILTIN_ONLY
    private var reportUnknown: Boolean = true

    fun solver(mode: SolverMode) {
        solverMode = mode
    }

    fun reportUnknown(enabled: Boolean) {
        reportUnknown = enabled
    }

    fun where(predicate: FunctionFilterScope.() -> Boolean) {
        predicates += { fn -> FunctionFilterScope(fn).predicate() }
    }

    fun onNumericOp(handler: SymbolicContext.(NumericOpEvent) -> Unit) {
        numericHandlers += handler
    }

    fun onDivOrRem(handler: SymbolicContext.(NumericOpEvent) -> Unit) {
        divOrRemHandlers += handler
    }

    fun onStdlibCheck(handler: SymbolicContext.(StdlibCheckEvent) -> Unit) {
        checkHandlers += handler
    }

    fun onCalleePrecondition(handler: SymbolicContext.(CalleePreconditionEvent) -> Unit) {
        calleePreconditionHandlers += handler
    }

    fun onLoopInvariant(handler: SymbolicContext.(LoopInvariantEvent) -> Unit) {
        loopInvariantHandlers += handler
    }

    fun onPostcondition(handler: SymbolicContext.(PostconditionEvent) -> Unit) {
        postconditionHandlers += handler
    }

    fun onCall(callable: KFunction<*>, handler: SymbolicContext.(SymbolicCallEvent) -> Unit) {
        callHandlers += CallableRef.from(callable) to handler
    }

    fun onCallAllOverloads(callable: KFunction<*>, handler: SymbolicContext.(SymbolicCallEvent) -> Unit) {
        callHandlers += CallableRef.from(callable).allOverloads() to handler
    }

    fun onCall(callable: CallableRef, handler: SymbolicContext.(SymbolicCallEvent) -> Unit) {
        callHandlers += callable to handler
    }

    internal fun build(packClassName: String): SymbolicRule = SymbolicRule(
        ref = RuleRef(ruleId, packClassName, defaultSeverity),
        predicates = predicates.toList(),
        solverMode = solverMode,
        reportUnknown = reportUnknown,
        numericHandlers = numericHandlers.toList(),
        divOrRemHandlers = divOrRemHandlers.toList(),
        checkHandlers = checkHandlers.toList(),
        calleePreconditionHandlers = calleePreconditionHandlers.toList(),
        loopInvariantHandlers = loopInvariantHandlers.toList(),
        postconditionHandlers = postconditionHandlers.toList(),
        callHandlers = callHandlers.toList()
    )
}
