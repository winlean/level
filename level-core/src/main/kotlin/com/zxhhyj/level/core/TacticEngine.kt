package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

class TacticFailureException(message: String) : IllegalStateException(message)

/**
 * Executes [TacticStep] scripts to synthesize a raw [CicTerm] proof object,
 * then validates the final term through [CicKernel.checkType].
 */
object TacticEngine {

    private data class Goal(
        val ctx: CicCtx,
        val hypMap: Map<String, String>,
        val target: CicTerm
    )

    private data class ProofState(
        val goals: List<Goal>,
        val assemble: (List<CicTerm>) -> CicTerm
    )

    fun prove(env: CicEnv, goalType: CicTerm, steps: List<TacticStep>): CicTerm {
        CicKernel.checkType(env, CicCtx.EMPTY, goalType, expectSort = true)
        var state = ProofState(
            goals = listOf(Goal(CicCtx.EMPTY, emptyMap(), goalType)),
            assemble = { it.single() }
        )
        for (step in steps) {
            state = runStep(env, state, step)
        }
        if (state.goals.isNotEmpty()) {
            val remaining = state.goals.joinToString("\n") { "  |- ${CicOps.pretty(it.target)}" }
            throw TacticFailureException("Unsolved proof goal(s):\n$remaining")
        }
        val proofTerm = state.assemble(emptyList())
        CicKernel.checkType(env, CicCtx.EMPTY, proofTerm, goalType)
        return proofTerm
    }

    private fun proveSubgoal(env: CicEnv, goal: Goal, steps: List<TacticStep>): CicTerm {
        var state = ProofState(goals = listOf(goal), assemble = { it.single() })
        for (step in steps) {
            state = runStep(env, state, step)
        }
        if (state.goals.isNotEmpty()) {
            val remaining = state.goals.joinToString("\n") { "  |- ${CicOps.pretty(it.target)}" }
            throw TacticFailureException("Unsolved subgoal(s):\n$remaining")
        }
        return state.assemble(emptyList())
    }

    private fun runStep(env: CicEnv, state: ProofState, step: TacticStep): ProofState {
        if (state.goals.isEmpty()) {
            throw TacticFailureException("No remaining goals to apply tactic $step")
        }
        val g0 = state.goals.first()
        val restGoals = state.goals.drop(1)

        val (newSubgoals, fillG0) = applyToTopGoal(env, g0, step)
        return ProofState(
            goals = newSubgoals + restGoals,
            assemble = { allSubproofs ->
                val count = newSubgoals.size
                val mine = allSubproofs.take(count)
                val others = allSubproofs.drop(count)
                val g0Proof = fillG0(mine)
                state.assemble(listOf(g0Proof) + others)
            }
        )
    }

