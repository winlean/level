@file:OptIn(DelicateCoroutinesApi::class)

package com.zxhhyj.level.rules.coroutines

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.hasReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KFunction4

object NoGlobalScopeRule : LevelRulePack() {

    private val launchFn: KFunction4<
        CoroutineScope,
        CoroutineContext,
        CoroutineStart,
        suspend CoroutineScope.() -> Unit,
        Job
    > = CoroutineScope::launch

    private val asyncFn: KFunction4<
        CoroutineScope,
        CoroutineContext,
        CoroutineStart,
        suspend CoroutineScope.() -> Any?,
        Deferred<Any?>
    > = CoroutineScope::async

    val noGlobalScope by flowRule(defaultSeverity = Severity.ERROR) {
        onCallAllOverloads(launchFn) { call ->
            if (call.hasReceiver<GlobalScope>()) {
                report(
                    at = call.element,
                    message = "Avoid GlobalScope.launch; use a structured CoroutineScope instead."
                )
            }
        }

        onCallAllOverloads(asyncFn) { call ->
            if (call.hasReceiver<GlobalScope>()) {
                report(
                    at = call.element,
                    message = "Avoid GlobalScope.async; use a structured CoroutineScope instead."
                )
            }
        }
    }
}

class NoGlobalScopeRuleProvider : LevelRuleSetProvider(NoGlobalScopeRule)
