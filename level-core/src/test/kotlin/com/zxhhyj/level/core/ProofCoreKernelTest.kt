package com.zxhhyj.level.core

import com.zxhhyj.level.api.ProofResult
import com.zxhhyj.level.api.SymVar
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProofCoreKernelTest {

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
}
