package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

/**
 * Extracts symbolic boolean conditions, Hoare contract predicates (`invariant`, `ensures`, `forAll`),
 * and common Kotlin stdlib integer bounds for [SymbolicExplorer].
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class SymbolicFormulaExtractor(
    private val explorer: SymbolicExplorer
) {

    fun analyzeCondition(expr: IrExpression, state: SymState): ConditionAnalysis {
        if (expr is IrConst) {
            val b = expr.value as? Boolean
            if (b != null) {
                val f = if (b) FTrue else FFalse
                val nf = if (b) FFalse else FTrue
                return ConditionAnalysis(f, listOf(f), listOf(nf))
            }
        }
        if (expr is IrTypeOperatorCall) return analyzeCondition(expr.argument, state)
        if (expr is IrWhen && expr.branches.size == 2) {
            val b0 = expr.branches[0]
            val b1 = expr.branches[1]
            // Short-circuit `a && b`: when { a -> b; else -> false }
            if ((b1.result as? IrConst)?.value == false) {
                val ca = analyzeCondition(b0.condition, state)
                val rhsState = if (ca.positive.isEmpty()) state else state.copy(
                    pathConditions = state.pathConditions + ca.positive
                )
                val cb = analyzeCondition(b0.result, rhsState)
                val exact = if (ca.exact != null && cb.exact != null) FAnd(ca.exact, cb.exact) else null
                val positive = ca.positive + cb.positive
                val negative = if (exact != null) listOf(FNot(exact)) else emptyList()
                return ConditionAnalysis(exact, positive, negative)
            }
            // Short-circuit `a || b`: when { a -> true; else -> b }
            if ((b0.result as? IrConst)?.value == true) {
                val ca = analyzeCondition(b0.condition, state)
                val rhsState = if (ca.negative.isEmpty()) state else state.copy(
                    pathConditions = state.pathConditions + ca.negative
                )
                val cb = analyzeCondition(b1.result, rhsState)
                val exact = if (ca.exact != null && cb.exact != null) FOr(ca.exact, cb.exact) else null
                val positive = if (exact != null) listOf(exact) else emptyList()
                val negative = ca.negative + cb.negative
                return ConditionAnalysis(exact, positive, negative)
            }
            return ConditionAnalysis(null, emptyList(), emptyList())
        }
        if (expr !is IrCall) return ConditionAnalysis(null, emptyList(), emptyList())

        val callee = expr.symbol.owner
        val fq = callee.fqNameWhenAvailable?.asString() ?: ""
        val name = callee.name.asString()
        val args = expr.arguments.filterNotNull()

        if (fq == LEVEL_FORALL_FQ && args.size == 2) {
            val f = extractForAllFormula(args[0], args[1], state)
            return if (f != null) ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
            else ConditionAnalysis(null, emptyList(), emptyList())
        }
        if (args.size == 1 && name == "not") {
            val inner = analyzeCondition(args[0], state)
            return ConditionAnalysis(
                exact = inner.exact?.let(::FNot),
                positive = inner.negative,
                negative = inner.positive
            )
        }
        if (args.size == 2) {
            val cmpOp = when (fq) {
                "kotlin.internal.ir.less" -> CmpOp.LT
                "kotlin.internal.ir.lessOrEqual" -> CmpOp.LE
                "kotlin.internal.ir.greater" -> CmpOp.GT
                "kotlin.internal.ir.greaterOrEqual" -> CmpOp.GE
                "kotlin.internal.ir.EQEQ" -> CmpOp.EQ
                else -> null
            }
            if (cmpOp != null) {
                if (cmpOp == CmpOp.EQ) {
                    val a0Null = (args[0] as? IrConst)?.value == null && args[0] is IrConst
                    val a1Null = (args[1] as? IrConst)?.value == null && args[1] is IrConst
                    if (a0Null || a1Null) {
                        val f = if (a0Null && a1Null) {
                            FTrue
                        } else {
                            val nonNullArg = if (a0Null) args[1] else args[0]
                            val (_, sym) = explorer.evalExpr(nonNullArg, state)
                            when (sym) {
                                NULL_SENTINEL -> FTrue
                                is SymVar -> explorer.isNullVar(sym) eq 1L
                                else -> FFalse
                            }
                        }
                        return ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
                    }
                }

                val arg0Call = args[0] as? IrCall
                val arg1Const = args[1] as? IrConst
                if (arg0Call != null && arg0Call.symbol.owner.name.asString() == "compareTo" &&
                    arg1Const?.value == 0
                ) {
                    val cmpArgs = arg0Call.arguments.filterNotNull()
                    if (cmpArgs.size == 2) {
                        val (st1, l) = explorer.evalExpr(cmpArgs[0], state)
                        val (_, r) = explorer.evalExpr(cmpArgs[1], st1)
                        val f = FCmp(l, cmpOp, r)
                        return ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
                    }
                }
                val (st1, l) = explorer.evalExpr(args[0], state)
                val (_, r) = explorer.evalExpr(args[1], st1)
                val f = FCmp(l, cmpOp, r)
                return ConditionAnalysis(f, listOf(f), listOf(FNot(f)))
            }
        }
        return ConditionAnalysis(null, emptyList(), emptyList())
    }

    fun tryEvalStdlibIntegerBound(
        fq: String,
        name: String,
        args: List<IrExpression>,
        returnType: IrType,
        state: SymState
    ): Pair<SymState, SymExpr>? {
        if (!returnType.isIntegerType()) return null

        if (args.size == 2 &&
            (fq == "kotlin.ranges.coerceAtLeast" || fq == "kotlin.math.max") &&
            args[0].type.isIntegerType() && args[1].type.isIntegerType()
        ) {
            val (st1, l) = explorer.evalExpr(args[0], state)
            val (st2, r) = explorer.evalExpr(args[1], st1)
            val res = explorer.freshCalleeVar(name)
            val conds = mutableListOf<Formula>(res ge l, res ge r)
            if (!containsOpaqueExpr(l) && !containsOpaqueExpr(r)) {
                conds += FOr(res eq l, res eq r)
            }
            return st2.copy(pathConditions = st2.pathConditions + conds) to res
        }

        if (args.size == 2 &&
            (fq == "kotlin.ranges.coerceAtMost" || fq == "kotlin.math.min") &&
            args[0].type.isIntegerType() && args[1].type.isIntegerType()
        ) {
            val (st1, l) = explorer.evalExpr(args[0], state)
            val (st2, r) = explorer.evalExpr(args[1], st1)
            val res = explorer.freshCalleeVar(name)
            val conds = mutableListOf<Formula>(res le l, res le r)
            if (!containsOpaqueExpr(l) && !containsOpaqueExpr(r)) {
                conds += FOr(res eq l, res eq r)
            }
            return st2.copy(pathConditions = st2.pathConditions + conds) to res
        }

        if (args.size == 3 &&
            fq == "kotlin.ranges.coerceIn" &&
            args[0].type.isIntegerType() && args[1].type.isIntegerType() && args[2].type.isIntegerType()
        ) {
            val (st1, v) = explorer.evalExpr(args[0], state)
            val (st2, lo) = explorer.evalExpr(args[1], st1)
            val (st3, hi) = explorer.evalExpr(args[2], st2)
            val res = explorer.freshCalleeVar("coerceIn")
            val conds = mutableListOf<Formula>()
            val loLeHi = SmtSolver.prove(st3.pathConditions, lo le hi, explorer.paramNames) is ProofResult.Proved
            if (loLeHi) {
                conds += (res ge lo)
                conds += (res le hi)
            } else {
                conds += FImplies(lo le hi, FAnd(res ge lo, res le hi))
            }
            if (!containsOpaqueExpr(v) && !containsOpaqueExpr(lo) && !containsOpaqueExpr(hi)) {
                conds += FOr(res eq v, FOr(res eq lo, res eq hi))
            }
            return st3.copy(pathConditions = st3.pathConditions + conds) to res
        }

        if (args.size == 1 && fq == "kotlin.math.abs" && args[0].type.isIntegerType()) {
            val (st1, x) = explorer.evalExpr(args[0], state)
            val res = explorer.freshCalleeVar("abs")
            val conds = mutableListOf<Formula>(res ge 0L, res ge x, res ge -x)
            if (!containsOpaqueExpr(x)) {
                conds += FOr(res eq x, res eq -x)
            }
            return st1.copy(pathConditions = st1.pathConditions + conds) to res
        }

        return null
    }

    fun extractZeroArgPredicateFormula(call: IrCall, state: SymState): Formula? {
        val lambda = call.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression
            ?: return null
        return extractLambdaReturnFormula(lambda, state)
    }

    fun extractOneArgLambdaFormula(
        lambda: IrFunctionExpression,
        argValue: SymExpr,
        state: SymState
    ): Formula? {
        val param = lambda.function.parameters.firstOrNull {
            it.kind == IrParameterKind.Regular
        } ?: return extractLambdaReturnFormula(lambda, state)
        val childState = state.copy(env = state.env + (param to argValue))
        return extractLambdaReturnFormula(lambda, childState)
    }

    private fun extractLambdaReturnFormula(lambda: IrFunctionExpression, state: SymState): Formula? {
        val body = lambda.function.body
        val retExpr = when (body) {
            is IrExpressionBody -> body.expression
            is IrBlockBody -> (body.statements.singleOrNull() as? IrReturn)?.value
            else -> null
        } ?: return null
        val cond = analyzeCondition(retExpr, state)
        return cond.exact ?: if (cond.positive.isNotEmpty()) conjoin(cond.positive) else null
    }

    private fun extractForAllFormula(
        rangeExpr: IrExpression,
        lambdaExpr: IrExpression,
        state: SymState
    ): Formula? {
        val lambda = lambdaExpr as? IrFunctionExpression ?: return null
        explorer.markLambdaAnalyzed(lambda.function)
        val param = lambda.function.parameters.firstOrNull {
            it.kind == IrParameterKind.Regular
        } ?: return null
        val (lo, hi) = extractIntRangeBounds(rangeExpr, state) ?: return null
        val varName = explorer.freshQuantifierVar(param.name.asString())
        val childState = state.copy(env = state.env + (param to SymVar(varName)))
        val bodyFormula = extractLambdaReturnFormula(lambda, childState) ?: return null
        return FForAll(varName, lo, hi, bodyFormula)
    }

    private fun extractIntRangeBounds(rangeExpr: IrExpression, state: SymState): Pair<SymExpr, SymExpr>? {
        val call = rangeExpr as? IrCall ?: return null
        val fq = call.symbol.owner.fqNameWhenAvailable?.asString() ?: ""
        val args = call.arguments.filterNotNull()
        if (args.size != 2) return null
        val (st1, lo) = explorer.evalExpr(args[0], state)
        val (_, hi) = explorer.evalExpr(args[1], st1)
        return when (fq) {
            "kotlin.ranges.until" -> {
                val loVal = lo.evaluate(emptyMap())?.let(::SymConst) ?: lo
                val hiVal = hi.evaluate(emptyMap())?.let(::SymConst) ?: hi
                loVal to hiVal
            }
            "kotlin.Int.rangeTo", "kotlin.Long.rangeTo" -> {
                val loVal = lo.evaluate(emptyMap())?.let(::SymConst) ?: lo
                val hiVal = hi.evaluate(emptyMap())?.let { SymConst(it + 1L) } ?: (hi + 1L)
                loVal to hiVal
            }
            else -> null
        }
    }
}
