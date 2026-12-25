package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

class CicExtractionException(message: String) : IllegalStateException(message)

/**
 * Translates pure, total Kotlin functions from K2 IR into verified [CicDefDecl] terms
 * without requiring any source-level annotations. Structural recursion on `n` (`n == 0` / `n - 1`)
 * is compiled directly into `Nat.rec`, guaranteeing termination inside [CicKernel].
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
object CicIrExtractor {

    fun extractFunction(
        fn: IrFunction,
        callable: CallableRef,
        env: CicEnv,
        knownFunctions: Map<IrFunction, CallableRef> = emptyMap()
    ): CicDefDecl {
        val params = fn.parameters.filter {
            it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context
        }
        val paramBinders = params.map { p ->
            val pType = mapIrType(p.type, "parameter '${p.name.asString()}' of ${fn.name.asString()}")
            val fvar = CicOps.freshName(p.name.asString())
            Triple(p, pType, fvar)
        }
        val returnType = mapIrType(fn.returnType, "return type of ${fn.name.asString()}")

        val varMap = LinkedHashMap<IrValueDeclaration, CicTerm>()
        for ((decl, _, fvar) in paramBinders) {
            varMap[decl] = CicFVar(fvar)
        }

        val rawBody = when (val body = fn.body) {
            is IrExpressionBody -> translateExprOrRecursion(fn, body.expression, paramBinders, returnType, varMap, knownFunctions)
            is IrBlockBody -> {
                if (body.statements.isEmpty()) {
                    throw CicExtractionException("Function '${fn.name.asString()}' has empty body")
                }
                translateStatements(fn, body.statements, paramBinders, returnType, varMap, knownFunctions)
            }
            else -> throw CicExtractionException("Function '${fn.name.asString()}' has no IR body")
        }

        var defType: CicTerm = returnType
        var defBody: CicTerm = rawBody
        for ((decl, pType, fvar) in paramBinders.asReversed()) {
            val pName = decl.name.asString()
            defType = CicPi(pName, pType, CicOps.closeFVar(defType, fvar))
            defBody = CicLam(pName, pType, CicOps.closeFVar(defBody, fvar))
        }

        val defName = CicNames.kotlinDefName(callable)
        val decl = CicDefDecl(defName, defType, defBody)
        CicKernel.checkType(env, CicCtx.EMPTY, decl.type, expectSort = true)
        CicKernel.checkType(env, CicCtx.EMPTY, decl.body, decl.type)
        return decl
    }

    private fun mapIrType(type: IrType, where: String): CicTerm = when {
        type.isInt() || type.isLong() -> CicConst(CicNames.NAT)
        type.isBoolean() -> CicConst(CicNames.BOOL)
        else -> throw CicExtractionException("Unsupported type in $where (expected Int, Long, or Boolean)")
    }

    private fun translateStatements(
        fn: IrFunction,
        stmts: List<IrStatement>,
        paramBinders: List<Triple<IrValueDeclaration, CicTerm, String>>,
        returnType: CicTerm,
        varMap: Map<IrValueDeclaration, CicTerm>,
        knownFunctions: Map<IrFunction, CallableRef>
    ): CicTerm {
        val localMap = LinkedHashMap(varMap)
        for (i in 0 until stmts.size - 1) {
            val st = stmts[i]
            when {
                st is IrCall && st.symbol.owner.fqNameWhenAvailable?.asString() == "kotlin.require" -> Unit
                st is IrVariable && !st.isVar && st.initializer != null -> {
                    val v = translateExpr(fn, st.initializer!!, localMap, knownFunctions)
                    localMap[st] = v
                }
                else -> throw CicExtractionException(
                    "Unsupported statement '${st::class.simpleName}' in pure function '${fn.name.asString()}'"
                )
            }
        }
        val ret = stmts.last() as? IrReturn
            ?: throw CicExtractionException("Function '${fn.name.asString()}' must end with return")
        return translateExprOrRecursion(fn, ret.value, paramBinders, returnType, localMap, knownFunctions)
    }

    private fun translateExprOrRecursion(
        fn: IrFunction,
        expr: IrExpression,
        paramBinders: List<Triple<IrValueDeclaration, CicTerm, String>>,
        returnType: CicTerm,
        varMap: Map<IrValueDeclaration, CicTerm>,
        knownFunctions: Map<IrFunction, CallableRef>
    ): CicTerm {
        val whenExpr = expr as? IrWhen
        if (whenExpr != null && whenExpr.branches.size == 2 && containsSelfCall(fn, whenExpr)) {
            return translateStructuralRecursion(fn, whenExpr, paramBinders, returnType, varMap, knownFunctions)
        }
        if (containsSelfCall(fn, expr)) {
            throw CicExtractionException(
                "Recursive call in '${fn.name.asString()}' must match structural Nat recursion: if (n == 0) base else ... fn(n - 1)"
            )
        }
        return translateExpr(fn, expr, varMap, knownFunctions)
    }

    private fun translateStructuralRecursion(
        fn: IrFunction,
        whenExpr: IrWhen,
        paramBinders: List<Triple<IrValueDeclaration, CicTerm, String>>,
        returnType: CicTerm,
        varMap: Map<IrValueDeclaration, CicTerm>,
        knownFunctions: Map<IrFunction, CallableRef>
    ): CicTerm {
        val b0 = whenExpr.branches[0]
        val b1 = whenExpr.branches[1]
        val recParamDecl = matchZeroCheckParam(b0.condition, paramBinders)
            ?: throw CicExtractionException(
                "Structural recursion in '${fn.name.asString()}' requires `if (param == 0)` or `if (param <= 0)` base condition"
            )
        val recParamIndex = paramBinders.indexOfFirst { it.first == recParamDecl }
        val recParamTerm = varMap.getValue(recParamDecl)

        if (containsSelfCall(fn, b0.result)) {
            throw CicExtractionException("Base branch of '${fn.name.asString()}' must not be recursive")
        }
        val baseTerm = translateExpr(fn, b0.result, varMap, knownFunctions)

        val kFVar = CicOps.freshName("${recParamDecl.name.asString()}_k")
        val ihFVar = CicOps.freshName("ih")
        val stepMap = LinkedHashMap(varMap)
        stepMap[recParamDecl] = CicFVar(kFVar)

        val stepBody = translateStepWithSelfCall(
            fn = fn,
            expr = b1.result,
            recParamDecl = recParamDecl,
            recParamIndex = recParamIndex,
            kFVar = kFVar,
            ihFVar = ihFVar,
            varMap = stepMap,
            knownFunctions = knownFunctions
        )

        val motive = CicLam("_", CicConst(CicNames.NAT), returnType)
        val stepLambda = CicLam(
            recParamDecl.name.asString(),
            CicConst(CicNames.NAT),
            CicOps.closeFVar(
                CicLam("ih", returnType, CicOps.closeFVar(stepBody, ihFVar)),
                kFVar
            )
        )
        return CicOps.mkApp(CicConst(CicNames.NAT_REC), motive, baseTerm, stepLambda, recParamTerm)
    }

    private fun translateStepWithSelfCall(
        fn: IrFunction,
        expr: IrExpression,
        recParamDecl: IrValueDeclaration,
        recParamIndex: Int,
        kFVar: String,
        ihFVar: String,
        varMap: Map<IrValueDeclaration, CicTerm>,
        knownFunctions: Map<IrFunction, CallableRef>
    ): CicTerm {
        if (expr is IrTypeOperatorCall) {
            return translateStepWithSelfCall(fn, expr.argument, recParamDecl, recParamIndex, kFVar, ihFVar, varMap, knownFunctions)
        }
        if (expr is IrCall && expr.symbol.owner == fn) {
            val args = regularCallArgs(expr)
            val params = regularParams(fn)
            if (args.size != params.size) {
                throw CicExtractionException("Unexpected argument count in recursive call to '${fn.name.asString()}'")
            }
            if (!isParamMinusOne(args[recParamIndex], recParamDecl)) {
                throw CicExtractionException(
                    "Recursive call in '${fn.name.asString()}' must pass '${recParamDecl.name.asString()} - 1'"
                )
            }
            // Also require other arguments to match unchanged params for simple primitive recursion
            for (i in args.indices) {
                if (i == recParamIndex) continue
                val g = args[i] as? IrGetValue
                if (g == null || g.symbol.owner != params[i]) {
                    throw CicExtractionException("Non-decreasing parameters must be passed unchanged in recursive call")
                }
            }
            return CicFVar(ihFVar)
        }
        if (expr is IrCall) {
            val callee = expr.symbol.owner
            val fq = callee.fqNameWhenAvailable?.asString() ?: ""
            val name = callee.name.asString()
            val allArgs = expr.arguments.filterNotNull()
            if (allArgs.size == 2 && name in setOf("plus", "times", "minus") && (allArgs[0].type.isInt() || allArgs[0].type.isLong())) {
                val l = translateStepWithSelfCall(fn, allArgs[0], recParamDecl, recParamIndex, kFVar, ihFVar, varMap, knownFunctions)
                val r = translateStepWithSelfCall(fn, allArgs[1], recParamDecl, recParamIndex, kFVar, ihFVar, varMap, knownFunctions)
                val op = when (name) {
                    "plus" -> CicNames.NAT_ADD
                    "times" -> CicNames.NAT_MUL
                    else -> CicNames.NAT_SUB
                }
                return CicOps.mkApp(CicConst(op), l, r)
            }
            val knownRef = knownFunctions[callee]
            if (knownRef != null) {
                val tArgs = regularCallArgs(expr).map {
                    translateStepWithSelfCall(fn, it, recParamDecl, recParamIndex, kFVar, ihFVar, varMap, knownFunctions)
                }
                return CicOps.mkAppList(CicConst(CicNames.kotlinDefName(knownRef)), tArgs)
            }
            throw CicExtractionException("Unsupported call '$fq' in recursive branch of '${fn.name.asString()}'")
        }
        return translateExpr(fn, expr, varMap, knownFunctions)
    }

    private fun translateExpr(
        fn: IrFunction,
        expr: IrExpression,
        varMap: Map<IrValueDeclaration, CicTerm>,
        knownFunctions: Map<IrFunction, CallableRef>
    ): CicTerm = when (expr) {
        is IrConst -> when (val v = expr.value) {
            is Int -> natLiteral(v.toLong(), fn)
            is Long -> natLiteral(v, fn)
            is Boolean -> CicConst(if (v) CicNames.BOOL_TRUE else CicNames.BOOL_FALSE)
            else -> throw CicExtractionException("Unsupported constant '$v' in '${fn.name.asString()}'")
        }
        is IrGetValue -> varMap[expr.symbol.owner]
            ?: throw CicExtractionException("Unbound value '${expr.symbol.owner.name.asString()}' in '${fn.name.asString()}'")
        is IrTypeOperatorCall -> translateExpr(fn, expr.argument, varMap, knownFunctions)
        is IrBlock -> {
            val stmts = expr.statements
            if (stmts.isEmpty()) throw CicExtractionException("Empty block in '${fn.name.asString()}'")
            val localMap = LinkedHashMap(varMap)
            for (i in 0 until stmts.size - 1) {
                val st = stmts[i]
                if (st is IrVariable && !st.isVar && st.initializer != null) {
                    localMap[st] = translateExpr(fn, st.initializer!!, localMap, knownFunctions)
                } else {
                    throw CicExtractionException("Unsupported statement in block of '${fn.name.asString()}'")
                }
            }
            val last = stmts.last() as? IrExpression
                ?: throw CicExtractionException("Block in '${fn.name.asString()}' must end with an expression")
            translateExpr(fn, last, localMap, knownFunctions)
        }
        is IrWhen -> {
            if (expr.branches.size != 2) {
                throw CicExtractionException("Only two-branch if/else is supported in '${fn.name.asString()}'")
            }
            val cond = expr.branches[0].condition
            val tRes = translateExpr(fn, expr.branches[0].result, varMap, knownFunctions)
            val fRes = translateExpr(fn, expr.branches[1].result, varMap, knownFunctions)
            val zeroParam = matchZeroCheckExpr(cond, varMap)
            if (zeroParam != null) {
                val resType = mapIrType(expr.type, "if expression in ${fn.name.asString()}")
                CicOps.mkApp(
                    CicConst(CicNames.NAT_REC),
                    CicLam("_", CicConst(CicNames.NAT), resType),
                    tRes,
                    CicLam("_", CicConst(CicNames.NAT), CicLam("_", resType, fRes)),
                    zeroParam
                )
            } else {
                val condTerm = translateExpr(fn, cond, varMap, knownFunctions)
                val resType = mapIrType(expr.type, "if expression in ${fn.name.asString()}")
                CicOps.mkApp(
                    CicConst(CicNames.BOOL_REC),
                    CicLam("_", CicConst(CicNames.BOOL), resType),
                    tRes,
                    fRes,
                    condTerm
                )
            }
        }
        is IrCall -> {
            val callee = expr.symbol.owner
            val name = callee.name.asString()
            val allArgs = expr.arguments.filterNotNull()
            if (allArgs.size == 2 && name in setOf("plus", "times", "minus") && (allArgs[0].type.isInt() || allArgs[0].type.isLong())) {
                val l = translateExpr(fn, allArgs[0], varMap, knownFunctions)
                val r = translateExpr(fn, allArgs[1], varMap, knownFunctions)
                val op = when (name) {
                    "plus" -> CicNames.NAT_ADD
                    "times" -> CicNames.NAT_MUL
                    else -> CicNames.NAT_SUB
                }
                return CicOps.mkApp(CicConst(op), l, r)
            }
            val knownRef = knownFunctions[callee]
            if (knownRef != null) {
                val tArgs = regularCallArgs(expr).map { translateExpr(fn, it, varMap, knownFunctions) }
                return CicOps.mkAppList(CicConst(CicNames.kotlinDefName(knownRef)), tArgs)
            }
            throw CicExtractionException("Unsupported call '${callee.fqNameWhenAvailable}' in pure function '${fn.name.asString()}'")
        }
        else -> throw CicExtractionException(
            "Unsupported IR expression '${expr::class.simpleName}' in pure function '${fn.name.asString()}'"
        )
    }

    private fun natLiteral(value: Long, fn: IrFunction): CicTerm {
        if (value < 0) {
            throw CicExtractionException("Negative integer '$value' is not a Nat in '${fn.name.asString()}'")
        }
        var cur: CicTerm = CicConst(CicNames.NAT_ZERO)
        repeat(value.toInt()) {
            cur = CicApp(CicConst(CicNames.NAT_SUCC), cur)
        }
        return cur
    }

    private fun matchZeroCheckParam(
        cond: IrExpression,
        paramBinders: List<Triple<IrValueDeclaration, CicTerm, String>>
    ): IrValueDeclaration? {
        val call = cond as? IrCall ?: return null
        val fq = call.symbol.owner.fqNameWhenAvailable?.asString() ?: ""
        val args = call.arguments.filterNotNull()
        if (args.size != 2) return null
        val paramSet = paramBinders.map { it.first }.toSet()
        fun getParam(e: IrExpression): IrValueDeclaration? =
            (e as? IrGetValue)?.symbol?.owner?.takeIf { it in paramSet }
        fun isZero(e: IrExpression): Boolean = (e as? IrConst)?.value == 0 || (e as? IrConst)?.value == 0L

        return when (fq) {
            "kotlin.internal.ir.EQEQ", "kotlin.internal.ir.lessOrEqual" -> when {
                getParam(args[0]) != null && isZero(args[1]) -> getParam(args[0])
                isZero(args[0]) && getParam(args[1]) != null && fq == "kotlin.internal.ir.EQEQ" -> getParam(args[1])
                else -> null
            }
            else -> null
        }
    }

    private fun matchZeroCheckExpr(cond: IrExpression, varMap: Map<IrValueDeclaration, CicTerm>): CicTerm? {
        val call = cond as? IrCall ?: return null
        val fq = call.symbol.owner.fqNameWhenAvailable?.asString() ?: ""
        val args = call.arguments.filterNotNull()
        if (args.size != 2) return null
        fun isZero(e: IrExpression): Boolean = (e as? IrConst)?.value == 0 || (e as? IrConst)?.value == 0L
        return when (fq) {
            "kotlin.internal.ir.EQEQ", "kotlin.internal.ir.lessOrEqual" -> when {
                args[0] is IrGetValue && isZero(args[1]) -> varMap[(args[0] as IrGetValue).symbol.owner]
                isZero(args[0]) && args[1] is IrGetValue && fq == "kotlin.internal.ir.EQEQ" ->
                    varMap[(args[1] as IrGetValue).symbol.owner]
                else -> null
            }
            else -> null
        }
    }

    private fun regularParams(fn: IrFunction) =
        fn.parameters.filter { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }

    private fun regularCallArgs(call: IrCall): List<IrExpression> {
        val params = call.symbol.owner.parameters
        if (params.size == call.arguments.size) {
            return params.zip(call.arguments)
                .filter { (p, _) -> p.kind == IrParameterKind.Regular || p.kind == IrParameterKind.Context }
                .mapNotNull { it.second }
        }
        return call.arguments.filterNotNull()
    }

    private fun isParamMinusOne(expr: IrExpression, paramDecl: IrValueDeclaration): Boolean {
        val call = expr as? IrCall ?: return false
        if (call.symbol.owner.name.asString() != "minus") return false
        val args = call.arguments.filterNotNull()
        if (args.size != 2) return false
        val target = (args[0] as? IrGetValue)?.symbol?.owner
        val c = (args[1] as? IrConst)?.value
        return target == paramDecl && (c == 1 || c == 1L)
    }

    private fun containsSelfCall(self: IrFunction, root: IrExpression): Boolean {
        var found = false
        root.accept(
            object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
                override fun visitElement(element: org.jetbrains.kotlin.ir.IrElement) {
                    if (!found) element.acceptChildren(this, null)
                }

                override fun visitCall(expression: IrCall) {
                    if (expression.symbol.owner == self) {
                        found = true
                        return
                    }
                    super.visitCall(expression)
                }
            },
            null
        )
        return found
    }
}
