package com.zxhhyj.level.core

import com.zxhhyj.level.api.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import java.io.File
import java.nio.file.Files

class Z3BackendTest {

    @Test
    fun `Z3Backend solve proves goal when stub reports unsat`() {
        withStubZ3("unsat") {
            val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
            assertIs<ProofResult.Proved>(result)
        }
    }

    @Test
    fun `Z3Backend solve returns filtered counterexample when stub reports sat`() {
        withStubZ3("sat\n(define-fun x () Int 3)\n(define-fun internal () Int (- 2))") {
            val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
            val disproved = assertIs<ProofResult.Disproved>(result)
            assertEquals(mapOf("x" to 3L), disproved.counterexample)
        }
    }

    @Test
    fun `Z3Backend solve reports unknown for unexpected z3 output`() {
        withStubZ3("error: unknown command") {
            val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
            val unknown = assertIs<ProofResult.Unknown>(result)
            assertTrue(unknown.reason.contains("z3 returned"), unknown.reason)
        }
    }

    @Test
    fun `Z3Backend solve reports unknown when z3 executable cannot be resolved`() {
        withZ3Path(File("/nonexistent/level-z3-stub")) {
            val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
            val unknown = assertIs<ProofResult.Unknown>(result)
            assertTrue(unknown.reason.contains("z3 not available"), unknown.reason)
        }
    }

    @Test
    fun `Z3Backend solve kills stuck z3 process and reports timeout`() {
        withStubZ3("unsat", sleepSeconds = 6) {
            val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
            val unknown = assertIs<ProofResult.Unknown>(result)
            assertTrue(unknown.reason.contains("z3 timed out"), unknown.reason)
        }
    }

    @Test
    fun `Z3Backend solve reports unknown when z3 process fails to start`() {
        val dir = Files.createTempDirectory("level-z3-bad").toFile()
        try {
            val script = File(dir, "z3").apply {
                writeText("#!/nonexistent/interpreter\necho unsat\n")
                setExecutable(true)
            }
            withZ3Path(script) {
                val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
                val unknown = assertIs<ProofResult.Unknown>(result)
                assertTrue(unknown.reason.contains("z3 error"), unknown.reason)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `Z3Backend parseModel ignores malformed entries and parses negative values`() {
        val parsed = Z3Backend.parseModel(
            """
            sat
            (
              (define-fun x () Int 7)
              (define-fun y () Int (- 9))
              (define-fun bad () Bool true)
              (define-fun oops () Int notanumber)
            )
            """.trimIndent()
        )
        assertEquals(mapOf("x" to 7L, "y" to -9L), parsed)
    }

    @Test
    fun `SmtSolver falls back to Z3 for symbolic quantifiers and propagates proof`() {
        val x = SymVar("x")
        val n = SymVar("n")
        val assumptions = listOf(x ge 0L, n ge 1L)
        val goal = forAll(SymConst(0), n, "i") { i -> (x + i) ge 0L }

        withStubZ3("unsat") {
            val proved = SmtSolver.prove(
                assumptions = assumptions,
                goal = goal,
                inputParams = setOf("x", "n"),
                solverMode = SolverMode.AUTO_Z3_FALLBACK
            )
            assertIs<ProofResult.Proved>(proved)
        }
    }

    @Test
    fun `SmtSolver falls back to Z3 and reports unknown when z3 is unavailable`() {
        val x = SymVar("x")
        val n = SymVar("n")
        val assumptions = listOf(x ge 0L, n ge 1L)
        val goal = forAll(SymConst(0), n, "i") { i -> (x + i) ge 0L }

        withZ3Path(File("/nonexistent/level-z3-stub")) {
            val unknown = SmtSolver.prove(
                assumptions = assumptions,
                goal = goal,
                inputParams = setOf("x", "n"),
                solverMode = SolverMode.AUTO_Z3_FALLBACK
            )
            assertIs<ProofResult.Unknown>(unknown)
            assertTrue(unknown.reason.contains("z3 not available"), unknown.reason)
        }
    }

    @Test
    fun `Z3Backend honours z3 executable from property when configured`() {
        withStubZ3("sat\n(define-fun x () Int 0)") {
            val result = Z3Backend.solve("(check-sat)", setOf("x"), "builtin-unproved")
            assertIs<ProofResult.Disproved>(result)
        }
    }

    private fun withStubZ3(output: String, sleepSeconds: Int = 0, block: () -> Unit) {
        val dir = Files.createTempDirectory("level-z3-stub").toFile()
        try {
            val script = File(dir, "z3")
            val escaped = output.replace("'", "'\\''")
            script.writeText(
                buildString {
                    appendLine("#!/bin/sh")
                    appendLine("cat >/dev/null")
                    if (sleepSeconds > 0) appendLine("sleep $sleepSeconds")
                    appendLine("printf '%s\\n' '$escaped'")
                }
            )
            script.setExecutable(true)
            withZ3Path(script, block)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun withZ3Path(executable: File, block: () -> Unit) {
        val previous = System.getProperty("level.z3.path")
        System.setProperty("level.z3.path", executable.absolutePath)
        try {
            block()
        } finally {
            if (previous == null) {
                System.clearProperty("level.z3.path")
            } else {
                System.setProperty("level.z3.path", previous)
            }
        }
    }
}
