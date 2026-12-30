package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

/** Verifies strict positivity of inductive type declarations before admitting them into [CicEnv]. */
internal object CicInductiveChecker {

    fun verify(env: CicEnv, decl: CicInductiveDecl) {
        CicKernel.checkType(env, CicCtx.EMPTY, decl.type, expectSort = true)
        val envWithSelf = env.withOpaqueSelf(decl)
        for (ctor in decl.ctors) {
            checkConstructorPositivity(envWithSelf, CicCtx.EMPTY, decl, ctor.type, remainingParams = decl.paramCount)
        }
    }

    private fun checkConstructorPositivity(
        env: CicEnv,
        ctx: CicCtx,
        ind: CicInductiveDecl,
        ctorType: CicTerm,
        remainingParams: Int
    ) {
        if (ctorType !is CicPi) {
            val (retHead, retArgs) = CicOps.unfoldApps(ctorType)
            if (retHead !is CicConst || retHead.name != ind.name) {
                throw CicTypeException("Constructor return type must be ${ind.name}, got ${CicOps.pretty(ctorType)}")
            }
            for (arg in retArgs) {
                if (mentionsConst(arg, ind.name)) {
                    throw CicTypeException("Inductive '${ind.name}' cannot appear in constructor index argument")
                }
            }
            return
        }
        if (remainingParams > 0) {
            if (mentionsConst(ctorType.domain, ind.name)) {
                throw CicTypeException("Inductive '${ind.name}' cannot appear in its own parameter types")
            }
        } else {
            checkStrictlyPositiveArg(ind.name, ctorType.domain)
        }
        val fv = CicOps.freshName(ctorType.paramName)
        CicKernel.checkType(env, ctx, ctorType.domain, expectSort = true)
        checkConstructorPositivity(
            env,
            ctx.extend(fv, ctorType.domain),
            ind,
            CicOps.openBVar(ctorType.body, CicFVar(fv)),
            (remainingParams - 1).coerceAtLeast(0)
        )
    }

    private fun checkStrictlyPositiveArg(indName: String, argType: CicTerm) {
        var cur = argType
        while (cur is CicPi) {
            if (mentionsConst(cur.domain, indName)) {
                throw CicTypeException("Non-strictly-positive occurrence of '$indName' in ${CicOps.pretty(argType)}")
            }
            cur = cur.body
        }
        val (head, args) = CicOps.unfoldApps(cur)
        if (head is CicConst && head.name == indName) {
            if (args.any { mentionsConst(it, indName) }) {
                throw CicTypeException("Inductive '$indName' cannot appear inside indices of recursive argument")
            }
        } else if (mentionsConst(cur, indName)) {
            throw CicTypeException("Non-positive occurrence of '$indName' in ${CicOps.pretty(argType)}")
        }
    }

    private fun mentionsConst(term: CicTerm, constName: String): Boolean = when (term) {
        is CicSort, is CicBVar, is CicFVar -> false
        is CicConst -> term.name == constName
        is CicPi -> mentionsConst(term.domain, constName) || mentionsConst(term.body, constName)
        is CicLam -> mentionsConst(term.domain, constName) || mentionsConst(term.body, constName)
        is CicApp -> mentionsConst(term.fn, constName) || mentionsConst(term.arg, constName)
        is CicLet -> mentionsConst(term.type, constName) ||
            mentionsConst(term.value, constName) ||
            mentionsConst(term.body, constName)
    }

    private fun CicEnv.withOpaqueSelf(ind: CicInductiveDecl): CicEnv =
        withDef(CicDefDecl(ind.name, ind.type, CicSort(0), isOpaque = true), verify = false)
}
