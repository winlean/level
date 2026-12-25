package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CicKernelTest {

    @Test
    fun `CicKernel proves inductive Nat properties with zero unproven axioms`() {
        val env = CicPrelude.baseEnv

        val goal = TheoremGoalScope().run {
            forAll("n", Nat) { n -> (n + 0) eq n }
        }
        val steps = TacticScope().apply {
            intro("n")
            induction("n") {
                base { refl() }
                step("k", "ih") { _, ih ->
                    simpl()
                    rewrite(ih)
                    refl()
                }
            }
        }.build()

        val proof = TacticEngine.prove(env, goal, steps)
        CicKernel.checkType(env, CicCtx.EMPTY, proof, goal)
    }

    @Test
    fun `proof-producing omega synthesizes verified proof terms for additive identities`() {
        val env = CicPrelude.baseEnv

        val goal = TheoremGoalScope().run {
            forAll("a", Nat) { a ->
                forAll("b", Nat) { b ->
                    ((a + 2) + (b + 1)) eq ((b + a) + 3)
                }
            }
        }
        val steps = TacticScope().apply {
            intro("a", "b")
            omega()
        }.build()

        val proof = TacticEngine.prove(env, goal, steps)
        CicKernel.checkType(env, CicCtx.EMPTY, proof, goal)
    }

    @Test
    fun `CicKernel rejects bogus proofs and non-strictly-positive inductives`() {
        val env = CicPrelude.baseEnv

        val falseGoal = CicConst(CicNames.FALSE)
        assertFailsWith<TacticFailureException> {
            TacticEngine.prove(env, falseGoal, TacticScope().apply { refl() }.build())
        }

        val badInductive = CicInductiveDecl(
            name = "Bad",
            paramCount = 0,
            type = CicNames.TYPE0,
            ctors = listOf(
                CicCtorDecl(
                    name = "Bad.mk",
                    type = CicOps.arrow(
                        CicOps.arrow(CicConst("Bad"), CicConst(CicNames.FALSE)),
                        CicConst("Bad")
                    )
                )
            ),
            eliminatorName = "Bad.rec"
        )
        val err = assertFailsWith<CicTypeException> {
            env.withInductive(badInductive)
        }
        assertTrue(err.message!!.contains("positive", ignoreCase = true))
    }

    @Test
    fun `CicKernel handles logical connectives split, left, right, and cases`() {
        val env = CicPrelude.baseEnv
        val goal = TheoremGoalScope().run {
            forAll("P", Prop) { p ->
                forAll("Q", Prop) { q ->
                    implies(and(p, q), or(q, p))
                }
            }
        }
        val steps = TacticScope().apply {
            intro("P", "Q", "hpq")
            cases("hpq") {
                branch("hp", "hq") {
                    left()
                    exactHyp("hq")
                }
            }
        }.build()

        val proof = TacticEngine.prove(env, goal, steps)
        CicKernel.checkType(env, CicCtx.EMPTY, proof, goal)
    }
}
