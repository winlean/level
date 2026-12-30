package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isByte
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isShort
import org.jetbrains.kotlin.ir.types.makeNotNull

internal const val KOTLIN_REQUIRE_FQ = "kotlin.require"
internal const val KOTLIN_CHECK_FQ = "kotlin.check"
internal const val LEVEL_INVARIANT_FQ = "com.zxhhyj.level.contracts.invariant"
internal const val LEVEL_ENSURES_FQ = "com.zxhhyj.level.contracts.ensures"
internal const val LEVEL_FORALL_FQ = "com.zxhhyj.level.contracts.forAll"

internal val NULL_SENTINEL = SymVar("__level_null_const", isOpaque = true)

internal data class SymState(
    val env: Map<IrValueDeclaration, SymExpr>,
    val pathConditions: List<Formula>,
    val terminated: Boolean
)

internal data class ConditionAnalysis(
    val exact: Formula?,
    val positive: List<Formula>,
    val negative: List<Formula>
)

internal data class BranchOutcome(
    val guard: Formula?,
    val deltaConds: List<Formula>,
    val state: SymState,
    val result: SymExpr
)

internal class MutableStateHolder(var state: SymState)

internal fun isBuiltinNumericOp(
    fqName: String,
    name: String,
    leftType: IrType,
    rightType: IrType
): Boolean {
    if (name !in setOf("plus", "minus", "times", "div", "rem")) return false
    if (fqName.startsWith("kotlin.Int.") ||
        fqName.startsWith("kotlin.Long.") ||
        fqName.startsWith("kotlin.Short.") ||
        fqName.startsWith("kotlin.Byte.")
    ) {
        return true
    }
    return leftType.isIntegerType() && rightType.isIntegerType()
}

internal fun IrType.isIntegerType(): Boolean =
    isInt() || isLong() || isShort() || isByte()

internal fun IrType.isIntegerOrNullableInteger(): Boolean {
    val nn = makeNotNull()
    return nn.isInt() || nn.isLong() || nn.isShort() || nn.isByte()
}

internal fun isLosslessIntegerConversion(name: String, fromType: IrType, toType: IrType): Boolean {
    if (!fromType.isIntegerType() || !toType.isIntegerType()) return false
    return when (name) {
        "toLong" -> true
        "toInt" -> fromType.isByte() || fromType.isShort() || fromType.isInt()
        "toShort" -> fromType.isByte() || fromType.isShort()
        "toByte" -> fromType.isByte()
        else -> false
    }
}

internal fun containsOpaqueExpr(e: SymExpr): Boolean = when (e) {
    is SymConst -> false
    is SymVar -> e.isOpaque
    is SymNeg -> containsOpaqueExpr(e.inner)
    is SymAdd -> containsOpaqueExpr(e.left) || containsOpaqueExpr(e.right)
    is SymSub -> containsOpaqueExpr(e.left) || containsOpaqueExpr(e.right)
    is SymMul -> containsOpaqueExpr(e.left) || containsOpaqueExpr(e.right)
    is SymDiv -> true
    is SymMod -> true
}

internal fun collectFormulaVarNames(f: Formula, out: MutableSet<String>) {
    when (f) {
        is FTrue, is FFalse -> Unit
        is FNot -> collectFormulaVarNames(f.inner, out)
        is FAnd -> { collectFormulaVarNames(f.left, out); collectFormulaVarNames(f.right, out) }
        is FOr -> { collectFormulaVarNames(f.left, out); collectFormulaVarNames(f.right, out) }
        is FImplies -> { collectFormulaVarNames(f.premise, out); collectFormulaVarNames(f.conclusion, out) }
        is FCmp -> { collectExprVarNames(f.left, out); collectExprVarNames(f.right, out) }
        is FForAll -> {
            collectExprVarNames(f.lower, out)
            collectExprVarNames(f.upperExclusive, out)
            val inner = linkedSetOf<String>()
            collectFormulaVarNames(f.body, inner)
            inner.remove(f.variable)
            out.addAll(inner)
        }
    }
}

internal fun collectExprVarNames(e: SymExpr, out: MutableSet<String>) {
    when (e) {
        is SymConst -> Unit
        is SymVar -> out.add(e.name)
        is SymNeg -> collectExprVarNames(e.inner, out)
        is SymAdd -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
        is SymSub -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
        is SymMul -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
        is SymDiv -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
        is SymMod -> { collectExprVarNames(e.left, out); collectExprVarNames(e.right, out) }
    }
}
