package com.zxhhyj.level.api

object CicOps {
    private var freshCounter = 0

    fun freshName(prefix: String): String = "${prefix}#${freshCounter++}"

    fun openBVar(term: CicTerm, image: CicTerm, depth: Int = 0): CicTerm = when (term) {
        is CicSort, is CicFVar, is CicConst -> term
        is CicBVar -> if (term.index == depth) image else term
        is CicPi -> CicPi(
            term.paramName,
            openBVar(term.domain, image, depth),
            openBVar(term.body, image, depth + 1)
        )
        is CicLam -> CicLam(
            term.paramName,
            openBVar(term.domain, image, depth),
            openBVar(term.body, image, depth + 1)
        )
        is CicApp -> CicApp(
            openBVar(term.fn, image, depth),
            openBVar(term.arg, image, depth)
        )
        is CicLet -> CicLet(
            term.name,
            openBVar(term.type, image, depth),
            openBVar(term.value, image, depth),
            openBVar(term.body, image, depth + 1)
        )
    }

    fun closeFVar(term: CicTerm, fvarName: String, depth: Int = 0): CicTerm = when (term) {
        is CicSort, is CicBVar, is CicConst -> term
        is CicFVar -> if (term.name == fvarName) CicBVar(depth, fvarName.substringBefore('#')) else term
        is CicPi -> CicPi(
            term.paramName,
            closeFVar(term.domain, fvarName, depth),
            closeFVar(term.body, fvarName, depth + 1)
        )
        is CicLam -> CicLam(
            term.paramName,
            closeFVar(term.domain, fvarName, depth),
            closeFVar(term.body, fvarName, depth + 1)
        )
        is CicApp -> CicApp(
            closeFVar(term.fn, fvarName, depth),
            closeFVar(term.arg, fvarName, depth)
        )
        is CicLet -> CicLet(
            term.name,
            closeFVar(term.type, fvarName, depth),
            closeFVar(term.value, fvarName, depth),
            closeFVar(term.body, fvarName, depth + 1)
        )
    }

    fun substFVar(term: CicTerm, fvarName: String, image: CicTerm): CicTerm = when (term) {
        is CicSort, is CicBVar, is CicConst -> term
        is CicFVar -> if (term.name == fvarName) image else term
        is CicPi -> CicPi(
            term.paramName,
            substFVar(term.domain, fvarName, image),
            substFVar(term.body, fvarName, image)
        )
        is CicLam -> CicLam(
            term.paramName,
            substFVar(term.domain, fvarName, image),
            substFVar(term.body, fvarName, image)
        )
        is CicApp -> CicApp(
            substFVar(term.fn, fvarName, image),
            substFVar(term.arg, fvarName, image)
        )
        is CicLet -> CicLet(
            term.name,
            substFVar(term.type, fvarName, image),
            substFVar(term.value, fvarName, image),
            substFVar(term.body, fvarName, image)
        )
    }

    fun containsFVar(term: CicTerm, fvarName: String): Boolean = when (term) {
        is CicSort, is CicBVar, is CicConst -> false
        is CicFVar -> term.name == fvarName
        is CicPi -> containsFVar(term.domain, fvarName) || containsFVar(term.body, fvarName)
        is CicLam -> containsFVar(term.domain, fvarName) || containsFVar(term.body, fvarName)
        is CicApp -> containsFVar(term.fn, fvarName) || containsFVar(term.arg, fvarName)
        is CicLet -> containsFVar(term.type, fvarName) ||
            containsFVar(term.value, fvarName) ||
            containsFVar(term.body, fvarName)
    }

    fun mkApp(fn: CicTerm, vararg args: CicTerm): CicTerm =
        args.fold(fn) { acc, a -> CicApp(acc, a) }

    fun mkAppList(fn: CicTerm, args: List<CicTerm>): CicTerm =
        args.fold(fn) { acc, a -> CicApp(acc, a) }

    fun unfoldApps(term: CicTerm): Pair<CicTerm, List<CicTerm>> {
        val args = mutableListOf<CicTerm>()
        var cur = term
        while (cur is CicApp) {
            args += cur.arg
            cur = cur.fn
        }
        return cur to args.asReversed()
    }

    fun pi(name: String, domain: CicTerm, bodyBuilder: (CicTerm) -> CicTerm): CicTerm {
        val fvar = freshName(name)
        val body = bodyBuilder(CicFVar(fvar))
        return CicPi(name, domain, closeFVar(body, fvar))
    }

    fun lam(name: String, domain: CicTerm, bodyBuilder: (CicTerm) -> CicTerm): CicTerm {
        val fvar = freshName(name)
        val body = bodyBuilder(CicFVar(fvar))
        return CicLam(name, domain, closeFVar(body, fvar))
    }

    fun arrow(domain: CicTerm, codomain: CicTerm): CicTerm =
        CicPi("_", domain, codomain)

    fun pretty(term: CicTerm, boundNames: List<String> = emptyList()): String = when (term) {
        is CicSort -> if (term.universe == 0) "Prop" else "Type(${term.universe - 1})"
        is CicBVar -> boundNames.getOrElse(boundNames.size - 1 - term.index) { "#${term.index}" }
        is CicFVar -> term.name.substringBefore('#')
        is CicConst -> term.name
        is CicPi -> {
            val domStr = pretty(term.domain, boundNames)
            val bodyStr = pretty(term.body, boundNames + term.paramName)
            if (term.paramName == "_" || !usesBVar0(term.body, 0)) {
                "($domStr -> $bodyStr)"
            } else {
                "(∀ ${term.paramName} : $domStr, $bodyStr)"
            }
        }
        is CicLam -> {
            val domStr = pretty(term.domain, boundNames)
            val bodyStr = pretty(term.body, boundNames + term.paramName)
            "(λ ${term.paramName} : $domStr. $bodyStr)"
        }
        is CicApp -> {
            val (head, args) = unfoldApps(term)
            if (head is CicConst && head.name == CicNames.EQ && args.size == 3) {
                "(${pretty(args[1], boundNames)} = ${pretty(args[2], boundNames)})"
            } else if (head is CicConst && head.name == CicNames.NAT_ADD && args.size == 2) {
                "(${pretty(args[0], boundNames)} + ${pretty(args[1], boundNames)})"
            } else if (head is CicConst && head.name == CicNames.NAT_MUL && args.size == 2) {
                "(${pretty(args[0], boundNames)} * ${pretty(args[1], boundNames)})"
            } else {
                val fnStr = pretty(term.fn, boundNames)
                val argStr = pretty(term.arg, boundNames)
                "($fnStr $argStr)"
            }
        }
        is CicLet -> {
            val vStr = pretty(term.value, boundNames)
            val bStr = pretty(term.body, boundNames + term.name)
            "(let ${term.name} := $vStr in $bStr)"
        }
    }

    private fun usesBVar0(term: CicTerm, depth: Int): Boolean = when (term) {
        is CicSort, is CicFVar, is CicConst -> false
        is CicBVar -> term.index == depth
        is CicPi -> usesBVar0(term.domain, depth) || usesBVar0(term.body, depth + 1)
        is CicLam -> usesBVar0(term.domain, depth) || usesBVar0(term.body, depth + 1)
        is CicApp -> usesBVar0(term.fn, depth) || usesBVar0(term.arg, depth)
        is CicLet -> usesBVar0(term.type, depth) ||
            usesBVar0(term.value, depth) ||
            usesBVar0(term.body, depth + 1)
    }
}
