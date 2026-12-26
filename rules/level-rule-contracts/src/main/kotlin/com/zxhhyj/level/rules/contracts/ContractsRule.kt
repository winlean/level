package com.zxhhyj.level.rules.contracts

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.SolverMode

object ContractsRule : LevelRulePack() {

    val loopAndPostcondition by symbolicRule(defaultSeverity = Severity.ERROR) {
        solver(SolverMode.AUTO_Z3_FALLBACK)
        reportUnknown(true)

        onLoopInvariant { loop ->
            prove(
                goal = loop.entryGoal,
                at = loop.element,
                message = "Loop invariant '${loop.entryGoal.toPrettyString()}' may not hold on entry",
                kind = "InvariantEntry"
            )
            for (step in loop.stepObligations) {
                prove(
                    goal = step.goal,
                    at = loop.element,
                    message = "Loop invariant '${step.goal.toPrettyString()}' may not be preserved by loop body",
                    kind = "InvariantStep",
                    overrideAssumptions = step.assumptions
                )
            }
        }

        onPostcondition { event ->
            prove(
                goal = event.ensuredFormula,
                at = event.element,
                message = "Function postcondition '${event.ensuredFormula.toPrettyString()}' may fail",
                kind = "Ensures"
            )
        }
    }
}

class ContractsRuleProvider : LevelRuleSetProvider(ContractsRule)
