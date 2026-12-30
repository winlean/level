package com.zxhhyj.level.api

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
