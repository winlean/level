package com.zxhhyj.level.core

/**
 * Standard CIC environment containing strictly-positive inductive types (`Nat`, `Eq`, `True`,
 * `False`, `And`, `Or`, `Bool`), primitive-recursive arithmetic (`Nat.add`, `Nat.mul`, `Nat.sub`),
 * and foundational lemmas proved directly from the trusted [CicKernel] with zero extra axioms.
 */
object CicPrelude {

    val baseEnv: CicEnv by lazy {
        CicEnv()
            .let(CicPreludeInductives::register)
            .let(CicPreludeArithmetic::register)
            .let(CicPreludeTheorems::register)
    }
}
