package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

/** Pattern matching, metavariable unification, and term rewriting helpers for [TacticEngine]. */
internal object TacticUnification {

    fun resolveHypConsts(term: CicTerm, hypMap: Map<String, String>): CicTerm = when (term) {
        is CicSort, is CicBVar, is CicFVar -> term
        is CicConst -> hypMap[term.name]?.let { CicFVar(it) } ?: term
        is CicPi -> CicPi(term.paramName, resolveHypConsts(term.domain, hypMap), resolveHypConsts(term.body, hypMap))
        is CicLam -> CicLam(term.paramName, resolveHypConsts(term.domain, hypMap), resolveHypConsts(term.body, hypMap))
        is CicApp -> CicApp(resolveHypConsts(term.fn, hypMap), resolveHypConsts(term.arg, hypMap))
        is CicLet -> CicLet(
            term.name,
            resolveHypConsts(term.type, hypMap),
            resolveHypConsts(term.value, hypMap),
            resolveHypConsts(term.body, hypMap)
        )
    }

    fun peelPiBinders(
        env: CicEnv,
        ctx: CicCtx,
        type: CicTerm
    ): Pair<List<Pair<String, CicTerm>>, CicTerm> {
        val binders = mutableListOf<Pair<String, CicTerm>>()
        var cur = CicKernel.whnf(env, ctx, type)
        while (cur is CicPi) {
            val fv = CicOps.freshName("?m_${cur.paramName}")
            binders += fv to cur.domain
            cur = CicKernel.whnf(env, ctx, CicOps.openBVar(cur.body, CicFVar(fv)))
        }
        return binders to cur
    }

    fun unifyTerms(
        env: CicEnv,
        ctx: CicCtx,
        pattern: CicTerm,
        target: CicTerm,
        metas: Set<String>,
        subst: MutableMap<String, CicTerm>
    ): Boolean {
        if (pattern is CicFVar && pattern.name in metas) {
            val existing = subst[pattern.name]
            return if (existing == null) {
                subst[pattern.name] = target
                true
            } else {
                CicKernel.isDefEq(env, ctx, existing, target)
            }
        }
        if (pattern == target) return true
        // Try syntactic structural match first before WHNF (e.g., matching `?a + 0` against `(succ k) + 0`)
        if (pattern is CicApp && target is CicApp) {
            val snap = LinkedHashMap(subst)
            if (unifyTerms(env, ctx, pattern.fn, target.fn, metas, subst) &&
                unifyTerms(env, ctx, pattern.arg, target.arg, metas, subst)
            ) {
                return true
            }
            subst.clear()
            subst.putAll(snap)
        }
        val wp = CicKernel.whnf(env, ctx, pattern)
        val wt = CicKernel.whnf(env, ctx, target)
        if (wp is CicFVar && wp.name in metas) {
            return unifyTerms(env, ctx, wp, wt, metas, subst)
        }
        return when {
            wp is CicApp && wt is CicApp ->
                unifyTerms(env, ctx, wp.fn, wt.fn, metas, subst) &&
                    unifyTerms(env, ctx, wp.arg, wt.arg, metas, subst)
            wp is CicConst && wt is CicConst -> wp.name == wt.name
            wp is CicFVar && wt is CicFVar -> wp.name == wt.name
            wp is CicBVar && wt is CicBVar -> wp.index == wt.index
            wp is CicSort && wt is CicSort -> wp.universe == wt.universe
            else -> CicKernel.isDefEq(env, ctx, applySubstMap(wp, subst), wt)
        }
    }

    fun findAndUnifySubterm(
        env: CicEnv,
        ctx: CicCtx,
        haystack: CicTerm,
        pattern: CicTerm,
        metas: Set<String>,
        subst: MutableMap<String, CicTerm>
    ): Boolean {
        val snapshot = LinkedHashMap(subst)
        if (unifyTerms(env, ctx, pattern, haystack, metas, subst)) return true
        subst.clear()
        subst.putAll(snapshot)
        return when (haystack) {
            is CicApp -> findAndUnifySubterm(env, ctx, haystack.fn, pattern, metas, subst) ||
                findAndUnifySubterm(env, ctx, haystack.arg, pattern, metas, subst)
            is CicPi -> findAndUnifySubterm(env, ctx, haystack.domain, pattern, metas, subst) ||
                findAndUnifySubterm(env, ctx, haystack.body, pattern, metas, subst)
            is CicLam -> findAndUnifySubterm(env, ctx, haystack.domain, pattern, metas, subst) ||
                findAndUnifySubterm(env, ctx, haystack.body, pattern, metas, subst)
            else -> false
        }
    }

    fun replaceSubterm(
        env: CicEnv,
        ctx: CicCtx,
        term: CicTerm,
        target: CicTerm,
        replacement: CicTerm
    ): CicTerm {
        if (CicKernel.isDefEq(env, ctx, term, target)) return replacement
        return when (term) {
            is CicApp -> CicApp(
                replaceSubterm(env, ctx, term.fn, target, replacement),
                replaceSubterm(env, ctx, term.arg, target, replacement)
            )
            is CicPi -> CicPi(
                term.paramName,
                replaceSubterm(env, ctx, term.domain, target, replacement),
                replaceSubterm(env, ctx, term.body, target, replacement)
            )
            is CicLam -> CicLam(
                term.paramName,
                replaceSubterm(env, ctx, term.domain, target, replacement),
                replaceSubterm(env, ctx, term.body, target, replacement)
            )
            else -> term
        }
    }

    fun unfoldConstInTerm(term: CicTerm, name: String, body: CicTerm): CicTerm = when (term) {
        is CicSort, is CicBVar, is CicFVar -> term
        is CicConst -> if (term.name == name) body else term
        is CicPi -> CicPi(term.paramName, unfoldConstInTerm(term.domain, name, body), unfoldConstInTerm(term.body, name, body))
        is CicLam -> CicLam(term.paramName, unfoldConstInTerm(term.domain, name, body), unfoldConstInTerm(term.body, name, body))
        is CicApp -> CicApp(unfoldConstInTerm(term.fn, name, body), unfoldConstInTerm(term.arg, name, body))
        is CicLet -> CicLet(
            term.name,
            unfoldConstInTerm(term.type, name, body),
            unfoldConstInTerm(term.value, name, body),
            unfoldConstInTerm(term.body, name, body)
        )
    }

    fun applySubstMap(term: CicTerm, subst: Map<String, CicTerm>): CicTerm {
        var cur = term
        for ((k, v) in subst) {
            cur = CicOps.substFVar(cur, k, v)
        }
        return cur
    }
}
