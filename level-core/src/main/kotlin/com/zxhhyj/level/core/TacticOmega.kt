package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

/**
 * Proof-producing `omega` for additive `Nat` equalities:
 * normalizes both sides modulo associativity, commutativity, and zero identity
 * by emitting verified CIC equality proof terms checked by [CicKernel].
 */
internal object TacticOmega {

    fun prove(env: CicEnv, ctx: CicCtx, target: CicTerm): CicTerm {
        val w = CicKernel.whnf(env, ctx, target)
        val (head, args) = CicOps.unfoldApps(w)
        if (head !is CicConst || head.name != CicNames.EQ || args.size != 3) {
            throw TacticFailureException("omega currently supports Nat equality goals, got ${CicOps.pretty(w)}")
        }
        val (eqType, lhs, rhs) = Triple(args[0], args[1], args[2])
        if (!CicKernel.isDefEq(env, ctx, eqType, CicConst(CicNames.NAT))) {
            throw TacticFailureException("omega requires Eq Nat, got ${CicOps.pretty(eqType)}")
        }
        if (CicKernel.isDefEq(env, ctx, lhs, rhs)) {
            return CicOps.mkApp(CicConst(CicNames.EQ_REFL), eqType, lhs)
        }

        val (lhsNorm, lhsProof) = normalizeNatAddWithProof(env, ctx, lhs)
        val (rhsNorm, rhsProof) = normalizeNatAddWithProof(env, ctx, rhs)
        if (!CicKernel.isDefEq(env, ctx, lhsNorm, rhsNorm)) {
            throw TacticFailureException(
                "omega could not prove equality:\n  lhs norm: ${CicOps.pretty(lhsNorm)}\n  rhs norm: ${CicOps.pretty(rhsNorm)}"
            )
        }
        val nat = CicConst(CicNames.NAT)
        val rhsSym = CicOps.mkApp(CicConst("Eq.symm"), nat, rhs, rhsNorm, rhsProof)
        val combined = CicOps.mkApp(CicConst("Eq.trans"), nat, lhs, lhsNorm, rhs, lhsProof, rhsSym)
        CicKernel.checkType(env, ctx, combined, target)
        return combined
    }

    private fun normalizeNatAddWithProof(
        env: CicEnv,
        ctx: CicCtx,
        expr: CicTerm
    ): Pair<CicTerm, CicTerm> {
        val nat = CicConst(CicNames.NAT)
        val (terms, initialProof) = flattenNatAdd(env, ctx, expr)
        if (terms.isEmpty()) {
            val z = CicConst(CicNames.NAT_ZERO)
            return z to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, z)
        }
        val sorted = terms.toMutableList()
        var curTerm = rebuildRightAssoc(sorted)
        var curProof = initialProof

