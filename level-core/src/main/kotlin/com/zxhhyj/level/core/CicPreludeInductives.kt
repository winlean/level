package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

internal object CicPreludeInductives {

    fun register(initialEnv: CicEnv): CicEnv {
        var env = initialEnv

        val nat = CicConst(CicNames.NAT)
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.NAT,
                paramCount = 0,
                type = CicNames.TYPE0,
                ctors = listOf(
                    CicCtorDecl(CicNames.NAT_ZERO, nat),
                    CicCtorDecl(CicNames.NAT_SUCC, CicOps.arrow(nat, nat))
                ),
                eliminatorName = CicNames.NAT_REC
            )
        )

        val bool = CicConst(CicNames.BOOL)
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.BOOL,
                paramCount = 0,
                type = CicNames.TYPE0,
                ctors = listOf(
                    CicCtorDecl(CicNames.BOOL_TRUE, bool),
                    CicCtorDecl(CicNames.BOOL_FALSE, bool)
                ),
                eliminatorName = CicNames.BOOL_REC
            )
        )

        val trueConst = CicConst(CicNames.TRUE)
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.TRUE,
                paramCount = 0,
                type = CicNames.PROP,
                ctors = listOf(CicCtorDecl(CicNames.TRUE_INTRO, trueConst)),
                eliminatorName = CicNames.TRUE_REC
            )
        )

        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.FALSE,
                paramCount = 0,
                type = CicNames.PROP,
                ctors = emptyList(),
                eliminatorName = CicNames.FALSE_REC
            )
        )

        val andConst = CicConst(CicNames.AND)
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.AND,
                paramCount = 2,
                type = CicOps.arrow(CicNames.PROP, CicOps.arrow(CicNames.PROP, CicNames.PROP)),
                ctors = listOf(
                    CicCtorDecl(
                        CicNames.AND_INTRO,
                        CicOps.pi("A", CicNames.PROP) { a ->
                            CicOps.pi("B", CicNames.PROP) { b ->
                                CicOps.arrow(a, CicOps.arrow(b, CicOps.mkApp(andConst, a, b)))
                            }
                        }
                    )
                ),
                eliminatorName = CicNames.AND_REC
            )
        )

        val orConst = CicConst(CicNames.OR)
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.OR,
                paramCount = 2,
                type = CicOps.arrow(CicNames.PROP, CicOps.arrow(CicNames.PROP, CicNames.PROP)),
                ctors = listOf(
                    CicCtorDecl(
                        CicNames.OR_INL,
                        CicOps.pi("A", CicNames.PROP) { a ->
                            CicOps.pi("B", CicNames.PROP) { b ->
                                CicOps.arrow(a, CicOps.mkApp(orConst, a, b))
                            }
                        }
                    ),
                    CicCtorDecl(
                        CicNames.OR_INR,
                        CicOps.pi("A", CicNames.PROP) { a ->
                            CicOps.pi("B", CicNames.PROP) { b ->
                                CicOps.arrow(b, CicOps.mkApp(orConst, a, b))
                            }
                        }
                    )
                ),
                eliminatorName = CicNames.OR_REC
            )
        )

        val eqConst = CicConst(CicNames.EQ)
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.EQ,
                paramCount = 2,
                type = CicOps.pi("A", CicNames.TYPE0) { a ->
                    CicOps.arrow(a, CicOps.arrow(a, CicNames.PROP))
                },
                ctors = listOf(
                    CicCtorDecl(
                        CicNames.EQ_REFL,
                        CicOps.pi("A", CicNames.TYPE0) { a ->
                            CicOps.pi("x", a) { x ->
                                CicOps.mkApp(eqConst, a, x, x)
                            }
                        }
                    )
                ),
                eliminatorName = CicNames.EQ_REC
            )
        )

        return env
    }
}
