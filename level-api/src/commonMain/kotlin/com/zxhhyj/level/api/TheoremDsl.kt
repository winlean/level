package com.zxhhyj.level.api

import kotlin.reflect.KFunction

/**
 * Tactic steps recorded by a [TheoremRule] and executed/checked by the trusted CIC kernel.
 */
sealed interface TacticStep {
    data class Intro(val names: List<String>) : TacticStep
    data class Exact(val term: CicTerm) : TacticStep
    data class Assumption(val hint: String? = null) : TacticStep
    data class Apply(val term: CicTerm) : TacticStep
    data object Refl : TacticStep
    data class Rewrite(val eqNameOrConst: String, val reverse: Boolean = false) : TacticStep
    data class Unfold(val targetName: String) : TacticStep
    data class Induction(
        val hypName: String,
        val baseBlock: List<TacticStep>,
        val stepVarName: String,
        val ihName: String,
        val stepBlock: List<TacticStep>
    ) : TacticStep
    data class Cases(
        val hypName: String,
        val branches: List<Pair<List<String>, List<TacticStep>>>
    ) : TacticStep
    data object Split : TacticStep
    data object Left : TacticStep
    data object Right : TacticStep
    data object ExFalso : TacticStep
    data object Simpl : TacticStep
    data object Omega : TacticStep
}

@LevelDsl
class TheoremGoalScope {
    val Prop: CicTerm = CicNames.PROP
    val Type: CicTerm = CicNames.TYPE0
    val Nat: CicTerm = CicConst(CicNames.NAT)
    val Bool: CicTerm = CicConst(CicNames.BOOL)
    val True: CicTerm = CicConst(CicNames.TRUE)
    val False: CicTerm = CicConst(CicNames.FALSE)
    val zero: CicTerm = CicConst(CicNames.NAT_ZERO)

    fun nat(n: Int): CicTerm {
        require(n >= 0) { "Nat literal must be >= 0, got $n" }
        var cur: CicTerm = CicConst(CicNames.NAT_ZERO)
        repeat(n) {
            cur = CicApp(CicConst(CicNames.NAT_SUCC), cur)
        }
        return cur
    }

    fun succ(n: CicTerm): CicTerm = CicApp(CicConst(CicNames.NAT_SUCC), n)

    fun forAll(name: String, domain: CicTerm, body: (CicTerm) -> CicTerm): CicTerm =
        CicOps.pi(name, domain, body)

    fun implies(premise: CicTerm, conclusion: CicTerm): CicTerm =
        CicOps.arrow(premise, conclusion)

    fun not(prop: CicTerm): CicTerm = implies(prop, False)

    fun and(left: CicTerm, right: CicTerm): CicTerm =
        CicOps.mkApp(CicConst(CicNames.AND), left, right)

    fun or(left: CicTerm, right: CicTerm): CicTerm =
        CicOps.mkApp(CicConst(CicNames.OR), left, right)

    fun eq(left: CicTerm, right: CicTerm, type: CicTerm = Nat): CicTerm =
        CicOps.mkApp(CicConst(CicNames.EQ), type, left, right)

    fun call(fn: KFunction<*>, vararg args: CicTerm): CicTerm {
        val ref = CallableRef.from(fn)
        return CicOps.mkAppList(CicConst(CicNames.kotlinDefName(ref)), args.toList())
    }

    fun constRef(name: String): CicTerm = CicConst(name)

    operator fun CicTerm.plus(other: CicTerm): CicTerm =
        CicOps.mkApp(CicConst(CicNames.NAT_ADD), this, other)

    operator fun CicTerm.plus(other: Int): CicTerm = this + nat(other)

    operator fun CicTerm.times(other: CicTerm): CicTerm =
        CicOps.mkApp(CicConst(CicNames.NAT_MUL), this, other)

    operator fun CicTerm.times(other: Int): CicTerm = this * nat(other)

    operator fun CicTerm.minus(other: CicTerm): CicTerm =
        CicOps.mkApp(CicConst(CicNames.NAT_SUB), this, other)

    operator fun CicTerm.minus(other: Int): CicTerm = this - nat(other)

    infix fun CicTerm.eq(other: CicTerm): CicTerm = eq(this, other, Nat)
    infix fun CicTerm.eq(other: Int): CicTerm = eq(this, nat(other), Nat)
}

@LevelDsl
class InductionBranchBuilder {
    private val steps = mutableListOf<TacticStep>()

