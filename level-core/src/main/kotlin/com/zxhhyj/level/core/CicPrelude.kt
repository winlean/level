package com.zxhhyj.level.core

import com.zxhhyj.level.api.*

/**
 * Standard CIC environment containing strictly-positive inductive types (`Nat`, `Eq`, `True`,
 * `False`, `And`, `Or`, `Bool`), primitive-recursive arithmetic (`Nat.add`, `Nat.mul`, `Nat.sub`),
 * and foundational lemmas proved directly from the trusted [CicKernel] with zero extra axioms.
 */
object CicPrelude {

    val baseEnv: CicEnv by lazy { buildBaseEnv() }

    private fun buildBaseEnv(): CicEnv {
        var env = CicEnv()

        val nat = CicConst(CicNames.NAT)
        val natZero = CicConst(CicNames.NAT_ZERO)
        val natSucc = CicConst(CicNames.NAT_SUCC)
        val eqConst = CicConst(CicNames.EQ)
        val eqRefl = CicConst(CicNames.EQ_REFL)

        // 1. Inductive Nat : Type0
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

        // 2. Inductive Bool : Type0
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

        // 3. Inductive True : Prop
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

        // 4. Inductive False : Prop
        env = env.withInductive(
            CicInductiveDecl(
                name = CicNames.FALSE,
                paramCount = 0,
                type = CicNames.PROP,
                ctors = emptyList(),
                eliminatorName = CicNames.FALSE_REC
            )
        )

        // 5. Inductive And (A B : Prop) : Prop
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

        // 6. Inductive Or (A B : Prop) : Prop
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

        // 7. Inductive Eq (A : Type0) (x : A) : A -> Prop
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

        // 8. Primitive recursive arithmetic via Nat.rec (provably terminating)
        fun succ(t: CicTerm): CicTerm = CicApp(natSucc, t)
        fun add(a: CicTerm, b: CicTerm): CicTerm = CicOps.mkApp(CicConst(CicNames.NAT_ADD), a, b)
        fun mul(a: CicTerm, b: CicTerm): CicTerm = CicOps.mkApp(CicConst(CicNames.NAT_MUL), a, b)
        fun eqNat(x: CicTerm, y: CicTerm): CicTerm = CicOps.mkApp(eqConst, nat, x, y)
        fun reflNat(x: CicTerm): CicTerm = CicOps.mkApp(eqRefl, nat, x)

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

        // 9. Foundational equality & Nat theorems proved directly via CIC terms (zero axioms!)
        env = env.withDef(
            CicDefDecl(
                name = "Eq.symm",
                type = CicOps.pi("A", CicNames.TYPE0) { a ->
                    CicOps.pi("x", a) { x ->
                        CicOps.pi("y", a) { y ->
                            CicOps.arrow(CicOps.mkApp(eqConst, a, x, y), CicOps.mkApp(eqConst, a, y, x))
                        }
                    }
                },
                body = CicOps.lam("A", CicNames.TYPE0) { a ->
                    CicOps.lam("x", a) { x ->
                        CicOps.lam("y", a) { y ->
                            CicOps.lam("h", CicOps.mkApp(eqConst, a, x, y)) { h ->
                                CicOps.mkApp(
                                    CicConst(CicNames.EQ_REC),
                                    a,
                                    x,
                                    CicOps.lam("z", a) { z -> CicOps.mkApp(eqConst, a, z, x) },
                                    CicOps.mkApp(eqRefl, a, x),
                                    y,
                                    h
                                )
                            }
                        }
                    }
                }
            )
        )

        env = env.withDef(
            CicDefDecl(
                name = "Eq.trans",
                type = CicOps.pi("A", CicNames.TYPE0) { a ->
                    CicOps.pi("x", a) { x ->
                        CicOps.pi("y", a) { y ->
                            CicOps.pi("z", a) { z ->
                                CicOps.arrow(
                                    CicOps.mkApp(eqConst, a, x, y),
                                    CicOps.arrow(CicOps.mkApp(eqConst, a, y, z), CicOps.mkApp(eqConst, a, x, z))
                                )
                            }
                        }
                    }
                },
                body = CicOps.lam("A", CicNames.TYPE0) { a ->
                    CicOps.lam("x", a) { x ->
                        CicOps.lam("y", a) { y ->
                            CicOps.lam("z", a) { z ->
                                CicOps.lam("h1", CicOps.mkApp(eqConst, a, x, y)) { h1 ->
                                    CicOps.lam("h2", CicOps.mkApp(eqConst, a, y, z)) { h2 ->
                                        CicOps.mkApp(
                                            CicConst(CicNames.EQ_REC),
                                            a,
                                            y,
                                            CicOps.lam("w", a) { w -> CicOps.mkApp(eqConst, a, x, w) },
                                            h1,
                                            z,
                                            h2
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            )
        )

        env = env.withDef(
            CicDefDecl(
                name = "Eq.cong",
                type = CicOps.pi("A", CicNames.TYPE0) { a ->
                    CicOps.pi("B", CicNames.TYPE0) { b ->
                        CicOps.pi("f", CicOps.arrow(a, b)) { f ->
                            CicOps.pi("x", a) { x ->
                                CicOps.pi("y", a) { y ->
                                    CicOps.arrow(
                                        CicOps.mkApp(eqConst, a, x, y),
                                        CicOps.mkApp(eqConst, b, CicApp(f, x), CicApp(f, y))
                                    )
                                }
                            }
                        }
                    }
                },
                body = CicOps.lam("A", CicNames.TYPE0) { a ->
                    CicOps.lam("B", CicNames.TYPE0) { b ->
                        CicOps.lam("f", CicOps.arrow(a, b)) { f ->
                            CicOps.lam("x", a) { x ->
                                CicOps.lam("y", a) { y ->
                                    CicOps.lam("h", CicOps.mkApp(eqConst, a, x, y)) { h ->
                                        CicOps.mkApp(
                                            CicConst(CicNames.EQ_REC),
                                            a,
                                            x,
                                            CicOps.lam("z", a) { z ->
                                                CicOps.mkApp(eqConst, b, CicApp(f, x), CicApp(f, z))
                                            },
                                            CicOps.mkApp(eqRefl, b, CicApp(f, x)),
                                            y,
                                            h
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            )
        )

        // Nat.zero_add : ∀ a : Nat, Eq Nat (0 + a) a
        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_ZERO_ADD,
                type = CicOps.pi("a", nat) { a -> eqNat(add(natZero, a), a) },
                body = CicOps.lam("a", nat) { a -> reflNat(a) }
            )
        )

        // Nat.add_zero : ∀ a : Nat, Eq Nat (a + 0) a
        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_ADD_ZERO,
                type = CicOps.pi("a", nat) { a -> eqNat(add(a, natZero), a) },
                body = CicOps.lam("a", nat) { a ->
                    CicOps.mkApp(
                        CicConst(CicNames.NAT_REC),
                        CicOps.lam("x", nat) { x -> eqNat(add(x, natZero), x) },
                        reflNat(natZero),
                        CicOps.lam("k", nat) { k ->
                            CicOps.lam("ih", eqNat(add(k, natZero), k)) { ih ->
                                CicOps.mkApp(
                                    CicConst("Eq.cong"),
                                    nat,
                                    nat,
                                    natSucc,
                                    add(k, natZero),
                                    k,
                                    ih
                                )
                            }
                        },
                        a
                    )
                }
            )
        )

        // Nat.add_succ : ∀ a b : Nat, Eq Nat (a + succ b) (succ (a + b))
        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_ADD_SUCC,
                type = CicOps.pi("a", nat) { a ->
                    CicOps.pi("b", nat) { b -> eqNat(add(a, succ(b)), succ(add(a, b))) }
                },
                body = CicOps.lam("a", nat) { a ->
                    CicOps.lam("b", nat) { b ->
                        CicOps.mkApp(
                            CicConst(CicNames.NAT_REC),
                            CicOps.lam("x", nat) { x -> eqNat(add(x, succ(b)), succ(add(x, b))) },
                            reflNat(succ(b)),
                            CicOps.lam("k", nat) { k ->
                                CicOps.lam("ih", eqNat(add(k, succ(b)), succ(add(k, b)))) { ih ->
                                    CicOps.mkApp(
                                        CicConst("Eq.cong"),
                                        nat,
                                        nat,
                                        natSucc,
                                        add(k, succ(b)),
                                        succ(add(k, b)),
                                        ih
                                    )
                                }
                            },
                            a
                        )
                    }
                }
            )
        )

        // Nat.add_comm : ∀ a b : Nat, Eq Nat (a + b) (b + a)
        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_ADD_COMM,
                type = CicOps.pi("a", nat) { a ->
                    CicOps.pi("b", nat) { b -> eqNat(add(a, b), add(b, a)) }
                },
                body = CicOps.lam("a", nat) { a ->
                    CicOps.lam("b", nat) { b ->
                        CicOps.mkApp(
                            CicConst(CicNames.NAT_REC),
                            CicOps.lam("x", nat) { x -> eqNat(add(x, b), add(b, x)) },
                            CicOps.mkApp(
                                CicConst("Eq.symm"),
                                nat,
                                add(b, natZero),
                                b,
                                CicApp(CicConst(CicNames.NAT_ADD_ZERO), b)
                            ),
                            CicOps.lam("k", nat) { k ->
                                CicOps.lam("ih", eqNat(add(k, b), add(b, k))) { ih ->
                                    val lhsStep = CicOps.mkApp(
                                        CicConst("Eq.cong"),
                                        nat,
                                        nat,
                                        natSucc,
                                        add(k, b),
                                        add(b, k),
                                        ih
                                    )
                                    val rhsStep = CicOps.mkApp(
                                        CicConst("Eq.symm"),
                                        nat,
                                        add(b, succ(k)),
                                        succ(add(b, k)),
                                        CicOps.mkApp(CicConst(CicNames.NAT_ADD_SUCC), b, k)
                                    )
                                    CicOps.mkApp(
                                        CicConst("Eq.trans"),
                                        nat,
                                        succ(add(k, b)),
                                        succ(add(b, k)),
                                        add(b, succ(k)),
                                        lhsStep,
                                        rhsStep
                                    )
                                }
                            },
                            a
                        )
                    }
                }
            )
        )

        // Nat.add_assoc : ∀ a b c : Nat, Eq Nat ((a + b) + c) (a + (b + c))
        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_ADD_ASSOC,
                type = CicOps.pi("a", nat) { a ->
                    CicOps.pi("b", nat) { b ->
                        CicOps.pi("c", nat) { c -> eqNat(add(add(a, b), c), add(a, add(b, c))) }
                    }
                },
                body = CicOps.lam("a", nat) { a ->
                    CicOps.lam("b", nat) { b ->
                        CicOps.lam("c", nat) { c ->
                            CicOps.mkApp(
                                CicConst(CicNames.NAT_REC),
                                CicOps.lam("x", nat) { x -> eqNat(add(add(x, b), c), add(x, add(b, c))) },
                                reflNat(add(b, c)),
                                CicOps.lam("k", nat) { k ->
                                    CicOps.lam("ih", eqNat(add(add(k, b), c), add(k, add(b, c)))) { ih ->
                                        CicOps.mkApp(
                                            CicConst("Eq.cong"),
                                            nat,
                                            nat,
                                            natSucc,
                                            add(add(k, b), c),
                                            add(k, add(b, c)),
                                            ih
                                        )
                                    }
                                },
                                a
                            )
                        }
                    }
                }
            )
        )

        // Nat.mul_zero : ∀ a : Nat, Eq Nat (a * 0) 0
        env = env.withDef(
            CicDefDecl(
                name = CicNames.NAT_MUL_ZERO,
                type = CicOps.pi("a", nat) { a -> eqNat(mul(a, natZero), natZero) },
                body = CicOps.lam("a", nat) { a ->
                    CicOps.mkApp(
                        CicConst(CicNames.NAT_REC),
                        CicOps.lam("x", nat) { x -> eqNat(mul(x, natZero), natZero) },
                        reflNat(natZero),
                        CicOps.lam("k", nat) { k ->
                            CicOps.lam("ih", eqNat(mul(k, natZero), natZero)) { ih -> ih }
                        },
                        a
                    )
                }
            )
        )

        return env
    }
}
