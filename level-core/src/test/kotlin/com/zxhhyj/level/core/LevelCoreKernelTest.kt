package com.zxhhyj.level.core

import com.zxhhyj.level.api.ProofResult
import com.zxhhyj.level.api.SolverMode
import com.zxhhyj.level.api.SymConst
import com.zxhhyj.level.api.SymVar
import com.zxhhyj.level.api.forAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LevelCoreKernelTest {

    @Test
    fun `SmtSolver proves linear implication and rejects counterexample`() {
        val x = SymVar("x")
        val y = SymVar("y")
        val proved = SmtSolver.prove(
            assumptions = listOf(x ge 10L, y ge 1L),
            goal = (x + y) gt 10L,
            inputParams = setOf("x", "y")
        )
        assertIs<ProofResult.Proved>(proved)

        val disproved = SmtSolver.prove(
            assumptions = listOf(x ge 0L),
            goal = (x - y) ge 0L,
            inputParams = setOf("x", "y")
        )
        val ce = assertIs<ProofResult.Disproved>(disproved)
        assertTrue((ce.counterexample["x"] ?: 0L) - (ce.counterexample["y"] ?: 0L) < 0L)
    }

    @Test
    fun `SymbolMatcher maps Kotlin and JVM standard library types across KMP targets`() {
        assertTrue("kotlin.String" in SymbolMatcher.equivalentNames("java.lang.String"))
        assertTrue("kotlin.collections.List" in SymbolMatcher.equivalentNames("java.util.List"))
        assertTrue("kotlin.Throwable" in SymbolMatcher.equivalentNames("java.lang.Throwable"))
        assertTrue(
            "kotlin.coroutines.cancellation.CancellationException" in SymbolMatcher.equivalentNames(
                "java.util.concurrent.CancellationException"
            )
        )
        assertTrue(
            "kotlin.coroutines.SuspendFunction0" in SymbolMatcher.equivalentNames(
                "kotlin.jvm.functions.Function1"
            )
        )
    }

    @Test
    fun `SmtSolver unrolls bounded constant forAll and emits SMT-LIB2 forall for symbolic bounds`() {
        val x = SymVar("x")
        val provedSmall = SmtSolver.prove(
            assumptions = listOf(x ge 10L),
            goal = forAll(SymConst(0), SymConst(4), "i") { i -> (x + i) ge 10L },
            inputParams = setOf("x")
        )
        assertIs<ProofResult.Proved>(provedSmall)

        val n = SymVar("n")
        val symbolicQuantifier = SmtSolver.prove(
            assumptions = listOf(x ge 0L, n ge 1L),
            goal = forAll(SymConst(0), n, "i") { i -> (x + i) ge 0L },
            inputParams = setOf("x", "n"),
            solverMode = SolverMode.BUILTIN_ONLY
        )
        val unknown = assertIs<ProofResult.Unknown>(symbolicQuantifier)
        assertTrue(unknown.smtLib2.contains("(forall ((i Int))"), unknown.smtLib2)
    }

    @Test
    fun `Z3Backend parses SMT-LIB2 integer counterexample models`() {
        val parsed = Z3Backend.parseModel(
            """
            sat
            (
              (define-fun x () Int 0)
              (define-fun y () Int (- 5))
            )
            """.trimIndent()
        )
        assertEquals(mapOf("x" to 0L, "y" to -5L), parsed)
    }
}
