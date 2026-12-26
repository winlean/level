package com.zxhhyj.level.rules.coroutines

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.alreadyRethrowsBefore
import com.zxhhyj.level.api.calls
import com.zxhhyj.level.api.canCatch
import com.zxhhyj.level.api.exitsByThrowing
import com.zxhhyj.level.api.isTypeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KFunction1

object NoSwallowCancellationRule : LevelRulePack() {

    private val runCatchingFn: KFunction1<() -> Any?, Result<Any?>> = ::runCatching

    val noSwallowCancellation by flowRule(defaultSeverity = Severity.ERROR) {
        where { fn.isSuspend }

        onTryCatch { tryCatch ->
            if (!tryCatch.tryBlock.hasSuspendCall) return@onTryCatch

            for (clause in tryCatch.catches) {
                if (!clause.canCatch<CancellationException>()) continue
                if (tryCatch.alreadyRethrowsBefore<CancellationException>(clause)) break

                val safe = clause.forAllExitPaths(
                    assume = clause.exception?.isTypeOf(CancellationException::class)
                ) { path ->
                    path.exitsByThrowing(clause.exception) ||
                        path.exitsByThrowing<CancellationException>() ||
                        path.calls(CoroutineContext::ensureActive) ||
                        path.calls(CoroutineScope::ensureActive)
                }

                if (!safe) {
                    report(
                        at = clause.element,
                        message = "Catch block may swallow CancellationException; rethrow it or call ensureActive()."
                    )
                }
            }
        }

        onCallAllOverloads(runCatchingFn) { call ->
            if (call.lambdaArg?.hasSuspendCall == true) {
                report(
                    at = call.element,
                    message = "runCatching swallows CancellationException inside suspend functions."
                )
            }
        }
    }
}

class NoSwallowCancellationRuleProvider : LevelRuleSetProvider(NoSwallowCancellationRule)
