package com.zxhhyj.level.samples

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.SolverMode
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

object CoroutineRules : LevelRulePack() {

    private val runCatchingFn: KFunction1<() -> Any?, Result<Any?>> = ::runCatching

    val noSwallowCancellation by flowRule {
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

object SafetyRules : LevelRulePack() {

    val noDivByZero by symbolicRule {
        onDivOrRem { event ->
            prove(
                goal = event.divisor neq 0L,
                at = event.element,
                message = "Divisor '${event.divisor.toPrettyString()}' may be zero",
                kind = if (event.isRemainder) "ModByZero" else "DivByZero"
            )
        }
    }

    val noDivByZeroDisprovedOnly by symbolicRule {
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

    val requireAndCheck by symbolicRule {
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

object EntitlementGateway {
    fun verifyAccess(userId: Long): Boolean = userId > 0L
}

object TicketIssuer {
    fun issueTicket(userId: Long): String = "ticket-$userId"
}

object BusinessFlowRules : LevelRulePack() {

    val ticketNeedsEntitlement by flowRule {
        val verified = pathFlag(default = false)

        onCall(EntitlementGateway::verifyAccess) {
            verified.set(true)
        }

        onCall(TicketIssuer::issueTicket) { call ->
            if (!verified.get()) {
                report(
                    at = call.element,
                    message = "TicketIssuer.issueTicket called without first calling EntitlementGateway.verifyAccess on this path."
                )
            }
        }
    }
}

object FormalContractRules : LevelRulePack() {

    val loopAndPostcondition by symbolicRule {
        solver(SolverMode.AUTO_Z3_FALLBACK)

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
                message = "Postcondition '${event.ensuredFormula.toPrettyString()}' may fail",
                kind = "Ensures"
            )
        }
    }
}

object FormalTheoremRules : LevelRulePack() {

    val natAddZeroRight by theorem {
        goal {
            forAll("n", Nat) { n -> (n + 0) eq n }
        }
        proof {
            intro("n")
            induction("n") {
                base { refl() }
                step("k", "ih") { _, ih ->
                    simpl()
                    rewrite(ih)
                    refl()
                }
            }
        }
    }

    val natAddComm by theorem {
        goal {
            forAll("a", Nat) { a ->
                forAll("b", Nat) { b -> (a + b) eq (b + a) }
            }
        }
        proof {
            intro("a", "b")
            omega()
        }
    }
}

/** Pure Kotlin interface without any annotations; targets can be extracted and verified by [SampleTheoremPack]. */
interface PureMathSpec {
    fun natDouble(n: Int): Int
}

/** 用于覆盖提取器各种成功路径的纯函数接口 / Pure function interface exercising extractor success paths. */
interface PureMathExtrasSpec {
    fun boolNot(b: Boolean): Boolean
    fun pick(flag: Boolean): Int
    fun addTwo(a: Int): Int
    fun subOne(a: Int): Int
    fun mulThree(a: Int): Int
    fun longConst(): Long
    fun withLocal(a: Int): Int
    fun callKnown(a: Int): Int
}

/** 用于验证二元参数结构递归的纯函数接口 / Pure function interface for two-parameter structural recursion. */
interface PureMathRecSpec {
    fun rec(a: Int, b: Int): Int
}

/** 用于覆盖提取器失败路径的通用接口 / Generic interface exercising extractor failure paths. */
interface PureMathExtractionSpec {
    fun eval(n: Int): Int
}

/** 用于验证不支持类型的纯函数接口 / Pure function interface for unsupported parameter types. */
interface PureMathTextSpec {
    fun text(s: String): Int
}

object SampleTheoremPack : LevelRulePack() {

    val natDoubleEqAddSelf by theorem {
        target(PureMathSpec::natDouble)
        goal {
            forAll("n", Nat) { n ->
                call(PureMathSpec::natDouble, n) eq (n + n)
            }
        }
        proof {
            intro("n")
            induction("n") {
                base {
                    unfold(PureMathSpec::natDouble)
                    refl()
                }
                step("k", "ih") { _, ih ->
                    unfold(PureMathSpec::natDouble)
                    simpl()
                    rewrite(ih)
                    omega()
                }
            }
        }
    }

    val pureMathExtras by theorem {
        target(PureMathExtrasSpec::boolNot)
        target(PureMathExtrasSpec::pick)
        target(PureMathExtrasSpec::addTwo)
        target(PureMathExtrasSpec::subOne)
        target(PureMathExtrasSpec::mulThree)
        target(PureMathExtrasSpec::longConst)
        target(PureMathExtrasSpec::withLocal)
        target(PureMathExtrasSpec::callKnown)
        goal {
            forAll("b", Bool) { b ->
                eq(
                    call(PureMathExtrasSpec::boolNot, b),
                    call(PureMathExtrasSpec::boolNot, b),
                    Bool
                )
            }
        }
        proof {
            intro("b")
            refl()
        }
    }

    val pureMathRec by theorem {
        target(PureMathRecSpec::rec)
        goal {
            forAll("a", Nat) { a ->
                forAll("b", Nat) { b ->
                    call(PureMathRecSpec::rec, a, b) eq call(PureMathRecSpec::rec, a, b)
                }
            }
        }
        proof {
            intro("a", "b")
            refl()
        }
    }

    val pureMathExtraction by theorem {
        target(PureMathExtractionSpec::eval)
        goal {
            forAll("n", Nat) { n ->
                call(PureMathExtractionSpec::eval, n) eq call(PureMathExtractionSpec::eval, n)
            }
        }
        proof {
            intro("n")
            refl()
        }
    }

    val pureMathText by theorem {
        target(PureMathTextSpec::text)
        goal {
            call(PureMathTextSpec::text, zero) eq call(PureMathTextSpec::text, zero)
        }
        proof {
            refl()
        }
    }
}

class SampleRuleProvider : LevelRuleSetProvider(
    CoroutineRules,
    SafetyRules,
    BusinessFlowRules,
    FormalContractRules,
    FormalTheoremRules
)
