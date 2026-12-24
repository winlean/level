package com.zxhhyj.level.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private object DemoPack : LevelRulePack() {
    val sampleFlow by flowRule(defaultSeverity = Severity.WARN) {
        where { fn.isSuspend }
    }

    val sampleSym by symbolicRule {
        onDivOrRem { ev ->
            prove(ev.divisor neq 0L, at = ev.element, message = "non-zero")
        }
    }
}

class LevelApiDslTest {

    @Test
    fun `LevelRulePack collects strongly typed RuleRefs without strings`() {
        val rules = DemoPack.rules()
        assertEquals(2, rules.size)
        assertTrue(DemoPack.sampleFlow.id.endsWith("DemoPack.sampleFlow"))
        assertEquals(Severity.WARN, DemoPack.sampleFlow.defaultSeverity)
        assertEquals(Severity.ERROR, DemoPack.sampleSym.defaultSeverity)
    }

    @Test
    fun `CallableRef and TypeRef resolve references without strings`() {
        val lowerFn: (String) -> String = String::lowercase
        val fnRef = CallableRef.from(lowerFn as kotlin.reflect.KFunction<*>)
        assertEquals("lowercase", fnRef.name)
        assertNotNull(TypeRef.of<IllegalStateException>().qualifiedName)
    }
}
