package com.zxhhyj.level.core

import com.zxhhyj.level.api.CicApp
import com.zxhhyj.level.api.CicConst
import com.zxhhyj.level.api.CicNames
import com.zxhhyj.level.api.CicTerm
import com.zxhhyj.level.api.TacticScope
import com.zxhhyj.level.api.TheoremGoalScope
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TacticEngineExtendedTest {

    private val env = CicPrelude.baseEnv

    private fun prove(goal: CicTerm, block: TacticScope.() -> Unit): CicTerm =
        TacticEngine.prove(env, goal, TacticScope().apply(block).build())

    @Test
    fun `exact solves goal with True intro`() {
        val goal = TheoremGoalScope().run { implies(True, True) }
        prove(goal) {
            intro("h")
            exact(CicConst(CicNames.TRUE_INTRO))
        }
    }

    @Test
    fun `apply unifies lemma binders and leaves remaining premise as subgoal`() {
        val goal = TheoremGoalScope().run {
            forAll("a", Nat) { a ->
                forAll("b", Nat) { b ->
                    implies(a eq b, b eq a)
                }
            }
        }
        prove(goal) {
            intro("a", "b", "h")
            applyLemma("Eq.symm")
            exactHyp("h")
        }
    }

    @Test
    fun `assumption without hint finds matching hypothesis`() {
        val goal = TheoremGoalScope().run { forAll("p", Prop) { p -> implies(p, p) } }
        prove(goal) {
            intro("p", "hp")
            assumption()
        }
    }

    @Test
    fun `split proves conjunction goals`() {
        val goal = TheoremGoalScope().run {
            forAll("p", Prop) { p ->
                forAll("q", Prop) { q ->
                    implies(p, implies(q, and(p, q)))
                }
            }
        }
        prove(goal) {
            intro("p", "q", "hp", "hq")
            split()
            exactHyp("hp")
            exactHyp("hq")
        }
    }

    @Test
    fun `left and right introduce disjunction sides`() {
        val leftGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> forAll("q", Prop) { q -> implies(p, or(p, q)) } }
        }
        prove(leftGoal) {
            intro("p", "q", "hp")
            left()
            exactHyp("hp")
        }

        val rightGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> forAll("q", Prop) { q -> implies(q, or(p, q)) } }
        }
        prove(rightGoal) {
            intro("p", "q", "hq")
            right()
            exactHyp("hq")
        }
    }

    @Test
    fun `cases handles Or with two branches`() {
        val goal = TheoremGoalScope().run {
            forAll("p", Prop) { p ->
                forAll("q", Prop) { q ->
                    implies(or(p, q), or(q, p))
                }
            }
        }
        prove(goal) {
            intro("p", "q", "h")
            cases("h") {
                branch("hp") {
                    right()
                    exactHyp("hp")
                }
                branch("hq") {
                    left()
                    exactHyp("hq")
                }
            }
        }
    }

    @Test
    fun `cases handles Bool with true and false branches`() {
        val goal = TheoremGoalScope().run {
            forAll("b", Bool) { b ->
                or(
                    eq(b, CicConst(CicNames.BOOL_TRUE), Bool),
                    eq(b, CicConst(CicNames.BOOL_FALSE), Bool)
                )
            }
        }
        prove(goal) {
            intro("b")
            cases("b") {
                branch {
                    left()
                    refl()
                }
                branch {
                    right()
                    refl()
                }
            }
        }
    }

    @Test
    fun `exfalso and cases on False close any goal`() {
        val goal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> implies(False, p) }
        }
        prove(goal) {
            intro("p", "h")
            exfalso()
            cases("h") { }
        }
    }

    @Test
    fun `unfold and simpl reduce Nat pred of successor`() {
        val goal = TheoremGoalScope().run {
            eq(CicApp(CicConst(CicNames.NAT_PRED), succ(zero)), zero, Nat)
        }
        prove(goal) {
            unfold(constName = CicNames.NAT_PRED)
            simpl()
            refl()
        }
    }

    @Test
    fun `rewrite with prelude theorem rewrites addition commutativity`() {
        val goal = TheoremGoalScope().run {
            forAll("a", Nat) { a ->
                forAll("b", Nat) { b -> (a + b) eq (b + a) }
            }
        }
        prove(goal) {
            intro("a", "b")
            rewrite(CicNames.NAT_ADD_COMM)
            refl()
        }
    }

    @Test
    fun `rewriteRev rewrites hypothesis equality backwards`() {
        val goal = TheoremGoalScope().run {
            forAll("a", Nat) { a ->
                forAll("b", Nat) { b ->
                    implies(a eq b, b eq a)
                }
            }
        }
        prove(goal) {
            intro("a", "b", "h")
            rewriteRev("h")
            refl()
        }
    }

    @Test
    fun `failing tactics report descriptive exceptions`() {
        val introGoal = TheoremGoalScope().run { True }
        assertFailsWith<TacticFailureException> {
            prove(introGoal) { intro("h") }
        }

        val solveGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> implies(p, p) }
        }
        assertFailsWith<TacticFailureException> {
            prove(solveGoal) { intro("p", "hp") }
        }

        assertFailsWith<CicTypeException> {
            prove(TheoremGoalScope().run { True }) { exact(CicConst(CicNames.FALSE)) }
        }

        val assumptionGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> forAll("q", Prop) { q -> implies(p, q) } }
        }
        assertFailsWith<TacticFailureException> {
            prove(assumptionGoal) { intro("p", "q", "hp"); assumption(); }
        }

        assertFailsWith<TacticFailureException> {
            prove(TheoremGoalScope().run { True }) { refl() }
        }

        assertFailsWith<TacticFailureException> {
            prove(TheoremGoalScope().run { eq(zero, succ(zero), Nat) }) { refl() }
        }

        val nonPiGoal = TheoremGoalScope().run { forAll("p", Prop) { p -> p } }
        assertFailsWith<TacticFailureException> {
            prove(TheoremGoalScope().run { True }) { intro("missing") }
        }
        assertTrue(nonPiGoal != CicConst(CicNames.TRUE))

        assertFailsWith<TacticFailureException> {
            prove(TheoremGoalScope().run { True }) { split() }
        }
        assertFailsWith<TacticFailureException> {
            prove(TheoremGoalScope().run { True }) { left() }
        }
        assertFailsWith<TacticFailureException> {
            prove(TheoremGoalScope().run { True }) { unfold(constName = "No.such.def") }
        }
    }

    @Test
    fun `failing apply and cases report descriptive exceptions`() {
        val applyGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> implies(p, p) }
        }
        assertFailsWith<TacticFailureException> {
            prove(applyGoal) {
                intro("p", "hp")
                applyLemma("Eq.symm")
            }
        }

        val unknownHypGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> implies(p, p) }
        }
        assertFailsWith<TacticFailureException> {
            prove(unknownHypGoal) {
                intro("p", "hp")
                cases("missing") { }
            }
        }

        val propHypGoal = TheoremGoalScope().run {
            forAll("p", Prop) { p -> implies(p, True) }
        }
        assertFailsWith<TacticFailureException> {
            prove(propHypGoal) {
                intro("p", "hp")
                cases("hp") { }
            }
        }
    }
}
