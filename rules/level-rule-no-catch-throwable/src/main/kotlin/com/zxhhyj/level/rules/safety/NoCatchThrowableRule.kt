package com.zxhhyj.level.rules.safety

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.catchesExactly

object NoCatchThrowableRule : LevelRulePack() {

    val noCatchThrowable by flowRule(defaultSeverity = Severity.ERROR) {
        onTryCatch { tryCatch ->
            for (clause in tryCatch.catches) {
                if (!clause.catchesExactly<Throwable>()) continue
                val rethrowsAll = clause.forAllExitPaths { path ->
                    path.exitsByThrowing(clause.exception)
                }
                if (!rethrowsAll) {
                    report(
                        at = clause.element,
                        message = "Avoid catching and swallowing Throwable (may hide Error); catch a specific Exception or rethrow."
                    )
                }
            }
        }
    }
}

class NoCatchThrowableRuleProvider : LevelRuleSetProvider(NoCatchThrowableRule)
