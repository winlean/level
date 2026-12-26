package com.zxhhyj.level.rules.safety

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity

object RequireAndCheckRule : LevelRulePack() {

    val requireAndCheck by symbolicRule(defaultSeverity = Severity.ERROR) {
        reportUnknown(false)

        onStdlibCheck { event ->
            prove(
                goal = event.condition,
                at = event.element,
                message = "check(${event.condition.toPrettyString()}) may fail",
                kind = "Check"
            )
        }

        onCalleePrecondition { event ->
            prove(
                goal = event.requiredFormula,
                at = event.element,
                message = "Call to ${event.calleeName} requires '${event.requiredFormula.toPrettyString()}'",
                kind = "CallRequires"
            )
        }
    }
}

class RequireAndCheckRuleProvider : LevelRuleSetProvider(RequireAndCheckRule)
