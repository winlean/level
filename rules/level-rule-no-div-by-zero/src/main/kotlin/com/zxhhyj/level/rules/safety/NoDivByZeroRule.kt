package com.zxhhyj.level.rules.safety

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity

object NoDivByZeroRule : LevelRulePack() {

    val noDivByZero by symbolicRule(defaultSeverity = Severity.ERROR) {
        reportUnknown(false)

        onDivOrRem { event ->
            prove(
                goal = event.divisor neq 0L,
                at = event.element,
                message = "Divisor '${event.divisor.toPrettyString()}' may be zero",
                kind = if (event.isRemainder) "ModByZero" else "DivByZero"
            )
        }
    }
}

class NoDivByZeroRuleProvider : LevelRuleSetProvider(NoDivByZeroRule)
