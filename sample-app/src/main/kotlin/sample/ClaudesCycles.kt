package sample

import com.zxhhyj.level.contracts.ensures
import com.zxhhyj.level.contracts.forAll
import com.zxhhyj.level.contracts.invariant

/**
 * Donald Knuth "Claude's Cycles" (2026):
 * Claude Opus 4.6 discovered a local switching rule that decomposes all 3*m^3 directed edges
 * of the m x m x m 3D toroidal grid (for every odd m >= 3) into 3 edge-disjoint Hamiltonian cycles.
 *
 * `level` compiles this file with `SafetyRules` + `FormalContractRules.loopAndPostcondition`,
 * statically proving `ensures` postconditions, `while` loop `invariant` induction (for any m >= 3
 * and any step count), modulo non-zero divisors, and bounded `forAll` facts.
 */
data class TorusPoint(val i: Int, val j: Int, val k: Int)

private fun wrapIncrement(coord: Int, m: Int): Int {
    require(m >= 3 && coord >= 0 && coord < m)
    return ensures((coord + 1) % m) { res -> res >= 0 && res < m }
}

/**
 * Selects the coordinate direction (0 = i, 1 = j, 2 = k) for [cycle] at ([i], [j], [k])
 * according to Claude's bumping permutation rule based on layer sum s = (i + j + k) % m.
 */
fun claudeCycleDirection(i: Int, j: Int, k: Int, m: Int, cycle: Int): Int {
    require(m >= 3)
    require(i >= 0 && i < m && j >= 0 && j < m && k >= 0 && k < m)
    require(cycle >= 0 && cycle <= 2)

    check(m - 1 >= 2)
    check(i + j + k >= 0 && i + j + k <= 3 * m - 3)
    check(forAll(0..2) { c -> c >= 0 && c < 3 })

    val s = (i + j + k) % m
    return ensures(
        when {
            s == 0 -> {
                if (j == m - 1) {
                    when (cycle) {
                        0 -> 0
                        1 -> 1
                        else -> 2
                    }
                } else {
                    when (cycle) {
                        0 -> 2
                        1 -> 1
                        else -> 0
                    }
                }
            }
            s == m - 1 -> {
                if (i > 0) {
                    when (cycle) {
                        0 -> 1
                        1 -> 2
                        else -> 0
                    }
                } else {
                    when (cycle) {
                        0 -> 2
                        1 -> 1
                        else -> 0
                    }
                }
            }
            else -> {
                if (i == m - 1) {
                    when (cycle) {
                        0 -> 2
                        1 -> 0
                        else -> 1
                    }
                } else {
                    when (cycle) {
                        0 -> 1
                        1 -> 0
                        else -> 2
                    }
                }
            }
        }
    ) { dir -> dir >= 0 && dir <= 2 }
}

fun stepClaudeCycle(point: TorusPoint, m: Int, cycle: Int): TorusPoint {
    val i = point.i
    val j = point.j
    val k = point.k
    require(m >= 3)
    require(i >= 0 && i < m)
    require(j >= 0 && j < m)
    require(k >= 0 && k < m)
    require(cycle >= 0 && cycle <= 2)

    val dir = claudeCycleDirection(i, j, k, m, cycle)
    return when (dir) {
        0 -> TorusPoint(wrapIncrement(i, m), j, k)
        1 -> TorusPoint(i, wrapIncrement(j, m), k)
        else -> TorusPoint(i, j, wrapIncrement(k, m))
    }
}

/**
 * Walks [steps] transitions along [cycle] from (0, 0, 0) for any m >= 3 and steps >= 0,
 * proving via Hoare loop invariant induction that coordinates stay within [0, m) on every step.
 */
fun traceClaudeCyclePrefix(m: Int, steps: Int, cycle: Int): TorusPoint {
    require(m >= 3 && steps >= 0 && cycle >= 0 && cycle <= 2)

    var i = 0
    var j = 0
    var k = 0
    var step = 0
    while (step < steps) {
        invariant {
            step >= 0 && step <= steps &&
                i >= 0 && i < m &&
                j >= 0 && j < m &&
                k >= 0 && k < m
        }
        val dir = claudeCycleDirection(i, j, k, m, cycle)
        if (dir == 0) {
            i = wrapIncrement(i, m)
        } else if (dir == 1) {
            j = wrapIncrement(j, m)
        } else {
            k = wrapIncrement(k, m)
        }
        step += 1
    }

    check(step == steps && i >= 0 && i < m && j >= 0 && j < m && k >= 0 && k < m)
    return TorusPoint(i, j, k)
}

/**
 * Verifies for a concrete odd [m] >= 3 that Claude's rule yields 3 edge-disjoint
 * Hamiltonian cycles covering all m^3 vertices and all 3*m^3 edges.
 */
fun verifyClaudesCycles(m: Int): Boolean {
    require(m >= 3)
    if (m % 2 == 0) return false

    val totalVertices = m * m * m
    val usedEdges = HashSet<Pair<TorusPoint, Int>>(3 * totalVertices)

    for (cycle in 0..2) {
        var cur = TorusPoint(0, 0, 0)
        val visited = HashSet<TorusPoint>(totalVertices)
        for (step in 0 until totalVertices) {
            if (!visited.add(cur)) return false
            val dir = claudeCycleDirection(cur.i, cur.j, cur.k, m, cycle)
            if (!usedEdges.add(cur to dir)) return false
            cur = stepClaudeCycle(cur, m, cycle)
        }
        if (cur != TorusPoint(0, 0, 0) || visited.size != totalVertices) return false
    }
    return usedEdges.size == 3 * totalVertices
}
