package sample

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SampleAppTest {

    @Test
    fun `verified functions execute as expected`() = runBlocking {
        assertEquals("ok", fetchWithSafeCatch(false))
        assertNull(fetchWithSafeCatch(true))
        assertEquals("ok", fetchWithEnsureActive())
        assertEquals(33, safeSplit(100, 3))
    }

    @Test
    fun `Claude's Cycles produces 3 edge-disjoint Hamiltonian cycles for odd m`() {
        val afterThreeSteps = traceClaudeCyclePrefix(m = 5, steps = 3, cycle = 0)
        assertTrue(afterThreeSteps.i in 0 until 5 && afterThreeSteps.j in 0 until 5 && afterThreeSteps.k in 0 until 5)
        assertEquals(TorusPoint(0, 0, 0), traceClaudeCyclePrefix(m = 3, steps = 27, cycle = 0))
        assertTrue(verifyClaudesCycles(3))
        assertTrue(verifyClaudesCycles(5))
        assertTrue(verifyClaudesCycles(7))
    }
}