    private fun applyToTopGoal(
        env: CicEnv,
        goal: Goal,
        step: TacticStep
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> = when (step) {
        is TacticStep.Intro -> handleIntro(env, goal, step.names)
        is TacticStep.Exact -> {
            CicKernel.checkType(env, goal.ctx, step.term, goal.target)
            emptyList<Goal>() to { step.term }
        }
        is TacticStep.Assumption -> handleAssumption(env, goal, step.hint)
        is TacticStep.Refl -> handleRefl(env, goal)
        is TacticStep.Apply -> handleApply(env, goal, step.term)
        is TacticStep.Rewrite -> handleRewrite(env, goal, step.eqNameOrConst, step.reverse)
        is TacticStep.Unfold -> handleUnfold(env, goal, step.targetName)
        is TacticStep.Induction -> handleInduction(env, goal, step)
        is TacticStep.Cases -> handleCases(env, goal, step)
        is TacticStep.Split -> handleSplit(env, goal)
        is TacticStep.Left -> handleOrSide(env, goal, isLeft = true)
        is TacticStep.Right -> handleOrSide(env, goal, isLeft = false)
        is TacticStep.ExFalso -> handleExFalso(env, goal)
        is TacticStep.Simpl -> {
            val norm = simplifyForTactic(env, goal.ctx, goal.target)
            listOf(goal.copy(target = norm)) to { it.single() }
        }
        is TacticStep.Omega -> handleOmega(env, goal)
    }

    private fun handleIntro(
        env: CicEnv,
        goal: Goal,
        names: List<String>
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        var curCtx = goal.ctx
        var curMap = goal.hypMap
        var curTarget = goal.target
        val introduced = mutableListOf<Triple<String, String, CicTerm>>() // userName, fvar, dom

        for (name in names) {
            val whnfTarget = CicKernel.whnf(env, curCtx, curTarget)
            val pi = whnfTarget as? CicPi
                ?: throw TacticFailureException("intro '$name' expected Π/implication goal, got ${CicOps.pretty(whnfTarget)}")
            val fvar = CicOps.freshName(name)
            curCtx = curCtx.extend(fvar, pi.domain)
            curMap = curMap + (name to fvar)
            curTarget = CicOps.openBVar(pi.body, CicFVar(fvar))
            introduced += Triple(name, fvar, pi.domain)
        }

        val subgoal = Goal(curCtx, curMap, curTarget)
        return listOf(subgoal) to { proofs ->
            var body = proofs.single()
            for ((userName, fvar, dom) in introduced.asReversed()) {
                body = CicLam(userName, dom, CicOps.closeFVar(body, fvar))
            }
            body
        }
    }

    private fun handleAssumption(
        env: CicEnv,
        goal: Goal,
        hint: String?
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        if (hint != null) {
            val fvar = goal.hypMap[hint]
                ?: throw TacticFailureException("Unknown hypothesis '$hint'")
            val hypType = goal.ctx.typeOf(fvar)!!
            if (!CicKernel.isDefEq(env, goal.ctx, hypType, goal.target)) {
                throw TacticFailureException(
                    "Hypothesis '$hint : ${CicOps.pretty(hypType)}' does not match goal ${CicOps.pretty(goal.target)}"
                )
            }
            return emptyList<Goal>() to { CicFVar(fvar) }
        }

        for ((fvar, hypType) in goal.ctx.asList().asReversed()) {
            if (CicKernel.isDefEq(env, goal.ctx, hypType, goal.target)) {
                return emptyList<Goal>() to { CicFVar(fvar) }
            }
        }
        throw TacticFailureException("No hypothesis matches goal ${CicOps.pretty(goal.target)}")
    }

    private fun handleRefl(
        env: CicEnv,
        goal: Goal
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val w = CicKernel.whnf(env, goal.ctx, goal.target)
        val (head, args) = CicOps.unfoldApps(w)
        if (head !is CicConst || head.name != CicNames.EQ || args.size != 3) {
            throw TacticFailureException("refl requires an Eq goal, got ${CicOps.pretty(w)}")
        }
        val (a, lhs, rhs) = Triple(args[0], args[1], args[2])
        if (!CicKernel.isDefEq(env, goal.ctx, lhs, rhs)) {
            throw TacticFailureException(
                "refl failed: '${CicOps.pretty(lhs)}' is not definitionally equal to '${CicOps.pretty(rhs)}'"
            )
        }
        val term = CicOps.mkApp(CicConst(CicNames.EQ_REFL), a, lhs)
        return emptyList<Goal>() to { term }
    }

    private fun handleApply(
        env: CicEnv,
        goal: Goal,
        rawTerm: CicTerm
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val term = resolveHypConsts(rawTerm, goal.hypMap)
        val termType = CicKernel.inferType(env, goal.ctx, term)
        val (binders, conclusion) = peelPiBinders(env, goal.ctx, termType)

        val subst = LinkedHashMap<String, CicTerm>()
        if (!unifyTerms(env, goal.ctx, conclusion, goal.target, binders.map { it.first }.toSet(), subst)) {
            throw TacticFailureException(
                "apply failed: conclusion ${CicOps.pretty(conclusion)} does not match ${CicOps.pretty(goal.target)}"
            )
        }

        val subgoals = mutableListOf<Goal>()
        val argBuilders = mutableListOf<(Map<Int, CicTerm>) -> CicTerm>()
        var sgIdx = 0
        for ((fvar, dom) in binders) {
            val instantiatedDom = applySubstMap(dom, subst)
            val solved = subst[fvar]
            if (solved != null) {
                argBuilders += { solved }
            } else {
                val myIdx = sgIdx++
                subgoals += Goal(goal.ctx, goal.hypMap, instantiatedDom)
                argBuilders += { map -> map.getValue(myIdx) }
            }
        }

        return subgoals to { proofs ->
            val map = proofs.mapIndexed { idx, p -> idx to p }.toMap()
            val args = argBuilders.map { it(map) }
            CicOps.mkAppList(term, args)
        }
    }

    private fun handleRewrite(
        env: CicEnv,
        goal: Goal,
        eqNameOrConst: String,
        reverse: Boolean
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val eqTerm = goal.hypMap[eqNameOrConst]?.let { CicFVar(it) } ?: CicConst(eqNameOrConst)
        val eqType = CicKernel.inferType(env, goal.ctx, eqTerm)
        val (binders, conclusion) = peelPiBinders(env, goal.ctx, eqType)
        val wConc = CicKernel.whnf(env, goal.ctx, conclusion)
        val (head, eqArgs) = CicOps.unfoldApps(wConc)
        if (head !is CicConst || head.name != CicNames.EQ || eqArgs.size != 3) {
            throw TacticFailureException("rewrite requires an Eq proof, got ${CicOps.pretty(wConc)}")
        }
        val (eqA, rawFrom, rawTo) = if (!reverse) {
            Triple(eqArgs[0], eqArgs[1], eqArgs[2])
        } else {
            Triple(eqArgs[0], eqArgs[2], eqArgs[1])
        }

        val metaSet = binders.map { it.first }.toSet()
        val subst = LinkedHashMap<String, CicTerm>()
        val found = findAndUnifySubterm(env, goal.ctx, goal.target, rawFrom, metaSet, subst)
        if (!found) {
            throw TacticFailureException(
                "rewrite failed: could not find pattern '${CicOps.pretty(rawFrom)}' in '${CicOps.pretty(goal.target)}'"
            )
        }

        val solvedA = applySubstMap(eqA, subst)
        val solvedFrom = applySubstMap(rawFrom, subst)
        val solvedTo = applySubstMap(rawTo, subst)

        // Ensure all binders were instantiated
        val argTerms = binders.map { (fv, _) ->
            subst[fv] ?: throw TacticFailureException("rewrite could not infer parameter '$fv'")
        }
        val baseProof = CicOps.mkAppList(eqTerm, argTerms)
        val fromToProof = if (!reverse) {
            baseProof
        } else {
            CicOps.mkApp(CicConst("Eq.symm"), solvedA, solvedTo, solvedFrom, baseProof)
        }

        val zVar = CicOps.freshName("z")
        val targetWithHole = replaceSubterm(env, goal.ctx, goal.target, solvedFrom, CicFVar(zVar))
        val motive = CicLam("z", solvedA, CicOps.closeFVar(targetWithHole, zVar))
        val newTarget = replaceSubterm(env, goal.ctx, goal.target, solvedFrom, solvedTo)

        val toToFromProof = CicOps.mkApp(CicConst("Eq.symm"), solvedA, solvedFrom, solvedTo, fromToProof)

        return listOf(goal.copy(target = newTarget)) to { proofs ->
            val subProof = proofs.single()
            CicOps.mkApp(CicConst(CicNames.EQ_REC), solvedA, solvedTo, motive, subProof, solvedFrom, toToFromProof)
        }
    }

    private fun handleUnfold(
        env: CicEnv,
        goal: Goal,
        targetName: String
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val def = env.getDef(targetName)
            ?: throw TacticFailureException("Cannot unfold unknown definition '$targetName'")
        val unfolded = unfoldConstInTerm(goal.target, targetName, def.body)
        val simplified = simplifyForTactic(env, goal.ctx, unfolded)
        return listOf(goal.copy(target = simplified)) to { it.single() }
    }

    private fun simplifyForTactic(env: CicEnv, ctx: CicCtx, term: CicTerm): CicTerm {
        val reduced = reduceForTactic(env, ctx, term)
        return when (reduced) {
            is CicSort, is CicBVar, is CicFVar, is CicConst -> reduced
            is CicApp -> CicApp(
                simplifyForTactic(env, ctx, reduced.fn),
                simplifyForTactic(env, ctx, reduced.arg)
            )
            is CicPi -> {
                val fv = CicOps.freshName(reduced.paramName)
                val ext = ctx.extend(fv, reduced.domain)
                val d = simplifyForTactic(env, ctx, reduced.domain)
                val b = simplifyForTactic(env, ext, CicOps.openBVar(reduced.body, CicFVar(fv)))
                CicPi(reduced.paramName, d, CicOps.closeFVar(b, fv))
            }
            is CicLam -> {
                val fv = CicOps.freshName(reduced.paramName)
                val ext = ctx.extend(fv, reduced.domain)
                val d = simplifyForTactic(env, ctx, reduced.domain)
                val b = simplifyForTactic(env, ext, CicOps.openBVar(reduced.body, CicFVar(fv)))
                CicLam(reduced.paramName, d, CicOps.closeFVar(b, fv))
            }
            is CicLet -> simplifyForTactic(env, ctx, CicOps.openBVar(reduced.body, reduced.value))
        }
    }

    private fun reduceForTactic(env: CicEnv, ctx: CicCtx, term: CicTerm, steps: Int = 0): CicTerm {
        if (steps > 5_000) return term
        return when (term) {
            is CicFVar -> ctx.valueOf(term.name)?.let { reduceForTactic(env, ctx, it, steps + 1) } ?: term
            is CicLet -> reduceForTactic(env, ctx, CicOps.openBVar(term.body, term.value), steps + 1)
            is CicApp -> {
                val (head, args) = CicOps.unfoldApps(term)
                val rHead = reduceForTactic(env, ctx, head, steps + 1)
                if (rHead is CicLam && args.isNotEmpty()) {
                    val beta = CicOps.openBVar(rHead.body, args[0])
                    return reduceForTactic(env, ctx, CicOps.mkAppList(beta, args.drop(1)), steps + 1)
                }
                if (rHead is CicConst && rHead.name == CicNames.NAT_ADD && args.size >= 2) {
                    val a = reduceForTactic(env, ctx, args[0], steps + 1)
                    val (aHead, aArgs) = CicOps.unfoldApps(a)
                    val stepped = when {
                        aHead is CicConst && aHead.name == CicNames.NAT_ZERO && aArgs.isEmpty() -> args[1]
                        aHead is CicConst && aHead.name == CicNames.NAT_SUCC && aArgs.size == 1 ->
                            CicApp(CicConst(CicNames.NAT_SUCC), CicOps.mkApp(CicConst(CicNames.NAT_ADD), aArgs[0], args[1]))
                        else -> null
                    }
                    if (stepped != null) {
                        return reduceForTactic(env, ctx, CicOps.mkAppList(stepped, args.drop(2)), steps + 1)
                    }
                }
                if (rHead is CicConst && rHead.name == CicNames.NAT_MUL && args.size >= 2) {
                    val a = reduceForTactic(env, ctx, args[0], steps + 1)
                    val (aHead, aArgs) = CicOps.unfoldApps(a)
                    val stepped = when {
                        aHead is CicConst && aHead.name == CicNames.NAT_ZERO && aArgs.isEmpty() -> CicConst(CicNames.NAT_ZERO)
                        aHead is CicConst && aHead.name == CicNames.NAT_SUCC && aArgs.size == 1 ->
                            CicOps.mkApp(
                                CicConst(CicNames.NAT_ADD),
                                args[1],
                                CicOps.mkApp(CicConst(CicNames.NAT_MUL), aArgs[0], args[1])
                            )
                        else -> null
                    }
                    if (stepped != null) {
                        return reduceForTactic(env, ctx, CicOps.mkAppList(stepped, args.drop(2)), steps + 1)
                    }
                }
                if (rHead is CicConst && rHead.name == CicNames.NAT_REC && args.size >= 4) {
                    val n = reduceForTactic(env, ctx, args[3], steps + 1)
                    val (nHead, nArgs) = CicOps.unfoldApps(n)
                    val stepped = when {
                        nHead is CicConst && nHead.name == CicNames.NAT_ZERO && nArgs.isEmpty() -> args[1]
                        nHead is CicConst && nHead.name == CicNames.NAT_SUCC && nArgs.size == 1 ->
                            CicOps.mkApp(
                                args[2],
                                nArgs[0],
                                CicOps.mkApp(CicConst(CicNames.NAT_REC), args[0], args[1], args[2], nArgs[0])
                            )
                        else -> null
                    }
                    if (stepped != null) {
                        return reduceForTactic(env, ctx, CicOps.mkAppList(stepped, args.drop(4)), steps + 1)
                    }
                }
                if (rHead != head) CicOps.mkAppList(rHead, args) else term
            }
            else -> term
        }
    }

    private fun handleInduction(
        env: CicEnv,
        goal: Goal,
        step: TacticStep.Induction
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val fvar = goal.hypMap[step.hypName]
            ?: throw TacticFailureException("Unknown hypothesis '${step.hypName}' for induction")
        val hypType = CicKernel.whnf(env, goal.ctx, goal.ctx.typeOf(fvar)!!)
        if (hypType !is CicConst || hypType.name != CicNames.NAT) {
            throw TacticFailureException("induction currently supports Nat, got ${CicOps.pretty(hypType)}")
        }
        val nat = CicConst(CicNames.NAT)
        val motive = CicLam(step.hypName, nat, CicOps.closeFVar(goal.target, fvar))

        val baseTarget = CicOps.substFVar(goal.target, fvar, CicConst(CicNames.NAT_ZERO))
        val baseProof = proveSubgoal(env, Goal(goal.ctx, goal.hypMap, baseTarget), step.baseBlock)

        val kFVar = CicOps.freshName(step.stepVarName)
        val ihFVar = CicOps.freshName(step.ihName)
        val kTerm = CicFVar(kFVar)
        val ihType = CicOps.substFVar(goal.target, fvar, kTerm)
        val stepCtx = goal.ctx.extend(kFVar, nat).extend(ihFVar, ihType)
        val stepMap = goal.hypMap + (step.stepVarName to kFVar) + (step.ihName to ihFVar)
        val succK = CicApp(CicConst(CicNames.NAT_SUCC), kTerm)
        val stepTarget = CicOps.substFVar(goal.target, fvar, succK)
        val stepBodyProof = proveSubgoal(env, Goal(stepCtx, stepMap, stepTarget), step.stepBlock)
        val stepLambda = CicLam(
            step.stepVarName,
            nat,
            CicOps.closeFVar(
                CicLam(step.ihName, ihType, CicOps.closeFVar(stepBodyProof, ihFVar)),
                kFVar
            )
        )

        val recTerm = CicOps.mkApp(CicConst(CicNames.NAT_REC), motive, baseProof, stepLambda, CicFVar(fvar))
        return emptyList<Goal>() to { recTerm }
    }

    private fun handleCases(
        env: CicEnv,
        goal: Goal,
        step: TacticStep.Cases
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val fvar = goal.hypMap[step.hypName]
            ?: throw TacticFailureException("Unknown hypothesis '${step.hypName}' for cases")
        val hypType = CicKernel.whnf(env, goal.ctx, goal.ctx.typeOf(fvar)!!)
        val (head, args) = CicOps.unfoldApps(hypType)

        return when {
            head is CicConst && head.name == CicNames.FALSE -> {
                val proof = CicOps.mkApp(CicConst(CicNames.FALSE_REC), goal.target, CicFVar(fvar))
                emptyList<Goal>() to { proof }
            }
            head is CicConst && head.name == CicNames.AND && args.size == 2 -> {
                if (step.branches.size != 1) {
                    throw TacticFailureException("cases on And requires 1 branch(a, b)")
                }
                val (binders, block) = step.branches[0]
                val aName = binders.getOrElse(0) { "left" }
                val bName = binders.getOrElse(1) { "right" }
                val aFVar = CicOps.freshName(aName)
                val bFVar = CicOps.freshName(bName)
                val bCtx = goal.ctx.extend(aFVar, args[0]).extend(bFVar, args[1])
                val bMap = goal.hypMap + (aName to aFVar) + (bName to bFVar)
                val bProof = proveSubgoal(env, Goal(bCtx, bMap, goal.target), block)
                val fn = CicLam(
                    aName,
                    args[0],
                    CicOps.closeFVar(CicLam(bName, args[1], CicOps.closeFVar(bProof, bFVar)), aFVar)
                )
                val term = CicOps.mkApp(CicConst(CicNames.AND_REC), args[0], args[1], goal.target, fn, CicFVar(fvar))
                emptyList<Goal>() to { term }
            }
            head is CicConst && head.name == CicNames.OR && args.size == 2 -> {
                if (step.branches.size != 2) {
                    throw TacticFailureException("cases on Or requires 2 branches")
                }
                val (lBinders, lBlock) = step.branches[0]
                val (rBinders, rBlock) = step.branches[1]
                val lName = lBinders.firstOrNull() ?: "hl"
                val rName = rBinders.firstOrNull() ?: "hr"
                val lFVar = CicOps.freshName(lName)
                val rFVar = CicOps.freshName(rName)
                val lProof = proveSubgoal(
                    env,
                    Goal(goal.ctx.extend(lFVar, args[0]), goal.hypMap + (lName to lFVar), goal.target),
                    lBlock
                )
                val rProof = proveSubgoal(
                    env,
                    Goal(goal.ctx.extend(rFVar, args[1]), goal.hypMap + (rName to rFVar), goal.target),
                    rBlock
                )
                val lFn = CicLam(lName, args[0], CicOps.closeFVar(lProof, lFVar))
                val rFn = CicLam(rName, args[1], CicOps.closeFVar(rProof, rFVar))
                val term = CicOps.mkApp(CicConst(CicNames.OR_REC), args[0], args[1], goal.target, lFn, rFn, CicFVar(fvar))
                emptyList<Goal>() to { term }
            }
            head is CicConst && head.name == CicNames.BOOL -> {
                if (step.branches.size != 2) {
                    throw TacticFailureException("cases on Bool requires 2 branches (true, false)")
                }
                val bool = CicConst(CicNames.BOOL)
                val motive = CicLam(step.hypName, bool, CicOps.closeFVar(goal.target, fvar))
                val tTarget = CicOps.substFVar(goal.target, fvar, CicConst(CicNames.BOOL_TRUE))
                val fTarget = CicOps.substFVar(goal.target, fvar, CicConst(CicNames.BOOL_FALSE))
                val tProof = proveSubgoal(env, Goal(goal.ctx, goal.hypMap, tTarget), step.branches[0].second)
                val fProof = proveSubgoal(env, Goal(goal.ctx, goal.hypMap, fTarget), step.branches[1].second)
                val term = CicOps.mkApp(CicConst(CicNames.BOOL_REC), motive, tProof, fProof, CicFVar(fvar))
                emptyList<Goal>() to { term }
            }
            else -> throw TacticFailureException("cases does not support ${CicOps.pretty(hypType)}")
        }
    }

    private fun handleSplit(
        env: CicEnv,
        goal: Goal
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val w = CicKernel.whnf(env, goal.ctx, goal.target)
        val (head, args) = CicOps.unfoldApps(w)
        if (head !is CicConst || head.name != CicNames.AND || args.size != 2) {
            throw TacticFailureException("split requires an And goal, got ${CicOps.pretty(w)}")
        }
        return listOf(
            goal.copy(target = args[0]),
            goal.copy(target = args[1])
        ) to { proofs ->
            CicOps.mkApp(CicConst(CicNames.AND_INTRO), args[0], args[1], proofs[0], proofs[1])
        }
    }

    private fun handleOrSide(
        env: CicEnv,
        goal: Goal,
        isLeft: Boolean
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val w = CicKernel.whnf(env, goal.ctx, goal.target)
        val (head, args) = CicOps.unfoldApps(w)
        if (head !is CicConst || head.name != CicNames.OR || args.size != 2) {
            throw TacticFailureException("left/right requires an Or goal, got ${CicOps.pretty(w)}")
        }
        val chosen = if (isLeft) args[0] else args[1]
        val ctor = if (isLeft) CicNames.OR_INL else CicNames.OR_INR
        return listOf(goal.copy(target = chosen)) to { proofs ->
            CicOps.mkApp(CicConst(ctor), args[0], args[1], proofs.single())
        }
    }

    private fun handleExFalso(
        env: CicEnv,
        goal: Goal
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        return listOf(goal.copy(target = CicConst(CicNames.FALSE))) to { proofs ->
            CicOps.mkApp(CicConst(CicNames.FALSE_REC), goal.target, proofs.single())
        }
    }

    /**
     * Proof-producing `omega` for additive Nat equalities:
     * normalizes both sides modulo associativity, commutativity, and zero identity
     * by emitting verified CIC equality proof terms (using `Nat.add_comm`, `Nat.add_assoc`,
     * `Nat.add_zero`, `Nat.zero_add`, `Eq.trans`, `Eq.symm`, `Eq.cong`) checked by [CicKernel].
     */
    private fun handleOmega(
        env: CicEnv,
        goal: Goal
    ): Pair<List<Goal>, (List<CicTerm>) -> CicTerm> {
        val w = CicKernel.whnf(env, goal.ctx, goal.target)
        val (head, args) = CicOps.unfoldApps(w)
        if (head !is CicConst || head.name != CicNames.EQ || args.size != 3) {
            throw TacticFailureException("omega currently supports Nat equality goals, got ${CicOps.pretty(w)}")
        }
        val (eqType, lhs, rhs) = Triple(args[0], args[1], args[2])
        if (!CicKernel.isDefEq(env, goal.ctx, eqType, CicConst(CicNames.NAT))) {
            throw TacticFailureException("omega requires Eq Nat, got ${CicOps.pretty(eqType)}")
        }
        if (CicKernel.isDefEq(env, goal.ctx, lhs, rhs)) {
            return emptyList<Goal>() to { CicOps.mkApp(CicConst(CicNames.EQ_REFL), eqType, lhs) }
        }

        val (lhsNorm, lhsProof) = normalizeNatAddWithProof(env, goal.ctx, lhs)
        val (rhsNorm, rhsProof) = normalizeNatAddWithProof(env, goal.ctx, rhs)
        if (!CicKernel.isDefEq(env, goal.ctx, lhsNorm, rhsNorm)) {
            throw TacticFailureException(
                "omega could not prove equality:\n  lhs norm: ${CicOps.pretty(lhsNorm)}\n  rhs norm: ${CicOps.pretty(rhsNorm)}"
            )
        }
        val nat = CicConst(CicNames.NAT)
        val rhsSym = CicOps.mkApp(CicConst("Eq.symm"), nat, rhs, rhsNorm, rhsProof)
        val combined = CicOps.mkApp(CicConst("Eq.trans"), nat, lhs, lhsNorm, rhs, lhsProof, rhsSym)
        CicKernel.checkType(env, goal.ctx, combined, goal.target)
        return emptyList<Goal>() to { combined }
    }

    private fun normalizeNatAddWithProof(
        env: CicEnv,
        ctx: CicCtx,
        expr: CicTerm
    ): Pair<CicTerm, CicTerm> {
        val nat = CicConst(CicNames.NAT)
        val (terms, initialProof) = flattenNatAdd(env, ctx, expr)
        if (terms.isEmpty()) {
            val z = CicConst(CicNames.NAT_ZERO)
            return z to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, z)
        }
        // Sort terms canonically using bubble swaps with proven Nat.add_comm + Nat.add_assoc
        val sorted = terms.toMutableList()
        var curTerm = rebuildRightAssoc(sorted)
        var curProof = initialProof

        // Bubble-sort adjacent elements in right-associated sum
        val n = sorted.size
        for (pass in 0 until n) {
            for (i in 0 until n - 1 - pass) {
                val aKey = CicOps.pretty(sorted[i])
                val bKey = CicOps.pretty(sorted[i + 1])
                if (aKey > bKey) {
                    val swapProof = proveSwapAt(sorted, i)
                    val tmp = sorted[i]
                    sorted[i] = sorted[i + 1]
                    sorted[i + 1] = tmp
                    val nextTerm = rebuildRightAssoc(sorted)
                    curProof = CicOps.mkApp(CicConst("Eq.trans"), nat, expr, curTerm, nextTerm, curProof, swapProof)
                    curTerm = nextTerm
                }
            }
        }
        return curTerm to curProof
    }

