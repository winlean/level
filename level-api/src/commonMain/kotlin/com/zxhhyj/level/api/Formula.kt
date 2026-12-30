package com.zxhhyj.level.api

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
