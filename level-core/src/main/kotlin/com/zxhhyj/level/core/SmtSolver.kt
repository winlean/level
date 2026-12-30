package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

object SmtSolver {

    private const val MAX_CONST_FORALL_UNROLL = 16L
    private const val MAX_SOLVER_NODES = 2048

    private sealed interface ComponentOutcome {
        data object Unsat : ComponentOutcome
        data class Sat(val model: Map<String, Long>, val isOpaque: Boolean) : ComponentOutcome
        data class Unknown(val reason: String) : ComponentOutcome
    }

    fun prove(
        assumptions: List<Formula>,
        goal: Formula,
        inputParams: Set<String>,
        solverMode: SolverMode = SolverMode.BUILTIN_ONLY
    ): ProofResult {
        val result = proveBuiltin(assumptions, goal, inputParams)
        if (result is ProofResult.Unknown && solverMode == SolverMode.AUTO_Z3_FALLBACK) {
            return Z3Backend.solve(result.smtLib2, inputParams, result.reason)
        }
        return result
    }

    fun isSatisfiable(formulas: List<Formula>): Boolean {
        val conjuncts = mutableListOf<Formula>()
        for (f in formulas) flattenConjunction(f, conjuncts)
        if (conjuncts.isEmpty()) return true
        if (conjuncts.any { it is FFalse }) return false

        for (comp in splitConnectedComponents(conjuncts)) {
            if (comp.any { containsUnexpandedQuantifier(it) }) continue
            if (solveComponentLazy(comp, stopOnAnySat = true) is ComponentOutcome.Unsat) {
                return false
            }
        }
        return true
    }

    private fun proveBuiltin(
        assumptions: List<Formula>,
        goal: Formula,
        inputParams: Set<String>
    ): ProofResult {
        val assumptionConjuncts = mutableListOf<Formula>()
        for (a in assumptions) flattenConjunction(a, assumptionConjuncts)
        if (assumptionConjuncts.any { it is FFalse }) {
            return ProofResult.Proved(buildSmtLib2(assumptions, goal))
        }

        val goalNeg = FNot(goal)
        val (goalAssumptions, otherComponents) = partitionByConeOfInfluence(assumptionConjuncts, goalNeg)
        val smtLib2 = buildSmtLib2(goalAssumptions, goal)

        val goalFormulas = goalAssumptions + goalNeg
        if (goalFormulas.any { containsUnexpandedQuantifier(it) }) {
            return ProofResult.Unknown("Formula contains symbolic universal quantifier", smtLib2)
        }

        val goalOutcome = solveComponentLazy(goalFormulas, stopOnAnySat = false)
        when (goalOutcome) {
            is ComponentOutcome.Unsat -> return ProofResult.Proved(smtLib2)
            is ComponentOutcome.Unknown -> return ProofResult.Unknown(goalOutcome.reason, smtLib2)
            is ComponentOutcome.Sat -> {
                val fullModel = LinkedHashMap(goalOutcome.model)
                for (comp in otherComponents) {
                    if (comp.any { containsUnexpandedQuantifier(it) }) continue
                    when (val otherRes = solveComponentLazy(comp, stopOnAnySat = true)) {
                        is ComponentOutcome.Unsat -> return ProofResult.Proved(buildSmtLib2(assumptions, goal))
                        is ComponentOutcome.Sat -> fullModel.putAll(otherRes.model)
                        is ComponentOutcome.Unknown -> Unit
                    }
                }

                if (goalOutcome.isOpaque) {
                    return ProofResult.Unknown("Contains non-linear or opaque subexpressions", smtLib2)
                }

                val verifiedViolation = goalAssumptions.all { it.evaluate(fullModel) == true } &&
                    goal.evaluate(fullModel) == false
                if (verifiedViolation) {
                    val filtered = fullModel.filterKeys { it in inputParams || it == "result" }
                        .ifEmpty { fullModel }
                    return ProofResult.Disproved(filtered, smtLib2)
                }
                return ProofResult.Unknown("Contains non-linear or opaque subexpressions", smtLib2)
            }
        }
    }

    private fun flattenConjunction(f: Formula, out: MutableList<Formula>) {
        when (f) {
            is FTrue -> Unit
            is FAnd -> {
                flattenConjunction(f.left, out)
                flattenConjunction(f.right, out)
            }
            else -> out += f
        }
    }

