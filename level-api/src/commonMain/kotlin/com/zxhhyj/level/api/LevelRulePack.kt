package com.zxhhyj.level.api

import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

sealed interface LevelRule {
    val ref: RuleRef
}

class FlowRule internal constructor(
    override val ref: RuleRef,
    val predicates: List<(FunctionView) -> Boolean>,
    val flags: List<PathFlag<*>>,
    val tryCatchHandlers: List<TryCatchContext.(TryCatchView) -> Unit>,
    val callHandlers: List<Pair<CallableRef, CallContext.(CallView) -> Unit>>
) : LevelRule

class SymbolicRule internal constructor(
    override val ref: RuleRef,
    val predicates: List<(FunctionView) -> Boolean>,
    val solverMode: SolverMode,
    val reportUnknown: Boolean = true,
    val numericHandlers: List<SymbolicContext.(NumericOpEvent) -> Unit>,
    val divOrRemHandlers: List<SymbolicContext.(NumericOpEvent) -> Unit>,
    val checkHandlers: List<SymbolicContext.(StdlibCheckEvent) -> Unit>,
    val calleePreconditionHandlers: List<SymbolicContext.(CalleePreconditionEvent) -> Unit>,
    val loopInvariantHandlers: List<SymbolicContext.(LoopInvariantEvent) -> Unit>,
    val postconditionHandlers: List<SymbolicContext.(PostconditionEvent) -> Unit>,
    val callHandlers: List<Pair<CallableRef, SymbolicContext.(SymbolicCallEvent) -> Unit>>
) : LevelRule

class TheoremRule internal constructor(
    override val ref: RuleRef,
    val targets: List<CallableRef>,
    val goal: CicTerm,
    val proofSteps: List<TacticStep>
) : LevelRule

/**
 * ServiceLoader SPI for external rule packs.
 * Use [LevelRuleSetProvider] as a public no-arg ServiceLoader wrapper around Kotlin `object` packs.
 */
interface LevelRuleProvider {
    fun rules(): List<LevelRule>
}

open class LevelRuleSetProvider(
    private vararg val packs: LevelRuleProvider
) : LevelRuleProvider {
    override fun rules(): List<LevelRule> = packs.flatMap { it.rules() }
}

/**
 * Base class for external rule packs.
 *
 * Example:
 * ```
 * object CoroutineRules : LevelRulePack() {
 *     val noSwallowCancellation by flowRule { ... }
 * }
 * ```
 */
abstract class LevelRulePack : LevelRuleProvider {
    private val declaredRules = mutableListOf<LevelRule>()

    private fun packClassName(): String = platformClassName(this)
    private fun packPrefix(): String = platformClassPrefix(this)

    protected fun flowRule(
        defaultSeverity: Severity = Severity.ERROR,
        block: FlowRuleBuilder.() -> Unit
    ): RuleDelegate = RuleDelegate(defaultSeverity) { id, packCls, sev ->
        FlowRuleBuilder(id, sev).apply(block).build(packCls)
    }

    protected fun symbolicRule(
        defaultSeverity: Severity = Severity.ERROR,
        block: SymbolicRuleBuilder.() -> Unit
    ): RuleDelegate = RuleDelegate(defaultSeverity) { id, packCls, sev ->
        SymbolicRuleBuilder(id, sev).apply(block).build(packCls)
    }

    protected fun theorem(
        defaultSeverity: Severity = Severity.ERROR,
        block: TheoremRuleBuilder.() -> Unit
    ): RuleDelegate = RuleDelegate(defaultSeverity) { id, packCls, sev ->
        TheoremRuleBuilder(id, sev).apply(block).build(packCls)
    }

    override fun rules(): List<LevelRule> = declaredRules.toList()

    inner class RuleDelegate(
        private val defaultSeverity: Severity,
        private val factory: (String, String, Severity) -> LevelRule
    ) : ReadOnlyProperty<LevelRulePack, RuleRef> {
        private var cached: RuleRef? = null

        operator fun provideDelegate(thisRef: LevelRulePack, property: KProperty<*>): RuleDelegate {
            val id = "${packPrefix()}.${property.name}"
            val rule = factory(id, packClassName(), defaultSeverity)
            declaredRules += rule
            cached = rule.ref
            return this
        }

        override fun getValue(thisRef: LevelRulePack, property: KProperty<*>): RuleRef {
            return cached ?: error("Rule '${property.name}' was not initialized")
        }
    }
}