    private fun flattenNatAdd(env: CicEnv, ctx: CicCtx, expr: CicTerm): Pair<List<CicTerm>, CicTerm> {
        val nat = CicConst(CicNames.NAT)
        val (head, args) = CicOps.unfoldApps(expr)
        if (head is CicConst && head.name == CicNames.NAT_SUCC && args.size == 1) {
            val one = CicApp(CicConst(CicNames.NAT_SUCC), CicConst(CicNames.NAT_ZERO))
            val (innerTerms, innerProof) = flattenNatAdd(env, ctx, args[0])
            if (innerTerms.isEmpty()) {
                return listOf(one) to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, expr)
            }
            val innerBuilt = rebuildRightAssoc(innerTerms)
            val congSucc = CicOps.mkApp(
                CicConst("Eq.cong"),
                nat,
                nat,
                CicConst(CicNames.NAT_SUCC),
                args[0],
                innerBuilt,
                innerProof
            )
            return (listOf(one) + innerTerms) to congSucc
        }
        if (head !is CicConst || head.name != CicNames.NAT_ADD || args.size != 2) {
            if (head is CicConst && head.name == CicNames.NAT_ZERO && args.isEmpty()) {
                return emptyList<CicTerm>() to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, expr)
            }
            val reduced = CicKernel.whnf(env, ctx, expr)
            if (reduced != expr) {
                val (rHead, _) = CicOps.unfoldApps(reduced)
                if (rHead is CicConst && (rHead.name == CicNames.NAT_SUCC || rHead.name == CicNames.NAT_ZERO)) {
                    return flattenNatAdd(env, ctx, reduced)
                }
            }
            return listOf(expr) to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, expr)
        }
        val (lTerms, lProof) = flattenNatAdd(env, ctx, args[0])
        val (rTerms, rProof) = flattenNatAdd(env, ctx, args[1])
        val lBuilt = rebuildRightAssoc(lTerms)
        val rBuilt = rebuildRightAssoc(rTerms)
        val congBoth = congAdd(args[0], lBuilt, args[1], rBuilt, lProof, rProof)

        if (lTerms.isEmpty()) {
            val zProof = CicApp(CicConst(CicNames.NAT_ZERO_ADD), rBuilt)
            val total = CicOps.mkApp(
                CicConst("Eq.trans"),
                nat,
                expr,
                CicOps.mkApp(CicConst(CicNames.NAT_ADD), lBuilt, rBuilt),
                rBuilt,
                congBoth,
                zProof
            )
            return rTerms to total
        }
        if (rTerms.isEmpty()) {
            val zProof = CicApp(CicConst(CicNames.NAT_ADD_ZERO), lBuilt)
            val total = CicOps.mkApp(
                CicConst("Eq.trans"),
                nat,
                expr,
                CicOps.mkApp(CicConst(CicNames.NAT_ADD), lBuilt, rBuilt),
                lBuilt,
                congBoth,
                zProof
            )
            return lTerms to total
        }

        val (assocTerm, assocProof) = reassociateSum(lTerms, rBuilt)
        val combined = CicOps.mkApp(
            CicConst("Eq.trans"),
            nat,
            expr,
            CicOps.mkApp(CicConst(CicNames.NAT_ADD), lBuilt, rBuilt),
            assocTerm,
            congBoth,
            assocProof
        )
        return (lTerms + rTerms) to combined
    }

    private fun reassociateSum(leftTerms: List<CicTerm>, tail: CicTerm): Pair<CicTerm, CicTerm> {
        val nat = CicConst(CicNames.NAT)
        if (leftTerms.size == 1) {
            val res = CicOps.mkApp(CicConst(CicNames.NAT_ADD), leftTerms[0], tail)
            return res to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, res)
        }
        val a = leftTerms[0]
        val rest = leftTerms.drop(1)
        val restTerm = rebuildRightAssoc(rest)
        val lhs = CicOps.mkApp(CicConst(CicNames.NAT_ADD), CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, restTerm), tail)
        val mid = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, CicOps.mkApp(CicConst(CicNames.NAT_ADD), restTerm, tail))
        val assocStep = CicOps.mkApp(CicConst(CicNames.NAT_ADD_ASSOC), a, restTerm, tail)
        val (innerTarget, innerProof) = reassociateSum(rest, tail)
        val finalTarget = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, innerTarget)
        val congRight = congAddRight(a, CicOps.mkApp(CicConst(CicNames.NAT_ADD), restTerm, tail), innerTarget, innerProof)
        val total = CicOps.mkApp(CicConst("Eq.trans"), nat, lhs, mid, finalTarget, assocStep, congRight)
        return finalTarget to total
    }

    private fun proveSwapAt(terms: List<CicTerm>, index: Int): CicTerm {
        val nat = CicConst(CicNames.NAT)
        if (index > 0) {
            val subProof = proveSwapAt(terms.drop(1), index - 1)
            val tailOld = rebuildRightAssoc(terms.drop(1))
            val swappedSub = terms.drop(1).toMutableList().apply {
                val t = this[index - 1]; this[index - 1] = this[index]; this[index] = t
            }
            val tailNew = rebuildRightAssoc(swappedSub)
            return congAddRight(terms[0], tailOld, tailNew, subProof)
        }
        val a = terms[0]
        val b = terms[1]
        if (terms.size == 2) {
            return CicOps.mkApp(CicConst(CicNames.NAT_ADD_COMM), a, b)
        }
        val rest = rebuildRightAssoc(terms.drop(2))
        val t0 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, rest))
        val t1 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, b), rest)
        val t2 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, a), rest)
        val t3 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, rest))

        val p01 = CicOps.mkApp(
            CicConst("Eq.symm"),
            nat,
            t1,
            t0,
            CicOps.mkApp(CicConst(CicNames.NAT_ADD_ASSOC), a, b, rest)
        )
        val p12 = congAddLeft(
            CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, b),
            CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, a),
            rest,
            CicOps.mkApp(CicConst(CicNames.NAT_ADD_COMM), a, b)
        )
        val p23 = CicOps.mkApp(CicConst(CicNames.NAT_ADD_ASSOC), b, a, rest)
        val p02 = CicOps.mkApp(CicConst("Eq.trans"), nat, t0, t1, t2, p01, p12)
        return CicOps.mkApp(CicConst("Eq.trans"), nat, t0, t2, t3, p02, p23)
    }

    private fun rebuildRightAssoc(terms: List<CicTerm>): CicTerm {
        if (terms.isEmpty()) return CicConst(CicNames.NAT_ZERO)
        return terms.reduceRight { acc, t -> CicOps.mkApp(CicConst(CicNames.NAT_ADD), acc, t) }
    }

    private fun congAdd(
        l1: CicTerm,
        l2: CicTerm,
        r1: CicTerm,
        r2: CicTerm,
        lp: CicTerm,
        rp: CicTerm
    ): CicTerm {
        val nat = CicConst(CicNames.NAT)
        val t0 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), l1, r1)
        val t1 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), l2, r1)
        val t2 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), l2, r2)
        val p01 = congAddLeft(l1, l2, r1, lp)
        val p12 = congAddRight(l2, r1, r2, rp)
        return CicOps.mkApp(CicConst("Eq.trans"), nat, t0, t1, t2, p01, p12)
    }

    private fun congAddLeft(l1: CicTerm, l2: CicTerm, r: CicTerm, lp: CicTerm): CicTerm {
        val nat = CicConst(CicNames.NAT)
        val fn = CicOps.lam("x", nat) { x -> CicOps.mkApp(CicConst(CicNames.NAT_ADD), x, r) }
        return CicOps.mkApp(CicConst("Eq.cong"), nat, nat, fn, l1, l2, lp)
    }

    private fun congAddRight(l: CicTerm, r1: CicTerm, r2: CicTerm, rp: CicTerm): CicTerm {
        val nat = CicConst(CicNames.NAT)
        val fn = CicOps.lam("x", nat) { x -> CicOps.mkApp(CicConst(CicNames.NAT_ADD), l, x) }
        return CicOps.mkApp(CicConst("Eq.cong"), nat, nat, fn, r1, r2, rp)
    }

    // ---------- Pattern matching / substitution helpers ----------

    private fun resolveHypConsts(term: CicTerm, hypMap: Map<String, String>): CicTerm = when (term) {
        is CicSort, is CicBVar, is CicFVar -> term
        is CicConst -> hypMap[term.name]?.let { CicFVar(it) } ?: term
        is CicPi -> CicPi(term.paramName, resolveHypConsts(term.domain, hypMap), resolveHypConsts(term.body, hypMap))
        is CicLam -> CicLam(term.paramName, resolveHypConsts(term.domain, hypMap), resolveHypConsts(term.body, hypMap))
        is CicApp -> CicApp(resolveHypConsts(term.fn, hypMap), resolveHypConsts(term.arg, hypMap))
        is CicLet -> CicLet(
            term.name,
            resolveHypConsts(term.type, hypMap),
            resolveHypConsts(term.value, hypMap),
            resolveHypConsts(term.body, hypMap)
        )
    }

    private fun peelPiBinders(
        env: CicEnv,
        ctx: CicCtx,
        type: CicTerm
    ): Pair<List<Pair<String, CicTerm>>, CicTerm> {
        val binders = mutableListOf<Pair<String, CicTerm>>()
        var cur = CicKernel.whnf(env, ctx, type)
        while (cur is CicPi) {
            val fv = CicOps.freshName("?m_${cur.paramName}")
            binders += fv to cur.domain
            cur = CicKernel.whnf(env, ctx, CicOps.openBVar(cur.body, CicFVar(fv)))
        }
        return binders to cur
    }

    private fun unifyTerms(
        env: CicEnv,
        ctx: CicCtx,
        pattern: CicTerm,
        target: CicTerm,
        metas: Set<String>,
        subst: MutableMap<String, CicTerm>
    ): Boolean {
        if (pattern is CicFVar && pattern.name in metas) {
            val existing = subst[pattern.name]
            return if (existing == null) {
                subst[pattern.name] = target
                true
            } else {
                CicKernel.isDefEq(env, ctx, existing, target)
            }
        }
        if (pattern == target) return true
        // Try syntactic structural match first before WHNF (e.g., matching `?a + 0` against `(succ k) + 0`)
        if (pattern is CicApp && target is CicApp) {
            val snap = LinkedHashMap(subst)
            if (unifyTerms(env, ctx, pattern.fn, target.fn, metas, subst) &&
                unifyTerms(env, ctx, pattern.arg, target.arg, metas, subst)
            ) {
                return true
            }
            subst.clear()
            subst.putAll(snap)
        }
        val wp = CicKernel.whnf(env, ctx, pattern)
        val wt = CicKernel.whnf(env, ctx, target)
        if (wp is CicFVar && wp.name in metas) {
            return unifyTerms(env, ctx, wp, wt, metas, subst)
        }
        return when {
            wp is CicApp && wt is CicApp ->
                unifyTerms(env, ctx, wp.fn, wt.fn, metas, subst) &&
                    unifyTerms(env, ctx, wp.arg, wt.arg, metas, subst)
            wp is CicConst && wt is CicConst -> wp.name == wt.name
            wp is CicFVar && wt is CicFVar -> wp.name == wt.name
            wp is CicBVar && wt is CicBVar -> wp.index == wt.index
            wp is CicSort && wt is CicSort -> wp.universe == wt.universe
            else -> CicKernel.isDefEq(env, ctx, applySubstMap(wp, subst), wt)
        }
    }

    private fun findAndUnifySubterm(
        env: CicEnv,
        ctx: CicCtx,
        haystack: CicTerm,
        pattern: CicTerm,
        metas: Set<String>,
        subst: MutableMap<String, CicTerm>
    ): Boolean {
        val snapshot = LinkedHashMap(subst)
        if (unifyTerms(env, ctx, pattern, haystack, metas, subst)) return true
        subst.clear()
        subst.putAll(snapshot)
        return when (haystack) {
            is CicApp -> findAndUnifySubterm(env, ctx, haystack.fn, pattern, metas, subst) ||
                findAndUnifySubterm(env, ctx, haystack.arg, pattern, metas, subst)
            is CicPi -> findAndUnifySubterm(env, ctx, haystack.domain, pattern, metas, subst) ||
                findAndUnifySubterm(env, ctx, haystack.body, pattern, metas, subst)
            is CicLam -> findAndUnifySubterm(env, ctx, haystack.domain, pattern, metas, subst) ||
                findAndUnifySubterm(env, ctx, haystack.body, pattern, metas, subst)
            else -> false
        }
    }

    private fun replaceSubterm(
        env: CicEnv,
        ctx: CicCtx,
        term: CicTerm,
        target: CicTerm,
        replacement: CicTerm
    ): CicTerm {
        if (CicKernel.isDefEq(env, ctx, term, target)) return replacement
        return when (term) {
            is CicApp -> CicApp(
                replaceSubterm(env, ctx, term.fn, target, replacement),
                replaceSubterm(env, ctx, term.arg, target, replacement)
            )
            is CicPi -> CicPi(
                term.paramName,
                replaceSubterm(env, ctx, term.domain, target, replacement),
                replaceSubterm(env, ctx, term.body, target, replacement)
            )
            is CicLam -> CicLam(
                term.paramName,
                replaceSubterm(env, ctx, term.domain, target, replacement),
                replaceSubterm(env, ctx, term.body, target, replacement)
            )
            else -> term
        }
    }

    private fun unfoldConstInTerm(term: CicTerm, name: String, body: CicTerm): CicTerm = when (term) {
        is CicSort, is CicBVar, is CicFVar -> term
        is CicConst -> if (term.name == name) body else term
        is CicPi -> CicPi(term.paramName, unfoldConstInTerm(term.domain, name, body), unfoldConstInTerm(term.body, name, body))
        is CicLam -> CicLam(term.paramName, unfoldConstInTerm(term.domain, name, body), unfoldConstInTerm(term.body, name, body))
        is CicApp -> CicApp(unfoldConstInTerm(term.fn, name, body), unfoldConstInTerm(term.arg, name, body))
        is CicLet -> CicLet(
            term.name,
            unfoldConstInTerm(term.type, name, body),
            unfoldConstInTerm(term.value, name, body),
            unfoldConstInTerm(term.body, name, body)
        )
    }

    private fun applySubstMap(term: CicTerm, subst: Map<String, CicTerm>): CicTerm {
        var cur = term
        for ((k, v) in subst) {
            cur = CicOps.substFVar(cur, k, v)
        }
        return cur
    }
}