    private fun partitionByConeOfInfluence(
        assumptions: List<Formula>,
        goalNeg: Formula
    ): Pair<List<Formula>, List<List<Formula>>> {
        if (assumptions.isEmpty()) return emptyList<Formula>() to emptyList()

        val goalVars = linkedSetOf<String>()
        goalNeg.collectVars(goalVars)

        val formulaVars = assumptions.map { f ->
            linkedSetOf<String>().also { f.collectVars(it) }
        }
        val relevant = BooleanArray(assumptions.size)
        val relevantVars = LinkedHashSet(goalVars)

        for (i in assumptions.indices) {
            if (formulaVars[i].isEmpty()) {
                relevant[i] = true
            }
        }

        var changed = true
        while (changed) {
            changed = false
            for (i in assumptions.indices) {
                if (relevant[i]) continue
                val fv = formulaVars[i]
                if (fv.any { it in relevantVars }) {
                    relevant[i] = true
                    relevantVars.addAll(fv)
                    changed = true
                }
            }
        }

        val goalSlice = mutableListOf<Formula>()
        val unrelated = mutableListOf<Formula>()
        for (i in assumptions.indices) {
            if (relevant[i]) goalSlice += assumptions[i] else unrelated += assumptions[i]
        }
        return goalSlice to splitConnectedComponents(unrelated)
    }

    private fun splitConnectedComponents(formulas: List<Formula>): List<List<Formula>> {
        if (formulas.size <= 1) return if (formulas.isEmpty()) emptyList() else listOf(formulas)

        val n = formulas.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val varOwner = HashMap<String, Int>()
        val ground = mutableListOf<Formula>()
        val nonGroundIndices = mutableListOf<Int>()

        for (i in formulas.indices) {
            val vars = linkedSetOf<String>()
            formulas[i].collectVars(vars)
            if (vars.isEmpty()) {
                ground += formulas[i]
            } else {
                nonGroundIndices += i
                for (v in vars) {
                    val prev = varOwner.putIfAbsent(v, i)
                    if (prev != null) union(prev, i)
                }
            }
        }

        val groups = LinkedHashMap<Int, MutableList<Formula>>()
        for (i in nonGroundIndices) {
            groups.getOrPut(find(i)) { mutableListOf() }.add(formulas[i])
        }
        val out = mutableListOf<List<Formula>>()
        if (ground.isNotEmpty()) out += ground
        out.addAll(groups.values)
        return out
    }

    private fun solveComponentLazy(
        formulas: List<Formula>,
        stopOnAnySat: Boolean
    ): ComponentOutcome {
        val nnfAgenda = ArrayList<Formula>(formulas.size)
        for (f in formulas) {
            val nnf = toNnf(f)
            if (nnf is FFalse) return ComponentOutcome.Unsat
            if (nnf !is FTrue) nnfAgenda += nnf
        }
        if (nnfAgenda.isEmpty()) return ComponentOutcome.Sat(emptyMap(), isOpaque = false)

        var remainingNodes = MAX_SOLVER_NODES

        fun search(
            agenda: List<Formula>,
            activeCmps: List<FCmp>,
            activeCmpSet: Set<FCmp>,
            activeDisjs: List<FOr>,
            parentModel: Map<String, Long>?,
            parentOpaque: Boolean
        ): ComponentOutcome {
            val stack = ArrayDeque<Formula>(agenda.size)
            for (i in agenda.lastIndex downTo 0) stack.addFirst(agenda[i])

            val cmps = ArrayList<FCmp>(activeCmps)
            val cmpSet = HashSet<FCmp>(activeCmpSet)
            val disjs = ArrayList<FOr>(activeDisjs)
            var addedCmp = false

            while (stack.isNotEmpty()) {
                when (val cur = stack.removeFirst()) {
                    is FTrue -> Unit
                    is FFalse -> return ComponentOutcome.Unsat
                    is FAnd -> {
                        stack.addFirst(cur.right)
                        stack.addFirst(cur.left)
                    }
                    is FCmp -> {
                        if (cmpSet.add(cur)) {
                            cmps += cur
                            addedCmp = true
                        }
                    }
                    is FOr -> disjs += cur
                    is FNot, is FImplies, is FForAll -> error("Expected NNF formula: $cur")
                }
            }

            val curModel: Map<String, Long>
            val curOpaque: Boolean
            if (addedCmp || parentModel == null) {
                if (--remainingNodes < 0) {
                    return ComponentOutcome.Unknown("Solver search budget exceeded")
                }
                val lin = LinearArithmeticSolver.linearizeConjuncts(cmps)
                when (val sat = LinearArithmeticSolver.checkIntegerSat(lin.constraints + lin.axioms, lin.vars, depth = 0)) {
                    is SatOutcome.Unsat -> return ComponentOutcome.Unsat
                    is SatOutcome.Unknown -> return ComponentOutcome.Unknown(sat.reason)
                    is SatOutcome.Sat -> {
                        curModel = sat.model
                        curOpaque = lin.hasOpaque
                    }
                }
            } else {
                curModel = parentModel
                curOpaque = parentOpaque
            }

            if (disjs.isEmpty()) {
                return ComponentOutcome.Sat(curModel, curOpaque)
            }

            var falsifiedIdx = -1
            var undecidedIdx = -1
            for (i in disjs.indices) {
                when (disjs[i].evaluate(curModel)) {
                    true -> Unit
                    false -> {
                        falsifiedIdx = i
                        break
                    }
                    null -> if (undecidedIdx == -1) undecidedIdx = i
                }
            }
            if (falsifiedIdx == -1 && undecidedIdx == -1) {
                return ComponentOutcome.Sat(curModel, curOpaque)
            }

            val splitIdx = if (falsifiedIdx != -1) falsifiedIdx else undecidedIdx
            val chosen = disjs[splitIdx]
            val restDisjs = ArrayList<FOr>(disjs.size - 1)
            for (i in disjs.indices) {
                if (i != splitIdx) restDisjs += disjs[i]
            }

            val resL = search(listOf(chosen.left), cmps, cmpSet, restDisjs, curModel, curOpaque)
            if (resL is ComponentOutcome.Sat && (stopOnAnySat || !resL.isOpaque)) return resL
            if (stopOnAnySat && resL is ComponentOutcome.Unknown) return resL

            val resR = search(listOf(chosen.right), cmps, cmpSet, restDisjs, curModel, curOpaque)
            if (resR is ComponentOutcome.Sat && (stopOnAnySat || !resR.isOpaque)) return resR
            if (resL is ComponentOutcome.Sat) return resL
            if (resR is ComponentOutcome.Sat) return resR
            if (resL is ComponentOutcome.Unknown) return resL
            if (resR is ComponentOutcome.Unknown) return resR
            return ComponentOutcome.Unsat
        }

        return search(
            agenda = nnfAgenda,
            activeCmps = emptyList(),
            activeCmpSet = emptySet(),
            activeDisjs = emptyList(),
            parentModel = null,
            parentOpaque = false
        )
    }

