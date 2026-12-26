package com.zxhhyj.level.rules.coroutines

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.hasArg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KSuspendFunction2

object NonCancellableCleanupRule : LevelRulePack() {

    private val withContextFn: KSuspendFunction2<
        CoroutineContext,
        suspend CoroutineScope.() -> Any?,
        Any?
    > = ::withContext

    val nonCancellableCleanup by flowRule(defaultSeverity = Severity.ERROR) {
        onCallAllOverloads(withContextFn) { call ->
            if (!call.hasArg<NonCancellable>()) return@onCallAllOverloads

            if (!call.inFinallyBlock && !call.inCatchBlock) {
                report(
                    at = call.element,
                    message = "Use withContext(NonCancellable) only inside finally or catch cleanup blocks."
                )
            } else if (call.lambdaArg?.hasSuspendCall != true) {
                report(
                    at = call.element,
                    message = "withContext(NonCancellable) has no suspending calls; run synchronous cleanup directly."
                )
            }
        }
    }
}

class NonCancellableCleanupRuleProvider : LevelRuleSetProvider(NonCancellableCleanupRule)