        val n = sorted.size
        for (pass in 0 until n) {
            for (i in 0 until n - 1 - pass) {
                val aKey = CicOps.pretty(sorted[i])
                val bKey = CicOps.pretty(sorted[i + 1])
                if (aKey > bKey) {
                    val swapProof = proveSwapAt(sorted, i)
                    val tmp = sorted[i]
                    sorted[i] = sorted[i + 1]
                    sorted[i + 1] = tmp
                    val nextTerm = rebuildRightAssoc(sorted)
                    curProof = CicOps.mkApp(CicConst("Eq.trans"), nat, expr, curTerm, nextTerm, curProof, swapProof)
                    curTerm = nextTerm
                }
            }
        }
        return curTerm to curProof
    }

    private fun flattenNatAdd(env: CicEnv, ctx: CicCtx, expr: CicTerm): Pair<List<CicTerm>, CicTerm> {
        val nat = CicConst(CicNames.NAT)
        val (head, args) = CicOps.unfoldApps(expr)
        if (head is CicConst && head.name == CicNames.NAT_SUCC && args.size == 1) {
            val one = CicApp(CicConst(CicNames.NAT_SUCC), CicConst(CicNames.NAT_ZERO))
            val (innerTerms, innerProof) = flattenNatAdd(env, ctx, args[0])
            if (innerTerms.isEmpty()) {
                return listOf(one) to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, expr)
            }
            val innerBuilt = rebuildRightAssoc(innerTerms)
            val congSucc = CicOps.mkApp(
                CicConst("Eq.cong"),
                nat,
                nat,
                CicConst(CicNames.NAT_SUCC),
                args[0],
                innerBuilt,
                innerProof
            )
            return (listOf(one) + innerTerms) to congSucc
        }
        if (head !is CicConst || head.name != CicNames.NAT_ADD || args.size != 2) {
            if (head is CicConst && head.name == CicNames.NAT_ZERO && args.isEmpty()) {
                return emptyList<CicTerm>() to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, expr)
            }
            val reduced = CicKernel.whnf(env, ctx, expr)
            if (reduced != expr) {
                val (rHead, _) = CicOps.unfoldApps(reduced)
                if (rHead is CicConst && (rHead.name == CicNames.NAT_SUCC || rHead.name == CicNames.NAT_ZERO)) {
                    return flattenNatAdd(env, ctx, reduced)
                }
            }
            return listOf(expr) to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, expr)
        }
        val (lTerms, lProof) = flattenNatAdd(env, ctx, args[0])
        val (rTerms, rProof) = flattenNatAdd(env, ctx, args[1])
        val lBuilt = rebuildRightAssoc(lTerms)
        val rBuilt = rebuildRightAssoc(rTerms)
        val congBoth = congAdd(args[0], lBuilt, args[1], rBuilt, lProof, rProof)

        if (lTerms.isEmpty()) {
            val zProof = CicApp(CicConst(CicNames.NAT_ZERO_ADD), rBuilt)
            val total = CicOps.mkApp(
                CicConst("Eq.trans"),
                nat,
                expr,
                CicOps.mkApp(CicConst(CicNames.NAT_ADD), lBuilt, rBuilt),
                rBuilt,
                congBoth,
                zProof
            )
            return rTerms to total
        }
        if (rTerms.isEmpty()) {
            val zProof = CicApp(CicConst(CicNames.NAT_ADD_ZERO), lBuilt)
            val total = CicOps.mkApp(
                CicConst("Eq.trans"),
                nat,
                expr,
                CicOps.mkApp(CicConst(CicNames.NAT_ADD), lBuilt, rBuilt),
                lBuilt,
                congBoth,
                zProof
            )
            return lTerms to total
        }

        val (assocTerm, assocProof) = reassociateSum(lTerms, rBuilt)
        val combined = CicOps.mkApp(
            CicConst("Eq.trans"),
            nat,
            expr,
            CicOps.mkApp(CicConst(CicNames.NAT_ADD), lBuilt, rBuilt),
            assocTerm,
            congBoth,
            assocProof
        )
        return (lTerms + rTerms) to combined
    }

    private fun reassociateSum(leftTerms: List<CicTerm>, tail: CicTerm): Pair<CicTerm, CicTerm> {
        val nat = CicConst(CicNames.NAT)
        if (leftTerms.size == 1) {
            val res = CicOps.mkApp(CicConst(CicNames.NAT_ADD), leftTerms[0], tail)
            return res to CicOps.mkApp(CicConst(CicNames.EQ_REFL), nat, res)
        }
        val a = leftTerms[0]
        val rest = leftTerms.drop(1)
        val restTerm = rebuildRightAssoc(rest)
        val lhs = CicOps.mkApp(CicConst(CicNames.NAT_ADD), CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, restTerm), tail)
        val mid = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, CicOps.mkApp(CicConst(CicNames.NAT_ADD), restTerm, tail))
        val assocStep = CicOps.mkApp(CicConst(CicNames.NAT_ADD_ASSOC), a, restTerm, tail)
        val (innerTarget, innerProof) = reassociateSum(rest, tail)
        val finalTarget = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, innerTarget)
        val congRight = congAddRight(a, CicOps.mkApp(CicConst(CicNames.NAT_ADD), restTerm, tail), innerTarget, innerProof)
        val total = CicOps.mkApp(CicConst("Eq.trans"), nat, lhs, mid, finalTarget, assocStep, congRight)
        return finalTarget to total
    }

    private fun proveSwapAt(terms: List<CicTerm>, index: Int): CicTerm {
        val nat = CicConst(CicNames.NAT)
        if (index > 0) {
            val subProof = proveSwapAt(terms.drop(1), index - 1)
            val tailOld = rebuildRightAssoc(terms.drop(1))
            val swappedSub = terms.drop(1).toMutableList().apply {
                val t = this[index - 1]; this[index - 1] = this[index]; this[index] = t
            }
            val tailNew = rebuildRightAssoc(swappedSub)
            return congAddRight(terms[0], tailOld, tailNew, subProof)
        }
        val a = terms[0]
        val b = terms[1]
        if (terms.size == 2) {
            return CicOps.mkApp(CicConst(CicNames.NAT_ADD_COMM), a, b)
        }
        val rest = rebuildRightAssoc(terms.drop(2))
        val t0 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, rest))
        val t1 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, b), rest)
        val t2 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, a), rest)
        val t3 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, rest))

        val p01 = CicOps.mkApp(
            CicConst("Eq.symm"),
            nat,
            t1,
            t0,
            CicOps.mkApp(CicConst(CicNames.NAT_ADD_ASSOC), a, b, rest)
        )
        val p12 = congAddLeft(
            CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, b),
            CicOps.mkApp(CicConst(CicNames.NAT_ADD), b, a),
            rest,
            CicOps.mkApp(CicConst(CicNames.NAT_ADD_COMM), a, b)
        )
        val p23 = CicOps.mkApp(CicConst(CicNames.NAT_ADD_ASSOC), b, a, rest)
        val p02 = CicOps.mkApp(CicConst("Eq.trans"), nat, t0, t1, t2, p01, p12)
        return CicOps.mkApp(CicConst("Eq.trans"), nat, t0, t2, t3, p02, p23)
    }

    private fun rebuildRightAssoc(terms: List<CicTerm>): CicTerm {
        if (terms.isEmpty()) return CicConst(CicNames.NAT_ZERO)
        return terms.reduceRight { acc, t -> CicOps.mkApp(CicConst(CicNames.NAT_ADD), acc, t) }
    }

    private fun congAdd(
        l1: CicTerm,
        l2: CicTerm,
        r1: CicTerm,
        r2: CicTerm,
        lp: CicTerm,
        rp: CicTerm
    ): CicTerm {
        val nat = CicConst(CicNames.NAT)
        val t0 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), l1, r1)
        val t1 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), l2, r1)
        val t2 = CicOps.mkApp(CicConst(CicNames.NAT_ADD), l2, r2)
        val p01 = congAddLeft(l1, l2, r1, lp)
        val p12 = congAddRight(l2, r1, r2, rp)
        return CicOps.mkApp(CicConst("Eq.trans"), nat, t0, t1, t2, p01, p12)
    }

    private fun congAddLeft(l1: CicTerm, l2: CicTerm, r: CicTerm, lp: CicTerm): CicTerm {
        val nat = CicConst(CicNames.NAT)
        val fn = CicOps.lam("x", nat) { x -> CicOps.mkApp(CicConst(CicNames.NAT_ADD), x, r) }
        return CicOps.mkApp(CicConst("Eq.cong"), nat, nat, fn, l1, l2, lp)
    }

    private fun congAddRight(l: CicTerm, r1: CicTerm, r2: CicTerm, rp: CicTerm): CicTerm {
        val nat = CicConst(CicNames.NAT)
        val fn = CicOps.lam("x", nat) { x -> CicOps.mkApp(CicConst(CicNames.NAT_ADD), l, x) }
        return CicOps.mkApp(CicConst("Eq.cong"), nat, nat, fn, r1, r2, rp)
    }
}
