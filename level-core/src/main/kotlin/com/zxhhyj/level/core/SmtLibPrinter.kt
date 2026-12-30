package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

internal fun buildSmtLib2(assumptions: List<Formula>, goal: Formula): String {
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

internal fun Formula.collectVars(out: MutableSet<String>, bound: Set<String> = emptySet()) {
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
