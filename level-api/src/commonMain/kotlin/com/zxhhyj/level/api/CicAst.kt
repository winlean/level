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
