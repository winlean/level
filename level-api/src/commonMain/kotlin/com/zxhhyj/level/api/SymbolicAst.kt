package com.zxhhyj.level.api

/**
 * Symbolic arithmetic expression AST exposed to symbolic rules and proved by the kernel's SMT engine.
 */
sealed interface SymExpr {
    operator fun plus(other: SymExpr): SymExpr = SymAdd(this, other)
    operator fun minus(other: SymExpr): SymExpr = SymSub(this, other)
    operator fun times(other: SymExpr): SymExpr = SymMul(this, other)
    operator fun plus(other: Long): SymExpr = SymAdd(this, SymConst(other))
    operator fun minus(other: Long): SymExpr = SymSub(this, SymConst(other))
    operator fun times(other: Long): SymExpr = SymMul(this, SymConst(other))
    operator fun unaryMinus(): SymExpr = SymNeg(this)

    infix fun eq(other: SymExpr): Formula = FCmp(this, CmpOp.EQ, other)
    infix fun neq(other: SymExpr): Formula = FCmp(this, CmpOp.NE, other)
    infix fun lt(other: SymExpr): Formula = FCmp(this, CmpOp.LT, other)
    infix fun le(other: SymExpr): Formula = FCmp(this, CmpOp.LE, other)
    infix fun gt(other: SymExpr): Formula = FCmp(this, CmpOp.GT, other)
    infix fun ge(other: SymExpr): Formula = FCmp(this, CmpOp.GE, other)

    infix fun eq(other: Long): Formula = FCmp(this, CmpOp.EQ, SymConst(other))
    infix fun neq(other: Long): Formula = FCmp(this, CmpOp.NE, SymConst(other))
    infix fun lt(other: Long): Formula = FCmp(this, CmpOp.LT, SymConst(other))
    infix fun le(other: Long): Formula = FCmp(this, CmpOp.LE, SymConst(other))
    infix fun gt(other: Long): Formula = FCmp(this, CmpOp.GT, SymConst(other))
    infix fun ge(other: Long): Formula = FCmp(this, CmpOp.GE, SymConst(other))

    fun substitute(env: Map<String, SymExpr>): SymExpr = when (this) {
        is SymConst -> this
        is SymVar -> env[name] ?: this
        is SymAdd -> SymAdd(left.substitute(env), right.substitute(env))
        is SymSub -> SymSub(left.substitute(env), right.substitute(env))
        is SymMul -> SymMul(left.substitute(env), right.substitute(env))
        is SymDiv -> SymDiv(left.substitute(env), right.substitute(env))
        is SymMod -> SymMod(left.substitute(env), right.substitute(env))
        is SymNeg -> SymNeg(inner.substitute(env))
    }

    fun evaluate(model: Map<String, Long>): Long? = when (this) {
        is SymConst -> value
        is SymVar -> if (isOpaque) null else model[name]
        is SymAdd -> {
            val l = left.evaluate(model) ?: return null
            val r = right.evaluate(model) ?: return null
            l + r
        }
        is SymSub -> {
            val l = left.evaluate(model) ?: return null
            val r = right.evaluate(model) ?: return null
            l - r
        }
        is SymMul -> {
            val l = left.evaluate(model) ?: return null
            val r = right.evaluate(model) ?: return null
            l * r
        }
        is SymDiv -> {
            val l = left.evaluate(model) ?: return null
            val r = right.evaluate(model) ?: return null
            if (r == 0L) null else l / r
        }
        is SymMod -> {
            val l = left.evaluate(model) ?: return null
            val r = right.evaluate(model) ?: return null
            if (r == 0L) null else l % r
        }
        is SymNeg -> inner.evaluate(model)?.let { -it }
    }

    fun toPrettyString(): String = when (this) {
        is SymConst -> value.toString()
        is SymVar -> name
        is SymAdd -> "(${left.toPrettyString()} + ${right.toPrettyString()})"
        is SymSub -> "(${left.toPrettyString()} - ${right.toPrettyString()})"
        is SymMul -> "(${left.toPrettyString()} * ${right.toPrettyString()})"
        is SymDiv -> "(${left.toPrettyString()} / ${right.toPrettyString()})"
        is SymMod -> "(${left.toPrettyString()} % ${right.toPrettyString()})"
        is SymNeg -> "(-${inner.toPrettyString()})"
    }
}

data class SymConst(val value: Long) : SymExpr
data class SymVar(val name: String, val isOpaque: Boolean = false) : SymExpr
data class SymAdd(val left: SymExpr, val right: SymExpr) : SymExpr
data class SymSub(val left: SymExpr, val right: SymExpr) : SymExpr
data class SymMul(val left: SymExpr, val right: SymExpr) : SymExpr
data class SymDiv(val left: SymExpr, val right: SymExpr) : SymExpr
data class SymMod(val left: SymExpr, val right: SymExpr) : SymExpr
data class SymNeg(val inner: SymExpr) : SymExpr

