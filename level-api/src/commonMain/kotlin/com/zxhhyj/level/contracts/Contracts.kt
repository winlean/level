package com.zxhhyj.level.contracts

/**
 * Declares a loop invariant checked inductively by `level` at compile time
 * (entry base case + inductive step) and verified at runtime.
 */
inline fun invariant(condition: () -> Boolean) {
    if (!condition()) {
        throw IllegalStateException("Loop invariant failed.")
    }
}

/**
 * Declares a function postcondition over [value] checked by `level` at compile time
 * and propagated to callers as an assumed fact on the returned value.
 */
inline fun <T> ensures(value: T, condition: (T) -> Boolean): T {
    if (!condition(value)) {
        throw IllegalStateException("Postcondition failed.")
    }
    return value
}

/**
 * Declares a standalone postcondition checked by `level` at compile time.
 */
inline fun ensures(condition: () -> Boolean) {
    if (!condition()) {
        throw IllegalStateException("Postcondition failed.")
    }
}

/**
 * Bounded universal quantifier over [range] usable inside `require`, `check`, `invariant`,
 * and `ensures` specifications as well as at runtime.
 */
inline fun forAll(range: IntRange, predicate: (Int) -> Boolean): Boolean {
    for (i in range) {
        if (!predicate(i)) return false
    }
    return true
}
