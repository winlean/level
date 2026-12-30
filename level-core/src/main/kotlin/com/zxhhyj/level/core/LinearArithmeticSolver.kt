package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import java.math.BigInteger

internal class Rational private constructor(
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

internal data class LinearLeq(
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

internal sealed interface SatOutcome {
    data object Unsat : SatOutcome
    data class Sat(val model: Map<String, Long>) : SatOutcome
    data class Unknown(val reason: String) : SatOutcome
}

internal data class LinearizationResult(
    val constraints: List<LinearLeq>,
    val axioms: List<LinearLeq>,
    val vars: Set<String>,
    val hasOpaque: Boolean
)

/**
 * Linear integer arithmetic (QF_LIA) linearization and Fourier-Motzkin / branch-and-bound solver.
 */
internal object LinearArithmeticSolver {

    private data class LinearForm(
        val coeffs: Map<String, BigInteger>,
        val constTerm: BigInteger,
        val isOpaque: Boolean
    )

    fun linearizeConjuncts(cmps: List<FCmp>): LinearizationResult {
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

    fun checkIntegerSat(constraints: List<LinearLeq>, vars: Set<String>, depth: Int): SatOutcome {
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

    private fun mergeCoeffs(
        a: Map<String, BigInteger>,
        b: Map<String, BigInteger>,
        bSign: Int
    ): Map<String, BigInteger> {
        val out = LinkedHashMap<String, BigInteger>(a.size + b.size)
        for ((k, v) in a) out[k] = v
        val mul = BigInteger.valueOf(bSign.toLong())
        for ((k, v) in b) {
            val sum = (out[k] ?: BigInteger.ZERO) + v * mul
            if (sum == BigInteger.ZERO) out.remove(k) else out[k] = sum
        }
        return out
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
}
