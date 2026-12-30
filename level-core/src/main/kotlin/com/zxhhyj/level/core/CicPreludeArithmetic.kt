package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

/** Primitive recursive arithmetic definitions via `Nat.rec` (provably terminating). */
internal object CicPreludeArithmetic {

    fun register(initialEnv: CicEnv): CicEnv {
        var env = initialEnv
        val nat = CicConst(CicNames.NAT)
        val natZero = CicConst(CicNames.NAT_ZERO)
        val natSucc = CicConst(CicNames.NAT_SUCC)

        fun succ(t: CicTerm): CicTerm = CicApp(natSucc, t)
        fun add(a: CicTerm, b: CicTerm): CicTerm = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, b)

        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_PRED,
                type = CicOps.arrow(nat, nat),
                body = CicOps.lam("n", nat) { n ->
                    CicOps.mkApp(
                        CicConst(CicNames.NAT_REC),
                        CicOps.lam("_", nat) { nat },
                        natZero,
                        CicOps.lam("k", nat) { k -> CicOps.lam("_", nat) { k } },
                        n
                    )
                }
            )
        )

        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_ADD,
                type = CicOps.arrow(nat, CicOps.arrow(nat, nat)),
                body = CicOps.lam("a", nat) { a ->
                    CicOps.lam("b", nat) { b ->
                        CicOps.mkApp(
                            CicConst(CicNames.NAT_REC),
                            CicOps.lam("_", nat) { nat },
                            b,
                            CicOps.lam("_", nat) { _ -> CicOps.lam("ih", nat) { ih -> succ(ih) } },
                            a
                        )
                    }
                }
            )
        )

        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_MUL,
                type = CicOps.arrow(nat, CicOps.arrow(nat, nat)),
                body = CicOps.lam("a", nat) { a ->
                    CicOps.lam("b", nat) { b ->
                        CicOps.mkApp(
                            CicConst(CicNames.NAT_REC),
                            CicOps.lam("_", nat) { nat },
                            natZero,
                            CicOps.lam("_", nat) { _ -> CicOps.lam("ih", nat) { ih -> add(b, ih) } },
                            a
                        )
                    }
                }
            )
        )

        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_SUB,
                type = CicOps.arrow(nat, CicOps.arrow(nat, nat)),
                body = CicOps.lam("a", nat) { a ->
                    CicOps.lam("b", nat) { b ->
                        CicOps.mkApp(
                            CicConst(CicNames.NAT_REC),
                            CicOps.lam("_", nat) { nat },
                            a,
                            CicOps.lam("_", nat) { _ ->
                                CicOps.lam("ih", nat) { ih -> CicApp(CicConst(CicNames.NAT_PRED), ih) }
                            },
                            b
                        )
                    }
                }
            )
        )

        return env
    }
}
