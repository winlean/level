package com.zxhhyj.level.core

import com.zxhhyj.level.api.CicDecl
import com.zxhhyj.level.api.CicDefDecl
import com.zxhhyj.level.api.CicInductiveDecl
import com.zxhhyj.level.api.CicCtorDecl
import com.zxhhyj.level.api.CicTerm

class CicTypeException(message: String) : IllegalStateException(message)

/**
 * Global environment holding verified inductive types, constructors, eliminators, and definitions.
 */
class CicEnv private constructor(
    private val decls: Map<String, CicDecl>,
    private val ctors: Map<String, Pair<CicInductiveDecl, CicCtorDecl>>,
    private val eliminators: Map<String, CicInductiveDecl>
) {
    constructor() : this(emptyMap(), emptyMap(), emptyMap())

    fun getDecl(name: String): CicDecl? = decls[name]

    fun getInductive(name: String): CicInductiveDecl? = decls[name] as? CicInductiveDecl

    fun getDef(name: String): CicDefDecl? = decls[name] as? CicDefDecl

    fun getCtor(name: String): Pair<CicInductiveDecl, CicCtorDecl>? = ctors[name]

    fun getEliminatorOwner(name: String): CicInductiveDecl? = eliminators[name]

    fun withInductive(decl: CicInductiveDecl): CicEnv {
        require(decl.name !in decls) { "Duplicate declaration: ${decl.name}" }
        CicKernel.verifyInductive(this, decl)
        val nextDecls = LinkedHashMap(decls)
        nextDecls[decl.name] = decl
        val nextCtors = LinkedHashMap(ctors)
        for (c in decl.ctors) {
            require(c.name !in nextDecls && c.name !in nextCtors) { "Duplicate constructor: ${c.name}" }
            nextCtors[c.name] = decl to c
        }
        val nextElims = LinkedHashMap(eliminators)
        nextElims[decl.eliminatorName] = decl
        return CicEnv(nextDecls, nextCtors, nextElims)
    }

    fun withDef(decl: CicDefDecl, verify: Boolean = true): CicEnv {
        require(decl.name !in decls) { "Duplicate declaration: ${decl.name}" }
        if (verify) {
            CicKernel.checkType(this, CicCtx.EMPTY, decl.type, expectSort = true)
            CicKernel.checkType(this, CicCtx.EMPTY, decl.body, decl.type)
        }
        val nextDecls = LinkedHashMap(decls)
        nextDecls[decl.name] = decl
        return CicEnv(nextDecls, ctors, eliminators)
    }
}

/** Ordered local typing context mapping free variable names to their types (and optional let-values). */
class CicCtx private constructor(
    private val entries: LinkedHashMap<String, Entry>
) {
    data class Entry(val type: CicTerm, val value: CicTerm? = null)

    fun extend(name: String, type: CicTerm, value: CicTerm? = null): CicCtx {
        val next = LinkedHashMap(entries)
        next[name] = Entry(type, value)
        return CicCtx(next)
    }

    fun typeOf(name: String): CicTerm? = entries[name]?.type

    fun valueOf(name: String): CicTerm? = entries[name]?.value

    fun names(): Set<String> = entries.keys

    fun asList(): List<Pair<String, CicTerm>> = entries.entries.map { it.key to it.value.type }

    companion object {
        val EMPTY = CicCtx(LinkedHashMap())
    }
}
