package com.zxhhyj.level.api

import kotlin.reflect.KFunction

sealed interface ProofResult {
    data class Proved(val smtLib2: String) : ProofResult
    data class Disproved(val counterexample: Map<String, Long>, val smtLib2: String) : ProofResult
    data class Unknown(val reason: String, val smtLib2: String) : ProofResult
}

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
