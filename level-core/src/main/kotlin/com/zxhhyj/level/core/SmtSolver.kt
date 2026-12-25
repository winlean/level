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
        val assumptionFormula = conjoin(assumptions)
        val negatedQuery = FAnd(assumptionFormula, FNot(goal))
        val smtLib2 = buildSmtLib2(assumptions, goal)

        if (containsUnexpandedQuantifier(negatedQuery)) {
            return ProofResult.Unknown("Formula contains symbolic universal quantifier", smtLib2)
        }

        val nnf = toNnf(negatedQuery)
        val branches = toDnfBranches(nnf, maxBranches = 256)
            ?: return ProofResult.Unknown("Formula branching exceeded threshold", smtLib2)

        var sawOpaqueSat = false
        for (branch in branches) {
            val linearizeResult = linearizeConjuncts(branch)
            val system = linearizeResult.constraints + linearizeResult.axioms

            when (val check = checkIntegerSat(system, linearizeResult.vars, depth = 0)) {
                is SatOutcome.Unsat -> Unit
                is SatOutcome.Unknown -> return ProofResult.Unknown(check.reason, smtLib2)
                is SatOutcome.Sat -> {
                    if (linearizeResult.hasOpaque) {
                        sawOpaqueSat = true
                    } else {
                        val witness = check.model
                        val verifiedViolation = assumptions.all { it.evaluate(witness) == true } &&
                            goal.evaluate(witness) == false
                        if (verifiedViolation) {
                            val filtered = witness.filterKeys { it in inputParams || it == "result" }
                                .ifEmpty { witness }
                            return ProofResult.Disproved(filtered, smtLib2)
                        }
                        sawOpaqueSat = true
                    }
                }
            }
        }

        return if (sawOpaqueSat) {
            ProofResult.Unknown("Contains non-linear or opaque subexpressions", smtLib2)
        } else {
            ProofResult.Proved(smtLib2)
        }
    }

    fun isSatisfiable(formulas: List<Formula>): Boolean {
        val conjoined = conjoin(formulas)
        if (containsUnexpandedQuantifier(conjoined)) return true
        val nnf = toNnf(conjoined)
        val branches = toDnfBranches(nnf, maxBranches = 128) ?: return true
        for (branch in branches) {
            val lin = linearizeConjuncts(branch)
            if (checkIntegerSat(lin.constraints + lin.axioms, lin.vars, 0) !is SatOutcome.Unsat) {
                return true
            }
        }
        return false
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

    private fun toDnfBranches(f: Formula, maxBranches: Int): List<List<FCmp>>? = when (f) {
        is FTrue -> listOf(emptyList())
        is FFalse -> emptyList()
        is FCmp -> listOf(listOf(f))
        is FOr -> {
            val l = toDnfBranches(f.left, maxBranches) ?: return null
            val r = toDnfBranches(f.right, maxBranches) ?: return null
            val merged = l + r
            if (merged.size > maxBranches) null else merged
        }
        is FAnd -> {
            val l = toDnfBranches(f.left, maxBranches) ?: return null
            val r = toDnfBranches(f.right, maxBranches) ?: return null
            val out = mutableListOf<List<FCmp>>()
            for (a in l) {
                for (b in r) {
                    out.add(a + b)
                    if (out.size > maxBranches) return null
                }
            }
            out
        }
        is FNot, is FImplies, is FForAll -> error("Expected NNF formula: $f")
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
