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
