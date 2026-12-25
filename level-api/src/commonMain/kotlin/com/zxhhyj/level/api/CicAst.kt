package com.zxhhyj.level.api

/**
 * Core Calculus of Inductive Constructions (CIC) term AST using a locally-nameless representation:
 * - [CicBVar] for bound De Bruijn variables inside [CicPi] / [CicLam] / [CicLet]
 * - [CicFVar] for free variables in local proof contexts
 * - [CicConst] for global declarations (inductive types, constructors, eliminators, definitions)
 */
sealed interface CicTerm

data class CicSort(val universe: Int) : CicTerm {
    init {
        require(universe >= 0) { "Universe level must be >= 0, got $universe" }
    }
}

data class CicBVar(val index: Int, val hint: String = "_") : CicTerm {
    init {
        require(index >= 0) { "De Bruijn index must be >= 0, got $index" }
    }
}

data class CicFVar(val name: String) : CicTerm

data class CicConst(val name: String) : CicTerm

data class CicPi(
    val paramName: String,
    val domain: CicTerm,
    val body: CicTerm
) : CicTerm

data class CicLam(
    val paramName: String,
    val domain: CicTerm,
    val body: CicTerm
) : CicTerm

data class CicApp(
    val fn: CicTerm,
    val arg: CicTerm
) : CicTerm

data class CicLet(
    val name: String,
    val type: CicTerm,
    val value: CicTerm,
    val body: CicTerm
) : CicTerm

/** Global CIC declarations checked by the trusted kernel. */
sealed interface CicDecl {
    val name: String
}

data class CicCtorDecl(
    val name: String,
    val type: CicTerm
)

data class CicInductiveDecl(
    override val name: String,
    val paramCount: Int,
    val type: CicTerm,
    val ctors: List<CicCtorDecl>,
    val eliminatorName: String
) : CicDecl

data class CicDefDecl(
    override val name: String,
    val type: CicTerm,
    val body: CicTerm,
    val isOpaque: Boolean = false
) : CicDecl

// ---------- Locally-nameless helpers ----------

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

object CicNames {
    val PROP = CicSort(0)
    val TYPE0 = CicSort(1)

    const val NAT = "Nat"
    const val NAT_ZERO = "Nat.zero"
    const val NAT_SUCC = "Nat.succ"
    const val NAT_REC = "Nat.rec"

    const val NAT_ADD = "Nat.add"
    const val NAT_MUL = "Nat.mul"
    const val NAT_SUB = "Nat.sub"
    const val NAT_PRED = "Nat.pred"

    const val NAT_ADD_ZERO = "Nat.add_zero"
    const val NAT_ADD_SUCC = "Nat.add_succ"
    const val NAT_ZERO_ADD = "Nat.zero_add"
    const val NAT_ADD_COMM = "Nat.add_comm"
    const val NAT_ADD_ASSOC = "Nat.add_assoc"
    const val NAT_MUL_ZERO = "Nat.mul_zero"
    const val NAT_MUL_SUCC = "Nat.mul_succ"

    const val EQ = "Eq"
    const val EQ_REFL = "Eq.refl"
    const val EQ_REC = "Eq.rec"

    const val TRUE = "True"
    const val TRUE_INTRO = "True.intro"
    const val TRUE_REC = "True.rec"

    const val FALSE = "False"
    const val FALSE_REC = "False.rec"

    const val AND = "And"
    const val AND_INTRO = "And.intro"
    const val AND_REC = "And.rec"

    const val OR = "Or"
    const val OR_INL = "Or.inl"
    const val OR_INR = "Or.inr"
    const val OR_REC = "Or.rec"

    const val BOOL = "Bool"
    const val BOOL_TRUE = "Bool.true"
    const val BOOL_FALSE = "Bool.false"
    const val BOOL_REC = "Bool.rec"

    fun kotlinDefName(callable: CallableRef): String {
        val ownerPart = (callable.ownerClassFqName ?: callable.packageName).orEmpty().ifBlank { "top" }
        return "kt.${ownerPart}.${callable.name}".replace('$', '_')
    }
}
