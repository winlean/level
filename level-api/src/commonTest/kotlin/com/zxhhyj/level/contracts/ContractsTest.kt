package com.zxhhyj.level.contracts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContractsTest {

    @Test
    fun `contracts evaluate cleanly at runtime across KMP targets`() {
        var x = 0
        while (x < 3) {
            invariant { x in 0..3 }
            x++
        }
        val doubled = ensures(x * 2) { it == 6 }
        assertEquals(6, doubled)
        assertTrue(forAll(0..2) { it >= 0 })
        assertFalse(forAll(0..2) { it < 2 })
    }
}