    private fun containsUnexpandedQuantifier(f: Formula): Boolean = when (f) {
        is FTrue, is FFalse, is FCmp -> false
        is FNot -> containsUnexpandedQuantifier(f.inner)
        is FAnd -> containsUnexpandedQuantifier(f.left) || containsUnexpandedQuantifier(f.right)
        is FOr -> containsUnexpandedQuantifier(f.left) || containsUnexpandedQuantifier(f.right)
        is FImplies -> containsUnexpandedQuantifier(f.premise) || containsUnexpandedQuantifier(f.conclusion)
        is FForAll -> {
            val lo = f.lower.evaluate(emptyMap())
            val hi = f.upperExclusive.evaluate(emptyMap())
            if (lo == null || hi == null || hi - lo > MAX_CONST_FORALL_UNROLL) {
                true
            } else {
                containsUnexpandedQuantifier(f.body)
            }
        }
    }

    private fun toNnf(f: Formula, negated: Boolean = false): Formula = when (f) {
        is FTrue -> if (negated) FFalse else FTrue
        is FFalse -> if (negated) FTrue else FFalse
        is FNot -> toNnf(f.inner, !negated)
        is FAnd -> if (negated) FOr(toNnf(f.left, true), toNnf(f.right, true))
        else FAnd(toNnf(f.left, false), toNnf(f.right, false))
        is FOr -> if (negated) FAnd(toNnf(f.left, true), toNnf(f.right, true))
        else FOr(toNnf(f.left, false), toNnf(f.right, false))
        is FImplies -> if (negated) FAnd(toNnf(f.premise, false), toNnf(f.conclusion, true))
        else FOr(toNnf(f.premise, true), toNnf(f.conclusion, false))
        is FCmp -> {
            val op = if (negated) f.op.negate() else f.op
            when (op) {
                CmpOp.EQ -> FAnd(FCmp(f.left, CmpOp.LE, f.right), FCmp(f.left, CmpOp.GE, f.right))
                CmpOp.NE -> FOr(FCmp(f.left, CmpOp.LT, f.right), FCmp(f.left, CmpOp.GT, f.right))
                else -> FCmp(f.left, op, f.right)
            }
        }
        is FForAll -> {
            val lo = f.lower.evaluate(emptyMap())
                ?: error("Symbolic FForAll should be handled before toNnf: $f")
            val hi = f.upperExclusive.evaluate(emptyMap())
                ?: error("Symbolic FForAll should be handled before toNnf: $f")
            if (hi <= lo) {
                if (negated) FFalse else FTrue
            } else {
                val expanded = (lo until hi).map { k ->
                    toNnf(f.body.substitute(mapOf(f.variable to SymConst(k))), negated)
                }
                if (negated) disjoin(expanded) else conjoin(expanded)
            }
        }
    }
}
