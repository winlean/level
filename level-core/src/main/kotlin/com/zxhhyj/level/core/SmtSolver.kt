package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import java.math.BigInteger

private class Rational private constructor(
    val num: BigInteger,
    val den: BigInteger
) : Comparable<Rational> {
    init {
        require(den > BigInteger.ZERO)
    }

    operator fun plus(other: Rational): Rational =
        of(num * other.den + other.num * den, den * other.den)

    operator fun minus(other: Rational): Rational =
        of(num * other.den - other.num * den, den * other.den)

    operator fun times(other: Rational): Rational =
        of(num * other.num, den * other.den)

    operator fun div(other: Rational): Rational =
        of(num * other.den, den * other.num)

    operator fun unaryMinus(): Rational = Rational(-num, den)

    fun floorToBigInt(): BigInteger {
        val qr = num.divideAndRemainder(den)
        return if (qr[1] < BigInteger.ZERO) qr[0] - BigInteger.ONE else qr[0]
    }

    fun ceilToBigInt(): BigInteger {
        val qr = num.divideAndRemainder(den)
        return if (qr[1] > BigInteger.ZERO) qr[0] + BigInteger.ONE else qr[0]
    }

    override fun compareTo(other: Rational): Int = (num * other.den).compareTo(other.num * den)

    companion object {
        val ZERO = Rational(BigInteger.ZERO, BigInteger.ONE)

        fun of(n: Long): Rational = Rational(BigInteger.valueOf(n), BigInteger.ONE)

        fun of(n: BigInteger, d: BigInteger = BigInteger.ONE): Rational {
            if (n == BigInteger.ZERO) return ZERO
            val sign = if (d < BigInteger.ZERO) -BigInteger.ONE else BigInteger.ONE
            val sn = n * sign
            val sd = d * sign
            val g = sn.abs().gcd(sd)
            return Rational(sn / g, sd / g)
        }
    }
}

private data class LinearLeq(
    val coeffs: Map<String, BigInteger>,
    val constTerm: BigInteger
) {
    fun normalize(): LinearLeq {
        val nonZero = coeffs.filterValues { it != BigInteger.ZERO }
        if (nonZero.isEmpty()) return LinearLeq(emptyMap(), constTerm)
        var g = constTerm.abs()
        for (v in nonZero.values) g = g.gcd(v.abs())
        if (g <= BigInteger.ONE) return LinearLeq(nonZero, constTerm)
        return LinearLeq(nonZero.mapValues { it.value / g }, constTerm / g)
    }
}

object SmtSolver {

    private const val MAX_CONST_FORALL_UNROLL = 16L
    private const val MAX_SOLVER_NODES = 2048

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
                // Check variable-disjoint other components independently so a contradiction in
                // unrelated assumptions still proves the goal vacuously, without any cross-product blowup.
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

        // Ground assumptions (no variables) are always included in the goal slice.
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