    fun base(block: TacticScope.() -> Unit) {
        val scope = TacticScope().apply(block)
        baseSteps = scope.build()
    }

    fun step(
        varName: String = "k",
        ihName: String = "ih",
        block: TacticScope.(String, String) -> Unit
    ) {
        this.stepVarName = varName
        this.ihName = ihName
        val scope = TacticScope().apply { block(varName, ihName) }
        stepSteps = scope.build()
    }

    internal var baseSteps: List<TacticStep> = emptyList()
    internal var stepVarName: String = "k"
    internal var ihName: String = "ih"
    internal var stepSteps: List<TacticStep> = emptyList()
    internal val unused: List<TacticStep> get() = steps
}

@LevelDsl
class CasesBuilder {
    internal val branches = mutableListOf<Pair<List<String>, List<TacticStep>>>()

    fun branch(vararg binders: String, block: TacticScope.() -> Unit) {
        branches += binders.toList() to TacticScope().apply(block).build()
    }
}

@LevelDsl
class TacticScope {
    private val steps = mutableListOf<TacticStep>()

    fun intro(vararg names: String) {
        val list = if (names.isEmpty()) listOf("h") else names.toList()
        steps += TacticStep.Intro(list)
    }

    fun exact(term: CicTerm) {
        steps += TacticStep.Exact(term)
    }

    fun exactHyp(name: String) {
        steps += TacticStep.Assumption(name)
    }

    fun assumption() {
        steps += TacticStep.Assumption(null)
    }

    fun apply(term: CicTerm) {
        steps += TacticStep.Apply(term)
    }

    fun applyLemma(name: String) {
        steps += TacticStep.Apply(CicConst(name))
    }

    fun refl() {
        steps += TacticStep.Refl
    }

    fun rewrite(name: String) {
        steps += TacticStep.Rewrite(name, reverse = false)
    }

    fun rewriteRev(name: String) {
        steps += TacticStep.Rewrite(name, reverse = true)
    }

    fun unfold(fn: KFunction<*>) {
        steps += TacticStep.Unfold(CicNames.kotlinDefName(CallableRef.from(fn)))
    }

    fun unfold(constName: String) {
        steps += TacticStep.Unfold(constName)
    }

    fun induction(hypName: String, block: InductionBranchBuilder.() -> Unit) {
        val builder = InductionBranchBuilder().apply(block)
        steps += TacticStep.Induction(
            hypName = hypName,
            baseBlock = builder.baseSteps,
            stepVarName = builder.stepVarName,
            ihName = builder.ihName,
            stepBlock = builder.stepSteps
        )
    }

    fun cases(hypName: String, block: CasesBuilder.() -> Unit) {
        val builder = CasesBuilder().apply(block)
        steps += TacticStep.Cases(hypName, builder.branches.toList())
    }

    fun split() {
        steps += TacticStep.Split
    }

    fun left() {
        steps += TacticStep.Left
    }

    fun right() {
        steps += TacticStep.Right
    }

    fun exfalso() {
        steps += TacticStep.ExFalso
    }

    fun simpl() {
        steps += TacticStep.Simpl
    }

    fun omega() {
        steps += TacticStep.Omega
    }

    fun build(): List<TacticStep> = steps.toList()
}

@LevelDsl
class TheoremRuleBuilder internal constructor(
    private val ruleId: String,
    private val defaultSeverity: Severity
) {
    private val targets = mutableListOf<CallableRef>()
    private var goalTerm: CicTerm? = null
    private var proofSteps: List<TacticStep> = emptyList()

    /**
     * Registers a pure Kotlin function (via strong callable reference, no annotations needed)
     * to be extracted from K2 IR into the CIC environment before checking this theorem.
     */
    fun target(fn: KFunction<*>) {
        targets += CallableRef.from(fn)
    }

    fun goal(block: TheoremGoalScope.() -> CicTerm) {
        goalTerm = TheoremGoalScope().block()
    }

    fun proof(block: TacticScope.() -> Unit) {
        proofSteps = TacticScope().apply(block).build()
    }

    internal fun build(packClassName: String): TheoremRule {
        val g = goalTerm ?: error("Theorem '$ruleId' is missing a goal { ... } block")
        return TheoremRule(
            ref = RuleRef(ruleId, packClassName, defaultSeverity),
            targets = targets.toList(),
            goal = g,
            proofSteps = proofSteps
        )
    }
}