enum class CmpOp(val symbol: String) {
    LT("<"), LE("<="), GT(">"), GE(">="), EQ("=="), NE("!=");

    fun negate(): CmpOp = when (this) {
        LT -> GE
        LE -> GT
        GT -> LE
        GE -> LT
        EQ -> NE
        NE -> EQ
    }
}

sealed interface Formula {
    infix fun and(other: Formula): Formula = FAnd(this, other)
    infix fun or(other: Formula): Formula = FOr(this, other)
    infix fun implies(other: Formula): Formula = FImplies(this, other)
    operator fun not(): Formula = FNot(this)

    fun substitute(env: Map<String, SymExpr>): Formula = when (this) {
        is FTrue, is FFalse -> this
        is FNot -> FNot(inner.substitute(env))
        is FAnd -> FAnd(left.substitute(env), right.substitute(env))
        is FOr -> FOr(left.substitute(env), right.substitute(env))
        is FImplies -> FImplies(premise.substitute(env), conclusion.substitute(env))
        is FCmp -> FCmp(left.substitute(env), op, right.substitute(env))
        is FForAll -> FForAll(
            variable = variable,
            lower = lower.substitute(env),
            upperExclusive = upperExclusive.substitute(env),
            body = body.substitute(env - variable)
        )
    }

    fun evaluate(model: Map<String, Long>): Boolean? = when (this) {
        is FTrue -> true
        is FFalse -> false
        is FNot -> inner.evaluate(model)?.let { !it }
        is FAnd -> {
            val l = left.evaluate(model)
            val r = right.evaluate(model)
            when {
                l == false || r == false -> false
                l == true && r == true -> true
                else -> null
            }
        }
        is FOr -> {
            val l = left.evaluate(model)
            val r = right.evaluate(model)
            when {
                l == true || r == true -> true
                l == false && r == false -> false
                else -> null
            }
        }
        is FImplies -> {
            val p = premise.evaluate(model)
            val c = conclusion.evaluate(model)
            when {
                p == false || c == true -> true
                p == true && c == false -> false
                else -> null
            }
        }
        is FCmp -> {
            val l = left.evaluate(model) ?: return null
            val r = right.evaluate(model) ?: return null
            when (op) {
                CmpOp.LT -> l < r
                CmpOp.LE -> l <= r
                CmpOp.GT -> l > r
                CmpOp.GE -> l >= r
                CmpOp.EQ -> l == r
                CmpOp.NE -> l != r
            }
        }
        is FForAll -> {
            val lo = lower.evaluate(model) ?: return null
            val hi = upperExclusive.evaluate(model) ?: return null
            if (hi - lo > 10_000L) return null
            var v = lo
            while (v < hi) {
                val res = body.evaluate(model + (variable to v)) ?: return null
                if (!res) return false
                v++
            }
            true
        }
    }

    fun toPrettyString(): String = when (this) {
        is FTrue -> "true"
        is FFalse -> "false"
        is FNot -> "!(${inner.toPrettyString()})"
        is FAnd -> "(${left.toPrettyString()} && ${right.toPrettyString()})"
        is FOr -> "(${left.toPrettyString()} || ${right.toPrettyString()})"
        is FImplies -> "(${premise.toPrettyString()} ==> ${conclusion.toPrettyString()})"
        is FCmp -> "${left.toPrettyString()} ${op.symbol} ${right.toPrettyString()}"
        is FForAll -> "forAll($variable in ${lower.toPrettyString()} until ${upperExclusive.toPrettyString()}) { ${body.toPrettyString()} }"
    }
}

data object FTrue : Formula
data object FFalse : Formula
data class FNot(val inner: Formula) : Formula
data class FAnd(val left: Formula, val right: Formula) : Formula
data class FOr(val left: Formula, val right: Formula) : Formula
data class FImplies(val premise: Formula, val conclusion: Formula) : Formula
data class FCmp(val left: SymExpr, val op: CmpOp, val right: SymExpr) : Formula
data class FForAll(
    val variable: String,
    val lower: SymExpr,
    val upperExclusive: SymExpr,
    val body: Formula
) : Formula

fun forAll(
    lower: SymExpr,
    upperExclusive: SymExpr,
    variable: String = "i",
    body: (SymExpr) -> Formula
): Formula = FForAll(variable, lower, upperExclusive, body(SymVar(variable)))