    private sealed interface ComponentOutcome {
        data object Unsat : ComponentOutcome
        data class Sat(val model: Map<String, Long>, val isOpaque: Boolean) : ComponentOutcome
        data class Unknown(val reason: String) : ComponentOutcome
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
                val lin = linearizeConjuncts(cmps)
                when (val sat = checkIntegerSat(lin.constraints + lin.axioms, lin.vars, depth = 0)) {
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

            // Lazy theory-guided subsumption: if the current model already satisfies every
            // remaining disjunction, no further case-splitting is needed.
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

    private sealed interface SatOutcome {
        data object Unsat : SatOutcome
        data class Sat(val model: Map<String, Long>) : SatOutcome
        data class Unknown(val reason: String) : SatOutcome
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

    private data class LinearizationResult(
        val constraints: List<LinearLeq>,
        val axioms: List<LinearLeq>,
        val vars: Set<String>,
        val hasOpaque: Boolean
    )

    private data class LinearForm(
        val coeffs: Map<String, BigInteger>,
        val constTerm: BigInteger,
        val isOpaque: Boolean
    )

    private fun linearizeConjuncts(cmps: List<FCmp>): LinearizationResult {
        val constraints = mutableListOf<LinearLeq>()
        val axioms = mutableListOf<LinearLeq>()
        val vars = linkedSetOf<String>()
        var opaque = false
        var auxCounter = 0

        fun freshAux(prefix: String): String = "__${prefix}_${auxCounter++}".also { vars.add(it) }

        fun toLinear(expr: SymExpr): LinearForm = when (expr) {
            is SymConst -> LinearForm(emptyMap(), BigInteger.valueOf(expr.value), false)
            is SymVar -> {
                vars.add(expr.name)
                LinearForm(mapOf(expr.name to BigInteger.ONE), BigInteger.ZERO, expr.isOpaque)
            }
            is SymNeg -> {
                val inner = toLinear(expr.inner)
                LinearForm(inner.coeffs.mapValues { -it.value }, -inner.constTerm, inner.isOpaque)
            }
            is SymAdd -> {
                val l = toLinear(expr.left)
                val r = toLinear(expr.right)
                LinearForm(mergeCoeffs(l.coeffs, r.coeffs, 1), l.constTerm + r.constTerm, l.isOpaque || r.isOpaque)
            }
            is SymSub -> {
                val l = toLinear(expr.left)
                val r = toLinear(expr.right)
                LinearForm(mergeCoeffs(l.coeffs, r.coeffs, -1), l.constTerm - r.constTerm, l.isOpaque || r.isOpaque)
            }
            is SymMul -> {
                val l = toLinear(expr.left)
                val r = toLinear(expr.right)
                when {
                    l.coeffs.isEmpty() -> {
                        val k = l.constTerm
                        LinearForm(r.coeffs.mapValues { it.value * k }.filterValues { it != BigInteger.ZERO }, r.constTerm * k, r.isOpaque)
                    }
                    r.coeffs.isEmpty() -> {
                        val k = r.constTerm
                        LinearForm(l.coeffs.mapValues { it.value * k }.filterValues { it != BigInteger.ZERO }, l.constTerm * k, l.isOpaque)
                    }
                    else -> {
                        val aux = freshAux("mul")
                        LinearForm(mapOf(aux to BigInteger.ONE), BigInteger.ZERO, true)
                    }
                }
            }
            is SymDiv -> {
                val l = toLinear(expr.left)
                val r = toLinear(expr.right)
                val aux = freshAux("div")
                if (r.coeffs.isEmpty() && r.constTerm > BigInteger.ZERO && !l.isOpaque) {
                    val k = r.constTerm
                    axioms += LinearLeq(
                        mergeCoeffs(mapOf(aux to k), l.coeffs, -1),
                        -l.constTerm - (k - BigInteger.ONE)
                    ).normalize()
                    axioms += LinearLeq(
                        mergeCoeffs(l.coeffs, mapOf(aux to k), -1),
                        l.constTerm - (k - BigInteger.ONE)
                    ).normalize()
                }
                LinearForm(mapOf(aux to BigInteger.ONE), BigInteger.ZERO, true)
            }
            is SymMod -> {
                val r = toLinear(expr.right)
                val aux = freshAux("mod")
                if (r.coeffs.isEmpty() && r.constTerm > BigInteger.ZERO) {
                    val k = r.constTerm
                    axioms += LinearLeq(mapOf(aux to BigInteger.ONE), -(k - BigInteger.ONE))
                    axioms += LinearLeq(mapOf(aux to -BigInteger.ONE), -(k - BigInteger.ONE))
                }
                LinearForm(mapOf(aux to BigInteger.ONE), BigInteger.ZERO, true)
            }
        }

        for (cmp in cmps) {
            val l = toLinear(cmp.left)
            val r = toLinear(cmp.right)
            if (l.isOpaque || r.isOpaque) opaque = true
            val leq = when (cmp.op) {
                CmpOp.LE -> LinearLeq(mergeCoeffs(l.coeffs, r.coeffs, -1), l.constTerm - r.constTerm)
                CmpOp.LT -> LinearLeq(mergeCoeffs(l.coeffs, r.coeffs, -1), l.constTerm - r.constTerm + BigInteger.ONE)
                CmpOp.GE -> LinearLeq(mergeCoeffs(r.coeffs, l.coeffs, -1), r.constTerm - l.constTerm)
                CmpOp.GT -> LinearLeq(mergeCoeffs(r.coeffs, l.coeffs, -1), r.constTerm - l.constTerm + BigInteger.ONE)
                CmpOp.EQ, CmpOp.NE -> error("EQ/NE should be eliminated in NNF")
            }.normalize()
            constraints += leq
        }

        return LinearizationResult(constraints, axioms, vars, opaque)
    }

    private fun mergeCoeffs(a: Map<String, BigInteger>, b: Map<String, BigInteger>, bSign: Int): Map<String, BigInteger> {
        val out = LinkedHashMap<String, BigInteger>(a.size + b.size)
        for ((k, v) in a) out[k] = v
        val mul = BigInteger.valueOf(bSign.toLong())
        for ((k, v) in b) {
            val sum = (out[k] ?: BigInteger.ZERO) + v * mul
            if (sum == BigInteger.ZERO) out.remove(k) else out[k] = sum
        }
        return out
    }

    private fun checkIntegerSat(constraints: List<LinearLeq>, vars: Set<String>, depth: Int): SatOutcome {
        if (depth > 16) return SatOutcome.Unknown("Integer branch-and-bound depth limit exceeded")
        val cleaned = deduplicateTightest(constraints) ?: return SatOutcome.Unsat
        val varList = vars.toList()
        if (varList.isEmpty()) {
            return if (cleaned.all { it.constTerm <= BigInteger.ZERO }) SatOutcome.Sat(emptyMap()) else SatOutcome.Unsat
        }

        val stack = mutableListOf<Pair<String, List<LinearLeq>>>()
        var current = cleaned

        for (v in varList) {
            stack += v to current
            val pos = current.filter { (it.coeffs[v] ?: BigInteger.ZERO) > BigInteger.ZERO }
            val neg = current.filter { (it.coeffs[v] ?: BigInteger.ZERO) < BigInteger.ZERO }
            val zero = current.filter { (it.coeffs[v] ?: BigInteger.ZERO) == BigInteger.ZERO }

            val next = mutableListOf<LinearLeq>()
            next.addAll(zero)

            for (p in pos) {
                val cp = p.coeffs.getValue(v)
                for (n in neg) {
                    val cn = -n.coeffs.getValue(v)
                    val newCoeffs = LinkedHashMap<String, BigInteger>()
                    for ((kv, cv) in p.coeffs) if (kv != v) newCoeffs[kv] = (newCoeffs[kv] ?: BigInteger.ZERO) + cv * cn
                    for ((kv, cv) in n.coeffs) if (kv != v) newCoeffs[kv] = (newCoeffs[kv] ?: BigInteger.ZERO) + cv * cp
                    next += LinearLeq(newCoeffs, p.constTerm * cn + n.constTerm * cp).normalize()
                }
            }

            current = deduplicateTightest(next) ?: return SatOutcome.Unsat
            if (current.size > 512) return SatOutcome.Unknown("Constraint system exceeded Fourier-Motzkin bound")
        }

        for (c in current) {
            if (c.coeffs.isEmpty() && c.constTerm > BigInteger.ZERO) return SatOutcome.Unsat
        }

        val assignment = LinkedHashMap<String, Rational>()
        for ((v, levelConstraints) in stack.asReversed()) {
            var lower: Rational? = null
            var upper: Rational? = null
            for (c in levelConstraints) {
                val coeff = c.coeffs[v] ?: continue
                var rest = Rational.of(c.constTerm)
                for ((ov, oc) in c.coeffs) {
                    if (ov != v) rest += Rational.of(oc) * (assignment[ov] ?: Rational.ZERO)
                }
                val bound = -rest / Rational.of(coeff)
                if (coeff > BigInteger.ZERO) upper = if (upper == null || bound < upper) bound else upper
                else lower = if (lower == null || bound > lower) bound else lower
            }

            val chosenInt: BigInteger = when {
                lower == null && upper == null -> BigInteger.ZERO
                lower != null && upper == null -> lower.ceilToBigInt().coerceAtLeast(BigInteger.ZERO)
                lower == null && upper != null -> upper.floorToBigInt().coerceAtMost(BigInteger.ZERO)
                else -> {
                    val minInt = lower!!.ceilToBigInt()
                    val maxInt = upper!!.floorToBigInt()
                    if (minInt <= maxInt) {
                        when {
                            BigInteger.ZERO in minInt..maxInt -> BigInteger.ZERO
                            minInt > BigInteger.ZERO -> minInt
                            else -> maxInt
                        }
                    } else {
                        val floorL = lower.floorToBigInt()
                        val ceilL = floorL + BigInteger.ONE
                        val leftBranch = checkIntegerSat(
                            constraints + LinearLeq(mapOf(v to BigInteger.ONE), -floorL),
                            vars,
                            depth + 1
                        )
                        if (leftBranch is SatOutcome.Sat || leftBranch is SatOutcome.Unknown) return leftBranch
                        return checkIntegerSat(
                            constraints + LinearLeq(mapOf(v to -BigInteger.ONE), ceilL),
                            vars,
                            depth + 1
                        )
                    }
                }
            }
            assignment[v] = Rational.of(chosenInt)
        }

        return SatOutcome.Sat(assignment.mapValues { (_, r) -> r.floorToBigInt().toLong() })
    }

    private fun deduplicateTightest(constraints: List<LinearLeq>): List<LinearLeq>? {
        val map = LinkedHashMap<Map<String, BigInteger>, BigInteger>()
        for (raw in constraints) {
            val c = raw.normalize()
            if (c.coeffs.isEmpty()) {
                if (c.constTerm > BigInteger.ZERO) return null
                continue
            }
            val prev = map[c.coeffs]
            if (prev == null || c.constTerm > prev) map[c.coeffs] = c.constTerm
        }
        return map.entries.map { LinearLeq(it.key, it.value) }
    }

    private fun buildSmtLib2(assumptions: List<Formula>, goal: Formula): String {
        val vars = linkedSetOf<String>()
        assumptions.forEach { it.collectVars(vars) }
        goal.collectVars(vars)
        val needsGeneralLogic = assumptions.any { it.needsGeneralSmtLogic() } || goal.needsGeneralSmtLogic()
        val logic = if (needsGeneralLogic) "ALL" else "QF_LIA"
        return buildString {
            appendLine("(set-logic $logic)")
            for (v in vars) appendLine("(declare-const $v Int)")
            for (a in assumptions) appendLine("(assert ${a.toSmtLib()})")
            appendLine("(assert (not ${goal.toSmtLib()}))")
            appendLine("(check-sat)")
        }.trimEnd()
    }
}

private fun Formula.needsGeneralSmtLogic(): Boolean = when (this) {
    is FTrue, is FFalse -> false
    is FNot -> inner.needsGeneralSmtLogic()
    is FAnd -> left.needsGeneralSmtLogic() || right.needsGeneralSmtLogic()
    is FOr -> left.needsGeneralSmtLogic() || right.needsGeneralSmtLogic()
    is FImplies -> premise.needsGeneralSmtLogic() || conclusion.needsGeneralSmtLogic()
    is FForAll -> true
    is FCmp -> left.needsGeneralSmtLogic() || right.needsGeneralSmtLogic()
}

private fun SymExpr.needsGeneralSmtLogic(): Boolean = when (this) {
    is SymConst, is SymVar -> false
    is SymNeg -> inner.needsGeneralSmtLogic()
    is SymAdd -> left.needsGeneralSmtLogic() || right.needsGeneralSmtLogic()
    is SymSub -> left.needsGeneralSmtLogic() || right.needsGeneralSmtLogic()
    is SymMul -> {
        val lConst = left is SymConst
        val rConst = right is SymConst
        (!lConst && !rConst) || left.needsGeneralSmtLogic() || right.needsGeneralSmtLogic()
    }
    is SymDiv, is SymMod -> true
}

private fun SymExpr.collectVars(out: MutableSet<String>, bound: Set<String> = emptySet()) {
    when (this) {
        is SymConst -> Unit
        is SymVar -> if (name !in bound) out.add(name)
        is SymNeg -> inner.collectVars(out, bound)
        is SymAdd -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is SymSub -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is SymMul -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is SymDiv -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is SymMod -> { left.collectVars(out, bound); right.collectVars(out, bound) }
    }
}

private fun SymExpr.toSmtLib(): String = when (this) {
    is SymConst -> if (value < 0) "(- ${-value})" else value.toString()
    is SymVar -> name
    is SymNeg -> "(- ${inner.toSmtLib()})"
    is SymAdd -> "(+ ${left.toSmtLib()} ${right.toSmtLib()})"
    is SymSub -> "(- ${left.toSmtLib()} ${right.toSmtLib()})"
    is SymMul -> "(* ${left.toSmtLib()} ${right.toSmtLib()})"
    is SymDiv -> "(div ${left.toSmtLib()} ${right.toSmtLib()})"
    is SymMod -> "(mod ${left.toSmtLib()} ${right.toSmtLib()})"
}

private fun Formula.collectVars(out: MutableSet<String>, bound: Set<String> = emptySet()) {
    when (this) {
        is FTrue, is FFalse -> Unit
        is FNot -> inner.collectVars(out, bound)
        is FAnd -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is FOr -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is FImplies -> { premise.collectVars(out, bound); conclusion.collectVars(out, bound) }
        is FCmp -> { left.collectVars(out, bound); right.collectVars(out, bound) }
        is FForAll -> {
            lower.collectVars(out, bound)
            upperExclusive.collectVars(out, bound)
            body.collectVars(out, bound + variable)
        }
    }
}

private fun Formula.toSmtLib(): String = when (this) {
    is FTrue -> "true"
    is FFalse -> "false"
    is FNot -> "(not ${inner.toSmtLib()})"
    is FAnd -> "(and ${left.toSmtLib()} ${right.toSmtLib()})"
    is FOr -> "(or ${left.toSmtLib()} ${right.toSmtLib()})"
    is FImplies -> "(=> ${premise.toSmtLib()} ${conclusion.toSmtLib()})"
    is FCmp -> {
        val opSmt = when (op) {
            CmpOp.LT -> "<"
            CmpOp.LE -> "<="
            CmpOp.GT -> ">"
            CmpOp.GE -> ">="
            CmpOp.EQ -> "="
            CmpOp.NE -> "distinct"
        }
        "($opSmt ${left.toSmtLib()} ${right.toSmtLib()})"
    }
    is FForAll -> "(forall (($variable Int)) (=> (and (<= ${lower.toSmtLib()} $variable) (< $variable ${upperExclusive.toSmtLib()})) ${body.toSmtLib()}))"
}

fun conjoin(formulas: List<Formula>): Formula =
    formulas.fold<Formula, Formula>(FTrue) { acc, f ->
        when {
            acc is FTrue -> f
            f is FTrue -> acc
            else -> FAnd(acc, f)
        }
    }

fun disjoin(formulas: List<Formula>): Formula =
    formulas.fold<Formula, Formula>(FFalse) { acc, f ->
        when {
            acc is FFalse -> f
            f is FFalse -> acc
            else -> FOr(acc, f)
        }
    }
